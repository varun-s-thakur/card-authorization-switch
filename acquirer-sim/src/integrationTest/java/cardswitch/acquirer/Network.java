package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;

import cardswitch.issuer.IssuerSim;
import cardswitch.issuer.IssuerSimConfig;
import cardswitch.server.SwitchUnderTest;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.TestDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;

/**
 * The switch with a database set up by the script of the demo, and the two issuer simulators it
 * names, each on a port of its own. A third issuer answers no authorization in time.
 */
final class Network implements AutoCloseable {

  static final String BIN_A = "99000101";
  static final String BIN_B = "99000201";

  /** Its issuer takes ten minutes for an authorization, but confirms an advice at once. */
  static final String BIN_SILENT = "99000301";

  static final String ISSUER_SILENT = "ISSUER_SILENT";

  /** No route covers it. */
  static final String BIN_WITHOUT_ROUTE = "99000901";

  static final int CARDS = 100;
  static final long SEED = 1;

  /** Small, so that one purchase can use up a card. */
  static final long BALANCE = 1_000;

  static final long LIMIT = 1_000;

  /** Few, so that purchases with the same card meet. */
  static final int CHAOS_CARDS = 10;

  /** More than a whole run can take, so that no {@code 51} depends on the order of arrival. */
  static final long CHAOS_BALANCE = 10_000_000;

  /**
   * An answer has 2 s: with 1 s, an advice could be due at once, as field 7 has whole seconds, and
   * overtake its request (docs/design.md section 31). The sweep takes nothing that a handler still
   * works on, also if that waits 20 s for a database connection before and after the issuer.
   */
  private static final SwitchUnderTest.Limits CHAOS_LIMITS =
      new SwitchUnderTest.Limits(
          /* answerTimeout= */ Duration.ofSeconds(2),
          /* adviceLease= */ Duration.ofSeconds(6),
          /* longestAdvicePause= */ Duration.ofSeconds(6),
          /* adviceIdlePause= */ Duration.ofMillis(100),
          /* sweepPause= */ Duration.ofMillis(500),
          /* sweepAge= */ Duration.ofSeconds(45),
          /* echoAfter= */ Duration.ofSeconds(10),
          /* echoWait= */ Duration.ofSeconds(5),
          /* longestReconnectPause= */ Duration.ofSeconds(8));

  /** Of the answers of an issuer in a chaos run, so that advices are repeated too. */
  private static final int CHAOS_DROP_PERCENT = 10;

  /**
   * How long a simulator of an outage run takes, so that purchases are on their way at any time.
   */
  private static final Duration OUTAGE_LATENCY = Duration.ofMillis(200);

  /** More than a run sends to one issuer, so that no decision of it is forgotten. */
  private static final int OUTAGE_KEPT = 100_000;

  /**
   * A silent issuer is down after 7 s: 5 s after the answer timeout, so the sender of the advices
   * reaches it while it still counts as up, also on a slow machine. The pause of an advice does not
   * grow, or the queue would take minutes to drain.
   */
  private static final SwitchUnderTest.Limits OUTAGE_LIMITS =
      new SwitchUnderTest.Limits(
          /* answerTimeout= */ Duration.ofSeconds(2),
          /* adviceLease= */ Duration.ofSeconds(6),
          /* longestAdvicePause= */ Duration.ofSeconds(6),
          /* adviceIdlePause= */ Duration.ofMillis(100),
          /* sweepPause= */ Duration.ofMillis(500),
          /* sweepAge= */ Duration.ofSeconds(45),
          /* echoAfter= */ Duration.ofSeconds(1),
          /* echoWait= */ Duration.ofSeconds(2),
          /* longestReconnectPause= */ Duration.ofSeconds(1));

  final TestDatabase database;
  final Map<String, String> keys;
  final IssuerSim issuerA;
  final IssuerSim issuerB;
  final IssuerSim issuerSilent;
  SwitchUnderTest server;

  private final DatabaseConfig config;
  private final Optional<SwitchUnderTest.Limits> limits;

  private Network(
      TestDatabase database,
      Map<String, String> keys,
      IssuerSim issuerA,
      IssuerSim issuerB,
      IssuerSim issuerSilent,
      SwitchUnderTest server,
      DatabaseConfig config,
      Optional<SwitchUnderTest.Limits> limits) {
    this.config = config;
    this.limits = limits;
    this.database = database;
    this.keys = keys;
    this.issuerA = issuerA;
    this.issuerB = issuerB;
    this.issuerSilent = issuerSilent;
    this.server = server;
  }

  static Network start() throws Exception {
    return start(0);
  }

  /**
   * @param declinePercent how many of 100 otherwise good requests issuer A declines with {@code 05}
   */
  static Network start(int declinePercent) throws Exception {
    return start(
        issuer(BIN_A).declinePercent(declinePercent).build(),
        issuer(BIN_B).build(),
        Optional.empty());
  }

  /**
   * Two issuers that answer late at times, and a switch that gives up early.
   *
   * @param seed decides the cards and which requests are declined or answered late
   */
  static Network startChaos(long seed) throws Exception {
    return start(chaotic(BIN_A, seed), chaotic(BIN_B, seed), Optional.of(CHAOS_LIMITS));
  }

  /** Two issuers that can be taken down, and a switch that notices it soon. */
  static Network startOutage(long seed) throws Exception {
    return start(steady(BIN_A, seed), steady(BIN_B, seed), Optional.of(OUTAGE_LIMITS));
  }

  /**
   * Stops the switch and starts another one with the same database and limits, on a port of its
   * own.
   *
   * @param issuersUp how many issuers to wait for
   */
  void restartSwitch(int issuersUp) throws Exception {
    server.close();
    server = SwitchUnderTest.start(config, keys, issuersUp, limits.orElseThrow());
  }

  private static Network start(
      IssuerSimConfig configA, IssuerSimConfig configB, Optional<SwitchUnderTest.Limits> limits)
      throws Exception {
    TestDatabase database = TestDatabase.create();
    Map<String, String> keys = TestKeys.environment(1);
    // More than the default wait: a slow machine must not turn a queue into a failed request.
    DatabaseConfig config = database.config().connectionWait(Duration.ofSeconds(20)).build();
    // The first start makes the tables.
    SwitchUnderTest.start(config, keys, 0).close();
    Deque<AutoCloseable> opened = new ArrayDeque<>();
    boolean complete = false;
    try {
      IssuerSim issuerA = IssuerSim.open(configA);
      opened.push(issuerA);
      IssuerSim issuerB = IssuerSim.open(configB);
      opened.push(issuerB);
      IssuerSim issuerSilent =
          IssuerSim.open(
              issuer(BIN_SILENT).slowPercent(100).slowDelay(Duration.ofMinutes(10)).build());
      opened.push(issuerSilent);
      database.run(Files.readString(Path.of("..", "demo", "routes.sql"), UTF_8));
      database.run("UPDATE issuer SET port = " + issuerA.port() + " WHERE id = 'ISSUER_A'");
      database.run("UPDATE issuer SET port = " + issuerB.port() + " WHERE id = 'ISSUER_B'");
      database.run(
          "INSERT INTO issuer VALUES ('%s', '127.0.0.1', %d)"
              .formatted(ISSUER_SILENT, issuerSilent.port()));
      database.run(
          "INSERT INTO route (bin_low, bin_high, issuer_id) VALUES (%s, %s, '%s')"
              .formatted(BIN_SILENT, BIN_SILENT, ISSUER_SILENT));
      Network network =
          new Network(
              database,
              keys,
              issuerA,
              issuerB,
              issuerSilent,
              limits.isPresent()
                  ? SwitchUnderTest.start(config, keys, 3, limits.get())
                  : SwitchUnderTest.start(config, keys, 3),
              config,
              limits);
      complete = true;
      return network;
    } finally {
      if (!complete) {
        for (AutoCloseable part : opened) {
          part.close();
        }
      }
    }
  }

  private static IssuerSimConfig.Builder issuer(String bin) {
    return IssuerSimConfig.builder(bin)
        .cards(CARDS)
        .seed(SEED)
        .balance(BALANCE)
        .limit(LIMIT)
        .latency(Duration.ZERO);
  }

  private static IssuerSimConfig chaotic(String bin, long seed) {
    return IssuerSimConfig.builder(bin)
        .cards(CHAOS_CARDS)
        .seed(seed)
        .balance(CHAOS_BALANCE)
        .declinePercent(5)
        .latency(Duration.ofMillis(50))
        .slowPercent(10)
        .slowDelay(CHAOS_LIMITS.answerTimeout().multipliedBy(2))
        .dropPercent(CHAOS_DROP_PERCENT)
        .build();
  }

  private static IssuerSimConfig steady(String bin, long seed) {
    return IssuerSimConfig.builder(bin)
        .cards(CHAOS_CARDS)
        .seed(seed)
        .balance(CHAOS_BALANCE)
        .latency(OUTAGE_LATENCY)
        .keptDecisions(OUTAGE_KEPT)
        .build();
  }

  @Override
  public void close() {
    server.close();
    issuerA.close();
    issuerB.close();
    issuerSilent.close();
  }
}
