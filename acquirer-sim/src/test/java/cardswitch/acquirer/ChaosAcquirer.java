package cardswitch.acquirer;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * An acquirer that keeps to the protocol while everything around it goes wrong: it plays a list of
 * {@link ChaosPlan}s over many connections at once and keeps what it has to believe about each.
 *
 * <p>If it gets no answer at all to a request, it reverses it. It repeats an {@code 0400} until it
 * gets {@code 00}. Once it has sent one, the purchase is off, whatever it reads later
 * (docs/design.md section 32).
 */
final class ChaosAcquirer {

  /**
   * What the acquirer knows about one transaction in the end.
   *
   * @param answers the codes it got for the {@code 0100} and its copies, but for the one below
   * @param reversed whether it sent an {@code 0400}, which was then answered {@code 00}
   * @param afterReversal the code for an {@code 0100} that was sent after that {@code 00} had come
   * @param unanswered how often it waited in vain and had to go on with a new connection
   */
  record Outcome(
      ChaosPlan plan,
      List<ResponseCode> answers,
      boolean reversed,
      Optional<ResponseCode> afterReversal,
      int unanswered) {

    /** Whether the cardholder has to pay, as far as the acquirer knows. */
    boolean stands() {
      return !reversed && answers.contains(ResponseCode.APPROVED);
    }
  }

  /**
   * Each has a thread and two connections. A slow answer keeps a lane busy for the whole answer
   * timeout, so there are enough for those to overlap, and few enough for the 64 connections that
   * the switch takes, the closed ones it still works for included.
   */
  static final int LANES = 16;

  /** Longer than the switch needs for a {@code 68}, also on a slow machine. */
  private static final Duration ANSWER_WAIT = Duration.ofSeconds(20);

  /** The switch asks no issuer before it answers an {@code 0400}. */
  private static final Duration REVERSAL_WAIT = Duration.ofSeconds(10);

  private static final int MOST_REVERSALS = 5;
  private static final Duration RUN_WAIT = Duration.ofMinutes(2);

  private static final int ONE = 0;
  private static final int TWO = 1;

  /** The acquirer ID of {@link AuthorizationClient}, as field 90 has it, and no forwarder. */
  private static final String ORIGINAL_ACQUIRER = "00000123456" + "0".repeat(11);

  private ChaosAcquirer() {}

  /** Plays every plan and returns what became of each, in the order of the plans' lanes. */
  static List<Outcome> play(int port, List<ChaosPlan> plans) throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(LANES)) {
      try {
        List<CompletableFuture<List<Outcome>>> lanes = new ArrayList<>();
        for (int lane = 0; lane < LANES; lane++) {
          List<ChaosPlan> mine = new ArrayList<>();
          for (int i = lane; i < plans.size(); i += LANES) {
            mine.add(plans.get(i));
          }
          lanes.add(CompletableFuture.supplyAsync(() -> playInTurn(port, mine), threads));
        }
        long deadline = System.nanoTime() + RUN_WAIT.toNanos();
        List<Outcome> outcomes = new ArrayList<>();
        for (CompletableFuture<List<Outcome>> lane : lanes) {
          outcomes.addAll(lane.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
        }
        return outcomes;
      } catch (TimeoutException e) {
        throw new AssertionError(
            "transactions still without an end after " + RUN_WAIT.toSeconds() + " s", e);
      } finally {
        // Without this, closing the executor would wait for a lane that is stuck.
        threads.shutdownNow();
      }
    }
  }

  /**
   * The lanes of an acquirer that sends one transaction after the other without a stop, until it is
   * told to.
   */
  static final class Load implements AutoCloseable {

    private final ExecutorService threads = Executors.newFixedThreadPool(LANES);
    private final List<CompletableFuture<Void>> lanes = new ArrayList<>();
    private final AtomicBoolean stopping = new AtomicBoolean();

    /**
     * Starts to send and returns.
     *
     * @param next the plan of the next transaction; called by every lane
     * @param done gets each transaction when it has ended; called by every lane
     */
    Load(int port, Supplier<ChaosPlan> next, Consumer<Outcome> done) {
      for (int lane = 0; lane < LANES; lane++) {
        lanes.add(CompletableFuture.runAsync(() -> send(port, next, done), threads));
      }
    }

    /** Throws what has ended a lane, so that a wait for more transactions does not go on. */
    void check() {
      lanes.stream().filter(CompletableFuture::isDone).forEach(CompletableFuture::join);
    }

    /** Returns when every lane has ended the transaction it had in hand. */
    void stop() throws Exception {
      stopping.set(true);
      long deadline = System.nanoTime() + RUN_WAIT.toNanos();
      for (CompletableFuture<Void> lane : lanes) {
        lane.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      }
    }

    @Override
    public void close() {
      stopping.set(true);
      threads.shutdownNow();
      try {
        // A lane that waits at a socket ends with that wait.
        if (!threads.awaitTermination(RUN_WAIT.toNanos(), TimeUnit.NANOSECONDS)) {
          throw new AssertionError("a lane did not end within " + RUN_WAIT.toSeconds() + " s");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    private void send(int port, Supplier<ChaosPlan> next, Consumer<Outcome> done) {
      try (Connections connections = new Connections(port)) {
        while (!stopping.get() && !Thread.currentThread().isInterrupted()) {
          done.accept(new Transaction(connections, next.get()).play());
        }
      } catch (IOException e) {
        throw new UncheckedIOException("can't connect to the switch", e);
      }
    }
  }

  private static List<Outcome> playInTurn(int port, List<ChaosPlan> plans) {
    List<Outcome> outcomes = new ArrayList<>();
    try (Connections connections = new Connections(port)) {
      for (ChaosPlan plan : plans) {
        // An interrupt doesn't end a wait at a socket, so a lane that is told to stop ends here.
        if (Thread.currentThread().isInterrupted()) {
          throw new CancellationException("the run is over");
        }
        outcomes.add(new Transaction(connections, plan).play());
      }
      return outcomes;
    } catch (IOException e) {
      throw new UncheckedIOException("can't connect to the switch", e);
    }
  }

  /** The two connections of a lane. One that fails is replaced. */
  private static final class Connections implements AutoCloseable {

    /** The lines of the client, which nobody looks at. */
    private static final PrintStream OUT = new PrintStream(OutputStream.nullOutputStream());

    private final int port;
    private final SwitchClient[] clients = new SwitchClient[2];

    Connections(int port) throws IOException {
      this.port = port;
      boolean complete = false;
      try {
        clients[ONE] = SwitchClient.connect("127.0.0.1", port, OUT);
        clients[TWO] = SwitchClient.connect("127.0.0.1", port, OUT);
        complete = true;
      } finally {
        if (!complete) {
          close();
        }
      }
    }

    /** Closes a connection, whatever is still to come on it, and opens a new one. */
    void replace(int which) throws IOException {
      clients[which].close();
      clients[which] = SwitchClient.connect("127.0.0.1", port, OUT);
    }

    /** The time of sending; empty if the connection was broken. */
    OptionalLong send(int which, IsoMessage message) throws IOException {
      try {
        return OptionalLong.of(clients[which].send(message));
      } catch (IOException e) {
        replace(which);
        return OptionalLong.empty();
      }
    }

    /** The code of the answer; empty if none came in time or the connection broke. */
    Optional<ResponseCode> receive(int which, IsoMessage message, OptionalLong sent, Duration wait)
        throws IOException {
      if (sent.isEmpty()) {
        return Optional.empty();
      }
      try {
        return clients[which].receive(message, sent.getAsLong(), wait).responseCode();
      } catch (IOException e) {
        replace(which);
        return Optional.empty();
      }
    }

    @Override
    public void close() throws IOException {
      for (SwitchClient client : clients) {
        if (client != null) {
          client.close();
        }
      }
    }
  }

  /** One plan while it is played. */
  private static final class Transaction {

    private final Connections connections;
    private final ChaosPlan plan;
    private final IsoMessage request;
    private final List<ResponseCode> answers = new ArrayList<>();
    private Optional<ResponseCode> afterReversal = Optional.empty();
    private boolean reversed;
    private int unanswered;

    Transaction(Connections connections, ChaosPlan plan) {
      this.connections = connections;
      this.plan = plan;
      this.request =
          AuthorizationClient.request(
              plan.card(), plan.amount(), plan.stan(), plan.rrn(), Clock.systemUTC().instant());
    }

    Outcome play() throws IOException {
      switch (plan.kind()) {
        case PLAIN -> receive(ONE, send(ONE));
        case COPY_ON_THE_SAME_CONNECTION -> sendTwice(ONE);
        case COPY_ON_ANOTHER_CONNECTION -> sendTwice(TWO);
        case CLOSED_THEN_COPY -> {
          sendAndClose();
          receive(ONE, send(ONE));
        }
        case CLOSED_THEN_REVERSED -> {
          sendAndClose();
          reverse(ONE);
        }
        case REVERSED_AFTER_THE_ANSWER -> {
          receive(ONE, send(ONE));
          reverse(ONE);
          sendAfterReversal(ONE);
        }
        case REVERSED_BEFORE_IT_IS_SENT -> {
          reverse(ONE);
          sendAfterReversal(TWO);
        }
        case REVERSED_WHILE_IT_WAITS -> {
          send(ONE);
          pause();
          // An answer that still comes on the other connection is passed over by its next wait.
          reverse(TWO);
          // The first may still be in hand, with an approval that has just been reversed.
          sendAfterReversal(TWO);
        }
      }
      if (answers.isEmpty() && !reversed) {
        reverse(ONE);
      }
      return new Outcome(plan, List.copyOf(answers), reversed, afterReversal, unanswered);
    }

    private void sendTwice(int second) throws IOException {
      OptionalLong first = send(ONE);
      pause();
      OptionalLong again = send(second);
      receive(ONE, first);
      receive(second, again);
    }

    private void sendAndClose() throws IOException {
      send(ONE);
      pause();
      connections.replace(ONE);
    }

    private OptionalLong send(int which) throws IOException {
      return connections.send(which, request);
    }

    private void receive(int which, OptionalLong sent) throws IOException {
      counted(connections.receive(which, request, sent, ANSWER_WAIT)).ifPresent(answers::add);
    }

    private void sendAfterReversal(int which) throws IOException {
      afterReversal = counted(connections.receive(which, request, send(which), ANSWER_WAIT));
    }

    /** With the same key each time, until the switch says that it has stored it. */
    private void reverse(int which) throws IOException {
      reversed = true;
      IsoMessage reversal = reversalOf(request, plan.reversalStan());
      for (int i = 0; i < MOST_REVERSALS; i++) {
        Optional<ResponseCode> code =
            counted(
                connections.receive(
                    which, reversal, connections.send(which, reversal), REVERSAL_WAIT));
        if (code.isPresent()) {
          if (code.get() != ResponseCode.APPROVED) {
            throw new AssertionError("the 0400 got " + code.get().code() + ": " + plan);
          }
          return;
        }
      }
      throw new AssertionError("no answer to " + MOST_REVERSALS + " times the 0400: " + plan);
    }

    private Optional<ResponseCode> counted(Optional<ResponseCode> code) {
      if (code.isEmpty()) {
        unanswered++;
      }
      return code;
    }

    private void pause() {
      LockSupport.parkNanos(plan.pause().toNanos());
    }
  }

  /** The {@code 0400} for a request: its fields, another key, and field 90 that names it. */
  private static IsoMessage reversalOf(IsoMessage request, String stan) {
    IsoMessage.Builder reversal =
        IsoMessage.builder(Mti.REVERSAL_REQUEST).pan(request.pan().orElseThrow());
    for (Field field : request.fields()) {
      if (field != Field.PAN && field != Field.STAN) {
        reversal.set(field, request.get(field).orElseThrow());
      }
    }
    return reversal
        .set(Field.STAN, stan)
        .set(
            Field.ORIGINAL_DATA_ELEMENTS,
            Mti.AUTHORIZATION_REQUEST.code()
                + request.get(Field.STAN).orElseThrow()
                + request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow()
                + ORIGINAL_ACQUIRER)
        .build();
  }
}
