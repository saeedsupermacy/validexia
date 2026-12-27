package com.validexia.platform.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * M3.35 CORS origin allowlist.
 *
 * <p>{@code CORS_ALLOWED_ORIGINS} is a comma-separated list of exact origins ({@code
 * scheme://host[:port]}). Empty — the default — allows no cross-origin browser access at all, so
 * same-origin/proxy deployments and the demo are unchanged. Wildcards are never accepted, in any
 * profile: a permissive origin would let any website read API responses with a victim's bearer
 * token if one were ever exposed to it, and there is no deployment shape here that needs one.
 *
 * <p>Format rules are enforced when the property binds, so a malformed value fails startup instead
 * of silently disabling or widening CORS: http is accepted only for localhost (local development);
 * every other origin must be https. {@link ProductionConfigurationValidator} additionally refuses
 * http and local hosts under prod/staging profiles before the context is created.
 */
@ConfigurationProperties(prefix = "validexia.cors")
public record CorsProperties(String allowedOrigins) {

  /** Upper bound on configured origins; a longer list is a configuration error, not a feature. */
  static final int MAX_ORIGINS = 32;

  public CorsProperties {
    // Validate eagerly so a bad value fails startup; the parsed form is recomputed by origins().
    parseOrigins(allowedOrigins);
  }

  /** The normalized exact origins allowed to read API responses cross-origin. */
  public List<String> origins() {
    return parseOrigins(allowedOrigins);
  }

  /**
   * Parses and normalizes the comma-separated allowlist. Normalization lowercases scheme and host
   * and drops a default port, matching the serialized {@code Origin} header browsers send, so the
   * filter can compare by exact string equality. Error messages name the reason only and never echo
   * the configured value.
   */
  static List<String> parseOrigins(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    LinkedHashSet<String> origins = new LinkedHashSet<>();
    for (String entry : raw.split(",", -1)) {
      String origin = entry.trim();
      if (origin.isEmpty()) {
        throw invalid("empty entry in the comma-separated list");
      }
      origins.add(normalizeOrigin(origin));
    }
    if (origins.size() > MAX_ORIGINS) {
      throw invalid("more than " + MAX_ORIGINS + " origins configured");
    }
    return List.copyOf(new ArrayList<>(origins));
  }

  private static String normalizeOrigin(String origin) {
    if (origin.contains("*")) {
      throw invalid("wildcard origins are never allowed");
    }
    URI uri;
    try {
      uri = URI.create(origin);
    } catch (IllegalArgumentException e) {
      throw invalid("every entry must be an exact origin (scheme://host[:port])");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("https") && !scheme.equals("http")) {
      throw invalid("every entry must use https (http is localhost-only for development)");
    }
    if (uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null
        || (uri.getPath() != null && !uri.getPath().isEmpty())) {
      throw invalid("every entry must be an exact origin (scheme://host[:port], no path)");
    }
    int port = uri.getPort();
    if (port != -1 && (port < 1 || port > 65535)) {
      throw invalid("every entry must carry a valid port");
    }
    String host = uri.getHost().toLowerCase(Locale.ROOT);
    String bareHost =
        host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    if (scheme.equals("http") && !isLocalHost(bareHost)) {
      throw invalid("http origins are allowed only for localhost development");
    }
    String displayHost = bareHost.contains(":") ? "[" + bareHost + "]" : bareHost;
    boolean defaultPort =
        port == -1
            || (scheme.equals("https") && port == 443)
            || (scheme.equals("http") && port == 80);
    return scheme + "://" + displayHost + (defaultPort ? "" : ":" + port);
  }

  static boolean isLocalHost(String host) {
    String lower = host.toLowerCase(Locale.ROOT);
    return lower.equals("localhost")
        || lower.equals("127.0.0.1")
        || lower.equals("::1")
        || lower.endsWith(".localhost");
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException("CORS_ALLOWED_ORIGINS: " + reason);
  }
}
