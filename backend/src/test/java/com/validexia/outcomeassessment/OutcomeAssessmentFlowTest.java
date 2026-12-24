package com.validexia.outcomeassessment;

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
import java.util.LinkedHashMap;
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
 * End-to-end outcome evidence capture and independent effectiveness review flows (M3.21):
 * eligibility binds the exact approved package version and execution plan with explicit scope ids;
 * structured observations carry baseline/current sources, M3.12 evidence, and limitations;
 * conclusion-evidence minimums refuse unsupported positive conclusions (instruction success alone
 * is never effectiveness, a failed instruction is never a successful outcome); submitted versions
 * are immutable and corrections are new versions; decisions are independent, reasoned, and
 * stale-source aware; and submitting/approving changes no operational record while the M3.20
 * derived review stays exactly as it was, with assessments displayed separately.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-outcome-assessments"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class OutcomeAssessmentFlowTest {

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
      UUID assessmentId,
      String packageId,
      String planId,
      String remediationInstructionId,
      String remediationPlanId,
      UUID monitoringId,
      String cadenceInstructionId,
      String failedInstructionId) {}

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

  /** Approved package + plan with succeeded remediation/monitoring instructions and one failure. */
  private Fixture fixture() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Outcome Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "oa-owner-" + suffix;
    String adminA = "oa-admin-a-" + suffix;
    String adminB = "oa-admin-b-" + suffix;
    String member = "oa-member-" + suffix;
    String member2 = "oa-member2-" + suffix;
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
                    "{\"name\":\"Vendor A\",\"code\":\"VND-OA-"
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
                    "{\"name\":\"Hyperscale Cloud\",\"partyType\":\"CLOUD_INFRASTRUCTURE_PROVIDER\"}")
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
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status) VALUES (?, ?, ?, 'Missing', 'High',"
            + " 'Missing MFA evidence', 'x', 'Approved')",
        findingId,
        tenantId,
        assessmentId);

    // Package: member prepares, adminA approves preparation.
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages",
            member,
            tenantId,
            "{\"title\":\"Cloud concentration preparation\",\"description\":null,\"scenarios\":["
                + "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
                + vendorId
                + "\"},{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\""
                + entityId
                + "\"}],\"ownerUserId\":\""
                + memberId
                + "\",\"reviewerUserId\":\""
                + adminAId
                + "\"}");
    String packageId = detail.get("decisionPackage").get("id").asText();
    JsonNode pkg = detail.get("decisionPackage");
    detail =
        ok(
            "PATCH",
            "/api/v1/scenario-decision-packages/" + packageId,
            member,
            tenantId,
            "{\"expectedVersion\":"
                + pkg.get("version").asInt()
                + ",\"title\":\"Cloud concentration preparation\",\"description\":null,"
                + "\"ownerUserId\":\""
                + memberId
                + "\",\"reviewerUserId\":\""
                + adminAId
                + "\",\"proposedDisposition\":\"PREPARE_REMEDIATION\","
                + "\"summary\":\"Two scenarios share one cloud dependency.\","
                + "\"observations\":\"Shared cloud dependency across scenarios.\","
                + "\"limitationsAcknowledged\":true,"
                + "\"nextSteps\":\"Prepare remediation and monitoring follow-through.\","
                + "\"rationale\":\"Preparation is proportionate.\"}");
    pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/submit",
            member,
            tenantId,
            "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
    pkg = detail.get("decisionPackage");
    detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            adminA,
            tenantId,
            "{\"expectedVersion\":"
                + pkg.get("version").asInt()
                + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"Independent review.\"}");
    assertEquals("APPROVED", detail.get("decisionPackage").get("status").asText());

    String planId =
        ok(
                "POST",
                "/api/v1/scenario-execution-plans",
                member,
                tenantId,
                "{\"packageId\":\"" + packageId + "\"}")
            .get("plan")
            .get("id")
            .asText();

    // Succeeded remediation-plan creation.
    JsonNode planDetail =
        addInstruction(
            tenantId,
            member,
            planId,
            "REMEDIATION_PLAN_CREATE",
            findingId,
            "{\"title\":\"Fix MFA\",\"ownerUserId\":\"" + memberId + "\"}");
    String remediationInstructionId = lastInstructionId(planDetail);
    authorize(tenantId, adminA, planId, remediationInstructionId);
    planDetail = execute(tenantId, member, planId, remediationInstructionId);
    String remediationPlanId = planDetail.get("instructions").get(0).get("resultId").asText();

    // Monitoring record + succeeded cadence change.
    JsonNode record =
        ok(
            "POST",
            "/api/v1/monitoring",
            member,
            tenantId,
            "{\"targetType\":\"VENDOR\",\"targetId\":\""
                + vendorId
                + "\",\"ownerUserId\":\""
                + memberId
                + "\",\"cadence\":\"WEEKLY\",\"notes\":null}");
    UUID monitoringId = UUID.fromString(record.get("id").asText());
    planDetail =
        addInstruction(
            tenantId,
            member,
            planId,
            "MONITORING_CADENCE_CHANGE",
            monitoringId,
            "{\"newCadence\":\"MONTHLY\",\"reason\":\"rotation\"}");
    String cadenceInstructionId = lastInstructionId(planDetail);
    authorize(tenantId, adminA, planId, cadenceInstructionId);
    execute(tenantId, member, planId, cadenceInstructionId);

    // Failed instruction (owner does not exist).
    planDetail =
        addInstruction(
            tenantId,
            member,
            planId,
            "REMEDIATION_OWNER_ASSIGN",
            UUID.fromString(remediationPlanId),
            "{\"newOwnerUserId\":\"" + UUID.randomUUID() + "\",\"reason\":\"bad owner\"}");
    String failedInstructionId = lastInstructionId(planDetail);
    authorize(tenantId, adminA, planId, failedInstructionId);
    execute(tenantId, adminA, planId, failedInstructionId);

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
        assessmentId,
        packageId,
        planId,
        remediationInstructionId,
        remediationPlanId,
        monitoringId,
        cadenceInstructionId,
        failedInstructionId);
  }

  private JsonNode addInstruction(
      UUID tenantId, String subject, String planId, String actionType, UUID targetId, String params)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/" + planId + "/instructions",
        subject,
        tenantId,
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

  private void authorize(UUID tenantId, String subject, String planId, String instructionId)
      throws Exception {
    ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/authorize",
        subject,
        tenantId,
        null);
  }

  private JsonNode execute(UUID tenantId, String subject, String planId, String instructionId)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-execution-plans/"
            + planId
            + "/instructions/"
            + instructionId
            + "/execute",
        subject,
        tenantId,
        null);
  }

  private String uploadDocument(Fixture f, String name, String text) throws Exception {
    String body =
        mvc.perform(
                multipart("/api/v1/documents")
                    .file(new MockMultipartFile("file", name, "text/plain", text.getBytes()))
                    .header("Authorization", "Bearer " + token(f.member()))
                    .header("X-Tenant-Id", f.tenantId()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).get("id").asText();
  }

  private String effectiveContent(String documentId) {
    return "{\"observedClassification\":\"POSITIVE_CHANGE_OBSERVED\","
        + "\"observedExplanation\":\"MFA now enforced for admins\","
        + "\"baseline\":{\"available\":true,\"description\":\"MFA not enforced\","
        + "\"sourceType\":\"MANUAL_OBSERVATION\",\"sourceLabel\":\"assessment notes\","
        + "\"observedDate\":\"2026-12-01\"},"
        + "\"current\":{\"available\":true,\"description\":\"MFA enforced for all admins\","
        + "\"sourceType\":\"DOCUMENT\",\"sourceId\":\""
        + documentId
        + "\",\"sourceLabel\":\"vendor letter\",\"observedDate\":\"2026-12-20\"},"
        + "\"comparisonSupported\":true,"
        + "\"evidenceNotes\":[{\"documentId\":\""
        + documentId
        + "\",\"source\":\"vendor letter\",\"why\":\"documents MFA enforcement\"}],"
        + "\"limitations\":[\"EXTERNAL_FACTORS\"],"
        + "\"limitationNote\":\"other changes happened in parallel\","
        + "\"conclusion\":\"EFFECTIVE\","
        + "\"conclusionExplanation\":\"documented positive change with evidence\"}";
  }

  private JsonNode createAssessment(
      Fixture f, String subject, String scopeType, String scopeRefs, String content)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/outcome-assessments",
        subject,
        f.tenantId(),
        "{\"packageId\":\""
            + f.packageId()
            + "\",\"executionPlanId\":\""
            + f.planId()
            + "\",\"scopeType\":\""
            + scopeType
            + "\",\"scopeRefs\":"
            + scopeRefs
            + ",\"content\":"
            + content
            + "}");
  }

  private String instructionScope(String instructionId) {
    return "[{\"type\":\"INSTRUCTION\",\"id\":\"" + instructionId + "\"}]";
  }

  private void linkEvidence(Fixture f, String documentId, String assessmentId) throws Exception {
    ok(
        "POST",
        "/api/v1/documents/" + documentId + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"targetType\":\"OUTCOME_ASSESSMENT\",\"targetId\":\"" + assessmentId + "\"}");
  }

  private JsonNode submit(Fixture f, String subject, JsonNode detail) throws Exception {
    JsonNode assessment = detail.get("assessment");
    return ok(
        "POST",
        "/api/v1/outcome-assessments/" + assessment.get("id").asText() + "/submit",
        subject,
        f.tenantId(),
        "{\"expectedVersion\":" + assessment.get("version").asInt() + "}");
  }

  /** Row/state hash per operational table, for the no-operational-change proof. */
  private String comparisonJson() {
    return "{\"newInformation\":\"a second vendor letter arrived\","
        + "\"changed\":\"MFA now covers contractors too\","
        + "\"unchanged\":\"admin coverage unchanged\","
        + "\"unknown\":\"whether contractors actually enrol\","
        + "\"justification\":\"the new letter covers a population the parent did not\"}";
  }

  private String followUpContent(String documentId) {
    String base = effectiveContent(documentId);
    return base.substring(0, base.length() - 1) + ",\"comparison\":" + comparisonJson() + "}";
  }

  private JsonNode decide(
      Fixture f, String subject, String assessmentId, int version, String type, String reason)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
        subject,
        f.tenantId(),
        "{\"submissionVersion\":"
            + version
            + ",\"decisionType\":\""
            + type
            + "\",\"reason\":"
            + (reason == null ? "null" : "\"" + reason + "\"")
            + "}");
  }

  private JsonNode approvedParent(Fixture f, String documentId) throws Exception {
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.remediationInstructionId()),
            effectiveContent(documentId));
    String assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    detail = submit(f, f.member(), detail);
    return decide(f, f.adminB(), assessmentId, 1, "APPROVED", "Evidence supports it.");
  }

  private JsonNode createFollowUp(
      Fixture f, String subject, String parentId, String trigger, String reason, String sources)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        subject,
        f.tenantId(),
        "{\"followUpTrigger\":\""
            + trigger
            + "\",\"followUpReason\":\""
            + reason
            + "\",\"followUpSourceRefs\":"
            + sources
            + ",\"content\":{}}");
  }

  private JsonNode updateFollowUpDraft(Fixture f, JsonNode detail, String content)
      throws Exception {
    JsonNode assessment = detail.get("assessment");
    return ok(
        "PATCH",
        "/api/v1/outcome-assessments/" + assessment.get("id").asText(),
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + assessment.get("version").asInt()
            + ",\"scopeType\":\""
            + assessment.get("scopeType").asText()
            + "\",\"scopeRefs\":"
            + assessment.get("scopeRefs").toString()
            + ",\"content\":"
            + content
            + "}");
  }

  private Map<String, String> operationalSnapshot(UUID tenantId) {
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
      "assessment_findings"
    };
    Map<String, String> hashes = new LinkedHashMap<>();
    for (String table : tables) {
      hashes.put(
          table,
          admin.queryForObject(
              "SELECT md5(coalesce(string_agg(md5(t::text), ',' ORDER BY md5(t::text)), ''))"
                  + " FROM public."
                  + table
                  + " t WHERE t.tenant_id = ?",
              String.class,
              tenantId));
    }
    return hashes;
  }

  @Test
  void effectiveAssessmentIsIndependentlyReviewedAndChangesNothingOperational() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "mfa-letter.txt", "MFA enabled for all admins");
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.remediationInstructionId()),
            effectiveContent(documentId));
    String assessmentId = detail.get("assessment").get("id").asText();
    assertEquals("DRAFT", detail.get("assessment").get("status").asText());
    assertEquals("NOT_ESTABLISHED", detail.get("assessment").get("causalAttribution").asText());
    assertEquals(1, detail.get("assessment").get("approvedSubmissionVersion").asInt());
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    assertEquals(1, detail.get("evidence").size());
    assertTrue(detail.get("evidence").get(0).get("available").asBoolean());

    Map<String, String> before = operationalSnapshot(f.tenantId());
    JsonNode reviewBefore =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + f.packageId(),
            f.member(),
            f.tenantId(),
            null);
    String derivedBefore = reviewBefore.get("effectiveness").toString();
    String executionBefore = reviewBefore.get("executionSummary").toString();

    detail = submit(f, f.member(), detail);
    assertEquals("SUBMITTED", detail.get("assessment").get("status").asText());
    assertEquals(1, detail.get("versions").size());
    assertEquals("EFFECTIVE", detail.get("versions").get(0).get("conclusion").asText());
    assertEquals(
        documentId,
        detail.get("versions").get(0).get("evidenceRefs").get(0).get("documentId").asText());

    // Reviewer queue shows the pending assessment with its proposed conclusion.
    JsonNode queue =
        ok(
            "GET",
            "/api/v1/outcome-assessments?status=SUBMITTED&packageId=" + f.packageId(),
            f.adminB(),
            f.tenantId(),
            null);
    assertEquals(1, queue.get("total").asInt());
    assertEquals("EFFECTIVE", queue.get("items").get(0).get("conclusion").asText());
    assertEquals(
        f.memberId().toString(), queue.get("items").get(0).get("submittedByUserId").asText());

    // Independent manager approves the exact version.
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":\"Evidence supports"
                + " the conclusion.\"}");
    assertEquals("APPROVED", detail.get("assessment").get("status").asText());
    assertEquals(1, detail.get("decisions").size());
    assertEquals(
        f.adminBId().toString(), detail.get("decisions").get(0).get("decidedByUserId").asText());

    // No operational record changed; derived M3.20 semantics are untouched.
    assertEquals(before, operationalSnapshot(f.tenantId()));
    JsonNode review =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + f.packageId(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(derivedBefore, review.get("effectiveness").toString());
    assertEquals(executionBefore, review.get("executionSummary").toString());
    assertEquals(
        "INSUFFICIENT_EVIDENCE", review.get("effectiveness").get("classification").asText());
    // The approved human conclusion is displayed separately.
    assertEquals(1, review.get("assessments").size());
    JsonNode summary = review.get("assessments").get(0);
    assertEquals("APPROVED", summary.get("status").asText());
    assertEquals("EFFECTIVE", summary.get("proposedConclusion").asText());
    assertEquals("EFFECTIVE", summary.get("approvedConclusion").asText());
    assertEquals(f.adminBId().toString(), summary.get("reviewerUserId").asText());
    assertEquals("NOT_ESTABLISHED", summary.get("causalAttribution").asText());
    assertTrue(summary.get("limitations").toString().contains("EXTERNAL_FACTORS"));
    assertFalse(review.toString().contains("storageKey"));
  }

  @Test
  void eligibilityRequiresExactApprovedVersionPlanAndExplicitLinkedScope() throws Exception {
    Fixture f = fixture();
    // Scope instruction that is not in this plan (random id): refused, no text matching.
    JsonNode error =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments",
            f.member(),
            f.tenantId(),
            "{\"packageId\":\""
                + f.packageId()
                + "\",\"executionPlanId\":\""
                + f.planId()
                + "\",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
                + instructionScope(UUID.randomUUID().toString())
                + ",\"content\":{}}");
    assertTrue(
        error.get("message").asText().contains("not found in this execution plan"),
        error.toString());
    // Remediation outcome not explicitly linked to the plan.
    UUID unlinkedFinding = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status) VALUES (?, ?, ?, 'Missing', 'Low',"
            + " 'Other finding', 'x', 'Approved')",
        unlinkedFinding,
        f.tenantId(),
        f.assessmentId());
    JsonNode unlinkedPlan =
        ok(
            "POST",
            "/api/v1/remediation/plans",
            f.member(),
            f.tenantId(),
            "{\"findingId\":\""
                + unlinkedFinding
                + "\",\"title\":\"Unlinked\",\"description\":null,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"dueDate\":null}");
    error =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments",
            f.member(),
            f.tenantId(),
            "{\"packageId\":\""
                + f.packageId()
                + "\",\"executionPlanId\":\""
                + f.planId()
                + "\",\"scopeType\":\"REMEDIATION_OUTCOME\",\"scopeRefs\":[{\"type\":"
                + "\"REMEDIATION_PLAN\",\"id\":\""
                + unlinkedPlan.get("id").asText()
                + "\"}],\"content\":{}}");
    assertTrue(error.get("message").asText().contains("not explicitly linked"), error.toString());
    // Plan of another package: create a second approved package is heavy; use a random plan id.
    error =
        assertStatus(
            404,
            "POST",
            "/api/v1/outcome-assessments",
            f.member(),
            f.tenantId(),
            "{\"packageId\":\""
                + f.packageId()
                + "\",\"executionPlanId\":\""
                + UUID.randomUUID()
                + "\",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
                + instructionScope(f.remediationInstructionId())
                + ",\"content\":{}}");
    assertTrue(
        error.get("message").asText().contains("execution plan not found"), error.toString());
    // Cross-tenant assessment id is the same 404 as missing.
    Fixture other = fixture();
    JsonNode detail =
        createAssessment(
            f, f.member(), "INSTRUCTION", instructionScope(f.remediationInstructionId()), "{}");
    String assessmentId = detail.get("assessment").get("id").asText();
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-assessments/" + assessmentId,
        other.member(),
        other.tenantId(),
        null);
    // Cross-tenant evidence document cannot be linked.
    String foreignDocument = uploadDocument(other, "foreign.txt", "foreign");
    assertStatus(
        404,
        "POST",
        "/api/v1/documents/" + foreignDocument + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"targetType\":\"OUTCOME_ASSESSMENT\",\"targetId\":\"" + assessmentId + "\"}");
  }

  @Test
  void unsupportedPositiveConclusionsAreRefusedNeverDowngraded() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    // EFFECTIVE with no evidence note/link.
    String noEvidence =
        effectiveContent(documentId)
            .replace(
                "\"evidenceNotes\":[{\"documentId\":\""
                    + documentId
                    + "\",\"source\":\"vendor letter\",\"why\":\"documents MFA enforcement\"}]",
                "\"evidenceNotes\":[]");
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.remediationInstructionId()),
            noEvidence);
    JsonNode error =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments/"
                + detail.get("assessment").get("id").asText()
                + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":1}");
    assertTrue(error.get("message").asText().contains("evidence"), error.toString());
    // Still a draft with the proposed conclusion intact: refused, not downgraded.
    detail =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + detail.get("assessment").get("id").asText(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals("DRAFT", detail.get("assessment").get("status").asText());
    assertEquals("EFFECTIVE", detail.get("assessment").get("conclusion").asText());

    // Instruction success alone: no baseline -> positive conclusion refused.
    String noBaseline =
        effectiveContent(documentId)
            .replace(
                "\"baseline\":{\"available\":true,\"description\":\"MFA not enforced\","
                    + "\"sourceType\":\"MANUAL_OBSERVATION\",\"sourceLabel\":\"assessment notes\","
                    + "\"observedDate\":\"2026-12-01\"}",
                "\"baseline\":{\"available\":false,\"description\":\"no baseline recorded\","
                    + "\"sourceType\":\"NONE\"}")
            .replace("\"comparisonSupported\":true", "\"comparisonSupported\":false")
            .replace(
                "\"limitations\":[\"EXTERNAL_FACTORS\"]", "\"limitations\":[\"MISSING_BASELINE\"]");
    detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.remediationInstructionId()),
            noBaseline);
    String assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    error =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + detail.get("assessment").get("version").asInt() + "}");
    assertTrue(error.get("message").asText().contains("baseline"), error.toString());

    // Failed instruction can never support a positive conclusion...
    detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.failedInstructionId()),
            effectiveContent(documentId));
    assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    error =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + detail.get("assessment").get("version").asInt() + "}");
    assertTrue(error.get("message").asText().contains("failed or unexecuted"), error.toString());

    // ...but a failure assessment (NOT_EFFECTIVE) over it is allowed.
    String failureContent =
        "{\"observedClassification\":\"NO_CHANGE_OBSERVED\","
            + "\"observedExplanation\":\"owner assignment failed; nothing changed\","
            + "\"baseline\":{\"available\":false,\"description\":\"not recorded\","
            + "\"sourceType\":\"NONE\"},"
            + "\"current\":{\"available\":true,\"description\":\"owner unchanged\","
            + "\"sourceType\":\"DOCUMENT\",\"sourceId\":\""
            + documentId
            + "\",\"observedDate\":\"2026-12-20\"},"
            + "\"comparisonSupported\":false,"
            + "\"evidenceNotes\":[{\"documentId\":\""
            + documentId
            + "\",\"source\":\"execution history\",\"why\":\"records the failure\"}],"
            + "\"limitations\":[\"MISSING_BASELINE\"],"
            + "\"conclusion\":\"NOT_EFFECTIVE\","
            + "\"conclusionExplanation\":\"the action failed and no change occurred\"}";
    detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.failedInstructionId()),
            failureContent);
    assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    detail = submit(f, f.member(), detail);
    assertEquals("SUBMITTED", detail.get("assessment").get("status").asText());
    assertEquals("NOT_EFFECTIVE", detail.get("assessment").get("conclusion").asText());

    // Causal attribution and score-like fields are refused at the boundary.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments",
        f.member(),
        f.tenantId(),
        "{\"packageId\":\""
            + f.packageId()
            + "\",\"executionPlanId\":\""
            + f.planId()
            + "\",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
            + instructionScope(f.remediationInstructionId())
            + ",\"content\":{\"causalAttribution\":\"ESTABLISHED\"}}");
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments",
        f.member(),
        f.tenantId(),
        "{\"packageId\":\""
            + f.packageId()
            + "\",\"executionPlanId\":\""
            + f.planId()
            + "\",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
            + instructionScope(f.remediationInstructionId())
            + ",\"content\":{\"effectivenessScore\":90}}");
  }

  @Test
  void lifecycleImmutabilityChangesRequestedAndSupersedingCorrection() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "REMEDIATION_OUTCOME",
            "[{\"type\":\"REMEDIATION_PLAN\",\"id\":\"" + f.remediationPlanId() + "\"}]",
            effectiveContent(documentId));
    String assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    detail = submit(f, f.member(), detail);
    int submittedVersion = detail.get("assessment").get("version").asInt();

    // Submitted content cannot be edited; evidence cannot change either.
    assertStatus(
        400,
        "PATCH",
        "/api/v1/outcome-assessments/" + assessmentId,
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + submittedVersion
            + ",\"scopeType\":\"REMEDIATION_OUTCOME\",\"scopeRefs\":[{\"type\":"
            + "\"REMEDIATION_PLAN\",\"id\":\""
            + f.remediationPlanId()
            + "\"}],\"content\":"
            + effectiveContent(documentId)
            + "}");
    String secondDocument = uploadDocument(f, "second.txt", "more");
    assertStatus(
        400,
        "POST",
        "/api/v1/documents/" + secondDocument + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"targetType\":\"OUTCOME_ASSESSMENT\",\"targetId\":\"" + assessmentId + "\"}");

    // Changes requested requires a reason; then revise -> edit -> resubmit as version 2.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"submissionVersion\":1,\"decisionType\":\"CHANGES_REQUESTED\",\"reason\":null}");
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"CHANGES_REQUESTED\","
                + "\"reason\":\"Record the remaining gap.\"}");
    assertEquals("CHANGES_REQUESTED", detail.get("assessment").get("status").asText());
    // The decided version cannot be decided again.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
        f.owner(),
        f.tenantId(),
        "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/revise",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + detail.get("assessment").get("version").asInt() + "}");
    assertEquals("DRAFT", detail.get("assessment").get("status").asText());
    String partialContent =
        effectiveContent(documentId)
            .replace("\"conclusion\":\"EFFECTIVE\"", "\"conclusion\":\"PARTIALLY_EFFECTIVE\"")
            .replace(
                "\"conclusionExplanation\":\"documented positive change with evidence\"",
                "\"conclusionExplanation\":\"improved but incomplete\","
                    + "\"remainingGap\":\"legacy admins not yet covered\"");
    detail =
        ok(
            "PATCH",
            "/api/v1/outcome-assessments/" + assessmentId,
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + detail.get("assessment").get("version").asInt()
                + ",\"scopeType\":\"REMEDIATION_OUTCOME\",\"scopeRefs\":[{\"type\":"
                + "\"REMEDIATION_PLAN\",\"id\":\""
                + f.remediationPlanId()
                + "\"}],\"content\":"
                + partialContent
                + "}");
    detail = submit(f, f.member(), detail);
    assertEquals(2, detail.get("assessment").get("submissionVersion").asInt());
    assertEquals(2, detail.get("versions").size());
    assertEquals("EFFECTIVE", detail.get("versions").get(0).get("conclusion").asText());
    assertEquals("PARTIALLY_EFFECTIVE", detail.get("versions").get(1).get("conclusion").asText());
    // Wrong-version decision is refused; exact version approves.
    assertStatus(
        409,
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":2,\"decisionType\":\"APPROVED\",\"reason\":\"Gap recorded.\"}");
    assertEquals("APPROVED", detail.get("assessment").get("status").asText());
    assertEquals(2, detail.get("decisions").size());

    // Approved is immutable; correction is a new assessment referencing the earlier one.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/withdraw",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":" + detail.get("assessment").get("version").asInt() + "}");
    JsonNode correction =
        ok(
            "POST",
            "/api/v1/outcome-assessments",
            f.member(),
            f.tenantId(),
            "{\"packageId\":\""
                + f.packageId()
                + "\",\"executionPlanId\":\""
                + f.planId()
                + "\",\"scopeType\":\"REMEDIATION_OUTCOME\",\"scopeRefs\":[{\"type\":"
                + "\"REMEDIATION_PLAN\",\"id\":\""
                + f.remediationPlanId()
                + "\"}],\"content\":{},\"supersedesAssessmentId\":\""
                + assessmentId
                + "\"}");
    assertEquals(assessmentId, correction.get("assessment").get("supersedesAssessmentId").asText());
    // Withdrawal of a draft works and is terminal.
    String correctionId = correction.get("assessment").get("id").asText();
    correction =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + correctionId + "/withdraw",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + correction.get("assessment").get("version").asInt() + "}");
    assertEquals("WITHDRAWN", correction.get("assessment").get("status").asText());
  }

  @Test
  void decisionIndependenceAndRoleGate() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    // Admin assessor: self-decision blocked even for a manager.
    JsonNode detail =
        createAssessment(
            f,
            f.adminA(),
            "MONITORING_OUTCOME",
            "[{\"type\":\"MONITORING_RECORD\",\"id\":\"" + f.monitoringId() + "\"}]",
            effectiveContent(documentId));
    String assessmentId = detail.get("assessment").get("id").asText();
    ok(
        "POST",
        "/api/v1/documents/" + documentId + "/evidence-links",
        f.adminA(),
        f.tenantId(),
        "{\"targetType\":\"OUTCOME_ASSESSMENT\",\"targetId\":\"" + assessmentId + "\"}");
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.adminA(), f.tenantId(), null);
    detail = submit(f, f.adminA(), detail);
    JsonNode error =
        assertStatus(
            403,
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    assertEquals("SELF_DECISION_NOT_ALLOWED", error.get("code").asText());
    // A member cannot decide at all.
    assertStatus(
        403,
        "POST",
        "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
        f.member(),
        f.tenantId(),
        "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    // Another manager rejects with a reason; rejected is not an approved conclusion in M3.20.
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"REJECTED\","
                + "\"reason\":\"Baseline source is not credible.\"}");
    assertEquals("REJECTED", detail.get("assessment").get("status").asText());
    JsonNode review =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + f.packageId(),
            f.member(),
            f.tenantId(),
            null);
    JsonNode summary = review.get("assessments").get(0);
    assertEquals("REJECTED", summary.get("status").asText());
    assertTrue(summary.get("approvedConclusion").isNull());
    assertEquals("EFFECTIVE", summary.get("proposedConclusion").asText());
    // Decision history is tenant-wide and append-only.
    JsonNode history =
        ok("GET", "/api/v1/outcome-assessments/decisions", f.member(), f.tenantId(), null);
    assertEquals(1, history.get("total").asInt());
    assertEquals("REJECTED", history.get("items").get(0).get("decisionType").asText());
  }

  @Test
  void staleSourcesRefuseDecisionPreserveAttemptAndRecoverByCorrectedVersion() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "REMEDIATION_OUTCOME",
            "[{\"type\":\"REMEDIATION_PLAN\",\"id\":\"" + f.remediationPlanId() + "\"}]",
            effectiveContent(documentId));
    String assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    detail = submit(f, f.member(), detail);

    // Material source change: the remediation plan moves after submission.
    JsonNode remediation =
        ok(
            "GET",
            "/api/v1/remediation/plans/" + f.remediationPlanId(),
            f.member(),
            f.tenantId(),
            null);
    ok(
        "PATCH",
        "/api/v1/remediation/plans/" + f.remediationPlanId(),
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + remediation.get("plan").get("version").asInt()
            + ",\"title\":\"Fix MFA\",\"description\":null,\"ownerUserId\":\""
            + f.memberId()
            + "\",\"dueDate\":null,\"status\":\"IN_PROGRESS\",\"reason\":null}");

    JsonNode error =
        assertStatus(
            409,
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    assertEquals("STALE_ASSESSMENT", error.get("code").asText());
    assertTrue(error.get("message").asText().contains("corrected version"), error.toString());
    // Submitted version stands; the attempt is preserved in the audit trail.
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    assertEquals("SUBMITTED", detail.get("assessment").get("status").asText());
    assertEquals(1, detail.get("versions").size());
    assertEquals(0, detail.get("decisions").size());
    Integer attempts =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'OUTCOME_ASSESSMENT_DECISION_STALE_ATTEMPT'",
            Integer.class,
            f.tenantId().toString());
    assertEquals(1, attempts);

    // Corrected version: revise (stale), resubmit, approve.
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/revise",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + detail.get("assessment").get("version").asInt() + "}");
    detail = submit(f, f.member(), detail);
    assertEquals(2, detail.get("assessment").get("submissionVersion").asInt());
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"submissionVersion\":2,\"decisionType\":\"APPROVED\",\"reason\":\"Current.\"}");
    assertEquals("APPROVED", detail.get("assessment").get("status").asText());
  }

  @Test
  void groupScopeInconclusiveAndEvidenceReuse() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "shared evidence");
    String inconclusive =
        "{\"observedClassification\":\"OUTCOME_UNCLEAR\","
            + "\"observedExplanation\":\"records conflict\","
            + "\"baseline\":{\"available\":false,\"description\":\"not recorded\","
            + "\"sourceType\":\"NONE\"},"
            + "\"current\":{\"available\":true,\"description\":\"mixed signals\","
            + "\"sourceType\":\"DOCUMENT\",\"sourceId\":\""
            + documentId
            + "\",\"observedDate\":\"2026-12-20\"},"
            + "\"comparisonSupported\":false,"
            + "\"evidenceNotes\":[{\"documentId\":\""
            + documentId
            + "\",\"source\":\"vendor letter\",\"why\":\"one of the conflicting records\"}],"
            + "\"limitations\":[\"MISSING_BASELINE\",\"CONFLICTING_EVIDENCE\"],"
            + "\"conclusion\":\"INCONCLUSIVE\","
            + "\"conclusionExplanation\":\"cannot establish the change\"}";
    JsonNode detail =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION_GROUP",
            "[{\"type\":\"INSTRUCTION\",\"id\":\""
                + f.remediationInstructionId()
                + "\"},{\"type\":\"INSTRUCTION\",\"id\":\""
                + f.cadenceInstructionId()
                + "\"}]",
            inconclusive);
    String assessmentId = detail.get("assessment").get("id").asText();
    linkEvidence(f, documentId, assessmentId);
    detail =
        ok("GET", "/api/v1/outcome-assessments/" + assessmentId, f.member(), f.tenantId(), null);
    detail = submit(f, f.member(), detail);
    assertEquals("INCONCLUSIVE", detail.get("assessment").get("conclusion").asText());
    detail =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + assessmentId + "/decisions",
            f.owner(),
            f.tenantId(),
            "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\","
                + "\"reason\":\"Honest inconclusive assessment.\"}");
    assertEquals("APPROVED", detail.get("assessment").get("status").asText());

    // The same document supports a second assessment through its own link; no copy is made.
    JsonNode second =
        createAssessment(
            f,
            f.member2(),
            "INSTRUCTION",
            instructionScope(f.cadenceInstructionId()),
            effectiveContent(documentId));
    String secondId = second.get("assessment").get("id").asText();
    ok(
        "POST",
        "/api/v1/documents/" + documentId + "/evidence-links",
        f.member2(),
        f.tenantId(),
        "{\"targetType\":\"OUTCOME_ASSESSMENT\",\"targetId\":\"" + secondId + "\"}");
    Integer documents =
        admin.queryForObject(
            "SELECT count(*) FROM public.documents WHERE tenant_id = ? AND id = ?::uuid",
            Integer.class,
            f.tenantId(),
            documentId);
    assertEquals(1, documents);
    Integer links =
        admin.queryForObject(
            "SELECT count(*) FROM public.document_evidence_links WHERE tenant_id = ?"
                + " AND document_id = ?::uuid AND target_type = 'OUTCOME_ASSESSMENT'"
                + " AND unlinked_at IS NULL",
            Integer.class,
            f.tenantId(),
            documentId);
    assertEquals(2, links);
  }

  @Test
  void followUpReassessmentPreservesParentAndLabelsLineage() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled for admins");
    String secondDocument = uploadDocument(f, "letter2.txt", "MFA extended to contractors");
    JsonNode parent = approvedParent(f, documentId);
    String parentId = parent.get("assessment").get("id").asText();

    JsonNode eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + parentId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertTrue(eligibility.get("eligible").asBoolean());
    assertEquals(1, eligibility.get("parentSubmissionVersion").asInt());

    // Evidence triggers must identify a source record.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        f.member(),
        f.tenantId(),
        "{\"followUpTrigger\":\"NEW_EVIDENCE\",\"followUpReason\":\"new letter\","
            + "\"followUpSourceRefs\":[],\"content\":{}}");

    JsonNode child =
        createFollowUp(
            f,
            f.member(),
            parentId,
            "NEW_EVIDENCE",
            "a second vendor letter covers contractors",
            "[{\"type\":\"DOCUMENT\",\"id\":\"" + secondDocument + "\"}]");
    String childId = child.get("assessment").get("id").asText();
    assertEquals(parentId, child.get("assessment").get("parentAssessmentId").asText());
    assertEquals(1, child.get("assessment").get("parentSubmissionVersion").asInt());
    assertEquals("NEW_EVIDENCE", child.get("assessment").get("followUpTrigger").asText());
    assertEquals("DRAFT", child.get("assessment").get("status").asText());
    assertEquals("NOT_ESTABLISHED", child.get("assessment").get("causalAttribution").asText());
    // Scope/context inherited exactly; evidence deliberately not auto-copied.
    assertEquals(
        parent.get("assessment").get("scopeRefs").toString(),
        child.get("assessment").get("scopeRefs").toString());
    assertEquals(0, child.get("evidence").size());
    assertEquals(parentId, child.get("parent").get("parent").get("id").asText());
    assertEquals("EFFECTIVE", child.get("parent").get("pinnedVersion").get("conclusion").asText());
    assertEquals(
        "APPROVED", child.get("parent").get("pinnedDecision").get("decisionType").asText());

    // Parent is untouched by the follow-up's existence.
    JsonNode parentAfter =
        ok("GET", "/api/v1/outcome-assessments/" + parentId, f.member(), f.tenantId(), null);
    assertEquals("APPROVED", parentAfter.get("assessment").get("status").asText());
    assertEquals(1, parentAfter.get("versions").size());
    assertEquals(1, parentAfter.get("decisions").size());
    assertEquals(1, parentAfter.get("evidence").size());
    assertEquals(1, parentAfter.get("assessment").get("followUpCount").asInt());

    // Scope cannot drift from the parent.
    assertStatus(
        400,
        "PATCH",
        "/api/v1/outcome-assessments/" + childId,
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + child.get("assessment").get("version").asInt()
            + ",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
            + instructionScope(f.cadenceInstructionId())
            + ",\"content\":{}}");

    // Submission without the structured comparison is refused.
    child = updateFollowUpDraft(f, child, effectiveContent(secondDocument));
    linkEvidence(f, secondDocument, childId);
    child = ok("GET", "/api/v1/outcome-assessments/" + childId, f.member(), f.tenantId(), null);
    JsonNode refused =
        assertStatus(
            400,
            "POST",
            "/api/v1/outcome-assessments/" + childId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + child.get("assessment").get("version").asInt() + "}");
    assertTrue(refused.toString().contains("comparison"), refused.toString());

    // Deliberately retain the parent document and add the new one.
    String bothNotes =
        followUpContent(secondDocument)
            .replace(
                "[{\"documentId\":\"" + secondDocument + "\"",
                "[{\"documentId\":\""
                    + documentId
                    + "\",\"source\":\"vendor letter\","
                    + "\"why\":\"retained parent evidence\"},{\"documentId\":\""
                    + secondDocument
                    + "\"");
    child = updateFollowUpDraft(f, child, bothNotes);
    linkEvidence(f, documentId, childId);
    child = ok("GET", "/api/v1/outcome-assessments/" + childId, f.member(), f.tenantId(), null);
    assertEquals(1, child.get("evidenceComparison").get("retainedDocumentIds").size());
    assertEquals(1, child.get("evidenceComparison").get("addedDocumentIds").size());
    assertEquals(
        secondDocument, child.get("evidenceComparison").get("addedDocumentIds").get(0).asText());
    assertEquals(0, child.get("evidenceComparison").get("notRetainedDocumentIds").size());

    child = submit(f, f.member(), child);
    assertEquals("SUBMITTED", child.get("assessment").get("status").asText());

    // Pending follow-up: latest approved is still the parent.
    JsonNode lineage =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + childId + "/lineage",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(parentId, lineage.get("latestApprovedAssessmentId").asText());
    assertEquals(childId, lineage.get("latestSubmittedAssessmentId").asText());
    assertTrue(lineage.get("previousApprovedAssessmentId").isNull());
    assertEquals(childId, lineage.get("pendingAssessmentIds").get(0).asText());
    JsonNode review =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + f.packageId(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(
        parentId, review.get("assessmentLineage").get("latestApprovedAssessmentId").asText());
    assertEquals(
        childId, review.get("assessmentLineage").get("pendingAssessmentIds").get(0).asText());

    // Self-decision blocked; independent manager approves the follow-up.
    assertStatus(
        403,
        "POST",
        "/api/v1/outcome-assessments/" + childId + "/decisions",
        f.member(),
        f.tenantId(),
        "{\"submissionVersion\":1,\"decisionType\":\"APPROVED\",\"reason\":null}");
    child = decide(f, f.adminA(), childId, 1, "APPROVED", "Comparison and evidence support it.");
    assertEquals("APPROVED", child.get("assessment").get("status").asText());

    lineage =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + parentId + "/lineage",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(childId, lineage.get("latestApprovedAssessmentId").asText());
    assertEquals(parentId, lineage.get("previousApprovedAssessmentId").asText());
    assertEquals(0, lineage.get("pendingAssessmentIds").size());

    // M3.20 shows lineage; derived semantics unchanged; parent approval preserved.
    review =
        ok(
            "GET",
            "/api/v1/outcome-reviews/packages/" + f.packageId(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(
        childId, review.get("assessmentLineage").get("latestApprovedAssessmentId").asText());
    assertEquals(
        parentId, review.get("assessmentLineage").get("previousApprovedAssessmentId").asText());
    boolean childSummarySeen = false;
    for (JsonNode summary : review.get("assessments")) {
      if (childId.equals(summary.get("id").asText())) {
        childSummarySeen = true;
        assertEquals(parentId, summary.get("parentAssessmentId").asText());
        assertEquals("NEW_EVIDENCE", summary.get("followUpTrigger").asText());
        assertEquals(1, summary.get("evidenceAddedCount").asInt());
        assertEquals("EFFECTIVE", summary.get("approvedConclusion").asText());
      }
      if (parentId.equals(summary.get("id").asText())) {
        assertEquals("EFFECTIVE", summary.get("approvedConclusion").asText());
      }
    }
    assertTrue(childSummarySeen);
  }

  @Test
  void followUpEligibilityAndRejectedChangesRequestedParents() throws Exception {
    Fixture f = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    // Draft parent: ineligible.
    JsonNode draft =
        createAssessment(
            f,
            f.member(),
            "INSTRUCTION",
            instructionScope(f.remediationInstructionId()),
            effectiveContent(documentId));
    String draftId = draft.get("assessment").get("id").asText();
    JsonNode eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + draftId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertFalse(eligibility.get("eligible").asBoolean());
    assertTrue(eligibility.get("reasons").toString().contains("draft"), eligibility.toString());
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + draftId + "/follow-ups",
        f.member(),
        f.tenantId(),
        "{\"followUpTrigger\":\"OTHER_DOCUMENTED_REASON\",\"followUpReason\":\"why\","
            + "\"followUpSourceRefs\":[],\"content\":{}}");

    // Submitted parent: ineligible until decided; withdrawn: never eligible.
    linkEvidence(f, documentId, draftId);
    draft = ok("GET", "/api/v1/outcome-assessments/" + draftId, f.member(), f.tenantId(), null);
    draft = submit(f, f.member(), draft);
    eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + draftId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertFalse(eligibility.get("eligible").asBoolean());
    assertTrue(
        eligibility.get("reasons").toString().contains("awaiting independent review"),
        eligibility.toString());
    draft =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + draftId + "/withdraw",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + draft.get("assessment").get("version").asInt() + "}");
    eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + draftId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertFalse(eligibility.get("eligible").asBoolean());
    assertTrue(eligibility.get("reasons").toString().contains("withdrawn"), eligibility.toString());

    // Rejected parent: eligible only with explicit meaning; chain continues.
    JsonNode parent = approvedParent(f, documentId);
    String parentId = parent.get("assessment").get("id").asText();
    JsonNode child =
        createFollowUp(
            f,
            f.member(),
            parentId,
            "CONTRADICTORY_EVIDENCE",
            "a contradictory record appeared",
            "[{\"type\":\"DOCUMENT\",\"id\":\"" + documentId + "\"}]");
    String childId = child.get("assessment").get("id").asText();
    child = updateFollowUpDraft(f, child, followUpContent(documentId));
    linkEvidence(f, documentId, childId);
    child = ok("GET", "/api/v1/outcome-assessments/" + childId, f.member(), f.tenantId(), null);
    child = submit(f, f.member(), child);
    child = decide(f, f.adminA(), childId, 1, "REJECTED", "Contradiction not established.");
    assertEquals("REJECTED", child.get("assessment").get("status").asText());
    eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + childId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertTrue(eligibility.get("eligible").asBoolean());
    assertTrue(eligibility.get("reasons").toString().contains("rejected"), eligibility.toString());
    JsonNode grandchild =
        createFollowUp(
            f,
            f.member2(),
            childId,
            "CORRECTION_TO_PRIOR_ASSESSMENT",
            "the rejection showed the comparison was incomplete; correcting it explicitly",
            "[]");
    assertEquals(childId, grandchild.get("assessment").get("parentAssessmentId").asText());
    JsonNode lineage =
        ok(
            "GET",
            "/api/v1/outcome-assessments/"
                + grandchild.get("assessment").get("id").asText()
                + "/lineage",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(3, lineage.get("total").asInt());
    assertEquals(parentId, lineage.get("latestApprovedAssessmentId").asText());

    // Changes-requested follow-up revises into a corrected version and is approved.
    JsonNode second =
        createFollowUp(
            f,
            f.member(),
            parentId,
            "CHANGED_OPERATIONAL_CONDITION",
            "operational condition changed",
            "[{\"type\":\"MANUAL_OBSERVATION\",\"label\":\"weekly review notes\"}]");
    String secondId = second.get("assessment").get("id").asText();
    second = updateFollowUpDraft(f, second, followUpContent(documentId));
    linkEvidence(f, documentId, secondId);
    second = ok("GET", "/api/v1/outcome-assessments/" + secondId, f.member(), f.tenantId(), null);
    second = submit(f, f.member(), second);
    second =
        decide(f, f.adminA(), secondId, 1, "CHANGES_REQUESTED", "Clarify the unknown population.");
    eligibility =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + secondId + "/follow-up-eligibility",
            f.member(),
            f.tenantId(),
            null);
    assertTrue(eligibility.get("eligible").asBoolean());
    assertTrue(
        eligibility.get("reasons").toString().contains("changes were requested"),
        eligibility.toString());
    second =
        ok(
            "POST",
            "/api/v1/outcome-assessments/" + secondId + "/revise",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + second.get("assessment").get("version").asInt() + "}");
    assertEquals("DRAFT", second.get("assessment").get("status").asText());
    second = submit(f, f.member(), second);
    assertEquals(2, second.get("assessment").get("submissionVersion").asInt());
    second = decide(f, f.adminA(), secondId, 2, "APPROVED", "Clarified.");
    assertEquals("APPROVED", second.get("assessment").get("status").asText());
    assertEquals(2, second.get("versions").size());
    assertEquals(2, second.get("decisions").size());
  }

  @Test
  void followUpCrossTenantAndInvalidRequestsAreRefused() throws Exception {
    Fixture f = fixture();
    Fixture other = fixture();
    String documentId = uploadDocument(f, "letter.txt", "MFA enabled");
    String foreignDocument = uploadDocument(other, "foreign.txt", "foreign");
    JsonNode parent = approvedParent(f, documentId);
    String parentId = parent.get("assessment").get("id").asText();

    // Cross-tenant parent: 404 everywhere, indistinguishable from missing.
    assertStatus(
        404,
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        other.member(),
        other.tenantId(),
        "{\"followUpTrigger\":\"OTHER_DOCUMENTED_REASON\",\"followUpReason\":\"why\","
            + "\"followUpSourceRefs\":[],\"content\":{}}");
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-assessments/" + parentId + "/follow-up-eligibility",
        other.member(),
        other.tenantId(),
        null);
    assertStatus(
        404,
        "GET",
        "/api/v1/outcome-assessments/" + parentId + "/lineage",
        other.member(),
        other.tenantId(),
        null);

    // Unknown trigger, missing reason, foreign source record.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        f.member(),
        f.tenantId(),
        "{\"followUpTrigger\":\"WHENEVER\",\"followUpReason\":\"why\","
            + "\"followUpSourceRefs\":[],\"content\":{}}");
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        f.member(),
        f.tenantId(),
        "{\"followUpTrigger\":\"OTHER_DOCUMENTED_REASON\",\"followUpReason\":\"  \","
            + "\"followUpSourceRefs\":[],\"content\":{}}");
    // A foreign source record is the same 404 as a missing one.
    assertStatus(
        404,
        "POST",
        "/api/v1/outcome-assessments/" + parentId + "/follow-ups",
        f.member(),
        f.tenantId(),
        "{\"followUpTrigger\":\"NEW_EVIDENCE\",\"followUpReason\":\"new\","
            + "\"followUpSourceRefs\":[{\"type\":\"DOCUMENT\",\"id\":\""
            + foreignDocument
            + "\"}],\"content\":{}}");

    // A comparison on a non-follow-up assessment is refused.
    assertStatus(
        400,
        "POST",
        "/api/v1/outcome-assessments",
        f.member(),
        f.tenantId(),
        "{\"packageId\":\""
            + f.packageId()
            + "\",\"executionPlanId\":\""
            + f.planId()
            + "\",\"scopeType\":\"INSTRUCTION\",\"scopeRefs\":"
            + instructionScope(f.remediationInstructionId())
            + ",\"content\":"
            + followUpContent(documentId)
            + "}");

    // Read-only lineage viewing changes nothing.
    Map<String, String> before = operationalSnapshot(f.tenantId());
    JsonNode lineage =
        ok(
            "GET",
            "/api/v1/outcome-assessments/" + parentId + "/lineage",
            f.member2(),
            f.tenantId(),
            null);
    assertEquals(1, lineage.get("total").asInt());
    assertEquals(parentId, lineage.get("latestApprovedAssessmentId").asText());
    assertEquals(before, operationalSnapshot(f.tenantId()));
  }
}
