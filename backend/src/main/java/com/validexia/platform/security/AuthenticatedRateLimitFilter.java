package com.validexia.platform.security;

import com.validexia.platform.config.RateLimitProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * M3.50 (finding F-02): per-tenant-and-user rate limiting after authentication.
 *
 * <p>Runs after {@link ClerkAuthenticationFilter} so buckets key on the verified identity ({@code
 * tenantId:userId} from {@link RequestContext}), never on caller-supplied headers — rotating {@code
 * X-Tenant-Id} cannot mint fresh budget because membership is re-verified before this filter sees
 * the request, and requests without a selected tenant key on the user alone.
 *
 * <p>Every authenticated request draws from the general bucket; expensive categories additionally
 * draw from a stricter bucket: document upload (multipart + PDF extraction), report export and
 * document download (bulk data egress), AI-backed assessment/agent calls (provider cost), and
 * invitation create/accept (membership-granting surface). Category classification is by exact
 * method + path shape against the current controller inventory; unmatched paths are general-only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 15)
public class AuthenticatedRateLimitFilter extends RateLimitFilterSupport {

  public AuthenticatedRateLimitFilter(
      TokenBucketRateLimiter limiter, RateLimitProperties properties) {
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
    var context = RequestContext.current().orElse(null);
    if (context == null) {
      // No verified identity: the auth filter has already rejected (or exempted) this request;
      // the pre-auth IP bucket is the applicable limit.
      chain.doFilter(request, response);
      return;
    }
    String identity =
        (context.tenantId() == null ? "none" : context.tenantId().toString())
            + ":"
            + context.userId();
    if (rejectIfLimited(
        response, limiter.tryAcquire("auth:" + identity, properties.authenticatedPerMinute()))) {
      return;
    }
    Category category = classify(request.getMethod(), request.getRequestURI());
    if (category != null
        && rejectIfLimited(
            response,
            limiter.tryAcquire(category.keyPrefix + ":" + identity, category.limit(properties)))) {
      return;
    }
    chain.doFilter(request, response);
  }

  enum Category {
    UPLOAD("upload"),
    EXPORT("export"),
    AI("ai"),
    INVITATION("invitation");

    private final String keyPrefix;

    Category(String keyPrefix) {
      this.keyPrefix = keyPrefix;
    }

    int limit(RateLimitProperties properties) {
      return switch (this) {
        case UPLOAD -> properties.uploadPerMinute();
        case EXPORT -> properties.exportPerMinute();
        case AI -> properties.aiPerMinute();
        case INVITATION -> properties.invitationPerMinute();
      };
    }
  }

  static @Nullable Category classify(String method, String path) {
    String verb = method == null ? "" : method.toUpperCase(Locale.ROOT);
    if (verb.equals("POST") && path.equals("/api/v1/documents")) {
      return Category.UPLOAD;
    }
    if (verb.equals("GET")
        && ((path.startsWith("/api/v1/reports/") && path.endsWith("/export.csv"))
            || (path.startsWith("/api/v1/documents/") && path.endsWith("/download"))
            || path.equals("/api/v1/tenant-data-export"))) {
      return Category.EXPORT;
    }
    if (verb.equals("POST")
        && ((path.startsWith("/api/v1/assessments/")
                && (path.endsWith("/extract") || path.endsWith("/compare")))
            || path.equals("/api/v1/agents/runs")
            || (path.startsWith("/api/v1/agents/runs/") && path.endsWith("/resume")))) {
      return Category.AI;
    }
    if (verb.equals("POST")
        && ((path.startsWith("/api/v1/tenants/") && path.endsWith("/invitations"))
            || (path.startsWith("/api/v1/invitations/") && path.endsWith("/accept")))) {
      return Category.INVITATION;
    }
    return null;
  }
}
