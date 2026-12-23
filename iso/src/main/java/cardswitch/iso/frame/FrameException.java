package cardswitch.iso.frame;

import java.io.IOException;

/**
 * A frame that can't be read or written. After one on a stream that was being read, the next
 * message boundary is unknown, so the connection has to close. No message holds a byte of the
 * frame.
 */
public abstract sealed class FrameException extends IOException {

  private static final long serialVersionUID = 1L;

  private FrameException(String message) {
    super(message);
  }

  /** The length is outside the limits. */
  public static final class BadLength extends FrameException {

    private static final long serialVersionUID = 1L;

    private final int length;

    BadLength(int length, FrameLimits limits) {
      super(
          "frame length "
              + length
              + " is outside "
              + limits.minLength()
              + " to "
              + limits.maxLength());
      this.length = length;
    }

    public int length() {
      return length;
    }
  }

  /** The stream ended inside a frame. */
  public static final class Truncated extends FrameException {

    private static final long serialVersionUID = 1L;

    Truncated() {
      super("the stream ended inside a frame");
    }
  }

  /** A deadline passed: the wait for a frame, or the time a whole frame may take. */
  public static final class Timeout extends FrameException {

    private static final long serialVersionUID = 1L;

    private final boolean insideFrame;

    Timeout(boolean insideFrame) {
      super(insideFrame ? "the frame was not complete in time" : "no frame arrived in time");
      this.insideFrame = insideFrame;
    }

    /** False if not one byte of the frame had arrived: the link was only idle. */
    public boolean insideFrame() {
      return insideFrame;
    }
  }
}
