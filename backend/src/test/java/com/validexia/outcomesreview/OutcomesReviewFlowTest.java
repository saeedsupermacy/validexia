package com.validexia.outcomesreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * End-to-end execution outcomes and effectiveness review flows (M3.20): the review reconciles
 * execution outcomes, operational states, effectiveness evidence, and causal attribution as four
 * separate things over explicitly linked records only; authorized is never successful; completion,
 * closure, risk acceptance, evidence, and approval never manufacture effectiveness; unknown and
 * unverifiable items are listed, never omitted; tenants are isolated; parameters are redacted; and
 * review reads mutate nothing (row/state/audit snapshots across every relevant table).
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-outcomes-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class OutcomesReviewFlowTest {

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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Outcomes Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "or-owner-" + suffix;
    String adminA = "or-admin-a-" + suffix;
    String adminB = "or-admin-b-" + suffix;
    String member = "or-member-" + suffix;
    String member2 = "or-member2-" + suffix;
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
                    "{\"name\":\"Vendor A\",\"code\":\"VND-OR-"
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

  /** A draft package owned by the member, reviewer adminA. Returns package detail. */
  private JsonNode draftPackage(Fixture f) throws Exception {
    return ok(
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
  }

  private JsonNode fillAndSubmit(Fixture f, JsonNode detail, String summary) throws Exception {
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
                + "\"summary\":\""
                + summary
                + "\","
                + "\"observations\":\"Shared cloud dependency across scenarios.\","
                + "\"limitationsAcknowledged\":true,"
                + "\"nextSteps\":\"Prepare remediation and monitoring follow-through.\","
                + "\"rationale\":\"Preparation is proportionate to the recorded concentration.\"}");
    pkg = detail.get("decisionPackage");
    return ok(
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/submit",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
  }

  private JsonNode decidePackage(Fixture f, JsonNode detail, String decisionType) throws Exception {
    String packageId = detail.get("decisionPackage").get("id").asText();
    JsonNode pkg = detail.get("decisionPackage");
    return ok(
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminA(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + pkg.get("version").asInt()
            + ",\"decisionType\":\""
            + decisionType
            + "\",\"reason\":\"Independent review recorded.\"}");
  }

  private String approvedPackage(Fixture f) throws Exception {
    JsonNode detail =
        decidePackage(
            f,
            fillAndSubmit(f, draftPackage(f), "Two scenarios share one cloud dependency."),
            "APPROVE_PREPARATION");
    assertEquals("APPROVED", detail.get("decisionPackage").get("status").asText());
    return detail.get("decisionPackage").get("id").asText();
  }

  private String createPlan(Fixture f, String packageId) throws Exception {
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-execution-plans",
            f.member(),
            f.tenantId(),
            "{\"packageId\":\"" + packageId + "\"}");
    return detail.get("plan").get("id").asText();
  }

  private JsonNode addInstruction(
      Fixture f, String planId, String actionType, UUID targetId, String params) throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions",
        f.member(),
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

  private String lastInstructionId(JsonNode detail) {
    JsonNode instructions = detail.get("instructions");
    return instructions.get(instructions.size() - 1).get("id").asText();
  }

  private JsonNode authorize(Fixture f, String planId, String instructionId) throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/authorize",
        f.adminA(),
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

  private JsonNode review(Fixture f, String packageId) throws Exception {
    return ok(
        "GET", "/api/v1/outcome-reviews/packages/" + packageId, f.member(), f.tenantId(), null);
  }

  private static JsonNode findById(JsonNode array, String field, String value) {
    for (JsonNode item : array) {
      if (value.equals(item.get(field).asText())) {
        return item;
      }
    }
    throw new AssertionError("no item with " + field + "=" + value + " in " + array);
  }

  private static List<String> outstandingTypes(JsonNode review) {
    List<String> types = new ArrayList<>();
    review.get("outstanding").forEach(item -> types.add(item.get("type").asText()));
    return types;
  }

  private static void assertNoScoreFields(JsonNode node) {
    if (node.isObject()) {
      node.fieldNames()
          .forEachRemaining(
              field -> {
                String lower = field.toLowerCase();
                assertFalse(
                    lower.contains("score")
                        || lower.contains("percent")
                        || lower.contains("probability")
                        || lower.contains("roi")
                        || lower.contains("confidence")
                        || lower.contains("ranking"),
                    "score-like field present: " + field);
                assertNoScoreFields(node.get(field));
              });
    } else if (node.isArray()) {
      node.forEach(OutcomesReviewFlowTest::assertNoScoreFields);
    }
  }

  /** Row/state hash per relevant table, for the read-only proof. */
  private Map<String, String> snapshot(UUID tenantId) {
    String[] tables = {
      "scenario_decision_packages",
      "scenario_decision_package_versions",
      "scenario_decision_package_decisions",
      "scenario_execution_plans",
      "scenario_execution_instructions",
      "scenario_execution_history",
      "remediation_plans",
      "remediation_actions",
      "remediation_decisions",
      "monitoring_records",
      "monitoring_reviews",
      "risk_events",
      "risk_event_decisions",
      "document_evidence_links",
      "documents",
      "assessment_findings"
    };
    Map<String, String> hashes = new LinkedHashMap<>();
    for (String table : tables) {
      String hash =
          admin.queryForObject(
              "SELECT md5(coalesce(string_agg(md5(t::text), ',' ORDER BY md5(t::text)), ''))"
                  + " FROM public."
                  + table
                  + " t WHERE t.tenant_id = ?",
              String.class,
              tenantId);
      hashes.put(table, hash);
    }
    String auditHash =
        admin.queryForObject(
            "SELECT md5(coalesce(string_agg(md5(t::text), ',' ORDER BY md5(t::text)), ''))"
                + " FROM public.audit_events t WHERE t.tenant_key = ?",
            String.class,
            tenantId.toString());
    hashes.put("audit_events", auditHash);
    return hashes;
  }

  @Test
  void reviewReconcilesOutcomesSeparatelyAndNeverManufacturesEffectiveness() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Missing MFA evidence");
    String planId = createPlan(f, packageId);

    // Succeeded: create the remediation plan through execution.
    JsonNode detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix MFA\",\"description\":\"Enforce MFA for admins\","
                + "\"ownerUserId\":\""
                + f.memberId()
                + "\"}");
    String createInstruction = lastInstructionId(detail);
    authorize(f, planId, createInstruction);
    detail = execute(f, f.member(), planId, createInstruction);
    String remediationPlanId = detail.get("instructions").get(0).get("resultId").asText();

    // Succeeded: add an action; then complete it in the remediation workflow itself.
    detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_ACTION_CREATE",
            UUID.fromString(remediationPlanId),
            "{\"title\":\"Enforce MFA\",\"ownerUserId\":\"" + f.member2Id() + "\"}");
    String actionInstruction = lastInstructionId(detail);
    authorize(f, planId, actionInstruction);
    detail = execute(f, f.member(), planId, actionInstruction);
    String actionId = detail.get("instructions").get(1).get("resultId").asText();
    ok(
        "PATCH",
        "/api/v1/remediation/plans/" + remediationPlanId + "/actions/" + actionId,
        f.member2(),
        f.tenantId(),
        "{\"expectedVersion\":1,\"title\":\"Enforce MFA\",\"description\":null,\"ownerUserId\":\""
            + f.member2Id()
            + "\",\"dueDate\":null,\"status\":\"COMPLETED\",\"reason\":null}");

    // Monitoring: cadence change + follow-up review with an issue outcome (raises a risk event).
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
    detail =
        addInstruction(
            f,
            planId,
            "MONITORING_CADENCE_CHANGE",
            monitoringId,
            "{\"newCadence\":\"MONTHLY\",\"reason\":\"rotation\"}");
    String cadenceInstruction = lastInstructionId(detail);
    detail =
        addInstruction(
            f,
            planId,
            "MONITORING_FOLLOW_UP_REVIEW",
            monitoringId,
            "{\"outcome\":\"ISSUE_IDENTIFIED\",\"notes\":\"Exit plan still missing\"}");
    String reviewInstruction = lastInstructionId(detail);
    authorize(f, planId, cadenceInstruction);
    authorize(f, planId, reviewInstruction);
    execute(f, f.member(), planId, cadenceInstruction);
    execute(f, f.member(), planId, reviewInstruction);

    // Failed, blocked, cancelled, authorized-only, and proposed-only instructions.
    detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_OWNER_ASSIGN",
            UUID.fromString(remediationPlanId),
            "{\"newOwnerUserId\":\"" + UUID.randomUUID() + "\",\"reason\":\"bad owner\"}");
    String failedInstruction = lastInstructionId(detail);
    authorize(f, planId, failedInstruction);
    execute(f, f.adminA(), planId, failedInstruction);

    detail =
        addInstruction(
            f,
            planId,
            "MONITORING_OWNER_ASSIGN",
            monitoringId,
            "{\"newOwnerUserId\":\"" + f.member2Id() + "\",\"reason\":\"private working note\"}");
    String blockedInstruction = lastInstructionId(detail);
    authorize(f, planId, blockedInstruction);
    execute(f, f.member(), planId, blockedInstruction);

    detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_ACTION_CREATE",
            UUID.fromString(remediationPlanId),
            "{\"title\":\"Cancelled work\"}");
    String cancelledInstruction = lastInstructionId(detail);
    ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + cancelledInstruction
            + "/cancel",
        f.member(),
        f.tenantId(),
        "{\"reason\":\"no longer needed\"}");

    detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_ACTION_CREATE",
            UUID.fromString(remediationPlanId),
            "{\"title\":\"Authorized only\"}");
    String authorizedInstruction = lastInstructionId(detail);
    authorize(f, planId, authorizedInstruction);

    detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_ACTION_CREATE",
            UUID.fromString(remediationPlanId),
            "{\"title\":\"Proposed only\"}");
    String proposedInstruction = lastInstructionId(detail);

    // Close the remediation plan by explicit independent decision.
    JsonNode remediationDetail =
        ok("GET", "/api/v1/remediation/plans/" + remediationPlanId, f.member(), f.tenantId(), null);
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + remediationPlanId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + remediationDetail.get("plan").get("version").asInt() + "}");
    ok(
        "POST",
        "/api/v1/remediation/plans/" + remediationPlanId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + submitted.get("version").asInt()
            + ",\"decisionType\":\"CLOSE_COMPLETED\",\"reason\":\"Work verified complete.\"}");

    JsonNode review = review(f, packageId);

    // Decision context: exact approved version, approval is not execution authorization.
    JsonNode context = review.get("decisionContext");
    assertEquals("ELIGIBLE", context.get("eligibility").asText());
    assertEquals(1, context.get("approvedSubmissionVersion").asInt());
    assertEquals(1, context.get("approvedVersion").get("submissionVersion").asInt());
    assertEquals(f.adminAId().toString(), context.get("approvedByUserId").asText());
    assertFalse(context.get("approvalDecisionId").asText().isBlank());
    assertEquals(2, context.get("comparison").get("scenarios").size());
    assertTrue(context.get("comparison").get("historical").asBoolean());

    // Execution reconciliation: every state mapped honestly, authorized != successful.
    JsonNode summary = review.get("executionSummary");
    assertEquals(9, summary.get("instructionTotal").asInt());
    assertEquals(4, summary.get("succeeded").asInt());
    assertEquals(1, summary.get("failed").asInt());
    assertEquals(1, summary.get("blocked").asInt());
    assertEquals(1, summary.get("cancelled").asInt());
    assertEquals(1, summary.get("authorizedNotExecuted").asInt());
    assertEquals(1, summary.get("unknown").asInt());
    JsonNode instructions = review.get("instructions");
    assertEquals(
        "SUCCEEDED",
        findById(instructions, "id", createInstruction).get("classification").asText());
    assertTrue(findById(instructions, "id", createInstruction).get("resultVerifiable").asBoolean());
    assertEquals(
        "FAILED", findById(instructions, "id", failedInstruction).get("classification").asText());
    assertEquals(
        "BLOCKED", findById(instructions, "id", blockedInstruction).get("classification").asText());
    assertEquals(
        "CANCELLED",
        findById(instructions, "id", cancelledInstruction).get("classification").asText());
    assertEquals(
        "AUTHORIZED_NOT_EXECUTED",
        findById(instructions, "id", authorizedInstruction).get("classification").asText());
    JsonNode proposed = findById(instructions, "id", proposedInstruction);
    assertEquals("UNKNOWN", proposed.get("classification").asText());
    assertEquals("PROPOSED", proposed.get("actualStatus").asText());
    // Redaction: free-text parameter bodies and idempotency keys never leave in the review.
    String reviewJson = review.toString();
    assertFalse(reviewJson.contains("private working note"), reviewJson);
    assertFalse(reviewJson.contains("idempotencyKey"), reviewJson);
    assertTrue(
        findById(instructions, "id", createInstruction)
            .get("redactedParameterKeys")
            .toString()
            .contains("description"));
    assertTrue(
        findById(instructions, "id", blockedInstruction)
            .get("redactedParameterKeys")
            .toString()
            .contains("reason"));
    // Authorization and execution actors stay distinct.
    JsonNode created = findById(instructions, "id", createInstruction);
    assertEquals(f.adminAId().toString(), created.get("authorizedByUserId").asText());
    assertEquals(f.memberId().toString(), created.get("executedByUserId").asText());
    assertFalse(created.get("history").isEmpty());

    // Remediation follow-through: separate facts, closure only by decision.
    assertEquals(1, review.get("remediation").size());
    JsonNode remediation = review.get("remediation").get(0);
    assertEquals("CLOSED", remediation.get("status").asText());
    assertTrue(remediation.get("closedByDecision").asBoolean());
    assertFalse(remediation.get("riskAcceptedByDecision").asBoolean());
    assertTrue(remediation.get("planCreatedByInstruction").asBoolean());
    assertEquals("Approved", remediation.get("findingStatus").asText());
    JsonNode action = findById(remediation.get("actions"), "id", actionId);
    assertEquals("COMPLETED", action.get("status").asText());
    assertTrue(action.get("createdByInstruction").asBoolean());
    assertEquals(1, remediation.get("decisions").size());
    assertEquals(
        "CLOSE_COMPLETED", remediation.get("decisions").get(0).get("decisionType").asText());

    // Monitoring follow-through: manual/internal, actual states, linked unresolved event.
    assertEquals(1, review.get("monitoring").size());
    JsonNode monitoring = review.get("monitoring").get(0);
    assertEquals("MANUAL_INTERNAL", monitoring.get("monitoringKind").asText());
    assertEquals("MONTHLY", monitoring.get("cadence").asText());
    assertEquals("ACTIVE", monitoring.get("status").asText());
    assertEquals(1, monitoring.get("reviews").size());
    assertEquals("ISSUE_IDENTIFIED", monitoring.get("reviews").get(0).get("outcome").asText());
    assertTrue(monitoring.get("reviews").get(0).get("recordedByInstruction").asBoolean());
    assertEquals(1, review.get("riskEvents").size());
    JsonNode event = review.get("riskEvents").get(0);
    assertEquals("INTERNAL_DOMAIN_EVENT", event.get("sourceType").asText());
    assertTrue(event.get("unresolved").asBoolean());
    assertTrue(event.get("linkage").asText().contains("monitoring_id"));

    // Outstanding: unknown/unresolved items are listed, never omitted.
    List<String> types = outstandingTypes(review);
    for (String expected :
        new String[] {
          "PROPOSED_NOT_AUTHORIZED",
          "AUTHORIZED_NOT_EXECUTED",
          "INSTRUCTION_FAILED",
          "INSTRUCTION_BLOCKED",
          "EVENT_UNRESOLVED",
          "NO_EVIDENCE_LINKED",
          "EFFECTIVENESS_NOT_ESTABLISHABLE"
        }) {
      assertTrue(types.contains(expected), expected + " missing from " + types);
    }

    // Effectiveness and causality are never manufactured from completion/closure/approval.
    JsonNode effectiveness = review.get("effectiveness");
    assertEquals("INSUFFICIENT_EVIDENCE", effectiveness.get("classification").asText());
    assertEquals("NOT_ESTABLISHED", effectiveness.get("causalAttribution").asText());
    assertTrue(effectiveness.get("documentedChangeEvidence").isEmpty());
    assertFalse(effectiveness.get("whatChanged").isEmpty());
    assertFalse(effectiveness.get("unknown").isEmpty());
    assertNoScoreFields(review);
    assertFalse(review.get("limitations").isEmpty());
    assertFalse(review.get("coverage").get("sections").isEmpty());

    // Overview and paged instructions/history agree with the full review.
    JsonNode overview =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + packageId + "/overview",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(
        "INSUFFICIENT_EVIDENCE", overview.get("effectiveness").get("classification").asText());
    JsonNode page =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + packageId + "/instructions?limit=3&offset=0",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(3, page.get("items").size());
    assertEquals(9, page.get("total").asInt());
    JsonNode history =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + packageId + "/history?planId=" + planId,
            f.member(),
            f.tenantId(),
            null);
    assertFalse(history.get("items").isEmpty());
    assertFalse(history.toString().contains("idempotencyKey"));

    // Capability matrix is explicit about unsupported effectiveness/causality.
    JsonNode capabilities =
        ok("GET", "/api/v1/outcome-reviews/capabilities", f.member(), f.tenantId(), null);
    boolean sawUnsupportedEffectiveness = false;
    for (JsonNode capability : capabilities) {
      if (capability.get("area").asText().startsWith("Effectiveness")) {
        sawUnsupportedEffectiveness = "UNSUPPORTED".equals(capability.get("status").asText());
      }
    }
    assertTrue(sawUnsupportedEffectiveness);
  }

  @Test
  void exactApprovedVersionSurvivesNewerVersionsAndIneligibleIsExplicit() throws Exception {
    Fixture f = fixture();
    // v1 submitted, changes requested, revised, v2 submitted and approved.
    JsonNode detail = fillAndSubmit(f, draftPackage(f), "First summary.");
    String packageId = detail.get("decisionPackage").get("id").asText();
    detail = decidePackage(f, detail, "REQUEST_CHANGES");
    JsonNode pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/revise",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
    detail = fillAndSubmit(f, detail, "Revised summary.");
    detail = decidePackage(f, detail, "APPROVE_PREPARATION");
    assertEquals(2, detail.get("decisionPackage").get("submissionVersion").asInt());
    String planId = createPlan(f, packageId);
    assertFalse(planId.isBlank());

    // A newer frozen version appears after approval (simulating future lifecycle growth); it must
    // not replace the exact approved version the plan binds.
    admin.update(
        "INSERT INTO public.scenario_decision_package_versions (tenant_id, package_id,"
            + " submission_version, title, owner_user_id, reviewer_user_id, proposed_disposition,"
            + " summary, observations, limitations_acknowledged, next_steps, rationale,"
            + " submitted_by_user_id) VALUES (?, ?, 3, 'Later version', ?, ?, 'MONITOR',"
            + " 'Later summary', 'obs', true, 'next', 'why', ?)",
        f.tenantId(),
        UUID.fromString(packageId),
        f.memberId(),
        f.adminAId(),
        f.memberId());

    JsonNode review = review(f, packageId);
    JsonNode context = review.get("decisionContext");
    assertEquals(2, context.get("approvedSubmissionVersion").asInt());
    assertEquals(2, context.get("approvedVersion").get("submissionVersion").asInt());
    assertEquals("Revised summary.", context.get("approvedVersion").get("summary").asText());
    assertEquals(3, context.get("versions").size());
    assertTrue(review.get("limitations").toString().contains("Newer submission versions"));
    // Approved with a plan but nothing executed: effectiveness not assessed, never effective.
    assertEquals("NOT_ASSESSED", review.get("effectiveness").get("classification").asText());
    assertTrue(outstandingTypes(review).contains("NO_INSTRUCTIONS"));

    // Draft package: ineligible, explicit, no invented outcomes.
    String draftId = draftPackage(f).get("decisionPackage").get("id").asText();
    JsonNode draftReview = review(f, draftId);
    assertEquals("NOT_APPROVED", draftReview.get("decisionContext").get("eligibility").asText());
    assertTrue(draftReview.get("decisionContext").get("approvedSubmissionVersion").isNull());
    assertEquals(0, draftReview.get("executionSummary").get("planCount").asInt());
    assertEquals("NOT_ASSESSED", draftReview.get("effectiveness").get("classification").asText());
    assertTrue(outstandingTypes(draftReview).contains("PACKAGE_NOT_APPROVED"));

    // Approved package with no plan: approval alone executed nothing.
    String approvedOnly = approvedPackage(f);
    JsonNode approvedReview = review(f, approvedOnly);
    assertTrue(outstandingTypes(approvedReview).contains("NO_EXECUTION_PLAN"));
    assertEquals(
        "NOT_ASSESSED", approvedReview.get("effectiveness").get("classification").asText());
    assertEquals(
        "NOT_ESTABLISHED", approvedReview.get("effectiveness").get("causalAttribution").asText());
  }

  @Test
  void authorizedOnlyIsNotSuccessfulAndEvidencePresenceIsNotEffectiveness() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Evidence case");
    String planId = createPlan(f, packageId);
    JsonNode detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String instructionId = lastInstructionId(detail);
    authorize(f, planId, instructionId);

    JsonNode review = review(f, packageId);
    assertEquals(0, review.get("executionSummary").get("succeeded").asInt());
    assertEquals(1, review.get("executionSummary").get("authorizedNotExecuted").asInt());
    assertEquals("NOT_ASSESSED", review.get("effectiveness").get("classification").asText());
    assertEquals(0, review.get("remediation").size());

    // Execute, then attach evidence: presence changes nothing about effectiveness.
    detail = execute(f, f.member(), planId, instructionId);
    String remediationPlanId = detail.get("instructions").get(0).get("resultId").asText();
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
    ok(
        "POST",
        "/api/v1/documents/" + documentId + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"targetType\":\"REMEDIATION_PLAN\",\"targetId\":\"" + remediationPlanId + "\"}");

    review = review(f, packageId);
    assertEquals(1, review.get("evidence").size());
    JsonNode evidence = review.get("evidence").get(0);
    assertEquals("REMEDIATION_PLAN", evidence.get("targetType").asText());
    assertEquals(documentId, evidence.get("documentId").asText());
    assertFalse(evidence.get("sha256").asText().isBlank());
    assertTrue(evidence.get("available").asBoolean());
    assertTrue(evidence.get("active").asBoolean());
    assertFalse(review.toString().contains("storageKey"));
    // Evidence attached + instruction succeeded + plan exists: still not effective.
    assertEquals(
        "INSUFFICIENT_EVIDENCE", review.get("effectiveness").get("classification").asText());
    assertEquals("NOT_ESTABLISHED", review.get("effectiveness").get("causalAttribution").asText());
    assertEquals("OPEN", review.get("remediation").get(0).get("status").asText());
    assertFalse(review.get("remediation").get(0).get("closedByDecision").asBoolean());
  }

  @Test
  void riskAcceptanceOverdueAndManualEventStatesAreActual() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Overdue case");
    // Existing overdue remediation plan with an overdue open action.
    JsonNode remediationPlan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.member(),
            f.tenantId(),
            "{\"findingId\":\""
                + findingId
                + "\",\"title\":\"Overdue plan\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":\"2020-01-01\"}");
    String remediationPlanId = remediationPlan.get("id").asText();
    ok(
        "POST",
        "/api/v1/remediation/plans/" + remediationPlanId + "/actions",
        f.member(),
        f.tenantId(),
        "{\"title\":\"Late action\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":\"2020-02-01\"}");

    // Link it explicitly through an executed action-create instruction.
    String planId = createPlan(f, packageId);
    JsonNode detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_ACTION_CREATE",
            UUID.fromString(remediationPlanId),
            "{\"title\":\"Follow-through action\"}");
    String instructionId = lastInstructionId(detail);
    authorize(f, planId, instructionId);
    execute(f, f.member(), planId, instructionId);

    // Manual monitoring record + manual (user-reported) risk event linked by foreign key.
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
    detail =
        addInstruction(
            f,
            planId,
            "MONITORING_FOLLOW_UP_REVIEW",
            monitoringId,
            "{\"outcome\":\"NO_CHANGE\",\"notes\":\"Checked manually\"}");
    String reviewInstruction = lastInstructionId(detail);
    authorize(f, planId, reviewInstruction);
    execute(f, f.member(), planId, reviewInstruction);
    JsonNode manualEvent =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.member2(),
            f.tenantId(),
            "{\"title\":\"Saw an outage notice\",\"description\":\"status page\","
                + "\"eventType\":\"EXTERNAL_OBSERVATION\",\"severity\":\"HIGH\","
                + "\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\",\"monitoringId\":\""
                + monitoringId
                + "\",\"findingId\":null,\"remediationPlanId\":null,\"observedAt\":null}");
    assertEquals("MANUAL_OBSERVATION", manualEvent.get("sourceType").asText());

    JsonNode review = review(f, packageId);
    List<String> types = outstandingTypes(review);
    assertTrue(types.contains("REMEDIATION_PLAN_OVERDUE"), types.toString());
    assertTrue(types.contains("ACTION_OVERDUE"), types.toString());
    assertTrue(types.contains("EVENT_UNRESOLVED"), types.toString());
    assertEquals(1, review.get("riskEvents").size());
    assertEquals("MANUAL_OBSERVATION", review.get("riskEvents").get(0).get("sourceType").asText());
    assertEquals(
        f.member2Id().toString(), review.get("riskEvents").get(0).get("reporterUserId").asText());
    // A NO_CHANGE manual review outcome is an observation, not documented effectiveness.
    assertEquals(
        "INSUFFICIENT_EVIDENCE", review.get("effectiveness").get("classification").asText());

    // Accept risk by explicit independent decision: separate from closure and effectiveness.
    JsonNode remediationDetail =
        ok("GET", "/api/v1/remediation/plans/" + remediationPlanId, f.member(), f.tenantId(), null);
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/remediation/plans/" + remediationPlanId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + remediationDetail.get("plan").get("version").asInt() + "}");
    ok(
        "POST",
        "/api/v1/remediation/plans/" + remediationPlanId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + submitted.get("version").asInt()
            + ",\"decisionType\":\"ACCEPT_RISK\",\"reason\":\"Risk accepted for this cycle.\"}");

    review = review(f, packageId);
    JsonNode remediation = review.get("remediation").get(0);
    assertEquals("RISK_ACCEPTED", remediation.get("status").asText());
    assertTrue(remediation.get("riskAcceptedByDecision").asBoolean());
    assertFalse(remediation.get("closedByDecision").asBoolean());
    assertFalse(remediation.get("overdue").asBoolean());
    assertEquals(
        "INSUFFICIENT_EVIDENCE", review.get("effectiveness").get("classification").asText());
  }

  @Test
  void reviewReadsMutateNothingAndTenantsAreIsolated() throws Exception {
    Fixture f = fixture();
    String packageId = approvedPackage(f);
    UUID findingId = seedFinding(f, "Approved", "Read-only case");
    String planId = createPlan(f, packageId);
    JsonNode detail =
        addInstruction(
            f,
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix\",\"ownerUserId\":\"" + f.memberId() + "\"}");
    String instructionId = lastInstructionId(detail);
    authorize(f, planId, instructionId);
    execute(f, f.member(), planId, instructionId);

    // Warm-up read, then snapshot every relevant table including audit.
    review(f, packageId);
    Map<String, String> before = snapshot(f.tenantId());
    review(f, packageId);
    ok(
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/overview",
        f.member(),
        f.tenantId(),
        null);
    ok(
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/instructions",
        f.member(),
        f.tenantId(),
        null);
    ok(
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/history?planId=" + planId,
        f.member(),
        f.tenantId(),
        null);
    ok("GET", "/api/v1/outcome-reviews/capabilities", f.member(), f.tenantId(), null);
    assertEquals(before, snapshot(f.tenantId()));

    // Another tenant cannot read the review even knowing every id.
    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String outsider = "or-outsider-" + UUID.randomUUID();
    addUser(outsider, otherTenant, "admin");
    assertStatus(
        404, "GET", "/api/v1/outcome-reviews/packages/" + packageId, outsider, otherTenant, null);
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/overview",
        outsider,
        otherTenant,
        null);
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/instructions",
        outsider,
        otherTenant,
        null);
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-reviews/packages/" + packageId + "/history?planId=" + planId,
        outsider,
        otherTenant,
        null);
    // Unknown package and a plan of another package are the same indistinguishable 404.
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-reviews/packages/" + UUID.randomUUID(),
        f.member(),
        f.tenantId(),
        null);
    String otherPackage = approvedPackage(f);
    JsonNode error =
        assertStatus(
            404,
            "GET",
            "/api/v1/outcome-reviews/packages/" + otherPackage + "/history?planId=" + planId,
            f.member(),
            f.tenantId(),
            null);
    assertEquals("EXECUTION_PLAN_NOT_FOUND", error.get("code").asText());
    // Error shape is exactly {code, message}.
    assertEquals(2, error.size());
    assertTrue(error.has("code") && error.has("message"));
  }
}
