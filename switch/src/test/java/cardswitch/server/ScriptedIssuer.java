package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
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

  /**
   * The next connection the link makes, with its first echo answered. The switch takes the issuer
   * for up as soon as it has read that answer, which can be a moment later.
   */
  Peer acceptUp() throws IOException {
    Peer peer = accept();
    IsoMessage echo = peer.receive().orElseThrow();
    assertThat(echo.mti()).as("the first message").isEqualTo(Mti.NETWORK_REQUEST);
    peer.send(answerTo(echo));
    return peer;
  }

  /**
   * The next connection the link makes, for a test that decides about the first echo itself. Fails
   * after ten seconds without one.
   */
  Peer accept() throws IOException {
    return new Peer(server.accept());
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
