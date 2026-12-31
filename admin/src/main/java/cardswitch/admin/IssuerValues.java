package cardswitch.admin;

import cardswitch.admin.Prometheus.Series;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The values of one query by issuer. */
record IssuerValues(Map<String, Double> byIssuer) {

  static final IssuerValues NONE = new IssuerValues(Map.of());

  /** The newest value of each series that names an issuer; none if the call gave nothing. */
  static IssuerValues of(Optional<List<Series>> answer) {
    Map<String, Double> byIssuer = new HashMap<>();
    for (Series series : answer.orElse(List.of())) {
      String issuer = series.labels().get("issuer");
      if (issuer != null && !series.samples().isEmpty()) {
        byIssuer.put(issuer, series.samples().getLast().value());
      }
    }
    return new IssuerValues(byIssuer);
  }

  /** Null for no series, {@code NaN} or an infinite value. */
  Double number(String issuerId) {
    Double value = byIssuer.get(issuerId);
    return value == null || !Double.isFinite(value) ? null : value;
  }

  Long count(String issuerId) {
    Double value = number(issuerId);
    return value == null ? null : Math.round(value);
  }

  Instant time(String issuerId) {
    Double value = number(issuerId);
    return value == null ? null : Instant.ofEpochMilli(Math.round(value * 1000));
  }

  /**
   * Of all issuers. Null if there is none, or if one is not known: a part is not the whole.
   *
   * @param issuers those there are; the switch may not have a value for each yet
   */
  Long total(List<String> issuers) {
    if (!byIssuer.keySet().containsAll(issuers)) {
      return null;
    }
    double sum = 0;
    for (double value : byIssuer.values()) {
      sum += value;
    }
    return byIssuer.isEmpty() || !Double.isFinite(sum) ? null : Math.round(sum);
  }
}
