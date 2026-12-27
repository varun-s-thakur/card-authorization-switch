package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.server.Await;
import cardswitch.server.Logs;
import cardswitch.server.card.PanVault;
import cardswitch.server.card.ProtectedPan;
import cardswitch.server.journal.InsertResult.Inserted;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The states of docs/design.md sections 21 and 30, against a real PostgreSQL. */
class JournalTest {

  private static final Instant FORWARDED_AT = Instant.parse("2026-12-24T10:00:00Z");
  private static final Instant INSERTED_AT = Instant.parse("2026-12-24T10:00:00.123456Z");
  private static final Instant CHANGED_AT = Instant.parse("2026-12-24T10:00:01.5Z");

  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);

  private static final PanVault VAULT = StoredRequests.VAULT;
  private static final Pan CARD = StoredRequests.CARD;

  private static TestDatabase server;
  private static Database database;
  private static Journal journal;
  private static Journal later;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    // Long limits: the races below hold a lock until both threads wait for it.
    database =
        Database.open(
            server
                .config()
                .lockTimeout(Duration.ofSeconds(30))
                .statementTimeout(Duration.ofSeconds(40))
                .socketTimeout(Duration.ofSeconds(50))
                .build());
    server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
    journal = journalAt(INSERTED_AT);
    later = journalAt(CHANGED_AT);
  }

  private static Journal journalAt(Instant now) {
    return new Journal(database, Clock.fixed(now, ZoneOffset.UTC), ANSWER_TIMEOUT);
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  @Test
  void forwarded_isStoredInFull_withItsEvent() {
    Authorization request = StoredRequests.next();

    Inserted inserted = (Inserted) journal.insertForwarded(request, "BANK_A", FORWARDED_AT);

    Map<String, String> expected = storedRequest(inserted.id(), request);
    expected.put("state", "FORWARDED");
    expected.put("issuer_id", "BANK_A");
    expected.put("issuer_stan", inserted.issuerStan().orElseThrow());
    expected.put("issuer_transmitted_at", "2026-12-24 10:00:00+00");
    assertThat(row(inserted.id())).isEqualTo(expected);
    assertThat(events(inserted.id()))
        .containsExactly(event("2026-12-24 10:00:00.123456+00", "received", null, "FORWARDED"));
  }

  @Test
  void refusedWithoutARoute_isStoredInFull_andTakesNoTraceNumber() {
    Authorization request = StoredRequests.next();
    String lastNumber = lastTraceNumber();

    Inserted inserted =
        (Inserted)
            journal.insertRefused(request, Optional.empty(), ResponseCode.INVALID_CARD_NUMBER);

    Map<String, String> expected = storedRequest(inserted.id(), request);
    expected.put("state", "REFUSED");
    expected.put("response_code", "14");
    assertThat(row(inserted.id())).isEqualTo(expected);
    assertThat(events(inserted.id()))
        .containsExactly(event("2026-12-24 10:00:00.123456+00", "received", null, "REFUSED"));
    assertThat(inserted.issuerStan()).isEmpty();
    assertThat(lastTraceNumber()).isEqualTo(lastNumber);
  }

  @Test
  void refusedAfterRouting_keepsTheIssuer() {
    Inserted inserted =
        (Inserted)
            journal.insertRefused(
                StoredRequests.next(), Optional.of("BANK_A"), ResponseCode.ISSUER_UNAVAILABLE);

    assertThat(row(inserted.id()))
        .containsEntry("issuer_id", "BANK_A")
        .containsEntry("response_code", "91");
  }

  @Test
  void storedCard_isReadableWithTheKeysAndTheRow_only() {
    Authorization request = StoredRequests.next();

    long id = ((Inserted) journal.insertForwarded(request, "BANK_A", FORWARDED_AT)).id();

    Map<String, String> row = row(id);
    ProtectedPan stored =
        new ProtectedPan(
            row.get("pan_masked"),
            bytes(row.get("pan_ciphertext")),
            bytes(row.get("pan_hash")),
            Integer.parseInt(row.get("pan_key_version")));
    assertThat(VAULT.reveal(stored, request.key().panContext())).isEqualTo(CARD);
    // Not doesNotContain: its message would print the number.
    assertThat(row.toString().contains(CARD.digits())).as("the number is in the row").isFalse();
    assertThat(request.toString().contains(CARD.digits())).as("the number is printed").isFalse();
  }

  static Stream<Arguments> allowedChanges() {
    return Stream.of(
        Arguments.of(JournalState.APPROVED, ResponseCode.APPROVED, Optional.of("A1B2C3")),
        Arguments.of(JournalState.DECLINED, ResponseCode.INSUFFICIENT_FUNDS, Optional.empty()),
        Arguments.of(JournalState.REFUSED, ResponseCode.ISSUER_UNAVAILABLE, Optional.empty()));
  }

  @ParameterizedTest
  @MethodSource("allowedChanges")
  void allowedChange_isStoredWithItsEvent(
      JournalState to, ResponseCode code, Optional<String> authCode) {
    long id = inState(JournalState.FORWARDED);
    Map<String, String> expected = row(id);

    ChangeResult result = later.change(id, JournalState.FORWARDED, to, code, authCode);

    assertThat(result).isEqualTo(new ChangeResult.Changed());
    expected.put("state", to.name());
    expected.put("response_code", code.code());
    expected.put("auth_code", authCode.orElse(null));
    expected.put("updated_at", "2026-12-24 10:00:01.5+00");
    assertThat(row(id)).isEqualTo(expected);
    assertThat(events(id))
        .containsExactly(
            event("2026-12-24 10:00:00.123456+00", "received", null, "FORWARDED"),
            event("2026-12-24 10:00:01.5+00", "state_changed", "FORWARDED", to.name()));
  }

  @ParameterizedTest
  @EnumSource(JournalState.class)
  void find_givesWhatACopyNeeds_inEveryState(JournalState state) {
    long id = inState(state);
    Map<String, String> row = row(id);
    IdempotencyKey key = new IdempotencyKey("123456", row.get("stan"), StoredRequests.SENT);

    StoredAuthorization found = ((FindResult.Found) journal.find(key)).row();

    assertThat(found.id()).isEqualTo(id);
    assertThat(found.state()).isEqualTo(state);
    assertThat(found.code().map(ResponseCode::code))
        .isEqualTo(Optional.ofNullable(row.get("response_code")));
    assertThat(found.authCode()).isEqualTo(Optional.ofNullable(row.get("auth_code")));
    assertThat(VAULT.matches(CARD, found.pan())).as("the card is the one stored").isTrue();
    assertThat(found.amount()).isEqualTo(12_345);
    assertThat(found.currency()).isEqualTo("840");
    assertThat(found.processingCode()).isEqualTo("000000");
  }

  /** Each part of the key counts. */
  @Test
  void find_ofAnotherKey_findsNothing() {
    IdempotencyKey stored = StoredRequests.next().key();
    assertThat(journal.find(stored)).isEqualTo(new FindResult.NotFound());
    String stan = row(inState(JournalState.APPROVED)).get("stan");

    for (IdempotencyKey other :
        List.of(
            new IdempotencyKey("123457", stan, StoredRequests.SENT),
            new IdempotencyKey("123456", stan, StoredRequests.SENT.plusSeconds(1)))) {
      assertThat(journal.find(other)).isEqualTo(new FindResult.NotFound());
    }
  }

  @Test
  void find_withoutADatabase_fails() throws Exception {
    Database closed = Database.open(server.config().build());
    closed.close();
    Journal broken = new Journal(closed, Clock.fixed(INSERTED_AT, ZoneOffset.UTC), ANSWER_TIMEOUT);

    assertThat(broken.find(StoredRequests.next().key())).isEqualTo(new FindResult.Failed());
  }

  private static final Set<JournalState> NEED_AN_ADVICE =
      Set.of(JournalState.TIMED_OUT, JournalState.REVERSING, JournalState.REVERSED);

  static Stream<Arguments> forbiddenChanges() {
    return Stream.of(JournalState.values())
        .flatMap(from ->
            Stream.of(JournalState.values())
                // The last three have methods of their own, which write to saf too.
                .filter(to -> !from.canBecome(to) || NEED_AN_ADVICE.contains(to))
                .map(to -> Arguments.of(from, to)));
  }

  @ParameterizedTest
  @MethodSource("forbiddenChanges")
  void changeThatIsNotInTheDesign_isABug_andLeavesTheRow(JournalState from, JournalState to) {
    long id = inState(from);
    Map<String, String> before = row(id);

    assertThatIllegalArgumentException()
        .isThrownBy(() -> later.change(id, from, to, codeFor(to), authCodeFor(to)));

    assertThat(row(id)).isEqualTo(before);
  }

  static Stream<Arguments> staleChanges() {
    return Stream.of(JournalState.values())
        .filter(actual -> actual != JournalState.FORWARDED)
        .flatMap(actual ->
            Stream.of(JournalState.REFUSED, JournalState.APPROVED, JournalState.DECLINED)
                .map(to -> Arguments.of(actual, to)));
  }

  @ParameterizedTest
  @MethodSource("staleChanges")
  void rowThatHasMovedOn_isLeftAsItIs_withAnEvent(JournalState actual, JournalState to) {
    long id = inState(actual);
    Map<String, String> before = row(id);
    int eventsBefore = events(id).size();

    try (Logs logs = Logs.of(Journal.class)) {
      assertThat(change(id, to)).isEqualTo(new ChangeResult.LostRace());

      assertThat(logs.all())
          .containsExactly("event=lost_race id=" + id + " from=FORWARDED to=" + to);
    }
    assertThat(row(id)).isEqualTo(before);
    Map<String, String> lost = event("2026-12-24 10:00:01.5+00", "lost_race", null, null);
    lost.put("detail", "wanted FORWARDED to " + to);
    assertThat(events(id)).hasSize(eventsBefore + 1).last().isEqualTo(lost);
  }

  @ParameterizedTest
  @CsvSource({
    "TIMEOUT, timeout",
    "LINK_LOST, link_lost",
    "UNUSABLE_ANSWER, unusable_answer",
    "RECOVERED, recovered",
  })
  void timeOut_isStoredWithItsAdviceAndItsEvent(ReversalReason reason, String stored) {
    long id = inState(JournalState.FORWARDED);
    Map<String, String> expected = row(id);

    assertThat(later.timeOut(id, reason)).isEqualTo(new ChangeResult.Changed());

    expected.put("state", "TIMED_OUT");
    expected.put("response_code", "68");
    expected.put("updated_at", "2026-12-24 10:00:01.5+00");
    assertThat(row(id)).isEqualTo(expected);
    Map<String, String> changed =
        event("2026-12-24 10:00:01.5+00", "state_changed", "FORWARDED", "TIMED_OUT");
    changed.put("detail", stored);
    assertThat(events(id)).hasSize(2).last().isEqualTo(changed);
    Map<String, String> advice = advices(id).getFirst();
    assertThat(advice.remove("id")).isNotNull();
    Map<String, String> queued = new LinkedHashMap<>();
    queued.put("journal_id", Long.toString(id));
    queued.put("issuer_id", "BANK_A");
    queued.put("state", "PENDING");
    queued.put("reason", stored);
    queued.put("stan", lastTraceNumber());
    queued.put("transmitted_at", "2026-12-24 10:00:01+00");
    queued.put("attempts", "0");
    queued.put("refusals", "0");
    // Ten seconds after field 7 of the 0100, not after the end of the wait.
    queued.put("next_attempt_at", "2026-12-24 10:00:10+00");
    queued.put("response_code", null);
    queued.put("created_at", "2026-12-24 10:00:01.5+00");
    queued.put("updated_at", "2026-12-24 10:00:01.5+00");
    assertThat(advice).isEqualTo(queued);
    assertThat(advices(id)).hasSize(1);
  }

  @Test
  void adviceOfARequestThatHadItsTime_isDueAtOnce() {
    long id = inState(JournalState.FORWARDED);

    assertThat(
            journalAt(Instant.parse("2026-12-24T10:00:10.75Z")).timeOut(id, ReversalReason.TIMEOUT))
        .isEqualTo(new ChangeResult.Changed());

    assertThat(advices(id).getFirst())
        .containsEntry("next_attempt_at", "2026-12-24 10:00:10.75+00");
  }

  @ParameterizedTest
  @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "FORWARDED")
  void timeOutOfARowThatHasMovedOn_queuesNothing(JournalState actual) {
    long id = inState(actual);
    Map<String, String> before = row(id);
    List<Map<String, String>> advicesBefore = advices(id);

    assertThat(later.timeOut(id, ReversalReason.TIMEOUT)).isEqualTo(new ChangeResult.LostRace());

    assertThat(row(id)).isEqualTo(before);
    assertThat(advices(id)).isEqualTo(advicesBefore);
    Map<String, String> lost = event("2026-12-24 10:00:01.5+00", "lost_race", null, null);
    lost.put("detail", "wanted FORWARDED to TIMED_OUT");
    assertThat(events(id)).last().isEqualTo(lost);
  }

  private static Reversal reversalOf(long id) {
    Map<String, String> row = row(id);
    return new Reversal(
        StoredRequests.next().key(),
        new IdempotencyKey(row.get("acquirer_id"), row.get("stan"), StoredRequests.SENT));
  }

  private static List<Map<String, String>> reversals(long id) {
    return server.rows("SELECT * FROM reversal WHERE journal_id = " + id);
  }

  /** The caller has looked at the row before, and may be wrong by now. */
  @ParameterizedTest
  @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "APPROVED")
  void reversalOfAnApproval_thatIsNoneAnyMore_storesNothing(JournalState actual) {
    long id = inState(actual);

    assertLosesTheRace(id, "APPROVED to REVERSING", later::reverseApproved);
  }

  @ParameterizedTest
  @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "FORWARDED")
  void reversalOfAWaitingRequest_thatWaitsNoMore_storesNothing(JournalState actual) {
    long id = inState(actual);

    assertLosesTheRace(id, "FORWARDED to TIMED_OUT", later::reverseForwarded);
  }

  private static void assertLosesTheRace(
      long id, String wanted, BiFunction<Long, Reversal, ReversalResult> reverse) {
    Map<String, String> before = row(id);
    List<Map<String, String>> advicesBefore = advices(id);

    assertThat(reverse.apply(id, reversalOf(id))).isEqualTo(new ReversalResult.LostRace());

    assertThat(row(id)).isEqualTo(before);
    assertThat(advices(id)).isEqualTo(advicesBefore);
    assertThat(reversals(id)).isEmpty();
    Map<String, String> lost = event("2026-12-24 10:00:01.5+00", "lost_race", null, null);
    lost.put("detail", "wanted " + wanted);
    assertThat(events(id)).last().isEqualTo(lost);
  }

  /** Another row would get a history that is not its own. */
  @Test
  void reversalOfAnotherRequest_thanTheOneToStore_isABug() {
    Reversal reversal = new Reversal(StoredRequests.next().key(), StoredRequests.next().key());

    assertThatIllegalArgumentException()
        .isThrownBy(() -> journal.insertReversed(StoredRequests.next(), reversal));
  }

  /** The promise of the 68: no state without its advice. */
  @Test
  void adviceThatCantBeQueued_leavesTheStateAsItWas() throws Exception {
    long id = inState(JournalState.FORWARDED);
    Map<String, String> before = row(id);
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
    server.run(
        "CREATE TRIGGER refuse BEFORE INSERT ON saf FOR EACH ROW WHEN (NEW.journal_id = "
            + id
            + ") EXECUTE FUNCTION refuse()");
    try (Logs logs = Logs.of(Journal.class)) {
      assertThat(later.timeOut(id, ReversalReason.TIMEOUT)).isEqualTo(new ChangeResult.Failed());

      assertOnlyFailure(logs, "time_out", "P0001", "PSQLException");
    } finally {
      server.run("DROP FUNCTION refuse CASCADE");
    }

    assertThat(row(id)).isEqualTo(before);
    assertThat(events(id)).hasSize(1);
    assertThat(advices(id)).isEmpty();
  }

  /** The answer and the deadline meet: both have found the row as FORWARDED. */
  @Test
  void timeOutAndAnAnswerAtOnce_oneWins_andOnlyATimeOutQueuesAnAdvice() throws Exception {
    long id = inState(JournalState.FORWARDED);
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");

      List<ChangeResult> results =
          race(
              () -> later.timeOut(id, ReversalReason.TIMEOUT),
              () -> change(id, JournalState.APPROVED),
              holder);

      assertThat(results)
          .containsExactlyInAnyOrder(new ChangeResult.Changed(), new ChangeResult.LostRace());
      boolean timedOut = results.getFirst() instanceof ChangeResult.Changed;
      assertThat(row(id)).containsEntry("state", timedOut ? "TIMED_OUT" : "APPROVED");
      assertThat(advices(id)).hasSize(timedOut ? 1 : 0);
    }
  }

  @Test
  void twoTimeOutsAtOnce_queueOneAdvice() throws Exception {
    long id = inState(JournalState.FORWARDED);
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");

      List<ChangeResult> results =
          race(
              () -> later.timeOut(id, ReversalReason.TIMEOUT),
              () -> later.timeOut(id, ReversalReason.LINK_LOST),
              holder);

      assertThat(results)
          .containsExactlyInAnyOrder(new ChangeResult.Changed(), new ChangeResult.LostRace());
    }
    assertThat(advices(id)).hasSize(1);
  }

  @Test
  void sameKeyAgain_isADuplicate_whateverTheRest() {
    Authorization first = StoredRequests.next();
    long id = ((Inserted) journal.insertForwarded(first, "BANK_A", FORWARDED_AT)).id();
    Map<String, String> before = row(id);

    assertThat(later.insertForwarded(first, "BANK_A", FORWARDED_AT.plusSeconds(1)))
        .isEqualTo(new InsertResult.Duplicate());
    assertThat(later.insertRefused(first, Optional.empty(), ResponseCode.ISSUER_UNAVAILABLE))
        .isEqualTo(new InsertResult.Duplicate());

    assertThat(row(id)).isEqualTo(before);
    assertThat(events(id)).hasSize(1);
  }

  /** Both inserts wait for a third that has the same key; its rollback lets them race. */
  @Test
  void twoThreadsInsertOneKey_oneRowExists() throws Exception {
    Authorization request = StoredRequests.next();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, insertByHand(request));

      List<InsertResult> results =
          race(
              () -> journal.insertForwarded(request, "BANK_A", FORWARDED_AT),
              () -> journal.insertForwarded(request, "BANK_A", FORWARDED_AT),
              holder);

      assertThat(results).hasAtLeastOneElementOfType(Inserted.class);
      assertThat(results).contains(new InsertResult.Duplicate());
    }
    List<Map<String, String>> rows =
        server.rows("SELECT id FROM journal WHERE stan = '" + request.key().stan() + "'");
    assertThat(rows).hasSize(1);
    assertThat(events(Long.parseLong(rows.getFirst().get("id")))).hasSize(1);
  }

  /** Both updates have found the row as FORWARDED and wait for its lock, then go on. */
  @Test
  void twoThreadsChangeOneRow_oneWins_andTheLoserLeavesAnEvent() throws Exception {
    long id = inState(JournalState.FORWARDED);
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");

      List<ChangeResult> results =
          race(
              () -> change(id, JournalState.APPROVED),
              () -> change(id, JournalState.DECLINED),
              holder);

      assertThat(results)
          .containsExactlyInAnyOrder(new ChangeResult.Changed(), new ChangeResult.LostRace());
      JournalState winner =
          results.getFirst() instanceof ChangeResult.Changed
              ? JournalState.APPROVED
              : JournalState.DECLINED;
      assertThat(row(id))
          .containsEntry("state", winner.name())
          .containsEntry("response_code", codeFor(winner).code());
    }
    assertThat(events(id))
        .extracting(event -> event.get("event"))
        .containsExactly("received", "state_changed", "lost_race");
  }

  @Test
  void traceNumberAfterTheLast_isTheFirst() throws Exception {
    server.run("SELECT setval('issuer_stan_seq', 999998)");
    // Another second, because the other tests have used the first numbers in theirs.
    Instant nextSecond = FORWARDED_AT.plusSeconds(1);

    List<String> numbers =
        Stream.generate(() -> journal.insertForwarded(StoredRequests.next(), "BANK_A", nextSecond))
            .limit(2)
            .map(result -> ((Inserted) result).issuerStan().orElseThrow())
            .toList();

    assertThat(numbers).containsExactly("999999", "000001");
    // Out of the way of the other tests, which use the same issuer and time.
    server.run("SELECT setval('issuer_stan_seq', 500000)");
  }

  @Test
  void addedEvent_changesNothingElse() {
    long id = inState(JournalState.FORWARDED);
    Map<String, String> before = row(id);

    later.addEvent(id, "issuer_timeout", "after 10 s");

    Map<String, String> added = event("2026-12-24 10:00:01.5+00", "issuer_timeout", null, null);
    added.put("detail", "after 10 s");
    assertThat(events(id)).last().isEqualTo(added);
    assertThat(row(id)).isEqualTo(before);
  }

  @Test
  void eventThatCantBeAdded_isOnlyLogged() {
    try (Logs logs = Logs.of(Journal.class)) {
      journal.addEvent(999_999_999, "issuer_timeout", "no such row");

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=add_event id=999999999 sqlstate=23503"
                  + " error=PSQLException");
    }
  }

  @Test
  void changeOfARowThatDoesNotExist_losesTheRace() {
    assertThat(change(999_999_999, JournalState.APPROVED)).isEqualTo(new ChangeResult.LostRace());
  }

  @Test
  void rowTheDatabaseRefuses_fails_withoutItsTextInTheLog() {
    Authorization good = StoredRequests.next();
    Authorization bad =
        new Authorization(
            good.key(), good.pan(), "000000", 1, "840", "150817", "1223", "SECRET", "T", "M");
    try (Logs logs = Logs.of(Journal.class)) {
      assertThat(journal.insertForwarded(bad, "BANK_A", FORWARDED_AT))
          .isEqualTo(new InsertResult.Failed());

      assertOnlyFailure(logs, "insert", "23514", "PSQLException");
    }
  }

  @Test
  void lockThatIsNotGiven_fails_andLeavesTheRow() throws Exception {
    assertFailsWhileTheRowIsLocked(
        server.config().lockTimeout(Duration.ofMillis(100)).build(), "55P03");
  }

  @Test
  void statementThatTakesTooLong_fails_andLeavesTheRow() throws Exception {
    assertFailsWhileTheRowIsLocked(
        server.config().statementTimeout(Duration.ofMillis(100)).build(), "57014");
  }

  @Test
  void noFreeConnection_fails() throws Exception {
    DatabaseConfig config =
        server.config().poolSize(1).connectionWait(Duration.ofMillis(250)).build();
    long id = inState(JournalState.FORWARDED);
    try (Database small = Database.open(config);
        Connection taken = small.connection();
        Logs logs = Logs.of(Journal.class)) {
      assertThat(taken.isValid(1)).isTrue();

      assertThat(changeIn(small, id)).isEqualTo(new ChangeResult.Failed());

      assertOnlyFailure(logs, "change", "none", "SQLTransientConnectionException");
    }
  }

  /** Why {@code Failed} says nothing about the row: here the server commits after all. */
  @Test
  void interruptedChange_fails_althoughTheServerStillCommits() throws Exception {
    long id = inState(JournalState.FORWARDED);
    AtomicReference<ChangeResult> result = new AtomicReference<>();
    AtomicBoolean stillInterrupted = new AtomicBoolean();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");
      Thread caller =
          Thread.startVirtualThread(() -> {
            result.set(change(id, JournalState.DECLINED));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
          });
      Await.until("the change to wait for the lock", () -> server.waitingForALock() == 1);

      caller.interrupt();

      assertThat(caller.join(Duration.ofSeconds(20))).as("the caller got its result").isTrue();
      assertThat(result.get()).isEqualTo(new ChangeResult.Failed());
      assertThat(stillInterrupted).isTrue();
      assertThat(row(id)).containsEntry("state", "FORWARDED");
      holder.rollback();
    }
    Await.until("the server to commit", () -> row(id).get("state").equals("DECLINED"));
  }

  /** In a container of its own, which it stops. */
  @Test
  void stoppedDatabase_fails() throws Exception {
    try (PostgreSQLContainer own = new PostgreSQLContainer(TestDatabase.IMAGE)) {
      own.start();
      TestDatabase stopped = TestDatabase.of(own);
      try (Database open = Database.open(stopped.config().build());
          Logs logs = Logs.of(Journal.class)) {
        stopped.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
        Journal used = new Journal(open, Clock.fixed(INSERTED_AT, ZoneOffset.UTC), ANSWER_TIMEOUT);
        Inserted before =
            (Inserted) used.insertForwarded(StoredRequests.next(), "BANK_A", FORWARDED_AT);
        own.stop();

        assertThat(used.insertForwarded(StoredRequests.next(), "BANK_A", FORWARDED_AT))
            .isEqualTo(new InsertResult.Failed());
        assertThat(changeIn(open, before.id())).isEqualTo(new ChangeResult.Failed());

        assertThat(logs.all())
            .hasSize(2)
            .allMatch(line ->
                line.matches("event=journal_failed step=\\w+ \\w+=\\d+ sqlstate=\\w+ error=\\w+"));
      }
    }
  }

  private static void assertFailsWhileTheRowIsLocked(DatabaseConfig config, String sqlState)
      throws Exception {
    long id = inState(JournalState.FORWARDED);
    Map<String, String> before = row(id);
    try (Database impatient = Database.open(config);
        Connection holder = server.connect();
        Logs logs = Logs.of(Journal.class)) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");

      assertThat(changeIn(impatient, id)).isEqualTo(new ChangeResult.Failed());

      assertOnlyFailure(logs, "change", sqlState, "PSQLException");
      holder.rollback();
    }
    assertThat(row(id)).isEqualTo(before);
    assertThat(events(id)).hasSize(1);
  }

  private static void assertOnlyFailure(Logs logs, String step, String sqlState, String error) {
    assertThat(logs.all())
        .singleElement()
        .asString()
        .matches(
            "event=journal_failed step="
                + step
                + " \\w+=\\d+ sqlstate="
                + sqlState
                + " error="
                + error);
  }

  /** Starts both, waits until both wait for {@code holder}, lets it go and gives the results. */
  private static <T> List<T> race(Callable<T> one, Callable<T> two, Connection holder)
      throws Exception {
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<T> first = threads.submit(one);
      Future<T> second = threads.submit(two);
      try {
        Await.until("both to wait for the lock", () -> server.waitingForALock() == 2);
      } finally {
        holder.rollback();
      }
      return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
    }
  }

  private static ChangeResult change(long id, JournalState to) {
    return later.change(id, JournalState.FORWARDED, to, codeFor(to), authCodeFor(to));
  }

  private static ChangeResult changeIn(Database other, long id) {
    return new Journal(other, Clock.fixed(CHANGED_AT, ZoneOffset.UTC), ANSWER_TIMEOUT)
        .change(
            id,
            JournalState.FORWARDED,
            JournalState.DECLINED,
            ResponseCode.DO_NOT_HONOUR,
            Optional.empty());
  }

  private static long inState(JournalState state) {
    long id =
        ((Inserted) journal.insertForwarded(StoredRequests.next(), "BANK_A", FORWARDED_AT)).id();
    ChangeResult result =
        switch (state) {
          case FORWARDED -> new ChangeResult.Changed();
          case REFUSED, APPROVED, DECLINED ->
              journal.change(id, JournalState.FORWARDED, state, codeFor(state), authCodeFor(state));
          case TIMED_OUT -> journal.timeOut(id, ReversalReason.TIMEOUT);
          case REVERSING, REVERSED -> byHand(id, state);
        };
    assertThat(result).isEqualTo(new ChangeResult.Changed());
    return id;
  }

  /** Nothing in Journal leads to these two. */
  private static ChangeResult byHand(long id, JournalState state) {
    try {
      server.run(
          "UPDATE journal SET state = '"
              + state
              + "', response_code = '00', auth_code = 'A1B2C3' WHERE id = "
              + id);
      return new ChangeResult.Changed();
    } catch (SQLException e) {
      throw new AssertionError("the test's own update failed", e);
    }
  }

  private static List<Map<String, String>> advices(long id) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + id);
  }

  private static ResponseCode codeFor(JournalState state) {
    return state == JournalState.APPROVED ? ResponseCode.APPROVED : ResponseCode.DO_NOT_HONOUR;
  }

  private static Optional<String> authCodeFor(JournalState state) {
    return state == JournalState.APPROVED ? Optional.of("A1B2C3") : Optional.empty();
  }

  private static String insertByHand(Authorization request) {
    return "INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked,"
        + " pan_ciphertext, pan_hash, pan_key_version, processing_code, amount, currency,"
        + " local_time, local_date, rrn, terminal_id, merchant_id, response_code, received_at,"
        + " updated_at) VALUES ('"
        + request.key().acquirerId()
        + "', '"
        + request.key().stan()
        + "', '"
        + request.key().transmittedAt()
        + "', 'REFUSED', '"
        + request.pan().masked()
        + "', '"
        + hex(request.pan().ciphertext())
        + "', '"
        + hex(request.pan().hash())
        + "', 1, '000000', 1, '840', '150817', '1223', 'REF000000001', 'TERM0001',"
        + " 'SAMPLE MERCHANT', '91', now(), now())";
  }

  /** Every column that is the same for every kind of insert; the others are null. */
  private static Map<String, String> storedRequest(long id, Authorization request) {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("id", Long.toString(id));
    row.put("acquirer_id", "00000123456");
    row.put("stan", request.key().stan());
    row.put("transmitted_at", "2026-12-24 09:59:58+00");
    row.put("state", null);
    row.put("pan_masked", CARD.masked());
    row.put("pan_ciphertext", hex(request.pan().ciphertext()));
    row.put("pan_hash", hex(request.pan().hash()));
    row.put("pan_key_version", "1");
    row.put("processing_code", "000000");
    row.put("amount", "12345");
    row.put("currency", "840");
    row.put("local_time", "150817");
    row.put("local_date", "1223");
    row.put("rrn", "REF000000001");
    row.put("terminal_id", "TERM0001");
    row.put("merchant_id", "SAMPLE MERCHANT");
    row.put("issuer_id", null);
    row.put("issuer_stan", null);
    row.put("issuer_transmitted_at", null);
    row.put("response_code", null);
    row.put("auth_code", null);
    row.put("received_at", "2026-12-24 10:00:00.123456+00");
    row.put("updated_at", "2026-12-24 10:00:00.123456+00");
    return row;
  }

  private static Map<String, String> event(String at, String event, String from, String to) {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("at", at);
    row.put("event", event);
    row.put("from_state", from);
    row.put("to_state", to);
    row.put("detail", null);
    return row;
  }

  private static Map<String, String> row(long id) {
    return server.rows("SELECT * FROM journal WHERE id = " + id).getFirst();
  }

  private static List<Map<String, String>> events(long id) {
    return server.rows(
        "SELECT at, event, from_state, to_state, detail FROM journal_event WHERE journal_id = "
            + id
            + " ORDER BY id");
  }

  private static String lastTraceNumber() {
    return server
        .rows("SELECT lpad(last_value::text, 6, '0') AS last FROM issuer_stan_seq")
        .getFirst()
        .get("last");
  }

  private static String hex(byte[] bytes) {
    return "\\x" + HexFormat.of().formatHex(bytes);
  }

  private static byte[] bytes(String hex) {
    return HexFormat.of().parseHex(hex.substring(2));
  }
}
