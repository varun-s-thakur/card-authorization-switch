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
    assertThat(config.echoAfter()).isEqualTo(Duration.ofSeconds(30));
    assertThat(config.answerTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(config.maxInFlight()).isEqualTo(256);
    assertThat(config.adviceLease()).isEqualTo(Duration.ofSeconds(30));
    assertThat(config.adviceIdlePause()).isEqualTo(Duration.ofSeconds(1));
    assertThat(config.connectionLimits())
        .isEqualTo(ConnectionLimits.builder().outboundQueueFrames(320).build());
  }

  @Test
  void queueThatABurstCouldFill_isRefused() {
    IssuerLinkConfig.Builder config =
        IssuerLinkConfig.builder()
            .maxInFlight(256)
            // The 256 and one advice fill it, so an echo would not fit.
            .connectionLimits(ConnectionLimits.builder().outboundQueueFrames(257).build());

    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("outboundQueueFrames");
    config.connectionLimits(ConnectionLimits.builder().outboundQueueFrames(258).build());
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
  }
}
