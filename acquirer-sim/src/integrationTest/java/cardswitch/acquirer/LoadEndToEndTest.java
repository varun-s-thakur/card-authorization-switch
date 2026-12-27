package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The {@code load} command against the real switch, database and issuer simulator. */
@Timeout(180)
class LoadEndToEndTest {

  /**
   * One second of warm-up and three measured at 50 a second: every planned request is answered and
   * has its row. No latency or rate is checked.
   */
  @Test
  void everyPlannedRequest_isAnswered_andHasItsRow() throws Exception {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (Network network = Network.start()) {
      int code =
          AcquirerSimMain.run(
              new String[] {
                "load",
                "--bin",
                Network.BIN_A,
                "--port",
                Integer.toString(network.server.port()),
                "--connections",
                "4",
                "--tps",
                "50",
                "--warmup-s",
                "1",
                "--duration-s",
                "3",
                // The cards of this network hold 1,000 each.
                "--amount",
                "1"
              },
              new PrintStream(output, true, UTF_8),
              Clock.systemUTC());

      String report = output.toString(UTF_8).replace(System.lineSeparator(), "\n");
      assertThat(code).as(report).isZero();
      assertThat(report)
          .contains(
              "warm-up: planned=50 answered=50\n",
              "planned=150 sent=150 answered=150 unmatched=0\n",
              "no answer: timeout=0 connection-lost=0 not-sent=0\n",
              "codes: 00=150\n");
      assertThat(network.database.rows("SELECT id FROM journal WHERE state = 'APPROVED'"))
          .hasSize(200);
      assertThat(network.database.rows("SELECT id FROM journal")).as("all rows").hasSize(200);
      assertThat(network.issuerA.decisions()).hasSize(200);
    }
  }
}
