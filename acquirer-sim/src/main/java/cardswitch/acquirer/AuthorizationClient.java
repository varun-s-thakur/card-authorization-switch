package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.frame.FrameException;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Sends authorizations for a set of cards one at a time and reports each answer (docs/design.md
 * section 29). A card number is printed masked only.
 */
final class AuthorizationClient {

  private static final String PURCHASE = "000000";
  private static final String ACQUIRER_ID = "123456";
  private static final String TERMINAL_ID = "SIM00001";
  private static final String MERCHANT_ID = "SIM MERCHANT";
  private static final String CURRENCY = "840";

  private static final DateTimeFormatter FIELD_7 = utc("MMddHHmmss");
  private static final DateTimeFormatter FIELD_12 = utc("HHmmss");
  private static final DateTimeFormatter FIELD_13 = utc("MMdd");

  private final SwitchClient connection;
  private final Clock clock;
  private final PrintStream out;

  /**
   * @param clock gives fields 7, 12 and 13
   * @param out where the progress lines go
   */
  AuthorizationClient(SwitchClient connection, Clock clock, PrintStream out) {
    this.connection = connection;
    this.clock = clock;
    this.out = out;
  }

  /**
   * Sends {@code count} purchases, taking the cards in turn, and prints a summary. A request
   * without an answer in time, or a broken connection, ends the run.
   *
   * <p>The retrieval references count from 1 in every run, because the issuer simulator makes its
   * random choices from them. The trace numbers don't: see {@link #firstStan}.
   *
   * @return true if every request was matched by an answer, whatever its code
   */
  boolean run(List<Pan> cards, int count, long amount, Duration answerTimeout) {
    int answered = 0;
    int approved = 0;
    StanCounter stans = new StanCounter(firstStan(clock.instant()));
    for (int i = 0; i < count; i++) {
      String stan = stans.next();
      String reference = String.format(Locale.ROOT, "SIM%09d", i + 1);
      IsoMessage request =
          request(cards.get(i % cards.size()), amount, stan, reference, clock.instant());
      try {
        if (exchange(request, answerTimeout) == ResponseCode.APPROVED) {
          approved++;
        }
        answered++;
      } catch (FrameException.Timeout e) {
        out.println("timeout stan=" + stan + " after " + answerTimeout.toMillis() + " ms");
        break;
      } catch (FrameException e) {
        out.println("bad frame stan=" + stan + ": " + e.getMessage());
        break;
      } catch (IOException e) {
        out.println("connection closed stan=" + stan);
        break;
      }
    }
    out.println(
        "authorize "
            + (answered == count ? "ok" : "failed")
            + ": "
            + answered
            + "/"
            + count
            + " answered, "
            + approved
            + " approved");
    return answered == count;
  }

  /**
   * The first trace number of a run, from the milliseconds of its start. The switch takes two
   * requests with one trace number in one second for copies, so runs must not all start at 1.
   *
   * <p>{@code authorize} takes longer than a millisecond for each request, so a run that starts
   * after another has ended also starts above the numbers that one used. {@code load} above 1,000
   * requests/s uses numbers faster than the milliseconds go by, so the next run can start among
   * them. That does harm only if both runs send in the same second.
   */
  static int firstStan(Instant start) {
    return (int) (start.toEpochMilli() % StanCounter.LAST) + 1;
  }

  /**
   * A purchase as this simulator sends it.
   *
   * @param reference field 37, 12 characters
   */
  static IsoMessage request(Pan card, long amount, String stan, String reference, Instant now) {
    return IsoMessage.builder(Mti.AUTHORIZATION_REQUEST)
        .pan(card)
        .set(Field.PROCESSING_CODE, PURCHASE)
        .amount(amount)
        .set(Field.TRANSMISSION_DATE_TIME, FIELD_7.format(now))
        .set(Field.STAN, stan)
        .set(Field.LOCAL_TIME, FIELD_12.format(now))
        .set(Field.LOCAL_DATE, FIELD_13.format(now))
        .set(Field.ACQUIRER_ID, ACQUIRER_ID)
        .set(Field.RETRIEVAL_REFERENCE, reference)
        .set(Field.TERMINAL_ID, TERMINAL_ID)
        .set(Field.MERCHANT_ID, MERCHANT_ID)
        .set(Field.CURRENCY, CURRENCY)
        .build();
  }

  private ResponseCode exchange(IsoMessage request, Duration answerTimeout) throws IOException {
    long sent = connection.send(request);
    out.println(
        "sent 0100 stan="
            + request.get(Field.STAN).orElseThrow()
            + " card="
            + request.pan().orElseThrow().masked()
            + " amount="
            + request.amount().orElseThrow());
    IsoMessage answer = connection.receive(request, sent, answerTimeout);
    out.println(
        "recv "
            + SwitchClient.describe(answer)
            + " matched ("
            + NANOSECONDS.toMillis(System.nanoTime() - sent)
            + " ms)");
    return answer.responseCode().orElseThrow();
  }

  private static DateTimeFormatter utc(String pattern) {
    return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withZone(ZoneOffset.UTC);
  }
}
