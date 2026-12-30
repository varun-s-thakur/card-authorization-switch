package cardswitch.admin;

/** A request that is wrong. The message names the parameter and never what was sent. */
final class BadRequest extends RuntimeException {

  private static final long serialVersionUID = 1;

  BadRequest(String detail) {
    super(detail, null, false, false);
  }

  static BadRequest of(String parameter) {
    return new BadRequest("The parameter " + parameter + " is not valid.");
  }
}
