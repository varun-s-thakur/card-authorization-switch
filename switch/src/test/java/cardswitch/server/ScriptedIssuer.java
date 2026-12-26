package cardswitch.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

/**
 * An issuer that does only what a test tells it: a plain server socket. The test accepts the link's
 * connection and then decides for each message whether to answer, wait, answer wrongly or hang up.
 * It shares no code with {@code issuer-sim}.
 */
final class ScriptedIssuer implements AutoCloseable {

  private static final Duration WAIT = Duration.ofSeconds(10);

  private final ServerSocket server;

  ScriptedIssuer() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    server.setSoTimeout(Math.toIntExact(WAIT.toMillis()));
  }

  IssuerAddress address(String id) {
    return new IssuerAddress(
        id, InetAddress.getLoopbackAddress().getHostAddress(), server.getLocalPort());
  }

  /**
   * Fixes the receive buffer of the connections made from now on. Without it the system may make
   * room for more, long after the link seemed to be stuck.
   */
  void receiveBuffer(int bytes) throws IOException {
    server.setReceiveBufferSize(bytes);
  }

  /** The next connection the link makes. Fails after ten seconds without one. */
  Peer accept() throws IOException {
    return new Peer(server.accept());
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
