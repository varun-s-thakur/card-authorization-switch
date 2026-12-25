package cardswitch.acquirer;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One transaction of a run, with everything that is expected of it fixed before anything is sent.
 *
 * @param card the card to pay with
 * @param amount in minor units
 * @param code what the acquirer must get
 * @param state the final state of the journal row
 * @param routedTo the issuer in the journal row; empty if the switch never chose one
 * @param reachesIssuer whether that issuer gets the request
 */
record Purchase(
    Pan card,
    long amount,
    ResponseCode code,
    String state,
    Optional<String> routedTo,
    boolean reachesIssuer) {

  /** A purchase that was sent, with its request and the answer it got. */
  record Sent(Purchase purchase, IsoMessage request, IsoMessage answer) {

    String stan() {
      return request.get(Field.STAN).orElseThrow();
    }

    /** Field 37, which is what an issuer simulator remembers a decision by. */
    String rrn() {
      return request.get(Field.RETRIEVAL_REFERENCE).orElseThrow();
    }
  }

  static final String ISSUER_A = "ISSUER_A";
  static final String ISSUER_B = "ISSUER_B";

  private static final int LANES = 4;
  private static final Duration ANSWER_WAIT = Duration.ofSeconds(20);

  /**
   * The 100 of the task, as groups that must go out in order on one connection: 60 approvals, 10 of
   * each of {@code 61}, {@code 51} and {@code 14} at the issuers, 5 cards that fail the Luhn check
   * and 5 without a route.
   */
  static List<List<Purchase>> mix() {
    List<List<Purchase>> groups = new ArrayList<>();
    for (String bin : List.of(Network.BIN_A, Network.BIN_B)) {
      String issuer = bin.equals(Network.BIN_A) ? ISSUER_A : ISSUER_B;
      List<Pan> deck = TestCards.deck(bin, Network.CARDS, Network.SEED);
      int next = 0;
      // The first uses up the card, which the second then finds empty.
      for (int i = 0; i < 5; i++) {
        Pan card = deck.get(next++);
        groups.add(
            List.of(
                approved(card, Network.BALANCE, issuer),
                declined(card, 100, ResponseCode.INSUFFICIENT_FUNDS, issuer)));
      }
      for (int i = 0; i < 25; i++) {
        groups.add(List.of(approved(deck.get(next++), 100, issuer)));
      }
      for (int i = 0; i < 5; i++) {
        groups.add(
            List.of(
                declined(deck.get(next++), Network.LIMIT + 1, ResponseCode.EXCEEDS_LIMIT, issuer)));
      }
      for (Pan card : unknownCards(bin, deck, 5)) {
        groups.add(List.of(declined(card, 100, ResponseCode.INVALID_CARD_NUMBER, issuer)));
      }
    }
    List<Pan> broken = new ArrayList<>();
    TestCards.deck(Network.BIN_A, 3, 31).forEach(card -> broken.add(withWrongCheckDigit(card)));
    TestCards.deck(Network.BIN_B, 2, 32).forEach(card -> broken.add(withWrongCheckDigit(card)));
    for (Pan card : broken) {
      groups.add(List.of(refused(card, ResponseCode.INVALID_CARD_NUMBER, Optional.empty())));
    }
    for (Pan card : TestCards.deck(Network.BIN_WITHOUT_ROUTE, 5, Network.SEED)) {
      groups.add(List.of(refused(card, ResponseCode.ISSUER_UNAVAILABLE, Optional.empty())));
    }
    return groups;
  }

  static Purchase approved(Pan card, long amount, String issuer) {
    return new Purchase(card, amount, ResponseCode.APPROVED, "APPROVED", Optional.of(issuer), true);
  }

  static Purchase declined(Pan card, long amount, ResponseCode code, String issuer) {
    return new Purchase(card, amount, code, "DECLINED", Optional.of(issuer), true);
  }

  static Purchase refused(Pan card, ResponseCode code, Optional<String> issuer) {
    return new Purchase(card, 100, code, "REFUSED", issuer, false);
  }

  /** Cards of the issuer's range that are not in its set. */
  private static List<Pan> unknownCards(String bin, List<Pan> deck, int count) {
    return TestCards.deck(bin, count + deck.size(), 999).stream()
        .filter(card -> !deck.contains(card))
        .limit(count)
        .toList();
  }

  private static Pan withWrongCheckDigit(Pan card) {
    String digits = card.digits();
    int last = digits.length() - 1;
    int wrong = (digits.charAt(last) - '0' + 1) % 10;
    return new Pan(digits.substring(0, last) + wrong);
  }

  /**
   * Shuffles the groups and sends them over four connections at once, one request at a time on
   * each. Every request gets a STAN of its own.
   */
  static List<Sent> sendOverFourConnections(
      int port, List<List<Purchase>> groups, long seed, PrintStream out) throws Exception {
    List<List<Purchase>> shuffled = new ArrayList<>(groups);
    Collections.shuffle(shuffled, new Random(seed));
    try (ExecutorService lanes = Executors.newFixedThreadPool(LANES)) {
      List<CompletableFuture<List<Sent>>> results = new ArrayList<>();
      for (int lane = 0; lane < LANES; lane++) {
        List<Purchase> mine = new ArrayList<>();
        for (int i = lane; i < shuffled.size(); i += LANES) {
          mine.addAll(shuffled.get(i));
        }
        int firstStan = lane * 1_000 + 101;
        results.add(CompletableFuture.supplyAsync(() -> send(port, mine, firstStan, out), lanes));
      }
      try {
        List<Sent> all = new ArrayList<>();
        for (CompletableFuture<List<Sent>> result : results) {
          all.addAll(result.get(2, TimeUnit.MINUTES));
        }
        return all;
      } finally {
        // Without this, closing the executor would wait for a lane that is stuck.
        lanes.shutdownNow();
      }
    }
  }

  /** Sends one at a time on one connection. */
  static List<Sent> send(int port, List<Purchase> purchases, int firstStan, PrintStream out) {
    try (SwitchClient connection = SwitchClient.connect("127.0.0.1", port, out)) {
      List<Sent> sent = new ArrayList<>();
      StanCounter stans = new StanCounter(firstStan);
      for (Purchase purchase : purchases) {
        String stan = stans.next();
        IsoMessage request =
            AuthorizationClient.request(
                purchase.card(),
                purchase.amount(),
                stan,
                "SIM000" + stan,
                Clock.systemUTC().instant());
        long at = connection.send(request);
        sent.add(new Sent(purchase, request, connection.receive(request, at, ANSWER_WAIT)));
      }
      return sent;
    } catch (IOException e) {
      throw new AssertionError("the connection to the switch failed", e);
    }
  }
}
