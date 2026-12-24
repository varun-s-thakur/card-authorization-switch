package cardswitch.iso.frame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(30)
class FrameReaderTest {

  private static final Duration IDLE = Duration.ofMinutes(2);
  private static final long MILLI = 1_000_000;
  private static final int SOCKET_WAIT_MILLIS = 10_000;

  @Test
  void oneFrame_isReturnedWithoutItsPrefix() throws IOException {
    FrameReader reader = reader(frame(20), Integer.MAX_VALUE);

    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).isEqualTo(message(20)));
    assertThat(reader.next(IDLE)).isEmpty();
  }

  @Test
  void twoFramesInOneSegment_areReturnedOneByOne() throws IOException {
    FrameReader reader = reader(join(frame(12), frame(30)), Integer.MAX_VALUE);

    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).isEqualTo(message(12)));
    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).isEqualTo(message(30)));
    assertThat(reader.next(IDLE)).isEmpty();
  }

  @Test
  void frameArrivingAByteAtATime_isAssembled() throws IOException {
    FrameReader reader = reader(join(frame(25), frame(14)), 1);

    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).isEqualTo(message(25)));
    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).isEqualTo(message(14)));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 11, 513})
  void lengthOutsideTheLimits_isRefused(int length) {
    FrameReader reader = reader(prefix(length), Integer.MAX_VALUE);

    assertThatThrownBy(() -> reader.next(IDLE))
        .isInstanceOfSatisfying(
            FrameException.BadLength.class, e -> assertThat(e.length()).isEqualTo(length));
  }

  @ParameterizedTest
  @ValueSource(ints = {12, 512})
  void lengthAtTheLimits_isAccepted(int length) throws IOException {
    FrameReader reader = reader(frame(length), Integer.MAX_VALUE);

    assertThat(reader.next(IDLE)).hasValueSatisfying(m -> assertThat(m).hasSize(length));
  }

  @Test
  void lengthWithTheTopBitSet_isTooLongAndNotNegative() {
    FrameReader reader = reader(new byte[] {(byte) 0x80, 0}, Integer.MAX_VALUE);

    assertThatThrownBy(() -> reader.next(IDLE))
        .isInstanceOfSatisfying(
            FrameException.BadLength.class, e -> assertThat(e.length()).isEqualTo(32_768));
  }

  @Test
  void endOfStreamAfterOneLengthByte_isATruncatedFrame() {
    FrameReader reader = reader(new byte[] {0}, Integer.MAX_VALUE);

    assertThatThrownBy(() -> reader.next(IDLE)).isInstanceOf(FrameException.Truncated.class);
  }

  @Test
  void endOfStreamInsideTheMessage_isATruncatedFrame() {
    byte[] whole = frame(20);
    FrameReader reader = reader(Arrays.copyOf(whole, whole.length - 1), Integer.MAX_VALUE);

    assertThatThrownBy(() -> reader.next(IDLE)).isInstanceOf(FrameException.Truncated.class);
  }

  @Test
  void peerThatSendsPartOfAFrameAndStops_timesOut() throws IOException {
    FrameLimits limits = new FrameLimits(12, 512, Duration.ofMillis(200));
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket peer = connect(server);
        Socket accepted = accept(server)) {
      peer.getOutputStream().write(Arrays.copyOf(frame(20), 7));
      FrameReader reader = FrameReader.of(accepted, limits);

      assertThatThrownBy(() -> reader.next(IDLE))
          .isInstanceOfSatisfying(
              FrameException.Timeout.class, e -> assertThat(e.insideFrame()).isTrue());
    }
  }

  @Test
  void peerThatSendsNothing_timesOutAsIdle() throws IOException {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket peer = connect(server);
        Socket accepted = accept(server)) {
      assertThat(peer.isConnected()).isTrue();
      FrameReader reader = FrameReader.of(accepted, FrameLimits.DEFAULT);

      assertThatThrownBy(() -> reader.next(Duration.ofMillis(100)))
          .isInstanceOfSatisfying(
              FrameException.Timeout.class, e -> assertThat(e.insideFrame()).isFalse());
    }
  }

  private static Socket connect(ServerSocket server) throws IOException {
    Socket socket = new Socket();
    socket.connect(server.getLocalSocketAddress(), SOCKET_WAIT_MILLIS);
    return socket;
  }

  private static Socket accept(ServerSocket server) throws IOException {
    server.setSoTimeout(SOCKET_WAIT_MILLIS);
    return server.accept();
  }

  @Test
  void lessThanAMillisecondLeft_setsTheTimeoutToOne() throws IOException {
    ControlledInput input = new ControlledInput(frame(20));
    // The frame deadline starts after the first read. The second read returns half
    // a millisecond
    // before it ends.
    input.afterEachRead(0, FrameLimits.DEFAULT.frameTimeout().toNanos() - MILLI / 2);
    FrameReader reader = new FrameReader(input, FrameLimits.DEFAULT, input.clock::get);

    assertThat(reader.next(IDLE)).isPresent();
    assertThat(input.timeouts).startsWith(120_000, 5_000, 1);
    assertThat(input.timeouts).doesNotContain(0);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -MILLI})
  void noTimeLeftInsideAFrame_timesOutWithoutReading(long left) {
    ControlledInput input = new ControlledInput(frame(20));
    input.afterEachRead(0, FrameLimits.DEFAULT.frameTimeout().toNanos() - left);
    FrameReader reader = new FrameReader(input, FrameLimits.DEFAULT, input.clock::get);

    assertThatThrownBy(() -> reader.next(IDLE))
        .isInstanceOfSatisfying(
            FrameException.Timeout.class, e -> assertThat(e.insideFrame()).isTrue());
    assertThat(input.timeouts).as("reads made").hasSize(2);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -MILLI})
  void noTimeToWaitForTheFirstByte_timesOutWithoutReading(long wait) {
    ControlledInput input = new ControlledInput(frame(20));
    FrameReader reader = new FrameReader(input, FrameLimits.DEFAULT, input.clock::get);

    assertThatThrownBy(() -> reader.next(Duration.ofNanos(wait)))
        .isInstanceOfSatisfying(
            FrameException.Timeout.class, e -> assertThat(e.insideFrame()).isFalse());
    assertThat(input.timeouts).as("reads made").isEmpty();
  }

  /** Gives one byte per read, records each timeout and moves a clock forward after a read. */
  private static final class ControlledInput implements FrameReader.Input {

    final AtomicLong clock = new AtomicLong(-5);
    final List<Integer> timeouts = new ArrayList<>();
    private final ByteArrayInputStream bytes;
    private long[] steps = {};

    ControlledInput(byte[] bytes) {
      this.bytes = new ByteArrayInputStream(bytes);
    }

    /** How far the clock moves after the first read, the second and so on. */
    void afterEachRead(long... nanos) {
      steps = nanos.clone();
    }

    @Override
    public int read(byte[] buffer, int offset, int length, int timeoutMillis) {
      timeouts.add(timeoutMillis);
      int read = bytes.read(buffer, offset, 1);
      if (timeouts.size() <= steps.length) {
        clock.addAndGet(steps[timeouts.size() - 1]);
      }
      return read;
    }
  }

  private static FrameReader reader(byte[] stream, int mostPerRead) {
    ByteArrayInputStream bytes = new ByteArrayInputStream(stream);
    return new FrameReader(
        (buffer, offset, length, timeout) ->
            bytes.read(buffer, offset, Math.min(length, mostPerRead)),
        FrameLimits.DEFAULT,
        System::nanoTime);
  }

  private static byte[] message(int length) {
    byte[] message = new byte[length];
    for (int i = 0; i < length; i++) {
      message[i] = (byte) i;
    }
    return message;
  }

  private static byte[] prefix(int length) {
    return new byte[] {(byte) (length >>> 8), (byte) length};
  }

  private static byte[] frame(int length) {
    return join(prefix(length), message(length));
  }

  private static byte[] join(byte[] first, byte[] second) {
    byte[] both = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, both, first.length, second.length);
    return both;
  }
}
