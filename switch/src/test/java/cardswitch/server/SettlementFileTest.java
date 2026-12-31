package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import cardswitch.server.journal.SettlementItem;
import cardswitch.server.journal.SettlementItem.Kind;
import java.io.IOException;
import java.io.StringWriter;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** The lines of a settlement file (docs/design.md section 48). */
class SettlementFileTest {

  private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
  private static final Instant CREATED = Instant.parse("2026-12-25T00:05:00Z");

  private static SettlementItem item(
      Kind kind, long id, String issuer, String currency, long amount, String merchant) {
    return new SettlementItem(
        kind,
        id,
        "00000123456",
        "000001",
        Instant.parse("2026-12-24T09:59:58Z"),
        issuer,
        "999999******1234",
        "000000",
        amount,
        currency,
        "A1B2C3",
        "REF000000001",
        merchant,
        "TERM0001");
  }

  private static String file(SettlementItem... items) throws IOException {
    StringWriter to = new StringWriter();
    SettlementFile file = new SettlementFile(to, DAY, CREATED);
    for (SettlementItem item : items) {
      file.add(item);
    }
    assertThat(file.finish()).isEqualTo(items.length);
    return to.toString();
  }

  @Test
  void anEmptyDay_hasAHeaderAndATrailer() throws IOException {
    assertThat(file()).isEqualTo("HEADER,2026-12-24,2026-12-25T00:05:00Z\r\nTRAILER,0\r\n");
  }

  @Test
  void totals_areForEachIssuerAndCurrency() throws IOException {
    String file =
        file(
            item(Kind.SALE, 1, "BANK_B", "840", 100, "SHOP"),
            item(Kind.SALE, 2, "BANK_A", "978", 7, "SHOP"),
            item(Kind.SALE, 3, "BANK_A", "840", 200, "SHOP"),
            item(Kind.SALE, 4, "BANK_A", "840", 50, "SHOP"),
            item(Kind.REVERSAL, 5, "BANK_A", "840", 30, "SHOP"));

    assertThat(file.lines().toList())
        .hasSize(10)
        .contains(
            "SALE,3,00000123456,000001,2026-12-24T09:59:58Z,BANK_A,999999******1234,000000,200,"
                + "840,A1B2C3,REF000000001,SHOP,TERM0001")
        .containsSubsequence(
            "TOTAL,BANK_A,840,2,250,1,30",
            "TOTAL,BANK_A,978,1,7,0,0",
            "TOTAL,BANK_B,840,1,100,0,0",
            "TRAILER,5");
  }

  @Test
  void aCommaAQuoteAndALineBreak_areQuoted() throws IOException {
    String file =
        file(
            item(Kind.SALE, 1, "BANK_A", "840", 1, "SMITH, SONS"),
            item(Kind.SALE, 2, "BANK_A", "840", 1, "THE \"SHOP\""),
            item(Kind.SALE, 3, "BANK_A", "840", 1, "TWO\nLINES"));

    assertThat(file).contains(",\"SMITH, SONS\",", ",\"THE \"\"SHOP\"\"\",", ",\"TWO\nLINES\",");
  }

  @Test
  void aTotalThatNoLongHolds_stopsTheFile() throws IOException {
    SettlementFile file = new SettlementFile(new StringWriter(), DAY, CREATED);
    file.add(item(Kind.SALE, 1, "BANK_A", "840", Long.MAX_VALUE, "SHOP"));

    assertThatExceptionOfType(ArithmeticException.class)
        .isThrownBy(() -> file.add(item(Kind.SALE, 2, "BANK_A", "840", 1, "SHOP")));

    file.add(item(Kind.REVERSAL, 3, "BANK_A", "840", Long.MAX_VALUE, "SHOP"));
    assertThatExceptionOfType(ArithmeticException.class)
        .isThrownBy(() -> file.add(item(Kind.REVERSAL, 4, "BANK_A", "840", 1, "SHOP")));
  }
}
