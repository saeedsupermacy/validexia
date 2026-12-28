package com.validexia.riskacceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.audit.AuditService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.riskacceptance.application.RiskAcceptanceService;
import com.validexia.riskacceptance.infrastructure.RiskAcceptanceRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Risk acceptance lifecycle (M3.44): bounded expiry, independent manager decision, renewal by
 * supersession, revoke with reason, expired approvals surfacing as requiring a decision, and no
 * change to the target plan/event. Synthetic tokens only.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class RiskAcceptanceFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired RiskAcceptanceService service;
  @Autowired RiskAcceptanceRepository repository;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactionManager;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private record Fixture(
      UUID tenantId,
      String owner,
      UUID ownerId,
      String admin,
      UUID adminId,
      String member,
      UUID memberId,
      String member2,
      UUID member2Id,
      UUID planId,
      UUID eventId) {}

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 120, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private UUID addUser(String subject, UUID tenantId, String role) throws Exception {
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return userId;
  }

  private Fixture fixture() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Acceptance Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "ra-owner-" + suffix;
    String adminUser = "ra-admin-" + suffix;
    String member = "ra-member-" + suffix;
    String member2 = "ra-member2-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    UUID adminId = addUser(adminUser, tenantId, "admin");
    UUID memberId = addUser(member, tenantId, "member");
    UUID member2Id = addUser(member2, tenantId, "member");

    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Vendor', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Approved', ?)",
        assessmentId,
        tenantId,
        vendorId,
        ownerId);
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status)"
            + " VALUES (?, ?, ?, 'Missing', 'High', 'Missing MFA', 'x', 'Approved')",
        findingId,
        tenantId,
        assessmentId);
    UUID planId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.remediation_plans (id, tenant_id, finding_id, title, status,"
            + " owner_user_id, created_by_user_id) VALUES (?, ?, ?, 'Fix MFA', 'IN_PROGRESS', ?, ?)",
        planId,
        tenantId,
        findingId,
        memberId,
        ownerId);
    UUID eventId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.risk_events (id, tenant_id, title, event_type, severity, status,"
            + " source_type, target_type, vendor_id, owner_user_id, reporter_user_id)"
            + " VALUES (?, ?, 'Vendor outage', 'OTHER', 'HIGH', 'IN_REVIEW',"
            + " 'MANUAL_OBSERVATION', 'VENDOR', ?, ?, ?)",
        eventId,
        tenantId,
        vendorId,
        memberId,
        member2Id);
    return new Fixture(
        tenantId, owner, ownerId, adminUser, adminId, member, memberId, member2, member2Id, planId,
        eventId);
  }

  private MvcResult call(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    var builder = "GET".equals(method) ? get(path) : post(path);
    builder.header("Authorization", "Bearer " + token(subject)).header("X-Tenant-Id", tenantId);
    if (body != null) {
      builder.contentType(MediaType.APPLICATION_JSON).content(body);
    }
    return mvc.perform(builder).andReturn();
  }

  private String requestBody(String targetType, UUID targetId, LocalDate expiresOn) {
    return "{\"targetType\":\""
        + targetType
        + "\",\"targetId\":\""
        + targetId
        + "\",\"rationale\":\"Vendor cannot fix this quarter\""
        + ",\"compensatingControls\":\"Manual review weekly\""
        + ",\"expiresOn\":\""
        + expiresOn
        + "\"}";
  }

  private UUID createOk(Fixture f, String subject, String targetType, UUID targetId)
      throws Exception {
    MvcResult result =
        call(
            "POST",
            "/api/v1/risk-acceptances",
            subject,
            f.tenantId(),
            requestBody(targetType, targetId, LocalDate.now().plusMonths(6)));
    assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).path("id").asText());
  }

  private int auditCount(UUID tenantId, String action) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
        Integer.class,
        tenantId.toString(),
        action);
  }

  @Test
  void planAcceptanceLifecycleRenewalAndRevoke() throws Exception {
    Fixture f = fixture();

    // Bounds and required fields.
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/risk-acceptances",
                f.member2(),
                f.tenantId(),
                requestBody("REMEDIATION_PLAN", f.planId(), LocalDate.now().minusDays(1)))
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/risk-acceptances",
                f.member2(),
                f.tenantId(),
                requestBody("REMEDIATION_PLAN", f.planId(), LocalDate.now().plusMonths(13)))
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/risk-acceptances",
                f.member2(),
                f.tenantId(),
                requestBody("REMEDIATION_PLAN", UUID.randomUUID(), LocalDate.now().plusMonths(6)))
            .getResponse()
            .getStatus());

    UUID acceptanceId = createOk(f, f.member2(), "REMEDIATION_PLAN", f.planId());
    // One pending per target.
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/risk-acceptances",
                f.member(),
                f.tenantId(),
                requestBody("REMEDIATION_PLAN", f.planId(), LocalDate.now().plusMonths(6)))
            .getResponse()
            .getStatus());
    // Ordinary member cannot decide; plan owner (member) cannot either.
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + acceptanceId + "/approve",
                f.member(),
                f.tenantId(),
                "{\"reason\":\"ok\"}")
            .getResponse()
            .getStatus());
    // Independent admin approves; plan itself is untouched.
    MvcResult approved =
        call(
            "POST",
            "/api/v1/risk-acceptances/" + acceptanceId + "/approve",
            f.admin(),
            f.tenantId(),
            "{\"reason\":\"controls are adequate\"}");
    assertEquals(200, approved.getResponse().getStatus());
    JsonNode approvedNode = json.readTree(approved.getResponse().getContentAsString());
    assertEquals("ACTIVE", approvedNode.path("effectiveStatus").asText());
    assertEquals("IN_PROGRESS", approvedNode.path("targetStatus").asText());
    assertEquals(
        "IN_PROGRESS",
        admin.queryForObject(
            "SELECT status FROM public.remediation_plans WHERE id = ?", String.class, f.planId()));
    // Deciding again conflicts.
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + acceptanceId + "/approve",
                f.owner(),
                f.tenantId(),
                "{\"reason\":\"again\"}")
            .getResponse()
            .getStatus());
    // A fresh request while ACTIVE must name the record it renews.
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/risk-acceptances",
                f.member2(),
                f.tenantId(),
                requestBody("REMEDIATION_PLAN", f.planId(), LocalDate.now().plusMonths(6)))
            .getResponse()
            .getStatus());
    String renewalBody =
        requestBody("REMEDIATION_PLAN", f.planId(), LocalDate.now().plusMonths(9))
            .replace("}", ",\"supersedesId\":\"" + acceptanceId + "\"}");
    MvcResult renewal =
        call("POST", "/api/v1/risk-acceptances", f.member2(), f.tenantId(), renewalBody);
    assertEquals(201, renewal.getResponse().getStatus());
    UUID renewalId =
        UUID.fromString(
            json.readTree(renewal.getResponse().getContentAsString()).path("id").asText());
    assertEquals(
        200,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + renewalId + "/approve",
                f.owner(),
                f.tenantId(),
                "{\"reason\":\"renewed\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        "SUPERSEDED",
        admin.queryForObject(
            "SELECT status FROM public.risk_acceptances WHERE id = ?", String.class, acceptanceId));
    assertEquals(1, auditCount(f.tenantId(), "RISK_ACCEPTANCE_SUPERSEDED"));
    assertEquals(2, auditCount(f.tenantId(), "RISK_ACCEPTANCE_APPROVED"));
    // Revoke the active renewal with a reason; second revoke conflicts.
    MvcResult revoked =
        call(
            "POST",
            "/api/v1/risk-acceptances/" + renewalId + "/revoke",
            f.admin(),
            f.tenantId(),
            "{\"reason\":\"controls lapsed\"}");
    assertEquals(200, revoked.getResponse().getStatus());
    assertEquals(
        "REVOKED",
        json.readTree(revoked.getResponse().getContentAsString()).path("effectiveStatus").asText());
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + renewalId + "/revoke",
                f.owner(),
                f.tenantId(),
                "{\"reason\":\"again\"}")
            .getResponse()
            .getStatus());
    assertEquals(1, auditCount(f.tenantId(), "RISK_ACCEPTANCE_REVOKED"));
  }

  @Test
  void selfDecisionRejectedAndEventRejectThenApprove() throws Exception {
    Fixture f = fixture();
    // Admin requests for the event; admin cannot decide own request, owner can reject.
    UUID first = createOk(f, f.admin(), "RISK_EVENT", f.eventId());
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + first + "/approve",
                f.admin(),
                f.tenantId(),
                "{\"reason\":\"mine\"}")
            .getResponse()
            .getStatus());
    MvcResult rejected =
        call(
            "POST",
            "/api/v1/risk-acceptances/" + first + "/reject",
            f.owner(),
            f.tenantId(),
            "{\"reason\":\"controls too weak\"}");
    assertEquals(200, rejected.getResponse().getStatus());
    assertEquals(
        "REJECTED",
        json.readTree(rejected.getResponse().getContentAsString())
            .path("effectiveStatus")
            .asText());
    // Event untouched by acceptance decisions.
    assertEquals(
        "IN_REVIEW",
        admin.queryForObject(
            "SELECT status FROM public.risk_events WHERE id = ?", String.class, f.eventId()));
    // Reporter requests; event owner is a member (403 anyway); admin approves.
    UUID second = createOk(f, f.member2(), "RISK_EVENT", f.eventId());
    assertEquals(
        200,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + second + "/approve",
                f.admin(),
                f.tenantId(),
                "{\"reason\":\"accepted with controls\"}")
            .getResponse()
            .getStatus());
    // Foreign tenant sees nothing and cannot decide.
    Fixture foreign = fixture();
    MvcResult foreignList =
        call("GET", "/api/v1/risk-acceptances", foreign.owner(), foreign.tenantId(), null);
    assertEquals(200, foreignList.getResponse().getStatus());
    assertEquals(0, json.readTree(foreignList.getResponse().getContentAsString()).size());
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + second + "/revoke",
                foreign.owner(),
                foreign.tenantId(),
                "{\"reason\":\"foreign\"}")
            .getResponse()
            .getStatus());
  }

  @Test
  void expiredAcceptanceRequiresDecisionAndRenewalSupersedesIt() throws Exception {
    Fixture f = fixture();
    UUID expiredId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.risk_acceptances (id, tenant_id, target_type, remediation_plan_id,"
            + " rationale, compensating_controls, expires_on, status, requested_by_user_id,"
            + " decided_by_user_id, decided_at, decision_reason)"
            + " VALUES (?, ?, 'REMEDIATION_PLAN', ?, 'old', 'old controls', CURRENT_DATE - 1,"
            + " 'APPROVED', ?, ?, now() - interval '6 months', 'was fine')",
        expiredId,
        f.tenantId(),
        f.planId(),
        f.member2Id(),
        f.adminId());
    MvcResult listed =
        call("GET", "/api/v1/risk-acceptances?status=EXPIRED", f.owner(), f.tenantId(), null);
    assertEquals(200, listed.getResponse().getStatus());
    JsonNode rows = json.readTree(listed.getResponse().getContentAsString());
    assertEquals(1, rows.size());
    assertTrue(rows.get(0).path("requiresDecision").asBoolean());
    // Fresh request is allowed (expired is not active) and approval supersedes the expired record.
    UUID renewal = createOk(f, f.member2(), "REMEDIATION_PLAN", f.planId());
    assertEquals(
        200,
        call(
                "POST",
                "/api/v1/risk-acceptances/" + renewal + "/approve",
                f.admin(),
                f.tenantId(),
                "{\"reason\":\"fresh decision\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        "SUPERSEDED",
        admin.queryForObject(
            "SELECT status FROM public.risk_acceptances WHERE id = ?", String.class, expiredId));
  }

  @Test
  void concurrentApprovalsProduceExactlyOneDecision() throws Exception {
    Fixture f = fixture();
    UUID acceptanceId = createOk(f, f.member2(), "REMEDIATION_PLAN", f.planId());
    List<Callable<String>> calls =
        List.of(
            () -> decide(f.tenantId(), f.ownerId(), acceptanceId),
            () -> decide(f.tenantId(), f.adminId(), acceptanceId));
    List<String> outcomes = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<String>> futures = new ArrayList<>();
      for (Callable<String> call : calls) {
        futures.add(pool.submit(call));
      }
      for (Future<String> future : futures) {
        outcomes.add(future.get());
      }
    }
    assertEquals(1, outcomes.stream().filter("decided"::equals).count(), outcomes.toString());
    assertEquals(1, auditCount(f.tenantId(), "RISK_ACCEPTANCE_APPROVED"));
  }

  private String decide(UUID tenantId, UUID userId, UUID acceptanceId) {
    try {
      service.decide(tenantId, userId, acceptanceId, true, "concurrent");
      return "decided";
    } catch (ApiException e) {
      return e.code();
    }
  }

  @Test
  void failedAuditAppendRollsBackTheRequest() throws Exception {
    Fixture f = fixture();
    AuditService failing =
        new AuditService(jdbc, transactionManager) {
          @Override
          public UUID appendForTenant(
              UUID tenantId,
              UUID actorUserId,
              String action,
              String entityType,
              String entityId,
              String detailsJson) {
            throw new IllegalStateException("audit append unavailable (test double)");
          }
        };
    RiskAcceptanceService failingService =
        new RiskAcceptanceService(repository, failing, transactionManager, json);
    assertThrows(
        IllegalStateException.class,
        () ->
            failingService.createRequest(
                f.tenantId(),
                f.member2Id(),
                "REMEDIATION_PLAN",
                f.planId(),
                "rationale",
                "controls",
                LocalDate.now().plusMonths(6),
                null));
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.risk_acceptances WHERE tenant_id = ?",
            Integer.class,
            f.tenantId()));
  }
}
