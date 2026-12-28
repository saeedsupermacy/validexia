package com.validexia.platform.security;

import com.validexia.platform.config.CorsProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * M3.35 CORS allowlist for the API.
 *
 * <p>Runs before {@link ClerkAuthenticationFilter} so a browser preflight — which by specification
 * carries no credentials — can be answered without a token. Only the preflight is answered here:
 * every actual request continues down the chain and is authenticated and tenant-checked exactly as
 * before. CORS is a browser read-permission, never an authentication bypass.
 *
 * <p>Behaviour is exact-match against {@link CorsProperties#origins()}: an allowlisted {@code
 * Origin} is echoed back in {@code Access-Control-Allow-Origin}; any other origin receives no CORS
 * headers, so the browser blocks the calling page from reading the response. With the default empty
 * allowlist no origin is echoed and same-origin/proxy and demo traffic is unchanged. Requests
 * without an {@code Origin} header (non-browser clients, webhooks) pass through untouched.
 *
 * <p>Authentication is bearer-token based (no cookies are read or set anywhere in the API), so
 * {@code Access-Control-Allow-Credentials} is never sent. Allowed methods and headers are limited
 * to what the API actually uses; the only exposed response header is {@code Content-Disposition},
 * which document downloads and CSV exports set.
 */
@Component
// M3.49: +5 so SecurityHeadersFilter (HIGHEST_PRECEDENCE) wraps preflight responses too;
// still ahead of ClerkAuthenticationFilter (+10), which preflights must not wait for.
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class CorsAllowlistFilter extends OncePerRequestFilter {

  /** Methods the API maps (GET mappings also answer HEAD in Spring MVC). */
  static final List<String> ALLOWED_METHODS =
      List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");

  /** Request headers the API reads: bearer token, JSON/multipart body, tenant selection. */
  static final List<String> ALLOWED_HEADERS =
      List.of("Authorization", "Content-Type", "X-Tenant-Id");

  /** CORS-safelisted headers a client may list in a preflight without needing allowance. */
  private static final Set<String> SAFELISTED_HEADERS =
      Set.of("accept", "accept-language", "content-language");

  static final String EXPOSED_HEADERS = "Content-Disposition";

  /** Bounded preflight cache: ten minutes, so an allowlist change takes effect promptly. */
  static final long MAX_AGE_SECONDS = 600;

  private final Set<String> allowedOrigins;

  public CorsAllowlistFilter(CorsProperties properties) {
    this.allowedOrigins = Set.copyOf(properties.origins());
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getRequestURI();
    return !path.equals("/api/v1") && !path.startsWith("/api/v1/");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String origin = request.getHeader("Origin");
    if (origin == null || origin.isBlank()) {
      chain.doFilter(request, response);
      return;
    }
    // The response differs by Origin whether or not it is allowlisted; caches must key on it.
    response.addHeader("Vary", "Origin");
    boolean allowed = allowedOrigins.contains(origin);

    String requestMethod = request.getHeader("Access-Control-Request-Method");
    boolean preflight =
        "OPTIONS".equals(request.getMethod()) && requestMethod != null && !requestMethod.isBlank();
    if (preflight) {
      response.addHeader("Vary", "Access-Control-Request-Method");
      response.addHeader("Vary", "Access-Control-Request-Headers");
      if (!allowed
          || !ALLOWED_METHODS.contains(requestMethod.trim())
          || !requestedHeadersAllowed(request.getHeader("Access-Control-Request-Headers"))) {
        // No CORS headers: the browser blocks the call. Nothing about the allowlist is revealed.
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentLength(0);
        return;
      }
      response.setStatus(HttpStatus.OK.value());
      response.setHeader("Access-Control-Allow-Origin", origin);
      response.setHeader("Access-Control-Allow-Methods", String.join(", ", ALLOWED_METHODS));
      response.setHeader("Access-Control-Allow-Headers", String.join(", ", ALLOWED_HEADERS));
      response.setHeader("Access-Control-Max-Age", Long.toString(MAX_AGE_SECONDS));
      response.setContentLength(0);
      return;
    }

    if (allowed) {
      response.setHeader("Access-Control-Allow-Origin", origin);
      response.setHeader("Access-Control-Expose-Headers", EXPOSED_HEADERS);
    }
    chain.doFilter(request, response);
  }

  private static boolean requestedHeadersAllowed(String requestedHeaders) {
    if (requestedHeaders == null || requestedHeaders.isBlank()) {
      return true;
    }
    Set<String> allowed = Set.of("authorization", "content-type", "x-tenant-id");
    for (String header : requestedHeaders.split(",", -1)) {
      String name = header.trim().toLowerCase(Locale.ROOT);
      if (!allowed.contains(name) && !SAFELISTED_HEADERS.contains(name)) {
        return false;
      }
    }
    return true;
  }
}
