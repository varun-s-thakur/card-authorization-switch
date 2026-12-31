package cardswitch.admin;

import static cardswitch.admin.ScriptedPrometheus.range;
import static cardswitch.admin.ScriptedPrometheus.result;
import static cardswitch.admin.ScriptedPrometheus.series;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.admin.Answers.Issuer;
import cardswitch.admin.Answers.IssuerList;
import cardswitch.admin.Answers.IssuerStatus;
import cardswitch.admin.Answers.Outage;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class IssuersTest {

  private static final Instant NOW = Instant.parse("2026-12-30T12:00:07Z");
  private static final Instant END = Instant.parse("2026-12-30T12:00:00Z");
  private static final Instant DAY_AGO = END.minus(Duration.ofHours(24));

  private static final String SWITCH_UP = "up{job=\"switch\"}";
  private static final String ISSUER_UP = "switch_issuer_up";
  private static final String SINCE = "switch_issuer_state_since_timestamp_seconds";
  private static final String HEARD = "switch_issuer_last_heard_timestamp_seconds";
  private static final String IN_FLIGHT = "switch_in_flight";
  private static final String PENDING = "switch_reversal_advices{state=\"pending\"}";
  private static final String DEAD = "switch_reversal_advices{state=\"dead_letter\"}";
  private static final String OLDEST = "switch_reversal_advice_oldest_age_seconds";
  private static final String P99 =
      "histogram_quantile(0.99, sum by (le, issuer)"
          + " (rate(switch_issuer_answer_seconds_bucket[1m])))";
  private static final String TIMEOUTS =
      "sum by (issuer) (increase(switch_answer_timeouts_total{kind=\"authorization\"}[5m]))";
  private static final String PERCENT =
      "100 * "
          + TIMEOUTS
          + " / ("
          + TIMEOUTS
          + " + sum by (issuer) (increase(switch_issuer_answer_seconds_count[5m])))";
  private static final String OUTAGES = "min_over_time(switch_issuer_up[15s])";

  private final ApiFile api = new ApiFile();
  private final MovableClock clock = new MovableClock();
  private ScriptedPrometheus server;
  private Prometheus prometheus;
  private Issuers issuers;

  @BeforeEach
  void start() throws IOException {
    server = new ScriptedPrometheus();
    prometheus = new Prometheus(server.address());
    issuers = new Issuers(() -> List.of("BANK_A"), prometheus, clock);
    server.now(SWITCH_UP, result(series(null, "1")));
    server.now(ISSUER_UP, result(series("BANK_A", "1")));
  }

  @AfterEach
  void stop() {
    prometheus.close();
    server.close();
  }

  private Issuer bankA() {
    IssuerList list = issuers.read();
    api.check("/api/issuers", 200, "application/json", ApiFile.JSON.writeValueAsString(list));
    return list.items().getFirst();
  }

  @Test
  void anUpIssuer_hasItsFigures() {
    server.now(SINCE, result(series("BANK_A", "1.79E9")));
    server.now(HEARD, result(series("BANK_A", "1.7900000015E9")));
    server.now(IN_FLIGHT, result(series("BANK_A", "3")));
    server.now(P99, result(series("BANK_A", "0.018")));
    server.now(PERCENT, result(series("BANK_A", "2.5")));
    server.now(PENDING, result(series("BANK_A", "4")));
    server.now(DEAD, result(series("BANK_A", "1")));
    server.now(OLDEST, result(series("BANK_A", "12.5")));

    Issuer issuer = bankA();

    assertThat(issuer.status()).isEqualTo(IssuerStatus.UP);
    assertThat(issuer.since()).isEqualTo(Instant.ofEpochSecond(1_790_000_000));
    assertThat(issuer.lastHeardAt()).isEqualTo(Instant.ofEpochMilli(1_790_000_001_500L));
    assertThat(issuer.inFlight()).isEqualTo(3);
    assertThat(issuer.p99Ms()).isEqualTo(18.0);
    assertThat(issuer.timeoutPercent()).isEqualTo(2.5);
    assertThat(issuer.pendingAdvices()).isEqualTo(4);
    assertThat(issuer.deadLetters()).isEqualTo(1);
    assertThat(issuer.oldestPendingSeconds()).isEqualTo(12.5);
  }

  @Test
  void aDownIssuer_isDown() {
    server.now(ISSUER_UP, result(series("BANK_A", "0")));

    assertThat(bankA().status()).isEqualTo(IssuerStatus.DOWN);
  }

  /** NaN and no series are both nothing: before the first answer, or with no purchases. */
  @Test
  void nanAndNoSeries_areNull() {
    server.now(HEARD, result(series("BANK_A", "NaN")));
    server.now(P99, result(series("BANK_A", "NaN")));
    server.now(PERCENT, result(series("BANK_A", "+Inf")));

    Issuer issuer = bankA();

    assertThat(issuer.lastHeardAt()).isNull();
    assertThat(issuer.p99Ms()).isNull();
    assertThat(issuer.timeoutPercent()).isNull();
    assertThat(issuer.since()).isNull();
    assertThat(issuer.pendingAdvices()).isNull();
  }

  @Test
  void anIssuerWithoutASeries_isUnknown() {
    server.now(ISSUER_UP, result());

    assertThat(bankA().status()).isEqualTo(IssuerStatus.UNKNOWN);
  }

  /** The day can be read, but holds nothing of this issuer. The other one was up all day. */
  @Test
  void theOutagesOfAnIssuerWithoutASample_areNull() {
    issuers = new Issuers(() -> List.of("BANK_A", "BANK_B"), prometheus, clock);
    server.over(OUTAGES, (start, end) -> result(range("BANK_B", upAllDay())));

    assertThat(bankA().outages()).isNull();
    assertThat(issuers.read().items().getLast().outages()).isEmpty();
  }

  /** Nobody knows, even though Prometheus still holds the last values. */
  @Test
  void whileTheSwitchDoesNotAnswer_everyIssuerIsUnknown() {
    server.now(SWITCH_UP, result(series(null, "0")));
    server.now(PENDING, result(series("BANK_A", "4")));

    Issuer issuer = bankA();

    assertThat(issuer.status()).isEqualTo(IssuerStatus.UNKNOWN);
    assertThat(issuer.pendingAdvices()).isNull();
    assertThat(server.asked(ISSUER_UP)).isZero();
    assertThat(server.asked(OUTAGES)).isEqualTo(1);
  }

  @Test
  void whenPrometheusFails_theAnswerIsUnknownAndEmpty_andNothingElseIsAsked() {
    server.status(500);

    Issuer issuer = bankA();

    assertThat(issuer.status()).isEqualTo(IssuerStatus.UNKNOWN);
    assertThat(issuer.p99History()).isEmpty();
    assertThat(issuer.outages()).isNull();
    assertThat(server.asked(P99)).isZero();
  }

  /** "No outage" would be a guess. The failure is kept too, so a slow Prometheus is asked once. */
  @Test
  void whenOnlyTheDayCantBeRead_theOutagesAreNull_for15Seconds() {
    server.fail(OUTAGES);

    Issuer issuer = bankA();
    clock.advance(Duration.ofSeconds(14));
    bankA();

    assertThat(issuer.status()).isEqualTo(IssuerStatus.UP);
    assertThat(issuer.outages()).isNull();
    assertThat(server.asked(OUTAGES)).isEqualTo(1);
    clock.advance(Duration.ofSeconds(1));
    bankA();
    assertThat(server.asked(OUTAGES)).isEqualTo(2);
  }

  @Test
  void requestsAtTheSameTime_readTheDayOnce() throws Exception {
    server.delay(Duration.ofMillis(200));
    outages(upAllDay());

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<IssuerList>> answers = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        answers.add(threads.submit(() -> issuers.read()));
      }
      for (Future<IssuerList> answer : answers) {
        assertThat(answer.get().items().getFirst().outages()).isEmpty();
      }
    }

    assertThat(server.asked(OUTAGES)).isEqualTo(1);
  }

  @Test
  void aSlowAnswer_isGivenUpAfterTwoSeconds() {
    server.delay(Duration.ofSeconds(10));

    // Waited for, it would be UP.
    assertThat(bankA().status()).isEqualTo(IssuerStatus.UNKNOWN);
  }

  @Test
  void theHistory_has61Points_withNullWhereNothingWasMeasured() {
    server.over(
        P99,
        (start, end) ->
            result(
                range(
                    "BANK_A", Map.of(start, "0.01", start.plusSeconds(15), "NaN", end, "0.025"))));

    var history = bankA().p99History();

    assertThat(history).hasSize(61);
    assertThat(history.getFirst().at()).isEqualTo(END.minus(Duration.ofMinutes(15)));
    assertThat(history.getFirst().value()).isEqualTo(10.0);
    assertThat(history.get(1).value()).isNull();
    assertThat(history.get(2).value()).isNull();
    assertThat(history.getLast().at()).isEqualTo(END);
    assertThat(history.getLast().value()).isEqualTo(25.0);
  }

  /** The samples of a day in which the issuer is up but for what the test puts in. */
  private static Map<Instant, String> upAllDay() {
    Map<Instant, String> day = new HashMap<>();
    for (Instant at = DAY_AGO; !at.isAfter(END); at = at.plusSeconds(15)) {
      day.put(at, "1");
    }
    return day;
  }

  private void outages(Map<Instant, String> day) {
    server.over(OUTAGES, (start, end) -> result(range("BANK_A", day)));
  }

  @Test
  void outages_areRunsOfZeros_newestFirst() {
    Map<Instant, String> day = upAllDay();
    // From before the 24 hours.
    day.put(DAY_AGO, "0");
    day.put(DAY_AGO.plusSeconds(15), "0");
    // One that ended.
    day.put(DAY_AGO.plusSeconds(600), "0");
    // One that goes on.
    day.put(END.minusSeconds(15), "0");
    day.put(END, "0");
    outages(day);

    Issuer issuer = bankA();

    assertThat(issuer.outages())
        .containsExactly(
            new Outage(END.minusSeconds(15), null, false),
            new Outage(DAY_AGO.plusSeconds(600), DAY_AGO.plusSeconds(615), false),
            new Outage(DAY_AGO, DAY_AGO.plusSeconds(30), true));
    assertThat(issuer.outagesCut()).isFalse();
  }

  /** A time without a sample is one where the switch was not there to say. */
  @Test
  void aGap_isNoOutage_andEndsOne() {
    Map<Instant, String> day = upAllDay();
    day.remove(DAY_AGO.plusSeconds(300));
    day.put(DAY_AGO.plusSeconds(600), "0");
    day.remove(DAY_AGO.plusSeconds(615));
    day.put(DAY_AGO.plusSeconds(630), "0");
    outages(day);

    assertThat(bankA().outages())
        .containsExactly(
            new Outage(DAY_AGO.plusSeconds(630), DAY_AGO.plusSeconds(645), false),
            new Outage(DAY_AGO.plusSeconds(600), DAY_AGO.plusSeconds(615), false));
  }

  private static Map<Instant, String> outagesOf(int count) {
    Map<Instant, String> day = upAllDay();
    for (int i = 0; i < count; i++) {
      day.put(DAY_AGO.plusSeconds(60L * i + 30), "0");
    }
    return day;
  }

  @Test
  void aHundredOutages_areAllShown() {
    outages(outagesOf(100));

    Issuer issuer = bankA();

    assertThat(issuer.outages()).hasSize(100);
    assertThat(issuer.outagesCut()).isFalse();
  }

  @Test
  void ofAHundredAndOneOutages_theOldestIsLeftOut_andItSaysSo() {
    outages(outagesOf(101));

    Issuer issuer = bankA();

    assertThat(issuer.outages()).hasSize(100);
    assertThat(issuer.outagesCut()).isTrue();
    assertThat(issuer.outages().getLast().from()).isEqualTo(DAY_AGO.plusSeconds(90));
  }

  @Test
  void theOutages_areKeptFor15Seconds() {
    outages(upAllDay());
    bankA();
    clock.advance(Duration.ofSeconds(14));
    bankA();
    assertThat(server.asked(OUTAGES)).isEqualTo(1);

    clock.advance(Duration.ofSeconds(1));
    bankA();

    assertThat(server.asked(OUTAGES)).isEqualTo(2);
  }

  private static final class MovableClock extends Clock {

    private volatile Instant now = NOW;

    void advance(Duration time) {
      now = now.plus(time);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
