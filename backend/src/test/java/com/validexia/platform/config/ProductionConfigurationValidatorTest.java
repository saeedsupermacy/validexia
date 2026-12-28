package com.validexia.platform.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.mock.env.MockEnvironment;

/**
 * M3.34: production configuration fails closed at startup; dev/test/demo need no production
 * credentials. All values below are synthetic fixtures, not credentials.
 */
class ProductionConfigurationValidatorTest {

  private static MockEnvironment validProduction() {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles("prod");
    environment.setProperty("validexia.clerk.issuer", "https://clerk.validexia.org");
    environment.setProperty(
        "validexia.clerk.jwks-url", "https://clerk.validexia.org/.well-known/jwks.json");
    environment.setProperty("validexia.clerk.authorized-parties", "https://app.validexia.org");
    environment.setProperty("validexia.clerk.webhook-signing-secret", "whsec_" + "a".repeat(32));
    environment.setProperty("validexia.clerk.secret-key", "sk_live_" + "a".repeat(32));
    environment.setProperty("validexia.clerk.api-base-url", "https://api.clerk.com");
    environment.setProperty("validexia.clerk.max-token-lifetime-seconds", "120");
    environment.setProperty("validexia.clerk.clock-skew-seconds", "5");
    environment.setProperty(
        "spring.datasource.url", "jdbc:postgresql://db.validexia.org:5432/validexia");
    environment.setProperty("spring.datasource.username", "validexia_app");
    environment.setProperty("spring.datasource.password", "a".repeat(24));
    environment.setProperty("spring.flyway.enabled", "true");
    environment.setProperty("spring.flyway.user", "validexia_migrator");
    environment.setProperty("spring.flyway.password", "b".repeat(24));
    environment.setProperty("server.port", "8080");
    return environment;
  }

  @Test
  void validProductionConfigurationPasses() {
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(validProduction()));
  }

  @Test
  void stagingAllowsTestClerkKeyButProductionRequiresLive() {
    MockEnvironment staging = validProduction();
    staging.setActiveProfiles("staging");
    staging.setProperty("validexia.clerk.secret-key", "sk_test_" + "a".repeat(32));
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(staging));

    MockEnvironment production = validProduction();
    production.setProperty("validexia.clerk.secret-key", "sk_test_" + "a".repeat(32));
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> ProductionConfigurationValidator.validate(production));
    assertTrue(failure.getMessage().contains("CLERK_SECRET_KEY"));
  }

  @Test
  void missingBlankAndInvalidIssuerRejected() {
    MockEnvironment missing = validProduction();
    missing.setProperty("validexia.clerk.issuer", "");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(missing))
            .getMessage()
            .contains("CLERK_ISSUER"));

    MockEnvironment invalid = validProduction();
    invalid.setProperty("validexia.clerk.issuer", "http://clerk.validexia.org");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(invalid))
            .getMessage()
            .contains("CLERK_ISSUER"));
  }

  @Test
  void missingJwksAndLocalhostDatabaseDefaultRejected() {
    MockEnvironment environment = validProduction();
    environment.setProperty("validexia.clerk.jwks-url", " ");
    environment.setProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/validexia");
    String message =
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(environment))
            .getMessage();
    assertTrue(message.contains("CLERK_JWKS_URL"));
    assertTrue(message.contains("DB_URL"));
  }

  @Test
  void placeholdersAndWrongRolesRejected() {
    MockEnvironment environment = validProduction();
    environment.setProperty("spring.datasource.password", "change-me-please-now");
    environment.setProperty("spring.datasource.username", "validexia_migrator");
    environment.setProperty("spring.flyway.user", "validexia_app");
    String message =
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(environment))
            .getMessage();
    assertTrue(message.contains("DB_PASSWORD"));
    assertTrue(message.contains("DB_USER"));
    assertTrue(message.contains("FLYWAY_USER"));
  }

  @Test
  void flywayDisabledAndConditionalFeaturesValidated() {
    MockEnvironment environment = validProduction();
    environment.setProperty("spring.flyway.enabled", "false");
    environment.setProperty("validexia.documents.storage-enabled", "true");
    environment.setProperty("validexia.ai.enabled", "true");
    String message =
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(environment))
            .getMessage();
    assertTrue(message.contains("FLYWAY_ENABLED"));
    assertTrue(message.contains("VALIDEXIA_DOCUMENTS_STORAGE_BASE_PATH"));
    assertTrue(message.contains("VALIDEXIA_AI_API_KEY"));
  }

  @Test
  void developmentTestDemoAndNoProfileNeedNoProductionSettings() {
    for (String profile : new String[] {"dev", "development", "test", "demo", "local"}) {
      MockEnvironment environment = new MockEnvironment();
      environment.setActiveProfiles(profile);
      assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(environment));
    }
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(new MockEnvironment()));
  }

  @Test
  void unknownOrMixedProfilesFailClosed() {
    MockEnvironment misspelled = validProduction();
    misspelled.setActiveProfiles("prdo");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(misspelled))
            .getMessage()
            .contains("spring.profiles.active"));

    MockEnvironment mixed = validProduction();
    mixed.setActiveProfiles("prod", "dev");
    assertThrows(
        IllegalStateException.class, () -> ProductionConfigurationValidator.validate(mixed));
  }

  @Test
  void errorsNameKeysWithoutLeakingValues() {
    MockEnvironment environment = validProduction();
    String distinctivePassword = "distinctive-fake-password-value";
    environment.setProperty("spring.datasource.password", distinctivePassword);
    environment.setProperty("validexia.clerk.issuer", "");
    String message =
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(environment))
            .getMessage();
    assertTrue(message.contains("CLERK_ISSUER"));
    assertFalse(message.contains(distinctivePassword));
    assertFalse(message.contains("sk_live_"));
    assertFalse(message.contains("whsec_"));
    assertFalse(message.contains("jdbc:postgresql"));
  }

  @Test
  void corsOriginsOptionalButStrictInProduction() {
    // Empty (default) and exact https origins pass: no cross-origin, or allowlisted frontend.
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(validProduction()));
    MockEnvironment allowed = validProduction();
    allowed.setProperty(
        "validexia.cors.allowed-origins",
        "https://app.validexia.org, https://admin.validexia.org:8443");
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(allowed));

    for (String invalid :
        java.util.List.of(
            "*",
            "https://*.validexia.org",
            "http://app.validexia.org",
            "http://localhost:5173",
            "https://localhost:8443",
            "https://app.validexia.org/path",
            "not-an-origin")) {
      MockEnvironment environment = validProduction();
      environment.setProperty("validexia.cors.allowed-origins", invalid);
      String message =
          assertThrows(
                  IllegalStateException.class,
                  () -> ProductionConfigurationValidator.validate(environment),
                  invalid)
              .getMessage();
      assertTrue(message.contains("CORS_ALLOWED_ORIGINS"), invalid);
    }

    // Staging is production-like for CORS too: localhost development origins refuse startup.
    MockEnvironment staging = validProduction();
    staging.setActiveProfiles("staging");
    staging.setProperty("validexia.cors.allowed-origins", "http://localhost:5173");
    assertThrows(
        IllegalStateException.class, () -> ProductionConfigurationValidator.validate(staging));
  }

  @Test
  void validatorRunsBeforeContextCreation() throws Exception {
    ProductionConfigurationValidator validator = new ProductionConfigurationValidator();
    assertTrue(validator instanceof EnvironmentPostProcessor);
    assertTrue(validator.getOrder() == Ordered.LOWEST_PRECEDENCE);
    try (InputStream factories =
        getClass().getClassLoader().getResourceAsStream("META-INF/spring.factories")) {
      assertTrue(factories != null);
      String registration = new String(factories.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(registration.contains("EnvironmentPostProcessor"));
      assertTrue(registration.contains(ProductionConfigurationValidator.class.getName()));
    }
    MockEnvironment production = validProduction();
    production.setProperty("validexia.clerk.issuer", "");
    assertThrows(
        IllegalStateException.class, () -> validator.postProcessEnvironment(production, null));
  }

  @Test
  void objectStorageSelectedInProductionRequiresHttpsEndpointBucketAndCredentials() {
    MockEnvironment missing = validProduction();
    missing.setProperty("validexia.documents.storage-enabled", "true");
    missing.setProperty("validexia.documents.storage-adapter", "s3");
    String message =
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(missing))
            .getMessage();
    assertTrue(message.contains("VALIDEXIA_DOCUMENTS_OBJECT_ENDPOINT"));
    assertTrue(message.contains("VALIDEXIA_DOCUMENTS_OBJECT_BUCKET"));
    assertTrue(message.contains("VALIDEXIA_DOCUMENTS_OBJECT_ACCESS_KEY"));
    assertTrue(message.contains("VALIDEXIA_DOCUMENTS_OBJECT_SECRET_KEY"));
    // Selecting s3 must not demand the local root: no silent local fallback in production.
    assertFalse(message.contains("VALIDEXIA_DOCUMENTS_STORAGE_BASE_PATH"));

    MockEnvironment httpEndpoint = validProduction();
    httpEndpoint.setProperty("validexia.documents.storage-enabled", "true");
    httpEndpoint.setProperty("validexia.documents.storage-adapter", "s3");
    httpEndpoint.setProperty(
        "validexia.documents.object-endpoint", "http://account.r2.cloudflarestorage.com");
    httpEndpoint.setProperty("validexia.documents.object-bucket", "validexia-documents");
    httpEndpoint.setProperty("validexia.documents.object-access-key", "a".repeat(24));
    httpEndpoint.setProperty("validexia.documents.object-secret-key", "b".repeat(40));
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(httpEndpoint))
            .getMessage()
            .contains("VALIDEXIA_DOCUMENTS_OBJECT_ENDPOINT"));

    MockEnvironment complete = validProduction();
    complete.setProperty("validexia.documents.storage-enabled", "true");
    complete.setProperty("validexia.documents.storage-adapter", "s3");
    complete.setProperty(
        "validexia.documents.object-endpoint", "https://account.r2.cloudflarestorage.com");
    complete.setProperty("validexia.documents.object-bucket", "validexia-documents");
    complete.setProperty("validexia.documents.object-access-key", "a".repeat(24));
    complete.setProperty("validexia.documents.object-secret-key", "b".repeat(40));
    assertDoesNotThrow(() -> ProductionConfigurationValidator.validate(complete));

    MockEnvironment unknownAdapter = validProduction();
    unknownAdapter.setProperty("validexia.documents.storage-enabled", "true");
    unknownAdapter.setProperty("validexia.documents.storage-adapter", "gcs");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(unknownAdapter))
            .getMessage()
            .contains("VALIDEXIA_DOCUMENTS_STORAGE_ADAPTER"));
  }

  @Test
  void productionRefusesDisabledRateLimiting() {
    MockEnvironment disabled = validProduction();
    disabled.setProperty("validexia.rate-limit.enabled", "false");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> ProductionConfigurationValidator.validate(disabled))
            .getMessage()
            .contains("VALIDEXIA_RATE_LIMIT_ENABLED"));

    MockEnvironment staging = validProduction();
    staging.setActiveProfiles("staging");
    staging.setProperty("validexia.clerk.secret-key", "sk_test_" + "a".repeat(32));
    staging.setProperty("validexia.rate-limit.enabled", "false");
    assertThrows(
        IllegalStateException.class, () -> ProductionConfigurationValidator.validate(staging));
  }
}
