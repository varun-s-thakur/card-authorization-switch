package cardswitch.server;

import cardswitch.server.journal.SettlementItem;
import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;

/**
 * Writes one settlement file as CSV (docs/design.md section 48): a header, one line per item, the
 * totals for each issuer and currency, and a trailer that shows that the file is whole. Fields are
 * quoted as in RFC 4180. Not safe for use by two threads.
 */
final class SettlementFile {

  private static final String END = "\r\n";

  private final Writer to;
  // At most one entry for each issuer and each of the 1,000 codes of field 49.
  private final Map<String, Map<String, Totals>> totals = new TreeMap<>();
  private long items;

  /** Writes the header at once. */
  SettlementFile(Writer to, LocalDate date, Instant createdAt) throws IOException {
    this.to = to;
    line("HEADER", date.toString(), createdAt.toString());
  }

  void add(SettlementItem item) throws IOException {
    line(
        item.kind().name(),
        Long.toString(item.journalId()),
        item.acquirerId(),
        item.stan(),
        item.transmittedAt().toString(),
        item.issuerId(),
        item.panMasked(),
        item.processingCode(),
        Long.toString(item.amount()),
        item.currency(),
        item.authCode(),
        item.rrn(),
        item.merchantId(),
        item.terminalId());
    Totals total =
        totals
            .computeIfAbsent(item.issuerId(), issuer -> new TreeMap<>())
            .computeIfAbsent(item.currency(), currency -> new Totals());
    total.add(item);
    items++;
  }

  /**
   * Writes the totals and the trailer. Call it once, last.
   *
   * @return how many items the file has
   */
  long finish() throws IOException {
    for (Map.Entry<String, Map<String, Totals>> issuer : totals.entrySet()) {
      for (Map.Entry<String, Totals> currency : issuer.getValue().entrySet()) {
        Totals total = currency.getValue();
        line(
            "TOTAL",
            issuer.getKey(),
            currency.getKey(),
            Long.toString(total.sales),
            Long.toString(total.salesAmount),
            Long.toString(total.reversals),
            Long.toString(total.reversalsAmount));
      }
    }
    line("TRAILER", Long.toString(items));
    return items;
  }

  private void line(String... fields) throws IOException {
    for (int i = 0; i < fields.length; i++) {
      if (i > 0) {
        to.write(',');
      }
      to.write(quoted(fields[i]));
    }
    to.write(END);
  }

  private static String quoted(String field) {
    if (field.indexOf(',') < 0
        && field.indexOf('"') < 0
        && field.indexOf('\r') < 0
        && field.indexOf('\n') < 0) {
      return field;
    }
    return '"' + field.replace("\"", "\"\"") + '"';
  }

  /** A sum that no {@code long} holds stops the file: a wrong total is worse than none. */
  private static final class Totals {
    private long sales;
    private long salesAmount;
    private long reversals;
    private long reversalsAmount;

    private void add(SettlementItem item) {
      switch (item.kind()) {
        case SALE -> {
          sales++;
          salesAmount = Math.addExact(salesAmount, item.amount());
        }
        case REVERSAL -> {
          reversals++;
          reversalsAmount = Math.addExact(reversalsAmount, item.amount());
        }
      }
    }
  }
}
