package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseConfigTest {

  private static final Map<String, String> ENVIRONMENT =
      Map.of(
          "DB_URL", "jdbc:postgresql://localhost:5433/cardswitch",
          "DB_USER", "somebody",
          "DB_PASSWORD", "test-secret");

  /** The table of docs/design.md section 23. */
  @Test
  void environment_givesTheThreeValues_andTheDefaultLimits() {
    assertThat(DatabaseConfig.fromEnvironment(ENVIRONMENT))
        .isEqualTo(
            new DatabaseConfig(
                "jdbc:postgresql://localhost:5433/cardswitch",
                "somebody",
                "test-secret",
                10,
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                Duration.ofSeconds(1),
                Duration.ofSeconds(5),
                Duration.ofSeconds(3),
                Duration.ofMinutes(30),
                Duration.ofSeconds(60)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"DB_URL", "DB_USER", "DB_PASSWORD"})
  void missingOrBlankValue_isRefusedByName(String name) {
    Map<String, String> environment = new HashMap<>(ENVIRONMENT);
    environment.put(name, " ");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DatabaseConfig.fromEnvironment(environment))
        .withMessage(name + " is not set");

    environment.remove(name);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DatabaseConfig.fromEnvironment(environment))
        .withMessage(name + " is not set");
  }

  /** Neither by us nor by the driver, which logs parts of a URL that it can't read. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "postgresql://localhost/x?password=test-secret",
        "jdbc:postgresql://localhost?password=test-secret",
        "jdbc:postgresql://localhost:5433?password=test-secret",
        "jdbc:postgresql://localhost/x/?password=test-secret",
        "jdbc:postgresql://somebody:12/test-secret@localhost/x",
        "jdbc:postgresql://localhost/x?password=%zztest-secret",
        "jdbc:postgresql://somebody:test-secret@localhost/x",
        "jdbc:postgresql://somebody:test-secret@localhost:5433/x",
        "jdbc:postgresql:x?password=test-secret"
      })
  void badUrl_isRefused_andNeitherPrintedNorLogged(String url) {
    Map<String, String> environment = new HashMap<>(ENVIRONMENT);
    environment.put("DB_URL", url);
    List<String> logged = new CopyOnWriteArrayList<>();
    Handler handler = collector(logged);
    Logger driver = Logger.getLogger("org.postgresql");
    driver.addHandler(handler);
    try {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> DatabaseConfig.fromEnvironment(environment))
          .withMessageStartingWith("DB_URL must be ")
          .withMessageNotContaining("test-secret");
    } finally {
      driver.removeHandler(handler);
    }
    assertThat(logged).noneMatch(line -> line.contains("test-secret"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "jdbc:postgresql://localhost/x",
        "jdbc:postgresql://db.example.org:5433/x?sslmode=require",
        "jdbc:postgresql://127.0.0.1:5433/",
        "jdbc:postgresql://localhost/x?sslrootcert=/etc/ca.pem",
        "jdbc:postgresql://[::1]:5433/x",
        "jdbc:postgresql://one:5433,two:5434/x"
      })
  void urlTheDriverCanRead_isTaken(String url) {
    assertThat(DatabaseConfig.builder(url, "u", "p").build().url()).isEqualTo(url);
  }

  private static Handler collector(List<String> logged) {
    return new Handler() {
      @Override
      public void publish(LogRecord line) {
        logged.add(new SimpleFormatter().formatMessage(line));
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }

  @Test
  void toString_hidesThePasswordAndTheUrl() {
    assertThat(DatabaseConfig.fromEnvironment(ENVIRONMENT))
        .hasToString("DatabaseConfig[user=somebody, poolSize=10]");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badLimits")
  void badLimit_isRefusedByName(String name, UnaryOperator<DatabaseConfig.Builder> change) {
    DatabaseConfig.Builder builder =
        change.apply(DatabaseConfig.builder("jdbc:postgresql://localhost/x", "u", "p"));

    assertThatIllegalArgumentException()
        .isThrownBy(builder::build)
        .withMessageStartingWith(name + " must be ");
  }

  static Stream<Arguments> badLimits() {
    return Stream.of(
        bad("poolSize", b -> b.poolSize(0)),
        bad("connectionWait", b -> b.connectionWait(Duration.ofMillis(249))),
        bad("statementTimeout", b -> b.statementTimeout(Duration.ZERO)),
        bad("lockTimeout", b -> b.lockTimeout(Duration.ZERO)),
        bad("socketTimeout", b -> b.socketTimeout(Duration.ofMillis(5500))),
        bad("socketTimeout", b -> b.socketTimeout(Duration.ofSeconds(2))),
        bad("connectTimeout", b -> b.connectTimeout(Duration.ZERO)),
        bad("maxLifetime", b -> b.maxLifetime(Duration.ofSeconds(29))),
        bad("migrationSocketTimeout", b -> b.migrationSocketTimeout(Duration.ofDays(2))));
  }

  private static Arguments bad(String name, UnaryOperator<DatabaseConfig.Builder> change) {
    return Arguments.of(name, change);
  }
}
