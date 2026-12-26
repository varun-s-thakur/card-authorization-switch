package cardswitch.server;

import static cardswitch.server.ConnectionLimits.requireDuration;
import static cardswitch.server.ConnectionLimits.requirePositive;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.server.journal.Journal;
import cardswitch.server.journal.SweepResult;
import java.time.Duration;

/**
 * Finishes the authorizations that nobody works on any more: after a crash, a stop or a failed
 * update their rows still say {@code FORWARDED}. It times them out, which queues their reversals
 * (docs/design.md section 34). The acquirer is told nothing: its connection is gone, or its handler
 * has given up.
 */
final class JournalSweep implements AutoCloseable {

  /**
   * How often and how much. The defaults are those of docs/design.md section 19.
   *
   * @param pause the wait between two looks, unless the last one found as many as it may
   * @param age how long a row has to be {@code FORWARDED}. Longer than a handler can take; if it
   *     were too short, the handler would lose the row and send nothing
   * @param mostRows how many rows one statement may change
   */
  record Limits(Duration pause, Duration age, int mostRows) {

    static final Limits DEFAULTS = new Limits(Duration.ofSeconds(10), Duration.ofSeconds(60), 100);

    Limits {
      requireDuration(pause, "pause");
      requireDuration(age, "age");
      requirePositive(mostRows, "mostRows");
    }
  }

  private static final System.Logger LOG = System.getLogger(JournalSweep.class.getName());

  /**
   * How long {@link #close()} waits for the thread. An interrupt ends its pause but not a running
   * statement, which takes milliseconds unless the database is slow. The pool's close ends that.
   */
  private static final Duration STOP_WAIT = Duration.ofMillis(500);

  private final Journal journal;
  private final Limits limits;
  private final Thread thread;

  private JournalSweep(Journal journal, Limits limits) {
    this.journal = journal;
    this.limits = limits;
    this.thread = Thread.ofPlatform().daemon(true).name("journal-sweep").unstarted(this::run);
  }

  /** Starts the thread, whose first look is at once, and returns. */
  static JournalSweep start(Journal journal, Limits limits) {
    JournalSweep sweep = new JournalSweep(journal, limits);
    sweep.thread.start();
    return sweep;
  }

  /**
   * Ends the thread and waits for it, for a limited time. What it has not got to is found after the
   * next start.
   */
  @Override
  public void close() {
    thread.interrupt();
    try {
      if (!thread.join(STOP_WAIT)) {
        LOG.log(WARNING, "event=sweep_still_running");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** True once the thread has ended. */
  boolean isTerminated() {
    return !thread.isAlive();
  }

  private void run() {
    try {
      // The flag too, for a stop between two looks without a pause.
      while (!Thread.currentThread().isInterrupted()) {
        if (!foundAsManyAsItMay()) {
          Thread.sleep(limits.pause());
        }
      }
    } catch (InterruptedException e) {
      // The stop. Every look is one statement, so nothing is half done.
      Thread.currentThread().interrupt();
    }
  }

  /** One look. True if there may be more to do at once. */
  private boolean foundAsManyAsItMay() {
    try {
      return switch (journal.timeOutLeftOver(limits.age(), limits.mostRows())) {
        case SweepResult.Swept(int rows) -> {
          if (rows > 0) {
            LOG.log(WARNING, "event=recovered count=" + rows);
          }
          yield rows == limits.mostRows();
        }
        // It is in the log already.
        case SweepResult.Failed _ -> false;
      };
    } catch (RuntimeException | Error e) {
      // Nobody starts this thread again, and rows would stay unfinished until a restart.
      logFault(e);
      return false;
    }
  }

  private static void logFault(Throwable fault) {
    try {
      LOG.log(ERROR, "event=bug thread=journal-sweep error=" + fault.getClass().getName());
    } catch (RuntimeException | Error _) {
      // Out of memory, most likely. The thread matters more than the line.
    }
  }
}
