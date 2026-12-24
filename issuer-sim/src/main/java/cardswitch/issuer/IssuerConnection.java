package cardswitch.issuer;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.IsoCodec;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * One connection: a virtual thread that reads, and one platform thread that sends each answer when
 * its time has come. No thread sleeps for a slow answer, and a virtual reader with a virtual writer
 * can hang on Windows (lesson L14).
 */
final class IssuerConnection {

  private static final System.Logger LOG = System.getLogger(IssuerConnection.class.getName());

  private final long id;
  private final Socket socket;
  private final IssuerSimConfig config;
  private final Responder responder;
  private final Consumer<IssuerConnection> onClosed;
  private final ScheduledExecutorService sender;
  private final Thread reader;
  // Answers scheduled and not yet sent, at most config.maxWaiting(): one more closes the
  // connection. This is what bounds the sender's queue.
  private final AtomicInteger waiting = new AtomicInteger();
  private final AtomicBoolean closed = new AtomicBoolean();

  IssuerConnection(
      long id,
      Socket socket,
      IssuerSimConfig config,
      Responder responder,
      Consumer<IssuerConnection> onClosed) {
    this.id = id;
    this.socket = socket;
    this.config = config;
    this.responder = responder;
    this.onClosed = onClosed;
    this.sender =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("issuer-sender-" + id).daemon().factory());
    this.reader = Thread.ofVirtual().name("issuer-reader-" + id).unstarted(this::read);
  }

  /** Starts the reader. */
  void start() {
    reader.start();
  }

  /**
   * Closes the socket, which ends a blocked read or write, and drops the answers still waiting.
   * Safe to call from any thread and more than once.
   */
  void close(String reason) {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    try {
      socket.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed conn=" + id + " error=" + e.getClass().getSimpleName());
    }
    sender.shutdownNow();
    LOG.log(INFO, "event=disconnect conn=" + id + " reason=" + reason);
    onClosed.accept(this);
  }

  /** Waits at most {@code wait} for both threads to end. */
  boolean awaitEnd(Duration wait) throws InterruptedException {
    long deadline = System.nanoTime() + wait.toNanos();
    boolean readerEnded = reader.join(wait);
    return sender.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        && readerEnded;
  }

  private void read() {
    String reason = "bug";
    try {
      FrameReader frames = FrameReader.of(socket, config.frameLimits());
      FrameWriter writer = new FrameWriter(socket.getOutputStream(), config.frameLimits());
      while (!closed.get()) {
        Optional<byte[]> frame = frames.next(config.idleTimeout());
        if (frame.isEmpty()) {
          reason = "peer_closed";
          return;
        }
        Optional<Responder.Answer> answer =
            responder.answer(id, IsoCodec.decode(frame.orElseThrow()));
        if (answer.isPresent() && !schedule(writer, answer.orElseThrow())) {
          reason = "too_many_waiting";
          return;
        }
      }
    } catch (IOException e) {
      // Includes the idle limit, a bad frame and our own close.
      reason = e.getClass().getSimpleName();
    } catch (RuntimeException e) {
      // Only the class: a message could repeat what the peer sent.
      LOG.log(ERROR, "event=bug conn=" + id + " error=" + e.getClass().getName());
    } finally {
      close(reason);
    }
  }

  /** False if too many answers are waiting. */
  private boolean schedule(FrameWriter writer, Responder.Answer answer) {
    if (waiting.get() >= config.maxWaiting()) {
      LOG.log(WARNING, "event=too_many_waiting conn=" + id);
      return false;
    }
    // Only this thread adds, so the count can't pass the cap between the check and here.
    waiting.incrementAndGet();
    byte[] bytes = IsoCodec.encode(answer.message());
    try {
      var _ =
          sender.schedule(
              () -> send(writer, bytes), answer.delay().toNanos(), TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      // Closed in the meantime: there is nobody left to answer.
      waiting.decrementAndGet();
    }
    return true;
  }

  private void send(FrameWriter writer, byte[] bytes) {
    try {
      writer.write(bytes);
    } catch (IOException e) {
      close("write_failed");
    } catch (RuntimeException e) {
      // The scheduler would keep it to itself, and the answer would be lost without a word.
      LOG.log(ERROR, "event=bug conn=" + id + " error=" + e.getClass().getName());
      close("bug");
    } finally {
      waiting.decrementAndGet();
    }
  }
}
