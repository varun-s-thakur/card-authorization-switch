package cardswitch.admin;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import org.apache.coyote.AbstractProtocol;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/** The real program on a port of its own, and a caller of it. */
final class RunningAdmin implements AutoCloseable {

  private final ConfigurableApplicationContext context;
  private final HttpClient http = HttpClient.newHttpClient();
  private final int port;

  private RunningAdmin(ConfigurableApplicationContext context) {
    this.context = context;
    this.port = ((WebServerApplicationContext) context).getWebServer().getPort();
  }

  static RunningAdmin start(AdminDatabase database, URI prometheus) {
    return start(
        new AdminConfig("127.0.0.1", 0, database.url(), AdminDatabase.PASSWORD, prometheus));
  }

  /** With another time between two snapshots of the stream. */
  static RunningAdmin start(AdminDatabase database, URI prometheus, Duration streamInterval) {
    return start(
        new AdminConfig(
            "127.0.0.1", 0, database.url(), AdminDatabase.PASSWORD, prometheus, streamInterval));
  }

  /** With the built console too. */
  static RunningAdmin start(AdminDatabase database, URI prometheus, Path console) {
    return start(
        new AdminConfig("127.0.0.1", 0, database.url(), AdminDatabase.PASSWORD, prometheus)
            .withConsole(console));
  }

  private static RunningAdmin start(AdminConfig config) {
    return new RunningAdmin(AdminMain.start(config));
  }

  Streams streams() {
    return context.getBean(Streams.class);
  }

  HikariDataSource dataSource() {
    return context.getBean(HikariDataSource.class);
  }

  InetAddress listensOn() {
    return protocol().getAddress();
  }

  int mostConnections() {
    return protocol().getMaxConnections();
  }

  private AbstractProtocol<?> protocol() {
    var server = (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
    return (AbstractProtocol<?>) server.getTomcat().getConnector().getProtocolHandler();
  }

  int port() {
    return port;
  }

  HttpResponse<String> get(String pathAndQuery) throws IOException, InterruptedException {
    return send("GET", pathAndQuery);
  }

  HttpResponse<String> send(String method, String pathAndQuery)
      throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .timeout(Duration.ofSeconds(20))
            .build(),
        BodyHandlers.ofString());
  }

  /** Sends exactly these lines and reads the whole answer. */
  String raw(String requestLine, String... headers) throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket.setSoTimeout(10_000);
      StringBuilder request = new StringBuilder(requestLine).append("\r\n");
      for (String header : headers) {
        request.append(header).append("\r\n");
      }
      request.append("Connection: close\r\n\r\n");
      socket.getOutputStream().write(request.toString().getBytes(ISO_8859_1));
      return new String(socket.getInputStream().readAllBytes(), ISO_8859_1);
    }
  }

  @Override
  public void close() {
    http.close();
    context.close();
  }
}
