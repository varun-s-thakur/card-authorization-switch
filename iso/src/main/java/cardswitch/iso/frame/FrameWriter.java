package cardswitch.iso.frame;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/** Writes frames. For one thread at a time, which is what keeps frames from mixing. */
public final class FrameWriter {

  private static final int PREFIX_LENGTH = 2;

  private final OutputStream out;
  private final FrameLimits limits;

  public FrameWriter(OutputStream out, FrameLimits limits) {
    this.out = Objects.requireNonNull(out, "out");
    this.limits = Objects.requireNonNull(limits, "limits");
  }

  /**
   * Sends the length prefix and the message in one {@code write} call. Blocks while the peer is not
   * taking data; a socket has no write timeout, so the caller has to bound that.
   *
   * @throws FrameException.BadLength if the message is outside the limits; nothing is written
   */
  public void write(byte[] message) throws IOException {
    if (!limits.allows(message.length)) {
      throw new FrameException.BadLength(message.length, limits);
    }
    byte[] frame = new byte[PREFIX_LENGTH + message.length];
    frame[0] = (byte) (message.length >>> 8);
    frame[1] = (byte) message.length;
    System.arraycopy(message, 0, frame, PREFIX_LENGTH, message.length);
    out.write(frame);
    out.flush();
  }
}
