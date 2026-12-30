package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.server.journal.Database;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The two SQL files of {@code demo/}, in the orders of docs/design.md section 41. */
class DemoRoutesTest {

  private static final List<Map<String, String>> ON_THE_HOST =
      List.of(
          Map.of("id", "ISSUER_A", "host", "127.0.0.1", "port", "9001"),
          Map.of("id", "ISSUER_B", "host", "127.0.0.1", "port", "9002"));

  private static final List<Map<String, String>> IN_CONTAINERS =
      List.of(
          Map.of("id", "ISSUER_A", "host", "issuer-a", "port", "9001"),
          Map.of("id", "ISSUER_B", "host", "issuer-b", "port", "9002"));

  @Test
  void theHostsFollowTheScriptThatRanLast_andTheRoutesStay() throws Exception {
    TestDatabase database = TestDatabase.create();
    Database.migrate(database.config().build());

    run(database, "routes.sql");
    assertThat(issuers(database)).isEqualTo(ON_THE_HOST);
    List<Map<String, String>> routes = routes(database);
    assertThat(routes).hasSize(2);

    run(database, "compose-hosts.sql");
    assertThat(issuers(database)).isEqualTo(IN_CONTAINERS);

    run(database, "routes.sql");
    assertThat(issuers(database)).isEqualTo(ON_THE_HOST);
    assertThat(routes(database)).isEqualTo(routes);
  }

  private static void run(TestDatabase database, String file) throws IOException, SQLException {
    database.run(Files.readString(Path.of("..", "demo", file), UTF_8));
  }

  private static List<Map<String, String>> issuers(TestDatabase database) {
    return database.rows("SELECT id, host, port FROM issuer ORDER BY id");
  }

  private static List<Map<String, String>> routes(TestDatabase database) {
    return database.rows("SELECT * FROM route ORDER BY bin_low");
  }
}
