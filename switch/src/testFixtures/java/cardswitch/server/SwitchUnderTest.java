package cardswitch.server;

import static java.util.concurrent.TimeUnit.SECONDS;

import cardswitch.server.card.PanKeys;
import cardswitch.server.journal.DatabaseConfig;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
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
   * @param longestAdvicePause where the doubling of that time stops; the same for even pauses
   * @param adviceIdlePause how long the sender of the advices waits when nothing is due
   * @param sweepPause the wait between two looks for unfinished rows
   * @param sweepAge how old an unfinished row has to be
   * @param echoAfter how long nothing may be heard from an issuer before it gets an echo
   * @param echoWait how long the link then waits; after three such waits in vain the issuer is down
   * @param longestReconnectPause where the doubling of the pause between two connects stops; the
   *     first pause stays the default, which a reversal relies on
   */
  public record Limits(
      Duration answerTimeout,
      Duration adviceLease,
      Duration longestAdvicePause,
      Duration adviceIdlePause,
      Duration sweepPause,
      Duration sweepAge,
      Duration echoAfter,
      Duration echoWait,
      Duration longestReconnectPause) {}

  private static final int LINK_WAIT_SECONDS = 20;

  private final SwitchServer server;

  private SwitchUnderTest(SwitchServer server) {
    this.server = server;
  }

  /**
   * Starts it and waits until every issuer is up, so that the first request finds them.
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
        SwitchConfig.builder().port(0).metricsPort(0).build(),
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
            .metricsPort(0)
            .sweepLimits(
                new JournalSweep.Limits(
                    limits.sweepPause(),
                    limits.sweepAge(),
                    JournalSweep.Limits.DEFAULTS.mostRows()))
            .build(),
        IssuerLinkConfig.builder()
            .answerTimeout(limits.answerTimeout())
            .adviceLease(limits.adviceLease())
            .longestAdvicePause(limits.longestAdvicePause())
            .adviceIdlePause(limits.adviceIdlePause())
            .echoAfter(limits.echoAfter())
            .echoWait(limits.echoWait())
            .longestReconnectPause(limits.longestReconnectPause())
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
            if (record.getMessage().startsWith("event=issuer_up ")) {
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
        throw new AssertionError("not every issuer came up");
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

  /**
   * Runs {@code switch requeue <id>}, which needs no switch and no card keys.
   *
   * @param output gets all that it prints
   * @return its exit code
   */
  public static int requeue(DatabaseConfig database, String id, PrintStream output) {
    Map<String, String> environment =
        Map.of(
            "DB_URL", database.url(),
            "DB_USER", database.user(),
            "DB_PASSWORD", database.password());
    return SwitchMain.run(new String[] {"requeue", id}, environment, output, output);
  }

  /**
   * Runs {@code switch settle} as if it were {@code clock}'s time, which needs no switch and no
   * card keys.
   *
   * @param output gets all that it prints
   * @return its exit code
   */
  public static int settle(
      DatabaseConfig database, LocalDate date, Path directory, Clock clock, PrintStream output) {
    Map<String, String> environment =
        Map.of(
            "DB_URL", database.url(),
            "DB_USER", database.user(),
            "DB_PASSWORD", database.password());
    String[] arguments = {"settle", "--date", date.toString(), "--out", directory.toString()};
    return SettleCommand.run(arguments, environment, clock, output, output);
  }

  public int port() {
    return server.port();
  }

  @Override
  public void close() {
    server.close();
  }
}
