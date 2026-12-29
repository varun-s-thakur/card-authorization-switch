package cardswitch.server.journal;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import com.zaxxer.hikari.pool.HikariPool.PoolInitializationException;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.postgresql.ds.PGSimpleDataSource;

/** The connection pool, opened on an up-to-date schema (docs/design.md section 23). */
public final class Database implements AutoCloseable {

  /**
   * As a statement and not as a start option: the driver sends the JVM's zone, which wins over an
   * option.
   */
  private static final String USE_UTC = "SET TIME ZONE 'UTC'";

  /**
   * Otherwise a crash could lose a commit that a sent message already reflects. Asked for by each
   * session, because that wins over the settings of the server, the database and the user.
   */
  private static final String DURABLE_COMMITS = " -c synchronous_commit=on";

  private final HikariDataSource pool;
  // What the pool makes its connections with.
  private final PGSimpleDataSource source;

  private Database(HikariDataSource pool, PGSimpleDataSource source) {
    this.pool = pool;
    this.source = source;
  }

  /**
   * Migrates the schema and opens the pool. Blocks until that is done, within the limits of {@code
   * config}.
   *
   * @throws DatabaseException if the database can't be reached or a migration fails. The message
   *     holds no value of the configuration; the cause may.
   */
  public static Database open(DatabaseConfig config) throws DatabaseException {
    migrate(config);
    PGSimpleDataSource source = limitedSource(config);
    try {
      return new Database(new HikariDataSource(poolConfig(config, source)), source);
    } catch (PoolInitializationException e) {
      throw new DatabaseException("no connection to the database" + sqlState(e), e);
    }
  }

  /**
   * Counts what the pool does from now on in {@code registry}: connections in use, idle and waited
   * for, waits that timed out, and how long one takes. Only once.
   */
  public void publishPoolUse(MeterRegistry registry) {
    pool.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry));
  }

  /**
   * A connection with {@code autoCommit} on, to be closed after one step. Blocks for at most the
   * wait of the configuration.
   *
   * @throws SQLException if none is free in time
   */
  public Connection connection() throws SQLException {
    return pool.getConnection();
  }

  /**
   * A new connection that is not one of the pool's, for a caller that keeps it. It has the same
   * limits, and {@link #close()} does not close it. Blocks for at most the connect and the socket
   * timeout.
   */
  public Connection ownConnection() throws SQLException {
    return connect(source);
  }

  /**
   * A connection for one short piece of work beside a running switch: no pool and no migration. It
   * has the limits of {@code config} and {@code autoCommit} on. Blocks for at most the connect and
   * the socket timeout.
   */
  public static Connection connect(DatabaseConfig config) throws SQLException {
    return connect(limitedSource(config));
  }

  private static Connection connect(PGSimpleDataSource source) throws SQLException {
    Connection connection = source.getConnection();
    boolean ready = false;
    try (Statement statement = connection.createStatement()) {
      statement.execute(USE_UTC);
      ready = true;
      return connection;
    } finally {
      if (!ready) {
        connection.close();
      }
    }
  }

  /**
   * Aborts the statements under way and closes the connections. Blocks until that is done, which is
   * quick unless a connection hangs: HikariCP's own limits then add up to about 30 s.
   */
  @Override
  public void close() {
    pool.close();
  }

  /**
   * Brings the tables up to date, on a connection of its own without the short limits of the pool.
   * Blocks for at most the migration timeout of {@code config}.
   *
   * @throws DatabaseException as {@link #open} does
   */
  public static void migrate(DatabaseConfig config) throws DatabaseException {
    PGSimpleDataSource source = source(config, config.migrationSocketTimeout());
    // So that the server gives up too when the driver does, a wait for a lock included.
    source.setOptions("-c statement_timeout=" + config.migrationSocketTimeout().toMillis());
    try {
      Flyway.configure().dataSource(source).load().migrate();
    } catch (FlywayException e) {
      throw new DatabaseException("the migration of the database failed" + sqlState(e), e);
    }
  }

  /** Its sessions have the limits of {@code config} and durable commits. */
  private static PGSimpleDataSource limitedSource(DatabaseConfig config) {
    PGSimpleDataSource source = source(config, config.socketTimeout());
    source.setOptions(
        "-c statement_timeout="
            + config.statementTimeout().toMillis()
            + " -c lock_timeout="
            + config.lockTimeout().toMillis()
            + DURABLE_COMMITS);
    return source;
  }

  private static HikariConfig poolConfig(DatabaseConfig config, PGSimpleDataSource source) {
    HikariConfig pool = new HikariConfig();
    pool.setPoolName("journal");
    pool.setDataSource(source);
    pool.setConnectionInitSql(USE_UTC);
    pool.setMaximumPoolSize(config.poolSize());
    pool.setConnectionTimeout(config.connectionWait().toMillis());
    // How long the check of an idle connection may take. It comes out of the wait above.
    pool.setValidationTimeout(Math.max(250, config.connectionWait().toMillis() / 2));
    pool.setMaxLifetime(config.maxLifetime().toMillis());
    return pool;
  }

  /** What the driver is told. Set after the URL, so that it wins over what the URL says. */
  private static PGSimpleDataSource source(DatabaseConfig config, Duration socketTimeout) {
    PGSimpleDataSource source = new PGSimpleDataSource();
    source.setUrl(config.url());
    source.setUser(config.user());
    source.setPassword(config.password());
    source.setConnectTimeout(Math.toIntExact(config.connectTimeout().toSeconds()));
    source.setSocketTimeout(Math.toIntExact(socketTimeout.toSeconds()));
    // The detail of an error quotes the row.
    source.setLogServerErrorDetail(false);
    return source;
  }

  private static String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return " (sqlstate=" + sql.getSQLState() + ")";
      }
    }
    return "";
  }
}
