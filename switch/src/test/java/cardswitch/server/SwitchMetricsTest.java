package cardswitch.server;

import static cardswitch.server.Authorizations.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.ResponseCode;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The counting of docs/design.md section 39 that needs no switch. */
@Timeout(60)
class SwitchMetricsTest {

  private static final Instant AT = Instant.parse("2026-12-27T10:00:00Z");

  private final SwitchMetrics metrics = new SwitchMetrics();

  private double count(String code) {
    return Scrape.value(
        metrics.scrape(), "switch_authorizations_seconds_count", "rc=\"" + code + "\"");
  }

  @Test
  void eachAuthorization_isCountedByTheCodeOfItsAnswer() throws InterruptedException {
    AcquirerHandler.Authorizer declines =
        metrics.timed((conn, request, at) ->
            Optional.of(MessageChecks.reply(request, ResponseCode.ISSUER_UNAVAILABLE)));

    declines.authorize(1, request(1), AT);
    declines.authorize(1, request(2), AT);

    assertThat(count("91")).isEqualTo(2);
    assertThat(count("00")).isZero();
    assertThat(
            Scrape.value(
                metrics.scrape(),
                "switch_authorizations_seconds_bucket",
                "rc=\"91\"",
                "le=\"25.0\""))
        .as("in the last bucket with a limit")
        .isEqualTo(2);
  }

  @Test
  void oneThatGetsNoAnswer_isCountedAsNone_alsoWhenItEndsInAnException()
      throws InterruptedException {
    AcquirerHandler.Authorizer silent = metrics.timed((conn, request, at) -> Optional.empty());
    AcquirerHandler.Authorizer interrupted =
        metrics.timed((conn, request, at) -> {
          throw new InterruptedException("by the test");
        });

    assertThat(silent.authorize(1, request(1), AT)).isEmpty();
    assertThatThrownBy(() -> interrupted.authorize(1, request(2), AT))
        .isInstanceOf(InterruptedException.class);

    assertThat(count("none")).isEqualTo(2);
  }

  /** The registry holds what it reads only weakly. */
  @Test
  void aCount_isStillReadAfterAGarbageCollection() {
    AtomicLong refused = new AtomicLong(3);
    metrics.refusedConnections(refused::get);

    System.gc();
    refused.set(4);

    assertThat(Scrape.value(metrics.scrape(), "switch_connections_refused_total", "reason=\"cap\""))
        .isEqualTo(4);
  }
}
