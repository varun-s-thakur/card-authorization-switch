package cardswitch.issuer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.card.TestCards;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class IssuerSimMainTest {

  private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

  private int run(String... args) {
    return IssuerSimMain.run(args, new PrintStream(errors, true, UTF_8));
  }

  @Test
  void theDefaults_areThoseOfTheDesign() {
    IssuerSimConfig config =
        IssuerSimMain.parse(new String[] {"--port", "9001", "--bin", "99000101"});

    assertThat(config.address()).isEqualTo(InetAddress.getLoopbackAddress());
    assertThat(config.cards()).isEqualTo(100);
    assertThat(config.seed()).isEqualTo(1);
    assertThat(config.balance()).isEqualTo(1_000_000);
    assertThat(config.limit()).isEqualTo(50_000);
    assertThat(config.declinePercent()).isZero();
    assertThat(config.latency()).isEqualTo(Duration.ofMillis(20));
    assertThat(config.slowPercent()).isZero();
    assertThat(config.slowDelay()).isEqualTo(Duration.ofSeconds(15));
    assertThat(config.maxConnections()).isEqualTo(8);
    assertThat(config.maxWaiting()).isEqualTo(1_024);
    assertThat(config.keptDecisions()).isEqualTo(10_000);
    assertThat(config.keptRequests()).isEqualTo(100_000);
    assertThat(config.idleTimeout()).isEqualTo(Duration.ofMinutes(2));
  }

  @Test
  void everyOption_isTaken() {
    IssuerSimConfig config =
        IssuerSimMain.parse(
            ("--port 9002 --bin 99000201 --bind 127.0.0.1 --cards 7 --seed -4 --balance 8"
                    + " --limit 9 --decline-percent 10 --latency-ms 11 --slow-percent 12"
                    + " --slow-ms 13")
                .split(" "));

    assertThat(config.port()).isEqualTo(9002);
    assertThat(config.bin()).isEqualTo("99000201");
    assertThat(config.cards()).isEqualTo(7);
    assertThat(config.seed()).isEqualTo(-4);
    assertThat(config.balance()).isEqualTo(8);
    assertThat(config.limit()).isEqualTo(9);
    assertThat(config.declinePercent()).isEqualTo(10);
    assertThat(config.latency()).isEqualTo(Duration.ofMillis(11));
    assertThat(config.slowPercent()).isEqualTo(12);
    assertThat(config.slowDelay()).isEqualTo(Duration.ofMillis(13));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "--port 1",
        "--bin 99000101",
        "--port 1 --bin 99000101 --speed 3",
        "--port 1 --bin 99000101 --cards",
        "--port 1 --port 2 --bin 99000101",
        "--port x --bin 99000101",
        "--port 65536 --bin 99000101",
        "--port 4294967297 --bin 99000101",
        "--port 1 --bin 40000001",
        "--port 1 --bin 99000101 --cards 0",
        "--port 1 --bin 99000101 --cards 100001",
        "--port 1 --bin 99000101 --balance -1",
        "--port 1 --bin 99000101 --limit -1",
        "--port 1 --bin 99000101 --decline-percent 101",
        "--port 1 --bin 99000101 --slow-percent -1",
        "--port 1 --bin 99000101 --latency-ms -1",
        "--port 1 --bin 99000101 --slow-ms 600001"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    String[] args = arguments.isEmpty() ? new String[0] : arguments.split(" ");

    assertThat(run(args)).isEqualTo(2);
    assertThat(errors.toString(UTF_8)).contains("usage: issuer-sim ");
  }

  @Test
  void aCardNumberTypedAsAnArgument_isNotRepeated() {
    String digits = TestCards.deck("99000101", 1, 1).getFirst().digits();

    assertThat(run(digits, "1")).isEqualTo(2);
    assertThat(run("--port", "1", "--bin", digits)).isEqualTo(2);
    for (String option : new String[] {"--cards", "--balance", "--slow-ms"}) {
      assertThat(run("--port", "1", "--bin", "99000101", option, digits)).as(option).isEqualTo(2);
    }
    assertThat(run("--port", "1", "--bin", "99000101", "--seed", digits + "x")).isEqualTo(2);

    // A boolean, so that a failure can't print the number.
    assertThat(errors.toString(UTF_8).contains(digits)).as("the full number is printed").isFalse();
  }

  @Test
  void aPortInUse_exitsWith2() throws IOException {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      int code = run("--port", String.valueOf(taken.getLocalPort()), "--bin", "99000101");

      assertThat(code).isEqualTo(2);
      assertThat(errors.toString(UTF_8)).contains("can't listen on");
    }
  }
}
