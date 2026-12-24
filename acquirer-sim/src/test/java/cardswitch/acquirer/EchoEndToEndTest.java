package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import cardswitch.server.AcquirerHandler;
import cardswitch.server.AcquirerListener;
import cardswitch.server.SwitchConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class EchoEndToEndTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-23T09:38:17Z"), ZoneOffset.UTC);
  private static final Duration WAIT = Duration.ofSeconds(20);

  private final ByteArrayOutputStream output = new ByteArrayOutputStream();

  private int run(String... args) {
    return AcquirerSimMain.run(args, new PrintStream(output, true, UTF_8), CLOCK);
  }

  private int echo(int port, String... more) {
    String[] args = new String[3 + more.length];
    args[0] = "echo";
    args[1] = "--port";
    args[2] = Integer.toString(port);
    System.arraycopy(more, 0, args, 3, more.length);
    return run(args);
  }

  private String output() {
    return output.toString(UTF_8).replace(System.lineSeparator(), "\n");
  }

  @Test
  void threeEchoesAgainstTheSwitch_areAllMatched() throws IOException {
    SwitchConfig config = SwitchConfig.builder().port(0).build();
    // An echo needs no journal and no issuer, so there is nothing to decide an authorization.
    AcquirerHandler handler = new AcquirerHandler(CLOCK, (conn, request, at) -> Optional.empty());
    try (AcquirerListener listener = AcquirerListener.open(config, handler)) {
      assertThat(echo(listener.port(), "--count", "3")).isZero();

      assertThat(output().replaceAll("\\(\\d+ ms\\)", "(n ms)"))
          .isEqualTo(
              """
              connected 127.0.0.1:%d
              sent 0800 stan=000001 f7=1223093817 f70=301
              recv 0810 stan=000001 rc=00 matched (n ms)
              sent 0800 stan=000002 f7=1223093817 f70=301
              recv 0810 stan=000002 rc=00 matched (n ms)
              sent 0800 stan=000003 f7=1223093817 f70=301
              recv 0810 stan=000003 rc=00 matched (n ms)
              echo ok: 3/3 matched
              """
                  .formatted(listener.port()));
    }
  }

  @Test
  void noAnswer_timesOutAndEndsTheRun() throws Exception {
    try (FakeSwitch server = new FakeSwitch((request, socket, writer) -> true)) {
      assertThat(echo(server.port(), "--count", "3", "--timeout-ms", "200")).isEqualTo(1);
    }

    assertThat(output())
        .contains("timeout stan=000001 after 200 ms\n", "echo failed: 0/3 matched\n")
        .doesNotContain("stan=000002");
  }

  @Test
  void anAnswerWithAnotherStan_isUnmatched() throws Exception {
    FakeSwitch.Behaviour otherStan =
        (request, socket, writer) -> {
          writer.write(answer(request, "000999", ResponseCode.APPROVED));
          return false;
        };
    try (FakeSwitch server = new FakeSwitch(otherStan)) {
      assertThat(echo(server.port())).isEqualTo(1);
    }

    assertThat(output())
        .contains(
            "recv 0810 stan=000999 rc=00 unmatched\n",
            "connection closed stan=000001\n",
            "echo failed: 0/1 matched\n");
  }

  @Test
  void anUnmatchedAnswer_doesNotStopTheWaitForTheRightOne() throws Exception {
    FakeSwitch.Behaviour wrongThenRight =
        (request, socket, writer) -> {
          writer.write(answer(request, "000999", ResponseCode.APPROVED));
          writer.write(answer(request, stanOf(request), ResponseCode.APPROVED));
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(wrongThenRight)) {
      assertThat(echo(server.port())).isZero();
    }

    assertThat(output()).contains("unmatched\n", "echo ok: 1/1 matched\n");
  }

  @Test
  void anAnswerWithAnotherCode_failsButTheRunGoesOn() throws Exception {
    FakeSwitch.Behaviour systemError =
        (request, socket, writer) -> {
          writer.write(answer(request, stanOf(request), ResponseCode.SYSTEM_ERROR));
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(systemError)) {
      assertThat(echo(server.port(), "--count", "2")).isEqualTo(1);
    }

    assertThat(output())
        .contains(
            "recv 0810 stan=000001 rc=96 matched",
            "recv 0810 stan=000002 rc=96 matched",
            "echo failed: 2/2 matched, 0/2 approved\n");
  }

  @Test
  void answersThatCannotBeUsed_areReportedAsUnmatched() throws Exception {
    FakeSwitch.Behaviour unusable =
        (request, socket, writer) -> {
          // Too short to split into fields.
          writer.write("0810 no bitmap".getBytes(US_ASCII));
          // A response without field 39 splits into fields but is not valid.
          byte[] withoutCode = IsoCodec.encode(request);
          withoutCode[2] = '1';
          writer.write(withoutCode);
          return false;
        };
    try (FakeSwitch server = new FakeSwitch(unusable)) {
      assertThat(echo(server.port())).isEqualTo(1);
    }

    assertThat(output())
        .containsPattern("recv unreadable fault=[A-Z_]+ unmatched")
        .contains("recv 0810 stan=000001 invalid unmatched\n", "echo failed: 0/1 matched\n");
  }

  @Test
  void aFrameLengthOutOfBounds_endsTheRun() throws Exception {
    FakeSwitch.Behaviour badLength =
        (request, socket, writer) -> {
          socket.getOutputStream().write(new byte[] {0, 1});
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(badLength)) {
      assertThat(echo(server.port(), "--count", "2")).isEqualTo(1);
    }

    assertThat(output())
        .contains("bad frame stan=000001: ", "echo failed: 0/2 matched\n")
        .doesNotContain("stan=000002");
  }

  @Test
  void nothingListening_exitsWith2() throws IOException {
    // Bound but not listening: the port is refused, and no other test can be given it meanwhile.
    try (Socket taken = new Socket()) {
      taken.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      int port = taken.getLocalPort();

      assertThat(echo(port)).isEqualTo(2);
      assertThat(output()).startsWith("acquirer-sim: can't connect to 127.0.0.1:" + port);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "load",
        "echo --port",
        "echo --port x",
        "echo --port 0",
        "echo --port 65536",
        "echo --count 0",
        "echo --count 1000001",
        "echo --timeout-ms 0",
        "echo --timeout-ms 86400001",
        "echo --count 1 --count 2",
        "echo --speed 3"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    assertThat(run(arguments.isEmpty() ? new String[0] : arguments.split(" "))).isEqualTo(2);
    assertThat(output()).contains("usage: acquirer-sim echo ");
  }

  private static String stanOf(IsoMessage request) {
    return request.get(Field.STAN).orElseThrow();
  }

  private static byte[] answer(IsoMessage request, String stan, ResponseCode code) {
    return IsoCodec.encode(
        IsoMessage.builder(Mti.NETWORK_RESPONSE)
            .set(
                Field.TRANSMISSION_DATE_TIME,
                request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow())
            .set(Field.STAN, stan)
            .set(Field.NETWORK_MANAGEMENT_CODE, "301")
            .responseCode(code)
            .build());
  }

  /**
   * A server for one connection that answers as a test says. One platform thread reads and writes
   * it in turn.
   */
  private static final class FakeSwitch implements AutoCloseable {

    @FunctionalInterface
    interface Behaviour {
      /** Returns false to close the connection. */
      boolean on(IsoMessage request, Socket socket, FrameWriter writer) throws IOException;
    }

    private final ServerSocket server;
    private final CompletableFuture<Void> served = new CompletableFuture<>();

    FakeSwitch(Behaviour behaviour) throws IOException {
      server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      server.setSoTimeout(Math.toIntExact(WAIT.toMillis()));
      Thread.ofPlatform().daemon().name("test-fake-switch").start(() -> serve(behaviour));
    }

    int port() {
      return server.getLocalPort();
    }

    private void serve(Behaviour behaviour) {
      try (Socket socket = server.accept()) {
        FrameReader reader = FrameReader.of(socket, FrameLimits.DEFAULT);
        FrameWriter writer = new FrameWriter(socket.getOutputStream(), FrameLimits.DEFAULT);
        Optional<byte[]> frame = reader.next(WAIT);
        while (frame.isPresent()
            && behaviour.on(
                ((DecodeResult.Valid) IsoCodec.decode(frame.get())).message(), socket, writer)) {
          frame = reader.next(WAIT);
        }
        served.complete(null);
      } catch (IOException | RuntimeException e) {
        served.completeExceptionally(e);
      }
    }

    /** Fails the test if the server itself failed. */
    @Override
    public void close() throws IOException, ExecutionException, TimeoutException {
      try {
        served.get(WAIT.toMillis(), MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted while waiting for the fake switch", e);
      } finally {
        server.close();
      }
    }
  }
}
