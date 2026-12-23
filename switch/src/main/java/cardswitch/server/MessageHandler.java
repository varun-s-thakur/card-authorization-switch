package cardswitch.server;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.IsoMessage;
import java.util.Objects;
import java.util.Optional;

/**
 * Decides what to do with a message that arrived in a complete frame. In milestone 1 it runs on the
 * connection's reader thread, so it must not block. One handler serves all connections at once.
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

  /**
   * What the connection does next.
   *
   * @param answer the message to send, if any
   * @param effect what this message does to the fault count
   */
  record Outcome(Optional<IsoMessage> answer, FaultEffect effect) {
    public Outcome {
      Objects.requireNonNull(answer, "answer");
      Objects.requireNonNull(effect, "effect");
    }

    public static Outcome answer(IsoMessage message, FaultEffect effect) {
      return new Outcome(Optional.of(message), effect);
    }

    public static Outcome noAnswer(FaultEffect effect) {
      return new Outcome(Optional.empty(), effect);
    }
  }
}
