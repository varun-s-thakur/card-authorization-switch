package cardswitch.admin;

import cardswitch.admin.Answers.Issuer;
import cardswitch.admin.Answers.IssuerList;
import cardswitch.admin.Answers.IssuerNow;
import cardswitch.admin.Answers.Outage;
import cardswitch.admin.Answers.Point;
import cardswitch.admin.Prometheus.Call;
import cardswitch.admin.Prometheus.Sample;
import cardswitch.admin.Prometheus.Series;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The issuers: which there are comes from the database, everything about them from the metrics
 * (docs/design.md section 46). What can't be read is null or unknown, never a guess.
 */
final class Issuers {

  private static final Duration STEP = Duration.ofSeconds(15);
  private static final Duration HISTORY = Duration.ofMinutes(15);
  private static final Duration DAY = Duration.ofHours(24);
  private static final Duration OUTAGES_KEPT = Duration.ofSeconds(15);
  private static final Duration READ_WAIT = Duration.ofSeconds(5);
  private static final int MOST_OUTAGES = 100;

  private static final String SWITCH_UP = "up{job=\"switch\"}";
  private static final String TIMEOUTS =
      "sum by (issuer) (increase(switch_answer_timeouts_total{kind=\"authorization\"}[5m]))";
  private static final String TIMEOUT_PERCENT =
      "100 * "
          + TIMEOUTS
          + " / ("
          + TIMEOUTS
          + " + sum by (issuer) (increase(switch_issuer_answer_seconds_count[5m])))";
  private static final String OUTAGES = "min_over_time(switch_issuer_up[15s])";

  /** What holds for the issuers now; nothing of it while the switch does not answer. */
  private record Now(
      IssuerFigures figures,
      IssuerValues heard,
      IssuerValues timeoutPercent,
      IssuerValues deadLetters) {

    static final Now NOTHING =
        new Now(IssuerFigures.NONE, IssuerValues.NONE, IssuerValues.NONE, IssuerValues.NONE);
  }

  private record Outages(List<Outage> newestFirst, boolean cut) {

    static final Outages NONE = new Outages(List.of(), false);
  }

  /** One read of the day; empty if it failed. */
  private record Read(Instant at, Optional<Map<String, Outages>> byIssuer) {}

  private final Supplier<List<String>> ids;
  private final Prometheus prometheus;
  private final Clock clock;
  // Reading a day of samples is the dear part: one request reads it at a time, and what it got, or
  // that it got nothing, serves 15 s of requests.
  private final ReentrantLock reading = new ReentrantLock();
  private final AtomicReference<Read> kept = new AtomicReference<>();

  Issuers(Supplier<List<String>> ids, Prometheus prometheus, Clock clock) {
    this.ids = ids;
    this.prometheus = prometheus;
    this.clock = clock;
  }

  IssuerList read() {
    List<String> issuers = ids.get();
    Instant at = clock.instant();
    Optional<List<Series>> switchUp = prometheus.await(prometheus.now(SWITCH_UP));
    Now now = Now.NOTHING;
    Map<String, List<Point>> history = Map.of();
    Optional<Map<String, Outages>> outages = Optional.empty();
    // Without the first answer there is no use in asking the rest.
    if (switchUp.isPresent()) {
      boolean answers =
          switchUp.get().stream()
              .anyMatch(series -> series.samples().stream().anyMatch(s -> s.value() == 1));
      // The queries for a time that is past work while the switch is down.
      Instant end =
          Instant.ofEpochSecond(at.getEpochSecond() / STEP.toSeconds() * STEP.toSeconds());
      Call historyCall = prometheus.over(IssuerFigures.P99, end.minus(HISTORY), end, STEP);
      if (answers) {
        now = now();
      }
      history = history(issuers, prometheus.await(historyCall), end);
      outages = outagesOfTheDay(at, end);
    }
    List<Issuer> items = new ArrayList<>();
    for (String id : issuers) {
      items.add(
          issuer(
              id,
              now,
              history.getOrDefault(id, List.of()),
              outages.map(day -> day.getOrDefault(id, Outages.NONE))));
    }
    return new IssuerList(at, items);
  }

  private static Issuer issuer(String id, Now now, List<Point> history, Optional<Outages> outages) {
    IssuerNow figures = now.figures().of(id);
    Double percent = now.timeoutPercent().number(id);
    return new Issuer(
        id,
        figures.status(),
        figures.since(),
        figures.p99Ms(),
        figures.inFlight(),
        figures.pendingAdvices(),
        figures.oldestPendingSeconds(),
        now.heard().time(id),
        percent == null ? null : Math.clamp(percent, 0, 100),
        now.deadLetters().count(id),
        history,
        outages.map(Outages::newestFirst).orElse(null),
        outages.map(Outages::cut).orElse(false));
  }

  /** Empty if they can't be read now. */
  private Optional<Map<String, Outages>> outagesOfTheDay(Instant at, Instant end) {
    try {
      // Longer than a read takes, so only a fault of ours reaches it.
      if (!reading.tryLock(READ_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
        return Optional.empty();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
    try {
      Read last = kept.get();
      if (last == null || Duration.between(last.at(), at).compareTo(OUTAGES_KEPT) >= 0) {
        last =
            new Read(
                at,
                prometheus
                    .await(prometheus.over(OUTAGES, end.minus(DAY), end, STEP))
                    .map(day -> outages(day, end)));
        kept.set(last);
      }
      return last.byIssuer();
    } finally {
      reading.unlock();
    }
  }

  private Now now() {
    IssuerFigures.Calls figures = IssuerFigures.send(prometheus);
    Call heard = prometheus.now("switch_issuer_last_heard_timestamp_seconds");
    Call percent = prometheus.now(TIMEOUT_PERCENT);
    Call dead = prometheus.now("switch_reversal_advices{state=\"dead_letter\"}");
    return new Now(
        figures.await(prometheus),
        IssuerValues.of(prometheus.await(heard)),
        IssuerValues.of(prometheus.await(percent)),
        IssuerValues.of(prometheus.await(dead)));
  }

  /** A point for every step of the 15 minutes, null where nothing was measured. */
  private static Map<String, List<Point>> history(
      List<String> issuers, Optional<List<Series>> answer, Instant end) {
    Map<String, List<Point>> history = new HashMap<>();
    if (answer.isEmpty()) {
      return history;
    }
    Map<String, Map<Instant, Double>> measured = byTime(answer.get());
    for (String issuer : issuers) {
      Map<Instant, Double> values = measured.getOrDefault(issuer, Map.of());
      List<Point> points = new ArrayList<>();
      for (Instant at = end.minus(HISTORY); !at.isAfter(end); at = at.plus(STEP)) {
        Double value = values.get(at);
        points.add(new Point(at, value == null || !Double.isFinite(value) ? null : value * 1000));
      }
      history.put(issuer, points);
    }
    return history;
  }

  /**
   * An outage is a run of zeros. A time without a sample is not one: it ends a run, as the switch
   * was not there to say.
   */
  private static Map<String, Outages> outages(List<Series> answer, Instant end) {
    Map<String, Outages> outages = new HashMap<>();
    byTime(answer)
        .forEach((issuer, values) -> {
          Instant start = end.minus(DAY);
          List<Outage> found = new ArrayList<>();
          Instant open = null;
          for (Instant at = start; !at.isAfter(end); at = at.plus(STEP)) {
            Double value = values.get(at);
            boolean down = value != null && value == 0;
            if (down && open == null) {
              open = at;
            } else if (!down && open != null) {
              found.add(new Outage(open, at, open.equals(start)));
              open = null;
            }
          }
          if (open != null) {
            found.add(new Outage(open, null, open.equals(start)));
          }
          List<Outage> newestFirst = found.reversed();
          boolean cut = newestFirst.size() > MOST_OUTAGES;
          outages.put(
              issuer,
              new Outages(
                  List.copyOf(cut ? newestFirst.subList(0, MOST_OUTAGES) : newestFirst), cut));
        });
    return outages;
  }

  private static Map<String, Map<Instant, Double>> byTime(List<Series> answer) {
    Map<String, Map<Instant, Double>> byIssuer = new HashMap<>();
    for (Series series : answer) {
      String issuer = series.labels().get("issuer");
      if (issuer != null) {
        Map<Instant, Double> values = byIssuer.computeIfAbsent(issuer, i -> new HashMap<>());
        for (Sample sample : series.samples()) {
          values.put(sample.at(), sample.value());
        }
      }
    }
    return byIssuer;
  }
}
