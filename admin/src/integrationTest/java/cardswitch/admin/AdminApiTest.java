package cardswitch.admin;

import static cardswitch.admin.ScriptedPrometheus.result;
import static cardswitch.admin.ScriptedPrometheus.series;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The program against a database with the switch's tables, every answer checked against the file.
 */
@Timeout(60)
class AdminApiTest {

  // Every row has these bytes where its card number is encrypted and hashed.
  private static final byte[] CIPHERTEXT = filled(44, 0xAB);
  private static final byte[] HASH = filled(32, 0xCD);

  private static final String TRANSACTION = "/api/transactions/{id}";

  private static final ApiFile API = new ApiFile();
  private static AdminDatabase database;
  private static ScriptedPrometheus prometheus;
  private static RunningAdmin admin;
  private static final ListAppender<ILoggingEvent> LOG = new ListAppender<>();

  /** The ids, in the order they were made. */
  private static long approved;

  private static long declined;
  private static long refused;
  private static long timedOut;
  private static long first;
  private static long second;
  private static long reversed;
  private static long reversing;
  private static long retrying;
  private static long dead;
  private static long forwarded;

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  @BeforeAll
  @Timeout(180)
  static void start() throws Exception {
    database = AdminDatabase.create();
    database.run(
        "INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001), ('BANK_B', '127.0.0.1', 9002)");
    approved = row(1, 0, "APPROVED", "00", "1111", "BANK_A");
    declined = row(2, 10, "DECLINED", "05", "2222", "BANK_B");
    refused = row(3, 20, "REFUSED", "14", "1111", null);
    timedOut = row(4, 30, "TIMED_OUT", "68", "3333", "BANK_A");
    // Two at the same time.
    first = row(5, 40, "APPROVED", "00", "4444", "BANK_A");
    second = row(6, 40, "APPROVED", "00", "4444", "BANK_A");
    reversed = row(7, 50, "REVERSED", "68", "5555", "BANK_A");
    reversing = row(8, 60, "REVERSING", "00", "6666", "BANK_A");
    retrying = row(9, 70, "TIMED_OUT", "68", "7777", "BANK_B");
    dead = row(10, 80, "TIMED_OUT", "68", "8888", "BANK_A");
    forwarded = row(11, 90, "FORWARDED", null, "9999", "BANK_A");

    advice(reversed, "DONE", 2, 0, "00");
    advice(reversing, "PENDING", 0, 0, null);
    advice(retrying, "PENDING", 3, 0, null);
    advice(dead, "DEAD_LETTER", 10, 10, "96");

    events(reversed, 201);
    events(approved, 200);
    reversals(reversed, 21);

    prometheus = new ScriptedPrometheus();
    prometheus.now("up{job=\"switch\"}", result(series(null, "1")));
    prometheus.now("switch_issuer_up", result(series("BANK_A", "1")));
    admin = RunningAdmin.start(database, prometheus.address());
    captureTheLog();
  }

  /** After a start, which sets the logging up again. */
  private static void captureTheLog() {
    var root =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    LOG.start();
    root.addAppender(LOG);
  }

  @AfterAll
  static void stop() {
    admin.close();
    prometheus.close();
  }

  private static long row(
      int stan, int second, String state, String code, String last4, String issuer)
      throws Exception {
    String sent = issuer == null ? "NULL" : "'" + String.format("%06d", stan) + "'";
    String at = "timestamptz '2026-12-24 00:00:00.000001Z' + interval '" + second + " seconds'";
    boolean approval = state.equals("APPROVED") || state.equals("REVERSING");
    database.run(
        "INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked,"
            + " pan_ciphertext, pan_hash, pan_key_version, processing_code, amount, currency,"
            + " local_time, local_date, rrn, terminal_id, merchant_id, issuer_id, issuer_stan,"
            + " issuer_transmitted_at, response_code, auth_code, received_at, updated_at)"
            + " VALUES ('00000000001', '"
            + String.format("%06d", stan)
            + "', "
            + at
            + ", '"
            + state
            + "', '999999******"
            + last4
            + "', decode(repeat('ab', 44), 'hex'), decode(repeat('cd', 32), 'hex'), 1, '000000', "
            + stan * 100
            + ", '840', '150817', '1224', 'REF"
            + String.format("%09d", stan)
            + "', 'TERM0001', 'SAMPLE MERCHANT', "
            + (issuer == null ? "NULL" : "'" + issuer + "'")
            + ", "
            + sent
            + ", "
            + (issuer == null ? "NULL" : at)
            + ", "
            + (code == null ? "NULL" : "'" + code + "'")
            + ", "
            + (approval ? "'A1B2C3'" : "NULL")
            + ", "
            + at
            + ", "
            + at
            + ")");
    return database.number("SELECT max(id) FROM journal");
  }

  private static void advice(long id, String state, int attempts, int refusals, String code)
      throws Exception {
    database.run(
        "INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,"
            + " refusals, next_attempt_at, response_code, created_at, updated_at)"
            + " SELECT id, issuer_id, '"
            + state
            + "', 'timeout', stan, received_at, "
            + attempts
            + ", "
            + refusals
            + ", received_at + interval '30 seconds', "
            + (code == null ? "NULL" : "'" + code + "'")
            + ", received_at, received_at FROM journal WHERE id = "
            + id);
  }

  private static void events(long id, int count) throws Exception {
    database.run(
        "INSERT INTO journal_event (journal_id, at, event, to_state) SELECT "
            + id
            + ", now(), 'received', 'FORWARDED' FROM generate_series(1, "
            + count
            + ")");
  }

  private static void reversals(long id, int count) throws Exception {
    database.run(
        "INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at) SELECT"
            + " '00000000001', lpad(n::text, 6, '0'), now(), "
            + id
            + ", now() FROM generate_series(1, "
            + count
            + ") n");
  }

  /** The answer, checked against the file. */
  private static JsonNode ok(String template, String path) throws Exception {
    return answer(template, path, 200);
  }

  private static JsonNode answer(String template, String path, int status) throws Exception {
    HttpResponse<String> response = admin.get(path);
    assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(status);
    API.check(
        template,
        status,
        response.headers().firstValue("Content-Type").orElse(""),
        response.body());
    assertNoCardData(response.body());
    return ApiFile.JSON.readTree(response.body());
  }

  private static void assertNoCardData(String text) {
    for (byte[] secret : List.of(CIPHERTEXT, HASH)) {
      assertThat(text)
          .doesNotContainIgnoringCase(HexFormat.of().formatHex(secret, 0, 8))
          .doesNotContain(Base64.getEncoder().encodeToString(secret).substring(0, 16));
    }
  }

  private static List<Long> ids(JsonNode page, String name) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get(name).asLong()));
    return ids;
  }

  private static List<Long> search(String query) throws Exception {
    return ids(ok("/api/transactions", "/api/transactions" + query), "id");
  }

  private static String encoded(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  @Test
  void theCheck_refusesAnAnswerThatIsNotInTheFile() {
    String row =
        "{\"id\":1,\"receivedAt\":\"2026-12-24T00:00:00Z\",\"panMasked\":\"999999******1111\","
            + "\"amountMinor\":1,\"currency\":\"840\",\"issuerId\":null,\"state\":\"REFUSED\","
            + "\"responseCode\":null}";
    String reference = "#/components/schemas/Transaction";
    assertThat(API.errors(reference, row)).isEmpty();

    for (String wrong :
        List.of(
            row.replace("\"id\":1,", "\"id\":1,\"panHash\":\"x\","),
            row.replace("\"id\":1,", ""),
            row.replace("2026-12-24T00:00:00Z", "yesterday"),
            row.replace("******1111", "1111"))) {
      assertThat(API.errors(reference, wrong)).as(wrong).isNotEmpty();
    }
  }

  @Test
  void withoutAFilter_theNewestAreFirst_andNothingMoreOfARowIsShown() throws Exception {
    JsonNode page = ok("/api/transactions", "/api/transactions");

    assertThat(ids(page, "id"))
        .containsExactly(
            forwarded, dead, retrying, reversing, reversed, second, first, timedOut, refused,
            declined, approved);
    assertThat(page.get("next").isNull()).isTrue();
  }

  @Test
  void eachFilter_givesItsRows_andNoOther() throws Exception {
    assertThat(search("?rrn=" + encoded("REF000000002"))).containsExactly(declined);
    assertThat(search("?stan=000004")).containsExactly(timedOut);
    assertThat(search("?panLast4=1111")).containsExactly(refused, approved);
    assertThat(search("?state=DECLINED")).containsExactly(declined);
    assertThat(search("?state=TIMED_OUT")).containsExactly(dead, retrying, timedOut);
    assertThat(search("?responseCode=14")).containsExactly(refused);
    assertThat(search("?from=2026-12-24T00:01:30.000001Z")).containsExactly(forwarded);
    assertThat(search("?to=2026-12-24T00:00:10.000001Z")).containsExactly(approved);
    // `from` belongs to the range and `to` does not; an offset is read too.
    assertThat(
            search(
                "?from="
                    + encoded("2026-12-24T01:00:10.000001+01:00")
                    + "&to=2026-12-24T00:00:20.000001Z"))
        .containsExactly(declined);
    assertThat(search("?panLast4=1111&state=APPROVED")).containsExactly(approved);
    assertThat(search("?rrn=" + encoded("NOTHING HERE"))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3, 100})
  void thePages_haveNoGapAndNoRepeat_alsoOverRowsOfTheSameTime(int limit) throws Exception {
    List<Long> seen = new ArrayList<>();
    String cursor = "";
    do {
      JsonNode page = ok("/api/transactions", "/api/transactions?limit=" + limit + cursor);
      seen.addAll(ids(page, "id"));
      cursor = page.get("next").isNull() ? "" : "&cursor=" + page.get("next").asString();
    } while (!cursor.isEmpty());

    assertThat(seen)
        .containsExactly(
            forwarded, dead, retrying, reversing, reversed, second, first, timedOut, refused,
            declined, approved);
  }

  /** In a database of its own, as it adds rows. */
  @Test
  void rowsThatArriveWhilePaging_moveNoneOfTheOlderOnes() throws Exception {
    AdminDatabase growing = AdminDatabase.create();
    String insert =
        "INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked,"
            + " pan_ciphertext, pan_hash, pan_key_version, processing_code, amount, currency,"
            + " local_time, local_date, rrn, terminal_id, merchant_id, response_code,"
            + " received_at, updated_at) SELECT '00000000001', lpad(n::text, 6, '0'), at,"
            + " 'REFUSED', '999999******1111', decode(repeat('ab', 44), 'hex'),"
            + " decode(repeat('cd', 32), 'hex'), 1, '000000', 1, '840', '150817', '1224',"
            + " 'REF000000000', 'TERM0001', 'SAMPLE MERCHANT', '14', at, at FROM ";
    growing.run(
        insert
            + "(SELECT n, timestamptz '2026-12-24 00:00:00Z' AS at FROM generate_series(1, 5) n)"
            + " r");
    try (RunningAdmin other = RunningAdmin.start(growing, prometheus.address())) {
      JsonNode page = ApiFile.JSON.readTree(other.get("/api/transactions?limit=2").body());
      List<Long> seen = new ArrayList<>(ids(page, "id"));
      int stan = 100;
      while (!page.get("next").isNull()) {
        growing.run(insert + "(SELECT " + stan++ + " AS n, now() AS at) r");
        page =
            ApiFile.JSON.readTree(
                other
                    .get("/api/transactions?limit=2&cursor=" + page.get("next").asString())
                    .body());
        seen.addAll(ids(page, "id"));
      }

      assertThat(seen).containsExactly(5L, 4L, 3L, 2L, 1L);
    }
  }

  @Test
  void oneTransaction_hasItsTrailItsReversalsAndItsAdvice() throws Exception {
    JsonNode detail = ok(TRANSACTION, "/api/transactions/" + reversed);

    assertThat(detail.at("/transaction/id").asLong()).isEqualTo(reversed);
    assertThat(detail.at("/fields/stan").asString()).isEqualTo("000007");
    assertThat(detail.get("trail")).hasSize(200);
    assertThat(detail.get("trailCut").asBoolean()).isTrue();
    assertThat(detail.get("reversals")).hasSize(20);
    assertThat(detail.at("/advice/state").asString()).isEqualTo("DONE");
    assertThat(detail.at("/advice/nextMti").isNull()).isTrue();
    assertThat(detail.at("/advice/nextAttemptAt").isNull()).isTrue();
  }

  @Test
  void aTrailOf200_isWhole() throws Exception {
    JsonNode detail = ok(TRANSACTION, "/api/transactions/" + approved);

    assertThat(detail.get("trail")).hasSize(200);
    assertThat(detail.get("trailCut").asBoolean()).isFalse();
    assertThat(detail.get("advice").isNull()).isTrue();
  }

  @Test
  void aForwardedOne_andOneWithoutARoute_areValidToo() throws Exception {
    JsonNode waiting = ok(TRANSACTION, "/api/transactions/" + forwarded);
    JsonNode noRoute = ok(TRANSACTION, "/api/transactions/" + refused);

    assertThat(waiting.at("/transaction/responseCode").isNull()).isTrue();
    assertThat(noRoute.at("/transaction/issuerId").isNull()).isTrue();
  }

  @Test
  void theAdvicesThatWait_areOldestFirst_withWhatGoesOutNext() throws Exception {
    JsonNode page = ok("/api/saf", "/api/saf?state=PENDING");

    assertThat(ids(page, "transactionId")).containsExactly(reversing, retrying);
    assertThat(page.at("/items/0/advice/nextMti").asString()).isEqualTo("0420");
    assertThat(page.at("/items/1/advice/nextMti").asString()).isEqualTo("0421");
    assertThat(page.get("next").isNull()).isTrue();

    JsonNode firstPage = ok("/api/saf", "/api/saf?state=PENDING&limit=1");
    JsonNode secondPage =
        ok("/api/saf", "/api/saf?state=PENDING&limit=1&cursor=" + firstPage.get("next").asString());
    assertThat(ids(secondPage, "transactionId")).containsExactly(retrying);
    assertThat(secondPage.get("next").isNull()).isTrue();

    JsonNode letters = ok("/api/saf", "/api/saf?state=DEAD_LETTER");
    assertThat(ids(letters, "transactionId")).containsExactly(dead);
    assertThat(letters.at("/items/0/advice/responseCode").asString()).isEqualTo("96");
  }

  @Test
  void theIssuers_comeFromTheDatabase() throws Exception {
    JsonNode list = ok("/api/issuers", "/api/issuers");

    assertThat(list.at("/items/0/id").asString()).isEqualTo("BANK_A");
    assertThat(list.at("/items/0/status").asString()).isEqualTo("UP");
    assertThat(list.at("/items/1/status").asString()).isEqualTo("UNKNOWN");
  }

  @ParameterizedTest
  @CsvSource({
    "?limit=1, 200",
    "?limit=100, 200",
    "?limit=0, 400",
    "?limit=101, 400",
    "?limit=-1, 400",
    "?rrn=REF123456789, 200",
    "?rrn=REF12345678, 400",
    "?rrn=REF1234567890, 400",
    "?stan=123456, 200",
    "?stan=12345, 400",
    "?stan=1234567, 400",
    "?panLast4=1234, 200",
    "?panLast4=123, 400",
    "?panLast4=12345, 400",
    "?responseCode=00, 200",
    "?responseCode=0, 400",
    "?responseCode=000, 400",
    "?state=APPROVED, 200",
    "?state=approved, 400",
    "?from=2026-12-24T00:00:00Z, 200",
    "?from=2026-12-24, 400",
    "?from=2026-13-24T00:00:00Z, 400",
    "?from=0000-01-01T00:00:00Z, 400",
    "'?from=2026-12-24T00:00:00Z&to=2026-12-24T00:00:00.000001Z', 200",
    "'?from=2026-12-24T00:00:00Z&to=2026-12-24T00:00:00Z', 400",
    "?cursor=nonsense, 400",
    "'?stan=123456&stan=123456', 400",
    "?merchant=x, 400",
  })
  void eachLimit_takesTheLastValue_andRefusesTheNext(String query, int status) throws Exception {
    answer("/api/transactions", "/api/transactions" + query, status);
  }

  /** A filter that the server drops would answer with everything. */
  @Test
  void aQueryThatCantBeRead_is400() throws Exception {
    String response = admin.raw("GET /api/transactions?rrn=%zz HTTP/1.1", "Host: localhost");

    assertThat(response).startsWith("HTTP/1.1 400").doesNotContain("\"items\"");
  }

  @ParameterizedTest
  @CsvSource({
    "1, 200",
    "99999999999, 404",
    "100000000000, 400",
    "0, 400",
    "-1, 400",
    "abc, 400",
  })
  void theId_hasAtMost11Digits(String id, int status) throws Exception {
    answer(TRANSACTION, "/api/transactions/" + id, status);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/api/saf",
        "/api/saf?state=DONE",
        "/api/saf?state=PENDING&rrn=x",
      })
  void aWrongQuestionAboutAdvices_is400(String path) throws Exception {
    answer("/api/saf", path, 400);
  }

  @Test
  void theOtherPaths_takeNoParameter() throws Exception {
    answer("/api/issuers", "/api/issuers?limit=1", 400);
    answer(TRANSACTION, "/api/transactions/1?x=1", 400);
  }

  @Test
  void onlyGetIsAnswered_andNothingElseIsThere() throws Exception {
    assertThat(admin.send("POST", "/api/transactions").statusCode()).isEqualTo(405);
    assertThat(admin.send("DELETE", "/api/saf?state=PENDING").statusCode()).isEqualTo(405);
    HttpResponse<String> options = admin.send("OPTIONS", "/api/transactions");
    assertThat(options.statusCode()).isEqualTo(405);
    assertThat(options.headers().firstValue("Allow")).contains("GET");
    HttpResponse<String> nothing = admin.get("/api/nothing");
    assertThat(nothing.statusCode()).isEqualTo(404);
    assertThat(nothing.headers().firstValue("Content-Type").orElseThrow())
        .startsWith(Problem.MEDIA_TYPE);
    assertThat(admin.get("/api/saf?state=PENDING").headers().map().keySet())
        .noneMatch(header -> header.startsWith("access-control-"));
  }

  @ParameterizedTest
  @CsvSource({
    "localhost, 200",
    "localhost:8080, 200",
    "127.0.0.1:1, 200",
    "example.com, 400",
    "localhost.example.com, 400",
    "127.0.0.1.example.com, 400",
  })
  void onlyThisMachineIsAHost(String host, int status) throws Exception {
    assertThat(admin.raw("GET /api/saf?state=PENDING HTTP/1.1", "Host: " + host))
        .startsWith("HTTP/1.1 " + status);
  }

  @Test
  void aRequestWithoutAHost_isRefused() throws Exception {
    assertThat(admin.raw("GET /api/saf?state=PENDING HTTP/1.0")).contains(" 400 ");
  }

  /** As long as a card number, made here so that none is written down. */
  private static String digits() {
    Random random = new Random(20261230);
    StringBuilder digits = new StringBuilder("99");
    while (digits.length() < 16) {
      digits.append(random.nextInt(10));
    }
    return digits.toString();
  }

  @Test
  void whatWasSent_isNeitherInTheAnswer_norInTheLog() throws Exception {
    String sent = digits();
    List<String> paths =
        List.of(
            "/api/transactions?panLast4=" + sent,
            "/api/transactions?rrn=" + sent,
            "/api/transactions?" + sent + "=1",
            "/api/transactions?" + sent,
            "/api/transactions?cursor=" + sent,
            "/api/transactions?from=" + sent,
            "/api/transactions/" + sent,
            "/api/saf?state=" + sent,
            "/api/" + sent);
    for (String path : paths) {
      HttpResponse<String> response = admin.get(path);
      assertThat(response.statusCode()).as(path).isBetween(400, 404);
      assertThat(response.body()).as(path).doesNotContain(sent);
    }
    // What the server itself refuses, before our code.
    assertThat(admin.raw("GET /api/transactions?rrn=|" + sent + " HTTP/1.1", "Host: localhost"))
        .startsWith("HTTP/1.1 400")
        .doesNotContain(sent);
    for (String answer :
        List.of(
            admin.raw("GET /api/saf?state=%zz" + sent + " HTTP/1.1", "Host: localhost"),
            admin.raw(sent + " /api/saf HTTP/1.1", "Host: localhost"),
            admin.raw("GET /api/saf HTTP/1.1", "Host: " + sent))) {
      assertThat(answer).containsPattern("^HTTP/1.1 4[0-9][0-9]").doesNotContain(sent);
    }

    List<String> lines = logged();
    assertThat(lines).anyMatch(line -> line.startsWith("event=request method=GET path=/api/"));
    assertThat(lines).allSatisfy(line -> assertThat(line).doesNotContain(sent));
    lines.forEach(AdminApiTest::assertNoCardData);
  }

  /** Each line with its exception, as it would be written. */
  private static List<String> logged() {
    synchronized (LOG) {
      return new ArrayList<>(LOG.list)
          .stream()
              .map(event ->
                  event.getFormattedMessage()
                      + (event.getThrowableProxy() == null
                          ? ""
                          : " " + event.getThrowableProxy().getMessage()))
              .toList();
    }
  }

  @Test
  void whatTheCallerAccepts_changesNothing() throws Exception {
    for (String accept : List.of("text/csv", "nonsense", "text/html")) {
      assertThat(
              admin.raw(
                  "GET /api/saf?state=PENDING HTTP/1.1", "Host: localhost", "Accept: " + accept))
          .startsWith("HTTP/1.1 200")
          .contains("\"items\"");
    }
  }

  @Test
  void thereIsNoErrorPage() throws Exception {
    assertThat(admin.get("/error").statusCode()).isEqualTo(404);
  }

  /** At debug Spring would log the path and the query as they were sent. */
  @Test
  void askingForDebugLogging_logsNothingThatWasSent() throws Exception {
    String sent = digits();
    System.setProperty("debug", "true");
    try (RunningAdmin other = RunningAdmin.start(database, prometheus.address())) {
      var root =
          (ch.qos.logback.classic.Logger)
              LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
      ListAppender<ILoggingEvent> lines = new ListAppender<>();
      lines.start();
      root.addAppender(lines);
      try {
        other.get("/api/transactions?panLast4=" + sent);
        other.get("/api/transactions/" + sent);
        other.get("/api/" + sent);
      } finally {
        root.detachAppender(lines);
      }

      assertThat(lines.list)
          .anyMatch(line -> line.getFormattedMessage().startsWith("event=request "))
          .allSatisfy(line -> assertThat(line.getFormattedMessage()).doesNotContain(sent));
    } finally {
      System.clearProperty("debug");
      // Starting the other one set the logging up again.
      captureTheLog();
    }
  }

  @Test
  void whileTheDatabaseIsGone_itIs503_andItWorksAgainAfterwards() throws Exception {
    database.allowConnections(false);
    try {
      answer("/api/transactions", "/api/transactions", 503);
      answer(TRANSACTION, "/api/transactions/1", 503);
      answer("/api/saf", "/api/saf?state=PENDING", 503);
      answer("/api/issuers", "/api/issuers", 503);
    } finally {
      database.allowConnections(true);
    }
    // The pool may still be between two attempts to connect.
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (admin.get("/api/transactions").statusCode() != 200 && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }
    ok("/api/transactions", "/api/transactions");
  }

  @Test
  void itStartsWithoutTheDatabase_andAnswersOnceThatIsThere() throws Exception {
    AdminDatabase away = AdminDatabase.create();
    away.allowConnections(false);
    try (RunningAdmin other = RunningAdmin.start(away, prometheus.address())) {
      assertThat(other.get("/api/transactions").statusCode()).isEqualTo(503);

      away.allowConnections(true);

      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (other.get("/api/transactions").statusCode() != 200 && System.nanoTime() < deadline) {
        Thread.sleep(200);
      }
      assertThat(other.get("/api/transactions").statusCode()).isEqualTo(200);
    } finally {
      captureTheLog();
    }
  }

  /** Nobody waits longer than 2 s for one that is free. */
  @Test
  void whenAllFiveConnectionsAreTaken_itIs503() throws Exception {
    List<Connection> taken = new ArrayList<>();
    try (RunningAdmin other = RunningAdmin.start(database, prometheus.address())) {
      try {
        for (int i = 0; i < 5; i++) {
          taken.add(other.dataSource().getConnection());
        }
        assertThat(other.get("/api/transactions").statusCode()).isEqualTo(503);
      } finally {
        for (Connection connection : taken) {
          connection.close();
        }
      }
      assertThat(other.get("/api/transactions").statusCode()).isEqualTo(200);
    } finally {
      captureTheLog();
    }
  }

  /** Spring takes a variable such as {@code SERVER_ADDRESS} and a property like these alike. */
  @Test
  void whatSpringIsTold_changesNoLimit() throws Exception {
    Map<String, String> told =
        Map.of(
            "server.address", "0.0.0.0",
            "server.tomcat.max-connections", "7",
            "spring.datasource.hikari.maximum-pool-size", "9",
            "spring.datasource.hikari.connection-timeout", "60000");
    told.forEach(System::setProperty);
    try (RunningAdmin other = RunningAdmin.start(database, prometheus.address())) {
      assertThat(other.listensOn().isLoopbackAddress()).isTrue();
      assertThat(other.mostConnections()).isEqualTo(64);
      assertThat(other.dataSource().getMaximumPoolSize()).isEqualTo(5);
      assertThat(other.dataSource().getConnectionTimeout()).isEqualTo(2000);
    } finally {
      told.keySet().forEach(System::clearProperty);
      captureTheLog();
    }
  }

  @Test
  void aStatementOver5Seconds_is503() throws Exception {
    AdminDatabase slow = AdminDatabase.create();
    slow.run("ALTER TABLE journal RENAME TO journal_rows");
    slow.run(
        "CREATE VIEW journal AS SELECT * FROM journal_rows WHERE (SELECT true FROM pg_sleep(8))");
    slow.run("GRANT SELECT ON journal TO console_reader");
    // The user's own limit is off here, so only the one that admin sets can stop the statement.
    slow.run("ALTER ROLE console_reader IN DATABASE " + slow.name() + " SET statement_timeout = 0");
    try (RunningAdmin other = RunningAdmin.start(slow, prometheus.address())) {
      // Without the limit the view would answer after 8 s, with a 200.
      HttpResponse<String> response = other.get("/api/transactions");

      assertThat(response.statusCode()).isEqualTo(503);
      API.check("/api/transactions", 503, Problem.MEDIA_TYPE, response.body());
    }
  }
}
