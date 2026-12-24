package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameException;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * One connected socket, to an acquirer or to an issuer, with a reader thread, a writer thread and a
 * bounded queue between them. Work that has to wait runs on threads of its own, a limited number at
 * once. See docs/design.md sections 15 and 27, and {@link ConnectionThreads} for what kind of
 * thread each is.
 *
 * <p>No lock is held over a socket call: only the reader reads, only the writer writes, and the one
 * call made by other threads is {@code close}. A connection only moves forward, from open to
 * draining to closed.
 */
final class Connection {

  /** Why a connection ended. */
  enum CloseReason {
    PEER_CLOSED,
    IDLE_TIMEOUT,
    FRAME_TIMEOUT,
    BAD_LENGTH,
    TRUNCATED_FRAME,
    IO_ERROR,
    OUTBOUND_FULL,
    WRITE_TIMEOUT,
    FAULT_LIMIT,
    SHUTDOWN,
    BUG
  }

  /** What {@link #send} knows about a message. It never changes afterwards. */
  enum SendResult {
    /** Certain: the message is in no queue and will never leave. */
    NOT_SENT,
    /** It was queued. It may leave or not, also if the connection closes a moment later. */
    MAYBE_SENT
  }

  /** Told when the connection ends. Every call must return at once. */
  @FunctionalInterface
  interface CloseListener {

    /** Exactly once, after the socket is closed, on whichever thread closes it. */
    void closed(Connection connection);

    /**
     * An orderly close has begun: from here on nothing more is sent for a caller of {@link #send}
     * and nothing that arrives is handled. At most once; not called if the connection closes at
     * once, and {@link #closed} may overtake it.
     */
    default void draining(Connection connection) {}

    /**
     * Exactly once, after the connection has closed and the last message in hand is done. Until
     * then its work still uses threads, although the socket is gone.
     */
    default void workEnded(Connection connection) {}
  }

  private enum Phase {
    OPEN,
    /** Closing in order: nothing more is handled, the queue is emptied, input is discarded. */
    DRAINING,
    CLOSED
  }

  private record Status(Phase phase, Optional<CloseReason> reason) {}

  /**
   * An entry of the outbound queue.
   *
   * @param frame a message to send. Without one, the entry makes the writer look at the phase at
   *     once
   * @param late the message of the frame, if it is the answer of later work. The writer then gives
   *     the permit of that work back
   */
  record Outbound(Optional<byte[]> frame, Optional<IsoMessage> late) {}

  /** The loop of one of the two threads. */
  @FunctionalInterface
  private interface Loop {
    void run() throws IOException, InterruptedException;
  }

  private static final System.Logger LOG = System.getLogger(Connection.class.getName());
  private static final int DISCARD_BYTES = 1024;
  private static final int LOGGED_STACK_FRAMES = 8;

  private static final Outbound WAKE_WRITER = new Outbound(Optional.empty(), Optional.empty());

  /** Room in the queue for the wake-ups: a pending one, and the one of the close. */
  private static final int WAKE_WRITER_SLOTS = 2;

  private final long id;
  private final Socket socket;
  private final ConnectionLimits limits;
  private final MessageHandler handler;
  private final WriteWatchdog watchdog;
  private final CloseListener listener;
  private final FrameReader frameReader;
  private final FrameWriter frameWriter;
  // Three kinds of entries, each with room of its own, so that none takes the place of another:
  // - the answers of later work, which the permits limit
  // - all other frames, which are counted. One too many closes the connection
  // - wake-ups
  private final BlockingQueue<Outbound> outbound;
  private final AtomicInteger queuedFrames = new AtomicInteger();
  // Cleared by the writer when it takes the wake-up, before it looks at the phase and the count.
  private final AtomicBoolean wakePending = new AtomicBoolean();
  private final AtomicReference<Status> status =
      new AtomicReference<>(new Status(Phase.OPEN, Optional.empty()));
  private final AtomicInteger sidesStillDraining = new AtomicInteger(2);
  private final AtomicReference<ScheduledFuture<?>> drainDeadline = new AtomicReference<>();
  // Messages with the handler or with work that runs later, each until its answer is queued. A
  // draining writer does not end the output before there are none.
  private final AtomicInteger inHand = new AtomicInteger();
  private final AtomicBoolean workEnded = new AtomicBoolean();
  // One for each message that is worked on later, until the writer takes its answer or until it
  // ends without one. So the answers of such work can't fill the queue.
  private final Semaphore permits;
  // When a frame was last queued, by any thread. Two at once may store the earlier time last, which
  // only makes an echo go out a moment sooner than needed.
  private volatile long lastQueuedAt = System.nanoTime();
  // Touched by the reader thread only.
  private int faultsInARow;

  Connection(
      long id,
      Socket socket,
      ConnectionLimits limits,
      MessageHandler handler,
      WriteWatchdog watchdog,
      CloseListener listener)
      throws IOException {
    this(
        id,
        socket,
        limits,
        handler,
        watchdog,
        listener,
        new ArrayBlockingQueue<>(queueSlots(limits)));
  }

  /**
   * @param outbound an empty queue with room for the frames and the wake-ups, which a test can stop
   *     in the middle of a send
   */
  Connection(
      long id,
      Socket socket,
      ConnectionLimits limits,
      MessageHandler handler,
      WriteWatchdog watchdog,
      CloseListener listener,
      BlockingQueue<Outbound> outbound)
      throws IOException {
    this.id = id;
    this.socket = socket;
    this.limits = limits;
    this.handler = handler;
    this.watchdog = watchdog;
    this.listener = listener;
    this.frameReader = FrameReader.of(socket, limits.frameLimits());
    this.frameWriter = new FrameWriter(socket.getOutputStream(), limits.frameLimits());
    this.outbound = outbound;
    this.permits = new Semaphore(limits.maxInHand());
  }

  /** The length of the outbound queue: the frames, the answers of later work and the wake-ups. */
  static int queueSlots(ConnectionLimits limits) {
    return limits.outboundQueueFrames() + limits.maxInHand() + WAKE_WRITER_SLOTS;
  }

  /** Starts the two threads. */
  void start(ConnectionThreads threads) {
    threads.start(() -> run("reader", () -> read(threads)));
    threads.startWriter(() -> run("writer", this::write));
  }

  boolean isClosed() {
    return phase() == Phase.CLOSED;
  }

  /** Messages with the handler, or worked on later, whose answers are not yet queued. */
  int messagesInHand() {
    return inHand.get();
  }

  /** How many more messages can be worked on later before the reader stops. */
  int freePermits() {
    return permits.availablePermits();
  }

  /** Whether the reader has stopped because every permit is taken. */
  boolean hasWaitingReader() {
    return permits.hasQueuedThreads();
  }

  /** How long nothing has been queued to send, since the start if nothing ever was. */
  long nanosSinceLastSend() {
    return System.nanoTime() - lastQueuedAt;
  }

  /** Frames waiting for the writer, without the answers of later work. */
  int queuedFrames() {
    return queuedFrames.get();
  }

  /**
   * Queues a message, from any thread. Never waits: a full queue means that the peer is not
   * reading, and closes the connection.
   *
   * <p>{@code NOT_SENT} is a promise that the caller may answer {@code 91} on, so the phase is read
   * before the message is queued and never after: once queued, the writer may have it.
   */
  SendResult send(IsoMessage message) {
    byte[] frame = IsoCodec.encode(message);
    return phase() == Phase.OPEN ? enqueue(frame) : SendResult.NOT_SENT;
  }

  /** Set from the moment the connection starts to close. */
  Optional<CloseReason> closeReason() {
    return status.get().reason();
  }

  /**
   * Closes in order: no new message is handled, those in hand are finished and their answers sent
   * with the queued ones, the end of the output is signalled and the peer's input is discarded
   * until it closes. Returns at once; after the drain timeout the socket is closed whatever the
   * state.
   */
  void closeOrderly(CloseReason why) {
    Status open = status.get();
    if (open.phase() != Phase.OPEN
        || !status.compareAndSet(open, new Status(Phase.DRAINING, Optional.of(why)))) {
      return;
    }
    listener.draining(this);
    ScheduledFuture<?> deadline = watchdog.schedule(() -> closeNow(why), limits.drainTimeout());
    drainDeadline.set(deadline);
    if (phase() == Phase.CLOSED) {
      // Closed before the deadline was stored, so closeNow could not cancel it.
      deadline.cancel(false);
    }
    wakeWriter();
  }

  /** Closes the socket at once, which makes both threads fail out of their socket calls. */
  void closeNow(CloseReason why) {
    Status before =
        status.getAndUpdate(s ->
            s.phase() == Phase.CLOSED
                ? s
                : new Status(Phase.CLOSED, s.reason().or(() -> Optional.of(why))));
    if (before.phase() == Phase.CLOSED) {
      return;
    }
    try {
      socket.close();
    } catch (IOException e) {
      // Nothing is left to do with the socket; the connection still ends.
      LOG.log(WARNING, "event=close_failed conn=" + id + " error=" + e.getClass().getSimpleName());
    } finally {
      ScheduledFuture<?> deadline = drainDeadline.get();
      if (deadline != null) {
        deadline.cancel(false);
      }
      dropQueued();
      // Whatever is pending: the wake-up may just have been dropped with the rest.
      offerWakeUp();
      LOG.log(
          INFO,
          "event=disconnect conn="
              + id
              + " reason="
              + before.reason().orElse(why).name().toLowerCase(Locale.ROOT));
      // Before closed(), so that whoever sees that the connection is gone finds its place free.
      endWorkIfDone();
      listener.closed(this);
    }
  }

  /** The journal says that these answers were given, so the log has to say that they were not. */
  private void dropQueued() {
    List<Outbound> left = new ArrayList<>();
    outbound.drainTo(left);
    left.forEach(entry -> entry.late().ifPresent(this::logDropped));
  }

  private void logDropped(IsoMessage answer) {
    LOG.log(WARNING, MessageChecks.line("answer_dropped", id, answer));
  }

  /**
   * Called after the phase is CLOSED and after each time that nothing is in hand, so the later of
   * the two finds both. No work starts after that, because a message is counted before the phase is
   * looked at.
   */
  private void endWorkIfDone() {
    if (phase() == Phase.CLOSED && inHand.get() == 0 && workEnded.compareAndSet(false, true)) {
      listener.workEnded(this);
    }
  }

  private Phase phase() {
    return status.get().phase();
  }

  /** Whatever ends a thread, the connection ends with it, unless it is closing in order. */
  private void run(String side, Loop loop) {
    Thread.currentThread().setName("conn-" + id + "-" + side);
    boolean returned = false;
    try {
      loop.run();
      returned = true;
    } catch (FrameException e) {
      closeNow(reasonFor(e));
      returned = true;
    } catch (IOException e) {
      // Also what a thread gets when another one has closed the socket.
      closeNow(CloseReason.IO_ERROR);
      returned = true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      closeNow(CloseReason.SHUTDOWN);
      returned = true;
    } catch (RuntimeException e) {
      logBug(e);
      closeNow(CloseReason.BUG);
      returned = true;
    } finally {
      if (!returned) {
        // An Error; the thread's uncaught-exception handler reports it.
        LOG.log(ERROR, "event=bug conn=" + id + " error=thread_died");
        closeNow(CloseReason.BUG);
      }
    }
  }

  private void read(ConnectionThreads threads) throws IOException, InterruptedException {
    handleFrames(threads);
    // The peer has ended its output, unless the connection was closing before. It may still read,
    // so it gets the answers of the messages in hand.
    closeOrderly(CloseReason.PEER_CLOSED);
    if (phase() == Phase.DRAINING) {
      discardInput();
      finishedDraining();
    }
  }

  private void handleFrames(ConnectionThreads threads) throws IOException, InterruptedException {
    while (phase() == Phase.OPEN) {
      Optional<byte[]> frame;
      try {
        frame = frameReader.next(limits.idleTimeout());
      } catch (FrameException e) {
        if (phase() == Phase.DRAINING) {
          // A bad frame no longer matters, and closing now could lose the queued answers.
          return;
        }
        throw e;
      }
      if (frame.isEmpty() || phase() != Phase.OPEN) {
        return;
      }
      handle(frame.get(), threads);
    }
  }

  private void handle(byte[] body, ConnectionThreads threads) throws InterruptedException {
    inHand.incrementAndGet();
    boolean goesOn = false;
    try {
      // Counted first, checked second: a draining writer either sees the count or this sees the
      // phase.
      if (phase() == Phase.OPEN) {
        goesOn = apply(handler.handle(id, IsoCodec.decode(body)), threads);
      }
    } finally {
      if (!goesOn) {
        messageDone();
      }
    }
  }

  /** The answer of a message is queued by now, or there is none. */
  private void messageDone() {
    if (inHand.decrementAndGet() == 0) {
      if (phase() == Phase.DRAINING) {
        wakeWriter();
      }
      endWorkIfDone();
    }
  }

  /**
   * @return true if the message is worked on by another thread, which will then count it as done
   */
  private boolean apply(MessageHandler.Outcome outcome, ConnectionThreads threads)
      throws InterruptedException {
    if (phase() == Phase.CLOSED) {
      return false;
    }
    return switch (outcome) {
      case MessageHandler.Outcome.Done(Optional<IsoMessage> answer, var effect) -> {
        // Not send(): while draining, the answer of a message in hand still goes out.
        answer.ifPresent(message -> enqueue(IsoCodec.encode(message)));
        count(effect);
        yield false;
      }
      case MessageHandler.Outcome.Later(MessageHandler.Work work, var effect) -> {
        count(effect);
        yield startLater(work, threads);
      }
    };
  }

  private boolean startLater(MessageHandler.Work work, ConnectionThreads threads)
      throws InterruptedException {
    boolean started = false;
    if (takePermit()) {
      try {
        threads.startWork(() -> workOn(work));
        started = true;
      } catch (RejectedExecutionException e) {
        // Only when a shutdown was cut short. The message is dropped below like any other then.
        LOG.log(DEBUG, "event=no_more_work conn=" + id);
      } finally {
        if (!started) {
          permits.release();
        }
      }
    }
    if (!started) {
      // Nothing was stored or sent for it, so the sender may try again.
      LOG.log(WARNING, "event=request_dropped conn=" + id + " reason=closing");
    }
    return started;
  }

  /**
   * Waits until fewer than the allowed number of messages are in hand. Meanwhile nothing is read,
   * which passes the pressure back to the peer.
   *
   * @return false if the connection is closing, or closes because no work ever ends
   */
  private boolean takePermit() throws InterruptedException {
    long deadline = System.nanoTime() + limits.inHandWait().toNanos();
    while (phase() == Phase.OPEN) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        LOG.log(ERROR, "event=bug conn=" + id + " error=handlers_stuck");
        closeNow(CloseReason.BUG);
        return false;
      }
      if (permits.tryAcquire(Math.min(left, limits.queuePoll().toNanos()), NANOSECONDS)) {
        if (phase() == Phase.OPEN) {
          return true;
        }
        // The close began during the wait. Work that starts now might not end in time.
        permits.release();
      }
    }
    return false;
  }

  /** On a thread of its own. Whatever happens, the permit comes back and the message is done. */
  private void workOn(MessageHandler.Work work) {
    Thread.currentThread().setName("conn-" + id + "-work");
    boolean withTheWriter = false;
    try {
      Optional<IsoMessage> answer = work.run();
      withTheWriter = answer.isPresent() && queueLateAnswer(answer.get());
    } catch (InterruptedException e) {
      // Shutdown. The work says in the log what it left behind.
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      // The connection is not to blame, and other messages are in hand on it.
      logBug(e);
    } finally {
      if (!withTheWriter) {
        permits.release();
      }
      messageDone();
    }
  }

  /**
   * @return true if the answer was queued, and the writer or a close has it now
   */
  private boolean queueLateAnswer(IsoMessage answer) {
    Outbound entry =
        new Outbound(Optional.of(IsoCodec.encode(answer)), /* late= */ Optional.of(answer));
    if (phase() == Phase.CLOSED) {
      logDropped(answer);
      return false;
    }
    if (!outbound.offer(entry)) {
      // Each entry of this kind holds a permit, and the queue has room for as many.
      throw new IllegalStateException("no room for an answer that holds a permit");
    }
    lastQueuedAt = System.nanoTime();
    // A close may have emptied the queue just before the offer. Nobody else looks into it then.
    if (phase() == Phase.CLOSED && outbound.remove(entry)) {
      logDropped(answer);
      return false;
    }
    return true;
  }

  private void count(MessageHandler.FaultEffect effect) {
    switch (effect) {
      case ADD -> {
        faultsInARow++;
        if (faultsInARow >= limits.maxFaultsInARow()) {
          // The last answer is queued by now, so the orderly close still sends it.
          LOG.log(WARNING, "event=fault_limit conn=" + id + " faults=" + faultsInARow);
          closeOrderly(CloseReason.FAULT_LIMIT);
        }
      }
      case RESET -> faultsInARow = 0;
      case NONE -> {}
    }
  }

  private SendResult enqueue(byte[] frame) {
    Outbound entry = new Outbound(Optional.of(frame), /* late= */ Optional.empty());
    if (queuedFrames.incrementAndGet() > limits.outboundQueueFrames() || !outbound.offer(entry)) {
      queuedFrames.decrementAndGet();
      LOG.log(WARNING, "event=outbound_full conn=" + id);
      closeNow(CloseReason.OUTBOUND_FULL);
      return SendResult.NOT_SENT;
    }
    lastQueuedAt = System.nanoTime();
    return SendResult.MAYBE_SENT;
  }

  private void wakeWriter() {
    if (wakePending.compareAndSet(false, true)) {
      offerWakeUp();
    }
  }

  private void offerWakeUp() {
    // It can only be refused by a queue that holds something, and then the writer
    // is not waiting.
    boolean offered = outbound.offer(WAKE_WRITER);
    if (!offered) {
      LOG.log(DEBUG, "event=wake_not_needed conn=" + id);
    }
  }

  /** Reading on until the peer closes keeps TCP from resetting over unread data. */
  private void discardInput() throws IOException {
    socket.setSoTimeout(Math.toIntExact(limits.drainTimeout().toMillis()));
    InputStream in = socket.getInputStream();
    byte[] discarded = new byte[DISCARD_BYTES];
    int count;
    do {
      count = in.read(discarded);
    } while (count >= 0);
  }

  private void write() throws IOException, InterruptedException {
    while (phase() != Phase.CLOSED) {
      boolean draining = phase() == Phase.DRAINING;
      // Read before the poll: once no message is in hand, every answer is already in the queue.
      boolean done = draining && inHand.get() == 0;
      Outbound entry =
          done ? outbound.poll() : outbound.poll(limits.queuePoll().toNanos(), NANOSECONDS);
      if (entry != null) {
        take(entry);
      } else if (done) {
        socket.shutdownOutput();
        finishedDraining();
        return;
      }
    }
  }

  private void take(Outbound entry) throws IOException {
    if (entry.frame().isEmpty()) {
      wakePending.set(false);
      return;
    }
    if (entry.late().isPresent()) {
      permits.release();
    } else {
      queuedFrames.decrementAndGet();
    }
    boolean written = false;
    try {
      writeWatched(entry.frame().get());
      written = true;
    } finally {
      if (!written) {
        entry.late().ifPresent(this::logDropped);
      }
    }
  }

  private void writeWatched(byte[] frame) throws IOException {
    WriteWatchdog.Watch watch = watchdog.watch(this::writeTookTooLong);
    try {
      frameWriter.write(frame);
    } finally {
      watch.finished();
    }
  }

  private void writeTookTooLong() {
    LOG.log(WARNING, "event=write_timeout conn=" + id);
    closeNow(CloseReason.WRITE_TIMEOUT);
  }

  /** The socket closes when the last answer is out and the peer has closed, in either order. */
  private void finishedDraining() {
    if (sidesStillDraining.decrementAndGet() == 0) {
      // The reason of the orderly close is kept.
      closeNow(CloseReason.PEER_CLOSED);
    }
  }

  private CloseReason reasonFor(FrameException e) {
    CloseReason reason =
        switch (e) {
          case FrameException.BadLength bad -> {
            LOG.log(WARNING, "event=bad_length conn=" + id + " length=" + bad.length());
            yield CloseReason.BAD_LENGTH;
          }
          case FrameException.Truncated truncated -> {
            LOG.log(WARNING, "event=truncated_frame conn=" + id);
            yield CloseReason.TRUNCATED_FRAME;
          }
          case FrameException.Timeout timeout -> {
            if (!timeout.insideFrame()) {
              yield CloseReason.IDLE_TIMEOUT;
            }
            LOG.log(WARNING, "event=frame_timeout conn=" + id);
            yield CloseReason.FRAME_TIMEOUT;
          }
        };
    return reason;
  }

  /** Without the exception's message, which could quote data from the peer. */
  private void logBug(RuntimeException e) {
    String stack =
        Arrays.stream(e.getStackTrace())
            .limit(LOGGED_STACK_FRAMES)
            .map(StackTraceElement::toString)
            .collect(Collectors.joining("; "));
    LOG.log(ERROR, "event=bug conn=" + id + " error=" + e.getClass().getName() + " at=" + stack);
  }
}
