package cardswitch.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/** Reads the metrics of the switch, over a plain socket or from the text. Every wait is limited. */
final class Scrape {

  private static final Duration WAIT = Duration.ofSeconds(20);

  private Scrape() {}

  static Socket connect(int port) throws IOException {
    return connect(port, 0);
  }

  /**
   * @param receiveBuffer bytes, or 0 for the system's default. It has to be set before connecting
   */
  static Socket connect(int port, int receiveBuffer) throws IOException {
    Socket socket = new Socket();
    if (receiveBuffer > 0) {
      socket.setReceiveBufferSize(receiveBuffer);
    }
    socket.setSoTimeout(Math.toIntExact(WAIT.toMillis()));
    socket.connect(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), port),
        Math.toIntExact(WAIT.toMillis()));
    return socket;
  }

  static void send(Socket socket, String text) throws IOException {
    socket.getOutputStream().write(text.getBytes(UTF_8));
  }

  /** Status line, headers and body of one request, after which the connection closes. */
  static String request(int port, String method, String path) throws IOException {
    try (Socket socket = connect(port)) {
      send(
          socket,
          method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
      return new String(socket.getInputStream().readAllBytes(), UTF_8);
    }
  }

  /** The text of {@code /metrics}. */
  static String metrics(int port) {
    try {
      String response = request(port, "GET", "/metrics");
      if (!response.startsWith("HTTP/1.1 200 ")) {
        throw new AssertionError("no metrics: " + response.lines().findFirst().orElse("nothing"));
      }
      return response.substring(response.indexOf("\r\n\r\n") + 4);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * The value of the one series with this name and all these labels, such as {@code rc="00"}. Fails
   * if there is none or more than one.
   */
  static double value(String text, String name, String... labels) {
    List<String> lines =
        text.lines()
            .filter(line -> line.startsWith(name + "{") || line.startsWith(name + " "))
            .filter(line -> Stream.of(labels).allMatch(line::contains))
            .toList();
    if (lines.size() != 1) {
      throw new AssertionError(
          lines.size() + " series " + name + " " + List.of(labels) + " in " + lines);
    }
    String line = lines.getFirst();
    return Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
  }
}
