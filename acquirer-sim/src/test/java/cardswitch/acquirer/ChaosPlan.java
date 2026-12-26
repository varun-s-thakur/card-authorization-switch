package cardswitch.acquirer;

import cardswitch.iso.Pan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * What the acquirer does with one transaction of a chaos run. Everything here is drawn before the
 * run, from one seed; only the times at which things meet are left to the run itself.
 *
 * @param number counts from 0; the trace and reference numbers are made from it
 * @param pause between the request and the next step of the kinds that have one
 */
record ChaosPlan(int number, Kind kind, Pan card, long amount, Duration pause) {

  /** What happens to the request. */
  enum Kind {
    /** Sent once. */
    PLAIN,
    /** Sent again on the same connection. */
    COPY_ON_THE_SAME_CONNECTION,
    /** Sent again on another connection. */
    COPY_ON_ANOTHER_CONNECTION,
    /** The connection closes before the answer, then the request is sent again. */
    CLOSED_THEN_COPY,
    /** The connection closes before the answer, then the request is reversed. */
    CLOSED_THEN_REVERSED,
    /** Reversed after its answer, then sent again. */
    REVERSED_AFTER_THE_ANSWER,
    /** Reversed before it is sent. */
    REVERSED_BEFORE_IT_IS_SENT,
    /** Reversed on another connection while it waits for its answer, then sent again there. */
    REVERSED_WHILE_IT_WAITS
  }

  /** So that a run stays below what field 11 can count, with room for the reversals. */
  static final int MOST = 400_000;

  private static final int LARGEST_AMOUNT = 5_000;

  /** About twice the usual time of an answer, so that a step can come before and after it. */
  private static final int LONGEST_PAUSE_MILLIS = 100;

  /** The same seed, cards and count give the same plans. */
  static List<ChaosPlan> draw(long seed, List<Pan> cards, int count) {
    if (count < 1 || count > MOST) {
      throw new IllegalArgumentException("a run has 1 to " + MOST + " transactions");
    }
    Random random = new Random(seed);
    Kind[] kinds = Kind.values();
    List<ChaosPlan> plans = new ArrayList<>();
    for (int number = 0; number < count; number++) {
      plans.add(
          new ChaosPlan(
              number,
              kinds[random.nextInt(kinds.length)],
              cards.get(random.nextInt(cards.size())),
              1 + random.nextInt(LARGEST_AMOUNT),
              Duration.ofMillis(random.nextInt(LONGEST_PAUSE_MILLIS + 1))));
    }
    return plans;
  }

  /** Field 11 of the {@code 0100}, which no other message of the run has. */
  String stan() {
    return String.format(Locale.ROOT, "%06d", number + 1);
  }

  /** Field 11 of the {@code 0400}. */
  String reversalStan() {
    return String.format(Locale.ROOT, "%06d", MOST + number + 1);
  }

  /** Field 37, by which the issuers' decisions are found again. */
  String rrn() {
    return String.format(Locale.ROOT, "CHAOS%07d", number);
  }
}
