package com.validexia.platform.security;

import com.validexia.platform.config.RateLimitProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * M3.50 (finding F-02): per-IP rate limiting before authentication.
 *
 * <p>Runs after {@link CorsAllowlistFilter} (so CORS preflights, which carry no credentials, are
 * answered there and never consume budget) and before {@link ClerkAuthenticationFilter}, so
 * unauthenticated floods are shed before token verification, JWKS lookups and directory queries
 * run. Webhook receivers get their own stricter per-IP bucket: they are unauthenticated by design
 * (signature-verified in the controller) and a forged-event flood must not be able to burn the
 * general budget or the signature-verification path.
 *
 * <p>Health probes are exempt by exact path — platform liveness/readiness checks must never be
 * throttled into a false DOWN. Non-API paths are exempt (they 404 without touching domain code).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 7)
public class PreAuthRateLimitFilter extends RateLimitFilterSupport {

  public PreAuthRateLimitFilter(TokenBucketRateLimiter limiter, RateLimitProperties properties) {
    super(limiter, properties);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getRequestURI();
    return !properties.enabled() || !path.startsWith("/api/v1/") || isHealthProbe(path);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String path = request.getRequestURI();
    boolean webhook = path.startsWith("/api/v1/webhooks/");
    String key = (webhook ? "webhook:ip:" : "ip:") + clientIp(request);
    int limit = webhook ? properties.webhookPerMinute() : properties.ipPerMinute();
    if (rejectIfLimited(response, limiter.tryAcquire(key, limit))) {
      return;
    }
    chain.doFilter(request, response);
  }
}
