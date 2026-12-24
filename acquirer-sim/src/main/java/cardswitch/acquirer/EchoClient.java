package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.frame.FrameException;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.EOFException;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Sends echo tests on one connection, one at a time, and reports each answer. For one thread: it
 * reads and writes the socket in turn (docs/design.md section 16).
 *
 * <p>It has no write watchdog. It stops at the first echo without an answer, so it never has more
 * than one small frame outstanding, which the socket's send buffer always takes. That assumes a
 * peer that answers has read the request.
 */
public final class EchoClient implements AutoCloseable {

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

  private static final String ECHO_TEST = "301";
  private static final DateTimeFormatter FIELD_7 =
      DateTimeFormatter.ofPattern("MMddHHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);
  private static final List<Field> ECHOED =
      List.of(Field.TRANSMISSION_DATE_TIME, Field.STAN, Field.NETWORK_MANAGEMENT_CODE);

  private final Socket socket;
  private final FrameReader reader;
  private final FrameWriter writer;
  private final Clock clock;
  private final PrintStream out;
  private final StanCounter stans = new StanCounter();

  private EchoClient(Socket socket, Clock clock, PrintStream out) throws IOException {
    this.socket = socket;
    this.reader = FrameReader.of(socket, FrameLimits.DEFAULT);
    this.writer = new FrameWriter(socket.getOutputStream(), FrameLimits.DEFAULT);
    this.clock = clock;
    this.out = out;
  }

  /**
   * Connects, which takes at most {@link #CONNECT_TIMEOUT}. Looking up a host name comes before
   * that and has the time limit of the system's resolver.
   *
   * @param clock gives field 7
   * @param out where the progress lines go
   */
  public static EchoClient connect(String host, int port, Clock clock, PrintStream out)
      throws IOException {
    Socket socket = new Socket();
    boolean connected = false;
    try {
      socket.connect(
          new InetSocketAddress(host, port), Math.toIntExact(CONNECT_TIMEOUT.toMillis()));
      socket.setTcpNoDelay(true);
      EchoClient client = new EchoClient(socket, clock, out);
      connected = true;
      out.println("connected " + host + ":" + port);
      return client;
    } finally {
      if (!connected) {
        socket.close();
      }
    }
  }

  /**
   * Sends {@code count} echoes and prints a summary. An echo without an answer in time, or a broken
   * connection, ends the run. Blocks for at most {@code answerTimeout} for each echo, and for the
   * rest of a frame that has started by then.
   *
   * @return true if every echo was matched by an answer with code 00
   */
  public boolean run(int count, Duration answerTimeout) {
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

  @Override
  public void close() throws IOException {
    socket.close();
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
    writer.write(IsoCodec.encode(request));
    long sent = System.nanoTime();
    out.println(
        "sent 0800 stan="
            + request.get(Field.STAN).orElseThrow()
            + " f7="
            + request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow()
            + " f70="
            + ECHO_TEST);
    long deadline = sent + answerTimeout.toNanos();
    while (true) {
      // With no time left the reader throws the timeout without reading.
      byte[] body =
          reader
              .next(Duration.ofNanos(deadline - System.nanoTime()))
              .orElseThrow(EOFException::new);
      DecodeResult result = IsoCodec.decode(body);
      if (result instanceof DecodeResult.Valid(IsoMessage answer) && matches(request, answer)) {
        ResponseCode code = answer.responseCode().orElseThrow();
        out.println(
            "recv "
                + describe(answer)
                + " matched ("
                + NANOSECONDS.toMillis(System.nanoTime() - sent)
                + " ms)");
        return code;
      }
      out.println("recv " + describe(result) + " unmatched");
    }
  }

  private static boolean matches(IsoMessage request, IsoMessage answer) {
    return answer.mti() == Mti.NETWORK_RESPONSE
        && ECHOED.stream().allMatch(field -> answer.get(field).equals(request.get(field)));
  }

  private static String describe(DecodeResult result) {
    return switch (result) {
      case DecodeResult.Valid(IsoMessage message) -> describe(message);
      case DecodeResult.Invalid invalid -> describe(invalid.validFields()) + " invalid";
      case DecodeResult.Unreadable unreadable -> "unreadable fault=" + unreadable.fault();
    };
  }

  /** Names single fields only: a message is never printed whole. */
  private static String describe(IsoMessage message) {
    Optional<String> stan = message.get(Field.STAN);
    Optional<String> code = message.get(Field.RESPONSE_CODE);
    return message.mti().code()
        + stan.map(value -> " stan=" + value).orElse("")
        + code.map(value -> " rc=" + value).orElse("");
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
