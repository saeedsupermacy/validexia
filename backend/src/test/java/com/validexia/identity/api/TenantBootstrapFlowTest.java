package com.validexia.identity.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.identity.application.SessionService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.security.RequestContext;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

/**
 * Tenant bootstrap (M3.39): a signed-in user with no membership creates their one workspace tenant
 * + owner membership atomically and audit-logged; retries and concurrent calls replay the same
 * tenant; the X-Tenant-Id header remains a selection the server re-verifies, never a grant.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class TenantBootstrapFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository repository;
  @Autowired SessionService sessions;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(),
        Instant.now(),
        60,
        Map.of("sub", subject, "sid", "sess_" + UUID.randomUUID()));
  }

  private String bootstrap(String token, String json) throws Exception {
    return mvc.perform(
            post("/api/v1/tenants/bootstrap")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void bootstrapCreatesOwnerMembershipAuditAndSessionHandoff() throws Exception {
    String subject = "user_boot_" + UUID.randomUUID();
    String token = token(subject);

    // GET /session never auto-creates: no memberships before the explicit POST.
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships").isEmpty());

    String body = bootstrap(token, "{\"name\":\"  Acme Risk Ltd  \"}");
    String tenantId = com.jayway.jsonpath.JsonPath.read(body, "$.tenantId").toString();
    mvc.perform(
            post("/api/v1/tenants/bootstrap")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Different Name\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenantId").value(tenantId))
        .andExpect(jsonPath("$.tenantName").value("Acme Risk Ltd"))
        .andExpect(jsonPath("$.role").value("owner"))
        .andExpect(jsonPath("$.created").value(false));

    // Exactly one tenant + one owner membership + one audit event, however many retries.
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.tenants t JOIN public.users u"
                + " ON u.id = t.bootstrap_owner_user_id WHERE u.external_subject = ?",
            Integer.class,
            subject));
    assertEquals(
        "owner:active",
        admin.queryForObject(
            "SELECT m.role || ':' || m.status FROM public.memberships m"
                + " JOIN public.users u ON u.id = m.user_id WHERE u.external_subject = ?",
            String.class,
            subject));
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events"
                + " WHERE tenant_key = ? AND action = 'TENANT_BOOTSTRAPPED'",
            Integer.class,
            tenantId));

    // Session handoff: listed as own membership, selectable, header accepted.
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships[0].tenantId").value(tenantId))
        .andExpect(jsonPath("$.memberships[0].status").value("active"));
    mvc.perform(
            post("/api/v1/session/active-tenant")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + tenantId + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("owner"));
    mvc.perform(
            get("/api/v1/session")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeTenantId").value(tenantId));
  }

  @Test
  void bootstrapReturns201OnFirstCreate() throws Exception {
    String token = token("user_boot_" + UUID.randomUUID());
    mvc.perform(
            post("/api/v1/tenants/bootstrap")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"First Workspace\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.created").value(true))
        .andExpect(jsonPath("$.status").value("active"));
  }

  @Test
  void concurrentBootstrapCreatesExactlyOneTenant() throws Exception {
    String subject = "user_boot_" + UUID.randomUUID();
    UUID userId = repository.provisionUser(subject, null, null);
    RequestContext.Context context =
        new RequestContext.Context(
            subject, userId, "sess_concurrent", Instant.now().plusSeconds(60), null, null);
    Callable<SessionService.Bootstrap> call = () -> sessions.bootstrapTenant(context, "Race Co");
    List<Future<SessionService.Bootstrap>> futures = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int i = 0; i < 8; i++) {
        futures.add(pool.submit(call));
      }
      List<SessionService.Bootstrap> results = new ArrayList<>();
      for (Future<SessionService.Bootstrap> future : futures) {
        results.add(future.get());
      }
      assertEquals(1, results.stream().map(SessionService.Bootstrap::tenantId).distinct().count());
      assertEquals(1, results.stream().filter(SessionService.Bootstrap::created).count());
    }
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.tenants WHERE bootstrap_owner_user_id = ?",
            Integer.class,
            userId));
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE action = 'TENANT_BOOTSTRAPPED'"
                + " AND actor_id = ?",
            Integer.class,
            userId.toString()));
  }

  @Test
  void validationAndUnauthenticatedAreRejected() throws Exception {
    String token = token("user_boot_" + UUID.randomUUID());
    for (String json :
        List.of(
            "{}",
            "{\"name\":\"\"}",
            "{\"name\":\"   \"}",
            "{\"name\":\"" + "x".repeat(81) + "\"}",
            "{\"name\":\"bad\\u0007name\"}")) {
      mvc.perform(
              post("/api/v1/tenants/bootstrap")
                  .header("Authorization", "Bearer " + token)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }
    mvc.perform(
            post("/api/v1/tenants/bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"No Token Co\"}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void foreignAndSuspendedTenantHeadersStayDeniedAndListIsOwnOnly() throws Exception {
    // User A bootstraps; user B must not reach A's tenant by header or selection,
    // and B's session lists only B's memberships.
    String subjectA = "user_boot_" + UUID.randomUUID();
    String tokenA = token(subjectA);
    String bodyA = bootstrap(tokenA, "{\"name\":\"A Workspace\"}");
    String tenantA = com.jayway.jsonpath.JsonPath.read(bodyA, "$.tenantId").toString();

    String subjectB = "user_boot_" + UUID.randomUUID();
    String tokenB = token(subjectB);
    mvc.perform(
            get("/api/v1/session")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));
    mvc.perform(
            post("/api/v1/session/active-tenant")
                .header("Authorization", "Bearer " + tokenB)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + tenantA + "\"}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + tokenB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships").isEmpty());

    // Suspend A's membership: header and selection are denied even for the owner.
    admin.update(
        "UPDATE public.memberships SET status = 'suspended' WHERE tenant_id = ?::uuid", tenantA);
    mvc.perform(
            get("/api/v1/session")
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));
    mvc.perform(
            post("/api/v1/session/active-tenant")
                .header("Authorization", "Bearer " + tokenA)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + tenantA + "\"}"))
        .andExpect(status().isForbidden());
    // The suspended membership is still listed honestly in the session.
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + tokenA))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships[0].status").value("suspended"));
  }
}
