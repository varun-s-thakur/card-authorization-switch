package cardswitch.admin;

import static java.lang.System.Logger.Level.ERROR;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.context.SmartLifecycle;

/**
 * The open streams and the one thread that reads for them (docs/design.md section 46).
 *
 * <p>The reader reads once for all, keeps the newest snapshot and wakes the streams. Each stream
 * writes on the thread of its own request, so one that does not read holds up no other. Nothing
 * queues up: a slow stream finds the newest snapshot, and the older ones are gone. The server's
 * write timeout ends a stream that takes nothing for 5 s.
 *
 * <p>With no stream the reader rests. As a lifecycle bean of the last phase it stops before the web
 * server does, which would else wait for the streams to end.
 *
 * <p>Lock order: there is one lock, and it is never held over a read or a write.
 */
final class Streams implements SmartLifecycle {

  static final int MOST = 20;

  private static final System.Logger LOG = System.getLogger(Streams.class.getName());

  // A stream that hears nothing for this long ends, and its caller connects again.
  private static final Duration SILENCE = Duration.ofSeconds(30);
  private static final Duration RESTING = Duration.ofMinutes(1);
  // Longer than a read can take.
  private static final Duration STOP_WAIT = Duration.ofSeconds(10);

  private final Supplier<byte[]> snapshots;
  private final Supplier<byte[]> histories;
  private final Duration interval;
  private final Duration silence;

  private final ReentrantLock lock = new ReentrantLock();
  // For the reader and the streams alike: every change wakes all, and there are 21 at most.
  private final Condition changed = lock.newCondition();

  // All below are guarded by the lock.
  private Thread reader;
  private boolean stopped = true;
  private int open;
  // Streams that have not had their history.
  private int waiting;
  private byte[] latest;
  private long number;
  // Of the running interval only; null if no stream asked for it.
  private byte[] history;
  private boolean historyRead;

  /**
   * @param snapshots gives the whole event, as sent
   * @param histories the same for the first event of a stream
   */
  Streams(Supplier<byte[]> snapshots, Supplier<byte[]> histories, Duration interval) {
    this(snapshots, histories, interval, SILENCE);
  }

  /**
   * @param silence how long a stream waits for an event before it ends
   */
  Streams(
      Supplier<byte[]> snapshots, Supplier<byte[]> histories, Duration interval, Duration silence) {
    this.snapshots = snapshots;
    this.histories = histories;
    this.interval = interval;
    this.silence = silence;
  }

  /** One server-sent event. {@code json} must be one line, which a JSON mapper gives. */
  static byte[] event(String name, byte[] json) {
    ByteArrayOutputStream event = new ByteArrayOutputStream(json.length + 32);
    event.writeBytes(("event: " + name + "\ndata: ").getBytes(UTF_8));
    event.writeBytes(json);
    event.writeBytes("\n\n".getBytes(UTF_8));
    return event.toByteArray();
  }

  /** A place for one more stream, or empty if all are taken or it is shutting down. */
  Optional<Feed> open() {
    lock.lock();
    try {
      if (stopped || open == MOST) {
        return Optional.empty();
      }
      // Made before it is counted: nobody would give the place back if this ran out of memory.
      Optional<Feed> place = Optional.of(new Feed());
      open++;
      waiting++;
      changed.signalAll();
      return place;
    } finally {
      lock.unlock();
    }
  }

  int count() {
    lock.lock();
    try {
      return open;
    } finally {
      lock.unlock();
    }
  }

  /** The events of one stream. Used by one thread, which closes it. */
  final class Feed implements AutoCloseable {

    // Guarded by the lock of the streams.
    private boolean started;
    private boolean closed;
    private long sent;

    /**
     * Waits for what comes next: at first the history with a snapshot, after that each new
     * snapshot.
     *
     * @return null when the stream is to end
     */
    byte[] next() {
      lock.lock();
      try {
        long left = silence.toNanos();
        while (!stopped && !closed) {
          if (!started && history != null && latest != null) {
            started = true;
            waiting--;
            sent = number;
            return joined(history, latest);
          }
          // No latest after a read that failed: the next one gives a new number.
          if (started && latest != null && sent != number) {
            sent = number;
            return latest;
          }
          if (left <= 0) {
            return null;
          }
          left = changed.awaitNanos(left);
        }
        return null;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void close() {
      lock.lock();
      try {
        if (!closed) {
          closed = true;
          open--;
          if (!started) {
            waiting--;
          }
          changed.signalAll();
        }
      } finally {
        lock.unlock();
      }
    }
  }

  private static byte[] joined(byte[] first, byte[] second) {
    byte[] both = new byte[first.length + second.length];
    System.arraycopy(first, 0, both, 0, first.length);
    System.arraycopy(second, 0, both, first.length, second.length);
    return both;
  }

  /** The reader thread. */
  private void read() {
    long next = System.nanoTime();
    lock.lock();
    try {
      while (!stopped) {
        if (open == 0) {
          // Nothing is kept: a later stream would get an old figure as its first.
          latest = null;
          history = null;
          changed.awaitNanos(RESTING.toNanos());
          next = System.nanoTime();
          continue;
        }
        long now = System.nanoTime();
        boolean due = now - next >= 0;
        // A new stream within an interval gets the history read now and the last snapshot.
        if (!due && (waiting == 0 || historyRead || latest == null)) {
          changed.awaitNanos(next - now);
          continue;
        }
        boolean wanted = waiting > 0;
        lock.unlock();
        byte[] readHistory = null;
        byte[] readSnapshot = null;
        try {
          // Each on its own: a history that fails must not take the snapshot with it.
          if (wanted) {
            readHistory = guarded(histories);
          }
          if (due) {
            readSnapshot = guarded(snapshots);
          }
        } finally {
          lock.lock();
        }
        history = readHistory;
        historyRead = wanted;
        if (due) {
          latest = readSnapshot;
          if (readSnapshot != null) {
            number++;
          }
          next += interval.toNanos();
          // After a read longer than the interval the next one is due at once, and only one.
          if (next - System.nanoTime() < 0) {
            next = System.nanoTime();
          }
        }
        changed.signalAll();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Null if the source threw: the reader must go on. After any Error too: nobody starts this thread
   * again, and the streams would stay silent while the port still answers.
   */
  private static byte[] guarded(Supplier<byte[]> source) {
    try {
      return source.get();
    } catch (RuntimeException | Error e) {
      try {
        // The class only, as everywhere.
        LOG.log(ERROR, "event=bug error=" + e.getClass().getName());
      } catch (RuntimeException | Error ignored) {
        // Out of memory, the line can fail as the read did. The reader matters more.
      }
      return null;
    }
  }

  @Override
  public void start() {
    lock.lock();
    try {
      if (stopped) {
        stopped = false;
        reader = Thread.ofVirtual().name("stream-reader").start(this::read);
      }
    } finally {
      lock.unlock();
    }
  }

  /** Ends every stream. */
  @Override
  public void stop() {
    Thread ending;
    lock.lock();
    try {
      stopped = true;
      ending = reader;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
    if (ending != null) {
      try {
        if (!ending.join(STOP_WAIT)) {
          ending.interrupt();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @Override
  public boolean isRunning() {
    lock.lock();
    try {
      return !stopped;
    } finally {
      lock.unlock();
    }
  }
}
