package cardswitch.iso.frame;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Reads frames: a 2-byte unsigned big-endian length, then that many bytes. It never reads past the
 * frame it returns, and every read has a timeout taken from a deadline. For one thread at a time.
 */
public final class FrameReader {

  /** Where the bytes come from. */
  @FunctionalInterface
  public interface Input {

    /**
     * Waits at most {@code timeoutMillis}, which is at least 1, for bytes and reads up to {@code
     * length} of them.
     *
     * @return how many were read, at least 1, or -1 at the end of the stream
     * @throws SocketTimeoutException if none arrived in time
     */
    int read(byte[] buffer, int offset, int length, int timeoutMillis) throws IOException;
  }

  private static final int PREFIX_LENGTH = 2;
  private static final long NANOS_PER_MILLI = 1_000_000;

  private final Input input;
  private final FrameLimits limits;
  private final LongSupplier nanoTime;

  /**
   * @param nanoTime a clock that only moves forward, as {@link System#nanoTime()} does
   */
  public FrameReader(Input input, FrameLimits limits, LongSupplier nanoTime) {
    this.input = Objects.requireNonNull(input, "input");
    this.limits = Objects.requireNonNull(limits, "limits");
    this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
  }

  /** A reader of a socket, which uses the socket's read timeout for its deadlines. */
  public static FrameReader of(Socket socket, FrameLimits limits) throws IOException {
    InputStream stream = socket.getInputStream();
    Input input =
        (buffer, offset, length, timeoutMillis) -> {
          socket.setSoTimeout(timeoutMillis);
          return stream.read(buffer, offset, length);
        };
    return new FrameReader(input, limits, System::nanoTime);
  }

  /**
   * The next message, without its length prefix. Blocks for at most {@code firstByteWait} until the
   * frame starts, then for at most the frame timeout until it is complete.
   *
   * @return empty if the stream ended between two frames, which is a normal end
   * @throws FrameException if the length is out of bounds, the stream ends inside the frame or a
   *     deadline passes
   */
  public Optional<byte[]> next(Duration firstByteWait) throws IOException {
    byte[] prefix = new byte[PREFIX_LENGTH];
    int count =
        read(prefix, 0, PREFIX_LENGTH, nanoTime.getAsLong() + firstByteWait.toNanos(), false);
    if (count < 0) {
      return Optional.empty();
    }
    long deadline = nanoTime.getAsLong() + limits.frameTimeout().toNanos();
    fill(prefix, count, deadline);
    int length = (prefix[0] & 0xFF) << 8 | (prefix[1] & 0xFF);
    if (!limits.allows(length)) {
      throw new FrameException.BadLength(length, limits);
    }
    byte[] message = new byte[length];
    fill(message, 0, deadline);
    return Optional.of(message);
  }

  /** Reads until the buffer is full: a read may return less than asked. */
  private void fill(byte[] buffer, int from, long deadline) throws IOException {
    int filled = from;
    while (filled < buffer.length) {
      int count = read(buffer, filled, buffer.length - filled, deadline, true);
      if (count < 0) {
        throw new FrameException.Truncated();
      }
      filled += count;
    }
  }

  private int read(byte[] buffer, int offset, int length, long deadline, boolean insideFrame)
      throws IOException {
    long left = deadline - nanoTime.getAsLong();
    if (left <= 0) {
      throw new FrameException.Timeout(insideFrame);
    }
    // Rounded up: a socket timeout of 0 would mean "wait for ever".
    int millis = (int) Math.min(Integer.MAX_VALUE, Math.ceilDiv(left, NANOS_PER_MILLI));
    try {
      return input.read(buffer, offset, length, millis);
    } catch (SocketTimeoutException e) {
      FrameException.Timeout timeout = new FrameException.Timeout(insideFrame);
      timeout.initCause(e);
      throw timeout;
    }
  }
}
