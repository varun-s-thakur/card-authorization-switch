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
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * One connected socket, to an acquirer or to an issuer, with a reader thread, a writer thread and a
 * bounded queue between them. See docs/design.md section 15, and {@link ConnectionThreads} for what
 * kind of thread each is.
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

  /** Told when the connection ends. Both calls must return at once. */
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
  }

  private enum Phase {
    OPEN,
    /** Closing in order: nothing more is handled, the queue is emptied, input is discarded. */
    DRAINING,
    CLOSED
  }

  private record Status(Phase phase, Optional<CloseReason> reason) {}

  /** The loop of one of the two threads. */
  @FunctionalInterface
  private interface Loop {
    void run() throws IOException, InterruptedException;
  }

  private static final System.Logger LOG = System.getLogger(Connection.class.getName());
  private static final int DISCARD_BYTES = 1024;
  private static final int LOGGED_STACK_FRAMES = 8;

  /** An empty entry in the queue: it makes the writer look at the phase at once. */
  private static final byte[] WAKE_WRITER = new byte[0];

  /**
   * Room in the queue beyond the frames. A connection starts to drain once, has one message in hand
   * then, and closes once, so it never holds more wake-ups than this.
   */
  private static final int WAKE_WRITER_SLOTS = 3;

  private final long id;
  private final Socket socket;
  private final ConnectionLimits limits;
  private final MessageHandler handler;
  private final WriteWatchdog watchdog;
  private final CloseListener listener;
  private final FrameReader frameReader;
  private final FrameWriter frameWriter;
  // Frames and wake-ups. The frames are counted apart, so that a wake-up never takes the place of
  // one: with more than the configured number waiting, the connection closes.
  private final BlockingQueue<byte[]> outbound;
  private final AtomicInteger queuedFrames = new AtomicInteger();
  private final AtomicReference<Status> status =
      new AtomicReference<>(new Status(Phase.OPEN, Optional.empty()));
  private final AtomicInteger sidesStillDraining = new AtomicInteger(2);
  private final AtomicReference<ScheduledFuture<?>> drainDeadline = new AtomicReference<>();
  // Set while the reader has a message with the handler and until its answer is
  // queued. A draining
  // writer does not end the output before that.
  private volatile boolean handling;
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
        new ArrayBlockingQueue<>(limits.outboundQueueFrames() + WAKE_WRITER_SLOTS));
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
      BlockingQueue<byte[]> outbound)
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
  }

  /** Starts the two threads. */
  void start(ConnectionThreads threads) {
    threads.start(() -> run("reader", this::read));
    threads.startWriter(() -> run("writer", this::write));
  }

  boolean isClosed() {
    return phase() == Phase.CLOSED;
  }

  /** True while a message is with the handler or its answer is not yet queued. */
  boolean isHandling() {
    return handling;
  }

  /** How long nothing has been queued to send, since the start if nothing ever was. */
  long nanosSinceLastSend() {
    return System.nanoTime() - lastQueuedAt;
  }

  /** Frames waiting for the writer. */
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
   * Closes in order: no new message is handled, the one in hand is finished and its answer sent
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
      outbound.clear();
      wakeWriter();
      LOG.log(
          INFO,
          "event=disconnect conn="
              + id
              + " reason="
              + before.reason().orElse(why).name().toLowerCase(Locale.ROOT));
      listener.closed(this);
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

  private void read() throws IOException {
    handleFrames();
    if (phase() == Phase.DRAINING) {
      discardInput();
      finishedDraining();
    } else {
      closeNow(CloseReason.PEER_CLOSED);
    }
  }

  private void handleFrames() throws IOException {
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
      handle(frame.get());
    }
  }

  private void handle(byte[] body) {
    handling = true;
    try {
      // Set first, checked second: a draining writer either sees the flag or this
      // sees the phase.
      if (phase() == Phase.OPEN) {
        apply(handler.handle(id, IsoCodec.decode(body)));
      }
    } finally {
      handling = false;
      if (phase() == Phase.DRAINING) {
        wakeWriter();
      }
    }
  }

  private void apply(MessageHandler.Outcome outcome) {
    if (phase() == Phase.CLOSED) {
      return;
    }
    // Not send(): while draining, the answer of the message in hand still goes out.
    outcome.answer().ifPresent(answer -> enqueue(IsoCodec.encode(answer)));
    switch (outcome.effect()) {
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
    if (queuedFrames.incrementAndGet() > limits.outboundQueueFrames() || !outbound.offer(frame)) {
      queuedFrames.decrementAndGet();
      LOG.log(WARNING, "event=outbound_full conn=" + id);
      closeNow(CloseReason.OUTBOUND_FULL);
      return SendResult.NOT_SENT;
    }
    lastQueuedAt = System.nanoTime();
    return SendResult.MAYBE_SENT;
  }

  private void wakeWriter() {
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
      // Read before the poll: once no message is in hand, its answer is already in
      // the queue.
      boolean done = draining && !handling;
      byte[] frame =
          done ? outbound.poll() : outbound.poll(limits.queuePoll().toNanos(), NANOSECONDS);
      if (frame != null) {
        if (frame.length > 0) {
          queuedFrames.decrementAndGet();
          writeWatched(frame);
        }
      } else if (done) {
        socket.shutdownOutput();
        finishedDraining();
        return;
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
