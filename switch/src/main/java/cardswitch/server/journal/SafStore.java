package cardswitch.server.journal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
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
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;

/**
 * The reversal advices that wait for their issuer (docs/design.md sections 31 and 36). The
 * statements of {@link Journal} that time out or reverse a request put them in. Each step here is
 * one statement that commits by itself.
 *
 * <p>Every method blocks, for as long as the limits of {@link DatabaseConfig} allow. Safe for use
 * by many threads.
 */
public final class SafStore {

  private static final System.Logger LOG = System.getLogger(SafStore.class.getName());

  /**
   * Counts the attempt and moves the next one ahead before anything is sent. So there is no state
   * "being sent" that a crash could leave behind: the row is due again by itself. The pause doubles
   * with each attempt up to the longest one, and is never shorter than the lease.
   */
  static final String CLAIM =
      """
      WITH due AS (
        SELECT id FROM saf WHERE issuer_id = ? AND state = 'PENDING' AND next_attempt_at <= ?
        ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
      UPDATE saf s SET attempts = s.attempts + 1, updated_at = ?,
        next_attempt_at =
          ? + make_interval(secs => least(? * power(2, least(s.attempts, 20)), ?) * ?)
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

  /**
   * Counts one refusal of this attempt, and ends the advice if there were too many. The journal row
   * stays as it is, because the issuer may still hold the money. It is locked first all the same,
   * as in {@link #FINISH}.
   */
  private static final String REFUSE =
      """
      WITH held AS (
        SELECT s.id FROM saf s JOIN journal j ON j.id = s.journal_id
        WHERE s.id = ? FOR UPDATE OF j),
      refused AS (
        UPDATE saf s SET refusals = s.refusals + 1, updated_at = ?,
          state = CASE WHEN s.refusals + 1 >= ? THEN 'DEAD_LETTER' ELSE s.state END,
          response_code = CASE WHEN s.refusals + 1 >= ? THEN ? END
        FROM held WHERE s.id = held.id AND s.state = 'PENDING' AND s.attempts = ?
        RETURNING s.journal_id, s.state, s.refusals),
      noted AS (
        INSERT INTO journal_event (journal_id, at, event, detail)
        SELECT journal_id, ?,
          CASE state WHEN 'DEAD_LETTER' THEN 'dead_letter' ELSE 'advice_refused' END,
          'refusal ' || refusals || ' with ' || ? FROM refused)
      SELECT state, refusals FROM refused
      """;

  /** One row for each issuer that has an advice still open, so at most one for each issuer. */
  static final String QUEUES =
      """
      SELECT issuer_id,
        count(*) FILTER (WHERE state = 'PENDING') AS pending,
        count(*) FILTER (WHERE state = 'DEAD_LETTER') AS dead_letters,
        min(created_at) FILTER (WHERE state = 'PENDING') AS oldest_pending
      FROM saf WHERE state <> 'DONE' GROUP BY issuer_id
      """;

  /** The largest random part of a pause, of the pause itself. */
  private static final double LARGEST_EXTRA = 0.25;

  private static final double NANOS_PER_SECOND = 1e9;

  /**
   * How long and how often an advice is tried.
   *
   * @param lease the shortest time between two attempts. Longer than one attempt can take, or an
   *     advice could be on its way twice at once
   * @param longestPause where the doubling of that time stops, not counting the random part
   * @param mostRefusals after so many refusals of its issuer an advice is a dead letter
   */
  public record Limits(Duration lease, Duration longestPause, int mostRefusals) {

    public Limits {
      if (longestPause.compareTo(lease) < 0) {
        throw new IllegalArgumentException("longestPause must not be shorter than lease");
      }
      if (mostRefusals < 1) {
        throw new IllegalArgumentException("mostRefusals must be at least 1");
      }
    }
  }

  private final Database database;
  private final Journal journal;
  private final Clock clock;
  private final Limits limits;
  private final DoubleSupplier random;
  // Claims that failed since the last one that worked, of all workers together. Counting and
  // logging
  // are two steps, so at the end of an outage two workers can write their lines in the other order.
  private final AtomicLong failedClaims = new AtomicLong();
  private final AtomicBoolean queueReadFails = new AtomicBoolean();

  /**
   * @param journal takes the history of a refusal and of a lost race
   * @param random from 0 to below 1, for the pauses. Called by every worker's thread
   */
  public SafStore(
      Database database, Journal journal, Clock clock, Limits limits, DoubleSupplier random) {
    this.database = Objects.requireNonNull(database, "database");
    this.journal = Objects.requireNonNull(journal, "journal");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.limits = Objects.requireNonNull(limits, "limits");
    this.random = Objects.requireNonNull(random, "random");
  }

  /** Takes the advice of this issuer that has been due for longest, for one attempt. */
  public ClaimResult claim(String issuerId) {
    Instant now = clock.instant();
    try (Connection connection = database.connection();
        PreparedStatement claim = connection.prepareStatement(CLAIM)) {
      int i = 0;
      claim.setString(++i, issuerId);
      claim.setObject(++i, Journal.utc(now));
      claim.setObject(++i, Journal.utc(now));
      claim.setObject(++i, Journal.utc(now));
      claim.setDouble(++i, seconds(limits.lease()));
      claim.setDouble(++i, seconds(limits.longestPause()));
      claim.setDouble(++i, 1 + LARGEST_EXTRA * random.getAsDouble());
      try (ResultSet row = claim.executeQuery()) {
        ClaimResult result =
            row.next() ? new ClaimResult.Claimed(advice(row)) : new ClaimResult.NothingDue();
        claimWorked();
        return result;
      }
    } catch (SQLException e) {
      claimFailed(issuerId, e);
      return new ClaimResult.Failed();
    }
  }

  /**
   * While the database is down every worker fails every second or two. One line says it. A claim
   * that the stop of its worker cut off is no error, and says nothing about the database.
   */
  private void claimFailed(String issuerId, SQLException e) {
    if (Thread.currentThread().isInterrupted()) {
      Journal.logFailure(LOG, INFO, "claim", "issuer=" + issuerId, e);
      return;
    }
    boolean first = failedClaims.getAndIncrement() == 0;
    Journal.logFailure(LOG, first ? ERROR : DEBUG, "claim", "issuer=" + issuerId, e);
  }

  private void claimWorked() {
    // Read first: this is the usual case, and all workers share the counter.
    if (failedClaims.get() == 0) {
      return;
    }
    long failed = failedClaims.getAndSet(0);
    if (failed > 0) {
      LOG.log(INFO, "event=claims_work_again failed=" + failed);
    }
  }

  /**
   * What waits for each issuer, as it is committed now. An issuer with nothing open is not in the
   * map.
   *
   * @return empty if the database did not say
   */
  public Optional<Map<String, IssuerQueue>> queues() {
    try (Connection connection = database.connection();
        PreparedStatement select = connection.prepareStatement(QUEUES);
        ResultSet rows = select.executeQuery()) {
      Map<String, IssuerQueue> queues = new HashMap<>();
      while (rows.next()) {
        OffsetDateTime oldest = rows.getObject("oldest_pending", OffsetDateTime.class);
        queues.put(
            rows.getString("issuer_id"),
            new IssuerQueue(
                rows.getLong("pending"),
                rows.getLong("dead_letters"),
                Optional.ofNullable(oldest).map(OffsetDateTime::toInstant)));
      }
      queueReadFails.set(false);
      return Optional.of(Map.copyOf(queues));
    } catch (SQLException e) {
      // As with the claims: one line says it, and the rest of an outage is detail.
      Journal.logFailure(
          LOG, queueReadFails.getAndSet(true) ? DEBUG : WARNING, "read_queue", "of=saf", e);
      return Optional.empty();
    }
  }

  private static double seconds(Duration time) {
    return time.toNanos() / NANOS_PER_SECOND;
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

  /**
   * The issuer has refused the advice. It stays in the queue, or becomes a dead letter if that was
   * one refusal too many. If the advice is no longer in this attempt it stays as it is, and the
   * history gets a {@code lost_race} event.
   *
   * @param code the issuer's code, neither {@code 00} nor {@code 94}
   */
  public RefusalResult refuse(Advice advice, ResponseCode code) {
    OffsetDateTime now = Journal.utc(clock.instant());
    try (Connection connection = database.connection();
        PreparedStatement refuse = connection.prepareStatement(REFUSE)) {
      int i = 0;
      refuse.setLong(++i, advice.id());
      refuse.setObject(++i, now);
      refuse.setInt(++i, limits.mostRefusals());
      refuse.setInt(++i, limits.mostRefusals());
      refuse.setString(++i, code.code());
      refuse.setInt(++i, advice.earlierAttempts() + 1);
      refuse.setObject(++i, now);
      refuse.setString(++i, code.code());
      try (ResultSet row = refuse.executeQuery()) {
        if (row.next()) {
          return row.getString("state").equals("DEAD_LETTER")
              ? new RefusalResult.DeadLetter(row.getInt("refusals"))
              : new RefusalResult.Counted();
        }
      }
    } catch (SQLException e) {
      Journal.logFailure(LOG, "refuse_advice", which(advice), e);
      return new RefusalResult.Failed();
    }
    LOG.log(WARNING, "event=lost_race step=refuse_advice " + which(advice));
    journal.addEvent(
        advice.journalId(),
        "lost_race",
        "wanted to count the refusal of attempt " + (advice.earlierAttempts() + 1));
    return new RefusalResult.LostRace();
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
