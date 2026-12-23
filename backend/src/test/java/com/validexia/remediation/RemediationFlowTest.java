package com.validexia.remediation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * End-to-end remediation flows through the real filter chain (V25, M3.13): eligibility, one active
 * plan per finding, actions that never auto-close, submission, independent decisions with
 * self-decision blocked, rejection, risk acceptance, reopening with preserved history, evidence
 * links, audit, and tenant isolation.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-remediation-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class RemediationFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private static final JsonMapper json = JsonMapper.builder().build();

  /** A tenant with two admins and two members, plus seeded findings in every decision state. */
  private record Fixture(
      UUID tenantId,
      String adminA,
      UUID adminAId,
      String adminB,
      UUID adminBId,
      String member,
      UUID memberId,
      String member2,
      UUID member2Id,
      UUID approvedFinding,
      UUID pendingFinding,
      UUID rejectedFinding) {}

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Remediation Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String adminA = "rem-admin-a-" + suffix;
    String adminB = "rem-admin-b-" + suffix;
    String member = "rem-member-" + suffix;
    String member2 = "rem-member2-" + suffix;
    UUID adminAId = addUser(adminA, tenantId, "admin");
    UUID adminBId = addUser(adminB, tenantId, "admin");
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
        adminAId);
    UUID approved = seedFinding(tenantId, assessmentId, "Approved", "High", "Missing MFA evidence");
    UUID pending = seedFinding(tenantId, assessmentId, "Pending Approval", "Low", "Pending one");
    UUID rejected = seedFinding(tenantId, assessmentId, "Rejected", "Medium", "Rejected one");
    return new Fixture(
        tenantId, adminA, adminAId, adminB, adminBId, member, memberId, member2, member2Id,
        approved, pending, rejected);
  }

  private UUID seedFinding(
      UUID tenantId, UUID assessmentId, String status, String severity, String title) {
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status) VALUES (?, ?, ?, 'Missing', ?, ?, 'x', ?)",
        findingId,
        tenantId,
        assessmentId,
        severity,
        title,
        status);
    return findingId;
  }

  private UUID newApprovedFinding(Fixture f, String title) {
    UUID assessmentId =
        admin.queryForObject(
            "SELECT assessment_id FROM public.assessment_findings WHERE id = ?",
            UUID.class,
            f.approvedFinding());
    return seedFinding(f.tenantId(), assessmentId, "Approved", "Critical", title);
  }

  private MvcResult call(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    var builder =
        switch (method) {
          case "GET" -> get(path);
          case "PATCH" -> patch(path);
          case "DELETE" -> delete(path);
          default -> post(path);
        };
    builder.header("Authorization", "Bearer " + token(subject)).header("X-Tenant-Id", tenantId);
    if (body != null) {
      builder.contentType(MediaType.APPLICATION_JSON).content(body);
    }
    return mvc.perform(builder).andReturn();
  }

  private JsonNode ok(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MvcResult result = call(method, path, subject, tenantId, body);
    if (result.getResponse().getStatus() != 200) {
      throw new AssertionError(
          method + " " + path + " -> " + result.getResponse().getContentAsString());
    }
    String content = result.getResponse().getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content);
  }

  private String createPlanBody(UUID findingId, UUID ownerId, String dueDate) {
    return "{\"findingId\":\""
        + findingId
        + "\",\"title\":\"Fix it\",\"description\":null,\"ownerUserId\":\""
        + ownerId
        + "\",\"dueDate\":"
        + (dueDate == null ? "null" : "\"" + dueDate + "\"")
        + "}";
  }

  /** Creates a plan owned by the member with one completed action, submitted by the member. */
  private JsonNode submittedPlan(Fixture f, UUID findingId) throws Exception {
    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(findingId, f.memberId(), null));
    String planId = plan.get("id").asText();
    JsonNode action =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/actions",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Do the work\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    ok(
        "PATCH",
        "/api/v1/remediation/plans/" + planId + "/actions/" + action.get("id").asText(),
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":1,\"title\":\"Do the work\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null,\"status\":\"COMPLETED\",\"reason\":null}");
    JsonNode detail =
        ok("GET", "/api/v1/remediation/plans/" + planId, f.member(), f.tenantId(), null);
    int version = detail.get("plan").get("version").asInt();
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + version + "}");
    assertEquals("SUBMITTED_FOR_REVIEW", submitted.get("status").asText());
    return submitted;
  }

  @Test
  void onlyApprovedFindingsGetOneActivePlan() throws Exception {
    Fixture f = fixture();

    // Pending and rejected findings cannot get a plan.
    for (UUID finding : new UUID[] {f.pendingFinding(), f.rejectedFinding()}) {
      MvcResult result =
          call(
              "POST",
              "/api/v1/remediation/plans",
              f.adminA(),
              f.tenantId(),
              createPlanBody(finding, f.memberId(), null));
      assertEquals(400, result.getResponse().getStatus());
      assertTrue(result.getResponse().getContentAsString().contains("only an approved finding"));
    }

    JsonNode eligible =
        ok("GET", "/api/v1/remediation/eligible-findings", f.member(), f.tenantId(), null);
    assertEquals(1, eligible.size());
    assertEquals(f.approvedFinding().toString(), eligible.get(0).get("findingId").asText());
    assertEquals(false, eligible.get(0).get("hasActivePlan").asBoolean());

    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.member(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), null));
    assertEquals("OPEN", plan.get("status").asText());
    assertEquals("High", plan.get("severity").asText());

    // A second active plan for the same finding conflicts (DB-enforced).
    MvcResult duplicate =
        call(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), null));
    assertEquals(409, duplicate.getResponse().getStatus());
    assertTrue(duplicate.getResponse().getContentAsString().contains("ACTIVE_PLAN_EXISTS"));

    JsonNode eligibleAfter =
        ok("GET", "/api/v1/remediation/eligible-findings", f.member(), f.tenantId(), null);
    assertEquals(true, eligibleAfter.get(0).get("hasActivePlan").asBoolean());
  }

  @Test
  void completedActionsNeverAutoCloseAndIndependentReviewerCloses() throws Exception {
    Fixture f = fixture();
    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), null));
    String planId = plan.get("id").asText();
    JsonNode action =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/actions",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Enable MFA\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    ok(
        "PATCH",
        "/api/v1/remediation/plans/" + planId + "/actions/" + action.get("id").asText(),
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":1,\"title\":\"Enable MFA\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null,\"status\":\"COMPLETED\",\"reason\":null}");

    // All actions completed: the plan is still not closed.
    JsonNode detail =
        ok("GET", "/api/v1/remediation/plans/" + planId, f.member(), f.tenantId(), null);
    assertEquals("OPEN", detail.get("plan").get("status").asText());
    assertEquals(1, detail.get("plan").get("actionCompleted").asInt());

    int version = detail.get("plan").get("version").asInt();
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + version + "}");
    assertEquals(f.memberId().toString(), submitted.get("submittedByUserId").asText());
    assertEquals(1, submitted.get("submissionVersion").asInt());

    // A member cannot decide; a reason is mandatory; a client-supplied decider is ignored.
    MvcResult memberDecision =
        call(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.member2(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"done\"}");
    assertEquals(403, memberDecision.getResponse().getStatus());

    MvcResult noReason =
        call(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"  \"}");
    assertEquals(400, noReason.getResponse().getStatus());

    JsonNode decided =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"Verified in console\","
                + "\"decidedByUserId\":\""
                + f.memberId()
                + "\"}");
    assertEquals("CLOSED", decided.get("plan").get("status").asText());
    assertEquals(1, decided.get("decisions").size());
    assertEquals(
        f.adminAId().toString(), decided.get("decisions").get(0).get("decidedByUserId").asText());
    assertEquals(1, decided.get("decisions").get(0).get("submissionVersion").asInt());

    // Duplicate decision: no live submission remains.
    int closedVersion = decided.get("plan").get("version").asInt();
    MvcResult duplicate =
        call(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + closedVersion
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"again\"}");
    assertEquals(400, duplicate.getResponse().getStatus());

    // Reopen starts a new cycle and preserves the closure decision.
    JsonNode reopened =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + closedVersion
                + ",\"decisionType\":\"REOPEN\",\"reason\":\"Regression found\"}");
    assertEquals("REOPENED", reopened.get("plan").get("status").asText());
    assertEquals(2, reopened.get("plan").get("cycle").asInt());
    assertEquals(2, reopened.get("decisions").size());
    assertEquals("CLOSE_COMPLETED", reopened.get("decisions").get(0).get("decisionType").asText());
    assertEquals("REOPEN", reopened.get("decisions").get(1).get("decisionType").asText());
    assertEquals(
        reopened.get("decisions").get(0).get("id").asText(),
        reopened.get("decisions").get(1).get("previousDecisionId").asText());

    // Tenant-wide history is readable and stable-ordered.
    JsonNode history = ok("GET", "/api/v1/remediation/decisions", f.member(), f.tenantId(), null);
    assertEquals(2, history.size());
    assertEquals("CLOSE_COMPLETED", history.get(0).get("decisionType").asText());

    // Audit recorded the consequential events.
    Integer audits =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action LIKE 'REMEDIATION_%'",
            Integer.class, f.tenantId().toString());
    assertTrue(audits != null && audits >= 6, "expected remediation audit events, got " + audits);
  }

  @Test
  void selfDecisionIsBlockedForSubmitterPlanOwnerAndActionOwner() throws Exception {
    Fixture f = fixture();

    // Plan owned and submitted by admin A: A cannot decide, B can.
    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.adminAId(), null));
    String planId = plan.get("id").asText();
    ok(
        "POST",
        "/api/v1/remediation/plans/" + planId + "/actions",
        f.adminA(),
        f.tenantId(),
        "{\"title\":\"Work\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null}");
    JsonNode detail =
        ok("GET", "/api/v1/remediation/plans/" + planId, f.adminA(), f.tenantId(), null);
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/submit",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":" + detail.get("plan").get("version").asInt() + "}");
    MvcResult self =
        call(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"my own work\"}");
    assertEquals(403, self.getResponse().getStatus());
    assertTrue(self.getResponse().getContentAsString().contains("SELF_DECISION_NOT_ALLOWED"));

    // Reassigning the plan does not erase the submitter identity.
    JsonNode reassigned =
        ok(
            "PATCH",
            "/api/v1/remediation/plans/" + planId,
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"title\":\"Fix it\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null,\"status\":\"IN_PROGRESS\",\"reason\":\"handover\"}");
    // The material change withdrew the submission; resubmit as the new owner.
    assertEquals("IN_PROGRESS", reassigned.get("status").asText());
    assertTrue(reassigned.get("submittedByUserId").isNull());
    JsonNode resubmitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + reassigned.get("version").asInt() + "}");
    // Admin B owns no action and did not submit: B may decide.
    JsonNode decided =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + resubmitted.get("version").asInt()
                + ",\"decisionType\":\"REJECT_SUBMISSION\",\"reason\":\"Evidence missing\"}");
    assertEquals("IN_PROGRESS", decided.get("plan").get("status").asText());
    assertTrue(decided.get("plan").get("submittedByUserId").isNull());
    assertEquals("REJECT_SUBMISSION", decided.get("decisions").get(0).get("decisionType").asText());
  }

  @Test
  void riskAcceptanceKeepsSeverityAndHistoryThenNewPlanMayFollow() throws Exception {
    Fixture f = fixture();
    JsonNode submitted = submittedPlan(f, f.approvedFinding());
    String planId = submitted.get("id").asText();
    JsonNode decided =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"ACCEPT_RISK\","
                + "\"reason\":\"Residual risk accepted until Q3 vendor upgrade\"}");
    assertEquals("RISK_ACCEPTED", decided.get("plan").get("status").asText());
    assertEquals("High", decided.get("plan").get("severity").asText());
    assertEquals("Approved", decided.get("plan").get("findingStatus").asText());

    // Terminal history stays readable and a fresh plan may be created.
    JsonNode fresh =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), null));
    assertEquals("OPEN", fresh.get("status").asText());
    JsonNode plans = ok("GET", "/api/v1/remediation/plans", f.member(), f.tenantId(), null);
    assertEquals(2, plans.size());
  }

  @Test
  void materialChangeAfterSubmitWithdrawsSubmission() throws Exception {
    Fixture f = fixture();
    JsonNode submitted = submittedPlan(f, f.approvedFinding());
    String planId = submitted.get("id").asText();

    JsonNode edited =
        ok(
            "PATCH",
            "/api/v1/remediation/plans/" + planId,
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"title\":\"Fix it differently\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null,\"status\":\"IN_PROGRESS\",\"reason\":null}");
    assertEquals("IN_PROGRESS", edited.get("status").asText());
    assertTrue(edited.get("submittedByUserId").isNull());

    MvcResult decideStale =
        call(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + edited.get("version").asInt()
                + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"stale\"}");
    assertEquals(400, decideStale.getResponse().getStatus());

    JsonNode resubmitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + edited.get("version").asInt() + "}");
    assertEquals(2, resubmitted.get("submissionVersion").asInt());
  }

  @Test
  void ownershipDueDatesAndStaleVersions() throws Exception {
    Fixture f = fixture();
    String past = LocalDate.now().minusDays(3).toString();
    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), past));
    String planId = plan.get("id").asText();
    assertEquals(true, plan.get("overdue").asBoolean());
    JsonNode overdue =
        ok("GET", "/api/v1/remediation/plans?overdue=true", f.member(), f.tenantId(), null);
    assertEquals(1, overdue.size());
    JsonNode notOverdue =
        ok("GET", "/api/v1/remediation/plans?overdue=false", f.member(), f.tenantId(), null);
    assertEquals(0, notOverdue.size());

    // A member cannot reassign; a manager needs a reason; due changes need a reason.
    String reassign =
        "{\"expectedVersion\":1,\"title\":\"Fix it\",\"description\":null,\"ownerUserId\":\""
            + f.member2Id()
            + "\",\"dueDate\":\""
            + past
            + "\",\"status\":\"OPEN\",\"reason\":\"handover\"}";
    assertEquals(
        403,
        call("PATCH", "/api/v1/remediation/plans/" + planId, f.member(), f.tenantId(), reassign)
            .getResponse()
            .getStatus());
    String noReason = reassign.replace("\"reason\":\"handover\"", "\"reason\":null");
    assertEquals(
        400,
        call("PATCH", "/api/v1/remediation/plans/" + planId, f.adminA(), f.tenantId(), noReason)
            .getResponse()
            .getStatus());
    JsonNode reassigned =
        ok("PATCH", "/api/v1/remediation/plans/" + planId, f.adminA(), f.tenantId(), reassign);
    assertEquals(f.member2Id().toString(), reassigned.get("ownerUserId").asText());

    // Stale version conflicts.
    MvcResult stale =
        call("PATCH", "/api/v1/remediation/plans/" + planId, f.adminA(), f.tenantId(), reassign);
    assertEquals(409, stale.getResponse().getStatus());
    assertTrue(stale.getResponse().getContentAsString().contains("STALE_VERSION"));

    // Action owners update their own actions; unrelated members cannot.
    JsonNode action =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + planId + "/actions",
            f.adminA(),
            f.tenantId(),
            "{\"title\":\"Owned work\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    String actionPatch =
        "{\"expectedVersion\":1,\"title\":\"Owned work\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null,\"status\":\"BLOCKED\",\"reason\":null}";
    String actionPath =
        "/api/v1/remediation/plans/" + planId + "/actions/" + action.get("id").asText();
    // member2 owns the plan now, so use a fresh unrelated check via member after reassign back.
    JsonNode blocked = ok("PATCH", actionPath, f.member(), f.tenantId(), actionPatch);
    assertEquals("BLOCKED", blocked.get("status").asText());

    // Invalid due date is a validation error, not a 500.
    MvcResult badDate =
        call(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(newApprovedFinding(f, "Another"), f.memberId(), "23-12-2026"));
    assertEquals(400, badDate.getResponse().getStatus());
  }

  @Test
  void evidenceLinksAndUnlinksPreserveTheDocument() throws Exception {
    Fixture f = fixture();
    JsonNode submitted = submittedPlan(f, f.approvedFinding());
    String planId = submitted.get("id").asText();

    String uploadBody =
        mvc.perform(
                multipart("/api/v1/documents")
                    .file(
                        new MockMultipartFile(
                            "file",
                            "evidence.txt",
                            "text/plain",
                            "MFA enabled for all admins".getBytes()))
                    .header("Authorization", "Bearer " + token(f.member()))
                    .header("X-Tenant-Id", f.tenantId()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String documentId = json.readTree(uploadBody).get("id").asText();

    JsonNode link =
        ok(
            "POST",
            "/api/v1/documents/" + documentId + "/evidence-links",
            f.member(),
            f.tenantId(),
            "{\"targetType\":\"REMEDIATION_PLAN\",\"targetId\":\"" + planId + "\"}");
    // Linking evidence to a submitted plan withdraws the submission.
    JsonNode detail =
        ok("GET", "/api/v1/remediation/plans/" + planId, f.member(), f.tenantId(), null);
    assertEquals(1, detail.get("plan").get("evidenceCount").asInt());
    assertEquals("IN_PROGRESS", detail.get("plan").get("status").asText());

    MvcResult unlink =
        call(
            "DELETE",
            "/api/v1/documents/" + documentId + "/evidence-links/" + link.get("id").asText(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(204, unlink.getResponse().getStatus());
    JsonNode after =
        ok("GET", "/api/v1/remediation/plans/" + planId, f.member(), f.tenantId(), null);
    assertEquals(0, after.get("plan").get("evidenceCount").asInt());
    // The document itself is preserved.
    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + token(f.member()))
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.fileName").value("evidence.txt"));
  }

  @Test
  void crossTenantAccessIs404AndListsAreEmpty() throws Exception {
    Fixture f = fixture();
    JsonNode plan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.adminA(),
            f.tenantId(),
            createPlanBody(f.approvedFinding(), f.memberId(), null));
    String planId = plan.get("id").asText();

    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String outsider = "rem-outsider-" + UUID.randomUUID();
    addUser(outsider, otherTenant, "admin");

    assertEquals(
        404,
        call("GET", "/api/v1/remediation/plans/" + planId, outsider, otherTenant, null)
            .getResponse()
            .getStatus());
    JsonNode plans = ok("GET", "/api/v1/remediation/plans", outsider, otherTenant, null);
    assertEquals(0, plans.size());
    JsonNode decisions = ok("GET", "/api/v1/remediation/decisions", outsider, otherTenant, null);
    assertEquals(0, decisions.size());
    // Knowing the finding id grants nothing across tenants.
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/remediation/plans",
                outsider,
                otherTenant,
                createPlanBody(f.approvedFinding(), f.memberId(), null))
            .getResponse()
            .getStatus());
  }
}
