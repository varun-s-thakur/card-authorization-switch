package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The cursor and the settings, which need no server. */
class RequestTest {

  @Test
  void aCursor_keepsTheMicroseconds() {
    Cursor cursor = new Cursor(Instant.parse("2026-12-30T12:00:00.123456Z"), 99_999_999_999L);

    assertThat(Cursor.read(cursor.write())).isEqualTo(cursor);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a b", "****", "MQ", "MS4x.Q", "eHk"})
  void anythingElse_isNoCursor(String text) {
    assertThatThrownBy(() -> Cursor.read(text))
        .isInstanceOf(BadRequest.class)
        .hasMessageContaining("cursor");
  }

  private static final Map<String, String> ENVIRONMENT =
      Map.of(
          "CONSOLE_DB_URL", "jdbc:postgresql://127.0.0.1:5433/cardswitch",
          "CONSOLE_DB_PASSWORD", "a password of the test",
          "PROMETHEUS_URL", "http://127.0.0.1:9090/");

  @Test
  void theSettings_listenOnThisMachineUnlessTold() {
    AdminConfig config = AdminConfig.read(new String[0], ENVIRONMENT);

    assertThat(config.bind()).isEqualTo("127.0.0.1");
    assertThat(config.port()).isEqualTo(8080);
    assertThat(config.prometheus()).isEqualTo(URI.create("http://127.0.0.1:9090"));
    assertThat(config.toString()).doesNotContain("password");
    assertThat(AdminConfig.read(new String[] {"--bind", "0.0.0.0", "--port", "65535"}, ENVIRONMENT))
        .satisfies(other -> assertThat(other.port()).isEqualTo(65_535));
  }

  @Test
  void theFolderOfTheConsole_mustHoldItsPage(@TempDir Path folder) throws IOException {
    String[] line = {"--console", folder.toString()};

    assertThatThrownBy(() -> AdminConfig.read(line, ENVIRONMENT))
        .hasMessage("--console must name a folder that holds index.html");

    Files.writeString(folder.resolve("index.html"), "<!doctype html>");
    assertThat(AdminConfig.read(line, ENVIRONMENT).console()).hasValue(folder);
    assertThat(AdminConfig.read(new String[0], ENVIRONMENT).console()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"--port 65536", "--port x", "--port", "--host 1"})
  void aWrongOption_isRefused(String line) {
    assertThatThrownBy(() -> AdminConfig.read(line.split(" ", -1), ENVIRONMENT))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ftp://x", "http:///x", "http://a|b", "http://x/?q=1"})
  void aWrongAddressOfPrometheus_isRefused_withoutRepeatingIt(String address) {
    Map<String, String> environment = new java.util.HashMap<>(ENVIRONMENT);
    environment.put("PROMETHEUS_URL", address);

    assertThatThrownBy(() -> AdminConfig.read(new String[0], environment))
        .hasMessage("PROMETHEUS_URL must be an http or https address");
  }

  @ParameterizedTest
  @ValueSource(strings = {"CONSOLE_DB_URL", "CONSOLE_DB_PASSWORD", "PROMETHEUS_URL"})
  void aMissingVariable_isNamed(String name) {
    Map<String, String> without = new java.util.HashMap<>(ENVIRONMENT);
    without.remove(name);

    assertThatThrownBy(() -> AdminConfig.read(new String[0], without)).hasMessage("set " + name);
  }
}
