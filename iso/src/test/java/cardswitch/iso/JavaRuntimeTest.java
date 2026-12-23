package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class JavaRuntimeTest {

  @Test
  void testsRunOnJava25() {
    assertThat(Runtime.version().feature()).as("test JVM feature version").isEqualTo(25);
  }

  @Test
  void testsRunInUtc() {
    // The property too: a CI runner is already in UTC, so the zone alone would pass
    // without the
    // flag.
    assertThat(System.getProperty("user.timezone")).as("-Duser.timezone").isEqualTo("UTC");
    assertThat(ZoneId.systemDefault().normalized()).as("test JVM zone").isEqualTo(ZoneOffset.UTC);
  }
}
