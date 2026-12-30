package cardswitch.admin;

import java.time.Clock;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** What Spring builds: the classes of this package and what Boot adds to them. */
@SpringBootApplication(proxyBeanMethods = false, exclude = ErrorMvcAutoConfiguration.class)
class AdminApplication implements WebMvcConfigurer {

  /** Every answer is JSON, whatever the caller says it accepts. */
  @Override
  public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
    configurer.ignoreAcceptHeader(true).defaultContentType(MediaType.APPLICATION_JSON);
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
}
