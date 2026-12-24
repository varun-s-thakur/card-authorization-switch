package cardswitch.server.journal;

/** The database can't be used, so the switch can't start. */
public final class DatabaseException extends Exception {

  private static final long serialVersionUID = 1L;

  DatabaseException(String reason, Throwable cause) {
    super(reason, cause);
  }
}
