package cardswitch.iso.frame;

import java.time.Duration;
import java.util.Objects;

/**
 * The limits of one frame.
 *
 * @param minLength the shortest message, without the length prefix
 * @param maxLength the longest message, checked before anything is allocated for it
 * @param frameTimeout how long a whole frame may take, from its first byte
 */
public record FrameLimits(int minLength, int maxLength, Duration frameTimeout) {

  /** docs/design.md sections 11 and 19. */
  public static final FrameLimits DEFAULT = new FrameLimits(12, 512, Duration.ofSeconds(5));

  private static final int LARGEST_PREFIX = 0xFFFF;

  public FrameLimits {
    Objects.requireNonNull(frameTimeout, "frameTimeout");
    if (minLength < 1 || maxLength < minLength || maxLength > LARGEST_PREFIX) {
      throw new IllegalArgumentException(
          "frame lengths must satisfy 1 <= min <= max <= " + LARGEST_PREFIX);
    }
    if (!frameTimeout.isPositive()) {
      throw new IllegalArgumentException("the frame timeout must be positive");
    }
  }

  boolean allows(int length) {
    return length >= minLength && length <= maxLength;
  }
}
