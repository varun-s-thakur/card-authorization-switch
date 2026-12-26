package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.issuer.IssuerRules.Reversal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class IssuerRulesTest {

  private static final long SEED = 5;
  private static final List<Pan> CARDS = TestCards.deck("99000101", 3, SEED);
  private static final Pan CARD = CARDS.getFirst();
  private static final Pan UNKNOWN = TestCards.deck("99000201", 1, SEED).getFirst();

  private static final AtomicInteger STAN = new AtomicInteger();

  private static RequestKey newKey() {
    return new RequestKey(
        "%06d".formatted(STAN.incrementAndGet() % 1_000_000), "1224100000", "123456");
  }

  private static IssuerRules rules(long balance, long limit, int declinePercent) {
    return new IssuerRules(CARDS, balance, limit, declinePercent, SEED, 100);
  }

  @Test
  void anApproval_hasASixDigitCode_andLowersTheBalance() {
    IssuerRules rules = rules(1_000, 500, 0);

    Decision decision = rules.decide(newKey(), CARD, 300, "RRN1");

    assertThat(decision.code()).isEqualTo(ResponseCode.APPROVED);
    assertThat(((Decision.Approved) decision).authorizationCode()).matches("[0-9]{6}");
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(700));
    assertThat(rules.balance(CARDS.get(1))).isEqualTo(OptionalLong.of(1_000));
  }

  @Test
  void anUnknownCard_gets14() {
    IssuerRules rules = rules(1_000, 500, 100);

    assertThat(rules.decide(newKey(), UNKNOWN, 600, "RRN1").code())
        .isEqualTo(ResponseCode.INVALID_CARD_NUMBER);
    assertThat(rules.balance(UNKNOWN)).isEmpty();
  }

  @Test
  void overTheLimit_gets61_evenWhenAlsoOverTheBalance() {
    IssuerRules rules = rules(100, 500, 100);

    assertThat(rules.decide(newKey(), CARD, 501, "RRN1").code())
        .isEqualTo(ResponseCode.EXCEEDS_LIMIT);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(100));
  }

  @Test
  void overTheBalance_gets51_beforeTheChanceDecline() {
    IssuerRules rules = rules(100, 500, 100);

    assertThat(rules.decide(newKey(), CARD, 101, "RRN1").code())
        .isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(100));
  }

  @Test
  void anAmountEqualToLimitAndBalance_isApproved() {
    IssuerRules rules = rules(500, 500, 0);

    assertThat(rules.decide(newKey(), CARD, 500, "RRN1").code()).isEqualTo(ResponseCode.APPROVED);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(0));
  }

  @Test
  void declinedByChance_gets05_andKeepsTheBalance() {
    IssuerRules rules = rules(1_000, 500, 100);

    assertThat(rules.decide(newKey(), CARD, 1, "RRN1").code())
        .isEqualTo(ResponseCode.DO_NOT_HONOUR);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
  }

  @Test
  void theSameSeedAndRrn_giveTheSameChoice_inAnyOrder() {
    List<String> rrns =
        new ArrayList<>(IntStream.range(0, 500).mapToObj(i -> "R%011d".formatted(i)).toList());
    IssuerRules first = rules(1_000_000, 500, 50);
    List<ResponseCode> forward =
        rrns.stream().map(r -> first.decide(newKey(), CARD, 1, r).code()).toList();
    Collections.reverse(rrns);
    IssuerRules second = rules(1_000_000, 500, 50);
    List<ResponseCode> backward =
        new ArrayList<>(
            rrns.stream().map(r -> second.decide(newKey(), CARD, 1, r).code()).toList());
    Collections.reverse(backward);

    assertThat(backward).isEqualTo(forward);
    // Both codes occur, or the test would prove nothing.
    assertThat(forward).contains(ResponseCode.APPROVED, ResponseCode.DO_NOT_HONOUR);
  }

  @Test
  void anotherSeed_givesOtherChoices() {
    assertThat(picked(1)).isNotEqualTo(picked(2));
  }

  @Test
  void theDeclineAndSlowChoices_areNotTheSameChoice() {
    List<Boolean> slow =
        IntStream.range(0, 200)
            .mapToObj(i -> Chance.picks(SEED, "R" + i, Chance.Choice.SLOW, 50))
            .toList();
    List<Boolean> declined =
        IntStream.range(0, 200)
            .mapToObj(i -> Chance.picks(SEED, "R" + i, Chance.Choice.DECLINE, 50))
            .toList();

    assertThat(slow).isNotEqualTo(declined);
  }

  @Test
  void theChancePercentage_isRoughlyKept() {
    long picked =
        IntStream.range(0, 10_000)
            .filter(i -> Chance.picks(SEED, "R%011d".formatted(i), Chance.Choice.DECLINE, 20))
            .count();

    assertThat(picked).isBetween(1_800L, 2_200L);
  }

  private static List<Boolean> picked(long seed) {
    return IntStream.range(0, 200)
        .mapToObj(i -> Chance.picks(seed, "R" + i, Chance.Choice.DECLINE, 50))
        .toList();
  }

  // Nothing forces the interleaving: without the lock it fails only by chance, though with
  // this many debits it did when tried.
  @Test
  void manyThreadsSpendingOneBalance_neverTakeItBelowZero() throws Exception {
    int threads = 8;
    int each = 20_000;
    long balance = 80_000;
    IssuerRules rules = rules(balance, 500, 0);
    CountDownLatch start = new CountDownLatch(1);
    AtomicLong approved = new AtomicLong();
    try (var executor = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> running = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        running.add(
            executor.submit(() -> {
              if (!start.await(10, SECONDS)) {
                throw new IllegalStateException("not started");
              }
              for (int i = 0; i < each; i++) {
                if (rules.decide(newKey(), CARD, 1, "RRN").code() == ResponseCode.APPROVED) {
                  approved.incrementAndGet();
                }
              }
              return null;
            }));
      }
      start.countDown();
      for (Future<?> thread : running) {
        thread.get(30, SECONDS);
      }
    }

    assertThat(approved.get()).isEqualTo(balance);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(0));
  }

  // Reversals.

  @Test
  void anAdviceForAnApproval_givesTheMoneyBackOnce() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey key = newKey();
    assertThat(rules.decide(key, CARD, 300, "RRN1").code()).isEqualTo(ResponseCode.APPROVED);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(700));

    assertThat(rules.reverse(key)).isEqualTo(Reversal.MONEY_RETURNED);
    assertThat(rules.reverse(key)).isEqualTo(Reversal.NOTHING_TO_UNDO);

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
  }

  @Test
  void anAdviceForARequestThatWasReversedBefore_isCounted() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey approved = newKey();
    RequestKey neverSeen = newKey();
    rules.decide(approved, CARD, 300, "RRN1");
    rules.reverse(approved);
    rules.reverse(neverSeen);
    assertThat(rules.advicesSeenBefore()).as("each was the first").isZero();

    rules.reverse(approved);
    rules.reverse(neverSeen);
    rules.reverse(neverSeen);

    assertThat(rules.advicesSeenBefore()).isEqualTo(3);
  }

  @Test
  void anAdviceForAnotherRequest_leavesTheMoneyTaken() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey key = newKey();
    assertThat(rules.decide(key, CARD, 300, "RRN1").code()).isEqualTo(ResponseCode.APPROVED);

    for (RequestKey other :
        List.of(
            new RequestKey("999999", key.transmitted(), key.acquirerId()),
            new RequestKey(key.stan(), "1224100001", key.acquirerId()),
            new RequestKey(key.stan(), key.transmitted(), "654321"))) {
      assertThat(rules.reverse(other)).isEqualTo(Reversal.REQUEST_NOT_SEEN);
    }

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(700));
  }

  @Test
  void anAdviceForADeclinedRequest_changesNothing() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey key = newKey();
    assertThat(rules.decide(key, CARD, 501, "RRN1").code()).isEqualTo(ResponseCode.EXCEEDS_LIMIT);

    assertThat(rules.reverse(key)).isEqualTo(Reversal.NOTHING_TO_UNDO);

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
  }

  /** The two overtook each other on the way. */
  @Test
  void aRequestThatComesAfterItsAdvice_isDeclined() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey key = newKey();
    assertThat(rules.reverse(key)).isEqualTo(Reversal.REQUEST_NOT_SEEN);
    assertThat(rules.reverse(key)).as("repeated").isEqualTo(Reversal.REQUEST_NOT_SEEN);

    assertThat(rules.decide(key, CARD, 300, "RRN1").code()).isEqualTo(ResponseCode.DO_NOT_HONOUR);

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
    assertThat(rules.requestsSeenBefore()).as("it came once").isZero();
  }

  /** So that a switch that sends twice is found, by the count and by the balance. */
  @Test
  void aRequestThatComesTwice_isCounted_andTakesTheMoneyTwice() {
    IssuerRules rules = rules(1_000, 500, 0);
    RequestKey key = newKey();
    rules.decide(key, CARD, 300, "RRN1");
    assertThat(rules.requestsSeenBefore()).isZero();

    assertThat(rules.decide(key, CARD, 300, "RRN1").code()).isEqualTo(ResponseCode.APPROVED);

    assertThat(rules.requestsSeenBefore()).isEqualTo(1);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(400));
    assertThat(rules.reverse(key)).isEqualTo(Reversal.MONEY_RETURNED);
    assertThat(rules.balance(CARD)).as("one advice, one amount").isEqualTo(OptionalLong.of(700));
  }

  @Test
  void anApprovalThatIsRepeatedAndThenDeclined_canStillBeUndone() {
    IssuerRules rules = rules(500, 500, 0);
    RequestKey key = newKey();
    rules.decide(key, CARD, 300, "RRN1");
    assertThat(rules.decide(key, CARD, 300, "RRN1").code())
        .isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);

    assertThat(rules.reverse(key)).isEqualTo(Reversal.MONEY_RETURNED);

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(500));
  }

  @Test
  void onlyTheLastRequests_areRemembered() {
    IssuerRules rules = new IssuerRules(CARDS, 1_000, 500, 0, SEED, 2);
    RequestKey oldest = newKey();
    RequestKey kept = newKey();
    rules.decide(oldest, CARD, 100, "RRN1");
    rules.decide(kept, CARD, 100, "RRN2");
    rules.decide(newKey(), CARD, 100, "RRN3");

    assertThat(rules.reverse(kept)).isEqualTo(Reversal.MONEY_RETURNED);
    assertThat(rules.reverse(oldest)).isEqualTo(Reversal.REQUEST_NOT_SEEN);
  }

  /**
   * Over two connections. The barrier starts the threads of a round together, so in some rounds
   * they meet: without the lock it failed when tried.
   */
  @Test
  void aRequestAndTwoOfItsAdvicesAtOnce_neverKeepNorAddMoney() throws Exception {
    int rounds = 20_000;
    IssuerRules rules = new IssuerRules(CARDS, 1_000, 500, 0, SEED, rounds);
    List<RequestKey> keys = Stream.generate(IssuerRulesTest::newKey).limit(rounds).toList();
    CyclicBarrier together = new CyclicBarrier(3);
    AtomicInteger returned = new AtomicInteger();
    AtomicInteger approved = new AtomicInteger();
    try (var executor = Executors.newFixedThreadPool(3)) {
      List<Future<?>> running = new ArrayList<>();
      running.add(
          executor.submit(() -> {
            for (RequestKey key : keys) {
              together.await(10, SECONDS);
              if (rules.decide(key, CARD, 100, "RRN1").code() == ResponseCode.APPROVED) {
                approved.incrementAndGet();
              }
            }
            return null;
          }));
      for (int i = 0; i < 2; i++) {
        running.add(
            executor.submit(() -> {
              for (RequestKey key : keys) {
                together.await(10, SECONDS);
                if (rules.reverse(key) == Reversal.MONEY_RETURNED) {
                  returned.incrementAndGet();
                }
              }
              return null;
            }));
      }
      for (Future<?> thread : running) {
        thread.get(50, SECONDS);
      }
    }

    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
    assertThat(returned.get()).isEqualTo(approved.get());
    // Both orders occur, or the test would prove nothing.
    assertThat(approved.get()).isBetween(1, rounds - 1);
  }
}
