package cardswitch.server;

import cardswitch.iso.frame.FrameLimits;
import java.time.Duration;
import java.util.Objects;

/**
 * The limits of one connection, to an acquirer or to an issuer. The defaults are those of the
 * acquirer port in docs/design.md section 19.
 *
 * @param outboundQueueFrames frames waiting for the writer; one more closes the connection
 * @param idleTimeout how long a connection may wait for the first byte of a frame
 * @param writeTimeout how long one write may take
 * @param queuePoll the longest the writer waits before it looks whether the connection is closing
 * @param drainTimeout how long an orderly close may take, also at shutdown
 * @param maxFaultsInARow this many faulty messages in a row close the connection
 * @param frameLimits message lengths and the time a whole frame may take
 */
public record ConnectionLimits(
    int outboundQueueFrames,
    Duration idleTimeout,
    Duration writeTimeout,
    Duration queuePoll,
    Duration drainTimeout,
    int maxFaultsInARow,
    FrameLimits frameLimits) {

  private static final Duration SHORTEST = Duration.ofMillis(1);
  private static final Duration LONGEST = Duration.ofDays(1);

  public ConnectionLimits {
    Objects.requireNonNull(frameLimits, "frameLimits");
    requirePositive(outboundQueueFrames, "outboundQueueFrames");
    requirePositive(maxFaultsInARow, "maxFaultsInARow");
    requireDuration(idleTimeout, "idleTimeout");
    requireDuration(writeTimeout, "writeTimeout");
    requireDuration(queuePoll, "queuePoll");
    requireDuration(drainTimeout, "drainTimeout");
  }

  public static Builder builder() {
    return new Builder();
  }

  static void requirePositive(int value, String name) {
    if (value < 1) {
      throw new IllegalArgumentException(name + " must be at least 1");
    }
  }

  static void requireDuration(Duration value, String name) {
    Objects.requireNonNull(value, name);
    // Below a millisecond a socket timeout would round to 0, which means "wait for ever".
    if (value.compareTo(SHORTEST) < 0 || value.compareTo(LONGEST) > 0) {
      throw new IllegalArgumentException(name + " must be from 1 ms to 1 day");
    }
  }

  /** Starts from the defaults. */
  public static final class Builder {

    private int outboundQueueFrames = 64;
    private Duration idleTimeout = Duration.ofMinutes(2);
    private Duration writeTimeout = Duration.ofSeconds(5);
    private Duration queuePoll = Duration.ofSeconds(1);
    private Duration drainTimeout = Duration.ofSeconds(5);
    private int maxFaultsInARow = 10;
    private FrameLimits frameLimits = FrameLimits.DEFAULT;

    private Builder() {}

    public Builder outboundQueueFrames(int value) {
      this.outboundQueueFrames = value;
      return this;
    }

    public Builder idleTimeout(Duration value) {
      this.idleTimeout = value;
      return this;
    }

    public Builder writeTimeout(Duration value) {
      this.writeTimeout = value;
      return this;
    }

    public Builder queuePoll(Duration value) {
      this.queuePoll = value;
      return this;
    }

    public Builder drainTimeout(Duration value) {
      this.drainTimeout = value;
      return this;
    }

    public Builder maxFaultsInARow(int value) {
      this.maxFaultsInARow = value;
      return this;
    }

    public Builder frameLimits(FrameLimits value) {
      this.frameLimits = value;
      return this;
    }

    public ConnectionLimits build() {
      return new ConnectionLimits(
          outboundQueueFrames,
          idleTimeout,
          writeTimeout,
          queuePoll,
          drainTimeout,
          maxFaultsInARow,
          frameLimits);
    }
  }
}
