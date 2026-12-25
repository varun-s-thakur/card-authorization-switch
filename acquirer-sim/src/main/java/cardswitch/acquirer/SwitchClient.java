package cardswitch.acquirer;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.EOFException;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.Optional;

/**
 * One connection to the switch: sends a request and waits for the answer that matches it. For one
 * thread, which reads and writes the socket in turn.
 *
 * <p>It has no write watchdog. Its commands stop at the first request without an answer, so they
 * never have more than one small frame outstanding, which the socket's send buffer always takes.
 * That assumes a peer that answers has read the request.
 */
final class SwitchClient implements AutoCloseable {

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

  private final Socket socket;
  private final FrameReader reader;
  private final FrameWriter writer;
  private final PrintStream out;

  private SwitchClient(Socket socket, PrintStream out) throws IOException {
    this.socket = socket;
    this.reader = FrameReader.of(socket, FrameLimits.DEFAULT);
    this.writer = new FrameWriter(socket.getOutputStream(), FrameLimits.DEFAULT);
    this.out = out;
  }

  /**
   * Connects, which takes at most {@link #CONNECT_TIMEOUT}. Looking up a host name comes before
   * that and has the time limit of the system's resolver.
   *
   * @param out where the progress lines go
   */
  static SwitchClient connect(String host, int port, PrintStream out) throws IOException {
    Socket socket = new Socket();
    boolean connected = false;
    try {
      socket.connect(
          new InetSocketAddress(host, port), Math.toIntExact(CONNECT_TIMEOUT.toMillis()));
      socket.setTcpNoDelay(true);
      SwitchClient client = new SwitchClient(socket, out);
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
   * Sends a request. Call {@link #receive} next.
   *
   * @return the time of sending, from {@link System#nanoTime()}
   */
  long send(IsoMessage request) throws IOException {
    writer.write(IsoCodec.encode(request));
    return System.nanoTime();
  }

  /**
   * Waits for the answer to a request: the message of the response type that echoes its fields.
   * Anything else is reported as {@code unmatched}, and the wait goes on.
   *
   * @param sent what {@link #send} returned, from which the timeout counts
   * @param timeout how long to wait for the answer, plus the rest of a frame started by then
   * @throws cardswitch.iso.frame.FrameException if the time is up or a frame is bad
   */
  IsoMessage receive(IsoMessage request, long sent, Duration timeout) throws IOException {
    long deadline = sent + timeout.toNanos();
    while (true) {
      // With no time left the reader throws the timeout without reading.
      byte[] body =
          reader
              .next(Duration.ofNanos(deadline - System.nanoTime()))
              .orElseThrow(EOFException::new);
      DecodeResult result = IsoCodec.decode(body);
      if (result instanceof DecodeResult.Valid(IsoMessage answer) && matches(request, answer)) {
        return answer;
      }
      out.println("recv " + describe(result) + " unmatched");
    }
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }

  /** Names single fields only: a message is never printed whole. */
  static String describe(IsoMessage message) {
    Optional<String> stan = message.get(Field.STAN);
    Optional<String> code = message.get(Field.RESPONSE_CODE);
    return message.mti().code()
        + stan.map(value -> " stan=" + value).orElse("")
        + code.map(value -> " rc=" + value).orElse("");
  }

  private static boolean matches(IsoMessage request, IsoMessage answer) {
    return request.mti().response().filter(answer.mti()::equals).isPresent()
        && answer.mti().echoedFields().stream()
            .allMatch(field -> answer.get(field).equals(request.get(field)));
  }

  private static String describe(DecodeResult result) {
    return switch (result) {
      case DecodeResult.Valid(IsoMessage message) -> describe(message);
      case DecodeResult.Invalid invalid -> describe(invalid.validFields()) + " invalid";
      case DecodeResult.Unreadable unreadable -> "unreadable fault=" + unreadable.fault();
    };
  }
}
