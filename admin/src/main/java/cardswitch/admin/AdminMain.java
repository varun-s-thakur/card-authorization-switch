package cardswitch.admin;

import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;

/**
 * Starts the API of the ops console: {@code admin [--bind address] [--port number] [--console
 * folder]}. With the folder of the built console it serves that too. Its limits are those of
 * docs/design.md section 46. It reads the database as {@code console_reader} and never migrates it.
 */
public final class AdminMain {

  private static final int WRONG_USE = 2;

  private AdminMain() {}

  public static void main(String[] args) {
    AdminConfig config;
    try {
      config = AdminConfig.read(args, System.getenv());
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.exit(WRONG_USE);
      return;
    }
    start(config);
  }

  /** Listens and answers until the returned context is closed. */
  static ConfigurableApplicationContext start(AdminConfig config) {
    SpringApplication application = new SpringApplication(AdminApplication.class);
    application.setBannerMode(Banner.Mode.OFF);
    application.addListeners(new Settings(settings(config)));
    application.addInitializers(context ->
        ((GenericApplicationContext) context).registerBean(AdminConfig.class, () -> config));
    return application.run();
  }

  /**
   * Puts our settings in front of everything else, so that no variable such as {@code
   * SERVER_ADDRESS} changes them. It runs before Boot sets up the logging, which reads them.
   */
  private record Settings(Map<String, Object> values)
      implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
      event.getEnvironment().getPropertySources().addFirst(new MapPropertySource("admin", values));
    }

    /** Without the values: one of them is the password. */
    @Override
    public String toString() {
      return "Settings";
    }

    @Override
    public int getOrder() {
      return Ordered.HIGHEST_PRECEDENCE;
    }
  }

  private static Map<String, Object> settings(AdminConfig config) {
    Map<String, Object> settings = new HashMap<>();
    settings.put("server.address", config.bind());
    settings.put("server.port", config.port());
    settings.put("server.tomcat.max-connections", 64);
    settings.put("server.tomcat.accept-count", 64);
    settings.put("server.tomcat.connection-timeout", "5s");
    settings.put("server.tomcat.keep-alive-timeout", "5s");
    settings.put("server.max-http-request-header-size", "8KB");
    settings.put("spring.threads.virtual.enabled", true);
    settings.put("spring.web.resources.add-mappings", false);

    settings.put("spring.datasource.url", config.dbUrl());
    settings.put("spring.datasource.username", "console_reader");
    settings.put("spring.datasource.password", config.dbPassword());
    settings.put("spring.datasource.hikari.maximum-pool-size", 5);
    settings.put("spring.datasource.hikari.connection-timeout", 2000);
    settings.put("spring.datasource.hikari.validation-timeout", 1000);
    // The pool opens at the first query. If the database is away then, the pool is made all the
    // same, and the query ends like any later one, with a 503.
    settings.put("spring.datasource.hikari.initialization-fail-timeout", -1);
    settings.put("spring.datasource.hikari.data-source-properties.connectTimeout", 2);
    // Longer than a statement may run, so that only a dead connection reaches it.
    settings.put("spring.datasource.hikari.data-source-properties.socketTimeout", 10);
    // The user has this limit of its own too (console-reader.sql).
    settings.put(
        "spring.datasource.hikari.connection-init-sql",
        "SET statement_timeout = '5s'; SET lock_timeout = '2s'");

    // The server's own messages about a request it can't read repeat what was sent.
    // At debug Spring logs each path and query as sent, and DEBUG=true in the environment asks for
    // debug.
    settings.put("debug", false);
    settings.put("trace", false);
    settings.put("logging.level.org.springframework.web", "info");
    settings.put("logging.level.org.springframework.http", "info");
    // Its own messages for an unknown path name that path.
    settings.put("logging.level.org.springframework.web.servlet.PageNotFound", "off");
    settings.put("logging.level.org.apache.coyote", "warn");
    settings.put("logging.level.org.apache.tomcat.util", "warn");
    return settings;
  }
}
