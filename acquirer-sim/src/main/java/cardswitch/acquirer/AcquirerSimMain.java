package cardswitch.acquirer;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Entry point of the acquirer simulator. The {@code echo} command is in docs/design.md section 16.
 */
public final class AcquirerSimMain {

  static final int ALL_MATCHED = 0;
  static final int ECHO_FAILED = 1;
  static final int CANNOT_RUN = 2;

  private static final String USAGE =
      "usage: acquirer-sim echo [--host 127.0.0.1] [--port 8583] [--count 1] [--timeout-ms 5000]";
  private static final Set<String> OPTIONS = Set.of("--host", "--port", "--count", "--timeout-ms");
  private static final int LARGEST_PORT = 0xFFFF;
  private static final int MOST_ECHOES = 1_000_000;
  private static final int ONE_DAY_MILLIS = 86_400_000;

  private record Echo(String host, int port, int count, Duration timeout) {}

  private AcquirerSimMain() {}

  // The command's output is what it is for.
  @SuppressWarnings("SystemOut")
  public static void main(String[] args) {
    System.exit(run(args, System.out, Clock.systemUTC()));
  }

  /** Runs one command and returns the exit code. */
  static int run(String[] args, PrintStream out, Clock clock) {
    Echo echo;
    try {
      echo = parse(args);
    } catch (IllegalArgumentException e) {
      out.println("acquirer-sim: " + e.getMessage());
      out.println(USAGE);
      return CANNOT_RUN;
    }
    EchoClient client;
    try {
      client = EchoClient.connect(echo.host(), echo.port(), clock, out);
    } catch (IOException e) {
      out.println(
          "acquirer-sim: can't connect to "
              + echo.host()
              + ":"
              + echo.port()
              + ": "
              + e.getMessage());
      return CANNOT_RUN;
    }
    boolean allMatched = false;
    try (client) {
      allMatched = client.run(echo.count(), echo.timeout());
    } catch (IOException e) {
      // Only closing the socket can fail here, and the echoes have their result by then.
      out.println("acquirer-sim: close failed: " + e.getMessage());
    }
    return allMatched ? ALL_MATCHED : ECHO_FAILED;
  }

  private static Echo parse(String[] args) {
    if (args.length == 0 || !args[0].equals("echo")) {
      throw new IllegalArgumentException("the command is echo");
    }
    Map<String, String> options = new HashMap<>();
    for (int i = 1; i < args.length; i += 2) {
      String option = args[i];
      if (!OPTIONS.contains(option)) {
        throw new IllegalArgumentException("unknown argument: " + option);
      }
      if (i + 1 == args.length || args[i + 1].isBlank()) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      if (options.put(option, args[i + 1]) != null) {
        throw new IllegalArgumentException(option + " is given twice");
      }
    }
    return new Echo(
        options.getOrDefault("--host", "127.0.0.1"),
        number(options, "--port", 8583, LARGEST_PORT),
        number(options, "--count", 1, MOST_ECHOES),
        Duration.ofMillis(number(options, "--timeout-ms", 5000, ONE_DAY_MILLIS)));
  }

  /** The value of an option that is a number from 1 to {@code most}. */
  private static int number(Map<String, String> options, String option, int byDefault, int most) {
    String value = options.get(option);
    if (value == null) {
      return byDefault;
    }
    String wanted = option + " must be a number from 1 to " + most;
    int number;
    try {
      number = Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(wanted, e);
    }
    if (number < 1 || number > most) {
      throw new IllegalArgumentException(wanted);
    }
    return number;
  }
}
