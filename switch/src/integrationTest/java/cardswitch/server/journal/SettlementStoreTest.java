package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import cardswitch.iso.ResponseCode;
import cardswitch.server.journal.InsertResult.Inserted;
import cardswitch.server.journal.SettlementItem.Kind;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** What a day's file holds (docs/design.md section 48), against a real PostgreSQL. */
@Timeout(60)
class SettlementStoreTest {

  private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
  private static final Instant NOON = Instant.parse("2026-12-24T12:00:00Z");
  private static final Clock LATER =
      Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);

  private static TestDatabase server;
  private static Database database;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    database = Database.open(server.config().build());
    server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  @AfterEach
  void empty() throws Exception {
    server.run("DROP TRIGGER IF EXISTS test ON settlement_item");
    server.run(
        "TRUNCATE settlement_item, settlement, saf, reversal, journal_event, journal CASCADE");
  }

  private static Journal journalAt(Instant at) {
    return new Journal(database, Clock.fixed(at, ZoneOffset.UTC), Duration.ofSeconds(1));
  }

  private record Stored(long id, IdempotencyKey key) {}

  private static Stored forwarded(Instant at) {
    Authorization request = StoredRequests.next();
    long id =
        ((Inserted) journalAt(at).insertForwarded(request, "BANK_A", StoredRequests.SENT)).id();
    return new Stored(id, request.key());
  }

  private static Stored approved(Instant at) {
    Stored stored = forwarded(at);
    assertThat(
            journalAt(at)
                .change(
                    stored.id(),
                    JournalState.FORWARDED,
                    JournalState.APPROVED,
                    ResponseCode.APPROVED,
                    Optional.of("A1B2C3")))
        .isEqualTo(new ChangeResult.Changed());
    return stored;
  }

  /** The way an acquirer's 0400 does it, so the row is REVERSING. */
  private static void reverse(Stored stored, Instant at) {
    IdempotencyKey own = StoredRequests.next().key();
    assertThat(journalAt(at).reverseApproved(stored.id(), new Reversal(own, stored.key())))
        .isInstanceOf(ReversalResult.Stored.class);
  }

  /** Long limits, for a run that waits until the test lets it go on. */
  private static DatabaseConfig patient() {
    return server
        .config()
        .lockTimeout(Duration.ofSeconds(30))
        .statementTimeout(Duration.ofSeconds(40))
        .socketTimeout(Duration.ofSeconds(50))
        .build();
  }

  private static SettlementResult settle(LocalDate date) throws SQLException {
    try (Connection connection = Database.connect(patient())) {
      return SettlementStore.settle(connection, date, LATER);
    }
  }

  private static List<String> file(LocalDate date) throws SQLException, IOException {
    List<String> lines = new ArrayList<>();
    try (Connection connection = Database.connect(server.config().build())) {
      SettlementStore.items(
          connection,
          date,
          Duration.ofSeconds(30),
          item -> lines.add(item.kind() + " " + item.journalId()));
    }
    return lines;
  }

  private static String sale(Stored stored) {
    return Kind.SALE + " " + stored.id();
  }

  private static String reversal(Stored stored) {
    return Kind.REVERSAL + " " + stored.id();
  }

  @Test
  void onlyApprovedRows_areSales() throws Exception {
    Stored sold = approved(NOON);
    forwarded(NOON);
    Stored declined = forwarded(NOON);
    journalAt(NOON)
        .change(
            declined.id(),
            JournalState.FORWARDED,
            JournalState.DECLINED,
            ResponseCode.DO_NOT_HONOUR,
            Optional.empty());
    Stored timedOut = forwarded(NOON);
    journalAt(NOON).timeOut(timedOut.id(), ReversalReason.TIMEOUT);
    journalAt(NOON)
        .insertRefused(StoredRequests.next(), Optional.empty(), ResponseCode.INVALID_CARD_NUMBER);
    reverse(approved(NOON), NOON);

    assertThat(settle(DAY)).isEqualTo(new SettlementResult.Settled(LATER.instant()));

    assertThat(file(DAY)).containsExactly(sale(sold));
  }

  @Test
  void theDayEndsAtMidnightUtc() throws Exception {
    Stored last = approved(Instant.parse("2026-12-24T23:59:59.999Z"));
    Stored next = approved(Instant.parse("2026-12-25T00:00:00Z"));

    settle(DAY);
    settle(DAY.plusDays(1));

    assertThat(file(DAY)).containsExactly(sale(last));
    assertThat(file(DAY.plusDays(1))).containsExactly(sale(next));
  }

  @Test
  void aSaleReversedAfterItWasSettled_isTakenBackOnce() throws Exception {
    Stored reversing = approved(NOON);
    Stored reversed = approved(NOON);
    Stored kept = approved(NOON);
    settle(DAY);
    reverse(reversing, NOON.plusSeconds(60));
    reverse(reversed, NOON.plusSeconds(60));
    server.run("UPDATE journal SET state = 'REVERSED' WHERE id = " + reversed.id());
    Stored late = approved(NOON);

    settle(DAY.plusDays(1));
    settle(DAY.plusDays(2));

    // Sales come first, though the late sale has the larger id.
    assertThat(file(DAY.plusDays(1)))
        .containsExactly(sale(late), reversal(reversing), reversal(reversed));
    assertThat(file(DAY.plusDays(2))).isEmpty();
    assertThat(file(DAY)).containsExactly(sale(reversing), sale(reversed), sale(kept));
  }

  @Test
  void aSecondRunOfADay_addsNothing_andLaterSalesWaitForTheNextDay() throws Exception {
    Stored first = approved(NOON);
    settle(DAY);
    Stored late = approved(NOON);

    assertThat(settle(DAY)).isEqualTo(new SettlementResult.Settled(LATER.instant()));
    assertThat(file(DAY)).containsExactly(sale(first));

    settle(DAY.plusDays(1));
    assertThat(file(DAY.plusDays(1))).containsExactly(sale(late));
  }

  @Test
  void aDayBeforeASettledOne_isRefused() throws Exception {
    approved(NOON);
    settle(DAY.plusDays(2));
    settle(DAY.plusDays(3));

    assertThat(settle(DAY)).isEqualTo(new SettlementResult.LaterDaySettled(DAY.plusDays(2)));

    assertThat(server.rows("SELECT * FROM settlement")).hasSize(2);
  }

  @Test
  void anEmptyDay_isSettled() throws Exception {
    assertThat(settle(DAY)).isEqualTo(new SettlementResult.Settled(LATER.instant()));
    assertThat(file(DAY)).isEmpty();
  }

  @Test
  void aSinkThatHangs_losesItsTransaction_andTheReadFails() throws Exception {
    approved(NOON);
    settle(DAY);

    try (Connection connection = Database.connect(server.config().build())) {
      assertThatExceptionOfType(SQLException.class)
          .isThrownBy(() ->
              SettlementStore.items(
                  connection, DAY, Duration.ofMillis(200), item -> awaitNoOpenTransaction()));
    }
  }

  /** Returns once the server has ended the idle transaction. */
  private static void awaitNoOpenTransaction() {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!server
        .rows(
            "SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                + " AND state = 'idle in transaction'")
        .isEmpty()) {
      assertThat(System.nanoTime()).as("the server ends the session").isLessThan(end);
      Thread.onSpinWait();
    }
  }

  @Test
  void ifTheReversalsFail_nothingOfTheDayIsLeft() throws Exception {
    Stored sold = approved(NOON);
    settle(DAY);
    reverse(sold, NOON);
    approved(NOON);
    server.run(
        "CREATE TRIGGER test BEFORE INSERT ON settlement_item FOR EACH ROW"
            + " WHEN (NEW.kind = 'REVERSAL') EXECUTE FUNCTION refuse()");

    assertThatExceptionOfType(SQLException.class).isThrownBy(() -> settle(DAY.plusDays(1)));

    assertThat(server.rows("SELECT * FROM settlement")).hasSize(1);
    assertThat(server.rows("SELECT * FROM settlement_item")).hasSize(1);
  }

  @Test
  void twoRunsOfOneDayAtOnce_settleItOnce() throws Exception {
    Stored sold = approved(NOON);
    try (Connection first = Database.connect(server.config().build());
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      first.setAutoCommit(false);
      SettlementStore.settle(first, DAY, LATER);
      Future<SettlementResult> second = threads.submit(() -> settle(DAY));
      awaitALockWaiter();

      first.commit();

      assertThat(second.get(20, TimeUnit.SECONDS))
          .isEqualTo(new SettlementResult.Settled(LATER.instant()));
    }
    assertThat(file(DAY)).containsExactly(sale(sold));
  }

  @Test
  void twoRunsOfTwoDaysAtOnce_leaveOneDay() throws Exception {
    Stored sold = approved(NOON);
    try (Connection first = Database.connect(server.config().build());
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      first.setAutoCommit(false);
      SettlementStore.settle(first, DAY, LATER);
      Future<SettlementResult> second = threads.submit(() -> settle(DAY.plusDays(1)));
      awaitALockWaiter();

      first.commit();

      assertThat(second)
          .failsWithin(Duration.ofSeconds(20))
          .withThrowableThat()
          .havingRootCause()
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23505"));
    }
    assertThat(server.rows("SELECT * FROM settlement")).hasSize(1);
    assertThat(file(DAY)).containsExactly(sale(sold));
  }

  /** The switch locks rows to finish a reversal, and must not wait for a day to be committed. */
  @Test
  void aDayNotYetCommitted_locksNoRowOfTheJournal() throws Exception {
    Stored sold = approved(NOON);
    try (Connection settling = Database.connect(patient());
        Connection other = server.connect()) {
      settling.setAutoCommit(false);
      SettlementStore.settle(settling, DAY, LATER);
      other.setAutoCommit(false);

      TestDatabase.run(
          other, "SELECT id FROM journal WHERE id = " + sold.id() + " FOR UPDATE NOWAIT");

      other.rollback();
      settling.rollback();
    }
  }

  private static void awaitALockWaiter() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (server.waitingForALock() == 0) {
      assertThat(System.nanoTime()).as("a session waits for a lock").isLessThan(end);
      Thread.sleep(10);
    }
  }
}
