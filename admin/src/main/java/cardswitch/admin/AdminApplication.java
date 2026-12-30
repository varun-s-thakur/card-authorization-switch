package cardswitch.admin;

import java.time.Clock;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** What Spring builds: the classes of this package and what Boot adds to them. */
@SpringBootApplication(proxyBeanMethods = false, exclude = ErrorMvcAutoConfiguration.class)
class AdminApplication implements WebMvcConfigurer {

  /** Every answer is JSON, whatever the caller says it accepts. */
  @Override
  public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
    configurer.ignoreAcceptHeader(true).defaultContentType(MediaType.APPLICATION_JSON);
  }

  /** Behind {@link RequestGuard}, whose checks and headers count for these files too. */
  @Bean
  ConsoleFiles consoleFiles(AdminConfig config) {
    return config.console().map(ConsoleFiles::read).orElseGet(ConsoleFiles::none);
  }

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean(destroyMethod = "close")
  Prometheus prometheus(AdminConfig config) {
    return new Prometheus(config.prometheus());
  }

  @Bean
  Issuers issuers(Journal journal, Prometheus prometheus, Clock clock) {
    return new Issuers(journal::issuerIds, prometheus, clock);
  }

  @Bean
  Streams streams(
      Journal journal, Prometheus prometheus, Clock clock, JsonMapper json, AdminConfig config) {
    Live live = new Live(journal::issuerIds, prometheus, clock);
    return new Streams(
        () -> Streams.event("snapshot", json.writeValueAsBytes(live.snapshot())),
        () -> Streams.event("history", json.writeValueAsBytes(live.history())),
        config.streamInterval());
  }
}
