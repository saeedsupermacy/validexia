package com.validexia.platform.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.ValidexiaApplication;
import com.validexia.platform.health.ReadinessService;
import com.validexia.support.TestDatabase;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationContextInitializedEvent;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * M3.40 startup integration: real {@code SpringApplication.run} behaviour around the M3.34
 * production configuration validator and M3.35 CORS binding. The validator's rule table stays
 * covered by {@link ProductionConfigurationValidatorTest}; this class proves only what unit tests
 * cannot — that a misconfigured production-like run is refused before an application context (and
 * therefore a datasource, Flyway run or web server) exists, that a wildcard CORS origin likewise
 * refuses startup, and that a demo-profile run starts without any production configuration. All
 * values are synthetic fixtures; no live Clerk, account, key or network is involved.
 */
class StartupIntegrationTest {

  private static String chainMessages(Throwable throwable) {
    StringBuilder messages = new StringBuilder();
    for (Throwable current = throwable; current != null; current = current.getCause()) {
      messages.append(current.getClass().getSimpleName()).append(": ");
      messages.append(String.valueOf(current.getMessage())).append('\n');
    }
    return messages.toString();
  }

  @Test
  void misconfiguredProductionRunIsRefusedBeforeContextCreation() {
    AtomicBoolean contextInitialized = new AtomicBoolean(false);
    var application =
        new SpringApplicationBuilder(ValidexiaApplication.class)
            .web(WebApplicationType.NONE)
            .listeners((ApplicationContextInitializedEvent event) -> contextInitialized.set(true))
            .build();

    Throwable failure =
        assertThrows(
            Throwable.class,
            () ->
                application.run(
                    "--spring.profiles.active=prod",
                    "--spring.main.banner-mode=off",
                    // Explicitly blank/localhost/disabled so the result cannot depend on
                    // whatever environment variables the test runner happens to carry.
                    "--validexia.clerk.issuer=",
                    "--validexia.clerk.jwks-url=",
                    "--validexia.clerk.authorized-parties=",
                    "--validexia.clerk.webhook-signing-secret=",
                    "--validexia.clerk.secret-key=",
                    "--spring.datasource.url=jdbc:postgresql://localhost:5432/validexia",
                    "--spring.flyway.enabled=false",
                    "--validexia.cors.allowed-origins=http://localhost:5173"));

    String messages = chainMessages(failure);
    assertTrue(
        messages.contains("Production configuration validation failed; refusing to start"),
        messages);
    // Every broken area is named by key, so an operator can fix the deployment in one pass.
    for (String key :
        List.of("CLERK_ISSUER", "CLERK_JWKS_URL", "CLERK_AZP", "DB_URL", "FLYWAY_ENABLED")) {
      assertTrue(messages.contains(key), key + " not named in: " + messages);
    }
    // The refusal happens in the EnvironmentPostProcessor phase: no context was ever
    // initialized, so nothing could have connected, migrated or served.
    assertFalse(contextInitialized.get(), "context must not be created for a refused run");
  }

  @Test
  void wildcardCorsOriginRefusesStartupInDemoProfileToo() {
    var application =
        new SpringApplicationBuilder(ValidexiaApplication.class)
            .web(WebApplicationType.NONE)
            .build();

    List<String> args = new ArrayList<>();
    args.add("--spring.profiles.active=demo");
    args.add("--spring.main.banner-mode=off");
    args.add("--validexia.cors.allowed-origins=*");
    TestDatabase.springProperties().forEach((key, value) -> args.add("--" + key + "=" + value));

    Throwable failure =
        assertThrows(Throwable.class, () -> application.run(args.toArray(String[]::new)));
    assertTrue(
        chainMessages(failure).contains("wildcard origins are never allowed"),
        chainMessages(failure));
    // Binding happens during context creation, so unlike the validator this failure may occur
    // after initialization begins — but run() must never return a serving context.
  }

  @Test
  void demoProfileStartsWithoutProductionConfiguration() {
    List<String> args = new ArrayList<>();
    args.add("--spring.profiles.active=demo");
    args.add("--spring.main.banner-mode=off");
    // Local/demo shape only: synthetic Clerk coordinates for the verifier, a localhost CORS
    // origin, and explicitly no webhook secret, Clerk secret key or production database
    // credentials. The test database stands in for the local development database.
    args.add("--validexia.clerk.issuer=https://clerk.test.example");
    args.add("--validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json");
    args.add("--validexia.clerk.authorized-parties=https://app.validexia.test");
    args.add("--validexia.clerk.webhook-signing-secret=");
    args.add("--validexia.clerk.secret-key=");
    args.add("--validexia.cors.allowed-origins=http://localhost:5173");
    TestDatabase.springProperties().forEach((key, value) -> args.add("--" + key + "=" + value));

    try (ConfigurableApplicationContext context =
        new SpringApplicationBuilder(ValidexiaApplication.class)
            .web(WebApplicationType.NONE)
            .run(args.toArray(String[]::new))) {
      assertTrue(context.isActive());
      assertEquals(
          List.of("http://localhost:5173"), context.getBean(CorsProperties.class).origins());
      assertNotNull(context.getBean(ReadinessService.class));
      // Storage stays off and AI stays off: demo startup needs no durable-storage or
      // provider configuration, and readiness reports that honestly instead of faking UP.
      ReadinessService.Readiness readiness = context.getBean(ReadinessService.class).check();
      assertEquals("DISABLED", readiness.components().get("storage"));
      assertEquals("UP", readiness.components().get("database"));
      assertEquals("UP", readiness.components().get("auth"));
    }
  }
}
