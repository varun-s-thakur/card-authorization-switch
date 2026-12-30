package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The HTTP side of docs/design.md section 39, with a text of the test's own. */
@Timeout(60)
class MetricsServerTest {

  private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
  private static final String TEXT = "up 1.0\n";

  private MetricsServer server;

  @AfterEach
  void close() {
    if (server != null) {
      server.close();
      assertThat(server.isTerminated()).as("no thread is left").isTrue();
    }
  }

  private int open(String text) throws IOException {
    server = MetricsServer.open(LOOPBACK, 0, () -> text);
    return server.port();
  }

  @Test
  void metrics_areAnsweredAsPrometheusText() throws IOException {
    int port = open(TEXT);

    String response = Scrape.request(port, "GET", "/metrics");

    assertThat(response)
        .startsWith("HTTP/1.1 200 ")
        .containsIgnoringCase("Content-type: text/plain; version=0.0.4; charset=utf-8")
        .endsWith("\r\n\r\n" + TEXT);
  }

  @Test
  void anyOtherPathOrMethod_getsNothing() throws IOException {
    int port = open(TEXT);

    for (String path : List.of("/", "/metricsx", "/metrics/x", "/other", "/%6Detrics")) {
      assertThat(Scrape.request(port, "GET", path))
          .as(path)
          .startsWith("HTTP/1.1 404 ")
          .doesNotContain(TEXT);
    }
    assertThat(Scrape.request(port, "POST", "/metrics"))
        .startsWith("HTTP/1.1 405 ")
        .doesNotContain(TEXT);
  }

  @Test
  void aTextThatCantBeMade_isAnErrorAndTheNextOneWorks() throws IOException {
    boolean[] fail = {true};
    server =
        MetricsServer.open(
            LOOPBACK,
            0,
            () -> {
              if (fail[0]) {
                fail[0] = false;
                throw new IllegalStateException("by the test");
              }
              return TEXT;
            });

    try (Logs logs = Logs.of(MetricsServer.class)) {
      assertThat(Scrape.request(server.port(), "GET", "/metrics")).startsWith("HTTP/1.1 500 ");
      assertThat(logs.lines(Level.SEVERE, "event=bug"))
          .containsExactly("event=bug error=java.lang.IllegalStateException in=metrics");
    }
    assertThat(Scrape.metrics(server.port())).isEqualTo(TEXT);
  }

  @Test
  void aPortInUse_isAnException() throws IOException {
    try (ServerSocket taken = new ServerSocket(0, 1, LOOPBACK)) {
      assertThatThrownBy(() -> MetricsServer.open(LOOPBACK, taken.getLocalPort(), () -> TEXT))
          .isInstanceOf(IOException.class);
    }
  }

  @Test
  void aRequestThatDoesNotEnd_isCutOffAndHoldsUpNoOther() throws IOException {
    int port = open(TEXT);
    try (Socket slow = Scrape.connect(port)) {
      Scrape.send(slow, "GET /metr");

      assertThat(Scrape.metrics(port)).isEqualTo(TEXT);

      // The end, long before the socket's own timeout of 20 s.
      assertThat(readToTheEnd(slow)).isZero();
    }
  }

  /** The JDK's limit on a request does not count before its first byte. */
  @Test
  void aConnectionThatSendsNothing_isClosed() throws IOException {
    int port = open(TEXT);
    try (Socket silent = Scrape.connect(port)) {
      assertThat(readToTheEnd(silent)).isZero();
    }
    // Without this the close would still come, only up to 10 s late.
    assertThat(System.getProperty("sun.net.httpserver.clockTick")).isEqualTo("1000");
  }

  @Test
  void aCallerThatDoesNotRead_isCutOffAndHoldsUpNoOther() throws IOException {
    // Far more than the two socket buffers hold, so that the write has to block.
    String large = "x".repeat(32 << 20);
    try (Logs logs = Logs.ofEveryLevel(MetricsServer.class)) {
      int port = open(large);
      try (Socket slow = Scrape.connect(port, 4096)) {
        Scrape.send(slow, "GET /metrics HTTP/1.1\r\nHost: localhost\r\n\r\n");

        assertThat(Scrape.request(port, "GET", "/other")).startsWith("HTTP/1.1 404 ");
        Await.until(
            "the server to give up",
            () -> !logs.lines(Level.FINE, "event=metrics_answer_lost").isEmpty());

        assertThat(readToTheEnd(slow)).isLessThan(large.length());
      }
    }
  }

  @Test
  void aboveTheCap_aConnectionIsClosedAtOnce() throws IOException {
    int port = open(TEXT);
    List<Socket> open = new ArrayList<>();
    try {
      for (int i = 0; i < MetricsServer.MOST_CONNECTIONS; i++) {
        Socket socket = Scrape.connect(port);
        open.add(socket);
        Scrape.send(socket, "GET /metr");
      }
      try (Socket over = Scrape.connect(port)) {
        Scrape.send(over, "GET /metrics HTTP/1.1\r\nHost: localhost\r\n\r\n");

        assertThat(readToTheEnd(over)).isZero();
      }
    } finally {
      for (Socket socket : open) {
        socket.close();
      }
    }
  }

  @Test
  void aRequestWithTooManyHeaders_isRefusedAndTheNextOneWorks() throws IOException {
    int port = open(TEXT);

    assertThat(answerTo(port, headers(50, 1))).startsWith("HTTP/1.1 200 ");
    assertThat(answerTo(port, headers(51, 1))).doesNotContain(TEXT, "HTTP/1.1 200");
    assertThat(Scrape.metrics(port)).isEqualTo(TEXT);
  }

  @Test
  void aRequestWithTooLargeHeaders_isRefusedAndTheNextOneWorks() throws IOException {
    int port = open(TEXT);

    // Few headers, so that only their size can be the reason.
    assertThat(answerTo(port, headers(6, 1_900))).startsWith("HTTP/1.1 200 ");
    assertThat(answerTo(port, headers(6, 2_100))).doesNotContain(TEXT, "HTTP/1.1 200");
    assertThat(Scrape.metrics(port)).isEqualTo(TEXT);
  }

  /** So many headers, each with a name of its own and a value of so many characters. */
  private static String headers(int count, int valueLength) {
    StringBuilder headers = new StringBuilder("Host: localhost\r\nConnection: close\r\n");
    for (int i = 2; i < count; i++) {
      headers.append("X-").append(i).append(": ").append("v".repeat(valueLength)).append("\r\n");
    }
    return headers.toString();
  }

  /** What came back until the connection ended, orderly or by a reset. */
  private static String answerTo(int port, String headers) throws IOException {
    try (Socket socket = Scrape.connect(port)) {
      Scrape.send(socket, "GET /metrics HTTP/1.1\r\n" + headers + "\r\n");
      ByteArrayOutputStream answer = new ByteArrayOutputStream();
      try {
        socket.getInputStream().transferTo(answer);
      } catch (SocketException reset) {
        // Also the end.
      }
      return answer.toString(UTF_8);
    }
  }

  /** How many bytes came before the end, orderly or by a reset. A timeout is not an end. */
  private static long readToTheEnd(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    byte[] buffer = new byte[1 << 16];
    long total = 0;
    try {
      for (int count = in.read(buffer); count >= 0; count = in.read(buffer)) {
        total += count;
      }
    } catch (SocketException reset) {
      // Also the end.
    }
    return total;
  }

  @Test
  void theTextIsSentAsUtf8_withItsLengthInBytes() throws IOException {
    String text = "# HELP up \u00e9\nup 1.0\n";
    int port = open(text);

    assertThat(Scrape.request(port, "GET", "/metrics"))
        .containsIgnoringCase("Content-length: " + text.getBytes(UTF_8).length)
        .endsWith(text);
  }
}
