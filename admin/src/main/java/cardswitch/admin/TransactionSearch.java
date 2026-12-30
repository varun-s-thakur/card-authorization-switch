package cardswitch.admin;

import java.time.OffsetDateTime;
import java.util.Optional;

/** The filters of one search; all that are there must hold. */
record TransactionSearch(
    Optional<String> rrn,
    Optional<String> stan,
    Optional<String> panLast4,
    Optional<TransactionState> state,
    Optional<String> responseCode,
    Optional<OffsetDateTime> from,
    Optional<OffsetDateTime> to,
    Optional<Cursor> cursor,
    int limit) {}
