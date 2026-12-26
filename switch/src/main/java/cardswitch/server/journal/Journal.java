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

/**
 * The stored authorizations. Each change is one statement that commits by itself and writes its
 * history row too (docs/design.md section 21). Only {@link InsertResult.Inserted} and {@link
 * ChangeResult.Changed} allow the message that reflects the change to go out. After any other
 * result only what {@link #find} then reads may be sent.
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

  /**
   * The state, the advice that undoes the request and the history row, all or none. The advice
   * waits until the issuer has had its time for the {@code 0100}: over a new connection it could be
   * read first (docs/design.md section 31).
   */
  private static final String TIME_OUT =
      """
      WITH changed AS (
        UPDATE journal SET state = 'TIMED_OUT', response_code = '68', updated_at = ?
        WHERE id = ? AND state = 'FORWARDED'
        RETURNING id, issuer_id, issuer_transmitted_at,
          old.state AS from_state, new.state AS to_state),
      queued AS (
        INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,
                         next_attempt_at, created_at, updated_at)
        SELECT id, issuer_id, 'PENDING', ?, lpad(nextval('issuer_stan_seq')::text, 6, '0'), ?, 0,
               greatest(?, issuer_transmitted_at + make_interval(secs => ?)), ?, ? FROM changed)
      INSERT INTO journal_event (journal_id, at, event, from_state, to_state, detail)
      SELECT id, ?, 'state_changed', from_state, to_state, ? FROM changed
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
    IdempotencyKey key = request.key();
    ProtectedPan pan = request.pan();
    OffsetDateTime now = utc(clock.instant());
    try (Connection connection = database.connection();
        PreparedStatement insert = connection.prepareStatement(INSERT)) {
      int i = 0;
      insert.setString(++i, key.acquirerId());
      insert.setString(++i, key.stan());
      insert.setObject(++i, utc(key.transmittedAt()));
      insert.setString(++i, state.name());
      insert.setString(++i, pan.masked());
      insert.setBytes(++i, pan.ciphertext());
      insert.setBytes(++i, pan.hash());
      insert.setInt(++i, pan.keyVersion());
      insert.setString(++i, request.processingCode());
      insert.setLong(++i, request.amount());
      insert.setString(++i, request.currency());
      insert.setString(++i, request.localTime());
      insert.setString(++i, request.localDate());
      insert.setString(++i, request.rrn());
      insert.setString(++i, request.terminalId());
      insert.setString(++i, request.merchantId());
      insert.setString(++i, issuerId);
      insert.setObject(
          ++i,
          issuerTransmittedAt == null ? null : utc(issuerTransmittedAt),
          Types.TIMESTAMP_WITH_TIMEZONE);
      insert.setBoolean(++i, state == JournalState.FORWARDED);
      insert.setString(++i, responseCode);
      insert.setObject(++i, now);
      insert.setObject(++i, now);
      insert.setObject(++i, now);
      try (ResultSet added = insert.executeQuery()) {
        return added.next()
            ? new InsertResult.Inserted(
                added.getLong("id"), Optional.ofNullable(added.getString("issuer_stan")))
            : new InsertResult.Duplicate();
      }
    } catch (SQLException e) {
      logFailure(LOG, "insert", "stan=" + key.stan(), e);
      return new InsertResult.Failed();
    }
  }

  /** The stored request with this key, as it is committed now. */
  public FindResult find(IdempotencyKey key) {
    try (Connection connection = database.connection();
        PreparedStatement find = connection.prepareStatement(FIND)) {
      find.setString(1, key.acquirerId());
      find.setString(2, key.stan());
      find.setObject(3, utc(key.transmittedAt()));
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
    OffsetDateTime now = utc(clock.instant());
    int changed;
    try (Connection connection = database.connection();
        PreparedStatement change = connection.prepareStatement(CHANGE)) {
      int i = 0;
      change.setString(++i, to.name());
      change.setString(++i, code.code());
      change.setString(++i, authCode.orElse(null));
      change.setObject(++i, now);
      change.setLong(++i, id);
      change.setString(++i, from.name());
      change.setObject(++i, now);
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
    OffsetDateTime nowUtc = utc(now);
    int changed;
    try (Connection connection = database.connection();
        PreparedStatement timeOut = connection.prepareStatement(TIME_OUT)) {
      int i = 0;
      timeOut.setObject(++i, nowUtc);
      timeOut.setLong(++i, id);
      timeOut.setString(++i, reason.stored());
      // Field 7 of the advice, so whole seconds.
      timeOut.setObject(++i, utc(now.truncatedTo(ChronoUnit.SECONDS)));
      timeOut.setObject(++i, nowUtc);
      timeOut.setDouble(++i, answerTimeout.toMillis() / 1000.0);
      timeOut.setObject(++i, nowUtc);
      timeOut.setObject(++i, nowUtc);
      timeOut.setObject(++i, nowUtc);
      timeOut.setString(++i, reason.stored());
      changed = timeOut.executeUpdate();
    } catch (SQLException e) {
      logFailure(LOG, "time_out", "id=" + id, e);
      return new ChangeResult.Failed();
    }
    return changed(changed, id, JournalState.FORWARDED, JournalState.TIMED_OUT);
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
  public void addEvent(long id, String event, String detail) {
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
    log.log(
        ERROR,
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
