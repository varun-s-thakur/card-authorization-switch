package cardswitch.iso;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/** The decoder gives a result for anything. Repeat a failing run with {@code -Dfuzz.seed=<n>}. */
class DecoderFuzzTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_223L);
  private static final int RUNS = 10_000;

  @Test
  void changedValidMessages_alwaysGetAResult() {
    RandomGenerator random = new SplittableRandom(SEED);
    List<byte[]> samples =
        Arrays.stream(Mti.values()).map(mti -> IsoCodec.encode(SampleMessages.of(mti))).toList();

    for (int run = 0; run < RUNS; run++) {
      byte[] input = samples.get(random.nextInt(samples.size()));
      for (int changes = 1 + random.nextInt(4); changes > 0; changes--) {
        input = change(input, random);
      }
      check(input, run);
    }
  }

  @Test
  void randomBytes_alwaysGetAResult() {
    RandomGenerator random = new SplittableRandom(SEED);

    for (int run = 0; run < RUNS; run++) {
      byte[] input = new byte[random.nextInt(601)];
      random.nextBytes(input);
      check(input, run);
    }
  }

  // Random bytes rarely get past the MTI. These have a good one and a bitmap of
  // known fields, so
  // they reach the field reader.
  @Test
  void randomFieldsBehindAGoodHeader_alwaysGetAResult() {
    RandomGenerator random = new SplittableRandom(SEED);
    Mti[] types = Mti.values();
    Field[] fields = Field.values();

    for (int run = 0; run < RUNS; run++) {
      Set<Integer> bits = new TreeSet<>();
      for (int count = random.nextInt(6); count > 0; count--) {
        bits.add(fields[random.nextInt(fields.length)].number());
      }
      ByteArrayOutputStream input = new ByteArrayOutputStream();
      input.writeBytes(types[random.nextInt(types.length)].code().getBytes(US_ASCII));
      input.writeBytes(Bitmap.write(bits));
      for (int length = random.nextInt(120); length > 0; length--) {
        // Mostly digits, so that length prefixes and numeric fields are often good.
        input.write(random.nextInt(10) == 0 ? random.nextInt(256) : '0' + random.nextInt(10));
      }
      check(input.toByteArray(), run);
    }
  }

  private static byte[] change(byte[] input, RandomGenerator random) {
    int kind = random.nextInt(5);
    if (kind == 0) {
      return Arrays.copyOf(input, random.nextInt(input.length + 1));
    }
    if (kind == 1 || input.length == 0) {
      byte[] longer = Arrays.copyOf(input, input.length + 1 + random.nextInt(20));
      for (int i = input.length; i < longer.length; i++) {
        longer[i] = (byte) random.nextInt(256);
      }
      return longer;
    }
    byte[] changed = input.clone();
    int at = random.nextInt(changed.length);
    if (kind == 2) {
      changed[at] = (byte) random.nextInt(256);
    } else if (kind == 3) {
      changed[at] ^= (byte) (1 << random.nextInt(8));
    } else {
      // Another digit: the message often still splits, which reaches the later
      // checks.
      changed[at] = (byte) ('0' + random.nextInt(10));
    }
    return changed;
  }

  // Neither the input nor the result is put into a failure message: both may hold
  // a card number.
  private static void check(byte[] input, int run) {
    String context = "fuzz.seed=" + SEED + " run=" + run;
    try {
      checkResult(input, IsoCodec.decode(input), context);
    } catch (RuntimeException | StackOverflowError e) {
      throw new AssertionError("the codec threw, " + context, e);
    }
  }

  private static void checkResult(byte[] input, DecodeResult result, String context) {
    switch (result) {
      case DecodeResult.Valid(IsoMessage message) -> {
        assertThat(Arrays.equals(IsoCodec.encode(message), input))
            .as("encoding gives the input back, %s", context)
            .isTrue();
        assertMasked(message, context);
      }
      case DecodeResult.Invalid invalid -> {
        assertThat(invalid.violations().isEmpty()).as("has violations, %s", context).isFalse();
        assertMasked(invalid.validFields(), context);
      }
      case DecodeResult.Unreadable unreadable ->
          assertThat(unreadable.offset())
              .as("offset inside the message, %s", context)
              .isBetween(0, input.length);
    }
  }

  private static void assertMasked(IsoMessage message, String context) {
    message
        .pan()
        .ifPresent(pan ->
            assertThat(message.toString().contains(pan.digits()))
                .as("full card number printed, %s", context)
                .isFalse());
  }
}
