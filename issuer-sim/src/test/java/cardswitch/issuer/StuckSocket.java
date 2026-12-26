package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;

/** The simulator's end of a connection to a test. Each write waits until it is let go. */
final class StuckSocket extends Socket {

  /** Open once a write has begun. */
  final CountDownLatch writing = new CountDownLatch(1);

  final CountDownLatch letGo = new CountDownLatch(1);

  private final boolean fails;

  /**
   * @param fails whether a write that is let go fails, or goes on
   */
  StuckSocket(int port, boolean fails) throws IOException {
    super(InetAddress.getLoopbackAddress(), port);
    this.fails = fails;
  }

  @Override
  public OutputStream getOutputStream() throws IOException {
    return new FilterOutputStream(super.getOutputStream()) {
      @Override
      public void write(byte[] bytes) throws IOException {
        writing.countDown();
        try {
          if (!letGo.await(30, SECONDS) || fails) {
            throw new IOException("the write fails");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted", e);
        }
        out.write(bytes);
      }
    };
  }
}
