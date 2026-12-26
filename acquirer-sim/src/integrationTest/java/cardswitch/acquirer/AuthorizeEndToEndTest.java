package cardswitch.acquirer;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.acquirer.Purchase.Sent;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.issuer.IssuerSim;
import cardswitch.server.card.PanKeys;
import cardswitch.server.card.PanVault;
import cardswitch.server.card.ProtectedPan;
import cardswitch.server.journal.IdempotencyKey;
import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Real switch, real database, real issuer simulators: what the acquirer got, what the journal says
 * and what the issuers decided must agree.
 */
@Timeout(180)
class AuthorizeEndToEndTest {

  private static final long SHUFFLE_SEED = 20_261_225;

  /** The columns that hold a field as it was sent. */
  private static final Map<String, Field> AS_SENT =
      Map.of(
          "processing_code", Field.PROCESSING_CODE,
          "currency", Field.CURRENCY,
          "local_time", Field.LOCAL_TIME,
          "local_date", Field.LOCAL_DATE,
          "rrn", Field.RETRIEVAL_REFERENCE,
          "terminal_id", Field.TERMINAL_ID,
          "merchant_id", Field.MERCHANT_ID);

  private static final Duration ANSWER_WAIT = Duration.ofSeconds(20);

  /** The lines of the client, which these tests don't look at. */
  private static final PrintStream OUT = new PrintStream(OutputStream.nullOutputStream());

  @Test
  void aHundredMixedTransactions_areAnsweredJournaledAndDecidedAsExpected() throws Exception {
    System.out.println("shuffle seed " + SHUFFLE_SEED);
    try (Network network = Network.start()) {
      List<Sent> sent =
          Purchase.sendOverFourConnections(
              network.server.port(), Purchase.mix(), SHUFFLE_SEED, OUT);

      // The premise: the run is the one the task fixes.
      assertThat(sent).hasSize(100);
      assertThat(sent.stream().collect(groupingBy(s -> s.purchase().code(), counting())))
          .containsOnly(
              Map.entry(ResponseCode.APPROVED, 60L),
              Map.entry(ResponseCode.EXCEEDS_LIMIT, 10L),
              Map.entry(ResponseCode.INSUFFICIENT_FUNDS, 10L),
              Map.entry(ResponseCode.INVALID_CARD_NUMBER, 15L),
              Map.entry(ResponseCode.ISSUER_UNAVAILABLE, 5L));

      checkAnswers(sent);
      checkJournal(network, sent);
      assertThat(network.database.rows("SELECT id FROM journal")).as("all rows").hasSize(100);
      checkIssuer(network.issuerA, Network.BIN_A, Purchase.ISSUER_A, sent, 45);
      checkIssuer(network.issuerB, Network.BIN_B, Purchase.ISSUER_B, sent, 45);
    }
  }

  /** Two connections of one acquirer: the second repeats what the first sends. */
  @Test
  void requestsSentTwice_areAnsweredAlike_andDecidedOnce() throws Exception {
    try (Network network = Network.start();
        SwitchClient one = SwitchClient.connect("127.0.0.1", network.server.port(), OUT);
        SwitchClient two = SwitchClient.connect("127.0.0.1", network.server.port(), OUT)) {
      List<Sent> sent = new ArrayList<>();
      int stan = 700;
      for (Pan card : TestCards.deck(Network.BIN_A, 20, Network.SEED)) {
        // Every fifth is over the limit, so a decline is repeated too.
        Purchase purchase =
            stan % 5 == 0
                ? Purchase.declined(
                    card, Network.LIMIT + 1, ResponseCode.EXCEEDS_LIMIT, Purchase.ISSUER_A)
                : Purchase.approved(card, 100, Purchase.ISSUER_A);
        String text = "000" + stan;
        IsoMessage request =
            AuthorizationClient.request(
                card, purchase.amount(), text, "SIM000" + text, Clock.systemUTC().instant());
        long at = one.send(request);
        IsoMessage first;
        IsoMessage second;
        if (stan % 2 == 0) {
          // The copy is on its way before the answer is read.
          long again = two.send(request);
          first = one.receive(request, at, ANSWER_WAIT);
          second = two.receive(request, again, ANSWER_WAIT);
        } else {
          first = one.receive(request, at, ANSWER_WAIT);
          second = two.receive(request, two.send(request), ANSWER_WAIT);
        }
        // Booleans and bytes: a failure must not print a message.
        assertThat(IsoCodec.encode(second)).as("both answers").isEqualTo(IsoCodec.encode(first));
        sent.add(new Sent(purchase, request, first));
        stan++;
      }

      assertThat(sent).hasSize(20);
      checkAnswers(sent);
      checkJournal(network, sent);
      assertThat(network.database.rows("SELECT id FROM journal")).as("all rows").hasSize(20);
      assertThat(network.database.rows("SELECT id FROM saf")).as("advices").isEmpty();
      checkIssuer(network.issuerA, Network.BIN_A, Purchase.ISSUER_A, sent, 20);
    }
  }

  @Test
  void anIssuerThatDeclinesEverything_givesDeclinedRowsWith05() throws Exception {
    try (Network network = Network.start(100)) {
      List<Purchase> purchases =
          TestCards.deck(Network.BIN_A, 10, Network.SEED).stream()
              .map(card ->
                  Purchase.declined(card, 100, ResponseCode.DO_NOT_HONOUR, Purchase.ISSUER_A))
              .toList();

      List<Sent> sent = Purchase.send(network.server.port(), purchases, 1, OUT);

      assertThat(sent).hasSize(10);
      checkAnswers(sent);
      checkJournal(network, sent);
      checkIssuer(network.issuerA, Network.BIN_A, Purchase.ISSUER_A, sent, 10);
      assertThat(network.issuerB.decisions()).isEmpty();
    }
  }

  @Test
  void aRouteMovedDuringARun_changesWhereTheNextTransactionsGo() throws Exception {
    try (Network network = Network.start()) {
      Pan card = TestCards.deck(Network.BIN_A, 1, Network.SEED).getFirst();
      int port = network.server.port();
      Purchase atA = Purchase.approved(card, 1, Purchase.ISSUER_A);
      checkJournal(network, Purchase.send(port, List.of(atA), 1, OUT));
      assertThat(network.issuerB.decisions()).isEmpty();

      network.database.run("UPDATE route SET issuer_id = 'ISSUER_B' WHERE issuer_id = 'ISSUER_A'");

      // The notification takes a moment, so some may still go to A.
      int stan = 1;
      while (network.issuerB.decisions().isEmpty()) {
        stan++;
        assertThat(stan).as("requests until the route has changed").isLessThan(500);
        Purchase.send(port, List.of(atA), stan, OUT);
        LockSupport.parkNanos(10_000_000);
      }
      int before = network.issuerA.decisions().size();
      // B does not have the card of A, which shows that it is B that answers.
      Purchase atB =
          Purchase.declined(card, 1, ResponseCode.INVALID_CARD_NUMBER, Purchase.ISSUER_B);
      List<Sent> after = Purchase.send(port, List.of(atB, atB, atB), 600, OUT);

      checkAnswers(after);
      assertThat(network.issuerA.decisions()).hasSize(before);
      assertThat(issuerOfRows(network, "000600", "000601", "000602"))
          .containsExactly(Purchase.ISSUER_B, Purchase.ISSUER_B, Purchase.ISSUER_B);
    }
  }

  private static List<String> issuerOfRows(Network network, String... stans) {
    return network
        .database
        .rows(
            "SELECT issuer_id FROM journal WHERE stan IN ('%s')"
                .formatted(String.join("','", stans)))
        .stream()
        .map(row -> row.get("issuer_id"))
        .toList();
  }

  private static void checkAnswers(List<Sent> sent) {
    for (Sent one : sent) {
      assertThat(one.answer().responseCode())
          .as("answer to stan %s", one.stan())
          .contains(one.purchase().code());
      assertThat(one.answer().get(Field.AUTHORIZATION_CODE).isPresent())
          .as("authorization code, stan %s", one.stan())
          .isEqualTo(one.purchase().code() == ResponseCode.APPROVED);
    }
  }

  /** Every column that comes from the request or its answer, the card included. */
  private static void checkJournal(Network network, List<Sent> sent) throws SQLException {
    PanVault vault = new PanVault(PanKeys.fromEnvironment(network.keys));
    Map<String, Sent> byStan = sent.stream().collect(toMap(Sent::stan, Function.identity()));
    Map<String, List<String>> events = events(network);
    int found = 0;
    try (Connection connection = network.database.connect();
        Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery("SELECT * FROM journal")) {
      while (row.next()) {
        String stan = row.getString("stan");
        Sent one = byStan.get(stan);
        if (one == null) {
          continue;
        }
        found++;
        Purchase expected = one.purchase();
        String at = "row of stan " + stan;
        assertThat(row.getString("state")).as(at).isEqualTo(expected.state());
        assertThat(row.getString("response_code")).as(at).isEqualTo(expected.code().code());
        assertThat(row.getString("pan_masked")).as(at).isEqualTo(expected.card().masked());
        assertThat(row.getString("issuer_id")).as(at).isEqualTo(expected.routedTo().orElse(null));
        assertThat(row.getLong("amount")).as(at).isEqualTo(expected.amount());
        AS_SENT.forEach((column, field) ->
            assertThat(text(row, column))
                .as(at + ", " + column)
                .isEqualTo(one.request().get(field).orElseThrow()));
        assertThat(row.getObject("updated_at", OffsetDateTime.class))
            .as(at)
            .isAfterOrEqualTo(row.getObject("received_at", OffsetDateTime.class));
        assertThat(row.getString("auth_code"))
            .as(at)
            .isEqualTo(one.answer().get(Field.AUTHORIZATION_CODE).orElse(null));
        assertThat(row.getString("issuer_stan") != null)
            .as(at + " was forwarded")
            .isEqualTo(expected.reachesIssuer());
        assertThat(events.get(stan)).as(at).isEqualTo(eventsOf(expected));
        IdempotencyKey key =
            new IdempotencyKey(
                row.getString("acquirer_id"),
                stan,
                row.getObject("transmitted_at", OffsetDateTime.class).toInstant());
        Pan stored =
            vault.reveal(
                new ProtectedPan(
                    row.getString("pan_masked"),
                    row.getBytes("pan_ciphertext"),
                    row.getBytes("pan_hash"),
                    row.getInt("pan_key_version")),
                key.panContext());
        // A boolean, so that a failure can't print a card number.
        assertThat(stored.equals(expected.card()))
            .as(at + " holds the card that was sent")
            .isTrue();
      }
    }
    assertThat(found).as("rows of the run").isEqualTo(sent.size());
  }

  /** A column as text, for use in a lambda. */
  private static String text(ResultSet row, String column) {
    try {
      return row.getString(column);
    } catch (SQLException e) {
      throw new AssertionError("no column " + column, e);
    }
  }

  private static List<String> eventsOf(Purchase purchase) {
    return purchase.reachesIssuer()
        ? List.of("received:null>FORWARDED", "state_changed:FORWARDED>" + purchase.state())
        : List.of("received:null>" + purchase.state());
  }

  private static Map<String, List<String>> events(Network network) {
    Map<String, List<String>> events = new HashMap<>();
    network
        .database
        .rows(
            "SELECT j.stan, e.event, e.from_state, e.to_state"
                + " FROM journal_event e JOIN journal j ON j.id = e.journal_id ORDER BY e.id")
        .forEach(row ->
            events
                .computeIfAbsent(row.get("stan"), stan -> new ArrayList<>())
                .add(row.get("event") + ":" + row.get("from_state") + ">" + row.get("to_state")));
    return events;
  }

  /** The issuer got its own requests, each once, and its balances fell by what it approved. */
  private static void checkIssuer(
      IssuerSim issuer, String bin, String id, List<Sent> sent, int expectedCount) {
    List<Sent> mine =
        sent.stream()
            .filter(one -> one.purchase().reachesIssuer())
            .filter(one -> one.purchase().routedTo().orElseThrow().equals(id))
            .toList();
    assertThat(mine).as("requests for %s", id).hasSize(expectedCount);
    Map<String, ResponseCode> decided =
        issuer.decisions().stream()
            .collect(toMap(IssuerSim.Answered::rrn, IssuerSim.Answered::code));
    assertThat(issuer.decisions()).as("%s saw each request once", id).hasSameSizeAs(mine);
    assertThat(decided)
        .as("decisions of %s", id)
        .isEqualTo(mine.stream().collect(toMap(Sent::rrn, one -> one.purchase().code())));

    for (Pan card : TestCards.deck(bin, Network.CARDS, Network.SEED)) {
      long approved =
          mine.stream()
              .map(Sent::purchase)
              .filter(p -> p.code() == ResponseCode.APPROVED && p.card().equals(card))
              .mapToLong(Purchase::amount)
              .sum();
      assertThat(issuer.balance(card))
          .as("balance of %s", card.masked())
          .hasValue(Network.BALANCE - approved);
    }
  }
}
