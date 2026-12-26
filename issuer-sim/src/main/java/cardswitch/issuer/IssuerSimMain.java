package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Entry point of the issuer simulator (docs/design.md section 29). It runs until Ctrl+C or a kill
 * signal. A line on its standard input takes it down or brings it back: {@code refuse}, {@code
 * hang-up}, {@code silent} and {@code up}.
 */
public final class IssuerSimMain {

  private static final String USAGE =
      """
      usage: issuer-sim --port 9001 --bin 99000101 [--bind 127.0.0.1] [--cards 100] [--seed 1]
        [--balance 1000000] [--limit 50000] [--decline-percent 0] [--latency-ms 20]
        [--slow-percent 0] [--slow-ms 15000] [--drop-percent 0]
      while it runs, type: refuse, hang-up, silent, up\
      """;

  private static final Set<String> OPTIONS =
      Set.of(
          "--port",
          "--bin",
          "--bind",
          "--cards",
          "--seed",
          "--balance",
          "--limit",
          "--decline-percent",
          "--latency-ms",
          "--slow-percent",
          "--slow-ms",
          "--drop-percent");

  /** The exit code for wrong arguments and for an address that can't be listened on. */
  static final int CANNOT_START = 2;

  /** One line per event (design section 9), with the offset from UTC. */
  private static final String LOG_LINE = "%1$tFT%1$tT.%1$tL%1$tz %4$s %5$s%6$s%n";

  /** How long a shutdown waits for a start that is still opening the port. */
  private static final long START_WAIT_SECONDS = 5;

  private IssuerSimMain() {}

  // Start-up faults go to the console, whatever the logging is set to.
  @SuppressWarnings("SystemOut")
  public static void main(String[] args) {
    // Before the first logger: java.util.logging reads it once. A -D on the command line wins.
    if (System.getProperty("java.util.logging.SimpleFormatter.format") == null) {
      System.setProperty("java.util.logging.SimpleFormatter.format", LOG_LINE);
    }
    int code = run(args, System.in, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  /** Blocks until the simulator has stopped. Returns at once if it can't start. */
  static int run(String[] args, InputStream in, PrintStream err) {
    IssuerSimConfig config;
    try {
      config = parse(args);
    } catch (IllegalArgumentException e) {
      err.println("issuer-sim: " + e.getMessage());
      err.println(USAGE);
      return CANNOT_START;
    }
    // The hook comes before the port opens, so that a signal right after the start still closes in
    // order. It gets the simulator through the future. Lines logged while closing may be lost
    // (lesson L15), which is acceptable for a simulator.
    CompletableFuture<Optional<IssuerSim>> opened = new CompletableFuture<>();
    CountDownLatch stopped = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(new Thread(() -> stop(opened, stopped), "issuer-sim-shutdown"));
    Optional<IssuerSim> sim = Optional.empty();
    try {
      sim = Optional.of(IssuerSim.open(config));
    } catch (IOException e) {
      err.println(
          "issuer-sim: can't listen on "
              + config.address().getHostAddress()
              + ":"
              + config.port()
              + ": "
              + e.getMessage());
      return CANNOT_START;
    } finally {
      opened.complete(sim);
    }
    new Commands(in, sim.orElseThrow()).start();
    awaitStop(sim.orElseThrow(), stopped);
    return 0;
  }

  static IssuerSimConfig parse(String[] args) {
    Map<String, String> options = new HashMap<>();
    for (int i = 0; i < args.length; i += 2) {
      String option = args[i];
      if (!OPTIONS.contains(option)) {
        // Not repeated: it could be a card number typed by mistake.
        throw new IllegalArgumentException("unknown argument at position " + (i + 1));
      }
      if (i + 1 == args.length || args[i + 1].isBlank()) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      if (options.put(option, args[i + 1]) != null) {
        throw new IllegalArgumentException(option + " is given twice");
      }
    }
    if (!options.containsKey("--port") || !options.containsKey("--bin")) {
      throw new IllegalArgumentException("--port and --bin are needed");
    }
    IssuerSimConfig.Builder config = IssuerSimConfig.builder(options.get("--bin"));
    options.forEach((option, value) -> apply(config, option, value));
    return config.build();
  }

  private static void apply(IssuerSimConfig.Builder config, String option, String value) {
    switch (option) {
      case "--bin" -> {
        // Given to the builder already.
      }
      case "--bind" -> config.address(address(value));
      case "--port" -> config.port(smallNumber(option, value));
      case "--cards" -> config.cards(smallNumber(option, value));
      case "--seed" -> config.seed(number(option, value));
      case "--balance" -> config.balance(number(option, value));
      case "--limit" -> config.limit(number(option, value));
      case "--decline-percent" -> config.declinePercent(smallNumber(option, value));
      case "--latency-ms" -> config.latency(Duration.ofMillis(number(option, value)));
      case "--slow-percent" -> config.slowPercent(smallNumber(option, value));
      case "--slow-ms" -> config.slowDelay(Duration.ofMillis(number(option, value)));
      case "--drop-percent" -> config.dropPercent(smallNumber(option, value));
      default -> throw new IllegalStateException("an option without a meaning: " + option);
    }
  }

  private static long number(String option, String value) {
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException _) {
      // Neither the value nor the cause, which holds it: it could be a card number.
      throw new IllegalArgumentException(option + " needs a whole number");
    }
  }

  private static int smallNumber(String option, String value) {
    long number = number(option, value);
    if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(option + " is out of range");
    }
    return (int) number;
  }

  private static InetAddress address(String value) {
    try {
      // May ask the system's resolver, which is acceptable once at start-up.
      return InetAddress.getByName(value);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("--bind names an unknown address", e);
    }
  }

  private static void stop(CompletableFuture<Optional<IssuerSim>> opened, CountDownLatch stopped) {
    try {
      opened.get(START_WAIT_SECONDS, SECONDS).ifPresent(IssuerSim::close);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      // Not a static field: no logger may exist before main has set the log format.
      System.getLogger(IssuerSimMain.class.getName())
          .log(System.Logger.Level.ERROR, "event=bug error=start_did_not_end");
    } finally {
      stopped.countDown();
    }
  }

  private static void awaitStop(IssuerSim sim, CountDownLatch stopped) {
    try {
      // The simulator's threads don't keep the program alive, so this one does. There is no time
      // after which it should give up, so the timed wait is repeated.
      while (!stopped.await(1, MINUTES)) {
        // Still running.
      }
    } catch (InterruptedException e) {
      sim.close();
      Thread.currentThread().interrupt();
    }
  }
}
