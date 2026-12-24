package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** A program that a test runs in a JVM of its own, with the lines it writes to its error output. */
final class TestProgram implements AutoCloseable {

  private final Process process;
  private final List<String> lines = new CopyOnWriteArrayList<>();
  private final Thread output;

  private TestProgram(Process process) {
    this.process = process;
    this.output =
        Thread.ofPlatform().daemon().name("test-program-output").start(this::collectLines);
  }

  /** Starts it on the class path of the test. */
  static TestProgram start(Class<?> main, Map<String, String> environment, String... args)
      throws IOException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Duser.timezone=UTC");
    command.add(main.getName());
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command);
    // Not as an argument: it is long, and Windows limits the length of a command.
    builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
    builder.environment().putAll(environment);
    return new TestProgram(builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
  }

  List<String> lines() {
    return List.copyOf(lines);
  }

  /** What {@link SwitchProcess} takes as the signal to stop. */
  void endInput() throws IOException {
    process.getOutputStream().close();
  }

  /** Waits for the exit and for the last line. */
  int awaitExit() throws InterruptedException {
    assertThat(process.waitFor(30, SECONDS)).as("the program has exited").isTrue();
    output.join(SECONDS.toMillis(10));
    return process.exitValue();
  }

  private void collectLines() {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(process.getErrorStream(), UTF_8))) {
      reader.lines().forEach(lines::add);
    } catch (IOException e) {
      lines.add("test: " + e);
    }
  }

  @Override
  public void close() {
    process.destroyForcibly();
  }
}
