package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.ResponseCode;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.InsertResult.Inserted;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.JournalState;
import cardswitch.server.journal.StoredRequests;
import cardswitch.server.journal.TestDatabase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** {@code switch settle} of docs/design.md section 48, against a real PostgreSQL. */
@Timeout(60)
class SettleCommandTest {

  private static final Instant NOON = Instant.parse("2026-12-24T12:00:00Z");
  private static final Clock NEXT_DAY =
      Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);

  private static TestDatabase server;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @TempDir Path directory;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    try (Database database = Database.open(server.config().build())) {
      server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
      Journal journal =
          new Journal(database, Clock.fixed(NOON, ZoneOffset.UTC), Duration.ofSeconds(1));
      long id =
          ((Inserted) journal.insertForwarded(StoredRequests.next(), "BANK_A", StoredRequests.SENT))
              .id();
      journal.change(
          id,
          JournalState.FORWARDED,
          JournalState.APPROVED,
          ResponseCode.APPROVED,
          Optional.of("A1B2C3"));
    }
  }

  @BeforeEach
  void noDayIsSettled() throws SQLException {
    server.run("TRUNCATE settlement_item, settlement");
  }

  private static Map<String, String> environment(TestDatabase of) {
    DatabaseConfig config = of.config().build();
    return Map.of(
        "DB_URL", config.url(), "DB_USER", config.user(), "DB_PASSWORD", config.password());
  }

  private int run(TestDatabase in, Clock clock, String... args) {
    out.reset();
    err.reset();
    return SettleCommand.run(
        args,
        environment(in),
        clock,
        new PrintStream(out, true, UTF_8),
        new PrintStream(err, true, UTF_8));
  }

  private int settle(Clock clock, String date, Path to) {
    return run(server, clock, "settle", "--date", date, "--out", to.toString());
  }

  private List<String> filesIn(Path where) throws IOException {
    try (Stream<Path> files = Files.list(where)) {
      return files.map(file -> String.valueOf(file.getFileName())).sorted().toList();
    }
  }

  @Test
  void writesTheFile_andASecondRunWritesTheSameBytes() throws IOException {
    assertThat(settle(NEXT_DAY, "2026-12-24", directory)).isZero();
    byte[] first = Files.readAllBytes(directory.resolve("settlement-2026-12-24.csv"));
    Clock later = Clock.offset(NEXT_DAY, Duration.ofHours(5));

    assertThat(settle(later, "2026-12-24", directory)).isZero();

    assertThat(Files.readAllBytes(directory.resolve("settlement-2026-12-24.csv"))).isEqualTo(first);
    assertThat(new String(first, UTF_8))
        .startsWith("HEADER,2026-12-24,2026-12-25T00:00:00Z\r\nSALE,")
        .endsWith("TOTAL,BANK_A,840,1,12345,0,0\r\nTRAILER,1\r\n");
    assertThat(filesIn(directory)).containsExactly("settlement-2026-12-24.csv");
    assertThat(out.toString(UTF_8))
        .contains("wrote settlement-2026-12-24.csv with 1 lines of money");
  }

  @Test
  void aDayThatHasNotEnded_isRefused() throws IOException {
    Clock lastMoment = Clock.fixed(Instant.parse("2026-12-24T23:59:59.999Z"), ZoneOffset.UTC);

    assertThat(settle(lastMoment, "2026-12-24", directory)).isEqualTo(1);

    assertThat(err.toString(UTF_8)).contains("has not ended");
    assertThat(filesIn(directory)).isEmpty();
  }

  @Test
  void anEarlierUnsettledDay_isRefused() throws IOException {
    Clock later = Clock.offset(NEXT_DAY, Duration.ofDays(5));
    assertThat(settle(later, "2026-12-24", directory)).isZero();

    assertThat(settle(later, "2026-12-20", directory)).isEqualTo(1);

    assertThat(err.toString(UTF_8)).contains("is already settled");
    assertThat(filesIn(directory)).containsExactly("settlement-2026-12-24.csv");
  }

  @Test
  void badArguments_failWithoutRepeatingThem() {
    String typed = "7".repeat(9);
    List<String[]> bad =
        List.of(
            new String[] {"settle"},
            new String[] {"settle", "--date", typed, "--out", directory.toString()},
            new String[] {"settle", "--date", "2026-13-01", "--out", directory.toString()},
            new String[] {"settle", "--date", "2026-12-24", "--date", "2026-12-24"},
            new String[] {"settle", "--date", "2026-12-24", "--" + typed, "x"},
            new String[] {"settle", "--date", "2026-12-24", "--out", " "},
            new String[] {"settle", "--date", "2026-12-24", "--out", typed});

    for (String[] args : bad) {
      assertThat(run(server, NEXT_DAY, args)).as(String.join(" ", args)).isEqualTo(2);
      assertThat(err.toString(UTF_8)).startsWith("switch: ").doesNotContain(typed);
    }
  }

  @Test
  void aDatabaseWithoutTheTables_isNotMigrated() throws Exception {
    TestDatabase empty = TestDatabase.create();

    assertThat(
            run(empty, NEXT_DAY, "settle", "--date", "2026-12-24", "--out", directory.toString()))
        .isEqualTo(2);

    assertThat(err.toString(UTF_8)).contains("switch migrate", "sqlstate=42P01");
    assertThat(empty.rows("SELECT * FROM pg_tables WHERE schemaname = 'public'")).isEmpty();
  }

  @Test
  void aReadThatFails_leavesTheOldFileAsItWas() throws Exception {
    assertThat(settle(NEXT_DAY, "2026-12-24", directory)).isZero();
    Path file = directory.resolve("settlement-2026-12-24.csv");
    byte[] old = Files.readAllBytes(file);
    server.run("ALTER TABLE journal RENAME COLUMN merchant_id TO gone");
    try {
      assertThat(settle(NEXT_DAY, "2026-12-24", directory)).isEqualTo(2);
    } finally {
      server.run("ALTER TABLE journal RENAME COLUMN gone TO merchant_id");
    }

    assertThat(err.toString(UTF_8)).contains("settled but could not be read");
    assertThat(Files.readAllBytes(file)).isEqualTo(old);
    assertThat(filesIn(directory)).containsExactly("settlement-2026-12-24.csv");
  }

  @Test
  void aTotalTooLargeToWrite_failsAndLeavesNoFile() throws Exception {
    server.run(
        "ALTER TABLE journal DROP CONSTRAINT journal_amount_range;"
            + " CREATE TEMP TABLE copy AS SELECT * FROM journal;"
            + " UPDATE copy SET stan = '999998', issuer_stan = '999998';"
            + " INSERT INTO journal OVERRIDING SYSTEM VALUE"
            + " SELECT id + 1000, acquirer_id, stan, transmitted_at, state, pan_masked,"
            + " pan_ciphertext, pan_hash, pan_key_version, processing_code, 9223372036854775807,"
            + " currency, local_time, local_date, rrn, terminal_id, merchant_id, issuer_id,"
            + " issuer_stan, issuer_transmitted_at, response_code, auth_code, received_at,"
            + " updated_at FROM copy");
    try {
      assertThat(settle(NEXT_DAY, "2026-12-24", directory)).isEqualTo(2);
    } finally {
      server.run("TRUNCATE settlement_item, settlement; DELETE FROM journal WHERE stan = '999998'");
    }

    assertThat(err.toString(UTF_8)).contains("larger than can be written");
    assertThat(filesIn(directory)).isEmpty();
  }

  @Test
  void aFileThatCannotBeReplaced_leavesNoHalfFile() throws IOException {
    Path target = directory.resolve("settlement-2026-12-24.csv");
    Files.createDirectories(target.resolve("in-the-way"));

    assertThat(settle(NEXT_DAY, "2026-12-24", directory)).isEqualTo(2);

    assertThat(err.toString(UTF_8)).contains("run it again");
    assertThat(filesIn(directory)).containsExactly("settlement-2026-12-24.csv");
    assertThat(filesIn(target)).containsExactly("in-the-way");
  }
}
