package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.frame.FrameLimits;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class SwitchConfigTest {

  @Test
  void defaults_areThoseOfTheDesign() {
    SwitchConfig config = SwitchConfig.defaults();

    assertThat(config.address().isLoopbackAddress()).isTrue();
    assertThat(config.port()).isEqualTo(8583);
    assertThat(config.maxConnections()).isEqualTo(64);
    assertThat(config.outboundQueueFrames()).isEqualTo(64);
    assertThat(config.idleTimeout()).isEqualTo(Duration.ofMinutes(2));
    assertThat(config.writeTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.queuePoll()).isEqualTo(Duration.ofSeconds(1));
    assertThat(config.drainTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.acceptRetryPause()).isEqualTo(Duration.ofMillis(100));
    assertThat(config.maxFaultsInARow()).isEqualTo(10);
    assertThat(config.frameLimits()).isEqualTo(new FrameLimits(12, 512, Duration.ofSeconds(5)));
  }

  @Test
  void durationBelowAMillisecond_isRefused() {
    // It would become a socket timeout of 0, which means "wait for ever".
    assertThatThrownBy(() -> SwitchConfig.builder().drainTimeout(Duration.ofNanos(999_999)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("drainTimeout");
  }
}
