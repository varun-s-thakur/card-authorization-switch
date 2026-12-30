package cardswitch.admin;

/**
 * An error as RFC 9457. Our own type and not Spring's, which adds the path of the request: that can
 * hold what someone pasted by mistake.
 */
record Problem(String type, String title, int status, String detail) {

  static final String MEDIA_TYPE = "application/problem+json";

  static Problem of(int status, String title, String detail) {
    return new Problem("about:blank", title, status, detail);
  }

  /** For the parts that run before Spring picks a converter. Only for texts of our own. */
  String json() {
    return "{\"type\":\"%s\",\"title\":\"%s\",\"status\":%d,\"detail\":\"%s\"}"
        .formatted(type, title, status, detail);
  }
}
