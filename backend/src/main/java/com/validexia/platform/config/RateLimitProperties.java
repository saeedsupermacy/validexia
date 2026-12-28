package com.validexia.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * M3.50 (finding F-02) rate-limit configuration.
 *
 * <p>Limits are token-bucket capacities that refill continuously at the same number of tokens per
 * minute, so the configured value is both the burst size and the sustained per-minute rate.
 * Defaults (in {@code application.yaml}) are deliberately generous for general traffic — the goal
 * is bounding abuse and provider-cost burn, not shaping normal beta use — and stricter for the
 * expensive categories (upload, export/download, AI, invitations, webhook).
 *
 * <p>Bounds are enforced when the property binds, so a nonsensical value fails startup instead of
 * silently disabling or over-tightening limiting. {@link ProductionConfigurationValidator}
 * additionally refuses {@code enabled=false} under prod/staging profiles: production must not run
 * without rate limiting because an operator flipped a flag.
 *
 * <p>{@code trustForwardedFor} defaults to false. Only enable it when the deployment sits behind a
 * platform proxy that overwrites {@code X-Forwarded-For}; otherwise any client could spoof the
 * header and rotate identities to evade the per-IP buckets.
 */
@ConfigurationProperties(prefix = "validexia.rate-limit")
public record RateLimitProperties(
    Boolean enabled,
    Boolean trustForwardedFor,
    Integer maxBuckets,
    Integer ipPerMinute,
    Integer webhookPerMinute,
    Integer authenticatedPerMinute,
    Integer uploadPerMinute,
    Integer exportPerMinute,
    Integer aiPerMinute,
    Integer invitationPerMinute) {

  static final int MIN_PER_MINUTE = 1;
  static final int MAX_PER_MINUTE = 100_000;
  static final int MIN_BUCKETS = 100;
  static final int MAX_BUCKETS = 1_000_000;

  public RateLimitProperties {
    enabled = enabled == null || enabled;
    trustForwardedFor = trustForwardedFor != null && trustForwardedFor;
    maxBuckets = bounded("max-buckets", maxBuckets, 50_000, MIN_BUCKETS, MAX_BUCKETS);
    ipPerMinute = bounded("ip-per-minute", ipPerMinute, 1_200, MIN_PER_MINUTE, MAX_PER_MINUTE);
    webhookPerMinute =
        bounded("webhook-per-minute", webhookPerMinute, 120, MIN_PER_MINUTE, MAX_PER_MINUTE);
    authenticatedPerMinute =
        bounded(
            "authenticated-per-minute",
            authenticatedPerMinute,
            600,
            MIN_PER_MINUTE,
            MAX_PER_MINUTE);
    uploadPerMinute =
        bounded("upload-per-minute", uploadPerMinute, 30, MIN_PER_MINUTE, MAX_PER_MINUTE);
    exportPerMinute =
        bounded("export-per-minute", exportPerMinute, 60, MIN_PER_MINUTE, MAX_PER_MINUTE);
    aiPerMinute = bounded("ai-per-minute", aiPerMinute, 20, MIN_PER_MINUTE, MAX_PER_MINUTE);
    invitationPerMinute =
        bounded("invitation-per-minute", invitationPerMinute, 30, MIN_PER_MINUTE, MAX_PER_MINUTE);
  }

  private static int bounded(String name, Integer value, int fallback, int min, int max) {
    int resolved = value == null ? fallback : value;
    if (resolved < min || resolved > max) {
      throw new IllegalArgumentException(
          "validexia.rate-limit." + name + ": must be between " + min + " and " + max);
    }
    return resolved;
  }
}
