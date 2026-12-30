package cardswitch.admin;

import java.time.Instant;
import java.util.List;

/** The bodies of the answers, named as the schemas of {@code openapi.yaml}. */
final class Answers {

  private Answers() {}

  record Transaction(
      long id,
      Instant receivedAt,
      String panMasked,
      long amountMinor,
      String currency,
      String issuerId,
      String state,
      String responseCode) {}

  record TransactionPage(List<Transaction> items, String next) {}

  record MessageFields(
      String acquirerId,
      String stan,
      Instant transmittedAt,
      String processingCode,
      String localTime,
      String localDate,
      String rrn,
      String terminalId,
      String merchantId,
      String authCode,
      String issuerStan,
      Instant issuerTransmittedAt,
      Instant updatedAt) {}

  record TrailEvent(
      long id, Instant at, String event, String fromState, String toState, String detail) {}

  record Reversal(String stan, Instant transmittedAt, Instant receivedAt) {}

  record Advice(
      String state,
      String reason,
      int attempts,
      int refusals,
      String nextMti,
      Instant nextAttemptAt,
      String responseCode,
      Instant createdAt,
      Instant updatedAt) {}

  record TransactionDetail(
      Transaction transaction,
      MessageFields fields,
      List<TrailEvent> trail,
      boolean trailCut,
      List<Reversal> reversals,
      Advice advice) {}

  record AdviceRow(
      long transactionId,
      String transactionState,
      String issuerId,
      String panMasked,
      long amountMinor,
      String currency,
      Advice advice) {}

  record AdvicePage(List<AdviceRow> items, String next) {}

  enum IssuerStatus {
    UP,
    DOWN,
    UNKNOWN
  }

  record Point(Instant at, Double value) {}

  record Outage(Instant from, Instant to, boolean startedEarlier) {}

  record Issuer(
      String id,
      IssuerStatus status,
      Instant since,
      Double p99Ms,
      Long pendingAdvices,
      Instant lastHeardAt,
      Integer inFlight,
      Double timeoutPercent,
      Long deadLetters,
      Double oldestPendingSeconds,
      List<Point> p99History,
      List<Outage> outages,
      boolean outagesCut) {}

  record IssuerList(Instant at, List<Issuer> items) {}
}
