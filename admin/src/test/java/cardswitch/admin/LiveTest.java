package cardswitch.admin;

import static cardswitch.admin.ScriptedPrometheus.range;
import static cardswitch.admin.ScriptedPrometheus.result;
import static cardswitch.admin.ScriptedPrometheus.series;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.admin.Answers.History;
import cardswitch.admin.Answers.IssuerNow;
import cardswitch.admin.Answers.IssuerStatus;
import cardswitch.admin.Answers.Snapshot;
import cardswitch.admin.Answers.SwitchStatus;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class LiveTest {

  private static final Instant NOW = Instant.parse("2026-12-30T12:00:07.250Z");
  private static final Instant END = Instant.parse("2026-12-30T12:00:05Z");

  private static final String SWITCH_UP = "up{job=\"switch\"}";
  private static final String TPS = "sum(rate(switch_authorizations_seconds_count[30s]))";
  private static final String P50 =
      "histogram_quantile(0.5, sum by (le) (rate(switch_authorizations_seconds_bucket[1m])))";
  private static final String P99 =
      "histogram_quantile(0.99, sum by (le) (rate(switch_authorizations_seconds_bucket[1m])))";
  private static final String TIMEOUTS =
      "sum(increase(switch_answer_timeouts_total{kind=\"authorization\"}[1m]))";
  private static final String PENDING = "switch_reversal_advices{state=\"pending\"}";
  private static final String DEAD = "switch_reversal_advices{state=\"dead_letter\"}";
  private static final String OLDEST = "switch_reversal_advice_oldest_age_seconds";

  private final ApiFile api = new ApiFile();
  private final AtomicReference<Supplier<List<String>>> ids =
      new AtomicReference<>(() -> List.of("BANK_A", "BANK_B"));
  private ScriptedPrometheus server;
  private Prometheus prometheus;
  private Live live;

  @BeforeEach
  void start() throws IOException {
    server = new ScriptedPrometheus();
    prometheus = new Prometheus(server.address());
    live = new Live(() -> ids.get().get(), prometheus, Clock.fixed(NOW, ZoneOffset.UTC));
    server.now(SWITCH_UP, result(series(null, "1")));
  }

  @AfterEach
  void stop() {
    prometheus.close();
    server.close();
  }

  private Snapshot snapshot() {
    Snapshot snapshot = live.snapshot();
    assertThat(
            api.errors("#/components/schemas/Snapshot", ApiFile.JSON.writeValueAsString(snapshot)))
        .isEmpty();
    return snapshot;
  }

  private History history() {
    History history = live.history();
    assertThat(api.errors("#/components/schemas/History", ApiFile.JSON.writeValueAsString(history)))
        .isEmpty();
    return history;
  }

  @Test
  void aSnapshot_hasTheFiguresOfTheSwitchAndOfEachIssuer() {
    server.now(TPS, result(series(null, "412.4")));
    server.now(P50, result(series(null, "0.008")));
    server.now(P99, result(series(null, "0.018")));
    server.now(TIMEOUTS, result(series(null, "1.09")));
    server.now("switch_issuer_up", result(series("BANK_A", "1"), series("BANK_B", "0")));
    server.now(
        "switch_issuer_state_since_timestamp_seconds",
        result(series("BANK_A", "1.79E9"), series("BANK_B", "1.790000060E9")));
    server.now("switch_in_flight", result(series("BANK_A", "20"), series("BANK_B", "3")));
    server.now(PENDING, result(series("BANK_A", "0"), series("BANK_B", "37")));
    server.now(DEAD, result(series("BANK_A", "1"), series("BANK_B", "2")));
    server.now(OLDEST, result(series("BANK_A", "0"), series("BANK_B", "130.5")));

    Snapshot snapshot = snapshot();

    assertThat(snapshot.at()).isEqualTo(NOW);
    assertThat(snapshot.switchStatus()).isEqualTo(SwitchStatus.UP);
    assertThat(snapshot.tps()).isEqualTo(412.4);
    assertThat(snapshot.p50Ms()).isEqualTo(8.0);
    assertThat(snapshot.p99Ms()).isEqualTo(18.0);
    assertThat(snapshot.timeoutsPerMinute()).isEqualTo(1.09);
    assertThat(snapshot.inFlight()).isEqualTo(23);
    assertThat(snapshot.pendingAdvices()).isEqualTo(37);
    assertThat(snapshot.deadLetters()).isEqualTo(3);
    assertThat(snapshot.issuers())
        .containsExactly(
            new IssuerNow(
                "BANK_A", IssuerStatus.UP, Instant.ofEpochSecond(1_790_000_000), null, 20, 0L, 0.0),
            new IssuerNow(
                "BANK_B",
                IssuerStatus.DOWN,
                Instant.ofEpochSecond(1_790_000_060),
                null,
                3,
                37L,
                130.5));
  }

  /** NaN and no series are both nothing; a total with a part that is unknown is unknown. */
  @Test
  void whatIsNotMeasured_isNull() {
    server.now(P99, result(series(null, "NaN")));
    server.now(PENDING, result(series("BANK_A", "4"), series("BANK_B", "NaN")));

    Snapshot snapshot = snapshot();

    assertThat(snapshot.tps()).isNull();
    assertThat(snapshot.p99Ms()).isNull();
    assertThat(snapshot.pendingAdvices()).isNull();
    assertThat(snapshot.inFlight()).isNull();
    assertThat(snapshot.issuers()).extracting(IssuerNow::status).containsOnly(IssuerStatus.UNKNOWN);
  }

  /** An issuer added to the database is new to the switch until its next start. */
  @Test
  void aTotal_isNull_whileAnIssuerHasNoSeries() {
    server.now("switch_in_flight", result(series("BANK_A", "4")));
    server.now(PENDING, result(series("BANK_A", "4")));
    server.now(DEAD, result(series("BANK_A", "0"), series("BANK_B", "0")));

    Snapshot snapshot = snapshot();

    assertThat(snapshot.inFlight()).isNull();
    assertThat(snapshot.pendingAdvices()).isNull();
    assertThat(snapshot.deadLetters()).isZero();
  }

  /** Prometheus could still work out a rate of the samples of before: it is not asked for one. */
  @Test
  void aSwitchThatDoesNotAnswer_isDown_andNothingElseIsAsked() {
    server.now(SWITCH_UP, result(series(null, "0")));
    server.now(TPS, result(series(null, "412")));

    Snapshot snapshot = snapshot();

    assertThat(snapshot.switchStatus()).isEqualTo(SwitchStatus.DOWN);
    assertThat(snapshot.tps()).isNull();
    assertThat(snapshot.issuers())
        .extracting(IssuerNow::id, IssuerNow::status)
        .containsExactly(
            org.assertj.core.api.Assertions.tuple("BANK_A", IssuerStatus.UNKNOWN),
            org.assertj.core.api.Assertions.tuple("BANK_B", IssuerStatus.UNKNOWN));
    assertThat(server.asked(TPS)).isZero();
  }

  @Test
  void withoutPrometheus_everythingIsUnknown_andItComesBack() {
    server.now(TPS, result(series(null, "5")));
    server.status(500);

    Snapshot down = snapshot();
    History none = history();
    server.status(200);
    Snapshot back = snapshot();

    assertThat(down.switchStatus()).isEqualTo(SwitchStatus.UNKNOWN);
    assertThat(down.tps()).isNull();
    assertThat(down.issuers()).hasSize(2);
    assertThat(none.tps()).isEmpty();
    assertThat(none.p99Ms()).isEmpty();
    assertThat(back.switchStatus()).isEqualTo(SwitchStatus.UP);
    assertThat(back.tps()).isEqualTo(5.0);
  }

  /** No series for the scrape itself: nobody can say that the switch is down. */
  @Test
  void withoutAScrapeSeries_theSwitchIsUnknown() {
    server.now(SWITCH_UP, result());

    assertThat(snapshot().switchStatus()).isEqualTo(SwitchStatus.UNKNOWN);
  }

  @Test
  void theHistory_has181Points_withNullWhereNothingWasMeasured() {
    Instant start = END.minus(Duration.ofMinutes(15));
    server.over(TPS, (from, to) -> result(range(null, Map.of(from, "1", to, "3"))));
    server.over(P99, (from, to) -> result(range(null, Map.of(from, "0.02", to, "NaN"))));

    History history = history();

    assertThat(history.tps()).hasSize(181);
    assertThat(history.tps().getFirst().at()).isEqualTo(start);
    assertThat(history.tps().getFirst().value()).isEqualTo(1.0);
    assertThat(history.tps().get(1).value()).isNull();
    assertThat(history.tps().getLast().at()).isEqualTo(END);
    assertThat(history.tps().getLast().value()).isEqualTo(3.0);
    assertThat(history.p99Ms().getFirst().value()).isEqualTo(20.0);
    assertThat(history.p99Ms().getLast().value()).isNull();
  }

  @Test
  void whenTheDatabaseFails_theNamesOfBeforeStay() {
    snapshot();
    ids.set(() -> {
      throw new IllegalStateException("no database");
    });

    assertThat(snapshot().issuers()).extracting(IssuerNow::id).containsExactly("BANK_A", "BANK_B");
  }

  /**
   * A read that hangs holds up a snapshot for 1 s at most, and its answer is used when it comes.
   */
  @Test
  void aSlowDatabase_holdsUpNoSnapshotForLong() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    ids.set(() -> {
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return List.of("BANK_C");
    });

    Snapshot waiting = snapshot();
    release.countDown();
    Snapshot after = snapshot();

    assertThat(waiting.issuers()).isEmpty();
    assertThat(after.issuers()).extracting(IssuerNow::id).containsExactly("BANK_C");
  }
}
