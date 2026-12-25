package cardswitch.acquirer;

import cardswitch.iso.Pan;
import cardswitch.iso.card.TestCards;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Entry point of the acquirer simulator. The {@code echo} command is in docs/design.md section 16,
 * {@code authorize} in section 29.
 */
public final class AcquirerSimMain {

  static final int ALL_ANSWERED = 0;
  static final int RUN_FAILED = 1;
  static final int CANNOT_RUN = 2;

  private static final String USAGE =
      """
      usage: acquirer-sim echo [--host 127.0.0.1] [--port 8583] [--count 1] [--timeout-ms 5000]
             acquirer-sim authorize --bin 99000101 [--host 127.0.0.1] [--port 8583] [--cards 100]
                 [--seed 1] [--count 1] [--amount 1000] [--timeout-ms 20000]\
      """;
  private static final Set<String> ECHO_OPTIONS =
      Set.of("--host", "--port", "--count", "--timeout-ms");
  private static final Set<String> AUTHORIZE_OPTIONS =
      Set.of(
          "--bin", "--host", "--port", "--cards", "--seed", "--count", "--amount", "--timeout-ms");
  private static final int LARGEST_PORT = 0xFFFF;
  private static final Pattern CARD_LIKE = Pattern.compile("[0-9]{12,}");
  private static final int MOST_REQUESTS = 1_000_000;
  private static final int MOST_CARDS = 100_000;
  private static final long LARGEST_AMOUNT = 999_999_999_999L;
  private static final int ONE_DAY_MILLIS = 86_400_000;

  /** What one command does on a connection. */
  private interface Command {
    boolean run(SwitchClient connection, Clock clock, PrintStream out);
  }

  private record Run(String host, int port, Command command) {}

  private AcquirerSimMain() {}

  // The command's output is what it is for.
  @SuppressWarnings("SystemOut")
  public static void main(String[] args) {
    System.exit(run(args, System.out, Clock.systemUTC()));
  }

  /** Runs one command and returns the exit code. */
  static int run(String[] args, PrintStream out, Clock clock) {
    Run run;
    try {
      run = parse(args);
    } catch (IllegalArgumentException e) {
      out.println("acquirer-sim: " + e.getMessage());
      out.println(USAGE);
      return CANNOT_RUN;
    }
    SwitchClient connection;
    try {
      connection = SwitchClient.connect(run.host(), run.port(), out);
    } catch (IOException e) {
      out.println(
          "acquirer-sim: can't connect to "
              + run.host()
              + ":"
              + run.port()
              + ": "
              + e.getMessage());
      return CANNOT_RUN;
    }
    boolean answered = false;
    try (connection) {
      answered = run.command().run(connection, clock, out);
    } catch (IOException e) {
      // Only closing the socket can fail here, and the requests have their result by then.
      out.println("acquirer-sim: close failed: " + e.getMessage());
    }
    return answered ? ALL_ANSWERED : RUN_FAILED;
  }

  private static Run parse(String[] args) {
    if (args.length == 0 || (!args[0].equals("echo") && !args[0].equals("authorize"))) {
      throw new IllegalArgumentException("the command is echo or authorize");
    }
    boolean echo = args[0].equals("echo");
    Map<String, String> options = options(args, echo ? ECHO_OPTIONS : AUTHORIZE_OPTIONS);
    String host = options.getOrDefault("--host", "127.0.0.1");
    // The host is printed, so it must not be able to carry a card number typed by mistake.
    if (CARD_LIKE.matcher(host).find()) {
      throw new IllegalArgumentException("--host must be a host name or an address");
    }
    int port = (int) number(options, "--port", 8583, 1, LARGEST_PORT);
    int count = (int) number(options, "--count", 1, 1, MOST_REQUESTS);
    Duration timeout =
        Duration.ofMillis(number(options, "--timeout-ms", echo ? 5000 : 20_000, 1, ONE_DAY_MILLIS));
    if (echo) {
      return new Run(
          host,
          port,
          (connection, clock, out) -> new EchoClient(connection, clock, out).run(count, timeout));
    }
    String bin = options.get("--bin");
    if (bin == null) {
      throw new IllegalArgumentException("--bin is needed");
    }
    int size = (int) number(options, "--cards", 100, 1, MOST_CARDS);
    long seed = number(options, "--seed", 1, Long.MIN_VALUE, Long.MAX_VALUE);
    long amount = number(options, "--amount", 1000, 1, LARGEST_AMOUNT);
    // The same arguments as the issuer simulator give the same cards. It refuses a BIN outside 99.
    List<Pan> cards = TestCards.deck(bin, size, seed);
    return new Run(
        host,
        port,
        (connection, clock, out) ->
            new AuthorizationClient(connection, clock, out).run(cards, count, amount, timeout));
  }

  /** The options after the command, each with its value. */
  private static Map<String, String> options(String[] args, Set<String> known) {
    Map<String, String> options = new HashMap<>();
    for (int i = 1; i < args.length; i += 2) {
      String option = args[i];
      if (!known.contains(option)) {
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
    return options;
  }

  /** The value of an option that is a number from {@code least} to {@code most}. */
  private static long number(
      Map<String, String> options, String option, long byDefault, long least, long most) {
    String value = options.get(option);
    if (value == null) {
      return byDefault;
    }
    String wanted = option + " must be a number from " + least + " to " + most;
    long number;
    try {
      number = Long.parseLong(value);
    } catch (NumberFormatException _) {
      // Without the cause, which holds the value: it could be a card number.
      throw new IllegalArgumentException(wanted);
    }
    if (number < least || number > most) {
      throw new IllegalArgumentException(wanted);
    }
    return number;
  }
}
