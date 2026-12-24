package cardswitch.server.journal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Optional;

/** Writes field 7, and gives a received one, which has no year, its year (design section 28). */
public final class TransmissionTime {

  /** Strict, so that 29 February exists in leap years only. */
  private static final DateTimeFormatter WITH_YEAR =
      DateTimeFormatter.ofPattern("uuuu-MMddHHmmss", Locale.ROOT)
          .withResolverStyle(ResolverStyle.STRICT);

  private static final DateTimeFormatter FIELD_7 =
      DateTimeFormatter.ofPattern("MMddHHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

  private TransmissionTime() {}

  /** Field 7 for a message sent at this time: {@code MMDDhhmmss} in UTC. */
  public static String format(Instant time) {
    return FIELD_7.format(time);
  }

  /**
   * The instant closest to {@code now} that field 7 can mean; the earlier one if two are equally
   * close.
   *
   * @param field7 {@code MMDDhhmmss} in UTC
   * @return empty if the date exists in none of the three years around {@code now}
   */
  public static Optional<Instant> resolve(String field7, Instant now) {
    int thisYear = now.atOffset(ZoneOffset.UTC).getYear();
    Optional<Instant> closest = Optional.empty();
    for (int year = thisYear - 1; year <= thisYear + 1; year++) {
      Optional<Instant> candidate = at(year, field7);
      if (candidate.isPresent()
          && (closest.isEmpty()
              || distance(candidate.get(), now).compareTo(distance(closest.get(), now)) < 0)) {
        closest = candidate;
      }
    }
    return closest;
  }

  private static Optional<Instant> at(int year, String field7) {
    try {
      return Optional.of(
          LocalDateTime.parse(year + "-" + field7, WITH_YEAR).toInstant(ZoneOffset.UTC));
    } catch (DateTimeParseException e) {
      // The date does not exist in that year: one candidate fewer.
      return Optional.empty();
    }
  }

  private static Duration distance(Instant a, Instant b) {
    return Duration.between(a, b).abs();
  }
}
