package com.validexia.platform.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * M3.37: container runtime contract in application.yaml — platform PORT is honoured, shutdown
 * drains gracefully within a bounded lifecycle timeout.
 */
class ApplicationYamlContainerConfigTest {

  private static StandardEnvironment environmentWith(Map<String, Object> overrides)
      throws IOException {
    StandardEnvironment environment = new StandardEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test-overrides", overrides));
    List<PropertySource<?>> yaml =
        new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yaml"));
    yaml.forEach(environment.getPropertySources()::addLast);
    return environment;
  }

  @Test
  void platformPortIsHonoured() throws IOException {
    assertEquals("18099", environmentWith(Map.of("PORT", "18099")).getProperty("server.port"));
  }

  @Test
  void portDefaultsTo8080WithoutPlatformPort() throws IOException {
    // StandardEnvironment also reads real env vars; PORT is not set in CI/test shells. If a
    // developer shell exports PORT, this asserts the placeholder default path only when unset.
    if (System.getenv("PORT") == null && System.getenv("SERVER_PORT") == null) {
      assertEquals("8080", environmentWith(Map.of()).getProperty("server.port"));
    }
  }

  @Test
  void gracefulShutdownWithBoundedDrain() throws IOException {
    StandardEnvironment environment = environmentWith(Map.of());
    assertEquals("graceful", environment.getProperty("server.shutdown"));
    assertEquals("25s", environment.getProperty("spring.lifecycle.timeout-per-shutdown-phase"));
  }
}
