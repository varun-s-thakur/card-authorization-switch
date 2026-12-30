package cardswitch.admin;

import cardswitch.admin.Answers.Advice;
import cardswitch.admin.Answers.AdvicePage;
import cardswitch.admin.Answers.AdviceRow;
import cardswitch.admin.Answers.MessageFields;
import cardswitch.admin.Answers.Reversal;
import cardswitch.admin.Answers.TrailEvent;
import cardswitch.admin.Answers.Transaction;
import cardswitch.admin.Answers.TransactionDetail;
import cardswitch.admin.Answers.TransactionPage;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What the console reads (docs/design.md section 47). Each statement is put together from the fixed
 * parts here, and every value is bound. Only the columns that {@code console_reader} may read are
 * named; of the card number that is the masked form.
 */
@Repository
class Journal {

  private static final int MOST_ISSUERS = 64;
  private static final int MOST_EVENTS = 200;
  private static final int MOST_REVERSALS = 20;

  private static final String ROW =
      "id, received_at, pan_masked, amount, currency, issuer_id, state, response_code";

  private static final String ADVICE =
      "s.state AS advice_state, s.reason, s.attempts, s.refusals, s.next_attempt_at,"
          + " s.response_code AS advice_code, s.created_at, s.updated_at AS advice_updated_at";

  private final JdbcClient jdbc;

  Journal(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  List<String> issuerIds() {
    return jdbc.sql("SELECT id FROM issuer ORDER BY id LIMIT " + MOST_ISSUERS)
        .query(String.class)
        .list();
  }

  /** Newest first. */
  TransactionPage transactions(TransactionSearch search) {
    List<String> conditions = new ArrayList<>();
    Map<String, Object> values = new HashMap<>();
    condition(conditions, values, search.rrn(), "rrn", "rrn = :rrn");
    condition(conditions, values, search.stan(), "stan", "stan = :stan");
    condition(
        conditions, values, search.panLast4(), "panLast4", "right(pan_masked, 4) = :panLast4");
    condition(conditions, values, search.state().map(Enum::name), "state", "state = :state");
    condition(conditions, values, search.responseCode(), "code", "response_code = :code");
    condition(conditions, values, search.from(), "from", "received_at >= :from");
    condition(conditions, values, search.to(), "to", "received_at < :to");
    search
        .cursor()
        .ifPresent(cursor -> {
          conditions.add("(received_at, id) < (:cursorAt, :cursorId)");
          values.put("cursorAt", cursor.time());
          values.put("cursorId", cursor.id());
        });
    // One row more than the page, which says whether there is a next one.
    values.put("rows", search.limit() + 1);
    List<Transaction> rows =
        jdbc.sql(
                "SELECT "
                    + ROW
                    + " FROM journal"
                    + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions))
                    + " ORDER BY received_at DESC, id DESC LIMIT :rows")
            .params(values)
            .query((row, number) -> transaction(row))
            .list();
    if (rows.size() <= search.limit()) {
      return new TransactionPage(rows, null);
    }
    List<Transaction> page = rows.subList(0, search.limit());
    Transaction last = page.getLast();
    return new TransactionPage(page, new Cursor(last.receivedAt(), last.id()).write());
  }

  private static void condition(
      List<String> conditions,
      Map<String, Object> values,
      Optional<?> value,
      String name,
      String condition) {
    value.ifPresent(given -> {
      conditions.add(condition);
      values.put(name, given);
    });
  }

  /** One state of the database for the four reads. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<TransactionDetail> transaction(long id) {
    Optional<Map.Entry<Transaction, MessageFields>> found =
        jdbc.sql(
                "SELECT "
                    + ROW
                    + ", acquirer_id, stan, transmitted_at, processing_code, local_time,"
                    + " local_date, rrn, terminal_id, merchant_id, auth_code, issuer_stan,"
                    + " issuer_transmitted_at, updated_at FROM journal WHERE id = :id")
            .param("id", id)
            .query((row, number) -> Map.entry(transaction(row), fields(row)))
            .optional();
    if (found.isEmpty()) {
      return Optional.empty();
    }
    List<TrailEvent> events =
        jdbc.sql(
                "SELECT id, at, event, from_state, to_state, detail FROM journal_event"
                    + " WHERE journal_id = :id ORDER BY id LIMIT "
                    + (MOST_EVENTS + 1))
            .param("id", id)
            .query((row, number) ->
                new TrailEvent(
                    row.getLong("id"),
                    time(row, "at"),
                    row.getString("event"),
                    row.getString("from_state"),
                    row.getString("to_state"),
                    row.getString("detail")))
            .list();
    List<Reversal> reversals =
        jdbc.sql(
                "SELECT stan, transmitted_at, received_at FROM reversal WHERE journal_id = :id"
                    + " ORDER BY id LIMIT "
                    + MOST_REVERSALS)
            .param("id", id)
            .query((row, number) ->
                new Reversal(
                    row.getString("stan"), time(row, "transmitted_at"), time(row, "received_at")))
            .list();
    Advice advice =
        jdbc.sql("SELECT " + ADVICE + " FROM saf s WHERE s.journal_id = :id")
            .param("id", id)
            .query((row, number) -> advice(row))
            .optional()
            .orElse(null);
    boolean cut = events.size() > MOST_EVENTS;
    return Optional.of(
        new TransactionDetail(
            found.get().getKey(),
            found.get().getValue(),
            cut ? events.subList(0, MOST_EVENTS) : events,
            cut,
            reversals,
            advice));
  }

  /** Oldest first. */
  AdvicePage advices(OpenAdviceState state, Optional<Cursor> after, int limit) {
    Map<String, Object> values = new HashMap<>();
    values.put("state", state.name());
    values.put("rows", limit + 1);
    String next = "";
    if (after.isPresent()) {
      next = " AND (s.created_at, s.id) > (:cursorAt, :cursorId)";
      values.put("cursorAt", after.get().time());
      values.put("cursorId", after.get().id());
    }
    List<Map.Entry<Cursor, AdviceRow>> rows =
        jdbc.sql(
                "SELECT s.id AS saf_id, s.journal_id, j.state AS transaction_state, s.issuer_id,"
                    + " j.pan_masked, j.amount, j.currency, "
                    + ADVICE
                    + " FROM saf s JOIN journal j ON j.id = s.journal_id"
                    // The second part lets the planner use the index that leaves out what is done.
                    + " WHERE s.state = :state AND s.state <> 'DONE'"
                    + next
                    + " ORDER BY s.created_at, s.id LIMIT :rows")
            .params(values)
            .query((row, number) -> {
              Advice advice = advice(row);
              return Map.entry(
                  new Cursor(advice.createdAt(), row.getLong("saf_id")),
                  new AdviceRow(
                      row.getLong("journal_id"),
                      row.getString("transaction_state"),
                      row.getString("issuer_id"),
                      row.getString("pan_masked"),
                      row.getLong("amount"),
                      row.getString("currency"),
                      advice));
            })
            .list();
    boolean more = rows.size() > limit;
    List<Map.Entry<Cursor, AdviceRow>> page = more ? rows.subList(0, limit) : rows;
    return new AdvicePage(
        page.stream().map(Map.Entry::getValue).toList(),
        more ? page.getLast().getKey().write() : null);
  }

  private static Transaction transaction(ResultSet row) throws SQLException {
    return new Transaction(
        row.getLong("id"),
        time(row, "received_at"),
        row.getString("pan_masked"),
        row.getLong("amount"),
        row.getString("currency"),
        row.getString("issuer_id"),
        row.getString("state"),
        row.getString("response_code"));
  }

  private static MessageFields fields(ResultSet row) throws SQLException {
    return new MessageFields(
        row.getString("acquirer_id"),
        row.getString("stan"),
        time(row, "transmitted_at"),
        row.getString("processing_code"),
        row.getString("local_time"),
        row.getString("local_date"),
        row.getString("rrn"),
        row.getString("terminal_id"),
        row.getString("merchant_id"),
        row.getString("auth_code"),
        row.getString("issuer_stan"),
        time(row, "issuer_transmitted_at"),
        time(row, "updated_at"));
  }

  private static Advice advice(ResultSet row) throws SQLException {
    String state = row.getString("advice_state");
    boolean pending = state.equals("PENDING");
    int attempts = row.getInt("attempts");
    return new Advice(
        state,
        row.getString("reason"),
        attempts,
        row.getInt("refusals"),
        pending ? (attempts == 0 ? "0420" : "0421") : null,
        pending ? time(row, "next_attempt_at") : null,
        row.getString("advice_code"),
        time(row, "created_at"),
        time(row, "advice_updated_at"));
  }

  private static Instant time(ResultSet row, String column) throws SQLException {
    OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
    return time == null ? null : time.toInstant();
  }
}
