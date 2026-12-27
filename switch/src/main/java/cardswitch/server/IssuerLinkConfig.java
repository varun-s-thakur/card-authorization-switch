package cardswitch.server;

import static cardswitch.server.ConnectionLimits.requireDuration;
import static cardswitch.server.ConnectionLimits.requirePositive;

import cardswitch.server.journal.SafStore;
import java.time.Duration;
import java.util.Objects;

/**
 * The limits of the issuer links, the same for each. The defaults are those of docs/design.md
 * section 19.
 *
 * @param connectTimeout how long one connect may take
 * @param reconnectPause the wait after a connection ended or could not be made. It doubles each
 *     time, and a random part of up to a quarter comes on top. The first one also keeps two
 *     connections apart, so that a reversal can't overtake its purchase
 * @param longestReconnectPause where the doubling stops
 * @param steadyAfter an issuer that was up for this long starts again with the first pause
 * @param echoAfter how long nothing may be heard from an issuer before it gets an echo
 * @param echoWait how long the link then waits to hear something. After {@link #MOST_MISSED_ECHOES}
 *     such waits in a row it closes
 * @param answerTimeout how long an issuer has for an answer, from the send
 * @param maxInFlight requests that may wait for one issuer; above this there is no place. One
 *     reversal advice may wait beside them
 * @param adviceLease the shortest time between two attempts of one reversal advice, which doubles
 *     with each. An attempt has to be over by then, or the advice could be on its way twice
 * @param longestAdvicePause where that doubling stops. A random part of up to a quarter comes on
 *     top
 * @param mostRefusals after so many refusals of its issuer an advice is a dead letter
 * @param adviceIdlePause how long the sender of the advices waits when there is nothing it can send
 * @param connectionLimits the limits of each connection. Its queue holds more frames than there are
 *     places, so that a burst can't close a healthy link
 */
record IssuerLinkConfig(
    Duration connectTimeout,
    Duration reconnectPause,
    Duration longestReconnectPause,
    Duration steadyAfter,
    Duration echoAfter,
    Duration echoWait,
    Duration answerTimeout,
    int maxInFlight,
    Duration adviceLease,
    Duration longestAdvicePause,
    int mostRefusals,
    Duration adviceIdlePause,
    ConnectionLimits connectionLimits) {

  /** Echoes in a row without anything heard, after which the issuer is down. */
  static final int MOST_MISSED_ECHOES = 3;

  private static final int OUTBOUND_QUEUE_FRAMES = 320;

  IssuerLinkConfig {
    Objects.requireNonNull(connectionLimits, "connectionLimits");
    requireDuration(connectTimeout, "connectTimeout");
    requireDuration(reconnectPause, "reconnectPause");
    requireDuration(longestReconnectPause, "longestReconnectPause");
    requireDuration(steadyAfter, "steadyAfter");
    requireDuration(echoAfter, "echoAfter");
    requireDuration(echoWait, "echoWait");
    requireDuration(answerTimeout, "answerTimeout");
    requirePositive(maxInFlight, "maxInFlight");
    requireDuration(adviceLease, "adviceLease");
    requireDuration(longestAdvicePause, "longestAdvicePause");
    requirePositive(mostRefusals, "mostRefusals");
    requireDuration(adviceIdlePause, "adviceIdlePause");
    if (longestReconnectPause.compareTo(reconnectPause) < 0) {
      throw new IllegalArgumentException(
          "longestReconnectPause must not be shorter than reconnectPause");
    }
    // Or the connection would close as idle before the echoes have said anything.
    Duration silence = echoAfter.plus(echoWait.multipliedBy(MOST_MISSED_ECHOES));
    if (silence.compareTo(connectionLimits.idleTimeout()) >= 0) {
      throw new IllegalArgumentException(
          "echoAfter and "
              + MOST_MISSED_ECHOES
              + " times echoWait must be shorter than the idleTimeout of the connection");
    }
    if (adviceLease.compareTo(answerTimeout) <= 0) {
      throw new IllegalArgumentException("adviceLease must be longer than answerTimeout");
    }
    if (longestAdvicePause.compareTo(adviceLease) < 0) {
      throw new IllegalArgumentException("longestAdvicePause must not be shorter than adviceLease");
    }
    if (connectionLimits.outboundQueueFrames()
        < maxInFlight + InFlight.ADVICE_PLACES + MOST_MISSED_ECHOES) {
      throw new IllegalArgumentException(
          "outboundQueueFrames must have room for maxInFlight, one advice and "
              + MOST_MISSED_ECHOES
              + " echoes");
    }
  }

  /** What the store of the advices needs of these. */
  SafStore.Limits adviceLimits() {
    return new SafStore.Limits(adviceLease, longestAdvicePause, mostRefusals);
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
    private Duration longestReconnectPause = Duration.ofSeconds(8);
    private Duration steadyAfter = Duration.ofSeconds(30);
    private Duration echoAfter = Duration.ofSeconds(10);
    private Duration echoWait = Duration.ofSeconds(5);
    private Duration answerTimeout = Duration.ofSeconds(10);
    private int maxInFlight = 256;
    private Duration adviceLease = Duration.ofSeconds(30);
    private Duration longestAdvicePause = Duration.ofMinutes(30);
    private int mostRefusals = 10;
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

    Builder longestReconnectPause(Duration value) {
      this.longestReconnectPause = value;
      return this;
    }

    Builder steadyAfter(Duration value) {
      this.steadyAfter = value;
      return this;
    }

    Builder echoAfter(Duration value) {
      this.echoAfter = value;
      return this;
    }

    Builder echoWait(Duration value) {
      this.echoWait = value;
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

    Builder longestAdvicePause(Duration value) {
      this.longestAdvicePause = value;
      return this;
    }

    Builder mostRefusals(int value) {
      this.mostRefusals = value;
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
          longestReconnectPause,
          steadyAfter,
          echoAfter,
          echoWait,
          answerTimeout,
          maxInFlight,
          adviceLease,
          longestAdvicePause,
          mostRefusals,
          adviceIdlePause,
          connectionLimits);
    }
  }
}
