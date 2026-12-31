package cardswitch.admin;

import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import cardswitch.admin.Answers.History;
import cardswitch.admin.Answers.IssuerNow;
import cardswitch.admin.Answers.Point;
import cardswitch.admin.Answers.Snapshot;
import cardswitch.admin.Answers.SwitchStatus;
import cardswitch.admin.Prometheus.Call;
import cardswitch.admin.Prometheus.Sample;
import cardswitch.admin.Prometheus.Series;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The figures of the stream (docs/design.md section 46), from the metrics; which issuers there are
 * comes from the database. What can't be read is null or unknown, never a guess and never a figure
 * of before.
 *
 * <p>Only the reader thread of {@link Streams} calls it, so nothing in it is guarded.
 */
final class Live {

  private static final System.Logger LOG = System.getLogger(Live.class.getName());

  private static final Duration STEP = Duration.ofSeconds(5);
  private static final Duration HISTORY = Duration.ofMinutes(15);
  // Longer than the database may take for this would hold up a snapshot.
  private static final Duration IDS_WAIT = Duration.ofSeconds(1);

  private static final String SWITCH_UP = "up{job=\"switch\"}";
  private static final String TPS = "sum(rate(switch_authorizations_seconds_count[30s]))";
  private static final String P50 = quantile("0.5");
  private static final String P99 = quantile("0.99");
  private static final String TIMEOUTS =
      "sum(increase(switch_answer_timeouts_total{kind=\"authorization\"}[1m]))";
  private static final String DEAD = "switch_reversal_advices{state=\"dead_letter\"}";

  private final Supplier<List<String>> ids;
  private final Prometheus prometheus;
  private final Clock clock;
  // The issuers as last read. They are names and not figures: the switch reads them once, at its
  // start, so the names of a minute ago are still right.
  private List<String> known = List.of();
  private FutureTask<List<String>> reading;

  Live(Supplier<List<String>> ids, Prometheus prometheus, Clock clock) {
    this.ids = ids;
    this.prometheus = prometheus;
    this.clock = clock;
  }

  private static String quantile(String of) {
    return "histogram_quantile("
        + of
        + ", sum by (le) (rate(switch_authorizations_seconds_bucket[1m])))";
  }

  Snapshot snapshot() {
    List<String> issuers = issuerIds();
    Instant at = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    SwitchStatus status = status(prometheus.await(prometheus.now(SWITCH_UP)));
    // While the switch is down Prometheus can still work out rates of the samples of before.
    if (status != SwitchStatus.UP) {
      return new Snapshot(
          at, status, null, null, null, null, null, null, null, of(issuers, IssuerFigures.NONE));
    }
    Call tps = prometheus.now(TPS);
    Call p50 = prometheus.now(P50);
    Call p99 = prometheus.now(P99);
    Call timeouts = prometheus.now(TIMEOUTS);
    Call dead = prometheus.now(DEAD);
    IssuerFigures figures = IssuerFigures.send(prometheus).await(prometheus);
    return new Snapshot(
        at,
        status,
        single(prometheus.await(tps), 1),
        single(prometheus.await(p50), 1000),
        single(prometheus.await(p99), 1000),
        figures.inFlight().total(issuers),
        single(prometheus.await(timeouts), 1),
        figures.pending().total(issuers),
        IssuerValues.of(prometheus.await(dead)).total(issuers),
        of(issuers, figures));
  }

  /** The last 15 minutes, a point every 5 s. A list is empty if it can't be read. */
  History history() {
    Instant end =
        Instant.ofEpochSecond(
            clock.instant().getEpochSecond() / STEP.toSeconds() * STEP.toSeconds());
    Instant start = end.minus(HISTORY);
    Call tps = prometheus.over(TPS, start, end, STEP);
    Call p50 = prometheus.over(P50, start, end, STEP);
    Call p99 = prometheus.over(P99, start, end, STEP);
    return new History(
        points(prometheus.await(tps), start, end, 1),
        points(prometheus.await(p50), start, end, 1000),
        points(prometheus.await(p99), start, end, 1000));
  }

  private static List<IssuerNow> of(List<String> issuers, IssuerFigures figures) {
    return issuers.stream().map(figures::of).toList();
  }

  private static SwitchStatus status(Optional<List<Series>> up) {
    if (up.isEmpty() || up.get().isEmpty()) {
      return SwitchStatus.UNKNOWN;
    }
    boolean answers =
        up.get().stream()
            .anyMatch(series -> series.samples().stream().anyMatch(s -> s.value() == 1));
    return answers ? SwitchStatus.UP : SwitchStatus.DOWN;
  }

  /** The value of a query that gives one series, times {@code factor}, or null. */
  private static Double single(Optional<List<Series>> answer, double factor) {
    if (answer.isEmpty() || answer.get().isEmpty() || answer.get().getFirst().samples().isEmpty()) {
      return null;
    }
    return finite(answer.get().getFirst().samples().getLast().value(), factor);
  }

  private static Double finite(Double value, double factor) {
    return value == null || !Double.isFinite(value) ? null : value * factor;
  }

  private static List<Point> points(
      Optional<List<Series>> answer, Instant start, Instant end, double factor) {
    if (answer.isEmpty()) {
      return List.of();
    }
    Map<Instant, Double> measured = new HashMap<>();
    for (Series series : answer.get()) {
      for (Sample sample : series.samples()) {
        measured.put(sample.at(), sample.value());
      }
    }
    List<Point> points = new ArrayList<>();
    for (Instant at = start; !at.isAfter(end); at = at.plus(STEP)) {
      points.add(new Point(at, finite(measured.get(at), factor)));
    }
    return List.copyOf(points);
  }

  /** One read at a time. One that takes too long goes on, and a later snapshot gets its answer. */
  private List<String> issuerIds() {
    if (reading == null) {
      FutureTask<List<String>> next = new FutureTask<>(ids::get);
      Thread.ofVirtual().name("stream-issuers").start(next);
      // Only once it runs: one whose thread did not start would be waited for for ever.
      reading = next;
    }
    try {
      known = reading.get(IDS_WAIT.toMillis(), MILLISECONDS);
      reading = null;
    } catch (TimeoutException e) {
      LOG.log(WARNING, "event=stream_issuers_unreadable error=timeout");
    } catch (ExecutionException e) {
      reading = null;
      // The class only: the message can hold what the database says.
      LOG.log(
          WARNING,
          "event=stream_issuers_unreadable error=" + e.getCause().getClass().getSimpleName());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return known;
  }
}
