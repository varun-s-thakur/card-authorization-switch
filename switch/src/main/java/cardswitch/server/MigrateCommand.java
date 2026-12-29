package cardswitch.server;

import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.DatabaseException;
import java.io.PrintStream;
import java.util.Map;

/**
 * {@code switch migrate} (docs/design.md section 23): brings the tables up to date and ends. The
 * switch does the same at each start. Running it first leaves room to load the issuer rows before
 * the start that reads them, which {@code compose.yaml} does. It needs no card keys.
 */
final class MigrateCommand {

  static final String NAME = "migrate";

  private static final int DONE = 0;
  private static final int FAILED = 2;

  private MigrateCommand() {}

  /**
   * Blocks for at most the limits of the database.
   *
   * @param args with {@link #NAME} as the first
   * @return the exit code
   */
  static int run(String[] args, Map<String, String> environment, PrintStream out, PrintStream err) {
    if (args.length != 1) {
      // Nothing is repeated: it could be a card number.
      err.println("switch: migrate takes no arguments");
      err.println(SwitchMain.USAGE);
      return FAILED;
    }
    try {
      Database.migrate(DatabaseConfig.fromEnvironment(environment));
    } catch (IllegalArgumentException | DatabaseException e) {
      // Both hold no value of the configuration.
      err.println("switch: " + e.getMessage());
      return FAILED;
    }
    out.println("the tables are up to date");
    return DONE;
  }
}
