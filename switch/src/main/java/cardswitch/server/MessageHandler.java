package cardswitch.server;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.IsoMessage;
import java.util.Objects;
import java.util.Optional;

/**
 * Decides what to do with a message that arrived in a complete frame. It runs on the connection's
 * reader thread, so it must not block: what has to wait goes into {@link Outcome#later}. One
 * handler serves all connections at once.
 */
@FunctionalInterface
public interface MessageHandler {

  /**
   * Handles one message.
   *
   * @param connectionId the {@code conn} of this connection's log lines
   * @param message what the decoder made of the frame
   */
  Outcome handle(long connectionId, DecodeResult message);

  /** What a message does to the count of faulty messages in a row. */
  enum FaultEffect {
    ADD,
    RESET,
    NONE
  }

  /** The rest of the work on a message, which may block. */
  @FunctionalInterface
  interface Work {

    /**
     * Runs once, on a thread of its own.
     *
     * @return the message to send, if any
     * @throws InterruptedException if it was interrupted at shutdown; then nothing is sent
     */
    Optional<IsoMessage> run() throws InterruptedException;
  }

  /** What the connection does next. */
  sealed interface Outcome {

    /** What this message does to the fault count. It is applied at once, also for later work. */
    FaultEffect effect();

    /**
     * The message is dealt with.
     *
     * @param answer the message to send, if any
     */
    record Done(Optional<IsoMessage> answer, FaultEffect effect) implements Outcome {
      public Done {
        Objects.requireNonNull(answer, "answer");
        Objects.requireNonNull(effect, "effect");
      }
    }

    /** The connection runs the work on another thread and sends its answer. */
    record Later(Work work, FaultEffect effect) implements Outcome {
      public Later {
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(effect, "effect");
      }
    }

    static Outcome answer(IsoMessage message, FaultEffect effect) {
      return new Done(Optional.of(message), effect);
    }

    static Outcome noAnswer(FaultEffect effect) {
      return new Done(Optional.empty(), effect);
    }

    static Outcome later(Work work, FaultEffect effect) {
      return new Later(work, effect);
    }
  }
}
