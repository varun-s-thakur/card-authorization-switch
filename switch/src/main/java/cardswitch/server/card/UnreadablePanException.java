package cardswitch.server.card;

/** A stored card number that can't be decrypted. The message never holds any part of it. */
public final class UnreadablePanException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  UnreadablePanException(String reason, Throwable cause) {
    super("a stored card number can't be read: " + reason, cause);
  }
}
