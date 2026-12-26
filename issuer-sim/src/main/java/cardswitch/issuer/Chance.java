package cardswitch.issuer;

import java.util.Random;

/**
 * The random choices of the simulator. Each depends only on the seed, the retrieval reference
 * number and what is being chosen, never on the order in which requests arrive, so a run can be
 * repeated.
 */
final class Chance {

  /** What is being chosen. Each has its own constant, so that the choices are unrelated. */
  enum Choice {
    DECLINE(0x2545F4914F6CDD1DL),
    SLOW(0x9E3779B97F4A7C15L),
    AUTHORIZATION_CODE(0xD6E8FEB86659FD93L),
    /** Whether the answer to an authorization is lost. */
    LOSE_AUTHORIZATION(0xA0761D6478BD642FL),
    /** Whether the answer to the first advice, an {@code 0420}, is lost. */
    LOSE_ADVICE(0xE7037ED1A0B428DBL);

    private final long salt;

    Choice(long salt) {
      this.salt = salt;
    }
  }

  private Chance() {}

  /** A generator for one choice about one request. */
  static Random of(long seed, String rrn, Choice choice) {
    long value = seed;
    for (int i = 0; i < rrn.length(); i++) {
      value = mix(value * 31 + rrn.charAt(i));
    }
    return new Random(mix(value ^ choice.salt));
  }

  /** True for about {@code percent} of 100 retrieval reference numbers. */
  static boolean picks(long seed, String rrn, Choice choice, int percent) {
    return of(seed, rrn, choice).nextInt(100) < percent;
  }

  /**
   * Spreads nearby values over the whole range. Without it, {@link Random} seeded with neighbouring
   * numbers gives related first results.
   */
  private static long mix(long value) {
    long mixed = (value ^ (value >>> 30)) * 0xBF58476D1CE4E5B9L;
    mixed = (mixed ^ (mixed >>> 27)) * 0x94D049BB133111EBL;
    return mixed ^ (mixed >>> 31);
  }
}
