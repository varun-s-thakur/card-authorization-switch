package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.SplittableRandom;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ReconnectPausesTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_226L);
  private static final Duration FIRST = Duration.ofSeconds(1);
  private static final Duration LONGEST = Duration.ofSeconds(8);
  private static final Duration STEADY = Duration.ofSeconds(30);

  private static Stream<Duration> seconds(long... values) {
    return LongStream.of(values).mapToObj(Duration::ofSeconds);
  }

  @Test
  void pauses_doubleUpToTheLongest() {
    ReconnectPauses pauses = new ReconnectPauses(FIRST, LONGEST, STEADY, () -> 0);

    assertThat(Stream.generate(pauses::next).limit(6))
        .containsExactlyElementsOf(seconds(1, 2, 4, 8, 8, 8).toList());
  }

  @Test
  void longestThatIsNoDoubleOfTheFirst_isNotPassed() {
    ReconnectPauses pauses = new ReconnectPauses(FIRST, Duration.ofSeconds(3), STEADY, () -> 0);

    assertThat(Stream.generate(pauses::next).limit(4))
        .containsExactlyElementsOf(seconds(1, 2, 3, 3).toList());
  }

  @Test
  void anIssuerThatWasUpForLongEnough_startsAgainWithTheFirst() {
    ReconnectPauses pauses = new ReconnectPauses(FIRST, LONGEST, STEADY, () -> 0);
    assertThat(Stream.generate(pauses::next).limit(3))
        .containsExactlyElementsOf(seconds(1, 2, 4).toList());

    pauses.wasUpFor(STEADY.minusNanos(1));
    assertThat(pauses.next()).as("not up for long enough").isEqualTo(Duration.ofSeconds(8));
    pauses.wasUpFor(STEADY);

    assertThat(Stream.generate(pauses::next).limit(2))
        .containsExactlyElementsOf(seconds(1, 2).toList());
  }

  /** Never shorter: the first pause is what keeps a reversal behind its purchase. */
  @Test
  void randomPart_addsUpToAQuarterAndTakesNothingAway() {
    SplittableRandom random = new SplittableRandom(SEED);
    ReconnectPauses pauses = new ReconnectPauses(FIRST, FIRST, STEADY, random::nextDouble);

    assertThat(Stream.generate(pauses::next).limit(1000))
        .as("fuzz.seed=%d", SEED)
        .allSatisfy(pause -> assertThat(pause).isBetween(FIRST, FIRST.plusMillis(250)))
        .anySatisfy(pause -> assertThat(pause).isLessThan(FIRST.plusMillis(25)))
        .anySatisfy(pause -> assertThat(pause).isGreaterThan(FIRST.plusMillis(225)));
  }
}
