package cardswitch.server;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.ResponseCode;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.ToDoubleFunction;
import java.util.function.ToLongFunction;

/**
 * The metrics of the switch and their names (docs/design.md section 39). The parts count for
 * themselves, and this reads their counts when it is asked. The two things it does on the path of a
 * message are to time an authorization and the issuer's part of it.
 *
 * <p>Every label has a small set of values that the switch or its operator fixed: response codes,
 * issuer IDs and a few words. Nothing that a peer sends becomes a label.
 *
 * <p>The methods that add meters are for the start, on one thread.
 */
final class SwitchMetrics {

  /** The {@code rc} of an authorization that the switch did not answer. */
  private static final String NO_ANSWER = "none";

  /** Where the buckets of the latency end. The longest wait for an issuer is 10 s. */
  private static final Duration[] BUCKETS =
      new Duration[] {
        Duration.ofMillis(1),
        Duration.ofMillis(2),
        Duration.ofMillis(5),
        Duration.ofMillis(10),
        Duration.ofMillis(25),
        Duration.ofMillis(50),
        Duration.ofMillis(100),
        Duration.ofMillis(250),
        Duration.ofMillis(500),
        Duration.ofSeconds(1),
        Duration.ofMillis(2500),
        Duration.ofSeconds(5),
        Duration.ofSeconds(10),
        Duration.ofSeconds(15),
        Duration.ofSeconds(25)
      };

  private final PrometheusMeterRegistry registry =
      new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

  // All made here, so that the path of a message looks nothing up in the registry.
  private final Map<ResponseCode, Timer> answered = new EnumMap<>(ResponseCode.class);
  private final Timer unanswered = authorizations(NO_ANSWER);

  // The registry holds what it reads only weakly. Without this a value would vanish, or become NaN,
  // at some later garbage collection.
  private final List<Object> held = new ArrayList<>();

  SwitchMetrics() {
    for (ResponseCode code : ResponseCode.values()) {
      answered.put(code, authorizations(code.code()));
    }
  }

  /** For a part that brings its own meters, such as the pool. */
  MeterRegistry registry() {
    return registry;
  }

  /** Everything in the text format of Prometheus. */
  String scrape() {
    return registry.scrape();
  }

  /** The same authorizer, with each call counted by the code of its answer and timed. */
  AcquirerHandler.Authorizer timed(AcquirerHandler.Authorizer authorizer) {
    return (connectionId, request, transmittedAt) -> {
      long start = System.nanoTime();
      Optional<IsoMessage> answer = Optional.empty();
      try {
        answer = authorizer.authorize(connectionId, request, transmittedAt);
        return answer;
      } finally {
        answer
            .flatMap(IsoMessage::responseCode)
            .map(answered::get)
            .orElse(unanswered)
            .record(System.nanoTime() - start, NANOSECONDS);
      }
    };
  }

  /** Times the answers of these issuers. An answer of another one would be a fault of ours. */
  IssuerLink.AnswerTimes answerTimes(List<String> issuerIds) {
    Map<String, Timer> timers = new HashMap<>();
    for (String issuerId : issuerIds) {
      timers.put(
          issuerId,
          Timer.builder("switch.issuer.answer")
              .description("From the send of a purchase to the issuer until its answer")
              .tag("issuer", issuerId)
              .serviceLevelObjectives(BUCKETS)
              .register(registry));
    }
    Map<String, Timer> fixed = Map.copyOf(timers);
    return (issuerId, nanos) -> fixed.get(issuerId).record(nanos, NANOSECONDS);
  }

  void issuer(IssuerLink link, SafWorker worker) {
    String issuerId = link.issuerId();
    held.add(link);
    held.add(worker);
    Gauge.builder("switch.issuer.up", link, up -> up.state().up() ? 1 : 0)
        .description("1 while the issuer answers echoes, 0 while it is down")
        .tag("issuer", issuerId)
        .register(registry);
    timestamp(
        link,
        "switch.issuer.state.since.timestamp",
        "When the issuer last went up or down; the start of the switch before that",
        since -> epochSeconds(since.state().since()));
    timestamp(
        link,
        "switch.issuer.last.heard.timestamp",
        "When the issuer last gave a response that matched a request",
        heard -> heard.lastHeard().map(SwitchMetrics::epochSeconds).orElse(Double.NaN));
    Gauge.builder("switch.in.flight", link, IssuerLink::requestsInFlight)
        .description("Authorizations that hold one of the issuer's places now")
        .tag("issuer", issuerId)
        .register(registry);
    timeouts(link, issuerId, "authorization", IssuerLink::answerTimeouts);
    timeouts(link, issuerId, "reversal_advice", IssuerLink::adviceAnswerTimeouts);
    FunctionCounter.builder("switch.advice.refusals", worker, SafWorker::refusals)
        .description("Answers of the issuer that refused a reversal advice")
        .tag("issuer", issuerId)
        .register(registry);
  }

  /** The queue as {@code queue} last read it. */
  void adviceQueue(AdviceQueueMonitor queue, List<String> issuerIds, Clock clock) {
    held.add(queue);
    for (String issuerId : issuerIds) {
      advices(queue, issuerId, "pending", monitor -> monitor.pending(issuerId));
      advices(queue, issuerId, "dead_letter", monitor -> monitor.deadLetters(issuerId));
      Gauge.builder(
              "switch.reversal.advice.oldest.age",
              queue,
              monitor -> monitor.oldestPendingSeconds(issuerId, clock.instant()))
          .description("How long the oldest pending reversal advice has waited")
          .baseUnit("seconds")
          .tag("issuer", issuerId)
          .register(registry);
    }
    FunctionCounter.builder("switch.queue.read.failures", queue, AdviceQueueMonitor::failures)
        .description("Reads of the advice queue that gave nothing")
        .register(registry);
  }

  /** The count of the acquirer port, which opens after everything else. */
  void refusedConnections(LongSupplier refused) {
    held.add(refused);
    FunctionCounter.builder("switch.connections.refused", refused, LongSupplier::getAsLong)
        .description("Connections on the acquirer port that were closed at once")
        .tag("reason", "cap")
        .register(registry);
  }

  private void timestamp(
      IssuerLink link, String name, String description, ToDoubleFunction<IssuerLink> value) {
    Gauge.builder(name, link, value)
        .description(description)
        .baseUnit("seconds")
        .tag("issuer", link.issuerId())
        .register(registry);
  }

  private static double epochSeconds(Instant at) {
    return at.toEpochMilli() / 1000.0;
  }

  private Timer authorizations(String code) {
    return Timer.builder("switch.authorizations")
        .description("Authorizations by the response code they were answered with")
        .tag("rc", code)
        .serviceLevelObjectives(BUCKETS)
        .register(registry);
  }

  private void timeouts(
      IssuerLink link, String issuerId, String kind, ToLongFunction<IssuerLink> count) {
    FunctionCounter.builder("switch.answer.timeouts", link, count::applyAsLong)
        .description("Messages to the issuer that got no answer in time")
        .tag("issuer", issuerId)
        .tag("kind", kind)
        .register(registry);
  }

  private void advices(
      AdviceQueueMonitor queue,
      String issuerId,
      String state,
      ToDoubleFunction<AdviceQueueMonitor> value) {
    Gauge.builder("switch.reversal.advices", queue, value)
        .description("Reversal advices that are not done")
        .tag("issuer", issuerId)
        .tag("state", state)
        .register(registry);
  }
}
