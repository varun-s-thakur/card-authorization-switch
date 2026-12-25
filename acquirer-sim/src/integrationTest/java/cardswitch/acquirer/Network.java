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

  final TestDatabase database;
  final Map<String, String> keys;
  final IssuerSim issuerA;
  final IssuerSim issuerB;
  final IssuerSim issuerSilent;
  final SwitchUnderTest server;

  private Network(
      TestDatabase database,
      Map<String, String> keys,
      IssuerSim issuerA,
      IssuerSim issuerB,
      IssuerSim issuerSilent,
      SwitchUnderTest server) {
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
    TestDatabase database = TestDatabase.create();
    Map<String, String> keys = TestKeys.environment(1);
    // More than the default wait: a slow machine must not turn a queue into a failed request.
    DatabaseConfig config = database.config().connectionWait(Duration.ofSeconds(20)).build();
    // The first start makes the tables.
    SwitchUnderTest.start(config, keys, 0).close();
    Deque<AutoCloseable> opened = new ArrayDeque<>();
    boolean complete = false;
    try {
      IssuerSim issuerA = IssuerSim.open(issuer(BIN_A).declinePercent(declinePercent).build());
      opened.push(issuerA);
      IssuerSim issuerB = IssuerSim.open(issuer(BIN_B).build());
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
              SwitchUnderTest.start(config, keys, 3));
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

  @Override
  public void close() {
    server.close();
    issuerA.close();
    issuerB.close();
    issuerSilent.close();
  }
}
