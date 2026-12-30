package cardswitch.admin;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * What {@code admin} needs to run. The command line gives where it listens and the folder of the
 * built console, the environment the rest.
 *
 * @param dbUrl a JDBC URL; the user is always {@code console_reader}
 * @param streamInterval between two snapshots; only a test sets another
 * @param console the folder with the built console; without one only the API answers
 */
record AdminConfig(
    String bind,
    int port,
    String dbUrl,
    String dbPassword,
    URI prometheus,
    Duration streamInterval,
    Optional<Path> console) {

  /** Prometheus scrapes every 5 s, so more would repeat old figures as new ones. */
  private static final Duration STREAM_INTERVAL = Duration.ofSeconds(5);

  AdminConfig(String bind, int port, String dbUrl, String dbPassword, URI prometheus) {
    this(bind, port, dbUrl, dbPassword, prometheus, STREAM_INTERVAL);
  }

  AdminConfig(
      String bind,
      int port,
      String dbUrl,
      String dbPassword,
      URI prometheus,
      Duration streamInterval) {
    this(bind, port, dbUrl, dbPassword, prometheus, streamInterval, Optional.empty());
  }

  AdminConfig withConsole(Path folder) {
    return new AdminConfig(
        bind, port, dbUrl, dbPassword, prometheus, streamInterval, Optional.of(folder));
  }

  private static final String DEFAULT_BIND = "127.0.0.1";
  private static final int DEFAULT_PORT = 8080;
  private static final int LAST_PORT = 65_535;

  /**
   * Reads {@code --bind}, {@code --port} and {@code --console}, and the variables.
   *
   * @throws IllegalArgumentException with a message for the operator, which holds no value
   */
  static AdminConfig read(String[] args, Map<String, String> environment) {
    String bind = DEFAULT_BIND;
    int port = DEFAULT_PORT;
    Optional<Path> console = Optional.empty();
    for (int i = 0; i < args.length; i += 2) {
      if (i + 1 == args.length) {
        throw new IllegalArgumentException("an option has no value");
      }
      switch (args[i]) {
        case "--bind" -> bind = args[i + 1];
        case "--port" -> port = port(args[i + 1]);
        case "--console" -> console = Optional.of(console(args[i + 1]));
        default ->
            throw new IllegalArgumentException("unknown option; use --bind, --port and --console");
      }
    }
    return new AdminConfig(
        bind,
        port,
        required(environment, "CONSOLE_DB_URL"),
        required(environment, "CONSOLE_DB_PASSWORD"),
        prometheus(required(environment, "PROMETHEUS_URL")),
        STREAM_INTERVAL,
        console);
  }

  private static Path console(String text) {
    try {
      Path folder = Path.of(text);
      if (Files.isRegularFile(folder.resolve("index.html"))) {
        return folder;
      }
    } catch (InvalidPathException e) {
      // Its message repeats the value.
    }
    throw new IllegalArgumentException("--console must name a folder that holds index.html");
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
