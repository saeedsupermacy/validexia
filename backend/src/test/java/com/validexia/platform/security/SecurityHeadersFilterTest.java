package com.validexia.platform.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * M3.49 (finding F-03): every backend response carries the deny-by-default header set, including
 * responses that never reach a controller. HSTS is HTTPS-only so local HTTP development and plain
 * HTTP probes are unaffected.
 */
class SecurityHeadersFilterTest {

  private final SecurityHeadersFilter filter = new SecurityHeadersFilter();

  private MockHttpServletResponse run(MockHttpServletRequest request) throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(request, response, chain);
    assertNotNull(chain.getRequest(), "request must continue down the chain");
    return response;
  }

  @Test
  void plainHttpResponseCarriesHeadersWithoutHsts() throws Exception {
    MockHttpServletResponse response =
        run(new MockHttpServletRequest("GET", "/api/v1/health/live"));
    assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    assertEquals("DENY", response.getHeader("X-Frame-Options"));
    assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
    assertEquals(
        SecurityHeadersFilter.PERMISSIONS_POLICY, response.getHeader("Permissions-Policy"));
    assertEquals(
        SecurityHeadersFilter.CONTENT_SECURITY_POLICY,
        response.getHeader("Content-Security-Policy"));
    assertNull(response.getHeader("Strict-Transport-Security"));
  }

  @Test
  void secureRequestCarriesHsts() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/vendors");
    request.setSecure(true);
    MockHttpServletResponse response = run(request);
    assertEquals(
        SecurityHeadersFilter.STRICT_TRANSPORT_SECURITY,
        response.getHeader("Strict-Transport-Security"));
  }

  @Test
  void forwardedHttpsFromPlatformProxyCarriesHsts() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/vendors");
    request.addHeader("X-Forwarded-Proto", "https");
    assertEquals(
        SecurityHeadersFilter.STRICT_TRANSPORT_SECURITY,
        run(request).getHeader("Strict-Transport-Security"));

    MockHttpServletRequest chained = new MockHttpServletRequest("GET", "/api/v1/vendors");
    chained.addHeader("X-Forwarded-Proto", "https, http");
    assertEquals(
        SecurityHeadersFilter.STRICT_TRANSPORT_SECURITY,
        run(chained).getHeader("Strict-Transport-Security"));
  }

  @Test
  void forwardedHttpDoesNotCarryHsts() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/vendors");
    request.addHeader("X-Forwarded-Proto", "http");
    assertNull(run(request).getHeader("Strict-Transport-Security"));
  }

  @Test
  void nonApiPathsAreCoveredToo() throws Exception {
    MockHttpServletResponse response = run(new MockHttpServletRequest("GET", "/swagger-ui"));
    assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    assertEquals("DENY", response.getHeader("X-Frame-Options"));
  }
}
