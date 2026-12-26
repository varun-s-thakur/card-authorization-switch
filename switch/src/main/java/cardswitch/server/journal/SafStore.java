package cardswitch.server.journal;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.ResponseCode;
import cardswitch.server.card.ProtectedPan;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * The reversal advices that wait for their issuer (docs/design.md section 31). The statements of
 * {@link Journal} that time out or reverse a request put them in. Each step here is one statement
 * that commits by itself.
 *
 * <p>Every method blocks, for as long as the limits of {@link DatabaseConfig} allow. Safe for use
 * by many threads.
 */
public final class SafStore {

  private static final System.Logger LOG = System.getLogger(SafStore.class.getName());

  /**
   * Counts the attempt and moves the next one ahead before anything is sent. So there is no state
   * "being sent" that a crash could leave behind: the row is due again by itself.
   */
  static final String CLAIM =
      """
      WITH due AS (
        SELECT id FROM saf WHERE issuer_id = ? AND state = 'PENDING' AND next_attempt_at <= ?
        ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
      UPDATE saf s SET attempts = s.attempts + 1, next_attempt_at = ?, updated_at = ?
      FROM due, journal j WHERE s.id = due.id AND j.id = s.journal_id
      RETURNING s.id, s.journal_id, old.attempts AS earlier_attempts,
        s.stan AS advice_stan, s.transmitted_at AS advice_transmitted_at,
        j.state, j.acquirer_id, j.stan, j.transmitted_at,
        j.pan_masked, j.pan_ciphertext, j.pan_hash, j.pan_key_version,
        j.processing_code, j.amount, j.currency, j.local_time, j.local_date,
        j.rrn, j.terminal_id, j.merchant_id,
        j.issuer_stan, j.issuer_transmitted_at, j.auth_code
      """;

  /**
   * Both rows change or neither does. Locks the journal row first, then the advice, as {@link
   * Journal#timeOut} does. Without that lock the advice could end while another change wins the
   * journal row, and nobody would send it again.
   */
  private static final String FINISH =
      """
      WITH held AS (
        SELECT s.id AS saf_id FROM saf s JOIN journal j ON j.id = s.journal_id
        WHERE s.id = ? AND j.state = ? FOR UPDATE OF j),
      done AS (
        UPDATE saf s SET state = 'DONE', response_code = ?, updated_at = ?
        FROM held WHERE s.id = held.saf_id AND s.state = 'PENDING'
        RETURNING s.journal_id),
      changed AS (
        UPDATE journal j SET state = 'REVERSED', updated_at = ?
        FROM done WHERE j.id = done.journal_id
        RETURNING j.id, old.state AS from_state, new.state AS to_state)
      INSERT INTO journal_event (journal_id, at, event, from_state, to_state, detail)
      SELECT id, ?, 'state_changed', from_state, to_state, ? FROM changed
      """;

  private final Database database;
  private final Journal journal;
  private final Clock clock;
  private final Duration lease;

  /**
   * @param journal takes the history of a refusal and of a lost race
   * @param lease the time between two attempts. Longer than one attempt can take, or an advice
   *     could be on its way twice at once
   */
  public SafStore(Database database, Journal journal, Clock clock, Duration lease) {
    this.database = Objects.requireNonNull(database, "database");
    this.journal = Objects.requireNonNull(journal, "journal");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.lease = Objects.requireNonNull(lease, "lease");
  }

  /** Takes the advice of this issuer that has been due for longest, for one attempt. */
  public ClaimResult claim(String issuerId) {
    Instant now = clock.instant();
    try (Connection connection = database.connection();
        PreparedStatement claim = connection.prepareStatement(CLAIM)) {
      int i = 0;
      claim.setString(++i, issuerId);
      claim.setObject(++i, Journal.utc(now));
      claim.setObject(++i, Journal.utc(now.plus(lease)));
      claim.setObject(++i, Journal.utc(now));
      try (ResultSet row = claim.executeQuery()) {
        return row.next() ? new ClaimResult.Claimed(advice(row)) : new ClaimResult.NothingDue();
      }
    } catch (SQLException e) {
      Journal.logFailure(LOG, "claim", "issuer=" + issuerId, e);
      return new ClaimResult.Failed();
    }
  }

  /**
   * The issuer has confirmed the advice: the authorization is reversed. If the advice is done
   * already, or the authorization has changed since the claim, both stay as they are and the
   * history gets a {@code lost_race} event.
   *
   * @param code the issuer's code, {@code 00} or {@code 94}
   */
  public ChangeResult finish(Advice advice, ResponseCode code) {
    OffsetDateTime now = Journal.utc(clock.instant());
    int changed;
    try (Connection connection = database.connection();
        PreparedStatement finish = connection.prepareStatement(FINISH)) {
      int i = 0;
      finish.setLong(++i, advice.id());
      finish.setString(++i, advice.journalState().name());
      finish.setString(++i, code.code());
      finish.setObject(++i, now);
      finish.setObject(++i, now);
      finish.setObject(++i, now);
      finish.setString(++i, "advice confirmed with " + code.code());
      changed = finish.executeUpdate();
    } catch (SQLException e) {
      Journal.logFailure(LOG, "finish_advice", which(advice), e);
      return new ChangeResult.Failed();
    }
    if (changed == 0) {
      LOG.log(WARNING, "event=lost_race " + which(advice) + " to=" + JournalState.REVERSED);
      journal.addEvent(
          advice.journalId(),
          "lost_race",
          "wanted " + advice.journalState() + " to " + JournalState.REVERSED);
      return new ChangeResult.LostRace();
    }
    return new ChangeResult.Changed();
  }

  /** The issuer has refused the advice. It stays in the queue; this adds why to the history. */
  public void noteRefusal(Advice advice, ResponseCode code) {
    journal.addEvent(advice.journalId(), "advice_refused", "with " + code.code());
  }

  private static String which(Advice advice) {
    return "saf="
        + advice.id()
        + " id="
        + advice.journalId()
        + " stan="
        + advice.stan()
        + " attempt="
        + (advice.earlierAttempts() + 1);
  }

  private static Advice advice(ResultSet row) throws SQLException {
    ProtectedPan pan =
        new ProtectedPan(
            row.getString("pan_masked"),
            row.getBytes("pan_ciphertext"),
            row.getBytes("pan_hash"),
            row.getInt("pan_key_version"));
    Authorization original =
        new Authorization(
            new IdempotencyKey(
                row.getString("acquirer_id"),
                row.getString("stan"),
                instant(row, "transmitted_at")),
            pan,
            row.getString("processing_code"),
            row.getLong("amount"),
            row.getString("currency"),
            row.getString("local_time"),
            row.getString("local_date"),
            row.getString("rrn"),
            row.getString("terminal_id"),
            row.getString("merchant_id"));
    return new Advice(
        row.getLong("id"),
        row.getLong("journal_id"),
        JournalState.valueOf(row.getString("state")),
        row.getInt("earlier_attempts"),
        row.getString("advice_stan"),
        instant(row, "advice_transmitted_at"),
        original,
        row.getString("issuer_stan"),
        instant(row, "issuer_transmitted_at"),
        Optional.ofNullable(row.getString("auth_code")));
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }
}
