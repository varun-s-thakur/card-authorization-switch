package cardswitch.nospring;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Spring and web servers belong to {@code admin} only (docs/design.md section 8). The build compiles
 * this into the tests of every other module, whose class path holds all that the module runs with.
 */
class NoSpringTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "org.springframework.core.SpringVersion",
        "org.springframework.boot.SpringApplication",
        "jakarta.servlet.Servlet",
        "org.apache.catalina.startup.Tomcat",
      })
  void thisModule_hasNoSpringAndNoWebServer(String type) {
    assertThatThrownBy(() -> Class.forName(type)).isInstanceOf(ClassNotFoundException.class);
  }
}
