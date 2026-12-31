package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * A database made as the switch makes it, with its migrations read from its folder, and with the
 * user of the console made by the file that Compose runs.
 */
final class AdminDatabase {

  static final String PASSWORD = "password of the console in this test";

  private static final Path MIGRATIONS =
      Path.of("..", "switch", "src", "main", "resources", "db", "migration");
  private static final Path USER_SCRIPT = Path.of("db", "console-reader.sql");
  private static final AtomicInteger COUNT = new AtomicInteger();

  private final String name;

  private AdminDatabase(String name) {
    this.name = name;
  }

  static AdminDatabase create() throws Exception {
    AdminDatabase database = new AdminDatabase("test_" + COUNT.incrementAndGet());
    run(Server.CONTAINER.getJdbcUrl(), "CREATE DATABASE " + database.name);
    Flyway.configure()
        .dataSource(database.url(), Server.CONTAINER.getUsername(), Server.CONTAINER.getPassword())
        .locations("filesystem:" + MIGRATIONS.toAbsolutePath().normalize())
        .load()
        .migrate();
    database.makeUser();
    return database;
  }

  String name() {
    return name;
  }

  String url() {
    return "jdbc:postgresql://"
        + Server.CONTAINER.getHost()
        + ":"
        + Server.CONTAINER.getMappedPort(5432)
        + "/"
        + name;
  }

  /** As the owner of the tables. */
  void run(String sql) throws SQLException {
    run(url(), sql);
  }

  /** The first column of the first row, as the owner. */
  long number(String sql) throws SQLException {
    try (Connection connection = connect(url());
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      assertThat(rows.next()).isTrue();
      return rows.getLong(1);
    }
  }

  /** Refuses new sessions and ends those of the console, as a database that is gone does. */
  void allowConnections(boolean allowed) throws SQLException {
    run(Server.CONTAINER.getJdbcUrl(), "ALTER DATABASE " + name + " ALLOW_CONNECTIONS " + allowed);
    if (!allowed) {
      run(
          Server.CONTAINER.getJdbcUrl(),
          "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE datname = '"
              + name
              + "' AND usename = 'console_reader'");
    }
  }

  private void makeUser() throws IOException, InterruptedException {
    String inside = "/tmp/console-reader.sql";
    Server.CONTAINER.copyFileToContainer(MountableFile.forHostPath(USER_SCRIPT), inside);
    var result =
        Server.CONTAINER.execInContainer(
            ExecConfig.builder()
                .envVars(
                    Map.of(
                        "CONSOLE_DB_PASSWORD",
                        PASSWORD,
                        "PGCONNECT_TIMEOUT",
                        "5",
                        "PGOPTIONS",
                        "-c statement_timeout=10s -c lock_timeout=5s"))
                .command(
                    new String[] {
                      "psql",
                      "--single-transaction",
                      "-v",
                      "ON_ERROR_STOP=1",
                      "-U",
                      Server.CONTAINER.getUsername(),
                      "-d",
                      name,
                      "-f",
                      inside
                    })
                .build());
    assertThat(result.getExitCode()).as(result.getStderr()).isZero();
  }

  private static void run(String url, String sql) throws SQLException {
    try (Connection connection = connect(url);
        Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static Connection connect(String url) throws SQLException {
    Properties properties = new Properties();
    properties.setProperty("user", Server.CONTAINER.getUsername());
    properties.setProperty("password", Server.CONTAINER.getPassword());
    properties.setProperty("connectTimeout", "10");
    properties.setProperty("socketTimeout", "60");
    return DriverManager.getConnection(url, properties);
  }

  private static final class Server {
    static final PostgreSQLContainer CONTAINER = start();

    // Not closed here: it serves every class, until the JVM ends.
    private static PostgreSQLContainer start() {
      PostgreSQLContainer container = new PostgreSQLContainer("postgres:18-alpine");
      container.start();
      return container;
    }
  }
}
