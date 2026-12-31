package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.card.TestCards;
import cardswitch.server.card.TestKeys;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class SwitchMainTest {

  private static final String[] NO_ARGUMENTS = {};
  private static final String[] REQUEUE = {"requeue", "1"};

  private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

  private PrintStream stream() {
    return new PrintStream(errors, true, UTF_8);
  }

  @Test
  void withoutArguments_listensOnTheLoopbackAddressAndPort8583() {
    SwitchConfig config = SwitchMain.parse(new String[0]);

    assertThat(config.address()).isEqualTo(InetAddress.getLoopbackAddress());
    assertThat(config.port()).isEqualTo(8583);
  }

  @Test
  void bindAndPort_areTakenFromTheArguments() throws IOException {
    SwitchConfig config = SwitchMain.parse(new String[] {"--port", "9000", "--bind", "0.0.0.0"});

    assertThat(config.address()).isEqualTo(InetAddress.getByName("0.0.0.0"));
    assertThat(config.port()).isEqualTo(9000);
  }

  @Test
  void theMetrics_areOnTheLoopbackAddressAndPort9464_unlessToldOtherwise() throws IOException {
    MetricsConfig byDefault = SwitchMain.parse(new String[0]).metrics();
    MetricsConfig told =
        SwitchMain.parse(new String[] {"--metrics-port", "9100", "--metrics-bind", "0.0.0.0"})
            .metrics();

    assertThat(byDefault.address()).isEqualTo(InetAddress.getLoopbackAddress());
    assertThat(byDefault.port()).isEqualTo(9464);
    assertThat(told.address()).isEqualTo(InetAddress.getByName("0.0.0.0"));
    assertThat(told.port()).isEqualTo(9100);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "echo",
        "--port",
        "--port x",
        "--port 65536",
        "--port -1",
        "--port 1 --port 2",
        "--bind",
        "--speed 3",
        "--metrics-port x",
        "--metrics-port 65536",
        "--metrics-bind"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    assertThat(SwitchMain.run(arguments.split(" "), environment(), stream(), stream()))
        .isEqualTo(2);
    assertThat(errors.toString(UTF_8)).contains("usage: switch ");
  }

  @Test
  void aCardNumberTypedAsAnArgument_isNotRepeated() {
    String digits = TestCards.deck("99000101", 1, 1).getFirst().digits();

    // In brackets it is a bad IPv6 address, which is refused without asking the resolver.
    for (String[] arguments :
        new String[][] {{digits, "1"}, {"--port", digits}, {"--bind", "[" + digits + "]"}}) {
      assertThat(SwitchMain.run(arguments, environment(), stream(), stream())).isEqualTo(2);
    }

    // A boolean, so that a failure can't print the number.
    assertThat(errors.toString(UTF_8).contains(digits)).as("the full number is printed").isFalse();
  }

  @Test
  void requeueWithoutOneId_exitsWith2AndShowsTheUsage_withoutRepeatingIt() {
    String tooLong = "1".repeat(12);
    String digits = TestCards.deck("99000101", 1, 1).getFirst().digits();
    for (String[] arguments :
        new String[][] {
          {"requeue"},
          {"requeue", "1", "2"},
          {"requeue", ""},
          {"requeue", "-1"},
          {"requeue", "x7"},
          {"requeue", tooLong},
          {"requeue", digits}
        }) {
      errors.reset();

      assertThat(SwitchMain.run(arguments, environment(), stream(), stream())).isEqualTo(2);

      String printed = errors.toString(UTF_8);
      assertThat(printed).startsWith("switch: requeue needs one id").contains("requeue <id>");
      assertThat(printed.contains(digits)).as("the full number is printed").isFalse();
      assertThat(printed).doesNotContain(tooLong, "x7");
    }
  }

  @Test
  void settleWithoutItsOptions_exitsWith2AndShowsWhatItNeeds() {
    String[] arguments = {"settle"};

    assertThat(SwitchMain.run(arguments, environment(), stream(), stream())).isEqualTo(2);

    assertThat(errors.toString(UTF_8)).startsWith("switch: settle needs --date");
  }

  @Test
  void migrateWithAnArgument_exitsWith2AndShowsTheUsage_withoutRepeatingIt() {
    String[] arguments = {"migrate", "x7"};

    assertThat(SwitchMain.run(arguments, environment(), stream(), stream())).isEqualTo(2);

    assertThat(errors.toString(UTF_8))
        .startsWith("switch: migrate takes no arguments")
        .doesNotContain("x7");
  }

  @Test
  void migrateWithoutADatabaseSetting_exitsWith2AndNamesIt() {
    Map<String, String> incomplete = environment();
    incomplete.remove("DB_URL");

    assertThat(SwitchMain.run(new String[] {"migrate"}, incomplete, stream(), stream()))
        .isEqualTo(2);

    assertThat(errors.toString(UTF_8)).contains("DB_URL");
  }

  @Test
  void migrateWithoutADatabase_exitsWith2_withTheSqlState_andNeedsNoCardKeys() throws IOException {
    Map<String, String> environment = environment();
    environment.keySet().removeIf(name -> name.startsWith("PAN_"));
    try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      environment.put("DB_URL", "jdbc:postgresql://127.0.0.1:" + free.getLocalPort() + "/none");
    }

    assertThat(SwitchMain.run(new String[] {"migrate"}, environment, stream(), stream()))
        .isEqualTo(2);

    assertThat(errors.toString(UTF_8))
        .contains("the migration of the database failed (sqlstate=")
        .doesNotContain(environment.get("DB_URL"));
  }

  @Test
  void requeue_needsTheDatabaseFromTheEnvironment() {
    for (String name : List.of("DB_URL", "DB_USER", "DB_PASSWORD")) {
      Map<String, String> incomplete = environment();
      incomplete.remove(name);
      errors.reset();

      assertThat(SwitchMain.run(REQUEUE, incomplete, stream(), stream())).as(name).isEqualTo(2);

      assertThat(errors.toString(UTF_8)).startsWith("switch: " + name + " ");
    }
  }

  /** Without the card keys too: they are not asked for. */
  @Test
  void requeueWithoutADatabase_exitsWith2_withTheSqlState() throws IOException {
    Map<String, String> environment = environment();
    environment.keySet().removeIf(name -> name.startsWith("PAN_"));
    try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      environment.put("DB_URL", "jdbc:postgresql://127.0.0.1:" + free.getLocalPort() + "/none");
    }

    assertThat(SwitchMain.run(REQUEUE, environment, stream(), stream())).isEqualTo(2);

    assertThat(errors.toString(UTF_8).strip())
        .isEqualTo("switch: can't connect to the database (sqlstate=08001)");
  }

  @Test
  void everythingFromTheEnvironment_isNeeded() {
    for (String name : environment().keySet()) {
      Map<String, String> incomplete = environment();
      incomplete.remove(name);
      errors.reset();

      assertThat(SwitchMain.run(NO_ARGUMENTS, incomplete, stream(), stream()))
          .as(name)
          .isEqualTo(2);

      assertThat(errors.toString(UTF_8)).startsWith("switch: " + name + " ");
    }
  }

  @Test
  void aBadKey_exitsWith2_withoutPrintingIt() {
    Map<String, String> environment = environment();
    environment.put("PAN_HMAC_KEY", "not a key");

    assertThat(SwitchMain.run(NO_ARGUMENTS, environment, stream(), stream())).isEqualTo(2);

    assertThat(errors.toString(UTF_8))
        .startsWith("switch: PAN_HMAC_KEY must be 32 bytes")
        .doesNotContain("not a key");
  }

  /** Nothing listens on the port of the database, as in a start before the database. */
  @Test
  void noDatabase_exitsWith2_withTheSqlState() throws IOException {
    Map<String, String> environment = environment();
    try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      environment.put("DB_URL", "jdbc:postgresql://127.0.0.1:" + free.getLocalPort() + "/none");
    }

    assertThat(SwitchMain.run(NO_ARGUMENTS, environment, stream(), stream())).isEqualTo(2);

    assertThat(errors.toString(UTF_8).strip())
        .isEqualTo("switch: the migration of the database failed (sqlstate=08001)");
  }

  /** java.util.logging creates its handlers at the first line, but not once it is shutting down. */
  @Test
  void atShutdown_theVeryFirstLineOfTheProgramIsStillLogged() throws Exception {
    try (TestProgram program = TestProgram.start(StuckStartProcess.class, Map.of())) {
      program.awaitExit();

      // The JVM itself may print a line, for example about JAVA_TOOL_OPTIONS.
      assertThat(program.lines().stream().filter(line -> line.contains("event=")))
          .singleElement()
          .asString()
          .endsWith(" event=bug error=start_did_not_end");
    }
  }

  /** A signal can arrive while the switch is still being opened. */
  @Test
  void aShutdownDuringTheStart_stillClosesTheSwitch() throws Exception {
    CompletableFuture<Optional<Runnable>> opened = new CompletableFuture<>();
    CountDownLatch stopped = new CountDownLatch(1);
    AtomicInteger closes = new AtomicInteger();
    Thread hook =
        Thread.ofPlatform()
            .name("test-shutdown-hook")
            .start(() -> SwitchMain.stop(opened, stopped, Duration.ofSeconds(30)));
    Await.until(
        "the hook to wait for the start", () -> hook.getState() == Thread.State.TIMED_WAITING);
    assertThat(stopped.getCount()).as("not stopped while the start goes on").isEqualTo(1);

    opened.complete(Optional.of(closes::incrementAndGet));

    assertThat(stopped.await(30, SECONDS)).isTrue();
    assertThat(closes).hasValue(1);
  }

  /** All that the switch reads, with a database that no test here reaches. */
  private static Map<String, String> environment() {
    Map<String, String> environment = new TreeMap<>(TestKeys.environment(1));
    environment.put("DB_URL", "jdbc:postgresql://127.0.0.1:1/none");
    environment.put("DB_USER", "nobody");
    environment.put("DB_PASSWORD", "none");
    return environment;
  }
}
