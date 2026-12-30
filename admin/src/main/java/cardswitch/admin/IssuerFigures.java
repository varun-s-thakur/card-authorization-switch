package cardswitch.admin;

import cardswitch.admin.Answers.IssuerNow;
import cardswitch.admin.Answers.IssuerStatus;
import cardswitch.admin.Prometheus.Call;

/** What both the list of issuers and the stream show of each issuer, as the metrics have it now. */
record IssuerFigures(
    IssuerValues up,
    IssuerValues since,
    IssuerValues p99,
    IssuerValues inFlight,
    IssuerValues pending,
    IssuerValues oldestPending) {

  /** While the switch does not answer, nothing is known. */
  static final IssuerFigures NONE =
      new IssuerFigures(
          IssuerValues.NONE,
          IssuerValues.NONE,
          IssuerValues.NONE,
          IssuerValues.NONE,
          IssuerValues.NONE,
          IssuerValues.NONE);

  static final String P99 =
      "histogram_quantile(0.99, sum by (le, issuer)"
          + " (rate(switch_issuer_answer_seconds_bucket[1m])))";

  /** The queries of these figures, sent but not yet answered. */
  record Calls(Call up, Call since, Call p99, Call inFlight, Call pending, Call oldestPending) {

    IssuerFigures await(Prometheus prometheus) {
      return new IssuerFigures(
          IssuerValues.of(prometheus.await(up)),
          IssuerValues.of(prometheus.await(since)),
          IssuerValues.of(prometheus.await(p99)),
          IssuerValues.of(prometheus.await(inFlight)),
          IssuerValues.of(prometheus.await(pending)),
          IssuerValues.of(prometheus.await(oldestPending)));
    }
  }

  /** All at once, so that a slow Prometheus costs 2 s and not 2 s for each. */
  static Calls send(Prometheus prometheus) {
    return new Calls(
        prometheus.now("switch_issuer_up"),
        prometheus.now("switch_issuer_state_since_timestamp_seconds"),
        prometheus.now(P99),
        prometheus.now("switch_in_flight"),
        prometheus.now("switch_reversal_advices{state=\"pending\"}"),
        prometheus.now("switch_reversal_advice_oldest_age_seconds"));
  }

  IssuerNow of(String id) {
    Double value = up.number(id);
    IssuerStatus status =
        value == null ? IssuerStatus.UNKNOWN : value == 1 ? IssuerStatus.UP : IssuerStatus.DOWN;
    Double answer = p99.number(id);
    Long waiting = inFlight.count(id);
    return new IssuerNow(
        id,
        status,
        value == null ? null : since.time(id),
        answer == null ? null : answer * 1000,
        waiting == null ? null : Math.toIntExact(waiting),
        pending.count(id),
        oldestPending.number(id));
  }
}
