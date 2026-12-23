package cardswitch.iso.frame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FrameWriterTest {

  private final Recording out = new Recording();
  private final FrameWriter writer = new FrameWriter(out, FrameLimits.DEFAULT);

  @ParameterizedTest
  @CsvSource({"12, 0, 12", "260, 1, 4", "512, 2, 0"})
  void lengthAndMessage_goOutInOneWrite(int length, int high, int low) throws IOException {
    byte[] message = new byte[length];
    Arrays.fill(message, (byte) 'x');

    writer.write(message);

    assertThat(out.writes).hasSize(1);
    byte[] frame = out.writes.getFirst();
    assertThat(frame).hasSize(length + 2).startsWith(high, low);
    assertThat(Arrays.copyOfRange(frame, 2, frame.length)).isEqualTo(message);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 11, 513})
  void messageOutsideTheLimits_isRefusedAndNothingIsWritten(int length) {
    assertThatThrownBy(() -> writer.write(new byte[length]))
        .isInstanceOfSatisfying(
            FrameException.BadLength.class, e -> assertThat(e.length()).isEqualTo(length));
    assertThat(out.writes).isEmpty();
  }

  @Test
  void limitsThatCannotWork_areRefused() {
    assertThatThrownBy(() -> new FrameLimits(12, 65_536, FrameLimits.DEFAULT.frameTimeout()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FrameLimits(20, 12, FrameLimits.DEFAULT.frameTimeout()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** Keeps the bytes of each write call apart. */
  private static final class Recording extends OutputStream {

    final List<byte[]> writes = new ArrayList<>();

    @Override
    public void write(int b) {
      writes.add(new byte[] {(byte) b});
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
      writes.add(Arrays.copyOfRange(bytes, offset, offset + length));
    }
  }
}
