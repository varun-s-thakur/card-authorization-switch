package cardswitch.server;

import static java.util.concurrent.TimeUnit.SECONDS;

import cardswitch.server.card.PanKeys;
import cardswitch.server.journal.DatabaseConfig;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The real switch in the test's own JVM, for tests outside this package: {@link SwitchServer} is
 * package-private. It listens on a port of its own and uses the system clock, and the default
 * limits unless a test gives shorter ones.
 */
public final class SwitchUnderTest implements AutoCloseable {

  /**
   * The waits of the switch that a test may want to be short.
   *
   * @param answerTimeout how long an issuer has for an answer
   * @param adviceLease the time between two attempts of one reversal advice, longer than {@code
   *     answerTimeout}
   * @param adviceIdlePause how long the sender of the advices waits when nothing is due
   * @param sweepPause the wait between two looks for unfinished rows
   * @param sweepAge how old an unfinished row has to be
   */
  public record Limits(
      Duration answerTimeout,
      Duration adviceLease,
      Duration adviceIdlePause,
      Duration sweepPause,
      Duration sweepAge) {}

  private static final int LINK_WAIT_SECONDS = 20;

  private final SwitchServer server;

  private SwitchUnderTest(SwitchServer server) {
    this.server = server;
  }

  /**
   * Starts it and waits until the links to the issuers are up, so that the first request finds
   * them.
   *
   * @param keys the three {@code PAN_} variables
   * @param issuers how many issuers the database holds; 0 to only make the tables
   */
  public static SwitchUnderTest start(
      DatabaseConfig database, Map<String, String> keys, int issuers) throws Exception {
    return start(
        database,
        keys,
        issuers,
        SwitchConfig.builder().port(0).build(),
        IssuerLinkConfig.defaults());
  }

  /** The same with short waits. */
  public static SwitchUnderTest start(
      DatabaseConfig database, Map<String, String> keys, int issuers, Limits limits)
      throws Exception {
    return start(
        database,
        keys,
        issuers,
        SwitchConfig.builder()
            .port(0)
            .sweepLimits(
                new JournalSweep.Limits(
                    limits.sweepPause(),
                    limits.sweepAge(),
                    JournalSweep.Limits.DEFAULTS.mostRows()))
            .build(),
        IssuerLinkConfig.builder()
            .answerTimeout(limits.answerTimeout())
            .adviceLease(limits.adviceLease())
            .adviceIdlePause(limits.adviceIdlePause())
            .build());
  }

  private static SwitchUnderTest start(
      DatabaseConfig database,
      Map<String, String> keys,
      int issuers,
      SwitchConfig config,
      IssuerLinkConfig linkConfig)
      throws Exception {
    Semaphore up = new Semaphore(0);
    Handler linkUp =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage().startsWith("event=link_up ")) {
              up.release();
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger links = Logger.getLogger(IssuerLink.class.getName());
    links.addHandler(linkUp);
    SwitchServer server = null;
    boolean ready = false;
    try {
      server =
          SwitchServer.open(
              config, database, PanKeys.fromEnvironment(keys), linkConfig, Clock.systemUTC());
      if (!up.tryAcquire(issuers, LINK_WAIT_SECONDS, SECONDS)) {
        throw new AssertionError("not every issuer link came up");
      }
      ready = true;
      return new SwitchUnderTest(server);
    } finally {
      links.removeHandler(linkUp);
      if (!ready && server != null) {
        server.close();
      }
    }
  }

  public int port() {
    return server.port();
  }

  @Override
  public void close() {
    server.close();
  }
}
