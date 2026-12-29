package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.TestDatabase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The switch as a program, with a database. What needs none is in {@code SwitchMainTest}. */
@Timeout(60)
class SwitchProgramTest {

  private static final Pattern STARTED =
      Pattern.compile("event=start address=127\\.0\\.0\\.1 port=(\\d+)");

  private static Map<String, String> environment;

  @BeforeAll
  static void createDatabase() throws Exception {
    DatabaseConfig config = TestDatabase.create().config().build();
    environment = new HashMap<>(TestKeys.environment(1));
    environment.put("DB_URL", config.url());
    environment.put("DB_USER", config.user());
    environment.put("DB_PASSWORD", config.password());
  }

  /** java.util.logging has a shutdown hook of its own, which must not take the handlers first. */
  @Test
  void atShutdown_theLinesOfTheCloseAreStillLogged() throws Exception {
    try (TestProgram program =
        TestProgram.start(SwitchProcess.class, environment, "--port", "0", "--metrics-port", "0")) {
      Await.until("the switch to start", () -> port(program.lines()) > 0);
      try (Peer peer = Peer.connect(port(program.lines()))) {
        peer.send(TestMessages.request(1));
        assertThat(peer.receive()).map(TestMessages::stanOf).contains("000001");

        program.endInput();

        assertThat(peer.receive()).isEmpty();
      }

      assertThat(program.awaitExit()).isZero();
      assertThat(program.lines())
          .anyMatch(line -> line.endsWith("INFO event=disconnect conn=1 reason=shutdown"))
          .anyMatch(line -> line.endsWith("INFO event=stop"))
          .noneMatch(line -> line.contains("event=bug"));
    }
  }

  @Test
  void migrate_makesTheTablesWithoutStartingASwitch_andCanRunAgain() throws Exception {
    TestDatabase database = TestDatabase.create();
    DatabaseConfig config = database.config().build();
    Map<String, String> settings =
        Map.of("DB_URL", config.url(), "DB_USER", config.user(), "DB_PASSWORD", config.password());
    ByteArrayOutputStream errors = new ByteArrayOutputStream();
    PrintStream stream = new PrintStream(errors, true, UTF_8);

    for (int run = 0; run < 2; run++) {
      assertThat(SwitchMain.run(new String[] {"migrate"}, settings, stream, stream)).isZero();
    }

    assertThat(database.rows("SELECT id FROM issuer")).isEmpty();
  }

  @Test
  void aPortInUse_exitsWith2() throws Exception {
    ByteArrayOutputStream errors = new ByteArrayOutputStream();
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      String[] arguments = {
        "--port", Integer.toString(taken.getLocalPort()), "--metrics-port", "0"
      };

      PrintStream stream = new PrintStream(errors, true, UTF_8);
      int code = SwitchMain.run(arguments, environment, stream, stream);

      assertThat(code).isEqualTo(2);
    }
    assertThat(errors.toString(UTF_8)).startsWith("switch: can't listen on 127.0.0.1:");
  }

  private static int port(List<String> lines) {
    return lines.stream()
        .map(STARTED::matcher)
        .filter(Matcher::find)
        .map(found -> Integer.parseInt(found.group(1)))
        .findFirst()
        .orElse(0);
  }
}
