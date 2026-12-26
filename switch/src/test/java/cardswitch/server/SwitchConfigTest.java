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
    assertThat(config.connectionLimits().outboundQueueFrames()).isEqualTo(64);
    assertThat(config.connectionLimits().idleTimeout()).isEqualTo(Duration.ofMinutes(2));
    assertThat(config.connectionLimits().writeTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.connectionLimits().queuePoll()).isEqualTo(Duration.ofSeconds(1));
    assertThat(config.connectionLimits().drainTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.acceptRetryPause()).isEqualTo(Duration.ofMillis(100));
    assertThat(config.connectionLimits().maxFaultsInARow()).isEqualTo(10);
    assertThat(config.connectionLimits().frameLimits())
        .isEqualTo(new FrameLimits(12, 512, Duration.ofSeconds(5)));
    assertThat(config.sweepLimits())
        .isEqualTo(new JournalSweep.Limits(Duration.ofSeconds(10), Duration.ofSeconds(60), 100));
  }

  @Test
  void durationBelowAMillisecond_isRefused() {
    // It would become a socket timeout of 0, which means "wait for ever".
    assertThatThrownBy(() -> SwitchConfig.builder().drainTimeout(Duration.ofNanos(999_999)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("drainTimeout");
  }

  @Test
  void durationAboveADay_isRefused() {
    Duration day = Duration.ofDays(1);

    assertThat(SwitchConfig.builder().idleTimeout(day).build().connectionLimits().idleTimeout())
        .isEqualTo(day);
    assertThatThrownBy(() -> SwitchConfig.builder().idleTimeout(day.plusNanos(1)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("idleTimeout");
  }

  @Test
  void aLimitOfZero_isRefused() {
    assertRefused(SwitchConfig.builder().maxConnections(0), "maxConnections");
    assertRefused(SwitchConfig.builder().outboundQueueFrames(0), "outboundQueueFrames");
    assertRefused(SwitchConfig.builder().maxFaultsInARow(0), "maxFaultsInARow");
  }

  @Test
  void aSweepWithoutALimit_isRefused() {
    Duration second = Duration.ofSeconds(1);

    assertThatThrownBy(() -> new JournalSweep.Limits(Duration.ZERO, second, 1))
        .hasMessageContaining("pause");
    assertThatThrownBy(() -> new JournalSweep.Limits(second, Duration.ZERO, 1))
        .hasMessageContaining("age");
    assertThatThrownBy(() -> new JournalSweep.Limits(second, second, 0))
        .hasMessage("mostRows must be at least 1");
  }

  private static void assertRefused(SwitchConfig.Builder config, String name) {
    assertThatThrownBy(config::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(name + " must be at least 1");
  }
}
