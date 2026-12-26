package cardswitch.issuer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.card.TestCards;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class IssuerSimMainTest {

  private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

  private int run(String... args) {
    return IssuerSimMain.run(
        args, InputStream.nullInputStream(), new PrintStream(errors, true, UTF_8));
  }

  @Test
  void theDefaults_areThoseOfTheDesign() {
    IssuerSimConfig config =
        IssuerSimMain.parse(new String[] {"--port", "9001", "--bin", "99000101"});

    assertThat(config.address()).isEqualTo(InetAddress.getLoopbackAddress());
    assertThat(config.cards()).isEqualTo(100);
    assertThat(config.seed()).isEqualTo(1);
    assertThat(config.balance()).isEqualTo(1_000_000);
    assertThat(config.limit()).isEqualTo(50_000);
    assertThat(config.declinePercent()).isZero();
    assertThat(config.latency()).isEqualTo(Duration.ofMillis(20));
    assertThat(config.slowPercent()).isZero();
    assertThat(config.slowDelay()).isEqualTo(Duration.ofSeconds(15));
    assertThat(config.dropPercent()).isZero();
    assertThat(config.reopenWait()).isEqualTo(Duration.ofSeconds(5));
    assertThat(config.maxConnections()).isEqualTo(8);
    assertThat(config.maxWaiting()).isEqualTo(1_024);
    assertThat(config.keptDecisions()).isEqualTo(10_000);
    assertThat(config.keptRequests()).isEqualTo(100_000);
    assertThat(config.idleTimeout()).isEqualTo(Duration.ofMinutes(2));
  }

  @Test
  void everyOption_isTaken() {
    IssuerSimConfig config =
        IssuerSimMain.parse(
            ("--port 9002 --bin 99000201 --bind 127.0.0.1 --cards 7 --seed -4 --balance 8"
                    + " --limit 9 --decline-percent 10 --latency-ms 11 --slow-percent 12"
                    + " --slow-ms 13 --drop-percent 14")
                .split(" "));

    assertThat(config.port()).isEqualTo(9002);
    assertThat(config.bin()).isEqualTo("99000201");
    assertThat(config.cards()).isEqualTo(7);
    assertThat(config.seed()).isEqualTo(-4);
    assertThat(config.balance()).isEqualTo(8);
    assertThat(config.limit()).isEqualTo(9);
    assertThat(config.declinePercent()).isEqualTo(10);
    assertThat(config.latency()).isEqualTo(Duration.ofMillis(11));
    assertThat(config.slowPercent()).isEqualTo(12);
    assertThat(config.slowDelay()).isEqualTo(Duration.ofMillis(13));
    assertThat(config.dropPercent()).isEqualTo(14);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "--port 1",
        "--bin 99000101",
        "--port 1 --bin 99000101 --speed 3",
        "--port 1 --bin 99000101 --cards",
        "--port 1 --port 2 --bin 99000101",
        "--port x --bin 99000101",
        "--port 65536 --bin 99000101",
        "--port 4294967297 --bin 99000101",
        "--port 1 --bin 40000001",
        "--port 1 --bin 99000101 --cards 0",
        "--port 1 --bin 99000101 --cards 100001",
        "--port 1 --bin 99000101 --balance -1",
        "--port 1 --bin 99000101 --limit -1",
        "--port 1 --bin 99000101 --decline-percent 101",
        "--port 1 --bin 99000101 --slow-percent -1",
        "--port 1 --bin 99000101 --drop-percent 101",
        "--port 1 --bin 99000101 --drop-percent -1",
        "--port 1 --bin 99000101 --latency-ms -1",
        "--port 1 --bin 99000101 --slow-ms 600001"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    String[] args = arguments.isEmpty() ? new String[0] : arguments.split(" ");

    assertThat(run(args)).isEqualTo(2);
    assertThat(errors.toString(UTF_8)).contains("usage: issuer-sim ");
  }

  @Test
  void aCardNumberTypedAsAnArgument_isNotRepeated() {
    String digits = TestCards.deck("99000101", 1, 1).getFirst().digits();

    assertThat(run(digits, "1")).isEqualTo(2);
    assertThat(run("--port", "1", "--bin", digits)).isEqualTo(2);
    for (String option : new String[] {"--cards", "--balance", "--slow-ms"}) {
      assertThat(run("--port", "1", "--bin", "99000101", option, digits)).as(option).isEqualTo(2);
    }
    assertThat(run("--port", "1", "--bin", "99000101", "--seed", digits + "x")).isEqualTo(2);

    // A boolean, so that a failure can't print the number.
    assertThat(errors.toString(UTF_8).contains(digits)).as("the full number is printed").isFalse();
  }

  @Test
  void aPortInUse_exitsWith2() throws IOException {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      int code = run("--port", String.valueOf(taken.getLocalPort()), "--bin", "99000101");

      assertThat(code).isEqualTo(2);
      assertThat(errors.toString(UTF_8)).contains("can't listen on");
    }
  }

  // Commands.

  private static IssuerSim open() throws IOException {
    return IssuerSim.open(IssuerSimConfig.builder("99000101").latency(Duration.ZERO).build());
  }

  /** Reads this input to its end, as the program would. */
  private static void type(IssuerSim sim, String input) throws InterruptedException {
    Thread reader = new Commands(new ByteArrayInputStream(input.getBytes(UTF_8)), sim).start();
    assertThat(reader.isDaemon()).isTrue();
    assertThat(reader.join(Duration.ofSeconds(20))).as("ends with its input").isTrue();
  }

  @ParameterizedTest
  @CsvSource({"refuse,REFUSE", "hang-up,HANG_UP", "silent,SILENT"})
  void aCommand_takesTheIssuerDown_andUpBringsItBack(String command, Outage kind) throws Exception {
    try (IssuerSim sim = open()) {
      type(sim, command + "\n");
      assertThat(sim.outage()).isEqualTo(kind);

      type(sim, "up\n");
      assertThat(sim.outage()).isEqualTo(Outage.NONE);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"silent", "silent\r\n", "  silent \n", "\n\nsilent\n\n", "what\nsilent\n"})
  void aCommand_isFound(String input) throws Exception {
    try (IssuerSim sim = open()) {
      type(sim, input);

      assertThat(sim.outage()).isEqualTo(Outage.SILENT);
    }
  }

  @Test
  void theEndOfTheInput_changesNothing() throws Exception {
    try (IssuerSim sim = open();
        CapturedLog log = new CapturedLog()) {
      type(sim, "");
      type(sim, "\n \n");

      assertThat(sim.outage()).isEqualTo(Outage.NONE);
      assertThat(log.lines()).isEmpty();
    }
  }

  @Test
  void anUnknownCommand_isReportedButNotRepeated() throws Exception {
    String digits = TestCards.deck("99000101", 1, 1).getFirst().digits();
    try (IssuerSim sim = open();
        CapturedLog log = new CapturedLog()) {
      type(sim, digits + "\nsilent " + digits + "\n");

      // First, and a boolean, so that no failure prints the number.
      assertThat(log.has(digits)).as("the full number is logged").isFalse();
      assertThat(log.lines()).hasSize(2).allMatch(line -> line.contains("event=unknown_command"));
      assertThat(sim.outage()).isEqualTo(Outage.NONE);
    }
  }

  /** What is kept of it would be a command, and so would its end. */
  @Test
  void aLineThatIsTooLong_isOneUnknownCommand() throws Exception {
    try (IssuerSim sim = open();
        CapturedLog log = new CapturedLog()) {
      type(sim, "silent" + " ".repeat(Commands.LONGEST_LINE) + "refuse\n");

      assertThat(log.lines()).singleElement().asString().contains("event=unknown_command");
      assertThat(sim.outage()).isEqualTo(Outage.NONE);

      type(sim, "silent" + " ".repeat(Commands.LONGEST_LINE - "silent".length()) + "\n");
      assertThat(sim.outage()).as("the longest line that is read").isEqualTo(Outage.SILENT);
    }
  }

  @Test
  void theProgram_readsItsInput() throws Exception {
    AtomicInteger code = new AtomicInteger(-1);
    try (CapturedLog log = new CapturedLog();
        PipedOutputStream console = new PipedOutputStream();
        PipedInputStream in = new PipedInputStream(console)) {
      Thread program =
          Thread.ofPlatform()
              .start(() ->
                  code.set(
                      IssuerSimMain.run(
                          new String[] {"--port", "0", "--bin", "99000101"},
                          in,
                          new PrintStream(errors, true, UTF_8))));
      try {
        console.write("silent\n".getBytes(UTF_8));
        console.flush();

        Await.until("the outage", () -> log.has("event=outage kind=silent"));
      } finally {
        // This is how the program ends without a signal.
        program.interrupt();
        assertThat(program.join(Duration.ofSeconds(20))).isTrue();
      }
      assertThat(code.get()).isZero();
      assertThat(log.has("event=stop")).isTrue();
    }
  }
}
