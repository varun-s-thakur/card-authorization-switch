package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.acquirer.Purchase.Sent;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.server.SwitchUnderTest;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Purchases through a running switch, then the settlement files of two days (design section 48).
 */
@Timeout(180)
class SettlementEndToEndTest {

  private static final PrintStream OUT = new PrintStream(OutputStream.nullOutputStream());

  @TempDir Path directory;

  @Test
  void aSaleIsInTheFile_andItsReversalInTheNextDays() throws Exception {
    try (Network network = Network.start()) {
      List<Pan> cards = TestCards.deck(Network.BIN_A, 2, Network.SEED);
      List<Sent> sent =
          Purchase.send(
              network.server.port(),
              List.of(
                  Purchase.approved(cards.get(0), 100, Purchase.ISSUER_A),
                  Purchase.approved(cards.get(1), 200, Purchase.ISSUER_A)),
              800,
              OUT);
      assertThat(sent)
          .extracting(one -> one.answer().responseCode().orElseThrow())
          .containsExactly(ResponseCode.APPROVED, ResponseCode.APPROVED);
      LocalDate today = LocalDate.now(ZoneOffset.UTC);

      List<String> first = settle(network, today, 1);

      assertThat(first).filteredOn(line -> line.startsWith("SALE,")).hasSize(2);
      assertThat(first).contains("TOTAL,ISSUER_A,840,2,300,0,0", "TRAILER,2");

      try (SwitchClient client = SwitchClient.connect("127.0.0.1", network.server.port(), OUT)) {
        IsoMessage reversal = reversalOf(sent.get(1).request());
        IsoMessage answer = client.receive(reversal, client.send(reversal), Duration.ofSeconds(20));
        assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
      }
      List<String> second = settle(network, today.plusDays(1), 2);

      assertThat(second)
          .filteredOn(line -> line.startsWith("REVERSAL,"))
          .singleElement()
          .asString()
          .contains(",200,840,");
      assertThat(second).contains("TOTAL,ISSUER_A,840,0,0,1,200", "TRAILER,1");
    }
  }

  /** As if it were {@code daysAhead} days later, so that the day has ended. */
  private List<String> settle(Network network, LocalDate day, int daysAhead) throws IOException {
    Clock later = Clock.offset(Clock.systemUTC(), Duration.ofDays(daysAhead));
    int code =
        SwitchUnderTest.settle(network.database.config().build(), day, directory, later, OUT);
    assertThat(code).isZero();
    return Files.readAllLines(directory.resolve("settlement-" + day + ".csv"), UTF_8);
  }

  /** The 0400 of a 0100 that this run sent, with a trace number of its own. */
  private static IsoMessage reversalOf(IsoMessage original) {
    IsoMessage.Builder reversal =
        IsoMessage.builder(Mti.REVERSAL_REQUEST).pan(original.pan().orElseThrow());
    for (Field field : original.fields()) {
      if (field != Field.PAN && field != Field.STAN) {
        reversal.set(field, original.get(field).orElseThrow());
      }
    }
    String data =
        "0100"
            + original.get(Field.STAN).orElseThrow()
            + original.get(Field.TRANSMISSION_DATE_TIME).orElseThrow()
            + "%011d".formatted(Long.parseLong(original.get(Field.ACQUIRER_ID).orElseThrow()))
            + "0".repeat(11);
    return reversal.set(Field.STAN, "900900").set(Field.ORIGINAL_DATA_ELEMENTS, data).build();
  }
}
