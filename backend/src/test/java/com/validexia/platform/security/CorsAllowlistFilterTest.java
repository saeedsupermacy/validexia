package com.validexia.platform.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.platform.config.CorsProperties;
import jakarta.servlet.FilterChain;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * M3.35: exact-origin CORS allowlist. Preflight is answered before authentication; actual requests
 * always continue to the authentication filter. All origins below are synthetic fixtures.
 */
class CorsAllowlistFilterTest {

  private static final String APP_ORIGIN = "https://app.validexia.org";
  private static final String DEV_ORIGIN = "http://localhost:5173";

  private static CorsAllowlistFilter filter(String allowedOrigins) {
    return new CorsAllowlistFilter(new CorsProperties(allowedOrigins));
  }

  private static MockHttpServletRequest request(String method, String origin) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/v1/vendors");
    if (origin != null) {
      request.addHeader("Origin", origin);
    }
    return request;
  }

  private static MockHttpServletRequest preflight(String origin, String requestMethod) {
    MockHttpServletRequest request = request("OPTIONS", origin);
    request.addHeader("Access-Control-Request-Method", requestMethod);
    return request;
  }

  @Test
  void allowedOriginActualRequestEchoedAndContinuesToAuthentication() throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    filter(APP_ORIGIN).doFilter(request("GET", APP_ORIGIN), response, chain);
    assertEquals(APP_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
    assertEquals("Content-Disposition", response.getHeader("Access-Control-Expose-Headers"));
    assertTrue(response.getHeaders("Vary").contains("Origin"));
    assertNull(response.getHeader("Access-Control-Allow-Credentials"));
    assertNotNull(chain.getRequest(), "actual request must continue down the chain");
  }

  @Test
  void allowedPreflightAnsweredWithoutAuthentication() throws Exception {
    MockHttpServletRequest request = preflight(APP_ORIGIN, "POST");
    request.addHeader("Access-Control-Request-Headers", "authorization, content-type, x-tenant-id");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    // No Authorization header: a preflight carries no credentials by specification.
    filter(APP_ORIGIN).doFilter(request, response, chain);
    assertEquals(200, response.getStatus());
    assertEquals(APP_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
    assertTrue(response.getHeader("Access-Control-Allow-Methods").contains("POST"));
    assertTrue(response.getHeader("Access-Control-Allow-Headers").contains("X-Tenant-Id"));
    assertEquals("600", response.getHeader("Access-Control-Max-Age"));
    assertNull(response.getHeader("Access-Control-Allow-Credentials"));
    assertTrue(response.getHeaders("Vary").contains("Origin"));
    assertTrue(response.getHeaders("Vary").contains("Access-Control-Request-Method"));
    assertTrue(response.getHeaders("Vary").contains("Access-Control-Request-Headers"));
    assertNull(chain.getRequest(), "preflight must not reach authentication or controllers");
  }

  @Test
  void disallowedOriginGetsNoCorsHeaders() throws Exception {
    MockHttpServletResponse actual = new MockHttpServletResponse();
    MockFilterChain actualChain = new MockFilterChain();
    filter(APP_ORIGIN).doFilter(request("GET", "https://evil.example.org"), actual, actualChain);
    assertNull(actual.getHeader("Access-Control-Allow-Origin"));
    assertNull(actual.getHeader("Access-Control-Expose-Headers"));
    assertNotNull(actualChain.getRequest(), "actual request still faces authentication");

    MockHttpServletResponse preflight = new MockHttpServletResponse();
    MockFilterChain preflightChain = new MockFilterChain();
    filter(APP_ORIGIN)
        .doFilter(preflight("https://evil.example.org", "POST"), preflight, preflightChain);
    assertEquals(403, preflight.getStatus());
    assertNull(preflight.getHeader("Access-Control-Allow-Origin"));
    assertNull(preflightChain.getRequest());
  }

  @Test
  void emptyAllowlistAllowsNoCrossOrigin() throws Exception {
    MockHttpServletResponse actual = new MockHttpServletResponse();
    filter("").doFilter(request("GET", APP_ORIGIN), actual, new MockFilterChain());
    assertNull(actual.getHeader("Access-Control-Allow-Origin"));

    MockHttpServletResponse preflight = new MockHttpServletResponse();
    filter("").doFilter(preflight(APP_ORIGIN, "GET"), preflight, new MockFilterChain());
    assertEquals(403, preflight.getStatus());
    assertNull(preflight.getHeader("Access-Control-Allow-Origin"));
  }

  @Test
  void noOriginHeaderPassesThroughUntouched() throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    filter(APP_ORIGIN).doFilter(request("POST", null), response, chain);
    assertNull(response.getHeader("Access-Control-Allow-Origin"));
    assertTrue(response.getHeaders("Vary").isEmpty());
    assertNotNull(chain.getRequest());
  }

  @Test
  void preflightWithDisallowedMethodOrHeaderRejected() throws Exception {
    MockHttpServletResponse method = new MockHttpServletResponse();
    filter(APP_ORIGIN).doFilter(preflight(APP_ORIGIN, "TRACE"), method, new MockFilterChain());
    assertEquals(403, method.getStatus());
    assertNull(method.getHeader("Access-Control-Allow-Origin"));

    MockHttpServletRequest headerRequest = preflight(APP_ORIGIN, "POST");
    headerRequest.addHeader("Access-Control-Request-Headers", "authorization, x-api-key");
    MockHttpServletResponse header = new MockHttpServletResponse();
    filter(APP_ORIGIN).doFilter(headerRequest, header, new MockFilterChain());
    assertEquals(403, header.getStatus());
    assertNull(header.getHeader("Access-Control-Allow-Origin"));
  }

  @Test
  void actualRequestWithoutTokenStillRejectedByAuthentication() throws Exception {
    ClerkAuthenticationFilter authentication = new ClerkAuthenticationFilter(null, null, null);
    FilterChain chain = (req, res) -> authentication.doFilter(req, res, new MockFilterChain());
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter(APP_ORIGIN).doFilter(request("GET", APP_ORIGIN), response, chain);
    assertEquals(401, response.getStatus());
    // The allowlisted page may read the error; authentication itself is unchanged.
    assertEquals(APP_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
  }

  @Test
  void localhostHttpOriginAllowedForDevelopment() throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter(DEV_ORIGIN).doFilter(preflight(DEV_ORIGIN, "GET"), response, new MockFilterChain());
    assertEquals(200, response.getStatus());
    assertEquals(DEV_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
  }

  @Test
  void originFormatValidation() {
    assertEquals(List.of(), new CorsProperties("").origins());
    assertEquals(List.of(), new CorsProperties(null).origins());
    assertEquals(
        List.of(APP_ORIGIN, DEV_ORIGIN),
        new CorsProperties(APP_ORIGIN + ", " + DEV_ORIGIN + "," + APP_ORIGIN).origins());
    // Default ports and host case normalize to the serialized Origin form.
    assertEquals(
        List.of(APP_ORIGIN), new CorsProperties("https://APP.validexia.org:443").origins());

    for (String invalid :
        List.of(
            "*",
            "https://*.validexia.org",
            "https://app.validexia.org/path",
            "https://app.validexia.org/",
            "https://app.validexia.org?x=1",
            "https://user@app.validexia.org",
            "app.validexia.org",
            "ftp://app.validexia.org",
            "http://app.validexia.org",
            "https://app.validexia.org:99999",
            APP_ORIGIN + ",," + DEV_ORIGIN)) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> new CorsProperties(invalid), invalid);
      assertTrue(failure.getMessage().startsWith("CORS_ALLOWED_ORIGINS:"), invalid);
      assertFalse(failure.getMessage().contains("evil"), invalid);
    }
  }
}
