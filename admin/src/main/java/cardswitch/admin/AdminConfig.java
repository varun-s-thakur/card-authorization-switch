package cardswitch.admin;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/**
 * What {@code admin} needs to run. The command line gives where it listens, the environment the
 * rest.
 *
 * @param dbUrl a JDBC URL; the user is always {@code console_reader}
 * @param streamInterval between two snapshots; only a test sets another
 */
record AdminConfig(
    String bind,
    int port,
    String dbUrl,
    String dbPassword,
    URI prometheus,
    Duration streamInterval) {

  /** Prometheus scrapes every 5 s, so more would repeat old figures as new ones. */
  private static final Duration STREAM_INTERVAL = Duration.ofSeconds(5);

  AdminConfig(String bind, int port, String dbUrl, String dbPassword, URI prometheus) {
    this(bind, port, dbUrl, dbPassword, prometheus, STREAM_INTERVAL);
  }

  private static final String DEFAULT_BIND = "127.0.0.1";
  private static final int DEFAULT_PORT = 8080;
  private static final int LAST_PORT = 65_535;

  /**
   * Reads {@code --bind} and {@code --port}, and the variables.
   *
   * @throws IllegalArgumentException with a message for the operator, which holds no value
   */
  static AdminConfig read(String[] args, Map<String, String> environment) {
    String bind = DEFAULT_BIND;
    int port = DEFAULT_PORT;
    for (int i = 0; i < args.length; i += 2) {
      if (i + 1 == args.length) {
        throw new IllegalArgumentException("an option has no value");
      }
      switch (args[i]) {
        case "--bind" -> bind = args[i + 1];
        case "--port" -> port = port(args[i + 1]);
        default -> throw new IllegalArgumentException("unknown option; use --bind and --port");
      }
    }
    return new AdminConfig(
        bind,
        port,
        required(environment, "CONSOLE_DB_URL"),
        required(environment, "CONSOLE_DB_PASSWORD"),
        prometheus(required(environment, "PROMETHEUS_URL")));
  }

  private static int port(String text) {
    if (text.matches("[0-9]{1,5}")) {
      int port = Integer.parseInt(text);
      if (port <= LAST_PORT) {
        return port;
      }
    }
    throw new IllegalArgumentException("--port must be a number from 0 to 65535");
  }

  private static String required(Map<String, String> environment, String name) {
    String value = environment.getOrDefault(name, "");
    if (value.isBlank()) {
      throw new IllegalArgumentException("set " + name);
    }
    return value;
  }

  private static URI prometheus(String text) {
    if (text.matches("https?://[^?#\\s]+")) {
      try {
        URI address = URI.create(text.endsWith("/") ? text.substring(0, text.length() - 1) : text);
        if (address.getHost() != null) {
          return address;
        }
      } catch (IllegalArgumentException e) {
        // Its message repeats the value, which can hold a password.
      }
    }
    throw new IllegalArgumentException("PROMETHEUS_URL must be an http or https address");
  }

  /** Without the password, so that no log can get it from here. */
  @Override
  public String toString() {
    return "AdminConfig[bind=" + bind + ", port=" + port + "]";
  }
}
