package cardswitch.server.journal;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A new, empty database for one test class. All of them are in one PostgreSQL 18 container, which
 * starts with the first and which Testcontainers removes when the JVM ends.
 */
final class TestDatabase {

  static final String IMAGE = "postgres:18-alpine";

  private static final AtomicInteger COUNT = new AtomicInteger();

  private final String url;
  private final PostgreSQLContainer server;

  private TestDatabase(PostgreSQLContainer server, String url) {
    this.server = server;
    this.url = url;
  }

  static TestDatabase create() throws SQLException {
    PostgreSQLContainer server = Shared.SERVER;
    String name = "test_" + COUNT.incrementAndGet();
    of(server).run("CREATE DATABASE " + name);
    return new TestDatabase(
        server,
        "jdbc:postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/" + name);
  }

  /** The database a container starts with. */
  static TestDatabase of(PostgreSQLContainer server) {
    return new TestDatabase(server, server.getJdbcUrl());
  }

  String url() {
    return url;
  }

  /** The default limits and a small pool. */
  DatabaseConfig.Builder config() {
    return config(url);
  }

  DatabaseConfig.Builder config(String anotherUrl) {
    return DatabaseConfig.builder(anotherUrl, server.getUsername(), server.getPassword())
        .poolSize(4);
  }

  /** A connection of the test's own, outside the pool and without its limits. */
  Connection connect() throws SQLException {
    return DriverManager.getConnection(url, server.getUsername(), server.getPassword());
  }

  void run(String sql) throws SQLException {
    try (Connection connection = connect()) {
      run(connection, sql);
    }
  }

  static void run(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  /** Every row as column name to text, the way the server writes it, with times in UTC. */
  List<Map<String, String>> rows(String sql) {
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

  /** How many sessions of this database wait for a lock. */
  int waitingForALock() {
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
