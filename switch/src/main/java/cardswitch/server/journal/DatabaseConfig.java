package cardswitch.server.journal;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.postgresql.Driver;

/**
 * Where the database is and the limits of docs/design.md section 23. {@link Database} sets the
 * limits itself, so nothing in the URL can lift them.
 *
 * @param url {@code jdbc:postgresql://host:port/database}
 * @param poolSize connections, all kept open
 * @param connectionWait how long a step waits for a free connection
 * @param statementTimeout the server cancels a statement after this
 * @param lockTimeout the server gives up waiting for a lock after this
 * @param socketTimeout the driver closes a connection that is silent for this long; longer than the
 *     statement timeout, so that a slow statement ends with a certain answer
 * @param connectTimeout how long opening the TCP connection may take
 * @param maxLifetime a connection older than this is replaced
 * @param migrationSocketTimeout takes the place of the socket and the statement timeout while
 *     migrating
 */
public record DatabaseConfig(
    String url,
    String user,
    String password,
    int poolSize,
    Duration connectionWait,
    Duration statementTimeout,
    Duration lockTimeout,
    Duration socketTimeout,
    Duration connectTimeout,
    Duration maxLifetime,
    Duration migrationSocketTimeout) {

  /** HikariCP refuses a shorter wait. */
  private static final Duration SHORTEST_WAIT = Duration.ofMillis(250);

  /** HikariCP replaces a shorter lifetime by its own default. */
  private static final Duration SHORTEST_LIFETIME = Duration.ofSeconds(30);

  private static final Duration LONGEST = Duration.ofDays(1);

  /**
   * What must hold before the driver sees the URL. It logs a URL with no {@code /} after the host
   * or with a second one, and what it takes for a port, which can be the password of a {@code
   * user:password@host}. Several hosts and an IPv6 address in brackets are allowed, as the driver
   * allows them.
   */
  private static final Pattern SAFE_TO_PARSE =
      Pattern.compile(
          "jdbc:postgresql://HOST(,HOST)*/[^/?]*([?].*)?"
              .replace("HOST", "([^/?@:,\\[\\]]*|\\[[^/?@\\]]*])(:[0-9]{1,5})?"));

  public DatabaseConfig {
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(password, "password");
    if (!SAFE_TO_PARSE.matcher(url).matches() || Driver.parseURL(url, null) == null) {
      // The value is not repeated: a URL can hold a password.
      throw new IllegalArgumentException("DB_URL must be jdbc:postgresql://host:port/database");
    }
    if (poolSize < 1) {
      throw new IllegalArgumentException("poolSize must be at least 1");
    }
    requireAtLeast(connectionWait, SHORTEST_WAIT, "connectionWait");
    requireAtLeast(statementTimeout, Duration.ofMillis(1), "statementTimeout");
    requireAtLeast(lockTimeout, Duration.ofMillis(1), "lockTimeout");
    requireWholeSeconds(socketTimeout, "socketTimeout");
    requireWholeSeconds(connectTimeout, "connectTimeout");
    requireWholeSeconds(migrationSocketTimeout, "migrationSocketTimeout");
    requireAtLeast(maxLifetime, SHORTEST_LIFETIME, "maxLifetime");
    if (socketTimeout.compareTo(statementTimeout) <= 0) {
      throw new IllegalArgumentException("socketTimeout must be longer than statementTimeout");
    }
  }

  /**
   * Reads {@code DB_URL}, {@code DB_USER} and {@code DB_PASSWORD}; the limits are the defaults.
   *
   * @throws IllegalArgumentException if one is missing. The message names it and holds no value.
   */
  public static DatabaseConfig fromEnvironment(Map<String, String> environment) {
    return builder(
            required(environment, "DB_URL"),
            required(environment, "DB_USER"),
            required(environment, "DB_PASSWORD"))
        .build();
  }

  public static Builder builder(String url, String user, String password) {
    return new Builder(url, user, password);
  }

  /** Without the password and the URL, which can hold one too. */
  @Override
  public String toString() {
    return "DatabaseConfig[user=" + user + ", poolSize=" + poolSize + "]";
  }

  private static String required(Map<String, String> environment, String name) {
    String value = environment.getOrDefault(name, "");
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " is not set");
    }
    return value;
  }

  private static void requireAtLeast(Duration value, Duration least, String name) {
    if (value.compareTo(least) < 0 || value.compareTo(LONGEST) > 0) {
      throw new IllegalArgumentException(name + " must be from " + least + " to " + LONGEST);
    }
  }

  /** The driver takes these in seconds, and 0 would mean "wait for ever". */
  private static void requireWholeSeconds(Duration value, String name) {
    requireAtLeast(value, Duration.ofSeconds(1), name);
    if (!value.equals(Duration.ofSeconds(value.toSeconds()))) {
      throw new IllegalArgumentException(name + " must be whole seconds");
    }
  }

  /** Starts from the defaults. */
  public static final class Builder {

    private final String url;
    private final String user;
    private final String password;
    // Measured, not guessed: docs/design.md section 23.
    private int poolSize = 30;
    private Duration connectionWait = Duration.ofSeconds(1);
    private Duration statementTimeout = Duration.ofSeconds(2);
    private Duration lockTimeout = Duration.ofSeconds(1);
    private Duration socketTimeout = Duration.ofSeconds(5);
    private Duration connectTimeout = Duration.ofSeconds(3);
    private Duration maxLifetime = Duration.ofMinutes(30);
    private Duration migrationSocketTimeout = Duration.ofSeconds(60);

    private Builder(String url, String user, String password) {
      this.url = url;
      this.user = user;
      this.password = password;
    }

    public Builder poolSize(int value) {
      this.poolSize = value;
      return this;
    }

    public Builder connectionWait(Duration value) {
      this.connectionWait = value;
      return this;
    }

    public Builder statementTimeout(Duration value) {
      this.statementTimeout = value;
      return this;
    }

    public Builder lockTimeout(Duration value) {
      this.lockTimeout = value;
      return this;
    }

    public Builder socketTimeout(Duration value) {
      this.socketTimeout = value;
      return this;
    }

    public Builder connectTimeout(Duration value) {
      this.connectTimeout = value;
      return this;
    }

    public Builder maxLifetime(Duration value) {
      this.maxLifetime = value;
      return this;
    }

    public Builder migrationSocketTimeout(Duration value) {
      this.migrationSocketTimeout = value;
      return this;
    }

    public DatabaseConfig build() {
      return new DatabaseConfig(
          url,
          user,
          password,
          poolSize,
          connectionWait,
          statementTimeout,
          lockTimeout,
          socketTimeout,
          connectTimeout,
          maxLifetime,
          migrationSocketTimeout);
    }
  }
}
