package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.server.card.PanKeys;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The files of Prometheus and Grafana in {@code monitoring/} (docs/design.md section 40), checked
 * by the Prometheus of {@code compose.yaml} and against the metrics of a running switch.
 */
@Timeout(180)
class MonitoringTest {

  private static final Path ROOT = Path.of("..");
  private static final Path MONITORING = ROOT.resolve("monitoring");
  private static final Path DASHBOARD = MONITORING.resolve("grafana/dashboards/switch.json");

  /** The names that are the switch's own to serve. {@code up} and {@code ALERTS} are not. */
  private static final Pattern NAME = Pattern.compile("\\b(?:switch|hikaricp)_[a-z0-9_]+");

  @Test
  void prometheusAcceptsItsFiles_andEachAlertFiresAsTested() throws Exception {
    try (GenericContainer<?> prometheus = new GenericContainer<>(image())) {
      for (String file :
          new String[] {"prometheus.yml", "prometheus.host.yml", "alerts.yml", "alerts.test.yml"}) {
        prometheus.withCopyFileToContainer(
            MountableFile.forHostPath(MONITORING.resolve(file), 0444), "/monitoring/" + file);
      }
      prometheus.withCreateContainerCmdModifier(
          create -> create.withEntrypoint("sleep").withCmd("150"));
      prometheus.start();

      for (String check :
          new String[] {
            "check config prometheus.yml",
            "check config prometheus.host.yml",
            "test rules alerts.test.yml"
          }) {
        var result = prometheus.execInContainer("sh", "-c", "cd /monitoring && promtool " + check);
        assertThat(result.getExitCode())
            .as("promtool %s:%n%s%n%s", check, result.getStdout(), result.getStderr())
            .isZero();
      }
    }
  }

  @Test
  void everyMetricOfTheAlertsAndTheDashboard_isServedByTheSwitch() throws Exception {
    Set<String> used = names(Files.readString(MONITORING.resolve("alerts.yml")));
    used.addAll(names(Files.readString(DASHBOARD)));
    assertThat(used).as("the premise").contains("switch_reversal_advices");

    assertThat(served()).containsAll(used);
  }

  @Test
  void prometheusScrapesThePortThatTheSwitchServes() throws IOException {
    assertThat(Files.readString(MONITORING.resolve("prometheus.yml")))
        .contains("\"switch:" + MetricsConfig.DEFAULT_PORT + "\"");
    assertThat(Files.readString(MONITORING.resolve("prometheus.host.yml")))
        .contains("\"host.docker.internal:" + MetricsConfig.DEFAULT_PORT + "\"");
  }

  private static DockerImageName image() throws IOException {
    Matcher image =
        Pattern.compile("image: (prom/prometheus:\\S+)")
            .matcher(Files.readString(ROOT.resolve("compose.yaml")));
    assertThat(image.find()).as("the image in compose.yaml").isTrue();
    return DockerImageName.parse(image.group(1));
  }

  private static Set<String> names(String text) {
    return NAME.matcher(text)
        .results()
        .map(match -> match.group())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /** The names of the series of a switch with one issuer. */
  private static Set<String> served() throws Exception {
    PanKeys keys = PanKeys.fromEnvironment(TestKeys.environment(1));
    SwitchConfig config = SwitchConfig.builder().port(0).metricsPort(0).build();
    IssuerLinkConfig links = TestLinks.quick().build();
    TestDatabase database = TestDatabase.create();
    // The first start makes the tables, and the issuers are read at a start.
    SwitchServer.open(config, database.config().build(), keys, links, Clock.systemUTC()).close();
    database.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 1)");
    try (SwitchServer server =
        SwitchServer.open(config, database.config().build(), keys, links, Clock.systemUTC())) {
      return Scrape.metrics(server.metricsPort())
          .lines()
          .filter(line -> !line.startsWith("#"))
          .map(line -> line.split("[{ ]", 2)[0])
          .collect(Collectors.toCollection(TreeSet::new));
    }
  }
}
