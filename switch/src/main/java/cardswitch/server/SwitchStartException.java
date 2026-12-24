package cardswitch.server;

/** The switch can't start. The message says why and is safe to print; the cause may not be. */
final class SwitchStartException extends Exception {

  private static final long serialVersionUID = 1L;

  SwitchStartException(String reason, Throwable cause) {
    super(reason, cause);
  }
}
