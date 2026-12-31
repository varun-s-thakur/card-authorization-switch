package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;

import cardswitch.server.card.PanKeys;
import cardswitch.server.journal.DatabaseConfig;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

/**
 * Entry point of the switch: {@code switch [--bind 127.0.0.1] [--port 8583] [--metrics-bind
 * 127.0.0.1] [--metrics-port 9464]}. The database and the card keys come from the environment, so
 * that no secret is on a command line. It runs until Ctrl+C or a kill signal, then closes in order.
 *
 * <p>{@code switch requeue <id>} ({@link RequeueCommand}), {@code switch migrate} ({@link
 * MigrateCommand}) and {@code switch settle} ({@link SettleCommand}) are short runs beside it.
 */
public final class SwitchMain {

  static final String USAGE =
      """
      usage: switch [--bind 127.0.0.1] [--port 8583]
                    [--metrics-bind 127.0.0.1] [--metrics-port 9464]
             switch requeue <id>
             switch settle --date <yyyy-mm-dd> --out <directory>
             switch migrate\
      """;

  /** The exit code for anything that prevents the start. */
  static final int CANNOT_START = 2;

  /** One line per event (design section 9), with the offset from UTC. */
  private static final String LOG_LINE = "%1$tFT%1$tT.%1$tL%1$tz %4$s %5$s%6$s%n";

  /** How long a shutdown waits for a start that is still under way. */
  private static final Duration START_WAIT = Duration.ofSeconds(5);

  private SwitchMain() {}

  // Start-up faults go to the console, whatever the logging is set to.
  @SuppressWarnings("SystemOut")
  public static void main(String[] args) {
    configureLogging();
    int code = run(args, System.getenv(), System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  /** Before the first logger: java.util.logging reads both once. A -D on the command line wins. */
  static void configureLogging() {
    setIfAbsent("java.util.logging.manager", SwitchLogManager.class.getName());
    setIfAbsent("java.util.logging.SimpleFormatter.format", LOG_LINE);
  }

  private static void setIfAbsent(String property, String value) {
    if (System.getProperty(property) == null) {
      System.setProperty(property, value);
    }
  }

  /**
   * Blocks until the switch has stopped. Returns at once if it can't start, and soon if the
   * arguments name a command.
   */
  static int run(String[] args, Map<String, String> environment, PrintStream out, PrintStream err) {
    if (args.length > 0 && args[0].equals(RequeueCommand.NAME)) {
      return RequeueCommand.run(args, environment, Clock.systemUTC(), out, err);
    }
    if (args.length > 0 && args[0].equals(MigrateCommand.NAME)) {
      return MigrateCommand.run(args, environment, out, err);
    }
    if (args.length > 0 && args[0].equals(SettleCommand.NAME)) {
      return SettleCommand.run(args, environment, Clock.systemUTC(), out, err);
    }
    SwitchConfig config;
    try {
      config = parse(args);
    } catch (IllegalArgumentException e) {
      err.println("switch: " + e.getMessage());
      err.println(USAGE);
      return CANNOT_START;
    }
    DatabaseConfig database;
    PanKeys keys;
    try {
      database = DatabaseConfig.fromEnvironment(environment);
      keys = PanKeys.fromEnvironment(environment);
    } catch (IllegalArgumentException e) {
      // Both name the variable and never hold its value.
      err.println("switch: " + e.getMessage());
      return CANNOT_START;
    }
    // The shutdown hook comes before anything is opened, so that a signal right after the start
    // still closes in order. It gets what it has to close through the future.
    CompletableFuture<Optional<Runnable>> opened = new CompletableFuture<>();
    CountDownLatch stopped = new CountDownLatch(1);
    closeAtShutdown(opened, stopped, START_WAIT);
    Optional<Runnable> close = Optional.empty();
    try {
      SwitchServer server =
          SwitchServer.open(config, database, keys, IssuerLinkConfig.defaults(), Clock.systemUTC());
      close = Optional.of(server::close);
    } catch (SwitchStartException e) {
      err.println("switch: " + e.getMessage());
      return CANNOT_START;
    } finally {
      opened.complete(close);
    }
    awaitShutdown(close.orElseThrow(), stopped);
    return 0;
  }

  /**
   * Registers the shutdown hook, and keeps the log handlers until it is done.
   *
   * @param opened gives what closes the switch once it has started, or nothing if it can't start
   */
  static void closeAtShutdown(
      Future<Optional<Runnable>> opened, CountDownLatch stopped, Duration startWait) {
    SwitchLogManager.hold();
    Runtime.getRuntime()
        .addShutdownHook(new Thread(() -> stop(opened, stopped, startWait), "switch-shutdown"));
  }

  /**
   * The work of the shutdown hook: closes the switch, if the start ends within {@code startWait}.
   */
  static void stop(Future<Optional<Runnable>> opened, CountDownLatch stopped, Duration startWait) {
    try {
      opened.get(startWait.toMillis(), MILLISECONDS).ifPresent(Runnable::run);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      // Not a static field: no logger may exist before main has set the log manager.
      System.getLogger(SwitchMain.class.getName()).log(ERROR, "event=bug error=start_did_not_end");
    } finally {
      SwitchLogManager.release();
      stopped.countDown();
    }
  }

  private static void awaitShutdown(Runnable close, CountDownLatch stopped) {
    try {
      // The threads of the switch are daemons, all but the one of the metrics server, so this one
      // waits for the stop. There is no
      // time after which it should give up, so the timed wait is repeated.
      while (!stopped.await(1, MINUTES)) {
        // Still running.
      }
    } catch (InterruptedException e) {
      // Close first: with the flag set, the close would not wait for the drain.
      close.run();
      Thread.currentThread().interrupt();
    }
  }

  private static final Set<String> OPTIONS =
      Set.of("--bind", "--port", "--metrics-bind", "--metrics-port");

  static SwitchConfig parse(String[] args) {
    SwitchConfig.Builder config = SwitchConfig.builder();
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < args.length; i += 2) {
      String option = args[i];
      if (!OPTIONS.contains(option)) {
        // Not repeated: it could be a card number typed by mistake.
        throw new IllegalArgumentException("unknown argument at position " + (i + 1));
      }
      if (i + 1 == args.length || args[i + 1].isBlank()) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      if (!seen.add(option)) {
        throw new IllegalArgumentException(option + " is given twice");
      }
      String value = args[i + 1];
      switch (option) {
        case "--bind" -> config.address(address(option, value));
        case "--port" -> config.port(port(option, value));
        case "--metrics-bind" -> config.metricsAddress(address(option, value));
        // The last of the set.
        default -> config.metricsPort(port(option, value));
      }
    }
    return config.build();
  }

  private static InetAddress address(String option, String value) {
    try {
      // May ask the system's resolver, which is acceptable once at start-up.
      return InetAddress.getByName(value);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(option + " names an unknown address", e);
    }
  }

  private static int port(String option, String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(option + " needs a whole number", e);
    }
  }
}
