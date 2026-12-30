package cardswitch.admin;

import cardswitch.admin.Answers.TransactionDetail;
import cardswitch.admin.Answers.TransactionPage;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** What happened to a payment. */
@RestController
class TransactionController {

  // At most 11 digits, as in `switch requeue`: a card number has 12 or more.
  private static final Pattern ID = Pattern.compile("[0-9]{1,11}");

  private final Journal journal;

  TransactionController(Journal journal) {
    this.journal = journal;
  }

  @GetMapping("/api/transactions")
  TransactionPage list(HttpServletRequest request) {
    Query query =
        Query.of(
            request.getParameterMap(),
            "rrn",
            "stan",
            "panLast4",
            "state",
            "responseCode",
            "from",
            "to",
            "cursor",
            "limit");
    Optional<OffsetDateTime> from = query.time("from");
    Optional<OffsetDateTime> to = query.time("to");
    if (from.isPresent() && to.isPresent() && !to.get().isAfter(from.get())) {
      throw new BadRequest("The parameter to must be after from.");
    }
    return journal.transactions(
        new TransactionSearch(
            query.text("rrn", Query.RRN),
            query.text("stan", Query.STAN),
            query.text("panLast4", Query.LAST4),
            query.choice("state", TransactionState.class),
            query.text("responseCode", Query.CODE),
            from,
            to,
            query.cursor(),
            query.limit()));
  }

  @GetMapping("/api/transactions/{id}")
  TransactionDetail one(@PathVariable("id") String id, HttpServletRequest request) {
    Query.of(request.getParameterMap());
    if (!ID.matcher(id).matches() || Long.parseLong(id) < 1) {
      throw BadRequest.of("id");
    }
    return journal.transaction(Long.parseLong(id)).orElseThrow(NotFound::new);
  }
}
