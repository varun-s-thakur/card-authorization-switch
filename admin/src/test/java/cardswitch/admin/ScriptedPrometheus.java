package cardswitch.admin;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;

/** An HTTP server that answers the two query calls with what a test scripts. */
final class ScriptedPrometheus implements AutoCloseable {

  /** Gives the {@code result} array for one call, from its parameters. */
  private final Map<String, BiFunction<Instant, Instant, String>> answers =
      new ConcurrentHashMap<>();

  private final List<String> queries = new CopyOnWriteArrayList<>();
  private final HttpServer server;
  private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
  private volatile Duration delay = Duration.ZERO;
  private volatile int status = 200;
  private volatile String failing = "";

  ScriptedPrometheus() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.setExecutor(threads);
    server.start();
  }

  URI address() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
  }

  /** The result of a query, which is matched by its whole text. */
  void now(String query, String result) {
    answers.put("now " + query, (start, end) -> result);
  }

  void over(String query, BiFunction<Instant, Instant, String> result) {
    answers.put("over " + query, result);
  }

  void clear() {
    answers.clear();
    queries.clear();
    delay = Duration.ZERO;
    status = 200;
    failing = "";
  }

  void delay(Duration each) {
    delay = each;
  }

  void status(int code) {
    status = code;
  }

  /** This one query gets a 500, the others their answers. */
  void fail(String query) {
    failing = query;
  }

  /** How often a query was asked, {@code now} or {@code over}. */
  long asked(String query) {
    return queries.stream().filter(query::equals).count();
  }

  /** One series of an instant query: {@code issuer} may be null. */
  static String series(String issuer, String value) {
    return "{\"metric\":{"
        + (issuer == null ? "" : "\"issuer\":\"" + issuer + "\"")
        + "},\"value\":[1790000000.0,\""
        + value
        + "\"]}";
  }

  /** One series of a range query, from times to values. */
  static String range(String issuer, Map<Instant, String> values) {
    List<String> pairs = new ArrayList<>();
    values.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(sample ->
            pairs.add("[" + sample.getKey().getEpochSecond() + ",\"" + sample.getValue() + "\"]"));
    return "{\"metric\":{\"issuer\":\""
        + issuer
        + "\"},\"values\":["
        + String.join(",", pairs)
        + "]}";
  }

  static String result(String... series) {
    return "[" + String.join(",", series) + "]";
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      Map<String, String> parameters = new HashMap<>();
      for (String pair : exchange.getRequestURI().getRawQuery().split("&", -1)) {
        String[] parts = pair.split("=", 2);
        parameters.put(parts[0], URLDecoder.decode(parts[1], UTF_8));
      }
      boolean range = exchange.getRequestURI().getPath().endsWith("/query_range");
      String key = (range ? "over " : "now ") + parameters.get("query");
      queries.add(key.substring(key.indexOf(' ') + 1));
      sleep(delay);
      BiFunction<Instant, Instant, String> answer = answers.get(key);
      String result =
          answer == null
              ? "[]"
              : answer.apply(time(parameters.get("start")), time(parameters.get("end")));
      byte[] body =
          ("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":"
                  + result
                  + "}}")
              .getBytes(UTF_8);
      exchange.sendResponseHeaders(
          failing.equals(parameters.get("query")) ? 500 : status, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    }
  }

  private static Instant time(String seconds) {
    return seconds == null ? null : Instant.ofEpochSecond(Long.parseLong(seconds));
  }

  private static void sleep(Duration time) {
    try {
      Thread.sleep(time);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    server.stop(0);
    threads.shutdownNow();
  }
}
