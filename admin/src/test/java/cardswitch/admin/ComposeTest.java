package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** What {@code compose.yaml} hands to the console, which has no login. */
class ComposeTest {

  private static final JsonNode SERVICES =
      YAMLMapper.builder().build().readTree(Path.of("../compose.yaml").toFile()).path("services");

  @Test
  void theConsole_getsNoCardKey_andNotTheOwnersPassword() {
    JsonNode admin = SERVICES.path("admin");

    assertThat(admin.path("environment").propertyNames())
        .containsExactlyInAnyOrder("CONSOLE_DB_URL", "CONSOLE_DB_PASSWORD", "PROMETHEUS_URL");
    assertThat(admin.path("environment").toString()).doesNotContain("${DB_", "PAN_");
    // Another way in for a setting of its own.
    assertThat(admin.propertyNames()).doesNotContain("env_file", "extends", "<<", "volumes");
    // The names above are the ones that would show: the switch has them.
    assertThat(SERVICES.path("switch").path("environment").propertyNames())
        .contains("PAN_ENCRYPTION_KEY", "PAN_HMAC_KEY");
  }

  /** Out of memory it ends itself, and something has to start it again. */
  @Test
  void theConsole_endsWhenOutOfMemory_andIsStartedAgain() throws IOException {
    String dockerfile = Files.readString(Path.of("../Dockerfile"));
    String target = dockerfile.substring(dockerfile.indexOf("FROM runtime AS admin"));

    assertThat(target.lines().filter(line -> line.startsWith("ENV ")))
        .containsExactly("ENV JAVA_OPTS=\"-Xmx256m -XX:+ExitOnOutOfMemoryError\"");
    assertThat(SERVICES.path("admin").path("restart").asString()).isEqualTo("on-failure:5");
  }

  @Test
  void theConsole_isPublishedOnThisMachineOnly() {
    assertThat(SERVICES.path("admin").path("ports").valueStream().map(JsonNode::asString))
        .containsExactly("127.0.0.1:8080:8080");
  }
}
