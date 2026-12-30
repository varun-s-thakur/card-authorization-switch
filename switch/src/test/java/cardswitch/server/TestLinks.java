package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.IsoMessage;
import java.time.Clock;
import java.time.Duration;

/** Settings of issuer links for tests that drive the issuer by hand. */
final class TestLinks {

  /** Longer than any test runs. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Duration PAUSE = Duration.ofMillis(5);

  private TestLinks() {}

  /**
   * Quick to connect again. After the echo that every new connection starts with, no other goes out
   * that a test does not expect.
   */
  static IssuerLinkConfig.Builder quick() {
    return IssuerLinkConfig.builder()
        .reconnectPause(PAUSE)
        .longestReconnectPause(PAUSE)
        .echoAfter(LONG)
        .echoWait(LONG)
        .connectionLimits(connectionLimits().build());
  }

  /** The limits of a connection to an issuer, with an idle limit above all the waits for echoes. */
  static ConnectionLimits.Builder connectionLimits() {
    return IssuerLinkConfig.connectionDefaults().idleTimeout(Duration.ofHours(1));
  }

  /** The places of an issuer, for tests that ask for no times. */
  static InFlight inFlight(int places) {
    return new InFlight(places, Clock.systemUTC(), _ -> {});
  }

  /** A connection gives places only after an answered echo. */
  static InFlight.Requests proven(InFlight.Requests connection) {
    IsoMessage echo = TestMessages.request(999_999);
    connection.expectAnswerTo(echo);
    assertThat(connection.match(answerTo(echo))).isEqualTo(new InFlight.Match.Matched());
    return connection;
  }
}
