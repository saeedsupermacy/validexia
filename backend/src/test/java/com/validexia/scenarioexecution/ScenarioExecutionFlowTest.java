package com.validexia.scenarioexecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * End-to-end decision execution flows through the real filter chain (V29, M3.19): only an approved
 * package version can gain an execution plan, authorization is a separate manager act (never the
 * instruction author), execution revalidates approval/target/permissions and runs the existing
 * M3.13/M3.14 workflows exactly once per idempotency key, partial execution and blocked/failed
 * outcomes are recorded honestly, unsupported actions are rejected rather than simulated, package
 * snapshots/decisions are unchanged, and tenants are isolated.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ScenarioExecutionFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private static final JsonMapper json = JsonMapper.builder().build();

  private record Fixture(
      UUID tenantId,
      String owner,
      UUID ownerId,
      String adminA,
      UUID adminAId,
      String adminB,
      UUID adminBId,
      String member,
      UUID memberId,
      String member2,
      UUID member2Id,
      UUID vendorId,
      UUID entityId,
      UUID assessmentId) {}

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

  private MvcResult raw(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MockHttpServletRequestBuilder request =
        switch (method) {
          case "GET" -> get(path);
          case "PATCH" -> patch(path);
          default -> post(path);
        };
    request.header("Authorization", "Bearer " + token(subject)).header("X-Tenant-Id", tenantId);
    if (body != null) {
      request.contentType(MediaType.APPLICATION_JSON).content(body);
    }
    return mvc.perform(request).andReturn();
  }

  private JsonNode ok(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MvcResult result = raw(method, path, subject, tenantId, body);
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    String content = result.getResponse().getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content);
  }

  private JsonNode assertStatus(
      int expected, String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MvcResult result = raw(method, path, subject, tenantId, body);
    assertEquals(
        expected, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    String content = result.getResponse().getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content);
  }

  private Fixture fixture() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Execution Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "se-owner-" + suffix;
    String adminA = "se-admin-a-" + suffix;
    String adminB = "se-admin-b-" + suffix;
    String member = "se-member-" + suffix;
    String member2 = "se-member2-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    UUID adminAId = addUser(adminA, tenantId, "admin");
    UUID adminBId = addUser(adminB, tenantId, "admin");
    UUID memberId = addUser(member, tenantId, "member");
    UUID member2Id = addUser(member2, tenantId, "member");

    UUID vendorId =
        UUID.fromString(
            ok(
                    "POST",
                    "/api/v1/vendors",
                    adminA,
                    tenantId,
                    "{\"name\":\"Vendor A\",\"code\":\"VND-SE-"
                        + suffix.substring(0, 8)
                        + "\",\"criticality\":\"Tier 1\",\"tieringComplete\":false}")
                .get("id")
                .asText());
    UUID entityId =
        UUID.fromString(
            ok(
                    "POST",
                    "/api/v1/fourth-parties",
                    adminA,
                    tenantId,
                    "{\"name\":\"Hyperscale Cloud\",\"partyType\":"
                        + "\"CLOUD_INFRASTRUCTURE_PROVIDER\"}")
                .get("id")
                .asText());
    ok(
        "POST",
        "/api/v1/fourth-parties/" + entityId + "/confirm",
        owner,
        tenantId,
        "{\"verificationNote\":\"entity verified\"}");
    UUID relationshipId =
        UUID.fromString(
            ok(
                    "POST",
                    "/api/v1/fourth-parties/vendor-relationships",
                    adminA,
                    tenantId,
                    "{\"vendorId\":\""
                        + vendorId
                        + "\",\"fourthPartyId\":\""
                        + entityId
                        + "\",\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\","
                        + "\"sourceKind\":\"VENDOR_PROVIDED\"}")
                .get("id")
                .asText());
    ok(
        "POST",
        "/api/v1/fourth-parties/vendor-relationships/" + relationshipId + "/confirm",
        owner,
        tenantId,
        "{\"verificationNote\":\"sub-processor list reviewed\"}");
    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Approved', ?)",
        assessmentId,
        tenantId,
        vendorId,
        adminAId);
    return new Fixture(
        tenantId,
        owner,
        ownerId,
        adminA,
        adminAId,
        adminB,
        adminBId,
        member,
        memberId,
        member2,
        member2Id,
        vendorId,
        entityId,
        assessmentId);
  }

  private UUID seedFinding(Fixture f, String status, String title) {
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status) VALUES (?, ?, ?, 'Missing', 'High', ?, 'x',"
            + " ?)",
        findingId,
        f.tenantId(),
        f.assessmentId(),
        title,
        status);
    return findingId;
  }

  /** Creates a package owned/submitted by the member and approved by adminA. Returns package id. */
  private String approvedPackage(Fixture f) throws Exception {
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Cloud concentration preparation\",\"description\":null,\"scenarios\":["
                + "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
                + f.vendorId()
                + "\"},{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\""
                + f.entityId()
                + "\"}],\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reviewerUserId\":\""
                + f.adminAId()
                + "\"}");
    String packageId = detail.get("decisionPackage").get("id").asText();
    JsonNode pkg = detail.get("decisionPackage");
    detail =
        ok(
            "PATCH",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + pkg.get("version").asInt()
                + ",\"title\":\"Cloud concentration preparation\",\"description\":null,"
                + "\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reviewerUserId\":\""
                + f.adminAId()
                + "\",\"proposedDisposition\":\"PREPARE_REMEDIATION\","
                + "\"summary\":\"Two scenarios share one cloud dependency.\","
                + "\"observations\":\"Shared cloud dependency across scenarios.\","
                + "\"limitationsAcknowledged\":true,"
                + "\"nextSteps\":\"Prepare remediation and monitoring follow-through.\","
                + "\"rationale\":\"Preparation is proportionate to the recorded concentration.\"}");
    pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
    pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + pkg.get("version").asInt()
                + ",\"decisionType\":\"APPROVE_PREPARATION\","
                + "\"reason\":\"Preparation reviewed independently.\"}");
    assertEquals("APPROVED", detail.get("decisionPackage").get("status").asText());
    return packageId;
  }

  /** A package taken to the given lifecycle state; returns its id. */
  private String packageInState(Fixture f, String state) throws Exception {
    if ("APPROVED".equals(state)) {
      return approvedPackage(f);
    }
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages",
            f.member(),
            f.tenantId(),
            "{\"title\":\"State package\",\"description\":null,\"scenarios\":["
                + "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
                + f.vendorId()
                + "\"},{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\""
                + f.entityId()
                + "\"}],\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reviewerUserId\":\""
                + f.adminAId()
                + "\"}");
    String packageId = detail.get("decisionPackage").get("id").asText();
    JsonNode pkg = detail.get("decisionPackage");
    if ("DRAFT".equals(state)) {
      return packageId;
    }
    if ("WITHDRAWN".equals(state)) {
      ok(
          "POST",
          "/api/v1/scenario-decision-packages/" + packageId + "/withdraw",
          f.member(),
          f.tenantId(),
          "{\"expectedVersion\":" + pkg.get("version").asInt() + ",\"reason\":\"no longer\"}");
      return packageId;
    }
    detail =
        ok(
            "PATCH",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + pkg.get("version").asInt()
                + ",\"title\":\"State package\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reviewerUserId\":\""
                + f.adminAId()
                + "\",\"proposedDisposition\":\"MONITOR\",\"summary\":\"s\","
                + "\"observations\":\"o\",\"limitationsAcknowledged\":true,"
                + "\"nextSteps\":\"n\",\"rationale\":\"r\"}");
    pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
    pkg = detail.get("decisionPackage");
    if ("SUBMITTED".equals(state)) {
      return packageId;
    }
    String decision = "REJECTED".equals(state) ? "REJECT_PREPARATION" : "REQUEST_CHANGES";
    ok(
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminA(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + pkg.get("version").asInt()
            + ",\"decisionType\":\""
            + decision
            + "\",\"reason\":\"not yet\"}");
    return packageId;
  }

  private JsonNode createPlan(Fixture f, String subject, String packageId) throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans",
        subject,
        f.tenantId(),
        "{\"packageId\":\"" + packageId + "\"}");
  }

  private String planId(JsonNode detail) {
    return detail.get("plan").get("id").asText();
  }

  private JsonNode instruction(JsonNode detail, int index) {
    return detail.get("instructions").get(index);
  }

  private JsonNode addInstruction(
      Fixture f, String subject, String planId, String actionType, UUID targetId, String params)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions",
        subject,
        f.tenantId(),
        "{\"actionType\":\""
            + actionType
            + "\",\"targetId\":\""
            + targetId
            + "\",\"parameters\":"
            + params
            + ",\"idempotencyKey\":\"key-"
            + UUID.randomUUID()
            + "\"}");
  }

  private JsonNode authorize(Fixture f, String subject, String planId, String instructionId)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/authorize",
        subject,
        f.tenantId(),
        null);
  }

  private JsonNode execute(Fixture f, String subject, String planId, String instructionId)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/execute",
        subject,
        f.tenantId(),
        null);
  }

  private long count(String table, UUID tenantId) {
    Long value =
        admin.queryForObject(
            "SELECT count(*) FROM public." + table + " WHERE tenant_id = ?", Long.class, tenantId);
    return value == null ? 0 : value;
  }

  private long auditCount(UUID tenantId, String action) {
    Long value =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
            Long.class,
            tenantId.toString(),
            action);
    return value == null ? 0 : value;
  }

  @Test
  void onlyApprovedPackageVersionsCanGainExecutionPlans() throws Exception {
    Fixture f = fixture();
    for (String state :
        new String[] {"DRAFT", "SUBMITTED", "CHANGES_REQUESTED", "REJECTED", "WITHDRAWN"}) {
      String packageId = packageInState(f, state);
      JsonNode error =
          assertStatus(
              400,
              "POST",
              "/api/v1/scenario-execution-plans",
              f.member(),
              f.tenantId(),
              "{\"packageId\":\"" + packageId + "\"}");
      assertTrue(error.get("message").asText().contains("approved package"), state + ": " + error);
    }
    // Unknown and cross-tenant package ids are indistinguishable 404s.
    assertStatus(
        404,
        "POST",
        "/api/v1/scenario-execution-plans",
        f.member(),
        f.tenantId(),
        "{\"packageId\":\"" + UUID.randomUUID() + "\"}");

    String approved = approvedPackage(f);
    long remediationBefore = count("remediation_plans", f.tenantId());
    long monitoringBefore = count("monitoring_records", f.tenantId());
    JsonNode detail = createPlan(f, f.member(), approved);
    JsonNode plan = detail.get("plan");
    assertEquals("DRAFT", plan.get("status").asText());
    assertEquals(1, plan.get("approvedSubmissionVersion").asInt());
    assertFalse(plan.get("approvalDecisionId").asText().isBlank());
    assertEquals(0, detail.get("instructions").size());
    // Approval and plan creation executed nothing.
    assertEquals(remediationBefore, count("remediation_plans", f.tenantId()));
    assertEquals(monitoringBefore, count("monitoring_records", f.tenantId()));
    assertEquals(1, auditCount(f.tenantId(), "SCENARIO_EXECUTION_PLAN_CREATED"));
  }

  @Test
  void authorizationIsSeparateFromApprovalAndExecution() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Missing MFA evidence");
    String planId = planId(createPlan(f, f.member(), packageId));
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix MFA\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String instructionId = instruction(detail, 0).get("id").asText();
    assertEquals("PROPOSED", instruction(detail, 0).get("status").asText());
    assertEquals("DRAFT", detail.get("plan").get("status").asText());

    // Package approval alone does not authorize execution.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/execute",
        f.member(),
        f.tenantId(),
        null);
    // A non-manager cannot authorize.
    assertStatus(
        403,
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/authorize",
        f.member2(),
        f.tenantId(),
        null);
    // The instruction author cannot authorize their own instruction, even as a manager.
    JsonNode second =
        addInstruction(
            f,
            f.adminB(),
            planId,
            "REMEDIATION_PLAN_CREATE",
            seedFinding(f, "Approved", "Second finding"),
            "{\"title\":\"Fix second\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String secondId = instruction(second, 1).get("id").asText();
    JsonNode selfError =
        assertStatus(
            403,
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + secondId
                + "/authorize",
            f.adminB(),
            f.tenantId(),
            null);
    assertEquals("SELF_AUTHORIZATION_NOT_ALLOWED", selfError.get("code").asText());

    // Independent manager authorization succeeds and still executes nothing.
    detail = authorize(f, f.adminA(), planId, instructionId);
    assertEquals("AUTHORIZED", instruction(detail, 0).get("status").asText());
    assertEquals(
        f.adminAId().toString(), instruction(detail, 0).get("authorizedByUserId").asText());
    assertEquals(0, count("remediation_plans", f.tenantId()));

    // Authorized parameters are immutable; change means cancel + new.
    assertStatus(
        400,
        "PATCH",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions/" + instructionId,
        f.member(),
        f.tenantId(),
        "{\"parameters\":{\"title\":\"Changed\",\"ownerUserId\":\"" + f.memberId() + "\"}}");
    // Double authorization is refused.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/authorize",
        f.adminB(),
        f.tenantId(),
        null);
  }

  @Test
  void remediationPlanCreateExecutesExactlyOncePerIdempotencyKey() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Missing MFA evidence");
    String planId = planId(createPlan(f, f.member(), packageId));
    String key = "exec-key-" + UUID.randomUUID();
    String body =
        "{\"actionType\":\"REMEDIATION_PLAN_CREATE\",\"targetId\":\""
            + findingId
            + "\",\"parameters\":{\"title\":\"Fix MFA\",\"description\":\"Enforce MFA\","
            + "\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":\"2027-02-01\"},\"idempotencyKey\":\""
            + key
            + "\"}";
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/" + planId + "/instructions",
            f.member(),
            f.tenantId(),
            body);
    String instructionId = instruction(detail, 0).get("id").asText();
    // Double-submit with the same key and content returns the same single instruction.
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/" + planId + "/instructions",
            f.member(),
            f.tenantId(),
            body);
    assertEquals(1, detail.get("instructions").size());
    assertEquals(instructionId, instruction(detail, 0).get("id").asText());
    // The same key with different content is a conflict, never a second instruction.
    JsonNode conflict =
        assertStatus(
            409,
            "POST",
            "/api/v1/scenario-execution-plans/" + planId + "/instructions",
            f.member(),
            f.tenantId(),
            body.replace("Fix MFA", "Different title"));
    assertEquals("IDEMPOTENCY_KEY_REUSED", conflict.get("code").asText());

    authorize(f, f.adminA(), planId, instructionId);
    detail = execute(f, f.member(), planId, instructionId);
    JsonNode executed = instruction(detail, 0);
    assertEquals("SUCCEEDED", executed.get("status").asText());
    assertEquals("REMEDIATION_PLAN", executed.get("resultType").asText());
    String resultId = executed.get("resultId").asText();
    assertEquals(f.memberId().toString(), executed.get("executedByUserId").asText());
    assertEquals(1, executed.get("attemptCount").asInt());
    assertEquals("COMPLETED", detail.get("plan").get("status").asText());
    assertEquals(1, count("remediation_plans", f.tenantId()));

    // Retry after success (timeout/double-click) returns the original result, no duplicate.
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + instructionId
                + "/retry",
            f.adminB(),
            f.tenantId(),
            null);
    assertEquals("SUCCEEDED", instruction(detail, 0).get("status").asText());
    assertEquals(resultId, instruction(detail, 0).get("resultId").asText());
    assertEquals(1, instruction(detail, 0).get("attemptCount").asInt());
    assertEquals(1, count("remediation_plans", f.tenantId()));

    // A succeeded instruction cannot be cancelled. A completed plan reopens when a further
    // instruction is proposed (follow-through continues), and completes again when it resolves.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions/" + instructionId + "/cancel",
        f.member(),
        f.tenantId(),
        "{\"reason\":\"undo\"}");
    detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_PLAN_CREATE",
            seedFinding(f, "Approved", "Late finding"),
            "{\"title\":\"Late\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    assertEquals("PARTIALLY_EXECUTED", detail.get("plan").get("status").asText());
    String lateInstruction = instruction(detail, 1).get("id").asText();
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + lateInstruction
                + "/cancel",
            f.member(),
            f.tenantId(),
            "{\"reason\":\"deferred\"}");
    assertEquals("COMPLETED", detail.get("plan").get("status").asText());

    // History keeps authorization and execution distinct, with full provenance.
    JsonNode history =
        ok(
            "GET",
            "/api/v1/scenario-execution-plans/" + planId + "/history",
            f.member(),
            f.tenantId(),
            null);
    StringBuilder events = new StringBuilder();
    history.forEach(event -> events.append(event.get("eventType").asText()).append(','));
    assertTrue(events.toString().contains("PLAN_CREATED"), events.toString());
    assertTrue(events.toString().contains("INSTRUCTION_PROPOSED"), events.toString());
    assertTrue(events.toString().contains("INSTRUCTION_AUTHORIZED"), events.toString());
    assertTrue(events.toString().contains("EXECUTION_STARTED"), events.toString());
    assertTrue(events.toString().contains("EXECUTION_SUCCEEDED"), events.toString());
    assertEquals(1, auditCount(f.tenantId(), "SCENARIO_EXECUTION_INSTRUCTION_AUTHORIZED"));
    assertEquals(1, auditCount(f.tenantId(), "SCENARIO_EXECUTION_SUCCEEDED"));
    assertEquals(1, auditCount(f.tenantId(), "REMEDIATION_PLAN_CREATED"));

    // The package snapshot and decisions are unchanged by execution.
    JsonNode pkg =
        ok(
            "GET",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            null);
    assertEquals("APPROVED", pkg.get("decisionPackage").get("status").asText());
    assertEquals(1, pkg.get("decisions").size());
  }

  @Test
  void duplicateActivePlanBlocksInsteadOfDuplicating() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Already planned");
    // An active plan already exists through the normal M3.13 workflow.
    ok(
        "POST",
        "/api/v1/remediation/plans",
        f.member(),
        f.tenantId(),
        "{\"findingId\":\""
            + findingId
            + "\",\"title\":\"Existing\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null}");
    String planId = planId(createPlan(f, f.member(), packageId));
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Duplicate\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String instructionId = instruction(detail, 0).get("id").asText();
    assertFalse(instruction(detail, 0).get("precondition").get("satisfied").asBoolean());
    assertEquals(
        "ACTIVE_PLAN_EXISTS", instruction(detail, 0).get("precondition").get("code").asText());
    authorize(f, f.adminA(), planId, instructionId);
    detail = execute(f, f.member(), planId, instructionId);
    assertEquals("BLOCKED", instruction(detail, 0).get("status").asText());
    assertEquals("ACTIVE_PLAN_EXISTS", instruction(detail, 0).get("failureCode").asText());
    assertEquals("BLOCKED", detail.get("plan").get("status").asText());
    assertEquals(1, count("remediation_plans", f.tenantId()));

    // Cancelling the only (blocked) instruction resolves the plan as cancelled.
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + instructionId
                + "/cancel",
            f.member(),
            f.tenantId(),
            "{\"reason\":\"already covered by the existing plan\"}");
    assertEquals("CANCELLED", instruction(detail, 0).get("status").asText());
    assertEquals("CANCELLED", detail.get("plan").get("status").asText());
  }

  @Test
  void actionCreateOwnerAssignPartialExecutionAndStaleTarget() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Plan to extend");
    JsonNode remediationPlan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.member(),
            f.tenantId(),
            "{\"findingId\":\""
                + findingId
                + "\",\"title\":\"Existing plan\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    UUID remediationPlanId = UUID.fromString(remediationPlan.get("id").asText());

    String planId = planId(createPlan(f, f.member(), packageId));
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_ACTION_CREATE",
            remediationPlanId,
            "{\"title\":\"Collect evidence\",\"ownerUserId\":\"" + f.member2Id() + "\"}");
    String actionInstruction = instruction(detail, 0).get("id").asText();
    detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_OWNER_ASSIGN",
            remediationPlanId,
            "{\"newOwnerUserId\":\""
                + f.member2Id()
                + "\",\"reason\":\"member2 owns follow-through\"}");
    String ownerInstruction = instruction(detail, 1).get("id").asText();
    // Expected-current owner was pinned server-side at proposal time.
    assertEquals(
        f.memberId().toString(),
        instruction(detail, 1).get("parameters").get("expectedCurrentOwnerUserId").asText());
    authorize(f, f.adminA(), planId, actionInstruction);
    authorize(f, f.adminA(), planId, ownerInstruction);
    detail =
        ok("GET", "/api/v1/scenario-execution-plans/" + planId, f.member(), f.tenantId(), null);
    assertEquals("READY", detail.get("plan").get("status").asText());

    // First instruction succeeds: partial execution is reported honestly.
    detail = execute(f, f.member(), planId, actionInstruction);
    assertEquals("SUCCEEDED", instruction(detail, 0).get("status").asText());
    assertEquals("PARTIALLY_EXECUTED", detail.get("plan").get("status").asText());
    JsonNode remediationDetail =
        ok("GET", "/api/v1/remediation/plans/" + remediationPlanId, f.member(), f.tenantId(), null);
    assertEquals(1, remediationDetail.get("actions").size());
    assertEquals("NOT_STARTED", remediationDetail.get("actions").get(0).get("status").asText());

    // The target changes underneath the authorized instruction: stale execution blocks.
    JsonNode current = remediationDetail.get("plan");
    ok(
        "PATCH",
        "/api/v1/remediation/plans/" + remediationPlanId,
        f.adminA(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + current.get("version").asInt()
            + ",\"title\":\"Existing plan\",\"description\":null,\"ownerUserId\":\""
            + f.adminBId()
            + "\",\"dueDate\":null,\"status\":\"OPEN\",\"reason\":\"interim owner\"}");
    detail = execute(f, f.adminA(), planId, ownerInstruction);
    assertEquals("BLOCKED", instruction(detail, 1).get("status").asText());
    assertEquals("TARGET_CHANGED", instruction(detail, 1).get("failureCode").asText());
    assertEquals("PARTIALLY_EXECUTED", detail.get("plan").get("status").asText());

    // Cancel the stale instruction, propose against current state, and finish.
    ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + ownerInstruction
            + "/cancel",
        f.member(),
        f.tenantId(),
        "{\"reason\":\"target changed; re-proposing\"}");
    detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_OWNER_ASSIGN",
            remediationPlanId,
            "{\"newOwnerUserId\":\""
                + f.member2Id()
                + "\",\"reason\":\"member2 owns follow-through\"}");
    String freshInstruction = instruction(detail, 2).get("id").asText();
    authorize(f, f.adminA(), planId, freshInstruction);
    // Manager-only domain rule: a member executor blocks, a manager retry succeeds.
    detail = execute(f, f.member(), planId, freshInstruction);
    assertEquals("BLOCKED", instruction(detail, 2).get("status").asText());
    assertEquals("EXECUTOR_NOT_PERMITTED", instruction(detail, 2).get("failureCode").asText());
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + freshInstruction
                + "/retry",
            f.adminA(),
            f.tenantId(),
            null);
    assertEquals("SUCCEEDED", instruction(detail, 2).get("status").asText());
    assertEquals("COMPLETED", detail.get("plan").get("status").asText());
    remediationDetail =
        ok("GET", "/api/v1/remediation/plans/" + remediationPlanId, f.member(), f.tenantId(), null);
    assertEquals(
        f.member2Id().toString(), remediationDetail.get("plan").get("ownerUserId").asText());
  }

  @Test
  void monitoringOwnerCadenceAndFollowUpReview() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    JsonNode record =
        ok(
            "POST",
            "/api/v1/monitoring",
            f.member(),
            f.tenantId(),
            "{\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\",\"ownerUserId\":\""
                + f.memberId()
                + "\",\"cadence\":\"WEEKLY\",\"notes\":null}");
    UUID monitoringId = UUID.fromString(record.get("id").asText());

    String planId = planId(createPlan(f, f.member(), packageId));
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "MONITORING_CADENCE_CHANGE",
            monitoringId,
            "{\"newCadence\":\"MONTHLY\",\"reason\":\"risk reduced\"}");
    String cadenceInstruction = instruction(detail, 0).get("id").asText();
    assertEquals(
        "WEEKLY", instruction(detail, 0).get("parameters").get("expectedCurrentCadence").asText());
    detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "MONITORING_OWNER_ASSIGN",
            monitoringId,
            "{\"newOwnerUserId\":\"" + f.member2Id() + "\",\"reason\":\"rotation\"}");
    String ownerInstruction = instruction(detail, 1).get("id").asText();
    detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "MONITORING_FOLLOW_UP_REVIEW",
            monitoringId,
            "{\"outcome\":\"ISSUE_IDENTIFIED\",\"notes\":\"Exit plan still missing\"}");
    String reviewInstruction = instruction(detail, 2).get("id").asText();
    authorize(f, f.adminA(), planId, cadenceInstruction);
    authorize(f, f.adminA(), planId, ownerInstruction);
    authorize(f, f.adminA(), planId, reviewInstruction);

    // Cadence: monitoring owner may execute; next review is re-derived by M3.14.
    detail = execute(f, f.member(), planId, cadenceInstruction);
    assertEquals("SUCCEEDED", instruction(detail, 0).get("status").asText());
    JsonNode after =
        ok("GET", "/api/v1/monitoring/" + monitoringId, f.member(), f.tenantId(), null);
    assertEquals("MONTHLY", after.get("record").get("cadence").asText());

    // Owner assignment is manager-only at execution time too.
    detail = execute(f, f.member(), planId, ownerInstruction);
    assertEquals("BLOCKED", instruction(detail, 1).get("status").asText());
    assertEquals("EXECUTOR_NOT_PERMITTED", instruction(detail, 1).get("failureCode").asText());
    detail = execute(f, f.adminB(), planId, ownerInstruction);
    assertEquals("SUCCEEDED", instruction(detail, 1).get("status").asText());

    // Follow-up review by the new owner; issue outcome raises the existing risk event.
    long eventsBefore = count("risk_events", f.tenantId());
    detail = execute(f, f.member2(), planId, reviewInstruction);
    assertEquals("SUCCEEDED", instruction(detail, 2).get("status").asText());
    assertEquals("MONITORING_REVIEW", instruction(detail, 2).get("resultType").asText());
    assertEquals("COMPLETED", detail.get("plan").get("status").asText());
    after = ok("GET", "/api/v1/monitoring/" + monitoringId, f.member(), f.tenantId(), null);
    assertEquals(1, after.get("reviews").size());
    assertEquals("ISSUE_IDENTIFIED", after.get("reviews").get(0).get("outcome").asText());
    assertEquals(eventsBefore + 1, count("risk_events", f.tenantId()));
  }

  @Test
  void domainFailureIsRecordedAsFailedWithNoPartialEffect() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Failure case");
    JsonNode remediationPlan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.member(),
            f.tenantId(),
            "{\"findingId\":\""
                + findingId
                + "\",\"title\":\"Existing\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    UUID remediationPlanId = UUID.fromString(remediationPlan.get("id").asText());
    String planId = planId(createPlan(f, f.member(), packageId));
    // Assign to a user who is not a tenant member: the domain operation refuses at execution.
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_OWNER_ASSIGN",
            remediationPlanId,
            "{\"newOwnerUserId\":\"" + UUID.randomUUID() + "\",\"reason\":\"bad owner\"}");
    String instructionId = instruction(detail, 0).get("id").asText();
    authorize(f, f.adminA(), planId, instructionId);
    detail = execute(f, f.adminA(), planId, instructionId);
    assertEquals("FAILED", instruction(detail, 0).get("status").asText());
    assertFalse(instruction(detail, 0).get("failureCode").asText().isBlank());
    assertTrue(
        instruction(detail, 0).get("failureDescription").asText().contains("active member"),
        instruction(detail, 0).toString());
    assertEquals("BLOCKED", detail.get("plan").get("status").asText());
    // No partial effect: owner unchanged, failure audited, history recorded.
    JsonNode after =
        ok("GET", "/api/v1/remediation/plans/" + remediationPlanId, f.member(), f.tenantId(), null);
    assertEquals(f.memberId().toString(), after.get("plan").get("ownerUserId").asText());
    assertEquals(1, auditCount(f.tenantId(), "SCENARIO_EXECUTION_FAILED"));
    // Explicit retry re-attempts and fails honestly again; never silently succeeds.
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/"
                + planId
                + "/instructions/"
                + instructionId
                + "/retry",
            f.adminA(),
            f.tenantId(),
            null);
    assertEquals("FAILED", instruction(detail, 0).get("status").asText());
    assertEquals(2, instruction(detail, 0).get("attemptCount").asInt());
  }

  @Test
  void unsupportedActionsAndParametersAreRejectedNeverSimulated() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    String planId = planId(createPlan(f, f.member(), packageId));
    for (String action :
        new String[] {
          "RISK_ACCEPTANCE", "GRANT_REVOCATION", "VENDOR_STATUS_CHANGE", "DELETE_ALL"
        }) {
      JsonNode error =
          assertStatus(
              400,
              "POST",
              "/api/v1/scenario-execution-plans/" + planId + "/instructions",
              f.member(),
              f.tenantId(),
              "{\"actionType\":\""
                  + action
                  + "\",\"targetId\":\""
                  + UUID.randomUUID()
                  + "\",\"parameters\":{},\"idempotencyKey\":\"k-"
                  + UUID.randomUUID()
                  + "\"}");
      assertEquals("UNSUPPORTED_ACTION", error.get("code").asText(), action);
    }
    // Unknown/secret-bearing parameters are rejected by the allowlist.
    UUID findingId = seedFinding(f, "Approved", "Allowlist case");
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions",
        f.member(),
        f.tenantId(),
        "{\"actionType\":\"REMEDIATION_PLAN_CREATE\",\"targetId\":\""
            + findingId
            + "\",\"parameters\":{\"title\":\"x\",\"ownerUserId\":\""
            + f.memberId()
            + "\",\"apiKey\":\"secret\"},\"idempotencyKey\":\"k-"
            + UUID.randomUUID()
            + "\"}");
    // Unapproved findings and cross-tenant targets cannot be proposed.
    UUID pending = seedFinding(f, "Pending Approval", "Not approved");
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions",
        f.member(),
        f.tenantId(),
        "{\"actionType\":\"REMEDIATION_PLAN_CREATE\",\"targetId\":\""
            + pending
            + "\",\"parameters\":{\"title\":\"x\",\"ownerUserId\":\""
            + f.memberId()
            + "\"},\"idempotencyKey\":\"k-"
            + UUID.randomUUID()
            + "\"}");
    assertEquals(0, count("remediation_plans", f.tenantId()));

    // The capability matrix is explicit about supported vs excluded actions.
    JsonNode capabilities =
        ok("GET", "/api/v1/scenario-execution-plans/capabilities", f.member(), f.tenantId(), null);
    assertEquals(9, capabilities.size());
    long supported = 0;
    for (JsonNode capability : capabilities) {
      if (capability.get("supported").asBoolean()) {
        supported++;
      }
    }
    assertEquals(6, supported);
  }

  @Test
  void tenantIsolationAndPlanCancellation() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Isolation case");
    String planId = planId(createPlan(f, f.member(), packageId));
    JsonNode detail =
        addInstruction(
            f,
            f.member(),
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String instructionId = instruction(detail, 0).get("id").asText();
    authorize(f, f.adminA(), planId, instructionId);

    // Another tenant cannot see or act on the plan, even knowing its id.
    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String outsider = "se-outsider-" + UUID.randomUUID();
    addUser(outsider, otherTenant, "admin");
    assertStatus(
        404, "GET", "/api/v1/scenario-execution-plans/" + planId, outsider, otherTenant, null);
    assertStatus(
        404,
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/execute",
        outsider,
        otherTenant,
        null);
    assertEquals(0, count("remediation_plans", f.tenantId()));

    // Plan cancellation cancels pending instructions; nothing executes afterwards.
    detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans/" + planId + "/cancel",
            f.member(),
            f.tenantId(),
            "{\"reason\":\"follow-through deferred\"}");
    assertEquals("CANCELLED", detail.get("plan").get("status").asText());
    assertEquals("CANCELLED", instruction(detail, 0).get("status").asText());
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/execute",
        f.member(),
        f.tenantId(),
        null);
    assertEquals(0, count("remediation_plans", f.tenantId()));
  }
}
