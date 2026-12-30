package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;

/**
 * Against an {@code admin} that reads the database a real switch filled. It runs only when {@code
 * ADMIN_LIVE_URL} names one, such as {@code http://127.0.0.1:8080}.
 */
@Timeout(60)
@EnabledIfEnvironmentVariable(named = "ADMIN_LIVE_URL", matches = "http://.+")
class LiveAdminTest {

  private final ApiFile api = new ApiFile();
  private final String base = System.getenv("ADMIN_LIVE_URL");

  private JsonNode get(HttpClient http, String template, String path)
      throws IOException, InterruptedException {
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20)).build(),
            BodyHandlers.ofString());
    assertThat(response.statusCode()).as(path).isEqualTo(200);
    api.check(
        template, 200, response.headers().firstValue("Content-Type").orElse(""), response.body());
    System.out.println(
        path + " " + response.body().substring(0, Math.min(400, response.body().length())));
    return ApiFile.JSON.readTree(response.body());
  }

  @Test
  void theFourEndpoints_answerAsTheFileSays() throws Exception {
    try (HttpClient http = HttpClient.newHttpClient()) {
      JsonNode page = get(http, "/api/transactions", "/api/transactions?limit=100");
      assertThat(page.get("items")).isNotEmpty();
      for (JsonNode item : page.get("items")) {
        get(http, "/api/transactions/{id}", "/api/transactions/" + item.get("id").asLong());
      }
      get(http, "/api/saf", "/api/saf?state=PENDING");
      get(http, "/api/saf", "/api/saf?state=DEAD_LETTER");
      assertThat(get(http, "/api/issuers", "/api/issuers").get("items")).isNotEmpty();
    }
  }
}
