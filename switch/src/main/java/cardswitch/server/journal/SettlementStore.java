package cardswitch.server.journal;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * Picks what a day's settlement file holds, and reads it back (docs/design.md section 48). Safe
 * beside a running switch: it only reads {@code journal}.
 */
public final class SettlementStore {

  /**
   * One statement, so that the day and its items are one commit and one view of the journal.
   * Another run of the same day waits on the primary key and then adds nothing. A run of another
   * day that picks the same rows meets the unique key of the items and is rolled back as a whole.
   */
  private static final String SETTLE =
      """
      WITH day AS (
        INSERT INTO settlement (business_date, created_at)
        SELECT ?, ? WHERE NOT EXISTS (SELECT FROM settlement WHERE business_date > ?)
        ON CONFLICT (business_date) DO NOTHING
        RETURNING business_date),
      sales AS (
        INSERT INTO settlement_item (business_date, journal_id, kind)
        SELECT d.business_date, n.id, 'SALE' FROM day d CROSS JOIN (
          SELECT id FROM journal WHERE state = 'APPROVED' AND updated_at < ?
          EXCEPT
          SELECT journal_id FROM settlement_item WHERE kind = 'SALE') n),
      reversals AS (
        INSERT INTO settlement_item (business_date, journal_id, kind)
        SELECT d.business_date, n.journal_id, 'REVERSAL' FROM day d CROSS JOIN (
          (SELECT journal_id FROM settlement_item WHERE kind = 'SALE'
           INTERSECT
           SELECT id FROM journal WHERE state IN ('REVERSING', 'REVERSED'))
          EXCEPT
          SELECT journal_id FROM settlement_item WHERE kind = 'REVERSAL') n)
      SELECT count(*) FROM day
      """;

  private static final String CREATED = "SELECT created_at FROM settlement WHERE business_date = ?";

  private static final String NEXT =
      "SELECT min(business_date) FROM settlement WHERE business_date > ?";

  /** Sales first, each kind in the order of the journal, so that every run writes the same file. */
  private static final String ITEMS =
      """
      SELECT i.kind, j.id, j.acquirer_id, j.stan, j.transmitted_at, j.issuer_id, j.pan_masked,
        j.processing_code, j.amount, j.currency, j.auth_code, j.rrn, j.merchant_id, j.terminal_id
      FROM settlement_item i JOIN journal j ON j.id = i.journal_id
      WHERE i.business_date = ?
      ORDER BY i.kind DESC, i.journal_id
      """;

  /** Rows the driver holds at once, so that memory does not grow with the day. */
  private static final int FETCH_SIZE = 1_000;

  private SettlementStore() {}

  /** Takes the items of a file one by one. */
  @FunctionalInterface
  public interface ItemSink {
    void accept(SettlementItem item) throws IOException;
  }

  /**
   * Settles the day if it is not yet. Blocks for as long as the limits of the connection allow.
   *
   * @param connection with {@code autoCommit} on, from {@link Database#connect}
   * @param date a UTC day that has ended, which the caller checks
   * @throws SQLException if it failed or the outcome is unknown. Its text can quote a row
   */
  public static SettlementResult settle(Connection connection, LocalDate date, Clock clock)
      throws SQLException {
    try (PreparedStatement settle = connection.prepareStatement(SETTLE)) {
      int i = 0;
      settle.setObject(++i, date);
      settle.setObject(++i, Journal.utc(clock.instant()));
      settle.setObject(++i, date);
      settle.setObject(++i, date.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
      try (ResultSet row = settle.executeQuery()) {
        row.next();
      }
    }
    // Read back, whether this call or an earlier one made the row.
    Optional<OffsetDateTime> created = created(connection, date);
    if (created.isPresent()) {
      return new SettlementResult.Settled(created.get().toInstant());
    }
    return new SettlementResult.LaterDaySettled(next(connection, date));
  }

  /**
   * Gives the items of a settled day to {@code sink}, in the order of the file. It reads in one
   * transaction of its own and leaves {@code autoCommit} on. Blocks for as long as the limits of
   * the connection and the sink allow.
   *
   * @param idle the server ends the session if the sink takes longer than this between two parts,
   *     so that a disk that hangs does not keep a transaction open
   * @throws SQLException if the database fails
   * @throws IOException if the sink does
   */
  public static void items(Connection connection, LocalDate date, Duration idle, ItemSink sink)
      throws SQLException, IOException {
    // The driver reads in parts only inside a transaction.
    connection.setAutoCommit(false);
    try (Statement limit = connection.createStatement();
        PreparedStatement select = connection.prepareStatement(ITEMS)) {
      // For this transaction only. A number, so that nothing from outside is in the text.
      limit.execute("SET LOCAL idle_in_transaction_session_timeout = " + idle.toMillis());
      select.setFetchSize(FETCH_SIZE);
      select.setObject(1, date);
      try (ResultSet row = select.executeQuery()) {
        while (row.next()) {
          sink.accept(item(row));
        }
      }
    } finally {
      connection.rollback();
      connection.setAutoCommit(true);
    }
  }

  private static SettlementItem item(ResultSet row) throws SQLException {
    return new SettlementItem(
        SettlementItem.Kind.valueOf(row.getString("kind")),
        row.getLong("id"),
        row.getString("acquirer_id"),
        row.getString("stan"),
        row.getObject("transmitted_at", OffsetDateTime.class).toInstant(),
        row.getString("issuer_id"),
        row.getString("pan_masked"),
        row.getString("processing_code"),
        row.getLong("amount"),
        row.getString("currency"),
        row.getString("auth_code"),
        row.getString("rrn"),
        row.getString("merchant_id"),
        row.getString("terminal_id"));
  }

  private static Optional<OffsetDateTime> created(Connection connection, LocalDate date)
      throws SQLException {
    try (PreparedStatement select = connection.prepareStatement(CREATED)) {
      select.setObject(1, date);
      try (ResultSet row = select.executeQuery()) {
        return row.next()
            ? Optional.of(row.getObject("created_at", OffsetDateTime.class))
            : Optional.empty();
      }
    }
  }

  private static LocalDate next(Connection connection, LocalDate date) throws SQLException {
    try (PreparedStatement select = connection.prepareStatement(NEXT)) {
      select.setObject(1, date);
      try (ResultSet row = select.executeQuery()) {
        row.next();
        return row.getObject(1, LocalDate.class);
      }
    }
  }
}
