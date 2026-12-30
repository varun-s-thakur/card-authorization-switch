package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.refusal;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import cardswitch.server.card.PanKeys;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The metrics of docs/design.md section 39, read over HTTP from the whole switch while a test
 * drives its one issuer. The clock stands still until a test moves it.
 */
@Timeout(60)
class MetricsTest {

  private static final Instant NOW = Instant.parse("2026-12-27T10:00:00Z");
  private static final Pan CARD = TestCards.generate("99000101", 16, new SplittableRandom(1));
  private static final String A = "issuer=\"BANK_A\"";

  private final TestClock clock = new TestClock(NOW);
  private final PanKeys keys = PanKeys.fromEnvironment(TestKeys.environment(1));
  private final IssuerLinkConfig linkConfig =
      TestLinks.quick()
          .answerTimeout(Duration.ofSeconds(1))
          .adviceIdlePause(Duration.ofMillis(10))
          .build();

  private TestDatabase database;
  private ScriptedIssuer issuer;
  private SwitchServer server;
  private Peer atIssuer;
  private Peer acquirer;

  @BeforeEach
  void prepare() throws Exception {
    database = TestDatabase.create();
    issuer = new ScriptedIssuer();
    // The first start makes the tables.
    start(config().build()).close();
    IssuerAddress address = issuer.address("BANK_A");
    database.run(
        "INSERT INTO issuer VALUES ('%s', '%s', %d)"
            .formatted(address.id(), address.host(), address.port()));
    database.run(
        "INSERT INTO route (bin_low, bin_high, issuer_id) VALUES (99000100, 99000199, 'BANK_A')");
  }

  @AfterEach
  void endEverything() throws Exception {
    stop();
    issuer.close();
  }

  private static SwitchConfig.Builder config() {
    return SwitchConfig.builder()
        .port(0)
        .metricsPort(0)
        .maxConnections(1)
        .drainTimeout(Duration.ofMillis(300))
        .queueReadPause(Duration.ofMillis(20));
  }

  private SwitchServer start(SwitchConfig config) throws SwitchStartException {
    return SwitchServer.open(config, database.config().build(), keys, linkConfig, clock);
  }

  private void open() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      server = start(config().build());
      atIssuer = issuer.acceptUp();
      Await.until(
          "the link to be up",
          () -> !logs.lines(java.util.logging.Level.INFO, "event=issuer_up ").isEmpty());
    }
    acquirer = Peer.connect(server.port());
  }

  private void stop() throws IOException {
    for (Peer peer : new Peer[] {acquirer, atIssuer}) {
      if (peer != null) {
        peer.close();
      }
    }
    if (server != null) {
      server.close();
      assertThat(server.isTerminated()).as("no thread is left").isTrue();
      server = null;
    }
  }

  private static IsoMessage purchase(int stan) {
    SortedMap<Integer, String> fields = Wire.fields(Authorizations.request(stan));
    fields.put(2, CARD.digits());
    return Authorizations.decode(Mti.AUTHORIZATION_REQUEST, fields);
  }

  private String scrape() {
    return Scrape.metrics(server.metricsPort());
  }

  private double value(String name, String... labels) {
    return Scrape.value(scrape(), name, labels);
  }

  private void awaitValue(double expected, String name, String... labels) {
    Await.until(name + " to be " + expected, () -> value(name, labels) == expected);
  }

  private double authorizations(String code) {
    return value("switch_authorizations_seconds_count", "rc=\"" + code + "\"");
  }

  private double pending() {
    return value("switch_reversal_advices", A, "state=\"pending\"");
  }

  private double deadLetters() {
    return value("switch_reversal_advices", A, "state=\"dead_letter\"");
  }

  private double oldestAge() {
    return value("switch_reversal_advice_oldest_age_seconds", A);
  }

  private double timeouts(String kind) {
    return value("switch_answer_timeouts_total", A, "kind=\"" + kind + "\"");
  }

  @Test
  void anApprovedPurchase_isInFlightThenCountedWithItsTime() throws Exception {
    open();
    assertThat(value("switch_in_flight", A)).isZero();
    assertThat(authorizations("00")).isZero();

    acquirer.send(purchase(1));
    IsoMessage forwarded = atIssuer.receive().orElseThrow();
    assertThat(value("switch_in_flight", A)).isEqualTo(1);
    atIssuer.send(answerTo(forwarded));
    assertThat(acquirer.receive()).isPresent();

    assertThat(value("switch_in_flight", A)).isZero();
    assertThat(authorizations("00")).isEqualTo(1);
    assertThat(value("switch_authorizations_seconds_sum", "rc=\"00\"")).isPositive();
    assertThat(value("switch_issuer_answer_seconds_count", A)).isEqualTo(1);
    assertThat(value("switch_issuer_answer_seconds_sum", A)).isPositive();
    assertThat(value("switch_issuer_answer_seconds_bucket", A, "le=\"25.0\"")).isEqualTo(1);
    assertThat(timeouts("authorization")).isZero();
  }

  @Test
  void anOutage_showsInWhetherTheIssuerIsUp_sinceWhen_andLastHeard() throws Exception {
    server = start(config().build());
    assertThat(value("switch_issuer_up", A)).as("before the first echo").isZero();
    assertThat(value("switch_issuer_state_since_timestamp_seconds", A)).isEqualTo(seconds(0));
    assertThat(value("switch_issuer_last_heard_timestamp_seconds", A)).isNaN();

    clock.advance(Duration.ofSeconds(10));
    atIssuer = issuer.acceptUp();

    awaitValue(1, "switch_issuer_up", A);
    assertThat(value("switch_issuer_state_since_timestamp_seconds", A)).isEqualTo(seconds(10));
    assertThat(value("switch_issuer_last_heard_timestamp_seconds", A)).isEqualTo(seconds(10));

    clock.advance(Duration.ofSeconds(10));
    atIssuer.hangUp();

    awaitValue(0, "switch_issuer_up", A);
    assertThat(value("switch_issuer_state_since_timestamp_seconds", A)).isEqualTo(seconds(20));
    assertThat(value("switch_issuer_last_heard_timestamp_seconds", A)).isEqualTo(seconds(10));
  }

  private static double seconds(int afterTheStart) {
    return NOW.plusSeconds(afterTheStart).getEpochSecond();
  }

  /** One advice from the timeout to a dead letter, with everything that is counted on the way. */
  @Test
  void anUnansweredPurchaseAndItsAdvice_areCounted() throws Exception {
    open();
    awaitValue(0, "switch_reversal_advices", A, "state=\"pending\"");
    assertThat(oldestAge()).isZero();

    acquirer.send(purchase(1));
    assertThat(atIssuer.receive()).isPresent();
    assertThat(acquirer.receive()).isPresent();

    assertThat(authorizations("68")).isEqualTo(1);
    assertThat(timeouts("authorization")).isEqualTo(1);
    assertThat(timeouts("reversal_advice")).isZero();
    assertThat(value("switch_issuer_answer_seconds_count", A)).as("a timeout is not in").isZero();
    awaitValue(1, "switch_reversal_advices", A, "state=\"pending\"");

    // The clock of the switch alone says how old it is.
    clock.advance(Duration.ofMinutes(5));
    assertThat(oldestAge()).isEqualTo(300);

    IsoMessage advice = atIssuer.receive().orElseThrow();
    assertThat(advice.mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    atIssuer.send(refusal(answerTo(advice), "96"));
    awaitValue(1, "switch_advice_refusals_total", A);

    // The second attempt, after its pause, gets no answer at all.
    clock.advance(Duration.ofMinutes(5));
    assertThat(atIssuer.receive()).isPresent();
    awaitValue(1, "switch_answer_timeouts_total", A, "kind=\"reversal_advice\"");
    assertThat(pending()).isEqualTo(1);
    assertThat(oldestAge()).isEqualTo(600);
    assertThat(deadLetters()).isZero();
  }

  @Test
  void theQueue_isCountedFromTheDatabase_soARestartKeepsIt() throws Exception {
    open();
    acquirer.send(purchase(1));
    assertThat(acquirer.receive()).isPresent();
    awaitValue(1, "switch_reversal_advices", A, "state=\"pending\"");
    stop();
    database.run(
        "UPDATE saf SET state = 'DEAD_LETTER', response_code = '96', attempts = 10, refusals = 10");

    open();

    awaitValue(1, "switch_reversal_advices", A, "state=\"dead_letter\"");
    assertThat(pending()).isZero();
    assertThat(oldestAge()).isZero();
    assertThat(authorizations("68")).as("counted in memory").isZero();
  }

  @Test
  void aQueueThatCantBeRead_isUnknownAndNotEmpty() throws Exception {
    open();
    awaitValue(0, "switch_reversal_advices", A, "state=\"pending\"");

    database.run("ALTER TABLE saf RENAME TO elsewhere");
    Await.until("the read to fail", () -> Double.isNaN(pending()));
    assertThat(deadLetters()).isNaN();
    assertThat(oldestAge()).isNaN();
    assertThat(value("switch_queue_read_failures_total")).isPositive();

    database.run("ALTER TABLE elsewhere RENAME TO saf");
    awaitValue(0, "switch_reversal_advices", A, "state=\"pending\"");
  }

  @Test
  void thePool_andARefusedConnection_areThere() throws Exception {
    open();
    String pool = "pool=\"journal\"";
    assertThat(value("hikaricp_connections_max", pool))
        .isEqualTo(database.config().build().poolSize());
    // Not 0 for sure: the pool fills in the background, so a part may be waiting for it just now.
    assertThat(value("hikaricp_connections_pending", pool)).isNotNegative();
    assertThat(value("hikaricp_connections_timeout_total", pool)).isZero();
    Await.until(
        "a connection to have been taken",
        () -> value("hikaricp_connections_acquire_seconds_count", pool) > 0);
    assertThat(value("switch_connections_refused_total", "reason=\"cap\"")).isZero();

    // The port takes one connection, and the acquirer has it.
    try (Peer refused = Peer.connect(server.port())) {
      refused.awaitEnd();
    }

    assertThat(value("switch_connections_refused_total", "reason=\"cap\"")).isEqualTo(1);
  }

  /** The text goes to whoever can reach the port. */
  @Test
  void noCardNumber_isInTheText() throws Exception {
    open();
    acquirer.send(purchase(1));
    atIssuer.send(answerTo(atIssuer.receive().orElseThrow()));
    assertThat(acquirer.receive()).isPresent();

    String text = scrape();

    // Booleans, so that a failure can't print a card number.
    assertThat(text.contains(CARD.digits())).as("the card number").isFalse();
    assertThat(text.contains(CARD.masked())).as("its masked form").isFalse();
  }

  @Test
  void theEndpoint_stopsWithTheSwitch() throws Exception {
    open();
    int port = server.metricsPort();
    CompletableFuture.runAsync(server::close).get(30, SECONDS);

    assertThatThrownBy(() -> Scrape.connect(port)).isInstanceOf(IOException.class);
  }

  @Test
  void aMetricsPortInUse_stopsTheStart_andClosesWhatWasOpen() throws Exception {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      SwitchConfig config = config().metricsPort(taken.getLocalPort()).build();

      assertThatExceptionOfType(SwitchStartException.class)
          .isThrownBy(() -> start(config))
          .withMessageStartingWith("can't serve metrics on 127.0.0.1:" + taken.getLocalPort());
    }
    Await.until(
        "the sessions of the database to be gone",
        () ->
            database
                .rows(
                    "SELECT pid FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND pid <> pg_backend_pid()")
                .isEmpty());
  }
}
