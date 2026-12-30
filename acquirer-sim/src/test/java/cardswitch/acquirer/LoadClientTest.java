package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.HdrHistogram.EncodableHistogram;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The {@code load} command against a fake switch. Only counts are checked, and fake time. */
@Timeout(60)
class LoadClientTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-23T09:38:17Z"), ZoneOffset.UTC);

  /** The first trace number of a run that starts at that time. */
  private static final int FIRST_STAN = 495_021;

  private static final String BIN = "99000101";
  private static final long AMOUNT = 100;
  private static final Duration TIMEOUT = Duration.ofSeconds(20);
  private static final List<Pan> CARDS = TestCards.deck(BIN, 3, 7);

  private final ByteArrayOutputStream output = new ByteArrayOutputStream();

  /** Time that moves only when the sender waits for it or a test moves it. */
  private static final class FakeTicker implements Ticker {

    private final AtomicLong now = new AtomicLong(1_000);

    @Override
    public long nanos() {
      return now.get();
    }

    @Override
    public void sleepUntil(long deadline) {
      now.accumulateAndGet(deadline, Math::max);
    }

    void advance(Duration duration) {
      now.addAndGet(duration.toNanos());
    }
  }

  private String output() {
    return output.toString(UTF_8).replace(System.lineSeparator(), "\n");
  }

  private PrintStream out() {
    return new PrintStream(output, true, UTF_8);
  }

  private int load(LoadPlan plan, int port, Ticker ticker, LoadClient.Limits limits) {
    LoadClient.Target target =
        new LoadClient.Target("127.0.0.1", port, CARDS, AMOUNT, Optional.empty());
    return new LoadClient(plan, target, limits, CLOCK, ticker, out()).run();
  }

  private static LoadPlan plan(int tps, int connections, int seconds, Duration timeout) {
    return new LoadPlan(tps, connections, Duration.ZERO, Duration.ofSeconds(seconds), timeout);
  }

  private static String stanOf(IsoMessage request) {
    return request.get(Field.STAN).orElseThrow();
  }

  /** The number of the request in its run, from 0, which the retrieval reference carries. */
  private static int numberOf(IsoMessage request) {
    return Integer.parseInt(request.get(Field.RETRIEVAL_REFERENCE).orElseThrow().substring(3)) - 1;
  }

  private static void approve(IsoMessage request, cardswitch.iso.frame.FrameWriter writer)
      throws IOException {
    writer.write(AuthorizationClientTest.answer(request, stanOf(request), ResponseCode.APPROVED));
  }

  /** A figure of the report: the number after {@code name=} on the line that starts so. */
  private double figure(String line, String name) {
    Matcher found =
        Pattern.compile(
                "^" + Pattern.quote(line) + ".*?\\b" + Pattern.quote(name) + "=([0-9.]+)",
                Pattern.MULTILINE)
            .matcher(output());
    assertThat(found.find()).as("%s on the line '%s' in:%n%s", name, line, output()).isTrue();
    return Double.parseDouble(found.group(1));
  }

  /**
   * The switch takes a second over request 11 of 30, which are due 100 ms apart. One request may
   * wait at a time, so the ones after it go out late. Their latency counts from when they were due,
   * not from when they were sent, so the second shows in them too.
   */
  @Test
  void aSwitchThatStallsForASecond_showsThatSecondInThePercentiles() throws Exception {
    FakeTicker ticker = new FakeTicker();
    AtomicInteger received = new AtomicInteger();
    FakeSwitch.Behaviour stallsOnce =
        (request, socket, writer) -> {
          if (received.incrementAndGet() == 11) {
            ticker.advance(Duration.ofSeconds(1));
          }
          approve(request, writer);
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(stallsOnce)) {
      int code =
          load(
              plan(10, 1, 3, TIMEOUT),
              server.port(),
              ticker,
              new LoadClient.Limits(1, Duration.ofSeconds(30)));

      assertThat(code).as(output()).isZero();
    }

    // 20 requests take no time, and 10 take 1000, 900, ... 100 ms.
    assertThat(figure("latency", "p50")).isZero();
    assertThat(figure("latency", "p90")).isBetween(699.0, 702.0);
    assertThat(figure("latency", "max")).isBetween(999.0, 1002.0);
    assertThat(figure("send lag", "max")).isBetween(899.0, 902.0);
    assertThat(output()).contains("warning: sends were late");
    // Only the requests that were due during the stall were held up, not every one that found the
    // one place taken for a moment.
    Matcher waited = Pattern.compile("waited for a place: ([0-9]+)").matcher(output());
    assertThat(waited.find()).isTrue();
    assertThat(Integer.parseInt(waited.group(1))).isBetween(1, 10);
  }

  @Test
  void answersInAnotherOrder_areEachMatched() throws Exception {
    List<IsoMessage> held = new ArrayList<>();
    FakeSwitch.Behaviour reversed =
        (request, socket, writer) -> {
          held.add(request);
          if (held.size() == 50) {
            // Every request is in hand at once: the sender did not wait for an answer.
            for (int i = held.size() - 1; i >= 0; i--) {
              approve(held.get(i), writer);
            }
          }
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(reversed)) {
      assertThat(
              load(
                  plan(50, 1, 1, TIMEOUT), server.port(), Ticker.SYSTEM, LoadClient.Limits.DEFAULT))
          .as(output())
          .isZero();
    }

    assertThat(output()).contains("planned=50 sent=50 answered=50 unmatched=0\n");
  }

  @Test
  void aRequestWithoutAnAnswer_isCountedAsATimeout_andNamedBesideThePercentiles() throws Exception {
    FakeSwitch.Behaviour losesOne =
        (request, socket, writer) -> {
          if (numberOf(request) != 4) {
            approve(request, writer);
          }
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(losesOne)) {
      assertThat(
              load(
                  plan(20, 1, 1, Duration.ofSeconds(3)),
                  server.port(),
                  Ticker.SYSTEM,
                  LoadClient.Limits.DEFAULT))
          .as(output())
          .isEqualTo(AcquirerSimMain.RUN_FAILED);
    }

    assertThat(output())
        .contains(
            "planned=20 sent=20 answered=19 unmatched=0\n",
            "no answer: timeout=1 connection-lost=0 not-sent=0\n",
            "(19 answered, 1 without an answer and not in these figures)",
            "load failed\n");
  }

  /**
   * Before its own answer, request 3 gets one with another trace number, and one that differs in
   * the amount only and would count as {@code 51}.
   */
  @Test
  void anAnswerToNothing_isCountedAsUnmatched() throws Exception {
    FakeSwitch.Behaviour strays =
        (request, socket, writer) -> {
          if (numberOf(request) == 2) {
            writer.write(AuthorizationClientTest.answer(request, "000001", ResponseCode.APPROVED));
            IsoMessage otherAmount =
                AuthorizationClient.request(
                    request.pan().orElseThrow(),
                    AMOUNT + 1,
                    stanOf(request),
                    request.get(Field.RETRIEVAL_REFERENCE).orElseThrow(),
                    CLOCK.instant());
            writer.write(
                AuthorizationClientTest.answer(
                    otherAmount, stanOf(request), ResponseCode.INSUFFICIENT_FUNDS));
          }
          approve(request, writer);
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(strays)) {
      assertThat(
              load(
                  plan(20, 1, 1, TIMEOUT), server.port(), Ticker.SYSTEM, LoadClient.Limits.DEFAULT))
          .as(output())
          .isZero();
    }

    assertThat(output()).contains("planned=20 sent=20 answered=20 unmatched=2\n", "codes: 00=20\n");
  }

  /** Connection 2 has the requests of odd number, and is closed at the third of them. */
  @Test
  void aConnectionThatCloses_hasItsRequestsCounted_andTheRunGoesOnWithTheOther() throws Exception {
    FakeSwitch.Behaviour closesOne =
        (request, socket, writer) -> {
          if (numberOf(request) == 5) {
            // Closed for writing first, and read to the end: a close with requests unread would
            // reset the connection and could take the answers before it along.
            socket.shutdownOutput();
            socket.getInputStream().transferTo(OutputStream.nullOutputStream());
            return false;
          }
          approve(request, writer);
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(2, closesOne)) {
      assertThat(
              load(
                  plan(20, 2, 1, TIMEOUT), server.port(), Ticker.SYSTEM, LoadClient.Limits.DEFAULT))
          .as(output())
          .isEqualTo(AcquirerSimMain.RUN_FAILED);
    }

    assertThat(output()).contains("connection 2 ", "planned=20 ", "answered=12 ");
    double lost = figure("no answer", "connection-lost");
    double notSent = figure("no answer", "not-sent");
    assertThat(lost).isPositive();
    assertThat(lost + notSent).isEqualTo(8);
    assertThat(figure("no answer", "timeout")).isZero();
  }

  /** Nothing is answered: five may wait, and after the last send the rest is given up. */
  @Test
  void atTheCapTheSenderWaits_andASenderThatIsTooFarBehindStops() throws Exception {
    AtomicInteger received = new AtomicInteger();
    FakeSwitch.Behaviour silent =
        (request, socket, writer) -> {
          received.incrementAndGet();
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(silent)) {
      assertThat(
              load(
                  plan(1_000, 1, 1, Duration.ofSeconds(1)),
                  server.port(),
                  Ticker.SYSTEM,
                  new LoadClient.Limits(5, Duration.ofSeconds(30))))
          .as(output())
          .isEqualTo(AcquirerSimMain.RUN_FAILED);
    }

    // Five at the start and five each time those have timed out, until 2 s after the start.
    assertThat(received.get()).isBetween(5, 15);
    assertThat(figure("planned", "sent")).isEqualTo(received.get());
    assertThat(figure("no answer", "timeout")).isEqualTo(received.get());
    assertThat(figure("no answer", "not-sent")).isEqualTo(1_000 - received.get());
    assertThat(figure("send lag", "max")).isPositive();
    assertThat(output())
        .contains("latency ms from the planned send time (0 answered, 1000 ", "none");
  }

  /** A switch that reads nothing, with a small receive buffer: the write stops for good. */
  @Test
  void aWriteThatDoesNotEnd_closesTheConnection() throws Exception {
    try (ServerSocket server = new ServerSocket()) {
      server.setReceiveBufferSize(1_024);
      server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      server.setSoTimeout(20_000);
      List<Socket> accepted = new CopyOnWriteArrayList<>();
      Thread.ofPlatform()
          .daemon()
          .start(() -> {
            try {
              accepted.add(server.accept());
            } catch (IOException e) {
              throw new AssertionError("no connection", e);
            }
          });

      // Far more bytes than the buffers of a loopback connection hold.
      int code =
          load(
              plan(100_000, 1, 2, Duration.ofSeconds(30)),
              server.getLocalPort(),
              Ticker.SYSTEM,
              new LoadClient.Limits(1_000_000, Duration.ofMillis(500)));

      assertThat(code).isEqualTo(AcquirerSimMain.RUN_FAILED);
      for (Socket socket : accepted) {
        socket.close();
      }
    }

    assertThat(output()).contains("connection 1 closed, as a write did not end within 500 ms\n");
    assertThat(figure("planned", "sent")).isLessThan(200_000);
    assertThat(figure("no answer", "connection-lost")).isEqualTo(figure("planned", "sent"));
    // The write that was cut off counts too: it is why the run stopped.
    assertThat(figure("send lag", "longest write ms")).isGreaterThanOrEqualTo(500);
  }

  /** The warm-up is sent like the rest and left out of the figures. */
  @Test
  void theRequestsAreNumberedOverTheConnections_andTheWarmUpIsNotMeasured() throws Exception {
    List<IsoMessage> received = new CopyOnWriteArrayList<>();
    FakeSwitch.Behaviour codes =
        (request, socket, writer) -> {
          received.add(request);
          int number = numberOf(request);
          ResponseCode code =
              number < 10
                  ? ResponseCode.DO_NOT_HONOUR
                  : number % 2 == 0 ? ResponseCode.APPROVED : ResponseCode.INSUFFICIENT_FUNDS;
          writer.write(AuthorizationClientTest.answer(request, stanOf(request), code));
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(2, codes)) {
      LoadPlan plan = new LoadPlan(10, 2, Duration.ofSeconds(1), Duration.ofSeconds(1), TIMEOUT);

      assertThat(load(plan, server.port(), new FakeTicker(), LoadClient.Limits.DEFAULT))
          .as(output())
          .isZero();
    }

    assertThat(output())
        .contains(
            "warm-up: planned=10 answered=10\n",
            "planned=10 sent=10 answered=10 unmatched=0\n",
            "codes: 00=5 51=5\n",
            "reached 10.0 answers/s over 1.0 s\n",
            "load ok\n");
    assertThat(received)
        .hasSize(20)
        .allSatisfy(request -> {
          int number = numberOf(request);
          assertThat(stanOf(request)).isEqualTo(Integer.toString(FIRST_STAN + number));
          assertThat(request.amount()).hasValue(AMOUNT);
          // A boolean, so that a failure can't print a card number.
          assertThat(request.pan().orElseThrow().equals(CARDS.get(number % CARDS.size())))
              .as("card of request %s", number)
              .isTrue();
        });
    assertThat(received.stream().map(LoadClientTest::numberOf).distinct()).hasSize(20);
  }

  @Test
  void theHistogramFileHoldsEveryLatency_andNoCardNumber(@TempDir Path folder) throws Exception {
    Path file = folder.resolve("latency.hlog");
    FakeSwitch.Behaviour approving =
        (request, socket, writer) -> {
          approve(request, writer);
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(2, approving)) {
      assertThat(
              command(
                  "load",
                  "--bin",
                  BIN,
                  "--port",
                  Integer.toString(server.port()),
                  "--connections",
                  "2",
                  "--tps",
                  "20",
                  "--duration-s",
                  "1",
                  "--histogram-out",
                  file.toString()))
          .as(output())
          .isZero();
    }

    // The path is not printed: the output must carry nothing that was typed.
    assertThat(output()).contains("histogram written\n").doesNotContain(file.toString());
    List<EncodableHistogram> read = new ArrayList<>();
    try (HistogramLogReader log = new HistogramLogReader(file.toFile())) {
      for (EncodableHistogram next = log.nextIntervalHistogram();
          next != null;
          next = log.nextIntervalHistogram()) {
        read.add(next);
      }
    }
    assertThat(read)
        .singleElement()
        .isInstanceOfSatisfying(
            Histogram.class, histogram -> assertThat(histogram.getTotalCount()).isEqualTo(20));
    String everything = Files.readString(file, UTF_8) + output();
    for (Pan card : TestCards.deck(BIN, 100, 1)) {
      // A boolean, so that a failure can't print a card number.
      assertThat(everything.contains(new String(card.digits()))).isFalse();
    }
  }

  private int command(String... args) {
    return AcquirerSimMain.run(args, out(), CLOCK);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "--connections 2 --tps 10 --duration-s 1",
        "--bin 99000101 --tps 10 --duration-s 1",
        "--bin 99000101 --connections 2 --duration-s 1",
        "--bin 99000101 --connections 2 --tps 10",
        "--bin 99000101 --connections 0 --tps 10 --duration-s 1",
        "--bin 99000101 --connections 65 --tps 10 --duration-s 1",
        "--bin 99000101 --connections 2 --tps 0 --duration-s 1",
        "--bin 99000101 --connections 2 --tps 100001 --duration-s 1",
        "--bin 99000101 --connections 2 --tps 10 --duration-s 0",
        "--bin 99000101 --connections 2 --tps 10 --duration-s 3601",
        "--bin 99000101 --connections 2 --tps 10 --duration-s 1 --warmup-s -1",
        "--bin 99000101 --connections 2 --tps 10 --duration-s 1 --warmup-s 3601",
        "--bin 99000101 --connections 2 --tps 10 --duration-s 1 --count 5",
      })
  void wrongArguments_endWithTwo(String arguments) {
    List<String> args = new ArrayList<>(List.of("load"));
    args.addAll(Arrays.asList(arguments.split(" ")));

    assertThat(command(args.toArray(String[]::new))).isEqualTo(AcquirerSimMain.CANNOT_RUN);

    assertThat(output()).contains("usage: acquirer-sim echo");
  }

  @Test
  void aFileNameWithManyDigits_isRefused_andNotRepeated() {
    String digits = "1".repeat(16);

    assertThat(
            command(
                "load",
                "--bin",
                BIN,
                "--connections",
                "1",
                "--tps",
                "1",
                "--duration-s",
                "1",
                "--histogram-out",
                "run-" + digits + ".hlog"))
        .isEqualTo(AcquirerSimMain.CANNOT_RUN);

    assertThat(output())
        .contains("the file name of --histogram-out must not hold 12 or more digits")
        .doesNotContain(digits);
  }

  /** Nothing is sent to a switch if the figures could not be kept. */
  @Test
  void aHistogramFileThatCannotBeWritten_endsTheRunBeforeAnythingIsSent(@TempDir Path folder)
      throws Exception {
    AtomicInteger received = new AtomicInteger();
    FakeSwitch.Behaviour counting =
        (request, socket, writer) -> {
          received.incrementAndGet();
          return true;
        };
    try (FakeSwitch server = new FakeSwitch(counting)) {
      assertThat(
              command(
                  "load",
                  "--bin",
                  BIN,
                  "--connections",
                  "1",
                  "--tps",
                  "1",
                  "--duration-s",
                  "1",
                  "--port",
                  Integer.toString(server.port()),
                  "--histogram-out",
                  folder.resolve("no/such.hlog").toString()))
          .isEqualTo(AcquirerSimMain.CANNOT_RUN);
    }

    assertThat(output()).contains("can't write the histogram file").doesNotContain("load:");
    assertThat(received).hasValue(0);
  }

  /** As with a disk that fills up during the run: the answers are all there, the file is not. */
  @Test
  void aHistogramWriteThatFailsAfterTheFileOpened_failsTheRun() throws Exception {
    AtomicInteger opened = new AtomicInteger();
    LoadClient.HistogramFile full =
        () -> {
          opened.incrementAndGet();
          return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
              throw new IOException("no space left, by the test");
            }
          };
        };
    FakeSwitch.Behaviour approving =
        (request, socket, writer) -> {
          approve(request, writer);
          return true;
        };
    int exitCode;
    try (FakeSwitch server = new FakeSwitch(approving)) {
      LoadClient.Target target =
          new LoadClient.Target("127.0.0.1", server.port(), CARDS, AMOUNT, Optional.of(full));
      exitCode =
          new LoadClient(
                  plan(20, 1, 1, TIMEOUT),
                  target,
                  LoadClient.Limits.DEFAULT,
                  CLOCK,
                  new FakeTicker(),
                  out())
              .run();
    }

    // Nothing else went wrong, so only the file can have failed the run.
    assertThat(opened).hasValue(1);
    assertThat(output()).contains("planned=20 sent=20 answered=20 ");
    assertThat(exitCode).as(output()).isEqualTo(AcquirerSimMain.RUN_FAILED);
    assertThat(output())
        .contains("acquirer-sim: writing the histogram file failed\n", "load failed\n")
        .doesNotContain("histogram written");
  }

  /** A switch that is down must not cost the result of the run before. */
  @Test
  void noSwitchToConnectTo_leavesTheHistogramFileAsItWas(@TempDir Path folder) throws Exception {
    Path file = Files.writeString(folder.resolve("latency.hlog"), "the run before", UTF_8);

    assertThat(
            command(
                "load",
                "--bin",
                BIN,
                "--connections",
                "1",
                "--tps",
                "1",
                "--duration-s",
                "1",
                "--port",
                Integer.toString(closedPort()),
                "--histogram-out",
                file.toString()))
        .isEqualTo(AcquirerSimMain.CANNOT_RUN);

    assertThat(file).hasContent("the run before");
  }

  private static int closedPort() throws IOException {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return server.getLocalPort();
    }
  }

  @Test
  void noSwitchToConnectTo_endsWithTwo() throws Exception {
    int port = closedPort();

    assertThat(
            command(
                "load",
                "--bin",
                BIN,
                "--connections",
                "1",
                "--tps",
                "1",
                "--duration-s",
                "1",
                "--port",
                Integer.toString(port)))
        .isEqualTo(AcquirerSimMain.CANNOT_RUN);

    assertThat(output()).contains("can't connect to 127.0.0.1:" + port);
  }
}
