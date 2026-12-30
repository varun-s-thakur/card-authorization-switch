package cardswitch.admin;

import static cardswitch.admin.ScriptedPrometheus.result;
import static cardswitch.admin.ScriptedPrometheus.series;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;

/** The stream of the real program over HTTP, with a scripted Prometheus. */
@Timeout(60)
class StreamApiTest {

  private static final Duration SOON = Duration.ofMillis(100);
  private static final Duration NEVER_AGAIN = Duration.ofHours(1);

  private static final String SWITCH_UP = "up{job=\"switch\"}";
  private static final String TPS = "sum(rate(switch_authorizations_seconds_count[30s]))";

  private static final ApiFile API = new ApiFile();
  private static AdminDatabase database;
  private static ScriptedPrometheus prometheus;

  private final HttpClient http = HttpClient.newHttpClient();

  private record Event(String name, String data) {

    JsonNode json() {
      return ApiFile.JSON.readTree(data);
    }
  }

  @BeforeAll
  @Timeout(180)
  static void start() throws Exception {
    database = AdminDatabase.create();
    database.run(
        "INSERT INTO issuer SELECT 'BANK_' || lpad(n::text, 2, '0'), '127.0.0.1', 9000 + n"
            + " FROM generate_series(1, 64) AS n");
    prometheus = new ScriptedPrometheus();
  }

  @AfterAll
  static void stop() {
    prometheus.close();
  }

  @BeforeEach
  void script() {
    prometheus.clear();
    prometheus.now(SWITCH_UP, result(series(null, "1")));
    prometheus.now(TPS, result(series(null, "7")));
  }

  private static RunningAdmin admin(Duration interval) {
    return RunningAdmin.start(database, prometheus.address(), interval);
  }

  /** One open stream. */
  private final class Caller implements AutoCloseable {

    final HttpResponse<InputStream> response;
    private final BufferedReader lines;

    Caller(RunningAdmin admin) throws IOException, InterruptedException {
      response =
          http.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + admin.port() + "/api/stream"))
                  .timeout(Duration.ofSeconds(20))
                  .build(),
              BodyHandlers.ofInputStream());
      lines = new BufferedReader(new InputStreamReader(response.body(), UTF_8));
    }

    /** Null at the end of the stream. */
    Event next() throws IOException {
      String name = lines.readLine();
      if (name == null) {
        return null;
      }
      String data = lines.readLine();
      assertThat(name).startsWith("event: ");
      assertThat(data).startsWith("data: ");
      assertThat(lines.readLine()).isEmpty();
      Event event = new Event(name.substring(7), data.substring(6));
      String schema = event.name().equals("history") ? "History" : "Snapshot";
      assertThat(API.errors("#/components/schemas/" + schema, event.data())).isEmpty();
      return event;
    }

    @Override
    public void close() throws IOException {
      lines.close();
    }
  }

  @Test
  void theHistoryComesFirst_thenSnapshots_eachLineValid() throws Exception {
    try (RunningAdmin admin = admin(SOON);
        Caller caller = new Caller(admin)) {
      assertThat(caller.response.statusCode()).isEqualTo(200);
      assertThat(caller.response.headers().firstValue("Content-Type"))
          .hasValueSatisfying(type -> assertThat(type).startsWith("text/event-stream"));
      assertThat(caller.response.headers().firstValue("Cache-Control")).hasValue("no-store");

      assertThat(caller.next().name()).isEqualTo("history");
      Event first = caller.next();
      Event second = caller.next();

      assertThat(first.name()).isEqualTo("snapshot");
      assertThat(first.json().get("tps").asDouble()).isEqualTo(7);
      assertThat(first.json().get("issuers")).hasSize(64);
      assertThat(first.json().get("issuers").get(0).propertyNames())
          .containsExactlyInAnyOrder(
              "id",
              "status",
              "since",
              "p99Ms",
              "inFlight",
              "pendingAdvices",
              "oldestPendingSeconds");
      assertThat(second.name()).isEqualTo("snapshot");
      assertThat(second.json().get("at").asString())
          .isNotEqualTo(first.json().get("at").asString());
    }
  }

  @Test
  void prometheusGoneAndBack_isSaid_andTheStreamGoesOn() throws Exception {
    try (RunningAdmin admin = admin(SOON);
        Caller caller = new Caller(admin)) {
      caller.next();
      assertThat(caller.next().json().get("switchStatus").asString()).isEqualTo("UP");

      prometheus.status(500);
      JsonNode gone = until(caller, "UNKNOWN");
      prometheus.status(200);
      JsonNode back = until(caller, "UP");

      assertThat(gone.get("tps").isNull()).isTrue();
      assertThat(back.get("tps").asDouble()).isEqualTo(7);
    }
  }

  /** The next snapshot with this status of the switch; the test's timeout is the limit. */
  private static JsonNode until(Caller caller, String status) throws IOException {
    while (true) {
      JsonNode snapshot = caller.next().json();
      if (snapshot.get("switchStatus").asString().equals(status)) {
        return snapshot;
      }
    }
  }

  @Test
  void tenStreams_askPrometheusOnce_andNoneBeforeThat() throws Exception {
    try (RunningAdmin admin = admin(NEVER_AGAIN)) {
      assertThat(prometheus.asked(SWITCH_UP)).isZero();
      assertThat(prometheus.asked(TPS)).isZero();

      List<Caller> callers = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        Caller caller = new Caller(admin);
        callers.add(caller);
        assertThat(caller.next().name()).isEqualTo("history");
        assertThat(caller.next().name()).isEqualTo("snapshot");
      }

      assertThat(prometheus.asked(SWITCH_UP)).isEqualTo(1);
      // Once for the history and once for the snapshot.
      assertThat(prometheus.asked(TPS)).isEqualTo(2);
      for (Caller caller : callers) {
        caller.close();
      }
    }
  }

  @Test
  void the21stStream_getsA503_andThe20thDoesNot() throws Exception {
    try (RunningAdmin admin = admin(NEVER_AGAIN)) {
      List<Caller> callers = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        Caller caller = new Caller(admin);
        assertThat(caller.response.statusCode()).isEqualTo(200);
        callers.add(caller);
      }

      HttpResponse<String> refused = admin.get("/api/stream");

      assertThat(refused.statusCode()).isEqualTo(503);
      API.check(
          "/api/stream",
          503,
          refused.headers().firstValue("Content-Type").orElse(""),
          refused.body());
      for (Caller caller : callers) {
        caller.close();
      }
    }
  }

  @Test
  void aWrongParameterOrMethod_isRefused_andTakesNoPlace() throws Exception {
    try (RunningAdmin admin = admin(NEVER_AGAIN)) {
      HttpResponse<String> parameter = admin.get("/api/stream?since=1");
      HttpResponse<String> post = admin.send("POST", "/api/stream");
      // Would keep its place for ever: nothing of a HEAD's answer is written.
      HttpResponse<String> head = admin.send("HEAD", "/api/stream");

      assertThat(parameter.statusCode()).isEqualTo(400);
      API.check(
          "/api/stream",
          400,
          parameter.headers().firstValue("Content-Type").orElse(""),
          parameter.body());
      assertThat(post.statusCode()).isEqualTo(405);
      assertThat(head.statusCode()).isEqualTo(405);
      assertThat(admin.streams().count()).isZero();
    }
  }

  /**
   * The caller that does not read has a small window, and each snapshot of 64 issuers is several
   * KB, so the write blocks after some seconds. The server's write timeout then ends that stream,
   * while the other one goes on.
   */
  @Test
  void aCallerThatDoesNotRead_isClosed_whileAnotherGoesOn() throws Exception {
    try (RunningAdmin admin = admin(Duration.ofMillis(5));
        Caller reading = new Caller(admin);
        Socket silent = new Socket()) {
      silent.setReceiveBufferSize(1024);
      silent.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), admin.port()), 5_000);
      silent
          .getOutputStream()
          .write("GET /api/stream HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(ISO_8859_1));
      reading.next();
      while (admin.streams().count() < 2) {
        reading.next();
      }

      long read = 0;
      while (admin.streams().count() == 2) {
        reading.next();
        read++;
      }

      assertThat(admin.streams().count()).isEqualTo(1);
      // It was not closed at once, and the reading one still gets what is new.
      assertThat(read).isGreaterThan(100);
      for (int i = 0; i < 20; i++) {
        assertThat(reading.next().name()).isEqualTo("snapshot");
      }
    }
  }

  @Test
  void aCallerThatLeaves_freesItsPlace() throws Exception {
    try (RunningAdmin admin = admin(SOON)) {
      try (Socket leaving = new Socket()) {
        leaving.connect(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), admin.port()), 5_000);
        leaving.setSoTimeout(10_000);
        leaving
            .getOutputStream()
            .write("GET /api/stream HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(ISO_8859_1));
        assertThat(leaving.getInputStream().read()).isNotEqualTo(-1);
        assertThat(admin.streams().count()).isEqualTo(1);
      }

      // Found at the next write; the test's timeout is the limit.
      while (admin.streams().count() > 0) {
        Thread.sleep(10);
      }
    }
  }

  /** The web server alone would wait 30 s for a request that goes on. */
  @Test
  @Timeout(10)
  void atShutdown_everyStreamEnds_atOnce() throws Exception {
    RunningAdmin admin = admin(NEVER_AGAIN);
    try (Caller caller = new Caller(admin)) {
      caller.next();
      caller.next();

      admin.close();

      assertThat(caller.next()).isNull();
    }
  }
}
