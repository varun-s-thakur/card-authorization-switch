package cardswitch.admin;

import cardswitch.admin.Answers.Issuer;
import cardswitch.admin.Answers.IssuerList;
import cardswitch.admin.Answers.IssuerStatus;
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
  private static final String P99 =
      "histogram_quantile(0.99, sum by (le, issuer)"
          + " (rate(switch_issuer_answer_seconds_bucket[1m])))";
  private static final String TIMEOUTS =
      "sum by (issuer) (increase(switch_answer_timeouts_total{kind=\"authorization\"}[5m]))";
  private static final String TIMEOUT_PERCENT =
      "100 * "
          + TIMEOUTS
          + " / ("
          + TIMEOUTS
          + " + sum by (issuer) (increase(switch_issuer_answer_seconds_count[5m])))";
  private static final String ISSUER_UP = "switch_issuer_up";
  private static final String OUTAGES = "min_over_time(switch_issuer_up[15s])";

  /** The values of one query by issuer. */
  private record Values(Map<String, Double> byIssuer) {

    static final Values NONE = new Values(Map.of());

    /** Null for no series, {@code NaN} or an infinite value. */
    Double number(String issuerId) {
      Double value = byIssuer.get(issuerId);
      return value == null || !Double.isFinite(value) ? null : value;
    }

    Long count(String issuerId) {
      Double value = number(issuerId);
      return value == null ? null : Math.round(value);
    }

    Instant time(String issuerId) {
      Double value = number(issuerId);
      return value == null ? null : Instant.ofEpochMilli(Math.round(value * 1000));
    }
  }

  /** What holds for the issuers now; nothing of it while the switch does not answer. */
  private record Now(
      Values up,
      Values since,
      Values heard,
      Values inFlight,
      Values p99,
      Values timeoutPercent,
      Values pending,
      Values deadLetters,
      Values oldestPending) {

    static final Now NOTHING =
        new Now(
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE,
            Values.NONE);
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
      Call historyCall = prometheus.over(P99, end.minus(HISTORY), end, STEP);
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
    Double up = now.up().number(id);
    IssuerStatus status =
        up == null ? IssuerStatus.UNKNOWN : up == 1 ? IssuerStatus.UP : IssuerStatus.DOWN;
    Double p99 = now.p99().number(id);
    Long inFlight = now.inFlight().count(id);
    Double percent = now.timeoutPercent().number(id);
    return new Issuer(
        id,
        status,
        up == null ? null : now.since().time(id),
        p99 == null ? null : p99 * 1000,
        now.pending().count(id),
        now.heard().time(id),
        inFlight == null ? null : Math.toIntExact(inFlight),
        percent == null ? null : Math.clamp(percent, 0, 100),
        now.deadLetters().count(id),
        now.oldestPending().number(id),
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

  /** All at once, so that a slow Prometheus costs 2 s and not 2 s for each. */
  private Now now() {
    Call up = prometheus.now(ISSUER_UP);
    Call since = prometheus.now("switch_issuer_state_since_timestamp_seconds");
    Call heard = prometheus.now("switch_issuer_last_heard_timestamp_seconds");
    Call inFlight = prometheus.now("switch_in_flight");
    Call p99 = prometheus.now(P99);
    Call percent = prometheus.now(TIMEOUT_PERCENT);
    Call pending = prometheus.now("switch_reversal_advices{state=\"pending\"}");
    Call dead = prometheus.now("switch_reversal_advices{state=\"dead_letter\"}");
    Call oldest = prometheus.now("switch_reversal_advice_oldest_age_seconds");
    return new Now(
        values(up),
        values(since),
        values(heard),
        values(inFlight),
        values(p99),
        values(percent),
        values(pending),
        values(dead),
        values(oldest));
  }

  private Values values(Call call) {
    Map<String, Double> byIssuer = new HashMap<>();
    for (Series series : prometheus.await(call).orElse(List.of())) {
      String issuer = series.labels().get("issuer");
      if (issuer != null && !series.samples().isEmpty()) {
        byIssuer.put(issuer, series.samples().getLast().value());
      }
    }
    return new Values(byIssuer);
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
