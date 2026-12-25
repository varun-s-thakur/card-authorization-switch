package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.frame.FrameException;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Sends echo tests one at a time and reports each answer (docs/design.md section 16). */
final class EchoClient {

  private static final String ECHO_TEST = "301";
  private static final DateTimeFormatter FIELD_7 =
      DateTimeFormatter.ofPattern("MMddHHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

  private final SwitchClient connection;
  private final Clock clock;
  private final PrintStream out;
  private final StanCounter stans = new StanCounter();

  /**
   * @param clock gives field 7
   * @param out where the progress lines go
   */
  EchoClient(SwitchClient connection, Clock clock, PrintStream out) {
    this.connection = connection;
    this.clock = clock;
    this.out = out;
  }

  /**
   * Sends {@code count} echoes and prints a summary. An echo without an answer in time, or a broken
   * connection, ends the run. Blocks for at most {@code answerTimeout} for each echo, and for the
   * rest of a frame that has started by then.
   *
   * @return true if every echo was matched by an answer with code 00
   */
  boolean run(int count, Duration answerTimeout) {
    int matched = 0;
    int approved = 0;
    for (int i = 0; i < count; i++) {
      IsoMessage request = request();
      String stan = request.get(Field.STAN).orElseThrow();
      try {
        ResponseCode code = exchange(request, answerTimeout);
        matched++;
        if (code == ResponseCode.APPROVED) {
          approved++;
        }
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
    summarise(count, matched, approved);
    return approved == count;
  }

  private IsoMessage request() {
    return IsoMessage.builder(Mti.NETWORK_REQUEST)
        .set(Field.TRANSMISSION_DATE_TIME, FIELD_7.format(clock.instant()))
        .set(Field.STAN, stans.next())
        .set(Field.NETWORK_MANAGEMENT_CODE, ECHO_TEST)
        .build();
  }

  /** Sends one echo and returns the code of the answer that matches it. */
  private ResponseCode exchange(IsoMessage request, Duration answerTimeout) throws IOException {
    long sent = connection.send(request);
    out.println(
        "sent 0800 stan="
            + request.get(Field.STAN).orElseThrow()
            + " f7="
            + request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow()
            + " f70="
            + ECHO_TEST);
    IsoMessage answer = connection.receive(request, sent, answerTimeout);
    out.println(
        "recv "
            + SwitchClient.describe(answer)
            + " matched ("
            + NANOSECONDS.toMillis(System.nanoTime() - sent)
            + " ms)");
    return answer.responseCode().orElseThrow();
  }

  private void summarise(int count, int matched, int approved) {
    String tally = matched + "/" + count + " matched";
    if (approved == count) {
      out.println("echo ok: " + tally);
    } else if (approved < matched) {
      out.println("echo failed: " + tally + ", " + approved + "/" + count + " approved");
    } else {
      out.println("echo failed: " + tally);
    }
  }
}
