package com.validexia.platform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * M3.40 deployment integration: the M3.34–M3.39 pieces exercised together through the real filter
 * chain in one context — CORS preflight vs actual-request authentication, synthetic Clerk token
 * verification (local JWKS fixture only, no live Clerk), tenant bootstrap handoff into a
 * representative vendor write/read, cross-tenant isolation on that data path, suspended-membership
 * denial, and public health probes. Unit behaviour of each piece stays covered by its own slice
 * tests; this class adds only the composition assertions those tests cannot make.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.cors.allowed-origins=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class DeploymentIntegrationTest {

  private static final String APP_ORIGIN = "https://app.validexia.test";
  private static final String EVIL_ORIGIN = "https://evil.example.org";

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(),
        Instant.now(),
        60,
        Map.of("sub", subject, "sid", "sess_" + UUID.randomUUID()));
  }

  private JsonNode bootstrap(String token, String name) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/tenants/bootstrap")
                    .header("Origin", APP_ORIGIN)
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + name + "\"}"))
            .andExpect(status().isCreated())
            .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  @Test
  void preflightBootstrapVendorJourneyIsolationAndSuspensionCompose() throws Exception {
    // 1. Browser preflight for a write: answered without any token (preflights carry no
    // credentials), exact origin echoed, auth/tenant headers allowed, credentials never granted.
    mvc.perform(
            options("/api/v1/vendors")
                .header("Origin", APP_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header(
                    "Access-Control-Request-Headers", "authorization, content-type, x-tenant-id"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
        .andExpect(
            header()
                .string(
                    "Access-Control-Allow-Headers",
                    Matchers.containsStringIgnoringCase("authorization")))
        .andExpect(
            header()
                .string(
                    "Access-Control-Allow-Headers",
                    Matchers.containsStringIgnoringCase("x-tenant-id")))
        .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));

    // 2. The same actual request without a token is still rejected by authentication; the
    // allowlisted origin may read the error body, which grants no bypass.
    mvc.perform(get("/api/v1/vendors").header("Origin", APP_ORIGIN))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

    // 3. Disallowed origin: preflight refused with no CORS headers at all.
    mvc.perform(
            options("/api/v1/vendors")
                .header("Origin", EVIL_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization"))
        .andExpect(status().isForbidden())
        .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

    // 4. Bootstrap handoff straight into a representative vendor write + read, all from the
    // allowlisted browser origin with the synthetic Clerk token and tenant selection header.
    String subjectA = "user_m340_a_" + UUID.randomUUID();
    String tokenA = token(subjectA);
    String tenantA = bootstrap(tokenA, "M340 Workspace A").path("tenantId").asText();

    MvcResult created =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Origin", APP_ORIGIN)
                    .header("Authorization", "Bearer " + tokenA)
                    .header("X-Tenant-Id", tenantA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\"Acme\",\"code\":\"VND-M340-A\",\"tieringComplete\":false}"))
            .andExpect(status().isOk())
            .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
            .andReturn();
    String vendorA = json.readTree(created.getResponse().getContentAsString()).path("id").asText();

    mvc.perform(
            get("/api/v1/vendors/" + vendorA)
                .header("Origin", APP_ORIGIN)
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Acme"));

    // 5. A valid token from a disallowed origin still authenticates (CORS is not access
    // control) but receives no read permission header for the browser to honour.
    mvc.perform(
            get("/api/v1/vendors/" + vendorA)
                .header("Origin", EVIL_ORIGIN)
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

    // 6. Cross-tenant isolation on the data path: B bootstraps its own workspace, cannot see
    // A's vendor in its list, gets safe 404 on read and write by id, and cannot select A's
    // tenant by header.
    String subjectB = "user_m340_b_" + UUID.randomUUID();
    String tokenB = token(subjectB);
    String tenantB = bootstrap(tokenB, "M340 Workspace B").path("tenantId").asText();

    mvc.perform(
            get("/api/v1/vendors")
                .header("Origin", APP_ORIGIN)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isOk())
        .andExpect(content().string(Matchers.not(Matchers.containsString(vendorA))));
    mvc.perform(
            get("/api/v1/vendors/" + vendorA)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());
    mvc.perform(
            put("/api/v1/vendors/" + vendorA)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"Hijacked\",\"code\":\"VND-M340-A\",\"criticality\":\"Tier 1\","
                        + "\"tieringComplete\":true}"))
        .andExpect(status().isNotFound());
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));

    // A's vendor is untouched by B's write attempt.
    mvc.perform(
            get("/api/v1/vendors/" + vendorA)
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Acme"));

    // 7. Health probes stay public in the same context, with CORS echo for the app origin.
    mvc.perform(get("/api/v1/health/live").header("Origin", APP_ORIGIN))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
        .andExpect(jsonPath("$.status").value("UP"));
    mvc.perform(get("/api/v1/health/ready").header("Origin", APP_ORIGIN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"))
        .andExpect(jsonPath("$.components.database").value("UP"))
        .andExpect(jsonPath("$.components.auth").value("UP"))
        .andExpect(jsonPath("$.components.storage").value("DISABLED"));

    // 8. Suspended membership denies the data path itself, not just session selection, even
    // with a valid token from the allowlisted origin. Health remains public throughout.
    admin.update(
        "UPDATE public.memberships SET status = 'suspended' WHERE tenant_id = ?::uuid", tenantA);
    mvc.perform(
            get("/api/v1/vendors")
                .header("Origin", APP_ORIGIN)
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isForbidden())
        .andExpect(header().string("Access-Control-Allow-Origin", APP_ORIGIN))
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));
    mvc.perform(get("/api/v1/health/live")).andExpect(status().isOk());
  }

  @Test
  void syntheticTokenFailuresAreRejectedThroughTheHttpChain() throws Exception {
    String subject = "user_m340_tok_" + UUID.randomUUID();

    // Sanity: the fixture key/JWKS pair authenticates through the real chain.
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());

    String expired =
        TestTokens.mint(
            TestClerkConfig.key(),
            Instant.now().minusSeconds(180),
            60,
            Map.of("sub", subject, "sid", "sess_expired"));
    String wrongIssuer =
        TestTokens.mint(
            TestClerkConfig.key(),
            Instant.now(),
            60,
            Map.of(
                "sub", subject,
                "sid", "sess_issuer",
                "iss", "https://clerk.evil.example.org"));
    String unlistedAzp =
        TestTokens.mint(
            TestClerkConfig.key(),
            Instant.now(),
            60,
            Map.of(
                "sub", subject,
                "sid", "sess_azp",
                "azp", "https://evil.example.org"));
    RSAKey unknownKey = TestTokens.generateKey("unknown-key-1");
    String unknownKid =
        TestTokens.mint(unknownKey, Instant.now(), 60, Map.of("sub", subject, "sid", "sess_kid"));
    String valid = token(subject);
    int signatureStart = valid.lastIndexOf('.') + 1;
    char first = valid.charAt(signatureStart);
    String tampered =
        valid.substring(0, signatureStart)
            + (first == 'A' ? 'B' : 'A')
            + valid.substring(signatureStart + 1);
    assertFalse(valid.equals(tampered));

    for (String bad :
        new String[] {
          expired,
          wrongIssuer,
          unlistedAzp,
          unknownKid,
          tampered,
          TestTokens.mintHs256(Instant.now())
        }) {
      mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + bad))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }
  }

  @Test
  void openApiUiIsGoneAndSecurityHeadersCoverEveryResponseKind() throws Exception {
    // M3.49 F-01: springdoc was removed (unused, but it served the full API schema
    // unauthenticated). Both paths must now be plain 404s with no token involved.
    mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isNotFound());
    mvc.perform(get("/swagger-ui.html")).andExpect(status().isNotFound());
    mvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());

    // M3.49 F-03: headers on a public probe, a CORS preflight (answered before auth) and an
    // authentication failure alike.
    mvc.perform(get("/api/v1/health/live"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("X-Frame-Options", "DENY"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"))
        .andExpect(header().exists("Permissions-Policy"))
        .andExpect(header().exists("Content-Security-Policy"))
        .andExpect(header().doesNotExist("Strict-Transport-Security"));
    mvc.perform(
            options("/api/v1/vendors")
                .header("Origin", APP_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header(
                    "Access-Control-Request-Headers", "authorization, content-type, x-tenant-id"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("X-Frame-Options", "DENY"));
    mvc.perform(get("/api/v1/session"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"));

    // HSTS appears only when the request arrived over HTTPS (platform proxy header here).
    mvc.perform(get("/api/v1/health/live").header("X-Forwarded-Proto", "https"))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Strict-Transport-Security", "max-age=31536000; includeSubDomains"));
  }
}
