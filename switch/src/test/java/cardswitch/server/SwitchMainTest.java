package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.IsoCodec;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class SwitchMainTest {

  private static final Pattern STARTED =
      Pattern.compile("event=start address=127\\.0\\.0\\.1 port=(\\d+)");

  private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

  private int run(String... args) {
    return SwitchMain.run(args, new PrintStream(errors, true, UTF_8));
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
        "--speed 3"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    assertThat(run(arguments.split(" "))).isEqualTo(2);
    assertThat(errors.toString(UTF_8)).contains("usage: switch ");
  }

  @Test
  void aPortInUse_exitsWith2() throws IOException {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      assertThat(run("--port", Integer.toString(taken.getLocalPort()))).isEqualTo(2);
    }
    assertThat(errors.toString(UTF_8)).startsWith("switch: can't listen on 127.0.0.1:");
  }

  /** java.util.logging has a shutdown hook of its own, which must not take the handlers first. */
  @Test
  void atShutdown_theLinesOfTheCloseAreStillLogged() throws Exception {
    Process process = start(SwitchProcess.class, "--port", "0");
    List<String> lines = new CopyOnWriteArrayList<>();
    Thread output = collectErrorOutput(process, lines);
    try {
      Await.until(
          "the switch to start",
          () -> lines.stream().anyMatch(line -> STARTED.matcher(line).find()));
      int port = portIn(lines);
      try (Peer peer = Peer.connect(port)) {
        peer.send(TestMessages.request(1));
        assertThat(peer.receive()).map(TestMessages::stanOf).contains("000001");

        process.getOutputStream().close();

        assertThat(peer.receive()).isEmpty();
      }
      assertThat(process.waitFor(30, SECONDS)).as("the switch has exited").isTrue();
      output.join(SECONDS.toMillis(10));
    } finally {
      process.destroyForcibly();
    }

    assertThat(lines)
        .anyMatch(line -> line.endsWith("INFO event=disconnect conn=1 reason=shutdown"))
        .anyMatch(line -> line.endsWith("INFO event=stop"));
  }

  /** java.util.logging creates its handlers at the first line, but not once it is shutting down. */
  @Test
  void atShutdown_theVeryFirstLineOfTheProgramIsStillLogged() throws Exception {
    Process process = start(StuckStartProcess.class);
    List<String> lines = new CopyOnWriteArrayList<>();
    Thread output = collectErrorOutput(process, lines);
    try {
      assertThat(process.waitFor(30, SECONDS)).as("the program has exited").isTrue();
      output.join(SECONDS.toMillis(10));
    } finally {
      process.destroyForcibly();
    }

    // The JVM itself may print a line, for example about JAVA_TOOL_OPTIONS.
    assertThat(lines.stream().filter(line -> line.contains("event=")))
        .singleElement()
        .asString()
        .endsWith(" event=bug error=start_did_not_end");
  }

  /** A signal can arrive while the port is still being opened. */
  @Test
  void aShutdownDuringTheStart_stillClosesTheListener() throws Exception {
    CompletableFuture<Optional<AcquirerListener>> opened = new CompletableFuture<>();
    CountDownLatch stopped = new CountDownLatch(1);
    Thread hook =
        Thread.ofPlatform()
            .name("test-shutdown-hook")
            .start(() -> SwitchMain.stop(opened, stopped, Duration.ofSeconds(30)));
    Await.until(
        "the hook to wait for the start", () -> hook.getState() == Thread.State.TIMED_WAITING);
    assertThat(stopped.getCount()).as("not stopped while the start goes on").isEqualTo(1);

    try (AcquirerListener listener =
        AcquirerListener.open(SwitchConfig.builder().port(0).build(), new AcquirerHandler())) {
      opened.complete(Optional.of(listener));

      assertThat(stopped.await(30, SECONDS)).isTrue();
      assertThat(listener.isTerminated()).isTrue();
    }
  }

  private static int portIn(List<String> lines) {
    Matcher matcher =
        lines.stream().map(STARTED::matcher).filter(Matcher::find).findFirst().orElseThrow();
    return Integer.parseInt(matcher.group(1));
  }

  private static Thread collectErrorOutput(Process process, List<String> lines) {
    return Thread.ofPlatform()
        .daemon()
        .name("test-switch-output")
        .start(() -> {
          try (BufferedReader reader =
              new BufferedReader(new InputStreamReader(process.getErrorStream(), UTF_8))) {
            reader.lines().forEach(lines::add);
          } catch (IOException e) {
            lines.add("test: " + e);
          }
        });
  }

  private static Process start(Class<?> program, String... args)
      throws IOException, URISyntaxException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Duser.timezone=UTC");
    command.add("-cp");
    command.add(classPath());
    command.add(program.getName());
    command.addAll(List.of(args));
    return new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
  }

  private static String classPath() throws URISyntaxException {
    List<String> entries = new ArrayList<>();
    for (Class<?> type :
        Stream.of(SwitchProcess.class, SwitchMain.class, IsoCodec.class).toList()) {
      entries.add(
          Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    }
    return String.join(File.pathSeparator, entries);
  }
}
