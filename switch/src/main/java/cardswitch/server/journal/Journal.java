package cardswitch.server.journal;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.ResponseCode;
import cardswitch.server.card.PanHash;
import cardswitch.server.card.ProtectedPan;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import org.postgresql.util.PSQLException;

/**
 * The stored authorizations. Each change is one statement that commits by itself and writes its
 * history row too (docs/design.md section 21). Only {@link InsertResult.Inserted}, {@link
 * ChangeResult.Changed} and {@link ReversalResult.Stored} allow the message that reflects the
 * change to go out. After any other result only what {@link #find} or {@link #findReversal} then
 * reads may be sent.
 *
 * <p>Every method blocks, for as long as the limits of {@link DatabaseConfig} allow. Safe for use
 * by many threads.
 */
public final class Journal {

  private static final System.Logger LOG = System.getLogger(Journal.class.getName());

  /** A request that is not forwarded takes no trace number. A duplicate wastes one: harmless. */
  private static final String INSERT =
      """
      WITH added AS (
        INSERT INTO journal (
          acquirer_id, stan, transmitted_at, state,
          pan_masked, pan_ciphertext, pan_hash, pan_key_version,
          processing_code, amount, currency, local_time, local_date,
          rrn, terminal_id, merchant_id,
          issuer_id, issuer_transmitted_at, issuer_stan,
          response_code, received_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
          CASE WHEN ? THEN lpad(nextval('issuer_stan_seq')::text, 6, '0') END,
          ?, ?, ?)
        ON CONFLICT (acquirer_id, stan, transmitted_at) DO NOTHING
        RETURNING id, state, issuer_stan),
      logged AS (
        INSERT INTO journal_event (journal_id, at, event, to_state)
        SELECT id, ?, 'received', state FROM added)
      SELECT id, issuer_stan FROM added
      """;

  /** The expected state in the WHERE is what decides a race. */
  private static final String CHANGE =
      """
      WITH changed AS (
        UPDATE journal SET state = ?, response_code = ?, auth_code = ?, updated_at = ?
        WHERE id = ? AND state = ?
        RETURNING id, old.state AS from_state, new.state AS to_state)
      INSERT INTO journal_event (journal_id, at, event, from_state, to_state)
      SELECT id, ?, 'state_changed', from_state, to_state FROM changed
      """;

  /*
   * The statements that queue a reversal advice are put together from the parts below. Each changes
   * the state, queues the advice and writes the history row, all or none. All lock the journal row
   * first, before they touch saf, as SafStore does.
   */

  /** One request that got no usable answer. */
  private static final String CHANGE_TO_TIMED_OUT =
      """
      WITH changed AS (
        UPDATE journal SET state = 'TIMED_OUT', response_code = '68', updated_at = ?
        WHERE id = ? AND state = 'FORWARDED'
        RETURNING id, issuer_id, old.state AS from_state, new.state AS to_state,
          issuer_transmitted_at + make_interval(secs => ?) AS not_before)
      """;

  /** One that was approved. Its issuer has answered, so the advice need not wait for anything. */
  private static final String CHANGE_TO_REVERSING =
      """
      WITH changed AS (
        UPDATE journal SET state = 'REVERSING', updated_at = ?
        WHERE id = ? AND state = 'APPROVED'
        RETURNING id, issuer_id, old.state AS from_state, new.state AS to_state,
          NULL::timestamptz AS not_before)
      """;

  /** Those that nobody works on any more. A row that somebody is just ending is passed by. */
  private static final String CHANGE_LEFT_OVER_TO_TIMED_OUT =
      """
      WITH left_over AS (
        SELECT id FROM journal WHERE state = 'FORWARDED' AND updated_at < ?
        ORDER BY updated_at LIMIT ? FOR UPDATE SKIP LOCKED),
      changed AS (
        UPDATE journal j SET state = 'TIMED_OUT', response_code = '68', updated_at = ?
        FROM left_over WHERE j.id = left_over.id AND j.state = 'FORWARDED'
        RETURNING j.id, j.issuer_id, old.state AS from_state, new.state AS to_state,
          j.issuer_transmitted_at + make_interval(secs => ?) AS not_before)
      """;

  /**
   * The advice waits until the issuer has had its time for the {@code 0100}: over a new connection
   * it could be read first (docs/design.md section 31). {@code greatest} leaves out a null.
   */
  private static final String QUEUE_ADVICE =
      """
      , queued AS (
        INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,
                         next_attempt_at, created_at, updated_at)
        SELECT id, issuer_id, 'PENDING', ?, lpad(nextval('issuer_stan_seq')::text, 6, '0'), ?, 0,
               greatest(?, not_before), ?, ? FROM changed)
      """;

  /**
   * Without {@code ON CONFLICT}: if the key is known already, the whole statement has to fail, the
   * change of state too.
   */
  private static final String STORE_REVERSAL =
      """
      , stored AS (
        INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at)
        SELECT ?, ?, ?, id, ? FROM changed)
      """;

  private static final String LOG_CHANGE =
      """
      INSERT INTO journal_event (journal_id, at, event, from_state, to_state, detail)
      SELECT id, ?, 'state_changed', from_state, to_state, ? FROM changed
      """;

  private static final String TIME_OUT = CHANGE_TO_TIMED_OUT + QUEUE_ADVICE + LOG_CHANGE;

  static final String TIME_OUT_LEFT_OVER =
      CHANGE_LEFT_OVER_TO_TIMED_OUT + QUEUE_ADVICE + LOG_CHANGE;

  private static final String REVERSE_FORWARDED =
      CHANGE_TO_TIMED_OUT + QUEUE_ADVICE + STORE_REVERSAL + LOG_CHANGE;

  private static final String REVERSE_APPROVED =
      CHANGE_TO_REVERSING + QUEUE_ADVICE + STORE_REVERSAL + LOG_CHANGE;

  /** For an original that needs no change. It is final, or has its advice already. */
  private static final String ADD_REVERSAL =
      """
      INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at)
      VALUES (?, ?, ?, ?, ?)
      """;

  /** The {@code 0100} may come at the same moment. Whichever is second meets the unique key. */
  private static final String INSERT_REVERSED =
      """
      WITH added AS (
        INSERT INTO journal (
          acquirer_id, stan, transmitted_at, state,
          pan_masked, pan_ciphertext, pan_hash, pan_key_version,
          processing_code, amount, currency, local_time, local_date,
          rrn, terminal_id, merchant_id,
          response_code, received_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (acquirer_id, stan, transmitted_at) DO NOTHING
        RETURNING id, state),
      logged AS (
        INSERT INTO journal_event (journal_id, at, event, to_state)
        SELECT id, ?, 'reversed_before_request', state FROM added)
      INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at)
      SELECT ?, ?, ?, id, ? FROM added
      """;

  /** Served by the unique key of the table. */
  private static final String FIND_REVERSAL =
      """
      SELECT j.acquirer_id, j.stan, j.transmitted_at
      FROM reversal r JOIN journal j ON j.id = r.journal_id
      WHERE r.acquirer_id = ? AND r.stan = ? AND r.transmitted_at = ?
      """;

  /** Served by the unique key of the table. */
  private static final String FIND =
      """
      SELECT id, state, response_code, auth_code, pan_hash, pan_key_version,
             amount, currency, processing_code
      FROM journal WHERE acquirer_id = ? AND stan = ? AND transmitted_at = ?
      """;

  private static final String ADD_EVENT =
      "INSERT INTO journal_event (journal_id, at, event, detail) VALUES (?, ?, ?, ?)";

  private static final String UNIQUE_VIOLATION = "23505";
  private static final String REVERSAL_KEY = "reversal_idempotency_key";

  /** Fills the parameters of a statement from left to right. */
  private static final class Parameters {

    private final PreparedStatement statement;
    private int last;

    Parameters(PreparedStatement statement) {
      this.statement = statement;
    }

    Parameters add(String value) throws SQLException {
      statement.setString(++last, value);
      return this;
    }

    Parameters add(long value) throws SQLException {
      statement.setLong(++last, value);
      return this;
    }

    Parameters add(byte[] value) throws SQLException {
      statement.setBytes(++last, value);
      return this;
    }

    Parameters add(boolean value) throws SQLException {
      statement.setBoolean(++last, value);
      return this;
    }

    /**
     * @param value may be null
     */
    Parameters add(Instant value) throws SQLException {
      statement.setObject(++last, value == null ? null : utc(value), Types.TIMESTAMP_WITH_TIMEZONE);
      return this;
    }

    Parameters addSeconds(Duration value) throws SQLException {
      statement.setDouble(++last, value.toMillis() / 1000.0);
      return this;
    }

    Parameters add(IdempotencyKey key) throws SQLException {
      return add(key.acquirerId()).add(key.stan()).add(key.transmittedAt());
    }

    /** The columns that every new row of the journal has, from {@code acquirer_id} on. */
    Parameters add(Authorization request, JournalState state) throws SQLException {
      ProtectedPan pan = request.pan();
      return add(request.key())
          .add(state.name())
          .add(pan.masked())
          .add(pan.ciphertext())
          .add(pan.hash())
          .add(pan.keyVersion())
          .add(request.processingCode())
          .add(request.amount())
          .add(request.currency())
          .add(request.localTime())
          .add(request.localDate())
          .add(request.rrn())
          .add(request.terminalId())
          .add(request.merchantId());
    }

    /** Those of {@link #QUEUE_ADVICE}. Field 7 of the advice has whole seconds. */
    Parameters addAdvice(ReversalReason reason, Instant now) throws SQLException {
      return add(reason.stored())
          .add(now.truncatedTo(ChronoUnit.SECONDS))
          .add(now)
          .add(now)
          .add(now);
    }

    /** Those of {@link #LOG_CHANGE}. */
    Parameters addLog(ReversalReason reason, Instant now) throws SQLException {
      return add(now).add(reason.stored());
    }
  }

  /** The parameters of one statement. */
  @FunctionalInterface
  private interface Filling {
    void fill(Parameters parameters) throws SQLException;
  }

  private final Database database;
  private final Clock clock;
  private final Duration answerTimeout;

  /**
   * @param answerTimeout how long an issuer has for its answer. No advice is due sooner than this
   *     after the request it undoes
   */
  public Journal(Database database, Clock clock, Duration answerTimeout) {
    this.database = Objects.requireNonNull(database, "database");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.answerTimeout = Objects.requireNonNull(answerTimeout, "answerTimeout");
  }

  /**
   * Stores a request that the switch answers by itself.
   *
   * @param issuerId empty if the card has no route or fails the Luhn check
   * @param code what the acquirer will be told; not {@code 00}
   */
  public InsertResult insertRefused(
      Authorization request, Optional<String> issuerId, ResponseCode code) {
    return insert(
        request,
        JournalState.REFUSED,
        issuerId.orElse(null),
        /* issuerTransmittedAt= */ null,
        code.code());
  }

  /**
   * Stores a request that is about to be sent to an issuer, and gives it a trace number.
   *
   * @param issuerTransmittedAt field 7 of the switch's own message, so whole seconds
   */
  public InsertResult insertForwarded(
      Authorization request, String issuerId, Instant issuerTransmittedAt) {
    IdempotencyKey.requireWholeSeconds(issuerTransmittedAt);
    return insert(
        request,
        JournalState.FORWARDED,
        Objects.requireNonNull(issuerId, "issuerId"),
        issuerTransmittedAt,
        /* responseCode= */ null);
  }

  private InsertResult insert(
      Authorization request,
      JournalState state,
      String issuerId,
      Instant issuerTransmittedAt,
      String responseCode) {
    Instant now = clock.instant();
    try (Connection connection = database.connection();
        PreparedStatement insert = connection.prepareStatement(INSERT)) {
      new Parameters(insert)
          .add(request, state)
          .add(issuerId)
          .add(issuerTransmittedAt)
          .add(state == JournalState.FORWARDED)
          .add(responseCode)
          .add(now)
          .add(now)
          .add(now);
      try (ResultSet added = insert.executeQuery()) {
        return added.next()
            ? new InsertResult.Inserted(
                added.getLong("id"), Optional.ofNullable(added.getString("issuer_stan")))
            : new InsertResult.Duplicate();
      }
    } catch (SQLException e) {
      logFailure(LOG, "insert", "stan=" + request.key().stan(), e);
      return new InsertResult.Failed();
    }
  }

  /** The stored request with this key, as it is committed now. */
  public FindResult find(IdempotencyKey key) {
    try (Connection connection = database.connection();
        PreparedStatement find = connection.prepareStatement(FIND)) {
      new Parameters(find).add(key);
      try (ResultSet row = find.executeQuery()) {
        return row.next() ? new FindResult.Found(stored(row)) : new FindResult.NotFound();
      }
    } catch (SQLException e) {
      logFailure(LOG, "find", "stan=" + key.stan(), e);
      return new FindResult.Failed();
    }
  }

  private static StoredAuthorization stored(ResultSet row) throws SQLException {
    return new StoredAuthorization(
        row.getLong("id"),
        JournalState.valueOf(row.getString("state")),
        Optional.ofNullable(row.getString("response_code"))
            .map(code -> ResponseCode.fromCode(code).orElseThrow()),
        Optional.ofNullable(row.getString("auth_code")),
        new PanHash(row.getBytes("pan_hash"), row.getInt("pan_key_version")),
        row.getLong("amount"),
        row.getString("currency"),
        row.getString("processing_code"));
  }

  /**
   * Changes the state if it is still {@code from}. If it is not, the row stays as it is and gets a
   * {@code lost_race} event.
   *
   * @param authCode field 38; an approval needs one
   * @throws IllegalArgumentException if design section 21 does not allow the change, or if it
   *     writes to {@code saf} too and so has a method of its own: a bug of the caller
   */
  public ChangeResult change(
      long id, JournalState from, JournalState to, ResponseCode code, Optional<String> authCode) {
    if (!from.canBecome(to) || to.changesSaf()) {
      throw new IllegalArgumentException("not allowed: " + from + " to " + to);
    }
    Instant now = clock.instant();
    int changed;
    try (Connection connection = database.connection();
        PreparedStatement change = connection.prepareStatement(CHANGE)) {
      new Parameters(change)
          .add(to.name())
          .add(code.code())
          .add(authCode.orElse(null))
          .add(now)
          .add(id)
          .add(from.name())
          .add(now);
      changed = change.executeUpdate();
    } catch (SQLException e) {
      logFailure(LOG, "change", "id=" + id, e);
      return new ChangeResult.Failed();
    }
    return changed(changed, id, from, to);
  }

  /**
   * No usable answer came for a request that may have reached the issuer. Sets the row to {@code
   * TIMED_OUT} and queues the reversal advice in the same statement, if the row is still {@code
   * FORWARDED}. If it is not, it stays as it is and gets a {@code lost_race} event.
   */
  public ChangeResult timeOut(long id, ReversalReason reason) {
    Instant now = clock.instant();
    int changed;
    try (Connection connection = database.connection();
        PreparedStatement timeOut = connection.prepareStatement(TIME_OUT)) {
      new Parameters(timeOut)
          .add(now)
          .add(id)
          .addSeconds(answerTimeout)
          .addAdvice(reason, now)
          .addLog(reason, now);
      changed = timeOut.executeUpdate();
    } catch (SQLException e) {
      logFailure(LOG, "time_out", "id=" + id, e);
      return new ChangeResult.Failed();
    }
    return changed(changed, id, JournalState.FORWARDED, JournalState.TIMED_OUT);
  }

  /**
   * Times out the rows that have been {@code FORWARDED} for longer than {@code age}, the oldest
   * first, each with its reversal advice. A row that another session is just changing is left out.
   *
   * @param most how many at once
   */
  public SweepResult timeOutLeftOver(Duration age, int most) {
    Instant now = clock.instant();
    try (Connection connection = database.connection();
        PreparedStatement sweep = connection.prepareStatement(TIME_OUT_LEFT_OVER)) {
      new Parameters(sweep)
          .add(now.minus(age))
          .add(most)
          .add(now)
          .addSeconds(answerTimeout)
          .addAdvice(ReversalReason.RECOVERED, now)
          .addLog(ReversalReason.RECOVERED, now);
      return new SweepResult.Swept(sweep.executeUpdate());
    } catch (SQLException e) {
      logFailure(LOG, "sweep", "most=" + most, e);
      return new SweepResult.Failed();
    }
  }

  /** Which authorization the {@code 0400} with this key has undone, as it is committed now. */
  public FindReversalResult findReversal(IdempotencyKey key) {
    try (Connection connection = database.connection();
        PreparedStatement find = connection.prepareStatement(FIND_REVERSAL)) {
      new Parameters(find).add(key);
      try (ResultSet row = find.executeQuery()) {
        return row.next()
            ? new FindReversalResult.Found(
                new IdempotencyKey(
                    row.getString("acquirer_id"),
                    row.getString("stan"),
                    row.getObject("transmitted_at", OffsetDateTime.class).toInstant()))
            : new FindReversalResult.NotFound();
      }
    } catch (SQLException e) {
      logFailure(LOG, "find_reversal", "stan=" + key.stan(), e);
      return new FindReversalResult.Failed();
    }
  }

  /**
   * The acquirer reverses an approval: to {@code REVERSING}, with an advice that is due at once.
   */
  public ReversalResult reverseApproved(long id, Reversal reversal) {
    Instant now = clock.instant();
    ReversalResult result =
        reverse(
            "reverse_approved",
            REVERSE_APPROVED,
            reversal,
            parameters ->
                parameters
                    .add(now)
                    .add(id)
                    .addAdvice(ReversalReason.ACQUIRER_REVERSAL, now)
                    .add(reversal.key())
                    .add(now)
                    .addLog(ReversalReason.ACQUIRER_REVERSAL, now));
    return noted(result, id, JournalState.APPROVED, JournalState.REVERSING);
  }

  /**
   * The acquirer reverses a request that has no answer yet: to {@code TIMED_OUT}, with an advice
   * that leaves the issuer its time. Whoever waits for the answer then loses the row.
   */
  public ReversalResult reverseForwarded(long id, Reversal reversal) {
    Instant now = clock.instant();
    ReversalResult result =
        reverse(
            "reverse_forwarded",
            REVERSE_FORWARDED,
            reversal,
            parameters ->
                parameters
                    .add(now)
                    .add(id)
                    .addSeconds(answerTimeout)
                    .addAdvice(ReversalReason.ACQUIRER_REVERSAL, now)
                    .add(reversal.key())
                    .add(now)
                    .addLog(ReversalReason.ACQUIRER_REVERSAL, now));
    return noted(result, id, JournalState.FORWARDED, JournalState.TIMED_OUT);
  }

  /**
   * Stores the {@code 0400} for a row that needs no change. The caller has seen the row in a state
   * with nothing to reverse, or with an advice, and no row leaves those for one without.
   */
  public ReversalResult addReversal(long id, Reversal reversal) {
    return reverse(
        "add_reversal",
        ADD_REVERSAL,
        reversal,
        parameters -> parameters.add(reversal.key()).add(id).add(clock.instant()));
  }

  /**
   * The {@code 0400} came before its {@code 0100}. Stores that {@code 0100} as refused with {@code
   * 91}, so that it is a copy when it comes and can't be forwarded.
   *
   * @param original the request as the {@code 0400} describes it, with the key from field 90
   */
  public ReversalResult insertReversed(Authorization original, Reversal reversal) {
    if (!original.key().equals(reversal.original())) {
      throw new IllegalArgumentException("not the request that this reversal undoes");
    }
    Instant now = clock.instant();
    return reverse(
        "insert_reversed",
        INSERT_REVERSED,
        reversal,
        parameters ->
            parameters
                .add(original, JournalState.REFUSED)
                .add(ResponseCode.ISSUER_UNAVAILABLE.code())
                .add(now)
                .add(now)
                .add(now)
                .add(reversal.key())
                .add(now));
  }

  /** Runs one of the statements that store an {@code 0400}. Each adds one row or none. */
  private ReversalResult reverse(String step, String sql, Reversal reversal, Filling filling) {
    String which = "stan=" + reversal.key().stan();
    ReversalResult lost = new ReversalResult.LostRace();
    try (Connection connection = database.connection();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      filling.fill(new Parameters(statement));
      if (statement.executeUpdate() == 1) {
        return new ReversalResult.Stored();
      }
    } catch (SQLException e) {
      if (!isKnownReversal(e)) {
        logFailure(LOG, step, which, e);
        return new ReversalResult.Failed();
      }
      lost = new ReversalResult.KeyTaken();
    }
    LOG.log(WARNING, "event=lost_race step=" + step + " " + which);
    return lost;
  }

  /** The server has rolled the whole statement back, because the {@code 0400} is stored by now. */
  private static boolean isKnownReversal(SQLException e) {
    return UNIQUE_VIOLATION.equals(e.getSQLState())
        && e instanceof PSQLException fromServer
        && fromServer.getServerErrorMessage() != null
        && REVERSAL_KEY.equals(fromServer.getServerErrorMessage().getConstraint());
  }

  /** The history of a row that has lost a change says so. */
  private ReversalResult noted(ReversalResult result, long id, JournalState from, JournalState to) {
    if (result instanceof ReversalResult.LostRace) {
      addEvent(id, "lost_race", "wanted " + from + " to " + to);
    }
    return result;
  }

  /** What the row count of a compare-and-set means. */
  private ChangeResult changed(int rows, long id, JournalState from, JournalState to) {
    if (rows == 0) {
      LOG.log(WARNING, "event=lost_race id=" + id + " from=" + from + " to=" + to);
      addEvent(id, "lost_race", "wanted " + from + " to " + to);
      return new ChangeResult.LostRace();
    }
    return new ChangeResult.Changed();
  }

  /**
   * Adds a line to the history of a row without changing the row. No answer depends on it, so a
   * failure is only logged.
   *
   * @param event lower-case letters and {@code _}
   * @param detail at most 200 characters, never a card number
   */
  void addEvent(long id, String event, String detail) {
    try (Connection connection = database.connection();
        PreparedStatement add = connection.prepareStatement(ADD_EVENT)) {
      add.setLong(1, id);
      add.setObject(2, utc(clock.instant()));
      add.setString(3, event);
      add.setString(4, detail);
      add.executeUpdate();
    } catch (SQLException e) {
      logFailure(LOG, "add_event", "id=" + id, e);
    }
  }

  /** Never the text of the error, nor the exception itself: they can quote the row. */
  static void logFailure(System.Logger log, String step, String which, SQLException e) {
    logFailure(log, ERROR, step, which, e);
  }

  static void logFailure(
      System.Logger log, System.Logger.Level level, String step, String which, SQLException e) {
    log.log(
        level,
        "event=journal_failed step="
            + step
            + " "
            + which
            + " sqlstate="
            + Objects.requireNonNullElse(e.getSQLState(), "none")
            + " error="
            + e.getClass().getSimpleName());
  }

  static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
