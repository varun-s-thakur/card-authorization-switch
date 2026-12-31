package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.server.SwitchUnderTest;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * No full card number in any log line of the three programs or in any column of any table, also
 * when messages are refused or dropped, when an issuer does not answer and when the database fails.
 */
@Timeout(180)
class CardDataLeakTest {

  private static final long SHUFFLE_SEED = 7;

  /** Amounts that the two constraints of this test refuse. */
  private static final long FAILS_AT_THE_INSERT = 777;

  private static final long FAILS_AT_THE_CHANGE = 778;

  private record Found(List<String> values, List<String> columns) {}

  @Test
  void noFullCardNumber_isInAnyLogLineOrColumn(@TempDir Path settlements) throws Exception {
    System.out.println("shuffle seed " + SHUFFLE_SEED);
    List<List<Purchase>> mix = Purchase.mix();
    Set<Pan> journaled = new LinkedHashSet<>();
    mix.forEach(group -> group.forEach(purchase -> journaled.add(purchase.card())));
    Set<Pan> reachedAnIssuer = new LinkedHashSet<>();
    mix.forEach(group ->
        group.stream()
            .filter(Purchase::reachesIssuer)
            .forEach(purchase -> reachedAnIssuer.add(purchase.card())));
    // Refused or dropped before anything is stored.
    Pan inReference = card(12, 1);
    Pan inMerchant = card(13, 2);
    Pan unreadable = card(16, 3);
    Pan invalid = card(16, 4);
    Pan reversed = card(16, 5);
    Pan atTheIssuer = card(16, 6);
    Pan silent = TestCards.deck(Network.BIN_SILENT, 1, Network.SEED).getFirst();
    Pan insertFails = TestCards.deck(Network.BIN_A, 100, Network.SEED).get(90);
    Pan changeFails = TestCards.deck(Network.BIN_A, 100, Network.SEED).get(91);
    Pan boughtAndReversed = TestCards.deck(Network.BIN_A, 100, Network.SEED).get(92);
    ByteArrayOutputStream command = new ByteArrayOutputStream();

    List<String> lines;
    List<String> fine;
    Found database;
    String settlement;
    ByteArrayOutputStream sent = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(sent, true, UTF_8);
    try (LogCapture log = LogCapture.start()) {
      try (Network network = Network.start()) {
        int port = network.server.port();
        // Its issuer never answers. It waits for its 68 while the others go on.
        Purchase unanswered =
            new Purchase(
                silent,
                100,
                ResponseCode.RESPONSE_RECEIVED_LATE,
                "REVERSED",
                Optional.of(Network.ISSUER_SILENT),
                /* reachesIssuer= */ true);
        CompletableFuture<List<Purchase.Sent>> timedOut =
            CompletableFuture.supplyAsync(
                () -> Purchase.send(port, List.of(unanswered), 900_100, out));
        // The mix, then the program as it is run. In this order: a card that the mix uses up in one
        // purchase must still be whole when the mix gets to it.
        Purchase.sendOverFourConnections(port, mix, SHUFFLE_SEED, out)
            .forEach(one ->
                assertThat(one.answer().responseCode())
                    .as("answer to stan %s", one.stan())
                    .contains(one.purchase().code()));
        int exit =
            AcquirerSimMain.run(
                new String[] {
                  "authorize",
                  "--bin",
                  Network.BIN_B,
                  "--port",
                  Integer.toString(port),
                  "--count",
                  "2"
                },
                new PrintStream(command, true, UTF_8),
                Clock.systemUTC());
        assertThat(exit).isZero();

        send(
            port,
            with(purchase(inReference, "900001"), Field.RETRIEVAL_REFERENCE, inReference.digits()));
        awaitLine(log, "event=request_refused", "stan=900001", "reason=card_number_in_field");
        send(port, with(purchase(inMerchant, "900002"), Field.MERCHANT_ID, inMerchant.digits()));
        awaitLine(log, "event=request_refused", "stan=900002", "reason=card_number_in_field");
        send(port, ("0100" + unreadable.digits()).getBytes(US_ASCII));
        awaitLine(log, "event=unreadable_message");
        send(port, withABadProcessingCode(purchase(invalid, "900003")));
        awaitLine(log, "event=request_refused", "stan=900003");
        // An 0400 for a request that never came, and one for an approval. Both are stored.
        send(port, IsoCodec.encode(reversal(purchase(reversed, "900004"))));
        awaitLine(log, "event=reversed_before_request", "stan=900004");
        IsoMessage bought = purchase(boughtAndReversed, "900007");
        send(port, IsoCodec.encode(bought));
        send(port, IsoCodec.encode(reversal(bought)));
        awaitLine(log, "event=advice_confirmed", "issuer=" + Purchase.ISSUER_A);
        assertThat(network.issuerA.balance(boughtAndReversed))
            .as("the money is back")
            .isEqualTo(OptionalLong.of(Network.BALANCE));
        send(network.issuerA.port(), ("0100" + atTheIssuer.digits()).getBytes(US_ASCII));
        awaitLine(log, "cardswitch.issuer", "event=unreadable_message");

        // Two database errors, whose own texts quote the row.
        network.database.run(
            "ALTER TABLE journal ADD CONSTRAINT test_insert CHECK (amount <> 777) NOT VALID");
        network.database.run(
            "ALTER TABLE journal ADD CONSTRAINT test_change"
                + " CHECK (amount <> 778 OR state <> 'APPROVED') NOT VALID");
        send(port, IsoCodec.encode(purchase(insertFails, FAILS_AT_THE_INSERT, "900005")));
        awaitLine(log, "event=journal_failed", "stan=900005");
        send(port, IsoCodec.encode(purchase(changeFails, FAILS_AT_THE_CHANGE, "900006")));
        awaitLine(log, "event=journal_failed", "step=change");

        assertThat(timedOut.get(60, SECONDS))
            .singleElement()
            .satisfies(
                one -> assertThat(one.answer().responseCode()).contains(one.purchase().code()));
        awaitLine(log, "event=advice_confirmed", "issuer=" + Network.ISSUER_SILENT);
        awaitLine(log, "cardswitch.issuer", "event=reversal", "result=money_returned");
        assertThat(network.issuerSilent.balance(silent))
            .as("the money is back")
            .isEqualTo(OptionalLong.of(Network.BALANCE));
        assertThat(network.database.rows("SELECT state FROM saf"))
            .containsExactly(Map.of("state", "DONE"), Map.of("state", "DONE"));
        assertThat(network.database.rows("SELECT stan FROM reversal")).hasSize(2);

        // The number typed where the id belongs.
        assertThat(
                SwitchUnderTest.requeue(
                    network.database.config().build(),
                    atTheIssuer.digits(),
                    new PrintStream(command, true, UTF_8)))
            .isEqualTo(2);
        assertThat(command.toString(UTF_8)).as("premise").contains("switch requeue <id>");

        // The settlement file of today, as if it were tomorrow. Before the columns are read, so
        // that its tables are searched too.
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Clock tomorrow = Clock.offset(Clock.systemUTC(), Duration.ofDays(1));
        assertThat(
                SwitchUnderTest.settle(
                    network.database.config().build(),
                    today,
                    settlements,
                    tomorrow,
                    new PrintStream(command, true, UTF_8)))
            .isZero();
        settlement = Files.readString(settlements.resolve("settlement-" + today + ".csv"));
        database = everyColumn(network);
      }
      // After the close, so that what the programs log while they stop is searched too.
      lines = log.lines();
      fine = log.loggersBelowInfo();
    }
    journaled.add(changeFails);
    reachedAnIssuer.add(changeFails);
    journaled.add(reversed);
    journaled.add(boughtAndReversed);
    reachedAnIssuer.add(boughtAndReversed);
    journaled.add(silent);
    reachedAnIssuer.add(silent);
    TestCards.deck(Network.BIN_B, 2, Network.SEED).forEach(journaled::add);

    Set<Pan> all = new LinkedHashSet<>(journaled);
    all.addAll(
        List.of(
            inReference, inMerchant, unreadable, invalid, atTheIssuer, insertFails, changeFails));

    // The premises: the fine levels were on, the database driver among them, and all was read.
    assertThat(fine).anyMatch(name -> name.startsWith("org.postgresql"));
    assertThat(database.columns())
        .contains(
            "journal.pan_ciphertext",
            "journal.rrn",
            "journal_event.detail",
            "reversal.stan",
            "route.bin_low",
            "saf.reason");

    List<String> texts = new ArrayList<>(lines);
    texts.addAll(command.toString(UTF_8).lines().toList());
    texts.addAll(sent.toString(UTF_8).lines().toList());
    assertThat(settlement).as("premise").contains("\nSALE,");
    texts.addAll(settlement.lines().toList());
    // Soft, so that a failure names the logs and the columns, not only the first of them.
    SoftAssertions.assertSoftly(softly -> {
      for (Pan card : all) {
        for (String form : formsOf(card)) {
          // Booleans and the masked card, so that a failure can't print a card number.
          softly
              .assertThat(
                  texts.stream()
                      .filter(text -> text.contains(form))
                      .map(CardDataLeakTest::loggerOf))
              .as("loggers that wrote the card %s", card.masked())
              .isEmpty();
          softly
              .assertThat(database.values().stream().anyMatch(value -> value.contains(form)))
              .as("a column holds the card %s", card.masked())
              .isFalse();
        }
      }
    });

    // The positive control: what was searched is where these cards went.
    for (Pan card : journaled) {
      assertThat(database.values()).as("column with %s", card.masked()).contains(card.masked());
    }
    for (Pan card : reachedAnIssuer) {
      assertThat(lines)
          .as("issuer's log line with %s", card.masked())
          .anyMatch(line -> line.startsWith("cardswitch.issuer") && line.contains(card.masked()));
    }
    for (Pan card : TestCards.deck(Network.BIN_B, 2, Network.SEED)) {
      assertThat(command.toString(UTF_8)).contains("card=" + card.masked());
    }
  }

  private static String loggerOf(String line) {
    return line.substring(0, Math.max(0, line.indexOf(' ')));
  }

  /** The number, its Base64 and its hex, as they could appear in a text. */
  private static List<String> formsOf(Pan card) {
    byte[] digits = card.digits().getBytes(US_ASCII);
    String hex = HexFormat.of().formatHex(digits);
    return List.of(
        card.digits(),
        Base64.getEncoder().withoutPadding().encodeToString(digits),
        hex,
        hex.toUpperCase(Locale.ROOT));
  }

  /**
   * Every value of every column of every table, as the server writes it, and a {@code bytea} also
   * as its raw bytes. The tables are found by asking, so that a new column is covered by itself.
   */
  private static Found everyColumn(Network network) throws SQLException {
    List<String> values = new ArrayList<>();
    List<String> columns = new ArrayList<>();
    try (Connection connection = network.database.connect()) {
      List<String[]> found = new ArrayList<>();
      try (Statement statement = connection.createStatement();
          ResultSet row =
              statement.executeQuery(
                  "SELECT table_schema, table_name, column_name, data_type"
                      + " FROM information_schema.columns"
                      + " WHERE table_schema NOT IN ('pg_catalog', 'information_schema')")) {
        while (row.next()) {
          found.add(
              new String[] {
                row.getString(1), row.getString(2), row.getString(3), row.getString(4)
              });
        }
      }
      for (String[] column : found) {
        columns.add(column[1] + "." + column[2]);
        boolean binary = column[3].equals("bytea");
        try (Statement statement = connection.createStatement();
            ResultSet row =
                statement.executeQuery(
                    "SELECT \"%s\" FROM \"%s\".\"%s\""
                        .formatted(column[2], column[0], column[1]))) {
          while (row.next()) {
            String text = row.getString(1);
            if (text == null) {
              continue;
            }
            values.add(text);
            if (binary) {
              values.add(new String(row.getBytes(1), ISO_8859_1));
            }
          }
        }
      }
    }
    return new Found(values, columns);
  }

  private static Pan card(int length, long seed) {
    return TestCards.generate("999999", length, new SplittableRandom(seed));
  }

  private static IsoMessage purchase(Pan card, String stan) {
    return purchase(card, 100, stan);
  }

  private static IsoMessage purchase(Pan card, long amount, String stan) {
    return AuthorizationClient.request(card, amount, stan, "SIM000" + stan, Instant.now());
  }

  private static IsoMessage with(IsoMessage request, Field changed, String value) {
    IsoMessage.Builder copy = IsoMessage.builder(request.mti()).pan(request.pan().orElseThrow());
    for (Field field : request.fields()) {
      if (field != Field.PAN && field != changed) {
        copy.set(field, request.get(field).orElseThrow());
      }
    }
    return copy.set(changed, value).build();
  }

  private static IsoMessage reversal(IsoMessage original) {
    IsoMessage.Builder reversal =
        IsoMessage.builder(Mti.REVERSAL_REQUEST).pan(original.pan().orElseThrow());
    for (Field field : original.fields()) {
      if (field != Field.PAN) {
        reversal.set(field, original.get(field).orElseThrow());
      }
    }
    String data =
        "0100"
            + original.get(Field.STAN).orElseThrow()
            + original.get(Field.TRANSMISSION_DATE_TIME).orElseThrow()
            + "00000123456"
            + "0".repeat(11);
    return reversal.set(Field.ORIGINAL_DATA_ELEMENTS, data).build();
  }

  private static void send(int port, IsoMessage message) throws IOException {
    send(port, IsoCodec.encode(message));
  }

  /** One frame on a connection of its own, which stays open until the switch has read it. */
  private static void send(int port, byte[] body) throws IOException {
    try (Socket socket = new Socket()) {
      socket.connect(
          new InetSocketAddress(InetAddress.getLoopbackAddress(), port),
          Math.toIntExact(SECONDS.toMillis(5)));
      socket.setSoTimeout(Math.toIntExact(SECONDS.toMillis(5)));
      DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      out.writeShort(body.length);
      out.write(body);
      out.flush();
      // Ends the output; the switch answers what it has in hand and closes.
      socket.shutdownOutput();
      socket.getInputStream().readAllBytes();
    }
  }

  /** The processing code follows the card number: a letter there makes the message invalid. */
  private static byte[] withABadProcessingCode(IsoMessage request) {
    byte[] body = IsoCodec.encode(request);
    String digits = request.pan().orElseThrow().digits();
    int at = new String(body, US_ASCII).indexOf(digits) + digits.length();
    body[at] = 'A';
    return body;
  }

  private static void awaitLine(LogCapture log, String... parts) {
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    while (log.lines().stream()
        .noneMatch(line -> List.of(parts).stream().allMatch(line::contains))) {
      assertThat(System.nanoTime()).as("a log line with %s", List.of(parts)).isLessThan(deadline);
      LockSupport.parkNanos(20_000_000);
    }
  }
}
