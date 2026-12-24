package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class IssuerRulesTest {

  private static final long SEED = 5;
  private static final List<Pan> CARDS = TestCards.deck("99000101", 3, SEED);
  private static final Pan CARD = CARDS.getFirst();
  private static final Pan UNKNOWN = TestCards.deck("99000201", 1, SEED).getFirst();

  private static IssuerRules rules(long balance, long limit, int declinePercent) {
    return new IssuerRules(CARDS, balance, limit, declinePercent, SEED);
  }

  @Test
  void anApproval_hasASixDigitCode_andLowersTheBalance() {
    IssuerRules rules = rules(1_000, 500, 0);

    Decision decision = rules.decide(CARD, 300, "RRN1");

    assertThat(decision.code()).isEqualTo(ResponseCode.APPROVED);
    assertThat(((Decision.Approved) decision).authorizationCode()).matches("[0-9]{6}");
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(700));
    assertThat(rules.balance(CARDS.get(1))).isEqualTo(OptionalLong.of(1_000));
  }

  @Test
  void anUnknownCard_gets14() {
    IssuerRules rules = rules(1_000, 500, 100);

    assertThat(rules.decide(UNKNOWN, 600, "RRN1").code())
        .isEqualTo(ResponseCode.INVALID_CARD_NUMBER);
    assertThat(rules.balance(UNKNOWN)).isEmpty();
  }

  @Test
  void overTheLimit_gets61_evenWhenAlsoOverTheBalance() {
    IssuerRules rules = rules(100, 500, 100);

    assertThat(rules.decide(CARD, 501, "RRN1").code()).isEqualTo(ResponseCode.EXCEEDS_LIMIT);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(100));
  }

  @Test
  void overTheBalance_gets51_beforeTheChanceDecline() {
    IssuerRules rules = rules(100, 500, 100);

    assertThat(rules.decide(CARD, 101, "RRN1").code()).isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(100));
  }

  @Test
  void anAmountEqualToLimitAndBalance_isApproved() {
    IssuerRules rules = rules(500, 500, 0);

    assertThat(rules.decide(CARD, 500, "RRN1").code()).isEqualTo(ResponseCode.APPROVED);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(0));
  }

  @Test
  void declinedByChance_gets05_andKeepsTheBalance() {
    IssuerRules rules = rules(1_000, 500, 100);

    assertThat(rules.decide(CARD, 1, "RRN1").code()).isEqualTo(ResponseCode.DO_NOT_HONOUR);
    assertThat(rules.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
  }

  @Test
  void theSameSeedAndRrn_giveTheSameChoice_inAnyOrder() {
    List<String> rrns =
        new ArrayList<>(IntStream.range(0, 500).mapToObj(i -> "R%011d".formatted(i)).toList());
    IssuerRules first = rules(1_000_000, 500, 50);
    List<ResponseCode> forward = rrns.stream().map(r -> first.decide(CARD, 1, r).code()).toList();
    Collections.reverse(rrns);
    IssuerRules second = rules(1_000_000, 500, 50);
    List<ResponseCode> backward =
        new ArrayList<>(rrns.stream().map(r -> second.decide(CARD, 1, r).code()).toList());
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

  // Nothing forces the interleaving: without the card's lock it fails only by chance, though with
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
                if (rules.decide(CARD, 1, "RRN").code() == ResponseCode.APPROVED) {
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
}
