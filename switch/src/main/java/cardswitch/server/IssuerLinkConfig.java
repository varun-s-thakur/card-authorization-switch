package cardswitch.server;

import static cardswitch.server.ConnectionLimits.requireDuration;
import static cardswitch.server.ConnectionLimits.requirePositive;

import java.time.Duration;
import java.util.Objects;

/**
 * The limits of the issuer links, the same for each. The defaults are those of docs/design.md
 * section 19.
 *
 * @param connectTimeout how long one connect may take
 * @param reconnectPause the wait after a connection ended or could not be made
 * @param echoAfter how long a link may send nothing before it sends an echo
 * @param answerTimeout how long an issuer has for an answer, from the send
 * @param maxInFlight requests that may wait for one issuer; above this there is no place. One
 *     reversal advice may wait beside them
 * @param adviceLease the time between two attempts of one reversal advice. An attempt has to be
 *     over by then, or the advice could be on its way twice
 * @param adviceIdlePause how long the sender of the advices waits when there is nothing it can send
 * @param connectionLimits the limits of each connection. Its queue holds more frames than there are
 *     places, so that a burst can't close a healthy link
 */
record IssuerLinkConfig(
    Duration connectTimeout,
    Duration reconnectPause,
    Duration echoAfter,
    Duration answerTimeout,
    int maxInFlight,
    Duration adviceLease,
    Duration adviceIdlePause,
    ConnectionLimits connectionLimits) {

  private static final int OUTBOUND_QUEUE_FRAMES = 320;

  IssuerLinkConfig {
    Objects.requireNonNull(connectionLimits, "connectionLimits");
    requireDuration(connectTimeout, "connectTimeout");
    requireDuration(reconnectPause, "reconnectPause");
    requireDuration(echoAfter, "echoAfter");
    requireDuration(answerTimeout, "answerTimeout");
    requirePositive(maxInFlight, "maxInFlight");
    requireDuration(adviceLease, "adviceLease");
    requireDuration(adviceIdlePause, "adviceIdlePause");
    if (adviceLease.compareTo(answerTimeout) <= 0) {
      throw new IllegalArgumentException("adviceLease must be longer than answerTimeout");
    }
    // The last frame is for an echo.
    if (connectionLimits.outboundQueueFrames() <= maxInFlight + InFlight.ADVICE_PLACES) {
      throw new IllegalArgumentException(
          "outboundQueueFrames must be above maxInFlight and the place for an advice");
    }
  }

  static IssuerLinkConfig defaults() {
    return builder().build();
  }

  static Builder builder() {
    return new Builder();
  }

  /** The defaults of a connection to an issuer. */
  static ConnectionLimits.Builder connectionDefaults() {
    return ConnectionLimits.builder().outboundQueueFrames(OUTBOUND_QUEUE_FRAMES);
  }

  /** Starts from the defaults. */
  static final class Builder {

    private Duration connectTimeout = Duration.ofSeconds(3);
    private Duration reconnectPause = Duration.ofSeconds(1);
    private Duration echoAfter = Duration.ofSeconds(30);
    private Duration answerTimeout = Duration.ofSeconds(10);
    private int maxInFlight = 256;
    private Duration adviceLease = Duration.ofSeconds(30);
    private Duration adviceIdlePause = Duration.ofSeconds(1);
    private ConnectionLimits connectionLimits = connectionDefaults().build();

    private Builder() {}

    Builder connectTimeout(Duration value) {
      this.connectTimeout = value;
      return this;
    }

    Builder reconnectPause(Duration value) {
      this.reconnectPause = value;
      return this;
    }

    Builder echoAfter(Duration value) {
      this.echoAfter = value;
      return this;
    }

    Builder answerTimeout(Duration value) {
      this.answerTimeout = value;
      return this;
    }

    Builder maxInFlight(int value) {
      this.maxInFlight = value;
      return this;
    }

    Builder adviceLease(Duration value) {
      this.adviceLease = value;
      return this;
    }

    Builder adviceIdlePause(Duration value) {
      this.adviceIdlePause = value;
      return this;
    }

    Builder connectionLimits(ConnectionLimits value) {
      this.connectionLimits = value;
      return this;
    }

    IssuerLinkConfig build() {
      return new IssuerLinkConfig(
          connectTimeout,
          reconnectPause,
          echoAfter,
          answerTimeout,
          maxInFlight,
          adviceLease,
          adviceIdlePause,
          connectionLimits);
    }
  }
}
