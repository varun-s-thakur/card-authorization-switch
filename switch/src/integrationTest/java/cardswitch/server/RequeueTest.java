package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.server.card.PanKeys;
import cardswitch.server.journal.ChangeResult;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.DeadLetters;
import cardswitch.server.journal.InsertResult.Inserted;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.RequeueResult;
import cardswitch.server.journal.ReversalReason;
import cardswitch.server.journal.StoredRequests;
import cardswitch.server.journal.TestDatabase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@code switch requeue <id>} of docs/design.md section 37, against a real PostgreSQL. */
@Timeout(60)
class RequeueTest {

  /** How long a test looks for a message that must not come. A correct switch can't fail it. */
  private static final Duration QUIET = Duration.ofMillis(200);

  private static final Clock CLOCK = Clock.systemUTC();

  private static TestDatabase server;
  private static Database database;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    database = Database.open(server.config().build());
    server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
    server.run(
        "CREATE FUNCTION end_session() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN PERFORM pg_terminate_backend(pg_backend_pid()); RETURN NEW; END $$");
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  @AfterEach
  void emptyTheQueue() throws Exception {
    server.run("DROP TRIGGER IF EXISTS test ON saf");
    server.run("DELETE FROM saf");
  }

  /** Without the card keys: the command does not need them. */
  private static Map<String, String> environment(TestDatabase of) {
    DatabaseConfig config = of.config().build();
    return Map.of(
        "DB_URL", config.url(), "DB_USER", config.user(), "DB_PASSWORD", config.password());
  }

  private int requeue(TestDatabase in, String id) {
    out.reset();
    err.reset();
    return SwitchMain.run(
        new String[] {"requeue", id},
        environment(in),
        new PrintStream(out, true, UTF_8),
        new PrintStream(err, true, UTF_8));
  }

  /** Long limits, for a lock that is held until everybody waits for it. */
  private static DatabaseConfig patient() {
    return server
        .config()
        .lockTimeout(Duration.ofSeconds(30))
        .statementTimeout(Duration.ofSeconds(40))
        .socketTimeout(Duration.ofSeconds(50))
        .build();
  }

  private static long timedOut() {
    Journal journal = new Journal(database, CLOCK, Duration.ofSeconds(1));
    // Field 7 has whole seconds.
    Instant sent = CLOCK.instant().truncatedTo(ChronoUnit.SECONDS);
    long id = ((Inserted) journal.insertForwarded(StoredRequests.next(), "BANK_A", sent)).id();
    assertThat(journal.timeOut(id, ReversalReason.TIMEOUT)).isEqualTo(new ChangeResult.Changed());
    return id;
  }

  private static long deadLetter() throws Exception {
    long id = timedOut();
    server.run(
        "UPDATE saf SET state = 'DEAD_LETTER', attempts = 12, refusals = 10, response_code = '30',"
            + " next_attempt_at = now() + interval '30 min' WHERE journal_id = "
            + id);
    return id;
  }

  private static Map<String, String> advice(long id) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + id).getFirst();
  }

  private static List<String> events(long id) {
    return server
        .rows(
            "SELECT concat(event, ' ' || detail) AS what FROM journal_event WHERE journal_id = "
                + id
                + " ORDER BY id")
        .stream()
        .map(row -> row.get("what"))
        .toList();
  }

  private static long requeuedEvents(long id) {
    return events(id).stream().filter(event -> event.startsWith("requeued ")).count();
  }

  @Test
  void deadLetter_isSentAgainByARunningSwitch_andEndsAsDone() throws Exception {
    long id = deadLetter();
    String stan = advice(id).get("stan");
    try (ScriptedIssuer issuer = new ScriptedIssuer()) {
      server.run("UPDATE issuer SET port = " + issuer.address("BANK_A").port());
      try (SwitchServer _ =
          SwitchServer.open(
              SwitchConfig.builder().port(0).metricsPort(0).build(),
              server.config().build(),
              PanKeys.fromEnvironment(StoredRequests.KEYS),
              TestLinks.quick().adviceIdlePause(Duration.ofMillis(5)).build(),
              CLOCK)) {
        try (Peer atIssuer = issuer.acceptUp()) {
          atIssuer.assertNothingArrivesFor(QUIET);

          assertThat(requeue(server, Long.toString(id))).as(err.toString(UTF_8)).isZero();

          IsoMessage sent = atIssuer.receive().orElseThrow();
          assertThat(sent.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
          assertThat(sent.get(Field.STAN)).contains(stan);
          atIssuer.send(answerTo(sent));
          Await.until("the advice to be done", () -> advice(id).get("state").equals("DONE"));
        }
      }
    }
    assertThat(out.toString(UTF_8).strip()).isEqualTo("queued again, due at once");
    assertThat(err.toString(UTF_8)).isEmpty();
    assertThat(events(id))
        .endsWith(
            "requeued after 12 attempts and 10 refusals, the last with 30",
            "state_changed advice confirmed with 00");
  }

  @Test
  void requeuedAdvice_startsAgain_andIsDueAtOnce() throws Exception {
    long id = deadLetter();

    assertThat(requeue(server, Long.toString(id))).isZero();

    Map<String, String> after = advice(id);
    assertThat(after)
        .containsEntry("state", "PENDING")
        .containsEntry("attempts", "1")
        .containsEntry("refusals", "0")
        .containsEntry("response_code", null)
        .containsEntry("next_attempt_at", after.get("updated_at"));
    assertThat(requeue(server, Long.toString(id))).as("a second run").isEqualTo(1);
    assertThat(err.toString(UTF_8).strip())
        .isEqualTo("switch: not a dead letter, the advice is PENDING");
    assertThat(advice(id)).isEqualTo(after);
    assertThat(requeuedEvents(id)).isEqualTo(1);
  }

  @Test
  void adviceThatIsNoDeadLetter_staysAsItIs() throws Exception {
    long pending = timedOut();
    long done = timedOut();
    server.run("UPDATE saf SET state = 'DONE', response_code = '00' WHERE journal_id = " + done);
    for (Map.Entry<Long, String> one : Map.of(pending, "PENDING", done, "DONE").entrySet()) {
      Map<String, String> before = advice(one.getKey());
      List<String> eventsBefore = events(one.getKey());

      assertThat(requeue(server, one.getKey().toString())).isEqualTo(1);

      assertThat(err.toString(UTF_8).strip())
          .isEqualTo("switch: not a dead letter, the advice is " + one.getValue());
      assertThat(advice(one.getKey())).isEqualTo(before);
      assertThat(events(one.getKey())).isEqualTo(eventsBefore);
    }
  }

  @Test
  void idWithoutAnAdvice_givesOne_andIsNotRepeated() {
    assertThat(requeue(server, "99999999999")).isEqualTo(1);

    assertThat(err.toString(UTF_8).strip())
        .isEqualTo("switch: not a dead letter, there is no advice for this id");
    assertThat(out.toString(UTF_8)).isEmpty();
  }

  /** Both wait for the journal row, and must not have the advice while they do. */
  @Test
  void twoAtOnce_queueItOnce() throws Exception {
    long id = deadLetter();
    try (Connection holder = server.connect();
        Connection one = Database.connect(patient());
        Connection two = Database.connect(patient());
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");
      Future<RequeueResult> first = threads.submit(() -> DeadLetters.requeue(one, id, CLOCK));
      Future<RequeueResult> second = threads.submit(() -> DeadLetters.requeue(two, id, CLOCK));
      try {
        Await.until("both to wait for the lock", () -> server.waitingForALock() == 2);
        // Fails at once if one of them has the advice.
        TestDatabase.run(
            holder, "SELECT id FROM saf WHERE journal_id = " + id + " FOR UPDATE NOWAIT");
      } finally {
        holder.rollback();
      }

      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(
              new RequeueResult.Queued(), new RequeueResult.OtherState("PENDING"));
    }
    assertThat(requeuedEvents(id)).isEqualTo(1);
  }

  /** The holder is the last refusal: it commits while the command waits for it. */
  @Test
  void adviceThatBecomesADeadLetterMeanwhile_isQueued() throws Exception {
    long id = timedOut();
    try (Connection holder = server.connect();
        Connection own = Database.connect(patient());
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      becomesADeadLetter(holder, id);
      Future<RequeueResult> requeue = threads.submit(() -> DeadLetters.requeue(own, id, CLOCK));
      try {
        Await.until("it to wait for the lock", () -> server.waitingForALock() == 1);
      } finally {
        holder.commit();
      }

      assertThat(requeue.get(20, TimeUnit.SECONDS)).isEqualTo(new RequeueResult.Queued());
    }
    assertThat(advice(id)).containsEntry("state", "PENDING").containsEntry("refusals", "0");
  }

  /** The same, but another run is first with the new dead letter, just before the second try. */
  @Test
  void adviceThatAnotherRunPutBackFirst_isReportedAsPending() throws Exception {
    long id = timedOut();
    AtomicInteger looks = new AtomicInteger();
    AtomicInteger otherRun = new AtomicInteger(-1);
    // Each try looks at the clock before its statement.
    Clock clock =
        new Clock() {
          @Override
          public Instant instant() {
            if (looks.incrementAndGet() == 2) {
              otherRun.set(requeue(server, Long.toString(id)));
            }
            return CLOCK.instant();
          }

          @Override
          public ZoneId getZone() {
            return CLOCK.getZone();
          }

          @Override
          public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
          }
        };
    try (Connection holder = server.connect();
        Connection own = Database.connect(patient());
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      becomesADeadLetter(holder, id);
      Future<RequeueResult> requeue = threads.submit(() -> DeadLetters.requeue(own, id, clock));
      try {
        Await.until("it to wait for the lock", () -> server.waitingForALock() == 1);
      } finally {
        holder.commit();
      }

      assertThat(requeue.get(20, TimeUnit.SECONDS))
          .isEqualTo(new RequeueResult.OtherState("PENDING"));
    }
    assertThat(otherRun).as("exit code of the other run").hasValue(0);
    assertThat(requeuedEvents(id)).isEqualTo(1);
  }

  /** As the last refusal does, up to its commit. */
  private static void becomesADeadLetter(Connection holder, long id) throws Exception {
    holder.setAutoCommit(false);
    TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");
    TestDatabase.run(
        holder,
        "UPDATE saf SET state = 'DEAD_LETTER', attempts = 10, refusals = 10, response_code = '12'"
            + " WHERE journal_id = "
            + id);
  }

  @Test
  void emptyDatabase_exitsWith2_andStaysEmpty() throws Exception {
    TestDatabase empty = TestDatabase.create();

    assertThat(requeue(empty, "1")).isEqualTo(2);

    assertThat(err.toString(UTF_8).strip())
        .isEqualTo("switch: nothing was changed, the database refused (sqlstate=42P01)");
    assertThat(empty.rows("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")).isEmpty();
  }

  /** The switch that runs is older than the command. */
  @Test
  void olderSchema_exitsWith2_andIsNotMigrated() throws Exception {
    TestDatabase old = TestDatabase.create();
    DatabaseConfig config = old.config().build();
    Flyway.configure()
        .dataSource(config.url(), config.user(), config.password())
        .target("5")
        .load()
        .migrate();
    String versions = "SELECT version FROM flyway_schema_history ORDER BY installed_rank";
    List<Map<String, String>> before = old.rows(versions);
    assertThat(before).as("premise").hasSize(5);

    assertThat(requeue(old, "1")).isEqualTo(2);

    assertThat(err.toString(UTF_8)).contains("(sqlstate=42703)");
    assertThat(old.rows(versions)).isEqualTo(before);
  }

  @Test
  void statementThatFails_exitsWith2_andSaysThatNothingChanged() throws Exception {
    long id = deadLetter();
    Map<String, String> before = advice(id);
    server.run("CREATE TRIGGER test BEFORE UPDATE ON saf FOR EACH ROW EXECUTE FUNCTION refuse()");

    assertThat(requeue(server, Long.toString(id))).isEqualTo(2);

    assertThat(err.toString(UTF_8).strip())
        .isEqualTo("switch: nothing was changed, the database refused (sqlstate=P0001)");
    assertThat(advice(id)).isEqualTo(before);
  }

  /** The session ends under the statement, so the command can't know what became of it. */
  @Test
  void unknownOutcome_exitsWith2_andSaysToRunItAgain() throws Exception {
    long id = deadLetter();
    server.run(
        "CREATE TRIGGER test BEFORE UPDATE ON saf FOR EACH ROW EXECUTE FUNCTION end_session()");

    assertThat(requeue(server, Long.toString(id))).isEqualTo(2);

    assertThat(err.toString(UTF_8)).contains("not known").contains("Run it again");
  }

  /** Nothing keeps the program alive, as the switch itself is by its shutdown hook. */
  @Test
  void asAProgram_itEndsByItself() throws Exception {
    long id = deadLetter();
    try (TestProgram program =
        TestProgram.start(SwitchMain.class, environment(server), "requeue", Long.toString(id))) {
      assertThat(program.awaitExit()).isZero();
    }
    assertThat(advice(id)).containsEntry("state", "PENDING");
  }
}
