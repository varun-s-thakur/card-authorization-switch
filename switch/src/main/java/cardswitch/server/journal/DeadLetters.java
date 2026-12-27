package cardswitch.server.journal;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * Puts a reversal advice that its issuer has refused too often back in the queue (docs/design.md
 * section 37). Safe beside a running switch: no worker holds a dead letter.
 */
public final class DeadLetters {

  /**
   * Locks the journal row first, then the advice, as {@link SafStore} does. The issuer has seen
   * this advice before, so it goes on as a repeat: one attempt and not none.
   */
  private static final String REQUEUE =
      """
      WITH held AS (
        SELECT s.id FROM saf s JOIN journal j ON j.id = s.journal_id
        WHERE j.id = ? FOR UPDATE OF j),
      back AS (
        UPDATE saf s SET state = 'PENDING', attempts = 1, refusals = 0, response_code = NULL,
          next_attempt_at = ?, updated_at = ?
        FROM held WHERE s.id = held.id AND s.state = 'DEAD_LETTER'
        RETURNING s.journal_id, old.attempts, old.refusals, old.response_code)
      INSERT INTO journal_event (journal_id, at, event, detail)
      SELECT journal_id, ?, 'requeued', 'after ' || attempts || ' attempts and ' || refusals
        || ' refusals, the last with ' || response_code FROM back
      """;

  private static final String STATE = "SELECT state FROM saf WHERE journal_id = ?";

  /** A dead letter that the first try did not see is there for the second. */
  private static final int TRIES = 2;

  private DeadLetters() {}

  /**
   * One statement that commits by itself, and a second one to say why if it changed nothing. Both
   * run twice at most. Blocks for as long as the limits of the connection allow.
   *
   * @param connection with {@code autoCommit} on, from {@link Database#connect}
   * @param journalId the row of the authorization that the advice undoes
   * @throws SQLException if it failed or the outcome is unknown. Its text can quote the row
   */
  public static RequeueResult requeue(Connection connection, long journalId, Clock clock)
      throws SQLException {
    Optional<String> state;
    int tries = 0;
    do {
      if (putBack(connection, journalId, clock)) {
        return new RequeueResult.Queued();
      }
      // Read after each try, as another run may have been first.
      state = state(connection, journalId);
      tries++;
      // A dead letter now: it became one while the statement waited for the journal row, too late
      // for it to see.
    } while (tries < TRIES && state.filter("DEAD_LETTER"::equals).isPresent());
    return state
        .<RequeueResult>map(RequeueResult.OtherState::new)
        .orElseGet(RequeueResult.NoAdvice::new);
  }

  private static boolean putBack(Connection connection, long journalId, Clock clock)
      throws SQLException {
    OffsetDateTime now = Journal.utc(clock.instant());
    try (PreparedStatement requeue = connection.prepareStatement(REQUEUE)) {
      int i = 0;
      requeue.setLong(++i, journalId);
      requeue.setObject(++i, now);
      requeue.setObject(++i, now);
      requeue.setObject(++i, now);
      return requeue.executeUpdate() == 1;
    }
  }

  private static Optional<String> state(Connection connection, long journalId) throws SQLException {
    try (PreparedStatement select = connection.prepareStatement(STATE)) {
      select.setLong(1, journalId);
      try (ResultSet row = select.executeQuery()) {
        return row.next() ? Optional.of(row.getString("state")) : Optional.empty();
      }
    }
  }
}
