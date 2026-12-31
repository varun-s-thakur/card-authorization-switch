package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.SettlementResult;
import cardswitch.server.journal.SettlementStore;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

/**
 * {@code switch settle --date <yyyy-mm-dd> --out <dir>} (docs/design.md section 48): settles one
 * UTC day and writes its file. It runs beside a switch, starts none, never migrates and needs no
 * card keys. Run again, it writes the same file.
 */
final class SettleCommand {

  static final String NAME = "settle";

  private static final int WRITTEN = 0;
  private static final int REFUSED = 1;
  private static final int FAILED = 2;

  /** The statement looks at the whole journal, so the limits of the switch are too short. */
  private static final Duration STATEMENT_TIMEOUT = Duration.ofMinutes(5);

  /** A second run of a day waits for the first as long as that one may take. */
  private static final Duration LOCK_TIMEOUT = STATEMENT_TIMEOUT;

  private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(310);

  /** How long the file may hang between two parts before the server ends the read. */
  private static final Duration IDLE_LIMIT = Duration.ofSeconds(60);

  private SettleCommand() {}

  private record Options(LocalDate date, Path out) {}

  /**
   * Blocks for at most the limits above and the time the file takes.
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
    Options options;
    DatabaseConfig database;
    try {
      options = parse(args);
      database = limits(environment);
    } catch (IllegalArgumentException e) {
      // Neither holds a value that was typed or read.
      err.println("switch: " + e.getMessage());
      return FAILED;
    }
    Instant end = options.date().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
    if (clock.instant().isBefore(end)) {
      err.println("switch: that day has not ended yet, in UTC");
      return REFUSED;
    }
    if (!Files.isDirectory(options.out())) {
      err.println("switch: --out is not a directory");
      return FAILED;
    }
    boolean settled = false;
    try (Connection connection = Database.connect(database)) {
      SettlementResult result = SettlementStore.settle(connection, options.date(), clock);
      return switch (result) {
        case SettlementResult.LaterDaySettled(LocalDate next) -> {
          err.println(
              "switch: "
                  + next
                  + " is already settled, so an earlier day can't be. What it would have held is"
                  + " in that file or a later one");
          yield REFUSED;
        }
        case SettlementResult.Settled(Instant createdAt) -> {
          settled = true;
          String name = "settlement-" + options.date() + ".csv";
          long items = write(connection, options, name, createdAt);
          out.println("wrote " + name + " with " + items + " lines of money");
          yield WRITTEN;
        }
      };
    } catch (SQLException e) {
      // Never its text, which can quote a row.
      err.println("switch: " + describe(e, settled));
      return FAILED;
    } catch (ArithmeticException e) {
      err.println(
          "switch: a total is larger than can be written. The day is settled but has no file");
      return FAILED;
    } catch (IOException e) {
      err.println(
          "switch: the file could not be written ("
              + e.getClass().getSimpleName()
              + "). The day is settled: run it again for the file");
      return FAILED;
    }
  }

  private static String describe(SQLException e, boolean settled) {
    String state = e.getSQLState() == null ? "none" : e.getSQLState();
    String what =
        switch (state) {
          case "23505" -> "another run settled some of these rows, run it again";
          case "42P01" -> "the tables are not there yet, run `switch migrate`";
          default ->
              settled
                  ? "the day is settled but could not be read, run it again for the file"
                  : "the database failed. Run it again: a day is settled at most once";
        };
    return what + " (sqlstate=" + state + ")";
  }

  /** A reader never sees half a file: it is written beside the old one and renamed. */
  private static long write(Connection connection, Options options, String name, Instant createdAt)
      throws SQLException, IOException {
    Path temporary = options.out().resolve(name + "." + UUID.randomUUID() + ".tmp");
    try {
      long items;
      // Not createTempFile, which would let nobody but the owner read the file.
      try (Writer writer = Files.newBufferedWriter(temporary, UTF_8, CREATE_NEW)) {
        SettlementFile file = new SettlementFile(writer, options.date(), createdAt);
        SettlementStore.items(connection, options.date(), IDLE_LIMIT, file::add);
        items = file.finish();
      }
      Files.move(temporary, options.out().resolve(name), ATOMIC_MOVE);
      return items;
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static DatabaseConfig limits(Map<String, String> environment) {
    DatabaseConfig plain = DatabaseConfig.fromEnvironment(environment);
    return DatabaseConfig.builder(plain.url(), plain.user(), plain.password())
        .statementTimeout(STATEMENT_TIMEOUT)
        .lockTimeout(LOCK_TIMEOUT)
        .socketTimeout(SOCKET_TIMEOUT)
        .build();
  }

  /** No argument is repeated in an error: it could be a card number. */
  private static Options parse(String[] args) {
    String usage = "settle needs --date <yyyy-mm-dd> and --out <directory>";
    if (args.length != 5) {
      throw new IllegalArgumentException(usage);
    }
    LocalDate date = null;
    Path out = null;
    for (int i = 1; i < args.length; i += 2) {
      String value = args[i + 1];
      if (args[i].equals("--date") && date == null && value.matches("\\d{4}-\\d{2}-\\d{2}")) {
        try {
          date = LocalDate.parse(value);
        } catch (DateTimeParseException e) {
          throw new IllegalArgumentException("--date is not a day of the calendar", e);
        }
      } else if (args[i].equals("--out") && out == null && !value.isBlank()) {
        try {
          out = Path.of(value);
        } catch (InvalidPathException e) {
          throw new IllegalArgumentException("--out is not a path", e);
        }
      } else {
        throw new IllegalArgumentException(usage);
      }
    }
    if (date == null || out == null) {
      throw new IllegalArgumentException(usage);
    }
    return new Options(date, out);
  }
}
