package cardswitch.admin;

import static java.lang.System.Logger.Level.WARNING;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A small client of the two query calls of Prometheus, with the times of docs/design.md section 46:
 * 1 s to connect and 2 s for the whole call. A call that fails gives nothing, never an old or a
 * made up value.
 */
final class Prometheus implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(Prometheus.class.getName());

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(2);

  /** The 24 hours of 64 issuers at 15 s are about 10 MB. */
  private static final long MOST_BYTES = 32L * 1024 * 1024;

  /** One point of a series. {@code value} can be {@code NaN} or infinite. */
  record Sample(Instant at, double value) {}

  record Series(Map<String, String> labels, List<Sample> samples) {}

  /** A call that was sent. */
  record Call(CompletableFuture<HttpResponse<byte[]>> sent, long deadline) {}

  private final URI base;
  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(CONNECT_TIMEOUT)
          .build();
  private final JsonMapper json = JsonMapper.builder().build();

  Prometheus(URI base) {
    this.base = base;
  }

  /** The value of each series now. Ask {@link #await} for the answer. */
  Call now(String query) {
    return send("/api/v1/query?query=" + encoded(query));
  }

  /** The values from {@code start} to {@code end}, one every {@code step}. */
  Call over(String query, Instant start, Instant end, Duration step) {
    return send(
        "/api/v1/query_range?query="
            + encoded(query)
            + "&start="
            + start.getEpochSecond()
            + "&end="
            + end.getEpochSecond()
            + "&step="
            + step.toSeconds());
  }

  private Call send(String path) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(base + path)).timeout(CALL_TIMEOUT).GET().build();
    return new Call(
        http.sendAsync(request, BodyHandlers.limiting(BodyHandlers.ofByteArray(), MOST_BYTES)),
        System.nanoTime() + CALL_TIMEOUT.toNanos());
  }

  /** Blocks until the answer is here, for 2 s from the send at most. Empty if there is none. */
  Optional<List<Series>> await(Call call) {
    String failure;
    try {
      HttpResponse<byte[]> response =
          call.sent().get(Math.max(0, call.deadline() - System.nanoTime()), NANOSECONDS);
      if (response.statusCode() == 200) {
        return Optional.of(read(response.body()));
      }
      failure = "status_" + response.statusCode();
    } catch (TimeoutException e) {
      // Ends the exchange, also one whose body trickles in.
      call.sent().cancel(true);
      failure = "timeout";
    } catch (ExecutionException e) {
      failure = e.getCause().getClass().getSimpleName();
    } catch (JacksonException | IOException | IllegalArgumentException e) {
      failure = "bad_answer";
    } catch (InterruptedException e) {
      call.sent().cancel(true);
      Thread.currentThread().interrupt();
      failure = "interrupted";
    }
    LOG.log(WARNING, "event=prometheus_unreadable error=" + failure);
    return Optional.empty();
  }

  private List<Series> read(byte[] body) throws IOException {
    JsonNode answer = json.readTree(body);
    JsonNode result = answer.path("data").path("result");
    if (!answer.path("status").asString("").equals("success") || !result.isArray()) {
      throw new IOException("not an answer");
    }
    List<Series> series = new ArrayList<>();
    for (JsonNode one : result) {
      Map<String, String> labels = new HashMap<>();
      one.path("metric")
          .properties()
          .forEach(label -> labels.put(label.getKey(), label.getValue().asString("")));
      List<Sample> samples = new ArrayList<>();
      // "value" for one time, "values" for a range.
      if (one.has("value")) {
        samples.add(sample(one.get("value")));
      }
      for (JsonNode pair : one.path("values")) {
        samples.add(sample(pair));
      }
      series.add(new Series(labels, samples));
    }
    return series;
  }

  /** A pair of the time in seconds and the value as text. */
  private static Sample sample(JsonNode pair) {
    String text = pair.path(1).asString("");
    double value =
        switch (text) {
          case "+Inf" -> Double.POSITIVE_INFINITY;
          case "-Inf" -> Double.NEGATIVE_INFINITY;
          default -> Double.parseDouble(text);
        };
    return new Sample(Instant.ofEpochMilli(Math.round(pair.path(0).asDouble() * 1000)), value);
  }

  private static String encoded(String query) {
    return URLEncoder.encode(query, UTF_8);
  }

  @Override
  public void close() {
    http.shutdownNow();
  }
}
