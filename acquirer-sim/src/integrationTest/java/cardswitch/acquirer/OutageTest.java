package cardswitch.acquirer;

import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.acquirer.ChaosAcquirer.Outcome;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.issuer.IssuerSim;
import cardswitch.issuer.Outage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An issuer goes down under load and comes back, through the real switch, database and issuer
 * simulators: the queue of advices drains to zero, nothing is lost, no advice takes effect twice,
 * and a request that was never sent gets {@code 91} and has no advice (docs/design.md sections 29,
 * 35 and 36).
 *
 * <p>Issuer A is taken down and issuer B is left alone. Each phase ends with something that is
 * seen, not after a time. While A is down the switch is also restarted, between two loads.
 *
 * <p>Another run: {@code .\gradlew.bat :acquirer-sim:integrationTest --tests OutageTest
 * "-Dfuzz.seed=<n>"}. The seed gives the same cards and amounts again. When things meet is up to
 * the threads.
 */
@Timeout(240)
class OutageTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_227L);

  /** More than a run sends. */
  private static final int MOST_PURCHASES = 100_000;

  private static final int LARGEST_AMOUNT = 5_000;

  /** How many approvals of an issuer show that it works. */
  private static final int APPROVALS = 30;

  /** How many refusals show that an issuer is down and stays so. */
  private static final int REFUSALS = 50;

  /** How long an advice must have been due before it says that nobody has taken it. */
  private static final long OVERDUE_MILLIS = 1_000;

  private static final Duration PHASE_WAIT = Duration.ofSeconds(60);
  private static final long POLL_NANOS = 50_000_000;

  /** A row of the journal with its advice. The last one is null without one. */
  private record Row(String state, String responseCode, String adviceState) {}

  /** A waiting advice of issuer A. */
  private record Waiting(int attempts, long dueMillis) {}

  @ParameterizedTest
  @EnumSource(
      value = Outage.class,
      names = {"REFUSE", "HANG_UP", "SILENT"})
  void issuerDownUnderLoad_drainsItsQueueAndLosesNothing(Outage kind) throws Exception {
    System.out.println("outage run " + kind + ", fuzz.seed=" + SEED);
    try {
      run(kind);
    } catch (AssertionError | Exception e) {
      throw new AssertionError(
          "outage run " + kind + " failed, repeat it with fuzz.seed=" + SEED, e);
    }
  }

  private static void run(Outage kind) throws Exception {
    List<Pan> cards = new ArrayList<>(TestCards.deck(Network.BIN_A, Network.CHAOS_CARDS, SEED));
    cards.addAll(TestCards.deck(Network.BIN_B, Network.CHAOS_CARDS, SEED));
    List<ChaosPlan> plans = purchases(cards);
    AtomicInteger next = new AtomicInteger();
    Queue<Outcome> outcomes = new ConcurrentLinkedQueue<>();

    try (LogCapture log = LogCapture.start(Level.INFO);
        Network network = Network.startOutage(SEED)) {
      Map<Long, Waiting> waiting;
      try (ChaosAcquirer.Load load = load(network, plans, next, outcomes)) {
        await(
            "both issuers approve",
            load,
            () ->
                count(outcomes, 0, Network.BIN_A, ResponseCode.APPROVED) >= APPROVALS
                    && count(outcomes, 0, Network.BIN_B, ResponseCode.APPROVED) >= APPROVALS);
        // A has just decided one, and its answer is still to come.
        int decided = network.issuerA.decisions().size();
        await("a purchase at issuer A", load, () -> network.issuerA.decisions().size() > decided);
        int wentDown = outcomes.size();
        network.issuerA.outage(kind);
        await(
            "issuer A is down",
            load,
            () ->
                count(outcomes, wentDown, Network.BIN_A, ResponseCode.ISSUER_UNAVAILABLE)
                        >= REFUSALS
                    && count(outcomes, wentDown, Network.BIN_A, ResponseCode.RESPONSE_RECEIVED_LATE)
                        > 0);
        waiting = checkNoAttemptWhileDown(network, load);
        load.stop();
      }

      Map<Long, Waiting> beforeRestart = waitingAdvices(network);
      assertThat(beforeRestart.keySet()).as("advices kept").containsAll(waiting.keySet());
      // B and the third issuer of the network. A stays down.
      network.restartSwitch(2);
      assertThat(waitingAdvices(network))
          .as("advices after the restart of the switch")
          .isEqualTo(beforeRestart);

      int restarted = outcomes.size();
      try (ChaosAcquirer.Load load = load(network, plans, next, outcomes)) {
        await(
            "issuer A is still down",
            load,
            () ->
                count(outcomes, restarted, Network.BIN_A, ResponseCode.ISSUER_UNAVAILABLE)
                    >= REFUSALS);
        checkNoMoreAttempts(beforeRestart, waitingAdvices(network));
        // No echo of A has been answered since the restart, so nothing may have gone to it.
        assertThat(
                outcomes.stream()
                    .skip(restarted)
                    .filter(outcome -> isAt(outcome, Network.BIN_A))
                    .map(Outcome::answers)
                    .distinct())
            .as("answers for an issuer that has answered no echo")
            .containsExactly(List.of(ResponseCode.ISSUER_UNAVAILABLE));

        int cameBack = outcomes.size();
        long upAt = System.nanoTime();
        network.issuerA.outage(Outage.NONE);
        // After REFUSE it stays down if somebody has taken its port.
        assertThat(network.issuerA.outage()).as("issuer A").isEqualTo(Outage.NONE);
        await("the queue is empty", load, () -> open(network, "saf", "PENDING") == 0);
        System.out.println(
            "  queue empty after "
                + Duration.ofNanos(System.nanoTime() - upAt).toMillis()
                + " ms, under load, with "
                + beforeRestart.size()
                + " advices waiting when the issuer came back");
        await(
            "issuer A approves again",
            load,
            () -> count(outcomes, cameBack, Network.BIN_A, ResponseCode.APPROVED) >= APPROVALS);
        load.stop();
        await(
            "no row without an end",
            load,
            () ->
                open(network, "journal", "FORWARDED") == 0 && open(network, "saf", "PENDING") == 0);
      }

      check(kind, network, cards, List.copyOf(outcomes), log.lines());
    }
  }

  private static ChaosAcquirer.Load load(
      Network network, List<ChaosPlan> plans, AtomicInteger next, Queue<Outcome> outcomes) {
    return new ChaosAcquirer.Load(
        network.server.port(), () -> plans.get(next.getAndIncrement()), outcomes::add);
  }

  /** Purchases that are sent once, with cards of both issuers. */
  private static List<ChaosPlan> purchases(List<Pan> cards) {
    Random random = new Random(SEED);
    return IntStream.range(0, MOST_PURCHASES)
        .mapToObj(number ->
            new ChaosPlan(
                number,
                ChaosPlan.Kind.PLAIN,
                cards.get(random.nextInt(cards.size())),
                1 + random.nextInt(LARGEST_AMOUNT),
                Duration.ZERO))
        .toList();
  }

  private static void await(String what, ChaosAcquirer.Load load, BooleanSupplier condition) {
    long deadline = System.nanoTime() + PHASE_WAIT.toNanos();
    while (!condition.getAsBoolean()) {
      load.check();
      if (System.nanoTime() - deadline >= 0) {
        throw new AssertionError("not reached after " + PHASE_WAIT.toSeconds() + " s: " + what);
      }
      LockSupport.parkNanos(POLL_NANOS);
    }
  }

  /**
   * Waits until every advice that is there now has been due for a while, so that a switch that
   * takes them for an issuer that is down would have done it.
   *
   * @return the advices that are waiting then
   */
  private static Map<Long, Waiting> checkNoAttemptWhileDown(
      Network network, ChaosAcquirer.Load load) {
    Map<Long, Waiting> first = waitingAdvices(network);
    assertThat(first).as("advices waiting while the issuer is down").isNotEmpty();
    // The switch under test goes by the system clock, as this does.
    long lastDue = first.values().stream().mapToLong(Waiting::dueMillis).max().orElseThrow();
    await(
        "every advice is overdue",
        load,
        () -> System.currentTimeMillis() > lastDue + OVERDUE_MILLIS);
    Map<Long, Waiting> second = waitingAdvices(network);
    checkNoMoreAttempts(first, second);
    return second;
  }

  /** Each is still there, and one that is new since {@code before} has not been tried at all. */
  private static void checkNoMoreAttempts(Map<Long, Waiting> before, Map<Long, Waiting> after) {
    assertThat(after.keySet())
        .as("advices while their issuer is down")
        .containsAll(before.keySet());
    after.forEach((id, advice) ->
        assertThat(advice.attempts())
            .as("attempts of advice %s while its issuer is down", id)
            .isEqualTo(before.containsKey(id) ? before.get(id).attempts() : 0));
  }

  private static Map<Long, Waiting> waitingAdvices(Network network) {
    return network
        .database
        .rows(
            "SELECT id, attempts, floor(extract(epoch FROM next_attempt_at) * 1000)::bigint AS due"
                + " FROM saf WHERE issuer_id = 'ISSUER_A' AND state = 'PENDING'")
        .stream()
        .collect(
            toMap(
                row -> Long.valueOf(row.get("id")),
                row ->
                    new Waiting(
                        Integer.parseInt(row.get("attempts")), Long.parseLong(row.get("due")))));
  }

  private static int open(Network network, String table, String state) {
    return network
        .database
        .rows("SELECT id FROM %s WHERE state = '%s'".formatted(table, state))
        .size();
  }

  private static boolean isAt(Outcome outcome, String bin) {
    return outcome.plan().card().digits().startsWith(bin);
  }

  /** The transactions of one issuer that got this code, from the {@code skip}th that ended on. */
  private static long count(Queue<Outcome> outcomes, int skip, String bin, ResponseCode code) {
    return outcomes.stream()
        .skip(skip)
        .filter(outcome -> isAt(outcome, bin) && outcome.answers().contains(code))
        .count();
  }

  private static void check(
      Outage kind, Network network, List<Pan> cards, List<Outcome> outcomes, List<String> log) {
    Map<String, Row> rows = rows(network);
    List<IssuerSim.Answered> decisions = new ArrayList<>(network.issuerA.decisions());
    decisions.addAll(network.issuerB.decisions());
    Set<String> atAnIssuer = decisions.stream().map(IssuerSim.Answered::rrn).collect(toSet());
    Set<String> approved =
        decisions.stream()
            .filter(decision -> decision.code() == ResponseCode.APPROVED)
            .map(IssuerSim.Answered::rrn)
            .collect(toSet());

    // First, so that a failure below comes with what the run did.
    Map<String, Long> counts = counts(kind, network, outcomes, approved, log);
    counts.forEach((what, count) -> System.out.println("  " + what + ": " + count));
    System.out.println("  transactions: " + outcomes.size());

    assertThat(decisions)
        .extracting(IssuerSim.Answered::rrn)
        .as("requests at the issuers")
        .doesNotHaveDuplicates();
    assertThat(network.issuerA.requestsSeenBefore()).as("seen before by A").isZero();
    assertThat(network.issuerB.requestsSeenBefore()).as("seen before by B").isZero();
    assertThat(rows.keySet())
        .as("rows of the journal")
        .containsExactlyInAnyOrderElementsOf(
            outcomes.stream().map(outcome -> outcome.plan().rrn()).toList());

    for (Outcome outcome : outcomes) {
      Row row = rows.get(outcome.plan().rrn());
      // An 0400 of the acquirer would put the balances right, and hide a request without one.
      assertThat(outcome.answers()).as("answers, %s", outcome).hasSize(1);
      if (isAt(outcome, Network.BIN_B)) {
        assertThat(outcome.answers())
            .as("the other issuer, %s", outcome)
            .containsExactly(ResponseCode.APPROVED);
      } else {
        assertThat(outcome.answers())
            .as("answers of the issuer that was down, %s", outcome)
            .isSubsetOf(
                ResponseCode.APPROVED,
                ResponseCode.ISSUER_UNAVAILABLE,
                ResponseCode.RESPONSE_RECEIVED_LATE);
      }
      if (outcome.answers().contains(ResponseCode.ISSUER_UNAVAILABLE)) {
        assertThat(row.state()).as("state after 91, %s", outcome).isEqualTo("REFUSED");
        assertThat(row.responseCode()).as("code after 91, %s", outcome).isEqualTo("91");
        assertThat(row.adviceState()).as("advice after 91, %s", outcome).isNull();
        assertThat(atAnIssuer.contains(outcome.plan().rrn()))
            .as("reached an issuer after all, %s", outcome)
            .isFalse();
      }
      if (outcome.stands()) {
        assertThat(approved.contains(outcome.plan().rrn()))
            .as("approved by the issuer, %s", outcome)
            .isTrue();
        assertThat(row.state()).as("state, %s", outcome).isEqualTo("APPROVED");
        assertThat(row.adviceState()).as("advice, %s", outcome).isNull();
      } else if (approved.contains(outcome.plan().rrn())
          || outcome.answers().contains(ResponseCode.RESPONSE_RECEIVED_LATE)) {
        assertThat(row.state()).as("state, %s", outcome).isEqualTo("REVERSED");
        assertThat(row.adviceState()).as("advice, %s", outcome).isEqualTo("DONE");
      }
    }

    checkBalances(network, cards, outcomes);
    assertThat(open(network, "saf", "DEAD_LETTER")).as("dead letters").isZero();
    assertThat(log.stream().filter(line -> line.contains("event=bug")))
        .as("faults in the log")
        .isEmpty();
    assertThat(counts)
        .as("what happened in the run")
        .allSatisfy((what, count) -> assertThat(count).as(what).isPositive());
  }

  private static void checkBalances(Network network, List<Pan> cards, List<Outcome> outcomes) {
    for (Pan card : cards) {
      long paid =
          outcomes.stream()
              .filter(Outcome::stands)
              .map(Outcome::plan)
              .filter(plan -> plan.card().equals(card))
              .mapToLong(ChaosPlan::amount)
              .sum();
      IssuerSim issuer =
          card.digits().startsWith(Network.BIN_A) ? network.issuerA : network.issuerB;
      assertThat(issuer.balance(card))
          .as("balance of %s", card.masked())
          .hasValue(Network.CHAOS_BALANCE - paid);
    }
  }

  /** What the run did. All of it has to happen in every run. */
  private static Map<String, Long> counts(
      Outage kind,
      Network network,
      List<Outcome> outcomes,
      Set<String> approved,
      List<String> log) {
    Map<String, Long> counts = new LinkedHashMap<>();
    counts.put("answered 91", answered(outcomes, ResponseCode.ISSUER_UNAVAILABLE));
    counts.put("answered 68", answered(outcomes, ResponseCode.RESPONSE_RECEIVED_LATE));
    counts.put(
        "approved by the issuer, heard by nobody",
        outcomes.stream()
            .filter(outcome -> !outcome.stands() && approved.contains(outcome.plan().rrn()))
            .count());
    counts.put(
        "advices confirmed",
        log.stream().filter(line -> line.contains("event=advice_confirmed")).count());
    if (kind == Outage.SILENT) {
      // Its 0420 was read and its answer lost, so the issuer gets an 0421 later.
      counts.put("advices that came twice", network.issuerA.advicesSeenBefore());
    }
    return counts;
  }

  private static long answered(List<Outcome> outcomes, ResponseCode code) {
    return outcomes.stream().filter(outcome -> outcome.answers().contains(code)).count();
  }

  private static Map<String, Row> rows(Network network) {
    return network
        .database
        .rows(
            "SELECT j.rrn, j.state, j.response_code, s.state AS advice_state"
                + " FROM journal j LEFT JOIN saf s ON s.journal_id = j.id")
        .stream()
        .collect(
            toMap(
                row -> row.get("rrn"),
                row ->
                    new Row(row.get("state"), row.get("response_code"), row.get("advice_state"))));
  }
}
