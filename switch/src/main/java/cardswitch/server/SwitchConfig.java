package cardswitch.server;

import static cardswitch.server.ConnectionLimits.requireDuration;
import static cardswitch.server.ConnectionLimits.requirePositive;

import cardswitch.iso.frame.FrameLimits;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * Where the switch listens, the limits of its acquirer port and those of its sweep, and where its
 * metrics are served. The defaults are those of docs/design.md section 19.
 *
 * @param address what to listen on; the loopback address by default, as there is no authentication
 * @param port 0 picks a free one
 * @param maxConnections above this, a connection is accepted and closed at once
 * @param acceptRetryPause the wait after a failed {@code accept}
 * @param connectionLimits the limits of each connection
 * @param sweepLimits how the unfinished rows of the journal are looked for
 * @param metrics where the metrics are served
 */
public record SwitchConfig(
    InetAddress address,
    int port,
    int maxConnections,
    Duration acceptRetryPause,
    ConnectionLimits connectionLimits,
    JournalSweep.Limits sweepLimits,
    MetricsConfig metrics) {

  public static final int DEFAULT_PORT = 8583;

  private static final int LARGEST_PORT = 0xFFFF;

  public SwitchConfig {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(connectionLimits, "connectionLimits");
    Objects.requireNonNull(sweepLimits, "sweepLimits");
    Objects.requireNonNull(metrics, "metrics");
    if (port < 0 || port > LARGEST_PORT) {
      throw new IllegalArgumentException("port must be 0 to " + LARGEST_PORT);
    }
    requirePositive(maxConnections, "maxConnections");
    requireDuration(acceptRetryPause, "acceptRetryPause");
  }

  public static SwitchConfig defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Starts from the defaults. */
  public static final class Builder {

    private InetAddress address = InetAddress.getLoopbackAddress();
    private int port = DEFAULT_PORT;
    private int maxConnections = 64;
    private Duration acceptRetryPause = Duration.ofMillis(100);
    private final ConnectionLimits.Builder connectionLimits = ConnectionLimits.builder();
    private JournalSweep.Limits sweepLimits = JournalSweep.Limits.DEFAULTS;
    private InetAddress metricsAddress = InetAddress.getLoopbackAddress();
    private int metricsPort = MetricsConfig.DEFAULT_PORT;
    private Duration queueReadPause = MetricsConfig.DEFAULT_QUEUE_READ_PAUSE;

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
      connectionLimits.outboundQueueFrames(value);
      return this;
    }

    public Builder idleTimeout(Duration value) {
      connectionLimits.idleTimeout(value);
      return this;
    }

    public Builder writeTimeout(Duration value) {
      connectionLimits.writeTimeout(value);
      return this;
    }

    public Builder queuePoll(Duration value) {
      connectionLimits.queuePoll(value);
      return this;
    }

    public Builder drainTimeout(Duration value) {
      connectionLimits.drainTimeout(value);
      return this;
    }

    public Builder acceptRetryPause(Duration value) {
      this.acceptRetryPause = value;
      return this;
    }

    public Builder maxFaultsInARow(int value) {
      connectionLimits.maxFaultsInARow(value);
      return this;
    }

    public Builder maxInHand(int value) {
      connectionLimits.maxInHand(value);
      return this;
    }

    public Builder inHandWait(Duration value) {
      connectionLimits.inHandWait(value);
      return this;
    }

    public Builder frameLimits(FrameLimits value) {
      connectionLimits.frameLimits(value);
      return this;
    }

    Builder sweepLimits(JournalSweep.Limits value) {
      this.sweepLimits = value;
      return this;
    }

    public Builder metricsAddress(InetAddress value) {
      this.metricsAddress = value;
      return this;
    }

    public Builder metricsPort(int value) {
      this.metricsPort = value;
      return this;
    }

    Builder queueReadPause(Duration value) {
      this.queueReadPause = value;
      return this;
    }

    public SwitchConfig build() {
      return new SwitchConfig(
          address,
          port,
          maxConnections,
          acceptRetryPause,
          connectionLimits.build(),
          sweepLimits,
          new MetricsConfig(metricsAddress, metricsPort, queueReadPause));
    }
  }
}
