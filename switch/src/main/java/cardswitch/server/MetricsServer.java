package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Answers {@code GET /metrics} on the JDK's HTTP server, on a port of its own (docs/design.md
 * section 39). Open until {@link #close()}.
 */
final class MetricsServer implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(MetricsServer.class.getName());

  private static final String PATH = "/metrics";
  private static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

  /** Above this the server closes a new connection at once. Also the cap on its threads. */
  static final int MOST_CONNECTIONS = 16;

  private static final int OK = 200;
  private static final int NOT_FOUND = 404;
  private static final int NOT_ALLOWED = 405;
  private static final int FAILED = 500;
  private static final long NO_BODY = -1;

  private static final long STOP_WAIT_MILLIS = 500;

  // The JDK's server has no limit on time or connections unless these are set, and it reads them
  // once, when its first server is made. A -D on the command line wins.
  static {
    setIfAbsent("jdk.httpserver.maxConnections", Integer.toString(MOST_CONNECTIONS));
    // Seconds: to send the whole request, and to take the whole answer.
    setIfAbsent("sun.net.httpserver.maxReqTime", "5");
    // Milliseconds between looks for connections that send nothing, which the limit above does not
    // cover. The default of 10 s would leave them for up to 15 s.
    setIfAbsent("sun.net.httpserver.clockTick", "1000");
    setIfAbsent("sun.net.httpserver.maxRspTime", "10");
    setIfAbsent("sun.net.httpserver.maxReqHeaders", "50");
    setIfAbsent("sun.net.httpserver.maxReqHeaderSize", "8192");
  }

  private final HttpServer server;
  // One virtual thread for each request under way. The connections cap them.
  private final ExecutorService threads;
  private final Supplier<String> text;

  private MetricsServer(HttpServer server, ExecutorService threads, Supplier<String> text) {
    this.server = server;
    this.threads = threads;
    this.text = text;
  }

  /**
   * Listens and starts to answer.
   *
   * @param text gives the whole answer. Called for each request, by many threads at once
   * @throws IOException if the address can't be bound
   */
  static MetricsServer open(InetAddress address, int port, Supplier<String> text)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress(address, port), 0);
    ExecutorService threads =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("metrics-", 1).factory());
    MetricsServer metrics = new MetricsServer(server, threads, text);
    server.createContext("/", metrics::handle);
    server.setExecutor(threads);
    server.start();
    LOG.log(
        INFO,
        "event=metrics_start address=" + address.getHostAddress() + " port=" + metrics.port());
    return metrics;
  }

  /** The port listened on, which the system chose if the configured one was 0. */
  int port() {
    return server.getAddress().getPort();
  }

  /** Stops at once: a scrape under way loses its answer. Blocks for about a second at most. */
  @Override
  public void close() {
    server.stop(0);
    threads.shutdownNow();
    try {
      if (!threads.awaitTermination(STOP_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
        LOG.log(ERROR, "event=bug error=metrics_threads_left_at_shutdown");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** True once no thread for a request is left. */
  boolean isTerminated() {
    return threads.isTerminated();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      // The path exactly: a context of the server also matches what only starts like it.
      if (!PATH.equals(exchange.getRequestURI().getRawPath())) {
        exchange.sendResponseHeaders(NOT_FOUND, NO_BODY);
      } else if (!exchange.getRequestMethod().equals("GET")) {
        exchange.getResponseHeaders().set("Allow", "GET");
        exchange.sendResponseHeaders(NOT_ALLOWED, NO_BODY);
      } else {
        answer(exchange);
      }
    }
  }

  private void answer(HttpExchange exchange) throws IOException {
    byte[] body;
    try {
      body = text.get().getBytes(UTF_8);
    } catch (RuntimeException e) {
      // The server would log it at a level that nobody reads.
      LOG.log(ERROR, "event=bug error=" + e.getClass().getName() + " in=metrics");
      exchange.sendResponseHeaders(FAILED, NO_BODY);
      return;
    }
    exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
    exchange.sendResponseHeaders(OK, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    } catch (IOException e) {
      // The caller hung up, or took too long and the server closed the connection.
      LOG.log(DEBUG, "event=metrics_answer_lost error=" + e.getClass().getSimpleName());
      throw e;
    }
  }

  private static void setIfAbsent(String property, String value) {
    if (System.getProperty(property) == null) {
      System.setProperty(property, value);
    }
  }
}
