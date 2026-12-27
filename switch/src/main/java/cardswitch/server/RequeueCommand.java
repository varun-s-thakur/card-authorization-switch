package cardswitch.server;

import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.DeadLetters;
import cardswitch.server.journal.RequeueResult;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.postgresql.util.PSQLException;

/**
 * {@code switch requeue <id>} (docs/design.md section 37): puts one dead letter back in the queue
 * of a switch that may be running. It starts no switch, and never migrates: a command that is newer
 * than the running switch must not change the tables under it.
 */
final class RequeueCommand {

  static final String NAME = "requeue";

  private static final int QUEUED = 0;
  private static final int NOT_A_DEAD_LETTER = 1;
  private static final int FAILED = 2;

  /**
   * At most 11 digits, which no journal reaches. A card number has 12 or more, so one that is typed
   * by mistake stops here, before the database or its driver could log it.
   */
  private static final Pattern ID = Pattern.compile("[0-9]{1,11}");

  /** SQLStates after which a commit may have gone through all the same. */
  private static final List<String> UNSURE = List.of("08", "53", "57P", "58");

  private RequeueCommand() {}

  /**
   * Blocks for at most the limits of the database.
   *
   * @param args with {@link #NAME} as the first
   * @return the exit code
   */
  static int run(
      String[] args,
      Map<String, String> environment,
      Clock clock,
      PrintStream out,
      PrintStream err) {
    if (args.length != 2 || !ID.matcher(args[1]).matches()) {
      // The argument is not repeated: it could be a card number.
      err.println("switch: requeue needs one id, the number after id= in event=dead_letter");
      err.println(SwitchMain.USAGE);
      return FAILED;
    }
    DatabaseConfig database;
    try {
      database = DatabaseConfig.fromEnvironment(environment);
    } catch (IllegalArgumentException e) {
      // It names the variable and never holds its value.
      err.println("switch: " + e.getMessage());
      return FAILED;
    }
    boolean connected = false;
    try (Connection connection = Database.connect(database)) {
      connected = true;
      return report(DeadLetters.requeue(connection, Long.parseLong(args[1]), clock), out, err);
    } catch (SQLException e) {
      // Never its text, which can quote the row.
      String state = e.getSQLState() == null ? "none" : e.getSQLState();
      if (!connected) {
        err.println("switch: can't connect to the database (sqlstate=" + state + ")");
      } else if (isRolledBack(e)) {
        err.println("switch: nothing was changed, the database refused (sqlstate=" + state + ")");
      } else {
        err.println(
            "switch: it is not known whether the advice was queued (sqlstate="
                + state
                + "). Run it again: PENDING or DONE then means that it was");
      }
      return FAILED;
    }
  }

  private static int report(RequeueResult result, PrintStream out, PrintStream err) {
    return switch (result) {
      case RequeueResult.Queued _ -> {
        out.println("queued again, due at once");
        yield QUEUED;
      }
      case RequeueResult.OtherState(String state) -> {
        err.println("switch: not a dead letter, the advice is " + state);
        yield NOT_A_DEAD_LETTER;
      }
      case RequeueResult.NoAdvice _ -> {
        err.println("switch: not a dead letter, there is no advice for this id");
        yield NOT_A_DEAD_LETTER;
      }
    };
  }

  /**
   * True if the server itself said that the statement failed. The commit may have gone through
   * without its word, or when it lost a connection (class 08), ran out of resources (53), ended the
   * session (57P) or had a fault of its system (58), as those can come from a server that stops.
   */
  static boolean isRolledBack(SQLException e) {
    return e instanceof PSQLException fromServer
        && fromServer.getServerErrorMessage() != null
        && UNSURE.stream().noneMatch(String.valueOf(e.getSQLState())::startsWith);
  }
}
