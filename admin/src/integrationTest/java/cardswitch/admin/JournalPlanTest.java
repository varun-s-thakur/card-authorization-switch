package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Each search, detail and list of advices of the console uses an index (docs/design.md section 47);
 * only the short list of the issuers is read whole. The statements are those that {@link Journal}
 * sends, taken on their way to the database, and not a copy of them. They run as {@code
 * console_reader}.
 */
@Timeout(60)
class JournalPlanTest {

  /** The time of row n of {@code journal} is this and n seconds. */
  private static final OffsetDateTime START =
      OffsetDateTime.of(2026, 12, 24, 0, 0, 0, 0, ZoneOffset.UTC);

  private static final int ROWS = 10_000;
  private static final int PAGE = 50;

  private static AdminDatabase database;
  private static DataSource reader;

  @BeforeAll
  @Timeout(120)
  static void fillADatabase() throws Exception {
    database = AdminDatabase.create();
    // PostgreSQL ends a statement after 5 s, but nothing would end the wait for a dead connection.
    reader =
        new DriverManagerDataSource(
            database.url() + "?connectTimeout=10&socketTimeout=30",
            "console_reader",
            AdminDatabase.PASSWORD);
    fill();
  }

  /**
   * Of 100 payments 93 are approved, as on a normal day. The queue is long, as after an outage: a
   * short one would hide a plan that reads the whole table (lesson L61).
   */
  private static void fill() throws SQLException {
    database.run(
        """
        INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001), ('BANK_B', '127.0.0.1', 9002);

        INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked, pan_ciphertext,
          pan_hash, pan_key_version, processing_code, amount, currency, local_time, local_date, rrn,
          terminal_id, merchant_id, issuer_id, issuer_stan, issuer_transmitted_at, response_code,
          auth_code, received_at, updated_at)
        SELECT lpad((n % 3)::text, 11, '0'), lpad(n::text, 6, '0'), at, state,
          '999999' || repeat('*', 6) || lpad((n * 7919 % 10000)::text, 4, '0'),
          decode(repeat('00', 44), 'hex'), decode(repeat('00', 32), 'hex'), 1, '000000', n, '840',
          '150817', '1223', 'REF' || lpad(n::text, 9, '0'), 'TERM0001', 'SAMPLE MERCHANT',
          CASE WHEN n % 2 = 0 THEN 'BANK_A' ELSE 'BANK_B' END, lpad(n::text, 6, '0'), at,
          CASE state WHEN 'FORWARDED' THEN NULL WHEN 'APPROVED' THEN '00' WHEN 'DECLINED' THEN '05'
            WHEN 'REFUSED' THEN '91' ELSE '68' END,
          CASE state WHEN 'APPROVED' THEN 'A1B2C3' END, at, at
        FROM (
          SELECT n, timestamptz '2026-12-24 00:00:00Z' + n * interval '1 second' AS at,
            CASE WHEN n > 9990 THEN 'FORWARDED' WHEN n % 100 < 93 THEN 'APPROVED'
              WHEN n % 100 < 97 THEN 'DECLINED' WHEN n % 100 = 97 THEN 'REFUSED'
              WHEN n % 1000 = 98 THEN 'TIMED_OUT' ELSE 'REVERSED' END AS state
          FROM generate_series(1, 10000) n) rows
        ORDER BY n;

        INSERT INTO journal_event (journal_id, at, event, from_state, to_state)
        SELECT id, received_at, event, NULL, state
        FROM journal, (VALUES ('received'), ('state_changed')) events (event) ORDER BY id;

        INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at)
        SELECT acquirer_id, stan, transmitted_at, id, received_at FROM journal WHERE id <= 2000;

        INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,
          refusals, next_attempt_at, response_code, created_at, updated_at)
        SELECT id, issuer_id, state, 'timeout', stan, received_at, 10, refusals, received_at, code,
          received_at, received_at
        FROM (
          SELECT id, issuer_id, stan, received_at,
            CASE WHEN id % 500 = 0 THEN 'DEAD_LETTER' WHEN id % 10 = 0 THEN 'DONE' ELSE 'PENDING' END
              AS state,
            CASE WHEN id % 500 = 0 THEN 10 ELSE 0 END AS refusals,
            CASE WHEN id % 500 = 0 THEN '96' WHEN id % 10 = 0 THEN '00' END AS code
          FROM journal WHERE id <= 5000) advices
        ORDER BY id;
        """);
    database.run("ANALYZE");
    assertThat(database.number("SELECT count(*) FROM journal")).isEqualTo(ROWS);
  }

  /**
   * One question of the console.
   *
   * @param indexes what the plan of each of its statements must use, in their order
   */
  private record Question(String name, List<String> indexes, Consumer<Journal> ask) {

    @Override
    public String toString() {
      return name;
    }
  }

  private static Question list(String name, String index, Consumer<Search> filter) {
    Search search = new Search();
    filter.accept(search);
    return new Question(
        name,
        List.of(index),
        journal -> assertThat(journal.transactions(search.all()).items()).isNotEmpty());
  }

  private static Question advices(String name, OpenAdviceState state, Optional<Cursor> after) {
    return new Question(
        name,
        List.of("saf_waiting"),
        journal -> assertThat(journal.advices(state, after, PAGE).items()).isNotEmpty());
  }

  /** The filters of a search, each empty until a test sets it. */
  private static final class Search {
    private Optional<String> rrn = Optional.empty();
    private Optional<String> stan = Optional.empty();
    private Optional<String> last4 = Optional.empty();
    private Optional<TransactionState> state = Optional.empty();
    private Optional<String> code = Optional.empty();
    private Optional<OffsetDateTime> from = Optional.empty();
    private Optional<OffsetDateTime> to = Optional.empty();
    private Optional<Cursor> cursor = Optional.empty();

    private TransactionSearch all() {
      return new TransactionSearch(rrn, stan, last4, state, code, from, to, cursor, PAGE);
    }

    private void between(int first, int last) {
      from = Optional.of(START.plusSeconds(first));
      to = Optional.of(START.plusSeconds(last));
    }
  }

  private static Cursor cursor(int row) {
    return new Cursor(START.plusSeconds(row).toInstant(), row);
  }

  static Stream<Question> questions() {
    return Stream.of(
        list("newest", "journal_received", _ -> {}),
        list("next page", "journal_received", all -> all.cursor = Optional.of(cursor(5000))),
        list("time range", "journal_received", all -> all.between(3000, 3100)),
        list("rrn", "journal_rrn", all -> all.rrn = Optional.of("REF000004711")),
        list("stan", "journal_idempotency_key", all -> all.stan = Optional.of("004711")),
        list("last 4 digits", "journal_last4", all -> all.last4 = Optional.of("7919")),
        list(
            "a common state",
            "journal_state",
            all -> all.state = Optional.of(TransactionState.DECLINED)),
        list(
            "a rare state",
            "journal_state",
            all -> all.state = Optional.of(TransactionState.TIMED_OUT)),
        list(
            "unfinished",
            "journal_unfinished",
            all -> all.state = Optional.of(TransactionState.FORWARDED)),
        list(
            "approved",
            "journal_received",
            all -> all.state = Optional.of(TransactionState.APPROVED)),
        list("a code", "journal_code", all -> all.code = Optional.of("91")),
        list("code 00", "journal_received", all -> all.code = Optional.of("00")),
        list(
            "state, last 4 digits and range",
            "journal_last4",
            all -> {
              all.state = Optional.of(TransactionState.APPROVED);
              all.last4 = Optional.of("7919");
              all.between(1, 9000);
            }),
        new Question(
            "one transaction, its trail, its reversals and its advice",
            List.of("journal_pkey", "journal_event_journal", "reversal_journal", "saf_journal_key"),
            journal -> assertThat(journal.transaction(1234).orElseThrow().advice()).isNotNull()),
        advices("advices that wait", OpenAdviceState.PENDING, Optional.empty()),
        advices("more advices that wait", OpenAdviceState.PENDING, Optional.of(cursor(2000))),
        advices("dead letters", OpenAdviceState.DEAD_LETTER, Optional.empty()));
  }

  @ParameterizedTest
  @MethodSource("questions")
  void eachStatement_usesItsIndex_andNoSequentialScan(Question question) throws Exception {
    List<String> sent = new ArrayList<>();
    question.ask().accept(new Journal(JdbcClient.create(new Listening(reader, sent))));

    assertThat(sent).hasSameSizeAs(question.indexes());
    for (int i = 0; i < sent.size(); i++) {
      assertThat(plan(sent.get(i)))
          .as(sent.get(i))
          .contains(" " + question.indexes().get(i) + " ")
          .doesNotContain("Seq Scan");
    }
  }

  private static String plan(String sql) throws SQLException {
    try (Connection connection = reader.getConnection();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("EXPLAIN " + sql)) {
      StringBuilder plan = new StringBuilder();
      while (rows.next()) {
        plan.append(rows.getString(1)).append('\n');
      }
      return plan.toString();
    }
  }

  /**
   * Writes down each query as it is sent: the driver's text of a statement has the values in it.
   */
  private static final class Listening extends DelegatingDataSource {

    private final List<String> sent;

    Listening(DataSource target, List<String> sent) {
      super(target);
      this.sent = sent;
    }

    @Override
    public Connection getConnection() throws SQLException {
      Connection connection = super.getConnection();
      return wrap(
          Connection.class,
          (_, method, arguments) -> {
            Object result = call(connection, method, arguments);
            return result instanceof PreparedStatement statement ? listening(statement) : result;
          });
    }

    private PreparedStatement listening(PreparedStatement statement) {
      return wrap(
          PreparedStatement.class,
          (_, method, arguments) -> {
            if (method.getName().equals("executeQuery")) {
              sent.add(statement.toString());
            }
            return call(statement, method, arguments);
          });
    }

    private static <T> T wrap(Class<T> type, InvocationHandler handler) {
      return type.cast(
          Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object call(Object target, java.lang.reflect.Method method, Object[] arguments)
        throws Throwable {
      try {
        return method.invoke(target, arguments);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }
}
