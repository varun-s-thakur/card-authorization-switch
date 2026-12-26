package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.ResponseCode;
import cardswitch.server.RequestsInHand.Entered;
import cardswitch.server.RequestsInHand.Settled;
import cardswitch.server.RequestsInHand.Waiting;
import cardswitch.server.RequestsInHand.Work;
import cardswitch.server.journal.IdempotencyKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The map of docs/design.md section 33, without a database. */
@Timeout(60)
class RequestsInHandTest {

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Instant SENT = Instant.parse("2026-12-24T09:59:58Z");
  private static final IdempotencyKey KEY = new IdempotencyKey("123456", "000001", SENT);
  private static final Optional<Settled> APPROVED =
      Optional.of(new Settled(_ -> true, ResponseCode.APPROVED, Optional.of("A1B2C3")));

  private final HookedMap map = new HookedMap();
  private final RequestsInHand inHand = new RequestsInHand(LONG, map);

  /** Runs what a test wants to happen just before the key leaves. */
  @SuppressWarnings("serial") // Never serialized.
  private static final class HookedMap
      extends ConcurrentHashMap<IdempotencyKey, CompletableFuture<Optional<Settled>>> {

    private Runnable beforeRemove = () -> {};
    private boolean failAfterPut;

    @Override
    public CompletableFuture<Optional<Settled>> putIfAbsent(
        IdempotencyKey key, CompletableFuture<Optional<Settled>> value) {
      CompletableFuture<Optional<Settled>> earlier = super.putIfAbsent(key, value);
      if (failAfterPut) {
        throw new OutOfMemoryError("no memory left, says the test");
      }
      return earlier;
    }

    @Override
    public boolean remove(Object key, Object value) {
      beforeRemove.run();
      return super.remove(key, value);
    }
  }

  private Work first() {
    return ((Entered.First) inHand.enter(KEY)).work();
  }

  private Waiting copy() {
    return ((Entered.Copy) inHand.enter(KEY)).waiting();
  }

  @Test
  void copy_getsTheResultOfTheFirst() throws Exception {
    try (Work work = first();
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      Waiting copy = copy();
      Future<Optional<Settled>> waiting = threads.submit(copy::await);

      work.settle(APPROVED);

      assertThat(waiting.get(20, TimeUnit.SECONDS)).isEqualTo(APPROVED);
    }
  }

  @Test
  void anotherKey_isNotACopy() {
    try (Work _ = first()) {
      for (IdempotencyKey other :
          List.of(
              new IdempotencyKey("123457", "000001", SENT),
              new IdempotencyKey("123456", "000002", SENT),
              new IdempotencyKey("123456", "000001", SENT.plusSeconds(1)))) {
        assertThat(inHand.enter(other)).isInstanceOf(Entered.First.class);
      }
    }
  }

  /** The end of the first, with a copy that comes before the key leaves. */
  @Test
  void copyBetweenTheResultAndTheRemoval_getsTheResult() {
    List<Optional<Settled>> got = new ArrayList<>();
    map.beforeRemove = () -> got.add(awaitNow(copy()));

    try (Work work = first()) {
      work.settle(APPROVED);
    }

    assertThat(got).containsExactly(APPROVED);
    assertThat(inHand.size()).isZero();
  }

  /** The other order: it has found the first, and looks at the result when all is over. */
  @Test
  void copyThatWaitsOnlyAfterTheRemoval_getsTheResult() {
    Waiting copy;
    try (Work work = first()) {
      copy = copy();
      work.settle(APPROVED);
    }

    assertThat(inHand.size()).isZero();
    assertThat(awaitNow(copy)).isEqualTo(APPROVED);
  }

  /** From here on the journal knows the answer. */
  @Test
  void copyAfterTheRemoval_becomesTheFirst() {
    try (Work work = first()) {
      work.settle(APPROVED);
    }

    try (Work _ = first()) {
      assertThat(inHand.size()).isEqualTo(1);
    }
    assertThat(inHand.size()).isZero();
  }

  /** At the moment the key leaves, no copy may be left with a result that never comes. */
  @Test
  void workThatEndsWithoutAResult_givesTheCopiesNothing() {
    List<Optional<Settled>> got = new ArrayList<>();
    map.beforeRemove = () -> got.add(awaitNow(copy()));

    assertThatThrownBy(
            () -> {
              try (Work _ = first()) {
                throw new IllegalStateException("the work of the test fails");
              }
            })
        .hasMessage("the work of the test fails");

    assertThat(got).containsExactly(Optional.empty());
    assertThat(inHand.size()).isZero();
  }

  @Test
  void resultOnceGiven_staysWhenTheWorkCloses() {
    Waiting copy;
    try (Work work = first()) {
      copy = copy();
      work.settle(Optional.empty());
      work.settle(APPROVED);
    }

    assertThat(awaitNow(copy)).isEmpty();
  }

  /** After an 0400: the next one has to read the row. The one before it changes nothing for it. */
  @Test
  void forgottenKey_isFree_andTheCopiesThatWaitStillGetTheResult() {
    Work undone = first();
    Waiting before = copy();

    inHand.forget(KEY);

    try (Work _ = first()) {
      undone.settle(APPROVED);
      undone.close();
      assertThat(awaitNow(before)).isEqualTo(APPROVED);
      assertThat(inHand.enter(KEY)).as("the next one is still in").isInstanceOf(Entered.Copy.class);
    }
    assertThat(inHand.size()).isZero();
  }

  /** Closing late must not take out the entry of whoever came next. */
  @Test
  void closingTwice_leavesTheNextOneIn() {
    Work old = first();
    old.close();
    try (Work _ = first()) {
      old.close();

      assertThat(inHand.enter(KEY)).isInstanceOf(Entered.Copy.class);
    }
  }

  @Test
  void copyThatWaitsTooLong_getsNothing_andTheFirstGoesOn() throws Exception {
    RequestsInHand impatient = new RequestsInHand(Duration.ofMillis(20));
    try (Logs logs = Logs.of(RequestsInHand.class);
        Work work = ((Entered.First) impatient.enter(KEY)).work()) {
      Waiting copy = ((Entered.Copy) impatient.enter(KEY)).waiting();

      assertThat(copy.await()).isEmpty();

      assertThat(logs.all()).containsExactly("event=copy_gave_up acquirer=00000123456 stan=000001");
      assertThat(impatient.size()).isEqualTo(1);
      work.settle(APPROVED);
      assertThat(copy.await()).isEqualTo(APPROVED);
    }
  }

  /** As when the map runs out of memory after it has taken the key in. */
  @Test
  void enterThatFails_leavesNoKeyBehind() {
    map.failAfterPut = true;

    assertThatThrownBy(() -> inHand.enter(KEY)).hasMessage("no memory left, says the test");

    map.failAfterPut = false;
    assertThat(inHand.size()).isZero();
    assertThat(inHand.enter(KEY)).isInstanceOf(Entered.First.class);
  }

  @Test
  void interruptedCopy_stopsWaiting() {
    try (Work _ = first()) {
      Waiting copy = copy();
      Thread.currentThread().interrupt();

      assertThatThrownBy(copy::await).isInstanceOf(InterruptedException.class);
    }
  }

  /** Whoever enters at the same moment: one works, and all get its result. */
  @Test
  void manyAtOnce_haveOneFirst() throws Exception {
    int threadCount = 16;
    int rounds = 200;
    int firsts = 0;
    try (ExecutorService threads = Executors.newFixedThreadPool(threadCount)) {
      for (int round = 0; round < rounds; round++) {
        CyclicBarrier start = new CyclicBarrier(threadCount);
        CyclicBarrier entered = new CyclicBarrier(threadCount);
        List<Future<Boolean>> workers = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
          workers.add(threads.submit(() -> workOrWait(start, entered)));
        }
        for (Future<Boolean> worker : workers) {
          firsts += worker.get(20, TimeUnit.SECONDS) ? 1 : 0;
        }
        assertThat(inHand.size()).isZero();
      }
    }
    assertThat(firsts).isEqualTo(rounds);
  }

  /**
   * @return whether this one was the first
   */
  private boolean workOrWait(CyclicBarrier start, CyclicBarrier entered) throws Exception {
    start.await(20, TimeUnit.SECONDS);
    Entered mine = inHand.enter(KEY);
    if (mine instanceof Entered.First(Work work)) {
      try (work) {
        // Nobody is late, or it would be a first of its own.
        entered.await(20, TimeUnit.SECONDS);
        work.settle(APPROVED);
      }
      return true;
    }
    entered.await(20, TimeUnit.SECONDS);
    assertThat(((Entered.Copy) mine).waiting().await()).isEqualTo(APPROVED);
    return false;
  }

  /** The result of a copy that has one already. */
  private static Optional<Settled> awaitNow(Waiting copy) {
    try {
      return copy.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }
}
