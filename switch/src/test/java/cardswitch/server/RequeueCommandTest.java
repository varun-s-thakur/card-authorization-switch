package cardswitch.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;

/** What an error says about the commit. The rest is in {@code RequeueTest}. */
class RequeueCommandTest {

  @ParameterizedTest
  @CsvSource({
    "42P01, true", // no such table
    "55P03, true", // lock timeout
    "57014, true", // statement timeout
    "57P01, false", // session ended
    "08006, false", // connection lost, as a pooler says it
    "53100, false", // disk full
    "58030, false" // I/O error
  })
  void errorOfTheServer_meansNothingChanged_unlessTheServerMayHaveStopped(
      String sqlState, boolean rolledBack) {
    String fields = "SERROR\0C" + sqlState + "\0Mtext of the test\0";

    assertThat(
            RequeueCommand.isRolledBack(new PSQLException(new ServerErrorMessage(fields), false)))
        .isEqualTo(rolledBack);
  }

  @Test
  void errorWithoutAWordOfTheServer_meansUnknown() {
    assertThat(
            RequeueCommand.isRolledBack(
                new PSQLException("text of the test", PSQLState.CONNECTION_FAILURE)))
        .isFalse();
    assertThat(RequeueCommand.isRolledBack(new SQLException("text of the test"))).isFalse();
  }
}
