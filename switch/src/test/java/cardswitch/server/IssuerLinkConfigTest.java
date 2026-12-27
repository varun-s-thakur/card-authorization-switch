package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IssuerLinkConfigTest {

  @Test
  void defaults_areThoseOfTheDesign() {
    IssuerLinkConfig config = IssuerLinkConfig.defaults();

    assertThat(config.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
    assertThat(config.reconnectPause()).isEqualTo(Duration.ofSeconds(1));
    assertThat(config.longestReconnectPause()).isEqualTo(Duration.ofSeconds(8));
    assertThat(config.steadyAfter()).isEqualTo(Duration.ofSeconds(30));
    assertThat(config.echoAfter()).isEqualTo(Duration.ofSeconds(10));
    assertThat(config.echoWait()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.answerTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(config.maxInFlight()).isEqualTo(256);
    assertThat(config.adviceLease()).isEqualTo(Duration.ofSeconds(30));
    assertThat(config.longestAdvicePause()).isEqualTo(Duration.ofMinutes(30));
    assertThat(config.mostRefusals()).isEqualTo(10);
    assertThat(config.adviceIdlePause()).isEqualTo(Duration.ofSeconds(1));
    assertThat(config.connectionLimits())
        .isEqualTo(ConnectionLimits.builder().outboundQueueFrames(320).build());
  }

  @Test
  void queueThatABurstCouldFill_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .maxInFlight(256)
            // The 256, one advice and two echoes fill it, so the third echo would not fit.
            .connectionLimits(ConnectionLimits.builder().outboundQueueFrames(259).build());

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("outboundQueueFrames");
    config.connectionLimits(ConnectionLimits.builder().outboundQueueFrames(260).build());
    assertThat(config.build().maxInFlight()).isEqualTo(256);
  }

  /** An advice would be due again while the first attempt still waits. */
  @Test
  void leaseThatIsNotLongerThanAnAttempt_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .answerTimeout(Duration.ofSeconds(10))
            .adviceLease(Duration.ofSeconds(10));

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("adviceLease");
  }

  /** An advice would be due again before its lease is over. */
  @Test
  void longestAdvicePauseBelowTheLease_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .adviceLease(Duration.ofSeconds(30))
            .longestAdvicePause(Duration.ofMillis(29_999));

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("longestAdvicePause");
    config.longestAdvicePause(Duration.ofSeconds(30));
    assertThat(config.build().adviceLimits().longestPause()).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  void noRefusalAtAll_isRefused() {
    assertThatThrownBy(() -> IssuerLinkConfig.builder().mostRefusals(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("mostRefusals");
  }

  /** The connection would close as idle before the echoes have said anything. */
  @Test
  void idleLimitThatEndsBeforeTheThirdEcho_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .echoAfter(Duration.ofSeconds(10))
            .echoWait(Duration.ofSeconds(5))
            .connectionLimits(
                IssuerLinkConfig.connectionDefaults().idleTimeout(Duration.ofSeconds(25)).build());

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("idleTimeout");
    config.echoAfter(Duration.ofMillis(9_999));
    assertThat(config.build().echoWait()).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  void longestPauseBelowTheFirst_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .reconnectPause(Duration.ofSeconds(2))
            .longestReconnectPause(Duration.ofMillis(1_999));

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("longestReconnectPause");
    config.longestReconnectPause(Duration.ofSeconds(2));
    assertThat(config.build().reconnectPause()).isEqualTo(Duration.ofSeconds(2));
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 65_536})
  void portThatDoesNotExist_isRefused(int port) {
    assertThatThrownBy(() -> new IssuerAddress("A", "127.0.0.1", port))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("port");
  }

  @Test
  void timeOfZero_isRefused() {
    // A connect timeout of 0 would mean "wait for ever".
    assertThatThrownBy(() -> IssuerLinkConfig.builder().connectTimeout(Duration.ZERO).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("connectTimeout");
    assertThatThrownBy(() -> IssuerLinkConfig.builder().echoAfter(Duration.ZERO).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("echoAfter");
    assertThatThrownBy(() -> IssuerLinkConfig.builder().echoWait(Duration.ZERO).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("echoWait");
    assertThatThrownBy(() -> IssuerLinkConfig.builder().steadyAfter(Duration.ZERO).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("steadyAfter");
  }
}
