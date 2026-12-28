package com.validexia.platform.security;

import com.validexia.platform.config.RateLimitProperties;
import com.validexia.platform.errors.ApiErrorHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Shared plumbing for the M3.50 rate-limit filters: client-IP resolution, the 429 response shape
 * and the {@code X-RateLimit-*} headers. Rejections use the standard API error body ({@code {code,
 * message}}) plus {@code Retry-After}, so clients see one error contract everywhere.
 */
abstract class RateLimitFilterSupport extends OncePerRequestFilter {

  protected final TokenBucketRateLimiter limiter;
  protected final RateLimitProperties properties;

  protected RateLimitFilterSupport(TokenBucketRateLimiter limiter, RateLimitProperties properties) {
    this.limiter = limiter;
    this.properties = properties;
  }

  protected static boolean isHealthProbe(String path) {
    return path.equals("/api/v1/health")
        || path.equals("/api/v1/health/live")
        || path.equals("/api/v1/health/ready");
  }

  /**
   * The client address used for per-IP buckets. {@code X-Forwarded-For} is honoured only when
   * explicitly configured ({@code validexia.rate-limit.trust-forwarded-for}) because the header is
   * client-spoofable unless a platform proxy overwrites it; with trust enabled the first entry is
   * the client-facing address.
   */
  protected String clientIp(HttpServletRequest request) {
    if (properties.trustForwardedFor()) {
      String forwarded = request.getHeader("X-Forwarded-For");
      if (forwarded != null && !forwarded.isBlank()) {
        String first = forwarded.split(",", -1)[0].trim();
        if (!first.isEmpty() && first.length() <= 64) {
          return first;
        }
      }
    }
    String remote = request.getRemoteAddr();
    return remote == null || remote.isBlank() ? "unknown" : remote;
  }

  protected static void writeRateLimitHeaders(
      HttpServletResponse response, TokenBucketRateLimiter.Decision decision) {
    response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
    response.setHeader("X-RateLimit-Remaining", Integer.toString(decision.remaining()));
    response.setHeader("X-RateLimit-Reset", Long.toString(decision.resetEpochSeconds()));
  }

  /** Writes the 429 and returns true when the decision rejects the request. */
  protected static boolean rejectIfLimited(
      HttpServletResponse response, TokenBucketRateLimiter.Decision decision) throws IOException {
    writeRateLimitHeaders(response, decision);
    if (decision.allowed()) {
      return false;
    }
    response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
    response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response
        .getWriter()
        .write(ApiErrorHandler.bodyJson("RATE_LIMITED", "Too many requests; retry later"));
    return true;
  }
}
