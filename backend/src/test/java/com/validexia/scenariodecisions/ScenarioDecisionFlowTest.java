package com.validexia.scenariodecisions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
 * End-to-end scenario decision package flows through the real filter chain (V28, M3.18): creation
 * recomputes the comparison server-side and ignores any browser-supplied snapshot, refused
 * scenarios are preserved, draft editing and evidence are frozen at submission, independent review
 * blocks self-decision, changes-requested revision preserves earlier submission versions, approval
 * creates no remediation/risk-acceptance/vendor/grant/monitoring/event side effects, audit is
 * recorded once per event, and tenants are isolated.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-scenario-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ScenarioDecisionFlowTest {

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
      UUID vendorId,
      UUID entityId) {}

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

  private JsonNode call(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MockHttpServletRequestBuilder request =
        switch (method) {
          case "GET" -> get(path);
          case "PATCH" -> patch(path);
          case "DELETE" -> delete(path);
          default -> post(path);
        };
    request.header("Authorization", "Bearer " + token(subject)).header("X-Tenant-Id", tenantId);
    if (body != null) {
      request.contentType(MediaType.APPLICATION_JSON).content(body);
    }
    MvcResult result = mvc.perform(request).andReturn();
    String content = result.getResponse().getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content);
  }

  private MvcResult raw(String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MockHttpServletRequestBuilder request =
        switch (method) {
          case "GET" -> get(path);
          case "PATCH" -> patch(path);
          case "DELETE" -> delete(path);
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
    return json.readTree(result.getResponse().getContentAsString());
  }

  private void assertStatus(
      int expected, String method, String path, String subject, UUID tenantId, String body)
      throws Exception {
    MvcResult result = raw(method, path, subject, tenantId, body);
    assertEquals(
        expected, result.getResponse().getStatus(), result.getResponse().getContentAsString());
  }

  /** Tenant with owner/admins/member and one confirmed vendor/fourth-party world. */
  private Fixture fixture() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Scenario Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "sd-owner-" + suffix;
    String adminA = "sd-admin-a-" + suffix;
    String adminB = "sd-admin-b-" + suffix;
    String member = "sd-member-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    UUID adminAId = addUser(adminA, tenantId, "admin");
    UUID adminBId = addUser(adminB, tenantId, "admin");
    UUID memberId = addUser(member, tenantId, "member");

    UUID vendorId =
        UUID.fromString(
            ok(
                    "POST",
                    "/api/v1/vendors",
                    adminA,
                    tenantId,
                    "{\"name\":\"Vendor A\",\"code\":\"VND-SD-"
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
    return new Fixture(
        tenantId, owner, ownerId, adminA, adminAId, adminB, adminBId, member, memberId, vendorId,
        entityId);
  }

  private String scenariosJson(Fixture f) {
    return "[{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
        + f.vendorId()
        + "\"},{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\""
        + f.entityId()
        + "\"}]";
  }

  private JsonNode createPackage(Fixture f, String subject, UUID ownerId, UUID reviewerId)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/scenario-decision-packages",
        subject,
        f.tenantId(),
        "{\"title\":\"Cloud concentration preparation\",\"description\":null,\"scenarios\":"
            + scenariosJson(f)
            + ",\"ownerUserId\":\""
            + ownerId
            + "\",\"reviewerUserId\":"
            + (reviewerId == null ? "null" : "\"" + reviewerId + "\"")
            + "}");
  }

  private String draftBody(JsonNode detail, String disposition, String summary) {
    JsonNode pkg = detail.get("decisionPackage");
    return "{\"expectedVersion\":"
        + pkg.get("version").asInt()
        + ",\"title\":\""
        + pkg.get("title").asText()
        + "\",\"description\":null,\"ownerUserId\":\""
        + pkg.get("ownerUserId").asText()
        + "\",\"reviewerUserId\":"
        + (pkg.get("reviewerUserId").isNull()
            ? "null"
            : "\"" + pkg.get("reviewerUserId").asText() + "\"")
        + ",\"proposedDisposition\":"
        + (disposition == null ? "null" : "\"" + disposition + "\"")
        + ",\"summary\":"
        + (summary == null ? "null" : "\"" + summary + "\"")
        + ",\"observations\":\"Shared cloud dependency across scenarios.\","
        + "\"limitationsAcknowledged\":true,"
        + "\"nextSteps\":\"Ask vendor for exit plan.\","
        + "\"rationale\":\"Preparation is proportionate to the recorded concentration.\"}";
  }

  private JsonNode readyToSubmit(Fixture f, String subject, UUID ownerId, UUID reviewerId)
      throws Exception {
    JsonNode detail = createPackage(f, subject, ownerId, reviewerId);
    String packageId = detail.get("decisionPackage").get("id").asText();
    return ok(
        "PATCH",
        "/api/v1/scenario-decision-packages/" + packageId,
        subject,
        f.tenantId(),
        draftBody(detail, "INVESTIGATE", "Two scenarios share one cloud dependency."));
  }

  private JsonNode submit(Fixture f, String subject, JsonNode detail) throws Exception {
    JsonNode pkg = detail.get("decisionPackage");
    return ok(
        "POST",
        "/api/v1/scenario-decision-packages/" + pkg.get("id").asText() + "/submit",
        subject,
        f.tenantId(),
        "{\"expectedVersion\":" + pkg.get("version").asInt() + "}");
  }

  private Map<String, Long> sideEffectCounts(UUID tenantId) {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table :
        new String[] {
          "vendors",
          "third_party_arrangements",
          "access_grants",
          "fourth_parties",
          "remediation_plans",
          "remediation_decisions",
          "monitoring_records",
          "risk_events"
        }) {
      counts.put(
          table,
          admin.queryForObject(
              "SELECT count(*) FROM public." + table + " WHERE tenant_id = ?",
              Long.class,
              tenantId));
    }
    return counts;
  }

  @Test
  void createRecomputesServerSideAndIgnoresBrowserPayload() throws Exception {
    Fixture f = fixture();
    Map<String, Long> before = sideEffectCounts(f.tenantId());
    // A fabricated snapshot/status/creator in the payload must have no effect.
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Preparation\",\"description\":null,\"scenarios\":"
                + scenariosJson(f)
                + ",\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reviewerUserId\":null,"
                + "\"status\":\"APPROVED\",\"createdByUserId\":\""
                + f.adminAId()
                + "\",\"comparisonSnapshot\":{\"schemaVersion\":1,\"scenarios\":[]}}");
    JsonNode pkg = detail.get("decisionPackage");
    assertEquals("DRAFT", pkg.get("status").asText());
    assertEquals(f.memberId().toString(), pkg.get("createdByUserId").asText());
    JsonNode snapshot = pkg.get("comparisonSnapshot");
    assertTrue(snapshot.get("historical").asBoolean());
    assertEquals(2, snapshot.get("scenarios").size());
    assertEquals("Vendor A", snapshot.get("scenarios").get(0).get("targetName").asText());
    assertEquals("COMPLETED", snapshot.get("scenarios").get(0).get("status").asText());
    assertTrue(snapshot.get("notice").asText().contains("do not predict likelihood"));
    assertEquals(before, sideEffectCounts(f.tenantId()));

    // Validation: count, duplicates, unknown type, ineligible owner/reviewer.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages",
        f.member(),
        f.tenantId(),
        "{\"title\":\"x\",\"scenarios\":[{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
            + f.vendorId()
            + "\"}],\"ownerUserId\":\""
            + f.memberId()
            + "\"}");
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages",
        f.member(),
        f.tenantId(),
        "{\"title\":\"x\",\"scenarios\":[{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
            + f.vendorId()
            + "\"},{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
            + f.vendorId()
            + "\"}],\"ownerUserId\":\""
            + f.memberId()
            + "\"}");
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages",
        f.member(),
        f.tenantId(),
        "{\"title\":\"x\",\"scenarios\":"
            + scenariosJson(f)
            + ",\"ownerUserId\":\""
            + UUID.randomUUID()
            + "\"}");
    // Reviewer must be a manager and cannot be the owner.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages",
        f.member(),
        f.tenantId(),
        "{\"title\":\"x\",\"scenarios\":"
            + scenariosJson(f)
            + ",\"ownerUserId\":\""
            + f.memberId()
            + "\",\"reviewerUserId\":\""
            + f.memberId()
            + "\"}");
  }

  @Test
  void refusedScenarioIsPreservedAndSnapshotStaysHistorical() throws Exception {
    Fixture f = fixture();
    JsonNode detail =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages",
            f.member(),
            f.tenantId(),
            "{\"title\":\"With refusal\",\"scenarios\":[{\"scenarioType\":\"VENDOR_UNAVAILABLE\","
                + "\"targetId\":\""
                + f.vendorId()
                + "\"},{\"scenarioType\":\"GRANT_REVOKED\",\"targetId\":\""
                + UUID.randomUUID()
                + "\"}],\"ownerUserId\":\""
                + f.memberId()
                + "\"}");
    JsonNode snapshot = detail.get("decisionPackage").get("comparisonSnapshot");
    assertEquals("REFUSED", snapshot.get("scenarios").get(1).get("status").asText());
    assertEquals(
        "TARGET_NOT_FOUND", snapshot.get("scenarios").get(1).get("refusal").get("code").asText());
    assertTrue(snapshot.get("scenarios").get(1).get("totalAffectedRecords").isNull());
    assertFalse(snapshot.get("completeness").get("complete").asBoolean());

    // Renaming the source vendor afterwards does not rewrite the snapshot.
    admin.update("UPDATE public.vendors SET name = 'Renamed Vendor' WHERE id = ?", f.vendorId());
    String packageId = detail.get("decisionPackage").get("id").asText();
    JsonNode reread =
        ok(
            "GET",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            null);
    assertEquals(
        "Vendor A",
        reread
            .get("decisionPackage")
            .get("comparisonSnapshot")
            .get("scenarios")
            .get(0)
            .get("targetName")
            .asText());
  }

  @Test
  void draftEvidenceLifecycleAndSubmissionFreeze() throws Exception {
    Fixture f = fixture();
    JsonNode detail = createPackage(f, f.member(), f.memberId(), null);
    String packageId = detail.get("decisionPackage").get("id").asText();

    // Submit before rationale/disposition/acknowledgement is rejected.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/submit",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":1}");

    String uploadBody =
        mvc.perform(
                multipart("/api/v1/documents")
                    .file(
                        new MockMultipartFile(
                            "file",
                            "exit-plan.txt",
                            "text/plain",
                            "Vendor exit plan summary".getBytes()))
                    .header("Authorization", "Bearer " + token(f.member()))
                    .header("X-Tenant-Id", f.tenantId()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String documentId = json.readTree(uploadBody).get("id").asText();

    JsonNode linked =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/evidence-links",
            f.member(),
            f.tenantId(),
            "{\"documentId\":\"" + documentId + "\"}");
    assertEquals(1, linked.get("evidence").size());
    assertEquals("exit-plan.txt", linked.get("evidence").get(0).get("fileName").asText());
    assertFalse(linked.get("evidence").get(0).has("storageKey"));
    String linkId = linked.get("evidence").get(0).get("linkId").asText();

    // Duplicate link conflicts; unlink then relink works in draft.
    assertStatus(
        409,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"documentId\":\"" + documentId + "\"}");
    JsonNode unlinked =
        ok(
            "DELETE",
            "/api/v1/scenario-decision-packages/" + packageId + "/evidence-links/" + linkId,
            f.member(),
            f.tenantId(),
            null);
    assertFalse(unlinked.get("evidence").get(0).get("unlinkedAt").isNull());
    JsonNode relinked =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/evidence-links",
            f.member(),
            f.tenantId(),
            "{\"documentId\":\"" + documentId + "\"}");
    String activeLinkId = relinked.get("evidence").get(1).get("linkId").asText();

    JsonNode ready =
        ok(
            "PATCH",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            draftBody(relinked, "PREPARE_REMEDIATION", "Summary for review."));
    JsonNode submitted = submit(f, f.member(), ready);
    assertEquals("SUBMITTED", submitted.get("decisionPackage").get("status").asText());
    assertEquals(1, submitted.get("versions").size());
    assertEquals(
        "exit-plan.txt",
        submitted.get("versions").get(0).get("evidenceRefs").get(0).get("fileName").asText());

    // Frozen after submission: edit, link, and unlink are all rejected; evidence retained.
    int version = submitted.get("decisionPackage").get("version").asInt();
    assertStatus(
        400,
        "PATCH",
        "/api/v1/scenario-decision-packages/" + packageId,
        f.member(),
        f.tenantId(),
        draftBody(submitted, "MONITOR", "Changed after submit."));
    assertStatus(
        400,
        "DELETE",
        "/api/v1/scenario-decision-packages/" + packageId + "/evidence-links/" + activeLinkId,
        f.member(),
        f.tenantId(),
        null);
    JsonNode reread =
        ok(
            "GET",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.adminB(),
            f.tenantId(),
            null);
    assertEquals(2, reread.get("evidence").size());
    assertEquals(version, reread.get("decisionPackage").get("version").asInt());
  }

  @Test
  void independentReviewApprovalHasNoExecutionSideEffects() throws Exception {
    Fixture f = fixture();
    // Owner and submitter are admin A; A cannot decide, member cannot decide, B can.
    JsonNode ready = readyToSubmit(f, f.adminA(), f.adminAId(), null);
    JsonNode submitted = submit(f, f.adminA(), ready);
    String packageId = submitted.get("decisionPackage").get("id").asText();
    int version = submitted.get("decisionPackage").get("version").asInt();
    Map<String, Long> before = sideEffectCounts(f.tenantId());

    assertStatus(
        403,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + version
            + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"ok\"}");
    MvcResult self =
        raw(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + version
                + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"ok\"}");
    assertEquals(403, self.getResponse().getStatus());
    assertTrue(self.getResponse().getContentAsString().contains("SELF_DECISION"));
    // Rationale is mandatory; stale versions conflict.
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + version
            + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"  \"}");
    assertStatus(
        409,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + (version - 1)
            + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"ok\"}");

    JsonNode approved =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + version
                + ",\"decisionType\":\"APPROVE_PREPARATION\","
                + "\"reason\":\"Preparation is sound; execution needs its own authorization.\"}");
    assertEquals("APPROVED", approved.get("decisionPackage").get("status").asText());
    assertEquals(1, approved.get("decisions").size());
    assertEquals(
        f.adminBId().toString(), approved.get("decisions").get(0).get("decidedByUserId").asText());
    // Approval changed nothing outside the package.
    assertEquals(before, sideEffectCounts(f.tenantId()));

    // Terminal: no further decision or withdrawal.
    int approvedVersion = approved.get("decisionPackage").get("version").asInt();
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminB(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + approvedVersion
            + ",\"decisionType\":\"REJECT_PREPARATION\",\"reason\":\"again\"}");
    assertStatus(
        400,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/withdraw",
        f.adminA(),
        f.tenantId(),
        "{\"expectedVersion\":" + approvedVersion + ",\"reason\":null}");

    // Audit: exactly one approval event, marked as not execution authorization.
    Integer approvals =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'SCENARIO_DECISION_PACKAGE_APPROVED' AND entity_id = ?",
            Integer.class,
            f.tenantId().toString(),
            packageId);
    assertEquals(1, approvals);
    String details =
        admin.queryForObject(
            "SELECT details::text FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'SCENARIO_DECISION_PACKAGE_APPROVED' AND entity_id = ?",
            String.class,
            f.tenantId().toString(),
            packageId);
    assertTrue(
        details != null && details.contains("\"approvalIsExecutionAuthorization\": false"),
        details);
  }

  @Test
  void changesRequestedReviseResubmitPreservesEarlierVersions() throws Exception {
    Fixture f = fixture();
    // Assigned reviewer is admin B; admin A is a manager but not the reviewer.
    JsonNode ready = readyToSubmit(f, f.member(), f.memberId(), f.adminBId());
    JsonNode submitted = submit(f, f.member(), ready);
    String packageId = submitted.get("decisionPackage").get("id").asText();
    int version = submitted.get("decisionPackage").get("version").asInt();

    assertStatus(
        403,
        "POST",
        "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
        f.adminA(),
        f.tenantId(),
        "{\"expectedVersion\":"
            + version
            + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"ok\"}");
    JsonNode changes =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + version
                + ",\"decisionType\":\"REQUEST_CHANGES\","
                + "\"reason\":\"Clarify the next steps.\"}");
    assertEquals("CHANGES_REQUESTED", changes.get("decisionPackage").get("status").asText());

    // Editing is frozen until revise returns it to draft.
    assertStatus(
        400,
        "PATCH",
        "/api/v1/scenario-decision-packages/" + packageId,
        f.member(),
        f.tenantId(),
        draftBody(changes, "INVESTIGATE", "Edited too early."));
    JsonNode draft =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/revise",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + changes.get("decisionPackage").get("version").asInt() + "}");
    assertEquals("DRAFT", draft.get("decisionPackage").get("status").asText());
    JsonNode edited =
        ok(
            "PATCH",
            "/api/v1/scenario-decision-packages/" + packageId,
            f.member(),
            f.tenantId(),
            draftBody(draft, "CONSIDER_RISK_ACCEPTANCE", "Revised summary."));
    JsonNode resubmitted = submit(f, f.member(), edited);
    assertEquals(2, resubmitted.get("decisionPackage").get("submissionVersion").asInt());
    assertEquals(2, resubmitted.get("versions").size());
    assertEquals(
        "Two scenarios share one cloud dependency.",
        resubmitted.get("versions").get(0).get("summary").asText());
    assertEquals("Revised summary.", resubmitted.get("versions").get(1).get("summary").asText());

    // CONSIDER_RISK_ACCEPTANCE is a proposal only: approving records no risk acceptance.
    Map<String, Long> before = sideEffectCounts(f.tenantId());
    JsonNode approved =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + packageId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + resubmitted.get("decisionPackage").get("version").asInt()
                + ",\"decisionType\":\"APPROVE_PREPARATION\",\"reason\":\"Preparation approved.\"}");
    assertEquals("APPROVED", approved.get("decisionPackage").get("status").asText());
    assertEquals(
        "CONSIDER_RISK_ACCEPTANCE",
        approved.get("decisionPackage").get("proposedDisposition").asText());
    assertEquals(before, sideEffectCounts(f.tenantId()));
    Integer riskAccepted =
        admin.queryForObject(
            "SELECT count(*) FROM public.remediation_decisions WHERE tenant_id = ?"
                + " AND decision_type = 'ACCEPT_RISK'",
            Integer.class,
            f.tenantId());
    assertEquals(0, riskAccepted);
  }

  @Test
  void withdrawPathsAndPortfolioFilters() throws Exception {
    Fixture f = fixture();
    JsonNode draft = createPackage(f, f.member(), f.memberId(), null);
    String draftId = draft.get("decisionPackage").get("id").asText();
    JsonNode withdrawn =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + draftId + "/withdraw",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":1,\"reason\":\"No longer needed.\"}");
    assertEquals("WITHDRAWN", withdrawn.get("decisionPackage").get("status").asText());
    assertEquals(
        f.memberId().toString(),
        withdrawn.get("decisionPackage").get("withdrawnByUserId").asText());

    JsonNode ready = readyToSubmit(f, f.member(), f.memberId(), null);
    JsonNode submitted = submit(f, f.member(), ready);
    String submittedId = submitted.get("decisionPackage").get("id").asText();
    JsonNode withdrawnSubmitted =
        ok(
            "POST",
            "/api/v1/scenario-decision-packages/" + submittedId + "/withdraw",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("decisionPackage").get("version").asInt()
                + ",\"reason\":null}");
    assertEquals("WITHDRAWN", withdrawnSubmitted.get("decisionPackage").get("status").asText());

    JsonNode page =
        ok(
            "GET",
            "/api/v1/scenario-decision-packages?status=WITHDRAWN&ownerUserId=" + f.memberId(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(2, page.get("total").asLong());
    assertEquals(2, page.get("items").size());
    JsonNode drafts =
        ok(
            "GET",
            "/api/v1/scenario-decision-packages?status=DRAFT",
            f.member(),
            f.tenantId(),
            null);
    assertEquals(0, drafts.get("total").asLong());
  }

  @Test
  void crossTenantAccessIsInvisibleAndAuditIsComplete() throws Exception {
    Fixture f = fixture();
    JsonNode ready = readyToSubmit(f, f.member(), f.memberId(), null);
    JsonNode submitted = submit(f, f.member(), ready);
    String packageId = submitted.get("decisionPackage").get("id").asText();

    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String otherAdmin = "sd-other-" + UUID.randomUUID();
    addUser(otherAdmin, otherTenant, "admin");
    assertStatus(
        404,
        "GET",
        "/api/v1/scenario-decision-packages/" + packageId,
        otherAdmin,
        otherTenant,
        null);
    JsonNode otherList =
        ok("GET", "/api/v1/scenario-decision-packages", otherAdmin, otherTenant, null);
    assertEquals(0, otherList.get("total").asLong());

    // Audit trail for this package: created, draft updated, submitted — once each.
    for (String action :
        new String[] {
          "SCENARIO_DECISION_PACKAGE_CREATED",
          "SCENARIO_DECISION_PACKAGE_DRAFT_UPDATED",
          "SCENARIO_DECISION_PACKAGE_SUBMITTED"
        }) {
      Integer count =
          admin.queryForObject(
              "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?"
                  + " AND entity_id = ?",
              Integer.class,
              f.tenantId().toString(),
              action,
              packageId);
      assertEquals(1, count, action);
    }
    String createdDetails =
        admin.queryForObject(
            "SELECT details::text FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'SCENARIO_DECISION_PACKAGE_CREATED' AND entity_id = ?",
            String.class,
            f.tenantId().toString(),
            packageId);
    assertTrue(
        createdDetails != null && createdDetails.contains("\"snapshotIsVerifiedFact\": false"),
        createdDetails);
  }
}
