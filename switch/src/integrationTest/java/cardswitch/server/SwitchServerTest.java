package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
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
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The whole switch, with routes from a real database and two issuers that a test drives. */
@Timeout(60)
class SwitchServerTest {

  private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

  private static final long CARD_SEED = 1;
  private static final Pan CARD_OF_A = card("99000101");
  private static final Pan CARD_OF_B = card("99000201");

  private final TestClock clock = new TestClock(NOW);
  // The same at every start of a test: what one stored, the next has to read.
  private final PanKeys keys = PanKeys.fromEnvironment(TestKeys.environment(1));
  private IssuerLinkConfig linkConfig = TestLinks.quick().build();
  private TestDatabase database;
  private ScriptedIssuer issuerA;
  private ScriptedIssuer issuerB;
  private SwitchServer server;
  private Peer atA;
  private Peer atB;
  private Peer acquirer;

  private static Pan card(String bin) {
    return TestCards.generate(bin, 16, new SplittableRandom(CARD_SEED));
  }

  @BeforeEach
  void prepare() throws Exception {
    database = TestDatabase.create();
    issuerA = new ScriptedIssuer();
    issuerB = new ScriptedIssuer();
    // The first start makes the tables.
    start(Duration.ofMillis(300)).close();
    addIssuer(issuerA.address("BANK_A"));
    addIssuer(issuerB.address("BANK_B"));
    database.run(
        "INSERT INTO route (bin_low, bin_high, issuer_id)"
            + " VALUES (99000100, 99000199, 'BANK_A'), (99000200, 99000299, 'BANK_B')");
  }

  private void addIssuer(IssuerAddress issuer) throws Exception {
    database.run(
        "INSERT INTO issuer VALUES ('%s', '%s', %d)"
            .formatted(issuer.id(), issuer.host(), issuer.port()));
  }

  private SwitchServer start(Duration drain) throws Exception {
    return start(SwitchConfig.builder().port(0).metricsPort(0).drainTimeout(drain).build());
  }

  private SwitchServer start(SwitchConfig config) throws Exception {
    return SwitchServer.open(
        config,
        // 50 inserts at once on a slow machine may wait longer than the default for a connection.
        database.config().connectionWait(Duration.ofSeconds(20)).build(),
        keys,
        linkConfig,
        clock);
  }

  /** Starts the switch and waits until both links are up. */
  private void open(Duration drain) throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      server = start(drain);
      atA = issuerA.acceptUp();
      atB = issuerB.acceptUp();
      Await.until(
          "both links to be up", () -> logs.lines(Level.INFO, "event=issuer_up ").size() == 2);
    }
    acquirer = Peer.connect(server.port());
  }

  @AfterEach
  void endEverything() throws Exception {
    for (Peer peer : new Peer[] {acquirer, atA, atB}) {
      if (peer != null) {
        peer.close();
      }
    }
    if (server != null) {
      server.close();
      assertThat(server.isTerminated()).as("no thread is left").isTrue();
    }
    issuerA.close();
    issuerB.close();
  }

  private static IsoMessage request(int stan, Pan card) {
    SortedMap<Integer, String> fields = Wire.fields(Authorizations.request(stan));
    fields.put(2, card.digits());
    return Authorizations.decode(Mti.AUTHORIZATION_REQUEST, fields);
  }

  private String stateOf(int stan) {
    return database
        .rows("SELECT state FROM journal WHERE stan = '" + Authorizations.stan(stan) + "'")
        .getFirst()
        .get("state");
  }

  private int sessions() {
    return database
        .rows(
            "SELECT pid FROM pg_stat_activity"
                + " WHERE datname = current_database() AND pid <> pg_backend_pid()")
        .size();
  }

  @Test
  void eachCard_goesToItsIssuer_andItsAnswerComesBack() throws Exception {
    open(Duration.ofSeconds(5));

    acquirer.send(request(1, CARD_OF_A), request(2, CARD_OF_B));
    IsoMessage forA = atA.receive().orElseThrow();
    IsoMessage forB = atB.receive().orElseThrow();
    // Booleans, so that a failure can't print a card number.
    assertThat(forA.pan().orElseThrow().equals(CARD_OF_A)).as("the card of A is at A").isTrue();
    assertThat(forB.pan().orElseThrow().equals(CARD_OF_B)).as("the card of B is at B").isTrue();
    atB.send(answerTo(forB));
    assertThat(acquirer.receiveStans(1)).containsExactly("000002");
    atA.send(answerTo(forA));
    assertThat(acquirer.receiveStans(1)).containsExactly("000001");

    assertThat(stateOf(1)).isEqualTo("APPROVED");
    assertThat(stateOf(2)).isEqualTo("APPROVED");
  }

  @Test
  void aChangedRoute_countsWithoutARestart() throws Exception {
    open(Duration.ofSeconds(5));
    acquirer.send(request(1, CARD_OF_A));
    atA.send(answerTo(atA.receive().orElseThrow()));
    assertThat(acquirer.receiveStans(1)).containsExactly("000001");

    database.run("UPDATE route SET issuer_id = 'BANK_B' WHERE issuer_id = 'BANK_A'");

    // The notification takes a moment, so some requests may still go to A.
    int stan = 1;
    while (atB.available() == 0) {
      stan++;
      assertThat(stan).as("requests until the route has changed").isLessThan(1000);
      acquirer.send(request(stan, CARD_OF_A));
      Await.until("one of the issuers to get it", () -> available(atA) + available(atB) > 0);
      if (atA.available() > 0) {
        atA.send(answerTo(atA.receive().orElseThrow()));
        assertThat(acquirer.receiveStans(1)).containsExactly(Authorizations.stan(stan));
      }
    }
    atB.send(answerTo(atB.receive().orElseThrow()));
    assertThat(acquirer.receiveStans(1)).containsExactly(Authorizations.stan(stan));
  }

  private static int available(Peer peer) {
    try {
      return peer.available();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void anIssuerThatDoesNotAnswer_holdsUpNeitherAnEchoNorTheOther() throws Exception {
    open(Duration.ofMillis(300));
    int waiting = 50;
    List<IsoMessage> requests = new ArrayList<>();
    for (int stan = 1; stan <= waiting; stan++) {
      requests.add(request(stan, CARD_OF_A));
    }
    acquirer.send(requests.toArray(IsoMessage[]::new));
    // All of them wait for an answer, before anything else is sent.
    assertThat(atA.receiveStans(waiting)).hasSize(waiting);

    acquirer.send(TestMessages.request(900));
    assertThat(acquirer.receive().orElseThrow().mti()).isEqualTo(Mti.NETWORK_RESPONSE);
    acquirer.send(request(100, CARD_OF_B));
    atB.send(answerTo(atB.receive().orElseThrow()));

    assertThat(acquirer.receiveStans(1)).containsExactly("000100");
    assertThat(stateOf(1)).isEqualTo("FORWARDED");
  }

  @Test
  void stopWithARequestInFlight_ends_andLeavesTheRowForwarded() throws Exception {
    open(Duration.ofMillis(300));
    acquirer.send(request(1, CARD_OF_A));
    assertThat(atA.receive()).isPresent();
    try (Logs port = Logs.of(AcquirerListener.class);
        Logs parts = Logs.of(SwitchServer.class)) {
      CompletableFuture.runAsync(server::close).get(30, SECONDS);

      assertThat(port.lines(Level.SEVERE, "event=bug")).isEmpty();
      assertThat(parts.all()).as("stopped within its limits").isEmpty();
    }

    assertThat(server.isTerminated()).as("no thread is left").isTrue();
    assertThat(acquirer.receive()).as("no answer, only the end").isEmpty();
    assertThat(stateOf(1)).isEqualTo("FORWARDED");
    Await.until("the sessions of the database to be gone", () -> sessions() == 0);
  }

  private String adviceOf(int stan, String column) {
    return database
        .rows(
            "SELECT saf.* FROM saf JOIN journal ON journal.id = journal_id WHERE journal.stan = '"
                + Authorizations.stan(stan)
                + "'")
        .getFirst()
        .get(column);
  }

  /** The advice survives the stop, and the next start sends it again. */
  @Test
  void stopWithAnAdviceInHand_endsInTime_andTheNextStartSendsItAsARepeat() throws Exception {
    linkConfig =
        TestLinks.quick()
            .answerTimeout(Duration.ofMillis(300))
            .adviceIdlePause(Duration.ofMillis(10))
            .build();
    open(Duration.ofMillis(300));
    acquirer.send(request(1, CARD_OF_A));
    assertThat(atA.receive()).isPresent();
    assertThat(acquirer.receive().orElseThrow().responseCode())
        .contains(ResponseCode.RESPONSE_RECEIVED_LATE);
    // Then the switch has to stop while its worker waits, so that wait must be a long one.
    server.close();
    atA.close();
    atB.close();
    acquirer.close();
    linkConfig =
        TestLinks.quick()
            .answerTimeout(Duration.ofSeconds(29))
            .adviceIdlePause(Duration.ofMillis(10))
            .build();
    clock.advance(Duration.ofSeconds(1));
    open(Duration.ofMillis(300));
    IsoMessage first = atA.receive().orElseThrow();
    assertThat(first.mti()).isEqualTo(Mti.REVERSAL_ADVICE);

    try (Logs parts = Logs.of(SwitchServer.class);
        Logs workers = Logs.of(SafWorkers.class);
        Logs worker = Logs.of(SafWorker.class)) {
      CompletableFuture.runAsync(server::close).get(30, SECONDS);

      assertThat(parts.all()).as("stopped within its limits").isEmpty();
      assertThat(workers.all()).as("every worker ended").isEmpty();
      assertThat(worker.all()).as("a stop is not an unanswered advice").isEmpty();
    }
    assertThat(server.isTerminated()).as("no thread is left").isTrue();
    assertThat(stateOf(1)).isEqualTo("TIMED_OUT");
    assertThat(adviceOf(1, "state")).isEqualTo("PENDING");

    // The first pause with its largest random part.
    clock.advance(Duration.ofMillis(37_500));
    open(Duration.ofMillis(300));
    IsoMessage repeat = atA.receive().orElseThrow();
    assertThat(repeat.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    // A boolean, so that a failure can't print the card number.
    assertThat(Wire.fields(repeat).equals(Wire.fields(first))).as("the same fields").isTrue();
    atA.send(answerTo(repeat));

    Await.until("the reversal", () -> stateOf(1).equals("REVERSED"));
    assertThat(adviceOf(1, "state")).isEqualTo("DONE");
  }

  @Test
  void aConnInTheLog_namesOneConnection() throws Exception {
    try (Logs links = Logs.of(IssuerLink.class);
        Logs port = Logs.of(AcquirerListener.class)) {
      open(Duration.ofSeconds(5));
      Await.until("the acquirer", () -> !port.lines(Level.INFO, "event=connect ").isEmpty());

      List<String> numbers = new ArrayList<>();
      links.lines(Level.INFO, "event=issuer_up ").forEach(line -> numbers.add(connIn(line)));
      port.lines(Level.INFO, "event=connect ").forEach(line -> numbers.add(connIn(line)));
      assertThat(numbers).containsExactlyInAnyOrder("1", "2", "3");
    }
  }

  private static String connIn(String line) {
    return line.replaceAll(".* conn=(\\d+).*", "$1");
  }

  @Test
  void aPortInUse_stopsTheStart_andClosesWhatWasOpen() throws Exception {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      SwitchConfig config =
          SwitchConfig.builder().port(taken.getLocalPort()).metricsPort(0).build();

      assertThatExceptionOfType(SwitchStartException.class)
          .isThrownBy(() -> start(config))
          .withMessageStartingWith("can't listen on 127.0.0.1:" + taken.getLocalPort());
    }
    Await.until("the sessions of the database to be gone", () -> sessions() == 0);
    assertThat(Thread.getAllStackTraces().keySet())
        .extracting(Thread::getName)
        .doesNotContain("route-listener");
  }

  @Test
  void moreIssuersThanTheLimit_stopTheStart() throws Exception {
    // Two are there already.
    database.run(
        "INSERT INTO issuer SELECT 'MORE_' || n, '127.0.0.1', 1 FROM generate_series(1, %d) n"
            .formatted(SwitchServer.MOST_ISSUERS - 1));

    assertThatExceptionOfType(SwitchStartException.class)
        .isThrownBy(() -> start(Duration.ofSeconds(5)))
        .withMessage("the issuer table has more than 64 rows");

    Await.until("the sessions of the database to be gone", () -> sessions() == 0);
  }

  @Test
  void routesThatCantBeRead_stopTheStart_withTheSqlState() throws Exception {
    database.run("ALTER TABLE route RENAME TO elsewhere");

    assertThatExceptionOfType(SwitchStartException.class)
        .isThrownBy(() -> start(Duration.ofSeconds(5)))
        .withMessage("can't read the issuers and routes (sqlstate=42P01)");

    Await.until("the sessions of the database to be gone", () -> sessions() == 0);
  }

  /** Such as the pool, when one of its connections is broken. */
  @Test
  void aPartThatDoesNotClose_isGivenUpAtTheLimit() {
    CountDownLatch release = new CountDownLatch(1);
    Runnable stuck =
        () -> {
          try {
            assertThat(release.await(30, SECONDS)).isTrue();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };

    assertThat(SwitchServer.runWithin(Duration.ofMillis(50), stuck)).isFalse();
    release.countDown();
    assertThat(SwitchServer.runWithin(Duration.ofSeconds(20), () -> {})).isTrue();
  }

  @Test
  void aCardWithoutARoute_isRefused() throws Exception {
    open(Duration.ofSeconds(5));

    acquirer.send(request(1, SampleMessages.card()));

    assertThat(acquirer.receive().orElseThrow().responseCode())
        .contains(ResponseCode.ISSUER_UNAVAILABLE);
    assertThat(stateOf(1)).isEqualTo("REFUSED");
  }
}
