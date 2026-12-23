package cardswitch.server;

import cardswitch.iso.frame.FrameLimits;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * Where the switch listens and the limits of its acquirer port. The defaults are those of
 * docs/design.md section 19.
 *
 * @param address what to listen on; the loopback address by default, as there is no authentication
 * @param port 0 picks a free one
 * @param maxConnections above this, a connection is accepted and closed at once
 * @param outboundQueueFrames answers waiting for one connection; when full, the connection closes
 * @param idleTimeout how long a connection may wait for the first byte of a frame
 * @param writeTimeout how long one write may take
 * @param queuePoll the longest the writer waits before it looks whether the connection is closing
 * @param drainTimeout how long an orderly close may take, also at shutdown
 * @param acceptRetryPause the wait after a failed {@code accept}
 * @param maxFaultsInARow this many faulty messages in a row close the connection
 * @param frameLimits message lengths and the time a whole frame may take
 */
public record SwitchConfig(
    InetAddress address,
    int port,
    int maxConnections,
    int outboundQueueFrames,
    Duration idleTimeout,
    Duration writeTimeout,
    Duration queuePoll,
    Duration drainTimeout,
    Duration acceptRetryPause,
    int maxFaultsInARow,
    FrameLimits frameLimits) {

  public static final int DEFAULT_PORT = 8583;

  private static final int LARGEST_PORT = 0xFFFF;
  private static final Duration SHORTEST = Duration.ofMillis(1);
  private static final Duration LONGEST = Duration.ofDays(1);

  public SwitchConfig {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(frameLimits, "frameLimits");
    if (port < 0 || port > LARGEST_PORT) {
      throw new IllegalArgumentException("port must be 0 to " + LARGEST_PORT);
    }
    requirePositive(maxConnections, "maxConnections");
    requirePositive(outboundQueueFrames, "outboundQueueFrames");
    requirePositive(maxFaultsInARow, "maxFaultsInARow");
    requireDuration(idleTimeout, "idleTimeout");
    requireDuration(writeTimeout, "writeTimeout");
    requireDuration(queuePoll, "queuePoll");
    requireDuration(drainTimeout, "drainTimeout");
    requireDuration(acceptRetryPause, "acceptRetryPause");
  }

  public static SwitchConfig defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  private static void requirePositive(int value, String name) {
    if (value < 1) {
      throw new IllegalArgumentException(name + " must be at least 1");
    }
  }

  private static void requireDuration(Duration value, String name) {
    Objects.requireNonNull(value, name);
    // Below a millisecond a socket timeout would round to 0, which means "wait for
    // ever".
    if (value.compareTo(SHORTEST) < 0 || value.compareTo(LONGEST) > 0) {
      throw new IllegalArgumentException(name + " must be from 1 ms to 1 day");
    }
  }

  /** Starts from the defaults. */
  public static final class Builder {

    private InetAddress address = InetAddress.getLoopbackAddress();
    private int port = DEFAULT_PORT;
    private int maxConnections = 64;
    private int outboundQueueFrames = 64;
    private Duration idleTimeout = Duration.ofMinutes(2);
    private Duration writeTimeout = Duration.ofSeconds(5);
    private Duration queuePoll = Duration.ofSeconds(1);
    private Duration drainTimeout = Duration.ofSeconds(5);
    private Duration acceptRetryPause = Duration.ofMillis(100);
    private int maxFaultsInARow = 10;
    private FrameLimits frameLimits = FrameLimits.DEFAULT;

    private Builder() {}

    public Builder address(InetAddress value) {
      this.address = value;
      return this;
    }

    public Builder port(int value) {
      this.port = value;
      return this;
    }

    public Builder maxConnections(int value) {
      this.maxConnections = value;
      return this;
    }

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

    public Builder acceptRetryPause(Duration value) {
      this.acceptRetryPause = value;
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

    public SwitchConfig build() {
      return new SwitchConfig(
          address,
          port,
          maxConnections,
          outboundQueueFrames,
          idleTimeout,
          writeTimeout,
          queuePoll,
          drainTimeout,
          acceptRetryPause,
          maxFaultsInARow,
          frameLimits);
    }
  }
}
