package cardswitch.acquirer;

import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toUnmodifiableSet;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.acquirer.ChaosAcquirer.Outcome;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import cardswitch.issuer.IssuerSim;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Slow and lost answers, copies, reversals and lost connections at random, through the real switch,
 * database and issuer simulators: in the end no money is lost or doubled, also if an advice is
 * repeated (docs/design.md section 29).
 *
 * <p>Another run: {@code .\gradlew.bat :acquirer-sim:integrationTest --tests ChaosTest
 * "-Dfuzz.seed=<n>"}. The seed gives the same plans, cards and choices of the issuers again. When
 * things meet is up to the threads.
 */
@Timeout(240)
class ChaosTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_226L);

  private static final int TRANSACTIONS = 400;
  private static final Duration END_WAIT = Duration.ofSeconds(60);
  private static final long POLL_NANOS = 100_000_000;

  /** A row of the journal with its advice. The last two are null without one. */
  private record Row(String state, String adviceState, String reason) {

    boolean hasAdvice() {
      return adviceState != null;
    }
  }

  @Test
  void slowAndLostAnswersCopiesReversalsAndLostConnections_loseAndDoubleNoMoney() throws Exception {
    System.out.println("chaos run, fuzz.seed=" + SEED);
    try {
      run();
    } catch (AssertionError | Exception e) {
      throw new AssertionError("chaos run failed, repeat it with fuzz.seed=" + SEED, e);
    }
  }

  private static void run() throws Exception {
    List<Pan> cards = new ArrayList<>(TestCards.deck(Network.BIN_A, Network.CHAOS_CARDS, SEED));
    cards.addAll(TestCards.deck(Network.BIN_B, Network.CHAOS_CARDS, SEED));
    List<ChaosPlan> plans = ChaosPlan.draw(SEED, cards, TRANSACTIONS);

    try (LogCapture log = LogCapture.start(Level.INFO);
        Network network = Network.startChaos(SEED)) {
      List<Outcome> outcomes = ChaosAcquirer.play(network.server.port(), plans);
      awaitTheEnd(network);

      List<IssuerSim.Answered> decisions = new ArrayList<>(network.issuerA.decisions());
      decisions.addAll(network.issuerB.decisions());
      Map<String, Row> rows = rows(network);

      // First, so that a failure below comes with what the run did.
      Map<String, Long> counts = counts(network, outcomes, decisions, rows, log.lines());
      counts.forEach((what, count) -> System.out.println("  " + what + ": " + count));
      // Allowed: the switch may leave an 0400 without an answer, and the acquirer repeats it.
      System.out.println(
          "  waits in vain (may be 0): " + outcomes.stream().mapToInt(Outcome::unanswered).sum());

      assertThat(outcomes).as("transactions played").hasSize(TRANSACTIONS);
      assertThat(rows).as("rows of the journal").hasSize(TRANSACTIONS);
      checkEachReachedItsIssuerOnce(network, decisions);
      checkAnswers(outcomes, decisions);
      checkApprovals(outcomes, decisions, rows);
      checkBalances(network, cards, outcomes);
      assertThat(log.lines().stream().filter(line -> line.contains("event=bug")))
          .as("faults in the log")
          .isEmpty();
      assertThat(counts)
          .as("what happened in the run")
          .allSatisfy((what, count) -> assertThat(count).as(what).isPositive());
    }
  }

  /** Until every request has an end and every advice is confirmed. */
  private static void awaitTheEnd(Network network) {
    long deadline = System.nanoTime() + END_WAIT.toNanos();
    while (true) {
      List<Map<String, String>> open =
          network.database.rows(
              "SELECT 'journal ' || id AS row, state FROM journal WHERE state = 'FORWARDED'"
                  + " UNION ALL"
                  + " SELECT 'saf ' || id, state FROM saf WHERE state = 'PENDING'");
      if (open.isEmpty()) {
        return;
      }
      if (System.nanoTime() - deadline >= 0) {
        throw new AssertionError("without an end after " + END_WAIT.toSeconds() + " s: " + open);
      }
      LockSupport.parkNanos(POLL_NANOS);
    }
  }

  private static Map<String, Row> rows(Network network) {
    return network
        .database
        .rows(
            "SELECT j.rrn, j.state, s.state AS advice_state, s.reason"
                + " FROM journal j LEFT JOIN saf s ON s.journal_id = j.id")
        .stream()
        .collect(
            toMap(
                row -> row.get("rrn"),
                row -> new Row(row.get("state"), row.get("advice_state"), row.get("reason"))));
  }

  /**
   * By the reference number too: the switch gives every message to an issuer a trace number of its
   * own, so the issuer would not know a copy that is forwarded by its key.
   */
  private static void checkEachReachedItsIssuerOnce(
      Network network, List<IssuerSim.Answered> decisions) {
    assertThat(network.issuerA.requestsSeenBefore()).as("seen before by A").isZero();
    assertThat(network.issuerB.requestsSeenBefore()).as("seen before by B").isZero();
    assertThat(decisions)
        .extracting(IssuerSim.Answered::rrn)
        .as("requests at the issuers")
        .doesNotHaveDuplicates();
  }

  /** Every request and every copy got its answer, and none came to life after its reversal. */
  private static void checkAnswers(List<Outcome> outcomes, List<IssuerSim.Answered> decisions) {
    Set<String> atAnIssuer =
        decisions.stream().map(IssuerSim.Answered::rrn).collect(toUnmodifiableSet());
    for (Outcome outcome : outcomes) {
      int expected =
          switch (outcome.plan().kind()) {
            case PLAIN, CLOSED_THEN_COPY, REVERSED_AFTER_THE_ANSWER -> 1;
            case COPY_ON_THE_SAME_CONNECTION, COPY_ON_ANOTHER_CONNECTION -> 2;
            case CLOSED_THEN_REVERSED, REVERSED_BEFORE_IT_IS_SENT, REVERSED_WHILE_IT_WAITS -> 0;
          };
      assertThat(outcome.answers()).as("answers, %s", outcome).hasSize(expected);
      assertThat(outcome.answers().stream().distinct())
          .as("different codes for one request, %s", outcome)
          .hasSizeLessThanOrEqualTo(1);
      switch (outcome.plan().kind()) {
        case REVERSED_BEFORE_IT_IS_SENT -> {
          assertThat(outcome.afterReversal())
              .as("answer after the reversal, %s", outcome)
              .contains(ResponseCode.ISSUER_UNAVAILABLE);
          assertThat(atAnIssuer.contains(outcome.plan().rrn()))
              .as("reached an issuer, %s", outcome)
              .isFalse();
        }
        case REVERSED_AFTER_THE_ANSWER, REVERSED_WHILE_IT_WAITS ->
            assertThat(outcome.afterReversal())
                .as("answer after the reversal, %s", outcome)
                .isPresent()
                .isNotEqualTo(Optional.of(ResponseCode.APPROVED));
        default -> assertThat(outcome.afterReversal()).as("sent no more, %s", outcome).isEmpty();
      }
    }
  }

  /** An approval that nobody pays for is undone; one that somebody pays for is not. */
  private static void checkApprovals(
      List<Outcome> outcomes, List<IssuerSim.Answered> decisions, Map<String, Row> rows) {
    Map<String, ResponseCode> decided =
        decisions.stream().collect(toMap(IssuerSim.Answered::rrn, IssuerSim.Answered::code));
    for (Outcome outcome : outcomes) {
      String rrn = outcome.plan().rrn();
      Row row = rows.get(rrn);
      if (outcome.stands()) {
        assertThat(decided.get(rrn)).as("decision, %s", outcome).isEqualTo(ResponseCode.APPROVED);
        assertThat(row.state()).as("state, %s", outcome).isEqualTo("APPROVED");
        assertThat(row.hasAdvice()).as("has an advice, %s", outcome).isFalse();
      } else if (decided.get(rrn) == ResponseCode.APPROVED) {
        assertThat(row.state()).as("state, %s", outcome).isEqualTo("REVERSED");
        assertThat(row.adviceState()).as("advice, %s", outcome).isEqualTo("DONE");
      }
      if (row.hasAdvice()) {
        assertThat(row.state()).as("state with an advice, %s", outcome).isEqualTo("REVERSED");
      }
    }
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

  /** What the run did, from the side where it can be seen. All of it has to happen in every run. */
  private static Map<String, Long> counts(
      Network network,
      List<Outcome> outcomes,
      List<IssuerSim.Answered> decisions,
      Map<String, Row> rows,
      List<String> log) {
    Map<String, ResponseCode> decided =
        decisions.stream()
            .collect(toMap(IssuerSim.Answered::rrn, IssuerSim.Answered::code, (one, two) -> one));
    Predicate<Outcome> approvedAtTheIssuer =
        outcome -> decided.get(outcome.plan().rrn()) == ResponseCode.APPROVED;
    Function<Outcome, Row> row = outcome -> rows.get(outcome.plan().rrn());
    Set<String> reversedForwarded = reversedByTheAcquirer(network, "FORWARDED");
    Set<String> reversedApproved = reversedByTheAcquirer(network, "APPROVED");
    Predicate<Outcome> whileItWaited = outcome -> reversedForwarded.contains(outcome.plan().rrn());
    Predicate<Outcome> afterTheApproval =
        outcome -> reversedApproved.contains(outcome.plan().rrn());

    Map<String, Long> counts = new LinkedHashMap<>();
    counts.put("sent once, approved", count(outcomes, ChaosPlan.Kind.PLAIN, Outcome::stands));
    counts.put(
        "sent twice on one connection, both answered",
        count(
            outcomes,
            ChaosPlan.Kind.COPY_ON_THE_SAME_CONNECTION,
            outcome -> outcome.answers().size() == 2));
    counts.put(
        "sent twice on two connections, both answered",
        count(
            outcomes,
            ChaosPlan.Kind.COPY_ON_ANOTHER_CONNECTION,
            outcome -> outcome.answers().size() == 2));
    counts.put(
        "connection closed, copy approved",
        count(outcomes, ChaosPlan.Kind.CLOSED_THEN_COPY, Outcome::stands));
    counts.put(
        "connection closed while it waited, then reversed",
        count(outcomes, ChaosPlan.Kind.CLOSED_THEN_REVERSED, whileItWaited));
    counts.put(
        "connection closed on an approval that nobody read, then reversed",
        count(outcomes, ChaosPlan.Kind.CLOSED_THEN_REVERSED, afterTheApproval));
    counts.put(
        "approval read, then reversed",
        count(
            outcomes,
            ChaosPlan.Kind.REVERSED_AFTER_THE_ANSWER,
            outcome -> outcome.answers().contains(ResponseCode.APPROVED)));
    counts.put(
        "reversed before it was sent, then refused",
        count(
            outcomes,
            ChaosPlan.Kind.REVERSED_BEFORE_IT_IS_SENT,
            outcome ->
                outcome.afterReversal().equals(Optional.of(ResponseCode.ISSUER_UNAVAILABLE))
                    && !decided.containsKey(outcome.plan().rrn())));
    counts.put(
        "reversed while it waited",
        count(outcomes, ChaosPlan.Kind.REVERSED_WHILE_IT_WAITS, whileItWaited));
    counts.put(
        "answered 68",
        outcomes.stream()
            .filter(outcome -> outcome.answers().contains(ResponseCode.RESPONSE_RECEIVED_LATE))
            .count());
    counts.put(
        "timed out, approved by the issuer",
        outcomes.stream()
            .filter(approvedAtTheIssuer)
            .filter(outcome -> "timeout".equals(row.apply(outcome).reason()))
            .count());
    counts.put("late answers", lines(log, "event=unmatched_response"));
    counts.put("copies", lines(log, "event=duplicate_request"));
    counts.put("advices confirmed", lines(log, "event=advice_confirmed"));
    counts.put(
        "answers lost by an issuer",
        network.issuerA.answersDropped() + network.issuerB.answersDropped());
    counts.put(
        "advices that came twice",
        network.issuerA.advicesSeenBefore() + network.issuerB.advicesSeenBefore());
    return counts;
  }

  private static long count(
      List<Outcome> outcomes, ChaosPlan.Kind kind, Predicate<Outcome> condition) {
    return outcomes.stream()
        .filter(outcome -> outcome.plan().kind() == kind)
        .filter(condition)
        .count();
  }

  /** The reference numbers of those that an {@code 0400} found in this state. */
  private static Set<String> reversedByTheAcquirer(Network network, String from) {
    return network
        .database
        .rows(
            "SELECT j.rrn FROM journal_event e JOIN journal j ON j.id = e.journal_id"
                + " WHERE e.detail = 'acquirer_reversal' AND e.from_state = '%s'".formatted(from))
        .stream()
        .map(row -> row.get("rrn"))
        .collect(toUnmodifiableSet());
  }

  private static long lines(List<String> log, String event) {
    return log.stream().filter(line -> line.contains(event)).count();
  }
}
