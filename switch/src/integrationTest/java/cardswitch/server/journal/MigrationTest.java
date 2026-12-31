package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/** The schema of docs/design.md section 20: from nothing, and what each constraint refuses. */
class MigrationTest {

  private static TestDatabase database;

  @BeforeAll
  static void migrateAnEmptyDatabase() throws Exception {
    database = TestDatabase.create();
    assertThat(tables()).as("tables before").isEmpty();
    Database.open(database.config().build()).close();
  }

  @Test
  void emptyDatabase_getsEveryTable_andASecondStartChangesNothing() throws Exception {
    assertThat(tables())
        .containsExactlyInAnyOrder(
            "flyway_schema_history",
            "issuer",
            "route",
            "journal",
            "journal_event",
            "saf",
            "reversal",
            "settlement",
            "settlement_item");
    List<Map<String, String>> history =
        database.rows("SELECT * FROM flyway_schema_history ORDER BY installed_rank");
    assertThat(history)
        .extracting(row -> row.get("version"))
        .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9");

    Database.open(database.config().build()).close();

    assertThat(database.rows("SELECT * FROM flyway_schema_history ORDER BY installed_rank"))
        .isEqualTo(history);
  }

  /**
   * One row that breaks one constraint.
   *
   * @param existing the row that is there already, or null
   * @param row the row that must be refused
   */
  private record Case(
      String constraint, String table, Map<String, String> existing, Map<String, String> row) {

    @Override
    public String toString() {
      return constraint + " " + row;
    }
  }

  /** Good rows, as SQL expressions. The parents exist: issuer BANK_A, journal 1000 and 1001. */
  private static final Map<String, Map<String, String>> GOOD =
      Map.of(
          "settlement",
          Map.of("business_date", "'2026-12-24'", "created_at", "now()"),
          "settlement_item",
          Map.of("business_date", "'2026-12-23'", "journal_id", "1000", "kind", "'SALE'"),
          "issuer",
          Map.of("id", "'BANK_B'", "host", "'127.0.0.1'", "port", "9001"),
          "route",
          Map.of("bin_low", "99000000", "bin_high", "99000099", "issuer_id", "'BANK_A'"),
          "journal",
          journalRow(),
          "journal_event",
          Map.of("journal_id", "1000", "at", "now()", "event", "'received'"),
          "saf",
          safRow(),
          "reversal",
          Map.of(
              "acquirer_id", "'00000123456'",
              "stan", "'000005'",
              "transmitted_at", "'2026-12-24 10:00:09Z'",
              "journal_id", "1000",
              "received_at", "now()"));

  private static Map<String, String> safRow() {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("journal_id", "1000");
    row.put("issuer_id", "'BANK_A'");
    row.put("state", "'PENDING'");
    row.put("reason", "'timeout'");
    row.put("stan", "'000003'");
    row.put("transmitted_at", "'2026-12-24 10:00:09Z'");
    row.put("attempts", "0");
    row.put("refusals", "0");
    row.put("next_attempt_at", "now()");
    row.put("created_at", "now()");
    row.put("updated_at", "now()");
    return row;
  }

  private static Map<String, String> journalRow() {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("acquirer_id", "'00000123456'");
    row.put("stan", "'000002'");
    row.put("transmitted_at", "'2026-12-24 09:59:58Z'");
    row.put("state", "'FORWARDED'");
    row.put("pan_masked", "'999999' || repeat('*', 6) || '1234'");
    row.put("pan_ciphertext", "decode(repeat('00', 44), 'hex')");
    row.put("pan_hash", "decode(repeat('00', 32), 'hex')");
    row.put("pan_key_version", "1");
    row.put("processing_code", "'000000'");
    row.put("amount", "12345");
    row.put("currency", "'840'");
    row.put("local_time", "'150817'");
    row.put("local_date", "'1223'");
    row.put("rrn", "'REF000000001'");
    row.put("terminal_id", "'TERM0001'");
    row.put("merchant_id", "'SAMPLE MERCHANT'");
    row.put("issuer_id", "'BANK_A'");
    row.put("issuer_stan", "'000002'");
    row.put("issuer_transmitted_at", "'2026-12-24 09:59:59Z'");
    row.put("received_at", "now()");
    row.put("updated_at", "now()");
    return row;
  }

  static Stream<Case> cases() {
    Stream<Case> refusals =
        Stream.of(
            new Case("issuer_pkey", "issuer", Map.of(), Map.of()),
            bad("issuer_id_format", "issuer", "id", "''"),
            bad("issuer_id_format", "issuer", "id", "'bank'"),
            bad("issuer_id_format", "issuer", "id", "repeat('A', 21)"),
            bad("issuer_host_present", "issuer", "host", "''"),
            bad("issuer_port_range", "issuer", "port", "0"),
            bad("issuer_port_range", "issuer", "port", "65536"),
            new Case(
                "route_pkey",
                "route",
                Map.of("id", "5"),
                Map.of("id", "5", "bin_low", "99100000", "bin_high", "99100099")),
            bad("route_issuer_fkey", "route", "issuer_id", "'NOBODY'"),
            bad("route_bins", "route", "bin_low", "9999999"),
            bad("route_bins", "route", "bin_high", "100000000"),
            // Both ends of a route are included, so sharing one number is an overlap.
            new Case(
                "route_no_overlap",
                "route",
                Map.of(),
                Map.of("bin_low", "99000099", "bin_high", "99000199")),
            new Case("journal_pkey", "journal", null, Map.of("id", "1000")),
            new Case(
                "journal_idempotency_key", "journal", Map.of(), Map.of("issuer_stan", "'000003'")),
            new Case("journal_issuer_key", "journal", Map.of(), Map.of("stan", "'000003'")),
            bad("journal_issuer_fkey", "journal", "issuer_id", "'NOBODY'"),
            bad("journal_state_known", "journal", "state", "'RECEIVED'"),
            bad("journal_forwarded_has_issuer", "journal", "issuer_id", "NULL"),
            bad("journal_forwarded_has_issuer", "journal", "issuer_stan", "NULL"),
            bad("journal_forwarded_has_issuer", "journal", "issuer_transmitted_at", "NULL"),
            answered("journal_forwarded_has_issuer", "APPROVED", "'00'", "'A1B2C3'", "NULL"),
            answered("journal_forwarded_has_issuer", "DECLINED", "'05'", "NULL", "NULL"),
            answered("journal_forwarded_has_issuer", "TIMED_OUT", "'68'", "NULL", "NULL"),
            answered("journal_forwarded_has_issuer", "REVERSING", "'00'", "'A1B2C3'", "NULL"),
            answered("journal_forwarded_has_issuer", "REVERSED", "'68'", "NULL", "NULL"),
            answered("journal_approved_has_code", "REVERSING", "'05'", "'A1B2C3'", "'000002'"),
            answered("journal_approved_has_code", "REVERSING", "NULL", "'A1B2C3'", "'000002'"),
            answered("journal_approved_has_code", "REVERSING", "'00'", "NULL", "'000002'"),
            answered("journal_timed_out_has_code", "TIMED_OUT", "'05'", "NULL", "'000002'"),
            answered("journal_timed_out_has_code", "TIMED_OUT", "NULL", "NULL", "'000002'"),
            answered("journal_timed_out_has_code", "TIMED_OUT", "'68'", "'A1B2C3'", "'000002'"),
            answered("journal_reversed_has_code", "REVERSED", "'05'", "NULL", "'000002'"),
            answered("journal_reversed_has_code", "REVERSED", "NULL", "NULL", "'000002'"),
            answered("journal_reversed_has_code", "REVERSED", "'68'", "'A1B2C3'", "'000002'"),
            answered("journal_reversed_has_code", "REVERSED", "'00'", "NULL", "'000002'"),
            answered("journal_approved_has_code", "APPROVED", "'05'", "'A1B2C3'", "'000002'"),
            answered("journal_approved_has_code", "APPROVED", "NULL", "'A1B2C3'", "'000002'"),
            answered("journal_approved_has_code", "APPROVED", "'00'", "NULL", "'000002'"),
            answered("journal_not_approved_has_code", "DECLINED", "'00'", "NULL", "'000002'"),
            answered("journal_not_approved_has_code", "DECLINED", "NULL", "NULL", "'000002'"),
            answered("journal_not_approved_has_code", "REFUSED", "'00'", "NULL", "'000002'"),
            answered("journal_not_approved_has_code", "REFUSED", "NULL", "NULL", "'000002'"),
            bad("journal_pan_is_masked", "journal", "pan_masked", "repeat('9', 16)"),
            bad("journal_pan_is_masked", "journal", "pan_masked", "repeat('9', 11) || '*9999'"),
            bad("journal_pan_ciphertext_length", "journal", "pan_ciphertext", bytes(39)),
            bad("journal_pan_ciphertext_length", "journal", "pan_ciphertext", bytes(48)),
            bad("journal_pan_hash_length", "journal", "pan_hash", bytes(31)),
            bad("journal_pan_key_version_range", "journal", "pan_key_version", "0"),
            bad("journal_acquirer_id_format", "journal", "acquirer_id", "'123456'"),
            bad("journal_stan_format", "journal", "stan", "'1'"),
            bad("journal_processing_code_format", "journal", "processing_code", "'00'"),
            bad("journal_amount_range", "journal", "amount", "-1"),
            bad("journal_amount_range", "journal", "amount", "1000000000000"),
            bad("journal_currency_format", "journal", "currency", "'USD'"),
            bad("journal_local_time_format", "journal", "local_time", "'15:08'"),
            bad("journal_local_date_format", "journal", "local_date", "'12-23'"),
            bad("journal_rrn_length", "journal", "rrn", "'REF'"),
            bad("journal_terminal_id_length", "journal", "terminal_id", "'TERM'"),
            bad("journal_merchant_id_length", "journal", "merchant_id", "'SHOP'"),
            bad("journal_issuer_stan_format", "journal", "issuer_stan", "'2'"),
            bad("journal_response_code_length", "journal", "response_code", "'5'"),
            bad("journal_auth_code_length", "journal", "auth_code", "'A'"),
            new Case("journal_event_pkey", "journal_event", Map.of("id", "5"), Map.of("id", "5")),
            bad("journal_event_journal_fkey", "journal_event", "journal_id", "999"),
            bad("journal_event_name_format", "journal_event", "event", "'Two words'"),
            bad("journal_event_detail_length", "journal_event", "detail", "repeat('x', 201)"),
            // Another authorization, so that only the id is the same.
            new Case("settlement_pkey", "settlement", Map.of(), Map.of()),
            new Case(
                "settlement_item_pkey",
                "settlement_item",
                Map.of("id", "5", "journal_id", "1001"),
                Map.of("id", "5")),
            new Case("settlement_item_movement_key", "settlement_item", Map.of(), Map.of()),
            bad(
                "settlement_item_settlement_fkey",
                "settlement_item",
                "business_date",
                "'2000-01-01'"),
            bad("settlement_item_kind_known", "settlement_item", "kind", "'REFUND'"),
            new Case("saf_pkey", "saf", Map.of("id", "5", "journal_id", "1001"), Map.of("id", "5")),
            new Case("saf_journal_key", "saf", Map.of(), Map.of("stan", "'000004'")),
            bad("saf_journal_fkey", "saf", "journal_id", "999"),
            bad("saf_issuer_fkey", "saf", "issuer_id", "'NOBODY'"),
            bad("saf_state_known", "saf", "state", "'SENDING'"),
            bad("saf_reason_known", "saf", "reason", "'boredom'"),
            bad("saf_stan_format", "saf", "stan", "'3'"),
            bad("saf_attempts_range", "saf", "attempts", "-1"),
            bad("saf_pending_has_no_code", "saf", "response_code", "'00'"),
            bad("saf_done_has_code", "saf", "state", "'DONE'"),
            new Case(
                "saf_done_has_code",
                "saf",
                null,
                Map.of("state", "'DONE'", "response_code", "'05'")),
            bad("saf_refusals_range", "saf", "refusals", "-1"),
            new Case("saf_refusals_range", "saf", null, Map.of("attempts", "3", "refusals", "4")),
            deadLetter("0", "'05'"),
            deadLetter("1", "NULL"),
            deadLetter("1", "'00'"),
            deadLetter("1", "'94'"),
            new Case(
                "reversal_pkey",
                "reversal",
                Map.of("id", "5"),
                Map.of("id", "5", "stan", "'000006'")),
            // Another original, so that only the key of the 0400 is the same.
            new Case(
                "reversal_idempotency_key", "reversal", Map.of(), Map.of("journal_id", "1001")),
            bad("reversal_journal_fkey", "reversal", "journal_id", "999"),
            bad("reversal_acquirer_id_format", "reversal", "acquirer_id", "'123456'"),
            bad("reversal_stan_format", "reversal", "stan", "'5'"));
    return Stream.concat(refusals, notNullCases());
  }

  private static Stream<Case> notNullCases() {
    Set<String> mayBeNull = Set.of("issuer_id", "issuer_stan", "issuer_transmitted_at");
    return GOOD.entrySet().stream()
        .flatMap(table ->
            table.getValue().keySet().stream()
                // An id is never null because it is the primary key, like the day of a settlement.
                .filter(column -> !column.equals("id"))
                .filter(column ->
                    !table.getKey().equals("settlement") || !column.equals("business_date"))
                .filter(column -> !table.getKey().equals("journal") || !mayBeNull.contains(column))
                .map(column ->
                    bad(
                        table.getKey() + "_" + column + "_not_null",
                        table.getKey(),
                        column,
                        "NULL")));
  }

  private static Case bad(String constraint, String table, String column, String value) {
    return new Case(constraint, table, null, Map.of(column, value));
  }

  private static Case deadLetter(String refusals, String code) {
    return new Case(
        "saf_dead_letter_was_refused",
        "saf",
        null,
        Map.of(
            "state",
            "'DEAD_LETTER'",
            "attempts",
            "1",
            "refusals",
            refusals,
            "response_code",
            code));
  }

  private static Case answered(
      String constraint, String state, String code, String authCode, String issuerStan) {
    return new Case(
        constraint,
        "journal",
        null,
        Map.of(
            "state", "'" + state + "'",
            "response_code", code,
            "auth_code", authCode,
            "issuer_stan", issuerStan));
  }

  private static String bytes(int count) {
    return "decode(repeat('00', " + count + "), 'hex')";
  }

  /** Refused by that constraint, and by that one only: without it, the same row goes in. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void badRow_isRefusedByItsConstraintOnly(Case test) throws SQLException {
    try (Connection connection = database.connect()) {
      connection.setAutoCommit(false);
      insert(connection, "issuer", Map.of("id", "'BANK_A'"));
      insert(
          connection,
          "journal",
          Map.of("id", "1000", "stan", "'000001'", "issuer_stan", "'000001'"));
      insert(
          connection,
          "journal",
          Map.of("id", "1001", "stan", "'000009'", "issuer_stan", "'000009'"));
      insert(connection, "settlement", Map.of("business_date", "'2026-12-23'"));
      if (test.existing() != null) {
        insert(connection, test.table(), test.existing());
      }
      TestDatabase.run(connection, "SAVEPOINT before");

      assertThat(refusedBy(connection, test)).isEqualTo(test.constraint());

      TestDatabase.run(connection, "ROLLBACK TO before");
      TestDatabase.run(
          connection,
          "ALTER TABLE " + test.table() + " DROP CONSTRAINT " + test.constraint() + " CASCADE");
      assertThat(refusedBy(connection, test)).as("refused without its constraint").isNull();
      connection.rollback();
    }
  }

  /** Advices of T13 to T20 go on as they were, with no refusal counted. */
  @Test
  void databaseWithAdvices_keepsThem_whenTheDeadLettersCome() throws Exception {
    TestDatabase old = TestDatabase.create();
    DatabaseConfig config = old.config().build();
    Flyway.configure()
        .dataSource(config.url(), config.user(), config.password())
        .target("5")
        .load()
        .migrate();
    try (Connection connection = old.connect()) {
      insert(connection, "issuer", Map.of("id", "'BANK_A'"));
      for (String id : List.of("1000", "1001")) {
        String stan = "'00" + id + "'";
        insert(connection, "journal", Map.of("id", id, "stan", stan, "issuer_stan", stan));
      }
      for (String values :
          List.of("(1000, 'BANK_A', 'PENDING', 7, NULL,", "(1001, 'BANK_A', 'DONE', 2, '94',")) {
        TestDatabase.run(
            connection,
            "INSERT INTO saf (journal_id, issuer_id, state, attempts, response_code, reason, stan,"
                + " transmitted_at, next_attempt_at, created_at, updated_at) VALUES "
                + values
                + " 'timeout', '000003', now(), now(), now(), now())");
      }
    }
    List<Map<String, String>> before = old.rows("SELECT * FROM saf ORDER BY id");
    assertThat(before).as("premise").hasSize(2).noneMatch(row -> row.containsKey("refusals"));

    Database.open(config).close();

    before.forEach(row -> row.put("refusals", "0"));
    assertThat(old.rows("SELECT * FROM saf ORDER BY id")).isEqualTo(before);
  }

  @Test
  void everyConstraintOfTheSchema_hasACase() {
    Set<String> tested =
        cases().map(Case::constraint).collect(Collectors.toCollection(TreeSet::new));

    Set<String> inTheSchema =
        database
            .rows(
                """
                SELECT conname FROM pg_constraint
                WHERE conrelid IN
                    ('issuer'::regclass, 'route'::regclass, 'journal'::regclass,
                     'journal_event'::regclass, 'saf'::regclass, 'reversal'::regclass,
                     'settlement'::regclass, 'settlement_item'::regclass)
                  AND conname <> conrelid::regclass || '_id_not_null'
                  AND conname <> 'settlement_business_date_not_null'
                """)
            .stream()
            .map(row -> row.get("conname"))
            .collect(Collectors.toCollection(TreeSet::new));

    assertThat(tested).isEqualTo(inTheSchema);
  }

  /** The good row of the table with some columns changed. */
  private static void insert(Connection connection, String table, Map<String, String> changes)
      throws SQLException {
    Map<String, String> row = new LinkedHashMap<>(GOOD.get(table));
    row.putAll(changes);
    TestDatabase.run(
        connection,
        "INSERT INTO "
            + table
            + " ("
            + String.join(", ", row.keySet())
            + ")"
            + (table.equals("issuer") ? "" : " OVERRIDING SYSTEM VALUE")
            + " VALUES ("
            + String.join(", ", row.values())
            + ")");
  }

  /** The name of the constraint that refuses the row, or null if it goes in. */
  private static String refusedBy(Connection connection, Case test) throws SQLException {
    try {
      insert(connection, test.table(), test.row());
      return null;
    } catch (PSQLException e) {
      ServerErrorMessage error = e.getServerErrorMessage();
      // For a NOT NULL the server names the column only.
      return e.getSQLState().equals("23502")
          ? error.getTable() + "_" + error.getColumn() + "_not_null"
          : error.getConstraint();
    }
  }

  private static List<String> tables() {
    return database.rows("SELECT tablename FROM pg_tables WHERE schemaname = 'public'").stream()
        .map(row -> row.get("tablename"))
        .toList();
  }
}
