package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

/**
 * Entry point of the switch: {@code switch [--bind 127.0.0.1] [--port 8583]}. It runs until Ctrl+C
 * or a kill signal, then closes in order.
 */
public final class SwitchMain {

  private static final String USAGE = "usage: switch [--bind 127.0.0.1] [--port 8583]";

  /** The exit code for wrong arguments and for an address that can't be listened on. */
  static final int CANNOT_START = 2;

  /** One line per event (design section 9), with the offset from UTC. */
  private static final String LOG_LINE = "%1$tFT%1$tT.%1$tL%1$tz %4$s %5$s%6$s%n";

  /** How long a shutdown waits for a start that is still opening the port. */
  private static final Duration START_WAIT = Duration.ofSeconds(5);

  private SwitchMain() {}

  // Start-up faults go to the console, whatever the logging is set to.
  @SuppressWarnings("SystemOut")
  public static void main(String[] args) {
    configureLogging();
    int code = run(args, System.err);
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

  /** Blocks until the switch has stopped. Returns at once if it can't start. */
  static int run(String[] args, PrintStream err) {
    SwitchConfig config;
    try {
      config = parse(args);
    } catch (IllegalArgumentException e) {
      err.println("switch: " + e.getMessage());
      err.println(USAGE);
      return CANNOT_START;
    }
    // The shutdown hook comes before the port opens, so that a signal right after the start still
    // closes in order. It gets the listener through the future.
    CompletableFuture<Optional<AcquirerListener>> opened = new CompletableFuture<>();
    CountDownLatch stopped = new CountDownLatch(1);
    closeAtShutdown(opened, stopped, START_WAIT);
    Optional<AcquirerListener> listener = Optional.empty();
    try {
      listener = Optional.of(AcquirerListener.open(config, new AcquirerHandler()));
    } catch (IOException e) {
      err.println(
          "switch: can't listen on "
              + config.address().getHostAddress()
              + ":"
              + config.port()
              + ": "
              + e.getMessage());
      return CANNOT_START;
    } finally {
      opened.complete(listener);
    }
    awaitShutdown(listener.orElseThrow(), stopped);
    return 0;
  }

  /** Registers the shutdown hook, and keeps the log handlers until it is done. */
  static void closeAtShutdown(
      Future<Optional<AcquirerListener>> opened, CountDownLatch stopped, Duration startWait) {
    SwitchLogManager.hold();
    Runtime.getRuntime()
        .addShutdownHook(new Thread(() -> stop(opened, stopped, startWait), "switch-shutdown"));
  }

  /**
   * The work of the shutdown hook: closes the listener, if the start gives one within {@code
   * startWait}.
   */
  static void stop(
      Future<Optional<AcquirerListener>> opened, CountDownLatch stopped, Duration startWait) {
    try {
      opened.get(startWait.toMillis(), MILLISECONDS).ifPresent(AcquirerListener::close);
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

  private static void awaitShutdown(AcquirerListener listener, CountDownLatch stopped) {
    try {
      // The listener's threads are daemons, so this one keeps the program alive. There is no time
      // after which it should give up, so the timed wait is repeated.
      while (!stopped.await(1, MINUTES)) {
        // Still running.
      }
    } catch (InterruptedException e) {
      // Close first: with the flag set, the close would not wait for the drain.
      listener.close();
      Thread.currentThread().interrupt();
    }
  }

  static SwitchConfig parse(String[] args) {
    SwitchConfig.Builder config = SwitchConfig.builder();
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < args.length; i += 2) {
      String option = args[i];
      if (!option.equals("--bind") && !option.equals("--port")) {
        throw new IllegalArgumentException("unknown argument: " + option);
      }
      if (i + 1 == args.length || args[i + 1].isBlank()) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      if (!seen.add(option)) {
        throw new IllegalArgumentException(option + " is given twice");
      }
      String value = args[i + 1];
      if (option.equals("--bind")) {
        config.address(address(value));
      } else {
        config.port(port(value));
      }
    }
    return config.build();
  }

  private static InetAddress address(String value) {
    try {
      // May ask the system's resolver, which is acceptable once at start-up.
      return InetAddress.getByName(value);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("unknown address: " + value, e);
    }
  }

  private static int port(String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not a port number: " + value, e);
    }
  }
}
