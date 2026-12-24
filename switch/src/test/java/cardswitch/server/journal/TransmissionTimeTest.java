package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TransmissionTimeTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_224L);
  private static final DateTimeFormatter FIELD_7 =
      DateTimeFormatter.ofPattern("MMddHHmmss").withZone(ZoneOffset.UTC);

  /** The table of docs/design.md section 28. */
  @ParameterizedTest
  @CsvSource({
    "2027-01-01T00:00:03Z, 1231235959, 2026-12-31T23:59:59Z",
    "2026-12-31T23:59:58Z, 0101000001, 2027-01-01T00:00:01Z",
    "2026-12-24T10:00:00Z, 1224095958, 2026-12-24T09:59:58Z",
    "2028-03-01T00:00:00Z, 0229120000, 2028-02-29T12:00:00Z",
  })
  void closestYear_isTaken(Instant now, String field7, Instant expected) {
    assertThat(TransmissionTime.resolve(field7, now)).contains(expected);
  }

  @Test
  void format_isTheTimeInUtcWithoutTheYear() {
    assertThat(TransmissionTime.format(Instant.parse("2026-01-02T03:04:05.999Z")))
        .isEqualTo("0102030405");
  }

  @Test
  void leapDayWithNoLeapYearNear_hasNoResult() {
    Instant now = Instant.parse("2026-03-01T00:00:00Z");

    assertThat(TransmissionTime.resolve("0229120000", now)).isEmpty();
  }

  @Test
  void twoYearsEquallyClose_givesTheEarlier() {
    // 2026 has 365 days, so its middle is 182.5 days from both ends.
    Instant now = Instant.parse("2026-07-02T12:00:00Z");

    assertThat(TransmissionTime.resolve("0101000000", now))
        .contains(Instant.parse("2026-01-01T00:00:00Z"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "1331000000", "0230000000", "1224240000", "122409595", "12240959580"})
  void whatIsNoDate_hasNoResult(String field7) {
    assertThat(TransmissionTime.resolve(field7, Instant.parse("2026-12-24T10:00:00Z"))).isEmpty();
  }

  @Test
  void copyUpToADayLater_givesTheSameInstant() {
    RandomGenerator random = new SplittableRandom(SEED);
    // Two years, so that a leap day is among them.
    Instant start = Instant.parse("2027-06-01T00:00:00Z");

    for (int run = 0; run < 10_000; run++) {
      Instant sent = start.plusSeconds(random.nextLong(Duration.ofDays(730).toSeconds()));
      Instant copyArrives = sent.plusMillis(random.nextLong(Duration.ofDays(1).toMillis() + 1));

      assertThat(TransmissionTime.resolve(FIELD_7.format(sent), copyArrives))
          .as("fuzz.seed=%d run=%d", SEED, run)
          .contains(sent.truncatedTo(ChronoUnit.SECONDS));
    }
  }
}
