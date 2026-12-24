package cardswitch.server.journal;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.ResponseCode;
import cardswitch.server.card.ProtectedPan;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;

/**
 * The stored authorizations. Each step is one statement that commits by itself and writes its
 * history row too (docs/design.md section 21). A result other than {@link InsertResult.Inserted} or
 * {@link ChangeResult.Changed} means: send nothing.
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

  private static final String ADD_EVENT =
      "INSERT INTO journal_event (journal_id, at, event, detail) VALUES (?, ?, ?, ?)";

  private final Database database;
  private final Clock clock;

  public Journal(Database database, Clock clock) {
    this.database = Objects.requireNonNull(database, "database");
    this.clock = Objects.requireNonNull(clock, "clock");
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
      logFailure("insert", "stan=" + key.stan(), e);
      return new InsertResult.Failed();
    }
  }

  /**
   * Changes the state if it is still {@code from}. If it is not, the row stays as it is and gets a
   * {@code lost_race} event.
   *
   * @param authCode field 38; an approval needs one
   * @throws IllegalArgumentException if design section 21 does not allow the change: a bug of the
   *     caller
   */
  public ChangeResult change(
      long id, JournalState from, JournalState to, ResponseCode code, Optional<String> authCode) {
    if (!from.canBecome(to)) {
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
      logFailure("change", "id=" + id, e);
      return new ChangeResult.Failed();
    }
    if (changed == 0) {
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
      logFailure("add_event", "id=" + id, e);
    }
  }

  /** Never the text of the error, nor the exception itself: they can quote the row. */
  private static void logFailure(String step, String which, SQLException e) {
    LOG.log(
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

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
