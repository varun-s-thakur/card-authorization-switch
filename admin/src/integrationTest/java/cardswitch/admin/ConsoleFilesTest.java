package cardswitch.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The built console as the program serves it, from a folder laid out as Vite lays it out. */
@Timeout(60)
class ConsoleFilesTest {

  private static final String PAGE = "<!doctype html><title>the console</title>";
  private static final String SCRIPT = "/assets/index-Ab12_d-4.js";
  private static final String BESIDE = "a file beside the folder";

  @TempDir static Path temp;

  private static AdminDatabase database;
  private static ScriptedPrometheus prometheus;
  private static RunningAdmin admin;

  @BeforeAll
  @Timeout(180)
  static void start() throws Exception {
    Path folder = temp.resolve("dist");
    Files.createDirectories(folder.resolve("assets"));
    Files.writeString(folder.resolve("index.html"), PAGE);
    Files.writeString(folder.resolve(SCRIPT.substring(1)), "const a = 1;");
    Files.writeString(folder.resolve("assets/index-Ab12_d-4.css"), "body {}");
    Files.writeString(folder.resolve("assets/plain.js"), "const b = 2;");
    Files.writeString(temp.resolve("beside.txt"), BESIDE);
    database = AdminDatabase.create();
    prometheus = new ScriptedPrometheus();
    admin = RunningAdmin.start(database, prometheus.address(), folder);
  }

  @AfterAll
  static void stop() {
    admin.close();
    prometheus.close();
  }

  @Test
  void aFileWithAHashInItsName_isKeptByTheBrowser() throws Exception {
    HttpResponse<String> script = admin.get(SCRIPT);

    assertThat(script.statusCode()).isEqualTo(200);
    assertThat(script.body()).isEqualTo("const a = 1;");
    assertThat(header(script, "Content-Type")).startsWith("text/javascript");
    assertThat(script.headers().allValues("Cache-Control"))
        .containsExactly("public, max-age=31536000, immutable");
    assertThat(header(admin.get("/assets/index-Ab12_d-4.css"), "Content-Type"))
        .startsWith("text/css");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/index.html", "/", "/assets/plain.js"})
  void aFileWithoutOne_isNotKept(String address) throws Exception {
    HttpResponse<String> response = admin.get(address);

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/",
        "/transactions",
        "/transactions/5",
        "/transactions?state=REVERSED",
        "/saf",
        "/nothing",
        "/apix",
      })
  void anAddressOfTheConsole_givesItsPage(String address) throws Exception {
    HttpResponse<String> response = admin.get(address);

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo(PAGE);
    assertThat(header(response, "Content-Type")).startsWith("text/html");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api", "/api/", "/api/nothing", "/assets/index-Zz12_d-4.js"})
  void anUnknownAddressOfTheApi_orAMissingFile_isNotThere(String address) throws Exception {
    HttpResponse<String> response = admin.get(address);

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(header(response, "Content-Type")).startsWith(Problem.MEDIA_TYPE);
  }

  @Test
  void theApi_answersAsBefore() throws Exception {
    HttpResponse<String> response = admin.get("/api/saf?state=PENDING");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("\"items\"");
  }

  @Test
  void nothingOutsideTheFolder_isAnswered() throws Exception {
    for (String address :
        new String[] {"/../beside.txt", "/..%2fbeside.txt", "/assets/../../beside.txt"}) {
      assertThat(admin.raw("GET " + address + " HTTP/1.1", "Host: localhost"))
          .as(address)
          .startsWith("HTTP/1.1 ")
          .doesNotContain(BESIDE);
    }
  }

  /** The files are in memory: what the folder holds afterwards is not what is answered. */
  @Test
  void theFolder_isReadAtTheStartOnly() throws Exception {
    Path folder = temp.resolve("dist");
    Files.writeString(folder.resolve("later.txt"), BESIDE);
    Files.writeString(folder.resolve("assets/plain.js"), BESIDE);

    assertThat(admin.get("/later.txt").body()).isEqualTo(PAGE);
    assertThat(admin.get("/assets/plain.js").body()).isEqualTo("const b = 2;");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/", SCRIPT, "/api/saf?state=PENDING", "/api/nothing"})
  void everyAnswer_allowsItsOwnAddressOnly(String address) throws Exception {
    // Whole: the last three directives do not fall back on default-src.
    assertThat(header(admin.get(address), "Content-Security-Policy"))
        .isEqualTo(
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:;"
                + " connect-src 'self'; base-uri 'none'; form-action 'self';"
                + " frame-ancestors 'none'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/", "/api/saf?state=PENDING", "/api/issuers", "/api/transactions"})
  void aHead_isRefused(String address) throws Exception {
    assertThat(admin.get(address).statusCode()).isEqualTo(200);
    HttpResponse<String> head = admin.send("HEAD", address);

    assertThat(head.statusCode()).isEqualTo(405);
    assertThat(header(head, "Allow")).isEqualTo("GET");
  }

  @Test
  void aPostToAnAddressOfTheConsole_findsNothing() throws Exception {
    assertThat(admin.send("POST", "/saf").statusCode()).isEqualTo(404);
  }

  @Test
  void aFileIsGivenToThisMachineOnly() throws Exception {
    assertThat(admin.raw("GET / HTTP/1.1", "Host: localhost")).startsWith("HTTP/1.1 200");
    assertThat(admin.raw("GET / HTTP/1.1", "Host: example.com"))
        .startsWith("HTTP/1.1 400")
        .doesNotContain(PAGE);
  }

  @Test
  void withoutAFolder_onlyTheApiIsThere() throws Exception {
    try (RunningAdmin without = RunningAdmin.start(database, prometheus.address())) {
      assertThat(without.get("/api/saf?state=PENDING").statusCode()).isEqualTo(200);
      assertThat(without.get("/").statusCode()).isEqualTo(404);
    }
  }

  @Test
  void aFolderWithoutAPage_isNotServed() throws IOException {
    Path empty = Files.createDirectories(temp.resolve("empty"));
    Files.writeString(empty.resolve("other.html"), PAGE, UTF_8);

    assertThatThrownBy(() -> ConsoleFiles.read(empty))
        .hasMessage("the console folder has no index.html");
  }

  @Test
  void aFolderOfTooManyFiles_isRefused() throws IOException {
    Path folder = Files.createDirectories(temp.resolve("many"));
    Files.writeString(folder.resolve("index.html"), PAGE);
    for (int i = 1; i < 100; i++) {
      Files.writeString(folder.resolve(i + ".txt"), "x");
    }
    ConsoleFiles.read(folder);

    Files.writeString(folder.resolve("one-more.txt"), "x");
    assertThatThrownBy(() -> ConsoleFiles.read(folder))
        .hasMessage("the console folder holds too many files");
  }

  @Test
  void aFolderThatIsTooLarge_isRefused() throws IOException {
    Path folder = Files.createDirectories(temp.resolve("large"));
    Files.writeString(folder.resolve("index.html"), PAGE);
    Path rest = folder.resolve("rest.bin");
    Files.write(rest, new byte[10_000_000 - PAGE.length()]);
    ConsoleFiles.read(folder);

    Files.write(folder.resolve("one.bin"), new byte[1]);
    assertThatThrownBy(() -> ConsoleFiles.read(folder))
        .hasMessage("the console folder is too large");
  }

  private static String header(HttpResponse<String> response, String name) {
    return response.headers().firstValue(name).orElseThrow();
  }
}
