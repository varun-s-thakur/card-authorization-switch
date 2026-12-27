package cardswitch.server;

import static cardswitch.server.ConnectionLimits.requireDuration;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * Where the metrics are served and how often the advice queue is read for them (docs/design.md
 * section 39).
 *
 * @param address what to listen on; the loopback address by default, as there is no authentication
 * @param port 0 picks a free one
 * @param queueReadPause the wait between two reads of the advice queue
 */
record MetricsConfig(InetAddress address, int port, Duration queueReadPause) {

  static final int DEFAULT_PORT = 9464;
  static final Duration DEFAULT_QUEUE_READ_PAUSE = Duration.ofSeconds(10);

  private static final int LARGEST_PORT = 0xFFFF;

  MetricsConfig {
    Objects.requireNonNull(address, "address");
    if (port < 0 || port > LARGEST_PORT) {
      throw new IllegalArgumentException("metrics port must be 0 to " + LARGEST_PORT);
    }
    requireDuration(queueReadPause, "queueReadPause");
  }
}
