package cardswitch.server;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** The other end of a connection, as a test drives it. Every wait has a timeout. */
final class Peer implements AutoCloseable {

  private static final Duration WAIT = Duration.ofSeconds(10);

  private final Socket socket;
  private final FrameReader reader;

  Peer(Socket socket) throws IOException {
    this.socket = socket;
    this.reader = FrameReader.of(socket, FrameLimits.DEFAULT);
  }

  static Peer connect(int port) throws IOException {
    return connect(port, 0);
  }

  /**
   * @param receiveBuffer bytes, or 0 for the system's default. It has to be set before connecting
   */
  static Peer connect(int port, int receiveBuffer) throws IOException {
    Socket socket = new Socket();
    if (receiveBuffer > 0) {
      socket.setReceiveBufferSize(receiveBuffer);
    }
    socket.connect(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), port),
        Math.toIntExact(WAIT.toMillis()));
    return new Peer(socket);
  }

  void send(byte[] bytes) throws IOException {
    // A socket write has no timeout of its own; closing the socket ends one that
    // hangs.
    CompletableFuture<Void> written = new CompletableFuture<>();
    var _ =
        written
            .orTimeout(WAIT.toMillis(), MILLISECONDS)
            .whenComplete((_, late) -> {
              if (late != null) {
                closeQuietly();
              }
            });
    try {
      socket.getOutputStream().write(bytes);
    } finally {
      written.complete(null);
    }
  }

  private void closeQuietly() {
    try {
      socket.close();
    } catch (IOException _) {
      // The write that hangs is what fails the test.
    }
  }

  void send(IsoMessage... messages) throws IOException {
    send(TestMessages.frames(List.of(messages)));
  }

  /** For a test that expects the switch to close while this is still sending. */
  void sendUntilClosed(List<IsoMessage> messages) {
    sendIfOpen(TestMessages.frames(messages));
  }

  void sendIfOpen(byte[] bytes) {
    try {
      send(bytes);
    } catch (IOException closedByTheSwitch) {
      // Expected: the test asserts on why the connection closed.
    }
  }

  /** Empty at the end of the stream. A reset fails the call. */
  Optional<IsoMessage> receive() throws IOException {
    return reader.next(WAIT).map(body -> ((DecodeResult.Valid) IsoCodec.decode(body)).message());
  }

  /** The STANs of the next {@code count} answers, in the order they arrive. */
  List<String> receiveStans(int count) throws IOException {
    List<String> stans = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      stans.add(TestMessages.stanOf(receive().orElseThrow()));
    }
    return stans;
  }

  /** Bytes that can be read without waiting. */
  int available() throws IOException {
    return socket.getInputStream().available();
  }

  /** Neither a byte nor the end of the stream. */
  void assertNothingArrivesFor(Duration wait) throws IOException {
    socket.setSoTimeout(Math.toIntExact(wait.toMillis()));
    assertThatThrownBy(() -> socket.getInputStream().read())
        .isInstanceOf(SocketTimeoutException.class);
  }

  /** Reads and drops what is left until the switch's end is gone, orderly or not. */
  void awaitEnd() throws IOException {
    socket.setSoTimeout(Math.toIntExact(WAIT.toMillis()));
    byte[] discarded = new byte[4096];
    try {
      int count;
      do {
        count = socket.getInputStream().read(discarded);
      } while (count >= 0);
    } catch (SocketException reset) {
      // A reset is also an end; a timeout is not, and is thrown.
    }
  }

  void shutdownOutput() throws IOException {
    socket.shutdownOutput();
  }

  /** Closes the connection in the middle of a test. */
  void hangUp() throws IOException {
    socket.close();
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
