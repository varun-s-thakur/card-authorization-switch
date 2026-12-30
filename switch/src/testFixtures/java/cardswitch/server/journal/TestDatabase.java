package cardswitch.server.journal;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * A new, empty database for one test class. All of them are in one PostgreSQL 18 container, which
 * starts with the first and which Testcontainers removes when the JVM ends.
 */
public final class TestDatabase {

  public static final String IMAGE = "postgres:18-alpine";

  private static final AtomicInteger COUNT = new AtomicInteger();

  private final String url;
  private final PostgreSQLContainer server;

  private TestDatabase(PostgreSQLContainer server, String url) {
    this.server = server;
    this.url = url;
  }

  public static TestDatabase create() throws SQLException {
    PostgreSQLContainer server = Shared.SERVER;
    String name = "test_" + COUNT.incrementAndGet();
    of(server).run("CREATE DATABASE " + name);
    return new TestDatabase(
        server,
        "jdbc:postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/" + name);
  }

  /** The database a container starts with. */
  public static TestDatabase of(PostgreSQLContainer server) {
    return new TestDatabase(server, server.getJdbcUrl());
  }

  public String url() {
    return url;
  }

  /** The default limits and a small pool. */
  public DatabaseConfig.Builder config() {
    return config(url);
  }

  public DatabaseConfig.Builder config(String anotherUrl) {
    return DatabaseConfig.builder(anotherUrl, server.getUsername(), server.getPassword())
        .poolSize(4);
  }

  /** A connection of the test's own, outside the pool and without its limits. */
  public Connection connect() throws SQLException {
    return connect(server.getUsername(), server.getPassword());
  }

  /** The same as another user of the server. */
  public Connection connect(String user, String password) throws SQLException {
    Properties properties = new Properties();
    properties.setProperty("user", user);
    properties.setProperty("password", password);
    // In seconds. Longer than any test waits on purpose, so that only a hang reaches them.
    properties.setProperty("connectTimeout", "10");
    properties.setProperty("socketTimeout", "60");
    return DriverManager.getConnection(url, properties);
  }

  public void run(String sql) throws SQLException {
    try (Connection connection = connect()) {
      run(connection, sql);
    }
  }

  /**
   * Runs a file with the container's own psql as the owner of the tables, the way compose.yaml
   * does. Blocks until psql ends.
   *
   * @param environment what the file reads with {@code \getenv}
   */
  public ExecResult psql(Path file, Map<String, String> environment)
      throws IOException, InterruptedException {
    String inside = "/tmp/" + file.getFileName();
    server.copyFileToContainer(MountableFile.forHostPath(file), inside);
    Map<String, String> limited = new HashMap<>(environment);
    limited.put("PGCONNECT_TIMEOUT", "5");
    limited.put("PGOPTIONS", "-c statement_timeout=10s -c lock_timeout=5s");
    String[] command = {
      "psql",
      "--single-transaction",
      "-v",
      "ON_ERROR_STOP=1",
      "-U",
      server.getUsername(),
      "-d",
      name(),
      "-f",
      inside
    };
    return server.execInContainer(ExecConfig.builder().envVars(limited).command(command).build());
  }

  private String name() {
    return url.substring(url.lastIndexOf('/') + 1);
  }

  public static void run(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  /** Every row as column name to text, the way the server writes it, with times in UTC. */
  public List<Map<String, String>> rows(String sql) {
    try (Connection connection = connect()) {
      run(connection, "SET TIME ZONE 'UTC'");
      try (Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery(sql)) {
        ResultSetMetaData columns = result.getMetaData();
        List<Map<String, String>> rows = new ArrayList<>();
        while (result.next()) {
          Map<String, String> row = new LinkedHashMap<>();
          for (int i = 1; i <= columns.getColumnCount(); i++) {
            row.put(columns.getColumnName(i), result.getString(i));
          }
          rows.add(row);
        }
        return rows;
      }
    } catch (SQLException e) {
      throw new AssertionError("the test's own query failed", e);
    }
  }

  /** Whether new sessions can be opened. Those that are open go on. */
  public void allowConnections(boolean allowed) throws SQLException {
    // A session can't lock out the database it is in.
    of(server).run("ALTER DATABASE " + name() + " ALLOW_CONNECTIONS " + allowed);
  }

  /** How many sessions of this database wait for a lock. */
  public int waitingForALock() {
    return rows("SELECT pid FROM pg_stat_activity"
            + " WHERE datname = current_database() AND wait_event_type = 'Lock'")
        .size();
  }

  private static final class Shared {
    static final PostgreSQLContainer SERVER = start();

    // Not closed here: it serves every class, until the JVM ends.
    private static PostgreSQLContainer start() {
      PostgreSQLContainer server = new PostgreSQLContainer(IMAGE);
      server.start();
      return server;
    }
  }
}
