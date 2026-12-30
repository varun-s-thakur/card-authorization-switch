package cardswitch.acquirer;

import cardswitch.iso.Pan;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The {@code load} command: sends purchases on a fixed schedule over several connections, and
 * reports how long their answers took from the time each was due (docs/design.md section 38).
 */
final class LoadClient {

  /**
   * @param mostWaiting requests of one connection that may wait for an answer at once
   * @param writeLimit a write that takes longer closes its connection
   */
  record Limits(int mostWaiting, Duration writeLimit) {

    /**
     * Far more than the switch takes into hand on one connection, so that a switch that is slow is
     * still sent to on time. The write limit is what the switch gives a connection before it closes
     * it.
     */
    static final Limits DEFAULT = new Limits(1_000, Duration.ofSeconds(30));
  }

  /** Where the histogram goes. Opening it empties what was there. */
  @FunctionalInterface
  interface HistogramFile {

    OutputStream open() throws IOException;
  }

  /**
   * @param histogramOut the file for the histogram, if one is wanted
   */
  record Target(
      String host, int port, List<Pan> cards, long amount, Optional<HistogramFile> histogramOut) {}

  /** Between the start of the threads and the first request, so that none starts late. */
  private static final Duration LEAD = Duration.ofMillis(100);

  private static final Duration LOOK_PAUSE = Duration.ofMillis(10);
  private static final Duration THREAD_END_WAIT = Duration.ofSeconds(5);

  private final LoadPlan plan;
  private final Target target;
  private final Limits limits;
  private final Clock clock;
  private final Ticker ticker;
  private final PrintStream out;

  /**
   * @param clock gives fields 7, 12 and 13
   * @param ticker the time of the schedule and of the latencies
   */
  LoadClient(
      LoadPlan plan, Target target, Limits limits, Clock clock, Ticker ticker, PrintStream out) {
    this.plan = plan;
    this.target = target;
    this.limits = limits;
    this.clock = clock;
    this.ticker = ticker;
    this.out = out;
  }

  /** Runs the plan and returns the exit code. */
  int run() {
    List<SwitchClient> sockets = new ArrayList<>();
    try {
      try {
        connect(sockets);
      } catch (IOException e) {
        out.println(
            "acquirer-sim: can't connect to "
                + target.host()
                + ":"
                + target.port()
                + ": "
                + e.getMessage());
        return AcquirerSimMain.CANNOT_RUN;
      }
      // Before anything is sent, so that a run is not lost because its file can't be written; after
      // the connections, so that a switch that is down does not cost the file of the run before.
      Optional<PrintStream> file;
      try {
        file = open(target.histogramOut());
      } catch (IOException e) {
        out.println(
            "acquirer-sim: can't write the histogram file: " + e.getClass().getSimpleName());
        return AcquirerSimMain.CANNOT_RUN;
      }
      try {
        return measure(sockets, file);
      } finally {
        file.ifPresent(PrintStream::close);
      }
    } finally {
      for (SwitchClient socket : sockets) {
        try {
          socket.close();
        } catch (IOException e) {
          out.println("acquirer-sim: close failed: " + e.getMessage());
        }
      }
    }
  }

  private int measure(List<SwitchClient> sockets, Optional<PrintStream> file) {
    out.println(
        "load: "
            + plan.tps()
            + " requests/s for "
            + plan.duration().toSeconds()
            + " s after "
            + plan.warmup().toSeconds()
            + " s of warm-up");
    LoadTally tally = new LoadTally();
    long start = ticker.nanos() + LEAD.toNanos();
    LoadConnection.Shared shared =
        new LoadConnection.Shared(
            plan,
            start,
            AuthorizationClient.firstStan(clock.instant()),
            target.cards(),
            target.amount(),
            clock,
            ticker,
            tally,
            out);
    List<LoadConnection> connections = new ArrayList<>();
    for (int i = 0; i < sockets.size(); i++) {
      connections.add(new LoadConnection(i, sockets.get(i), shared, limits.mostWaiting()));
    }
    List<Thread> readers = new ArrayList<>();
    List<Thread> senders = new ArrayList<>();
    for (int i = 0; i < connections.size(); i++) {
      LoadConnection connection = connections.get(i);
      readers.add(Thread.ofVirtual().name("load-reader-" + (i + 1)).start(connection::receive));
      // A platform thread: a virtual writer beside a virtual reader can hang on Windows.
      senders.add(
          Thread.ofPlatform().daemon().name("load-sender-" + (i + 1)).start(connection::send));
    }
    try {
      supervise(connections, senders, start);
      connections.forEach(LoadConnection::close);
      for (Thread thread : senders) {
        thread.join(THREAD_END_WAIT);
      }
      for (Thread thread : readers) {
        thread.join(THREAD_END_WAIT);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      connections.forEach(LoadConnection::close);
      out.println("load failed: interrupted");
      return AcquirerSimMain.RUN_FAILED;
    }
    tally.report(plan, start + plan.dueAfter(plan.warmupRequests()), out);
    boolean written = file.map(stream -> write(tally, stream)).orElse(true);
    boolean complete = tally.allAnswered(plan);
    out.println("load " + (complete && written ? "ok" : "failed"));
    return complete && written ? AcquirerSimMain.ALL_ANSWERED : AcquirerSimMain.RUN_FAILED;
  }

  /**
   * Counts timeouts and watches the writes until every sender has ended and nothing waits for an
   * answer.
   */
  private void supervise(List<LoadConnection> connections, List<Thread> senders, long start)
      throws InterruptedException {
    // Only for a fault in this program: each sender and each request has its own limit before this.
    long giveUp =
        start + plan.lastSend().plus(plan.answerTimeout()).plus(limits.writeLimit()).toNanos();
    while (senders.stream().anyMatch(Thread::isAlive)
        || !connections.stream().allMatch(LoadConnection::idle)) {
      long now = ticker.nanos();
      for (LoadConnection connection : connections) {
        connection.expire(now);
        connection.closeIfWriteIsStuck(now, limits.writeLimit());
      }
      if (now - giveUp > 0) {
        out.println("load: the run did not end in time and is cut off");
        return;
      }
      Thread.sleep(LOOK_PAUSE);
    }
  }

  private void connect(List<SwitchClient> sockets) throws IOException {
    PrintStream quiet = new PrintStream(OutputStream.nullOutputStream());
    for (int i = 0; i < plan.connections(); i++) {
      sockets.add(SwitchClient.connect(target.host(), target.port(), quiet));
    }
    out.println(
        "connected "
            + target.host()
            + ":"
            + target.port()
            + " over "
            + sockets.size()
            + " connections");
  }

  private boolean write(LoadTally tally, PrintStream file) {
    tally.write(plan, file);
    boolean failed = file.checkError();
    out.println(failed ? "acquirer-sim: writing the histogram file failed" : "histogram written");
    return !failed;
  }

  private static Optional<PrintStream> open(Optional<HistogramFile> file) throws IOException {
    if (file.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new PrintStream(file.get().open(), false, StandardCharsets.UTF_8));
  }
}
