package cardswitch.admin;

/** No transaction has the id that was asked for. */
final class NotFound extends RuntimeException {

  private static final long serialVersionUID = 1;

  NotFound() {
    super(null, null, false, false);
  }
}
