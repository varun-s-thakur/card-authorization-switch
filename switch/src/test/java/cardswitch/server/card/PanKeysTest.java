package cardswitch.server.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PanKeysTest {

  @Test
  void goodValues_areLoaded_andNeverPrinted() {
    Map<String, String> environment = TestKeys.environment(7);

    PanKeys keys = PanKeys.fromEnvironment(environment);

    assertThat(keys.version()).isEqualTo(7);
    assertThat(keys.encryptionKey().getEncoded())
        .isEqualTo(Base64.getDecoder().decode(environment.get("PAN_ENCRYPTION_KEY")));
    assertThat(keys.hmacKey().getEncoded())
        .isEqualTo(Base64.getDecoder().decode(environment.get("PAN_HMAC_KEY")));
    assertThat(keys).hasToString("PanKeys[version=7]");
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("badValues")
  void badValue_isRefusedByName_withoutTheValue(String variable, String what, String value) {
    Map<String, String> environment = new HashMap<>(TestKeys.environment(1));
    if (value == null) {
      environment.remove(variable);
    } else {
      environment.put(variable, value);
    }

    Throwable refused = catchThrowable(() -> PanKeys.fromEnvironment(environment));

    assertThat(refused).isInstanceOf(IllegalArgumentException.class).hasNoCause();
    assertThat(refused).message().startsWith(variable + " must be ");
    if (value != null && !value.isBlank() && value.length() > 5) {
      assertThat(refused).message().doesNotContain(value);
    }
  }

  static Stream<Arguments> badValues() {
    Base64.Encoder base64 = Base64.getEncoder();
    return Stream.concat(
        Stream.of("PAN_ENCRYPTION_KEY", "PAN_HMAC_KEY")
            .flatMap(name ->
                Stream.of(
                    Arguments.of(name, "missing", null),
                    Arguments.of(name, "blank", "  "),
                    Arguments.of(name, "not Base64", "?".repeat(44)),
                    Arguments.of(name, "31 bytes", base64.encodeToString(new byte[31])),
                    Arguments.of(name, "33 bytes", base64.encodeToString(new byte[33])))),
        Stream.of(
            Arguments.of("PAN_KEY_VERSION", "missing", null),
            Arguments.of("PAN_KEY_VERSION", "zero", "0"),
            Arguments.of("PAN_KEY_VERSION", "too high", "32768"),
            Arguments.of("PAN_KEY_VERSION", "a key by mistake", "not-a-number")));
  }

  @Test
  void oneKeyForBothJobs_isRefused() {
    Map<String, String> environment = new HashMap<>(TestKeys.environment(1));
    environment.put("PAN_HMAC_KEY", environment.get("PAN_ENCRYPTION_KEY"));

    Throwable refused = catchThrowable(() -> PanKeys.fromEnvironment(environment));

    assertThat(refused).hasMessage("PAN_ENCRYPTION_KEY and PAN_HMAC_KEY must differ");
  }
}
