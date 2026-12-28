package com.validexia.platform.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.platform.config.RateLimitProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * M3.50 (finding F-02): token-bucket behaviour, filter keying and the 429 contract. A mutable clock
 * makes refill deterministic without sleeping.
 */
class RateLimitTest {

  private static final class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-12-28T00:00:00Z");

    void advanceSeconds(long seconds) {
      now = now.plusSeconds(seconds);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final MutableClock clock = new MutableClock();

  @AfterEach
  void clearContext() {
    RequestContext.clear();
  }

  private static RateLimitProperties properties(
      boolean trustForwardedFor, int ip, int webhook, int authenticated, int ai) {
    return new RateLimitProperties(
        true, trustForwardedFor, 50_000, ip, webhook, authenticated, 30, 60, ai, 30);
  }

  @Test
  void burstThenRefill() {
    TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(clock, 1000);
    for (int i = 0; i < 5; i++) {
      assertTrue(limiter.tryAcquire("k", 5).allowed());
    }
    TokenBucketRateLimiter.Decision denied = limiter.tryAcquire("k", 5);
    assertFalse(denied.allowed());
    assertEquals(0, denied.remaining());
    assertTrue(denied.retryAfterSeconds() >= 1);
    // 12 seconds at 5/minute refills exactly one token.
    clock.advanceSeconds(12);
    assertTrue(limiter.tryAcquire("k", 5).allowed());
    assertFalse(limiter.tryAcquire("k", 5).allowed());
    // A full minute restores the whole burst, never more.
    clock.advanceSeconds(600);
    for (int i = 0; i < 5; i++) {
      assertTrue(limiter.tryAcquire("k", 5).allowed());
    }
    assertFalse(limiter.tryAcquire("k", 5).allowed());
  }

  @Test
  void keysAreIsolated() {
    TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(clock, 1000);
    assertTrue(limiter.tryAcquire("a", 1).allowed());
    assertFalse(limiter.tryAcquire("a", 1).allowed());
    assertTrue(limiter.tryAcquire("b", 1).allowed());
  }

  @Test
  void memoryIsBoundedUnderKeyChurn() {
    TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(clock, 100);
    for (int i = 0; i < 500; i++) {
      limiter.tryAcquire("ip:" + i, 10);
    }
    assertTrue(limiter.bucketCount() <= 100, "buckets: " + limiter.bucketCount());
  }

  @Test
  void preAuthFilterRejectsWithStandardErrorShapeAndRetryAfter() throws Exception {
    PreAuthRateLimitFilter filter =
        new PreAuthRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(false, 2, 120, 600, 20));
    for (int i = 0; i < 2; i++) {
      MockHttpServletResponse ok = run(filter, request("GET", "/api/v1/vendors", "203.0.113.9"));
      assertEquals(200, ok.getStatus());
      assertEquals("2", ok.getHeader("X-RateLimit-Limit"));
      assertNotNull(ok.getHeader("X-RateLimit-Reset"));
    }
    MockHttpServletResponse rejected =
        run(filter, request("GET", "/api/v1/vendors", "203.0.113.9"));
    assertEquals(429, rejected.getStatus());
    assertNotNull(rejected.getHeader("Retry-After"));
    assertEquals("0", rejected.getHeader("X-RateLimit-Remaining"));
    String body = rejected.getContentAsString();
    assertTrue(body.contains("\"code\":\"RATE_LIMITED\""), body);
    assertTrue(body.contains("\"message\""), body);
    // A different client IP has its own budget.
    assertEquals(200, run(filter, request("GET", "/api/v1/vendors", "203.0.113.10")).getStatus());
  }

  @Test
  void healthProbesAndNonApiPathsAreExempt() throws Exception {
    PreAuthRateLimitFilter filter =
        new PreAuthRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(false, 1, 1, 1, 1));
    for (String path :
        new String[] {"/api/v1/health", "/api/v1/health/live", "/api/v1/health/ready"}) {
      for (int i = 0; i < 5; i++) {
        assertEquals(200, run(filter, request("GET", path, "203.0.113.9")).getStatus(), path);
      }
    }
    assertEquals(200, run(filter, request("GET", "/favicon.ico", "203.0.113.9")).getStatus());
  }

  @Test
  void webhookBucketIsSeparateAndStricter() throws Exception {
    PreAuthRateLimitFilter filter =
        new PreAuthRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(false, 100, 2, 600, 20));
    assertEquals(
        200, run(filter, request("POST", "/api/v1/webhooks/clerk", "198.51.100.1")).getStatus());
    assertEquals(
        200, run(filter, request("POST", "/api/v1/webhooks/clerk", "198.51.100.1")).getStatus());
    assertEquals(
        429, run(filter, request("POST", "/api/v1/webhooks/clerk", "198.51.100.1")).getStatus());
    // General budget untouched by webhook exhaustion.
    assertEquals(200, run(filter, request("GET", "/api/v1/vendors", "198.51.100.1")).getStatus());
  }

  @Test
  void forwardedForIgnoredUnlessTrusted() throws Exception {
    PreAuthRateLimitFilter untrusted =
        new PreAuthRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(false, 1, 120, 600, 20));
    MockHttpServletRequest first = request("GET", "/api/v1/vendors", "203.0.113.9");
    first.addHeader("X-Forwarded-For", "192.0.2.1");
    assertEquals(200, run(untrusted, first).getStatus());
    // Spoofing a new forwarded address does not mint a new bucket.
    MockHttpServletRequest spoofed = request("GET", "/api/v1/vendors", "203.0.113.9");
    spoofed.addHeader("X-Forwarded-For", "192.0.2.2");
    assertEquals(429, run(untrusted, spoofed).getStatus());

    PreAuthRateLimitFilter trusted =
        new PreAuthRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(true, 1, 120, 600, 20));
    MockHttpServletRequest viaProxy = request("GET", "/api/v1/vendors", "10.0.0.1");
    viaProxy.addHeader("X-Forwarded-For", "192.0.2.1, 10.0.0.1");
    assertEquals(200, run(trusted, viaProxy).getStatus());
    MockHttpServletRequest otherClient = request("GET", "/api/v1/vendors", "10.0.0.1");
    otherClient.addHeader("X-Forwarded-For", "192.0.2.2, 10.0.0.1");
    assertEquals(200, run(trusted, otherClient).getStatus());
  }

  @Test
  void authenticatedFilterKeysOnTenantAndUserAndAppliesCategoryLimits() throws Exception {
    AuthenticatedRateLimitFilter filter =
        new AuthenticatedRateLimitFilter(
            new TokenBucketRateLimiter(clock, 1000), properties(false, 1200, 120, 100, 2));
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    RequestContext.set(
        new RequestContext.Context("user_1", user, "sess_1", Instant.now(), tenant, "member"));
    String extract = "/api/v1/assessments/" + UUID.randomUUID() + "/extract";
    assertEquals(200, run(filter, request("POST", extract, "203.0.113.9")).getStatus());
    assertEquals(200, run(filter, request("POST", extract, "203.0.113.9")).getStatus());
    // AI category exhausted even though the general bucket has room.
    assertEquals(429, run(filter, request("POST", extract, "203.0.113.9")).getStatus());
    assertEquals(200, run(filter, request("GET", "/api/v1/vendors", "203.0.113.9")).getStatus());
    // Same user in another tenant, and another user in the same tenant, have separate budgets.
    RequestContext.set(
        new RequestContext.Context(
            "user_1", user, "sess_1", Instant.now(), UUID.randomUUID(), "member"));
    assertEquals(200, run(filter, request("POST", extract, "203.0.113.9")).getStatus());
    RequestContext.set(
        new RequestContext.Context(
            "user_2", UUID.randomUUID(), "sess_2", Instant.now(), tenant, "member"));
    assertEquals(200, run(filter, request("POST", extract, "203.0.113.9")).getStatus());
  }

  @Test
  void categoryClassification() {
    assertEquals(
        AuthenticatedRateLimitFilter.Category.UPLOAD,
        AuthenticatedRateLimitFilter.classify("POST", "/api/v1/documents"));
    assertEquals(
        AuthenticatedRateLimitFilter.Category.EXPORT,
        AuthenticatedRateLimitFilter.classify("GET", "/api/v1/reports/r1/export.csv"));
    assertEquals(
        AuthenticatedRateLimitFilter.Category.EXPORT,
        AuthenticatedRateLimitFilter.classify(
            "GET", "/api/v1/documents/" + UUID.randomUUID() + "/download"));
    assertEquals(
        AuthenticatedRateLimitFilter.Category.AI,
        AuthenticatedRateLimitFilter.classify("POST", "/api/v1/agents/runs"));
    assertEquals(
        AuthenticatedRateLimitFilter.Category.INVITATION,
        AuthenticatedRateLimitFilter.classify(
            "POST", "/api/v1/tenants/" + UUID.randomUUID() + "/invitations"));
    assertNull(AuthenticatedRateLimitFilter.classify("GET", "/api/v1/vendors"));
    assertNull(AuthenticatedRateLimitFilter.classify("GET", "/api/v1/documents"));
  }

  @Test
  void propertiesBoundsEnforced() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new RateLimitProperties(true, false, 50_000, 0, 120, 600, 30, 60, 20, 30));
    assertThrows(
        IllegalArgumentException.class,
        () -> new RateLimitProperties(true, false, 10, 1200, 120, 600, 30, 60, 20, 30));
    RateLimitProperties defaults =
        new RateLimitProperties(null, null, null, null, null, null, null, null, null, null);
    assertTrue(defaults.enabled());
    assertFalse(defaults.trustForwardedFor());
    assertEquals(1200, defaults.ipPerMinute());
  }

  private static MockHttpServletRequest request(String method, String path, String remoteAddr) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    request.setRemoteAddr(remoteAddr);
    return request;
  }

  private static MockHttpServletResponse run(
      RateLimitFilterSupport filter, MockHttpServletRequest request) throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter.doFilter(request, response, new MockFilterChain());
    return response;
  }
}
