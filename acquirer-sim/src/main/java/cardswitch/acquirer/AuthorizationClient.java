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
  private final StanCounter stans = new StanCounter();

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
   * @return true if every request was matched by an answer, whatever its code
   */
  boolean run(List<Pan> cards, int count, long amount, Duration answerTimeout) {
    int answered = 0;
    int approved = 0;
    for (int i = 0; i < count; i++) {
      String stan = stans.next();
      IsoMessage request = request(cards.get(i % cards.size()), amount, stan, clock.instant());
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

  /** A purchase as this simulator sends it. The retrieval reference is made from the STAN. */
  static IsoMessage request(Pan card, long amount, String stan, Instant now) {
    return IsoMessage.builder(Mti.AUTHORIZATION_REQUEST)
        .pan(card)
        .set(Field.PROCESSING_CODE, PURCHASE)
        .amount(amount)
        .set(Field.TRANSMISSION_DATE_TIME, FIELD_7.format(now))
        .set(Field.STAN, stan)
        .set(Field.LOCAL_TIME, FIELD_12.format(now))
        .set(Field.LOCAL_DATE, FIELD_13.format(now))
        .set(Field.ACQUIRER_ID, ACQUIRER_ID)
        .set(Field.RETRIEVAL_REFERENCE, "SIM000" + stan)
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
