package com.validexia.platform.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;

/**
 * M3.34 production configuration validation.
 *
 * <p>Runs as an {@link EnvironmentPostProcessor} after config data (application.yaml and
 * environment variables) has been loaded but before the application context, datasource, Flyway or
 * web server are created, so a misconfigured production deployment fails startup before it can
 * serve requests or run migrations against the wrong database.
 *
 * <p>Mode is selected by Spring profile. {@code prod}, {@code production} and {@code staging}
 * require the full production configuration. {@code dev}, {@code development}, {@code test}, {@code
 * demo}, {@code local} and no profile at all preserve the existing local/test/demo behaviour with
 * no production credentials required. Any other profile name fails startup: an unknown or
 * misspelled production-like profile must never silently fall back to development behaviour. Mixing
 * a production-like profile with a development profile is likewise rejected as ambiguous.
 *
 * <p>Errors name the configuration key and the reason only. Configured values — above all secrets
 * and connection strings — are never included. No network calls are made; URL checks are purely
 * syntactic.
 */
public class ProductionConfigurationValidator implements EnvironmentPostProcessor, Ordered {

  static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production", "staging");
  static final Set<String> DEVELOPMENT_PROFILES =
      Set.of("dev", "development", "test", "demo", "local", "default");

  private static final List<String> PLACEHOLDER_MARKERS =
      List.of(
          "change-me",
          "changeme",
          "change_me",
          "placeholder",
          "replace-me",
          "replace_me",
          "your-",
          "your_",
          "example",
          "sample-secret",
          "insert-");

  @Override
  public int getOrder() {
    // After ConfigDataEnvironmentPostProcessor so application.yaml placeholders are resolved.
    return Ordered.LOWEST_PRECEDENCE;
  }

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication app) {
    validate(environment);
  }

  static void validate(Environment environment) {
    List<String> profiles = new ArrayList<>();
    for (String profile : environment.getActiveProfiles()) {
      profiles.add(profile.trim().toLowerCase(Locale.ROOT));
    }
    List<String> unknown =
        profiles.stream()
            .filter(p -> !PRODUCTION_PROFILES.contains(p) && !DEVELOPMENT_PROFILES.contains(p))
            .toList();
    boolean production = profiles.stream().anyMatch(PRODUCTION_PROFILES::contains);
    boolean development = profiles.stream().anyMatch(DEVELOPMENT_PROFILES::contains);

    List<String> violations = new ArrayList<>();
    if (!unknown.isEmpty()) {
      violations.add(
          "spring.profiles.active: unknown profile(s) "
              + unknown
              + "; expected one of prod, production, staging, dev, development, test, demo,"
              + " local");
    }
    if (production && development) {
      violations.add(
          "spring.profiles.active: production-like and development profiles must not be combined");
    }
    if (!violations.isEmpty()) {
      throw failure(violations);
    }
    if (!production) {
      return;
    }
    boolean strictProduction = profiles.contains("prod") || profiles.contains("production");

    requireHttpsUrl(environment, "validexia.clerk.issuer", "CLERK_ISSUER", violations, false);
    requireHttpsUrl(environment, "validexia.clerk.jwks-url", "CLERK_JWKS_URL", violations, true);
    requireAuthorizedParties(environment, violations);
    requireSecret(
        environment,
        "validexia.clerk.webhook-signing-secret",
        "CLERK_WEBHOOK_SIGNING_SECRET",
        "whsec_",
        violations);
    requireClerkSecretKey(environment, strictProduction, violations);
    requireHttpsUrl(
        environment,
        "validexia.clerk.api-base-url",
        "validexia.clerk.api-base-url",
        violations,
        false);
    requireTokenSettings(environment, violations);
    requireDatabase(environment, violations);
    requireFlyway(environment, violations);
    requireServerPort(environment, violations);
    requireCorsOrigins(environment, violations);
    requireRateLimiting(environment, violations);
    requireConditionalFeatures(environment, violations);

    if (!violations.isEmpty()) {
      throw failure(violations);
    }
  }

  private static IllegalStateException failure(List<String> violations) {
    return new IllegalStateException(
        "Production configuration validation failed; refusing to start:\n - "
            + String.join("\n - ", violations));
  }

  private static String value(Environment environment, String property) {
    String value = environment.getProperty(property);
    return value == null ? "" : value.trim();
  }

  private static boolean isPlaceholder(String value) {
    String lower = value.toLowerCase(Locale.ROOT);
    if (lower.startsWith("<") && lower.endsWith(">")) {
      return true;
    }
    return PLACEHOLDER_MARKERS.stream().anyMatch(lower::contains);
  }

  private static boolean requirePresent(
      Environment environment, String property, String key, List<String> violations) {
    String value = value(environment, property);
    if (value.isEmpty()) {
      violations.add(key + ": required in production but missing or blank");
      return false;
    }
    if (isPlaceholder(value)) {
      violations.add(key + ": placeholder value is not allowed in production");
      return false;
    }
    return true;
  }

  private static void requireHttpsUrl(
      Environment environment,
      String property,
      String key,
      List<String> violations,
      boolean requirePath) {
    if (!requirePresent(environment, property, key, violations)) {
      return;
    }
    URI uri;
    try {
      uri = URI.create(value(environment, property));
    } catch (IllegalArgumentException e) {
      violations.add(key + ": must be a valid https URL");
      return;
    }
    if (!"https".equalsIgnoreCase(uri.getScheme())
        || uri.getHost() == null
        || uri.getUserInfo() != null
        || isLocalHost(uri.getHost())) {
      violations.add(key + ": must be an https URL with a non-local host and no userinfo");
    } else if (requirePath
        && (uri.getPath() == null || uri.getPath().isBlank() || "/".equals(uri.getPath()))) {
      violations.add(key + ": must include the JWKS document path");
    }
  }

  private static void requireAuthorizedParties(Environment environment, List<String> violations) {
    if (!requirePresent(
        environment, "validexia.clerk.authorized-parties", "CLERK_AZP", violations)) {
      return;
    }
    for (String party : value(environment, "validexia.clerk.authorized-parties").split(",", -1)) {
      String origin = party.trim();
      URI uri;
      try {
        uri = URI.create(origin);
      } catch (IllegalArgumentException e) {
        violations.add("CLERK_AZP: every authorized party must be an https origin");
        return;
      }
      if (!"https".equalsIgnoreCase(uri.getScheme())
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || isLocalHost(uri.getHost())
          || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
        violations.add("CLERK_AZP: every authorized party must be an https origin");
        return;
      }
    }
  }

  private static void requireSecret(
      Environment environment,
      String property,
      String key,
      String requiredPrefix,
      List<String> violations) {
    if (!requirePresent(environment, property, key, violations)) {
      return;
    }
    String secret = value(environment, property);
    if (!secret.startsWith(requiredPrefix) || secret.length() < requiredPrefix.length() + 16) {
      violations.add(key + ": malformed secret (expected Clerk/Svix format)");
    }
  }

  private static void requireClerkSecretKey(
      Environment environment, boolean strictProduction, List<String> violations) {
    if (!requirePresent(
        environment, "validexia.clerk.secret-key", "CLERK_SECRET_KEY", violations)) {
      return;
    }
    String secret = value(environment, "validexia.clerk.secret-key");
    boolean live = secret.startsWith("sk_live_");
    boolean test = secret.startsWith("sk_test_");
    if ((!live && !test) || secret.length() < 24) {
      violations.add("CLERK_SECRET_KEY: malformed secret (expected Clerk secret-key format)");
    } else if (strictProduction && !live) {
      violations.add("CLERK_SECRET_KEY: production requires a live Clerk secret key");
    }
  }

  private static void requireTokenSettings(Environment environment, List<String> violations) {
    Long lifetime =
        environment.getProperty("validexia.clerk.max-token-lifetime-seconds", Long.class);
    if (lifetime != null && (lifetime < 1 || lifetime > 300)) {
      violations.add(
          "validexia.clerk.max-token-lifetime-seconds: must be between 1 and 300 seconds");
    }
    Long skew = environment.getProperty("validexia.clerk.clock-skew-seconds", Long.class);
    if (skew != null && (skew < 0 || skew > 60)) {
      violations.add("validexia.clerk.clock-skew-seconds: must be between 0 and 60 seconds");
    }
  }

  private static void requireDatabase(Environment environment, List<String> violations) {
    if (requirePresent(environment, "spring.datasource.url", "DB_URL", violations)) {
      String url = value(environment, "spring.datasource.url");
      String prefix = "jdbc:postgresql://";
      if (!url.startsWith(prefix)) {
        violations.add("DB_URL: must be a jdbc:postgresql:// URL with an explicit host");
      } else {
        String authorityAndPath = url.substring(prefix.length());
        int slash = authorityAndPath.indexOf('/');
        String authority = slash < 0 ? authorityAndPath : authorityAndPath.substring(0, slash);
        String database =
            slash < 0 ? "" : authorityAndPath.substring(slash + 1).split("[?;]", 2)[0];
        String host =
            authority.startsWith("[")
                ? authority.substring(0, authority.indexOf(']') + 1)
                : authority.split(":", 2)[0];
        if (authority.contains("@")) {
          violations.add("DB_URL: must not embed credentials in the URL");
        } else if (host.isBlank() || isLocalHost(host)) {
          violations.add(
              "DB_URL: production database host must be explicit and non-local"
                  + " (the localhost default is development-only)");
        } else if (database.isBlank()) {
          violations.add("DB_URL: must name a database");
        }
      }
    }
    if (requirePresent(environment, "spring.datasource.username", "DB_USER", violations)
        && !"validexia_app".equals(value(environment, "spring.datasource.username"))) {
      violations.add("DB_USER: application must connect as the restricted validexia_app role");
    }
    requirePassword(environment, "spring.datasource.password", "DB_PASSWORD", violations);
  }

  private static void requireFlyway(Environment environment, List<String> violations) {
    Boolean enabled = environment.getProperty("spring.flyway.enabled", Boolean.class, true);
    if (!Boolean.TRUE.equals(enabled)) {
      violations.add(
          "FLYWAY_ENABLED: migrations must run at startup in production"
              + " (no separate migration job exists)");
      return;
    }
    if (requirePresent(environment, "spring.flyway.user", "FLYWAY_USER", violations)
        && "validexia_app".equals(value(environment, "spring.flyway.user"))) {
      violations.add("FLYWAY_USER: migrator must be distinct from the validexia_app role");
    }
    requirePassword(environment, "spring.flyway.password", "FLYWAY_PASSWORD", violations);
  }

  private static void requirePassword(
      Environment environment, String property, String key, List<String> violations) {
    if (requirePresent(environment, property, key, violations)
        && value(environment, property).length() < 12) {
      violations.add(key + ": password is too short for production");
    }
  }

  private static void requireServerPort(Environment environment, List<String> violations) {
    String port = value(environment, "server.port");
    if (port.isEmpty()) {
      return;
    }
    try {
      int parsed = Integer.parseInt(port);
      if (parsed < 1 || parsed > 65535) {
        violations.add("server.port: must be between 1 and 65535");
      }
    } catch (NumberFormatException e) {
      violations.add("server.port: must be a valid port number");
    }
  }

  /**
   * M3.35: CORS origins are optional (empty means no cross-origin browser access, the safe
   * default), but every configured origin must be an exact https origin on a non-local host under
   * prod/staging. Wildcards, paths and http/localhost development origins refuse startup here,
   * before the context exists; {@link CorsProperties} enforces the format rules in every profile.
   */
  private static void requireCorsOrigins(Environment environment, List<String> violations) {
    String raw = value(environment, "validexia.cors.allowed-origins");
    if (raw.isEmpty()) {
      return;
    }
    List<String> origins;
    try {
      origins = CorsProperties.parseOrigins(raw);
    } catch (IllegalArgumentException e) {
      violations.add(e.getMessage());
      return;
    }
    for (String origin : origins) {
      URI uri = URI.create(origin);
      if (!"https".equals(uri.getScheme()) || isLocalHost(uri.getHost())) {
        violations.add(
            "CORS_ALLOWED_ORIGINS: every origin must be https on a non-local host in production");
        return;
      }
    }
  }

  private static void requireRateLimiting(Environment environment, List<String> violations) {
    // M3.50 (F-02): production must not run with rate limiting switched off. Numeric bounds are
    // enforced by RateLimitProperties at bind time; this check runs earlier and covers the flag.
    Boolean enabled = environment.getProperty("validexia.rate-limit.enabled", Boolean.class, true);
    if (!Boolean.TRUE.equals(enabled)) {
      violations.add("VALIDEXIA_RATE_LIMIT_ENABLED: rate limiting must stay enabled in production");
    }
  }

  private static void requireConditionalFeatures(Environment environment, List<String> violations) {
    Boolean storageEnabled =
        environment.getProperty("validexia.documents.storage-enabled", Boolean.class, false);
    String storageAdapter =
        value(environment, "validexia.documents.storage-adapter").toLowerCase(Locale.ROOT);
    if (!storageAdapter.isEmpty()
        && !storageAdapter.equals("local")
        && !storageAdapter.equals("s3")) {
      violations.add("VALIDEXIA_DOCUMENTS_STORAGE_ADAPTER: must be local or s3");
    }
    if (Boolean.TRUE.equals(storageEnabled) && storageAdapter.equals("s3")) {
      // M3.41: object storage selected in production requires the full env-gated configuration
      // with an https endpoint. Names/reasons only; credential values are never included and
      // no provider call is made at startup.
      requireHttpsUrl(
          environment,
          "validexia.documents.object-endpoint",
          "VALIDEXIA_DOCUMENTS_OBJECT_ENDPOINT",
          violations,
          false);
      requirePresent(
          environment,
          "validexia.documents.object-bucket",
          "VALIDEXIA_DOCUMENTS_OBJECT_BUCKET",
          violations);
      requirePresent(
          environment,
          "validexia.documents.object-access-key",
          "VALIDEXIA_DOCUMENTS_OBJECT_ACCESS_KEY",
          violations);
      requirePresent(
          environment,
          "validexia.documents.object-secret-key",
          "VALIDEXIA_DOCUMENTS_OBJECT_SECRET_KEY",
          violations);
    } else if (Boolean.TRUE.equals(storageEnabled)) {
      requirePresent(
          environment,
          "validexia.documents.storage-base-path",
          "VALIDEXIA_DOCUMENTS_STORAGE_BASE_PATH",
          violations);
    }
    Boolean aiEnabled = environment.getProperty("validexia.ai.enabled", Boolean.class, false);
    if (Boolean.TRUE.equals(aiEnabled)) {
      requirePresent(environment, "validexia.ai.api-key", "VALIDEXIA_AI_API_KEY", violations);
      requirePresent(environment, "validexia.ai.model", "VALIDEXIA_AI_MODEL", violations);
      String provider = value(environment, "validexia.ai.provider");
      if (!provider.isEmpty()
          && !Set.of("anthropic", "groq").contains(provider.toLowerCase(Locale.ROOT))) {
        violations.add("VALIDEXIA_AI_PROVIDER: must be anthropic or groq when AI is enabled");
      }
    }
  }

  private static boolean isLocalHost(String host) {
    String lower = host.toLowerCase(Locale.ROOT);
    return lower.equals("localhost")
        || lower.equals("127.0.0.1")
        || lower.equals("::1")
        || lower.equals("[::1]")
        || lower.endsWith(".localhost")
        || lower.endsWith(".local");
  }
}
