package com.validexia.platform.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * M3.49 (finding F-03): global backend security headers on every response.
 *
 * <p>Runs ahead of {@link CorsAllowlistFilter} and {@link ClerkAuthenticationFilter} so the headers
 * are present on CORS preflights, authentication failures, health probes, webhook responses and
 * 404s alike — not only on successful controller responses. Headers are set before the chain runs;
 * a controller may still replace a header with a stricter value of its own (document download sets
 * a sandboxed {@code Content-Security-Policy} and {@code no-store}).
 *
 * <p>The API serves JSON (plus attachment downloads and CSV exports) from its own origin and is
 * never embedded or rendered as a page, so the policy is deny-by-default: no framing, no sniffing,
 * no referrer leakage, no device permissions, and a CSP that allows nothing to load. The frontend
 * is a separate origin and sets its own host headers; nothing here constrains it.
 *
 * <p>{@code Strict-Transport-Security} is sent only when the request arrived over HTTPS — either
 * directly ({@link HttpServletRequest#isSecure()}) or through a TLS-terminating platform proxy that
 * reports {@code X-Forwarded-Proto: https}. Browsers ignore HSTS received over plain HTTP, so a
 * spoofed forwarded header on a direct HTTP request cannot pin anything; local HTTP development is
 * unaffected. No {@code preload} directive: preload-list submission is a founder/domain decision.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityHeadersFilter extends OncePerRequestFilter {

  static final String CONTENT_SECURITY_POLICY =
      "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";

  static final String PERMISSIONS_POLICY =
      "camera=(), microphone=(), geolocation=(), payment=(), usb=()";

  static final String STRICT_TRANSPORT_SECURITY = "max-age=31536000; includeSubDomains";

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("X-Frame-Options", "DENY");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader("Permissions-Policy", PERMISSIONS_POLICY);
    response.setHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY);
    if (isHttps(request)) {
      response.setHeader("Strict-Transport-Security", STRICT_TRANSPORT_SECURITY);
    }
    chain.doFilter(request, response);
  }

  private static boolean isHttps(HttpServletRequest request) {
    if (request.isSecure()) {
      return true;
    }
    String forwardedProto = request.getHeader("X-Forwarded-Proto");
    if (forwardedProto == null) {
      return false;
    }
    // A proxy chain appends comma-separated values; the first is the client-facing scheme.
    String clientScheme = forwardedProto.split(",", -1)[0].trim().toLowerCase(Locale.ROOT);
    return clientScheme.equals("https");
  }
}
