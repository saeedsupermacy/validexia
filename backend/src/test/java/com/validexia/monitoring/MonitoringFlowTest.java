package com.validexia.monitoring;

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
 * End-to-end monitoring and risk-event flows through the real filter chain (V26, M3.14): one active
 * record per target, cadence/review/overdue derivation, allowlisted generation from a monitoring
 * review, a fourth-party confirmation, an access-grant confirmation, and a finding decision (and no
 * event without active monitoring), manual provenance that cannot impersonate an internal event,
 * lifecycle with independent decisions and self-decision blocked, material-change submission
 * clearing, reopening with preserved history, evidence links, and tenant isolation.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-monitoring-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class MonitoringFlowTest {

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
      String adminA,
      UUID adminAId,
      String adminB,
      UUID adminBId,
      String member,
      UUID memberId,
      String member2,
      UUID member2Id,
      UUID vendorId,
      UUID fourthPartyId,
      UUID arrangementId,
      UUID systemId,
      UUID grantId,
      UUID assessmentId,
      UUID findingId) {}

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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Monitoring Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String adminA = "mon-admin-a-" + suffix;
    String adminB = "mon-admin-b-" + suffix;
    String member = "mon-member-" + suffix;
    String member2 = "mon-member2-" + suffix;
    UUID adminAId = addUser(adminA, tenantId, "admin");
    UUID adminBId = addUser(adminB, tenantId, "admin");
    UUID memberId = addUser(member, tenantId, "member");
    UUID member2Id = addUser(member2, tenantId, "member");

    UUID vendorId = seedVendor(tenantId, "Acme");
    UUID fourthPartyId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.fourth_parties (id, tenant_id, name, party_type, created_by_user_id)"
            + " VALUES (?, ?, 'SubCo', 'SUBPROCESSOR', ?)",
        fourthPartyId,
        tenantId,
        memberId);
    UUID arrangementId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.third_party_arrangements (id, tenant_id, vendor_id, service_name,"
            + " materiality) VALUES (?, ?, ?, 'Hosting', 'Material')",
        arrangementId,
        tenantId,
        vendorId);
    UUID systemId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.internal_systems (id, tenant_id, name) VALUES (?, ?, 'CRM')",
        systemId,
        tenantId);
    UUID grantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.access_grants (id, tenant_id, vendor_id, internal_system_id,"
            + " privilege_level, access_method, source_kind, created_by_user_id)"
            + " VALUES (?, ?, ?, ?, 'Read', 'API', 'Customer Entered', ?)",
        grantId,
        tenantId,
        vendorId,
        systemId,
        memberId);
    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 'In Review', ?)",
        assessmentId,
        tenantId,
        vendorId,
        adminAId);
    UUID findingId = seedFinding(tenantId, assessmentId, "Missing MFA evidence");
    return new Fixture(
        tenantId,
        adminA,
        adminAId,
        adminB,
        adminBId,
        member,
        memberId,
        member2,
        member2Id,
        vendorId,
        fourthPartyId,
        arrangementId,
        systemId,
        grantId,
        assessmentId,
        findingId);
  }

  private UUID seedVendor(UUID tenantId, String name) {
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, ?, ?)",
        vendorId,
        tenantId,
        name,
        "V-" + vendorId);
    return vendorId;
  }

  private UUID seedFinding(UUID tenantId, UUID assessmentId, String title) {
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status)"
            + " VALUES (?, ?, ?, 'Missing', 'High', ?, 'x', 'Pending Approval')",
        findingId,
        tenantId,
        assessmentId,
        title);
    return findingId;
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

  private String createRecordBody(String targetType, UUID targetId, UUID ownerId, String cadence) {
    return "{\"targetType\":\""
        + targetType
        + "\",\"targetId\":\""
        + targetId
        + "\",\"ownerUserId\":\""
        + ownerId
        + "\",\"cadence\":\""
        + cadence
        + "\",\"notes\":null}";
  }

  private JsonNode createRecord(Fixture f, String targetType, UUID targetId, String cadence)
      throws Exception {
    return ok(
        "POST",
        "/api/v1/monitoring",
        f.member(),
        f.tenantId(),
        createRecordBody(targetType, targetId, f.memberId(), cadence));
  }

  private JsonNode events(Fixture f, String query) throws Exception {
    return ok("GET", "/api/v1/risk-events" + query, f.adminA(), f.tenantId(), null);
  }

  private long auditCount(UUID tenantId, String action) {
    Long count =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
            Long.class,
            tenantId.toString(),
            action);
    return count == null ? 0 : count;
  }

  @Test
  void monitoringLifecycleUniquenessReviewsAndOverdue() throws Exception {
    Fixture f = fixture();
    JsonNode record = createRecord(f, "VENDOR", f.vendorId(), "WEEKLY");
    String recordId = record.get("id").asText();
    assertEquals("ACTIVE", record.get("status").asText());
    assertEquals("Acme", record.get("targetLabel").asText());
    assertTrue(record.get("lastReviewedAt").isNull());
    LocalDate next = LocalDate.parse(record.get("nextReviewAt").asText());
    assertTrue(
        next.equals(LocalDate.now().plusDays(7)) || next.equals(LocalDate.now().plusDays(6)),
        "first review one week out: " + next);
    assertEquals(1, auditCount(f.tenantId(), "MONITORING_RECORD_CREATED"));

    // One ACTIVE record per target.
    MvcResult duplicate =
        call(
            "POST",
            "/api/v1/monitoring",
            f.member(),
            f.tenantId(),
            createRecordBody("VENDOR", f.vendorId(), f.memberId(), "MONTHLY"));
    assertEquals(409, duplicate.getResponse().getStatus());

    // A non-owner member cannot review; the owner can. NO_CHANGE raises no event.
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/monitoring/" + recordId + "/reviews",
                f.member2(),
                f.tenantId(),
                "{\"outcome\":\"NO_CHANGE\",\"notes\":null}")
            .getResponse()
            .getStatus());
    JsonNode reviewed =
        ok(
            "POST",
            "/api/v1/monitoring/" + recordId + "/reviews",
            f.member(),
            f.tenantId(),
            "{\"outcome\":\"NO_CHANGE\",\"notes\":\"all good\"}");
    assertEquals(1, reviewed.get("reviews").size());
    assertEquals(0, reviewed.get("relatedEvents").size());
    assertEquals(LocalDate.now().toString(), reviewed.get("record").get("lastReviewedAt").asText());

    // ISSUE_IDENTIFIED raises exactly one generated, unassessed event.
    JsonNode issued =
        ok(
            "POST",
            "/api/v1/monitoring/" + recordId + "/reviews",
            f.member(),
            f.tenantId(),
            "{\"outcome\":\"ISSUE_IDENTIFIED\",\"notes\":\"cert expired\"}");
    assertEquals(1, issued.get("relatedEvents").size());
    JsonNode event = issued.get("relatedEvents").get(0);
    assertEquals("MONITORING_REVIEW_ISSUE", event.get("eventType").asText());
    assertEquals("INTERNAL_DOMAIN_EVENT", event.get("sourceType").asText());
    assertEquals("MONITORING_REVIEW_RECORDED", event.get("sourceAction").asText());
    assertEquals("UNASSESSED", event.get("severity").asText());
    assertEquals("NEW", event.get("status").asText());
    assertTrue(event.get("reporterUserId").isNull());
    assertEquals(1, auditCount(f.tenantId(), "RISK_EVENT_SYSTEM_CREATED"));

    // Owner reassignment: member cannot, manager can with a reason (audited prev/new).
    int version = issued.get("record").get("version").asInt();
    String reassign =
        "{\"expectedVersion\":"
            + version
            + ",\"ownerUserId\":\""
            + f.member2Id()
            + "\",\"cadence\":\"WEEKLY\",\"notes\":null,\"reason\":\"rotation\"}";
    assertEquals(
        403,
        call("PATCH", "/api/v1/monitoring/" + recordId, f.member(), f.tenantId(), reassign)
            .getResponse()
            .getStatus());
    JsonNode reassigned =
        ok("PATCH", "/api/v1/monitoring/" + recordId, f.adminA(), f.tenantId(), reassign);
    assertEquals(f.member2Id().toString(), reassigned.get("ownerUserId").asText());
    assertEquals(1, auditCount(f.tenantId(), "MONITORING_OWNER_CHANGED"));

    // Cadence change needs a reason and re-derives the next review date.
    int v2 = reassigned.get("version").asInt();
    String cadenceNoReason =
        "{\"expectedVersion\":"
            + v2
            + ",\"ownerUserId\":\""
            + f.member2Id()
            + "\",\"cadence\":\"MONTHLY\",\"notes\":null,\"reason\":null}";
    assertEquals(
        400,
        call("PATCH", "/api/v1/monitoring/" + recordId, f.adminA(), f.tenantId(), cadenceNoReason)
            .getResponse()
            .getStatus());
    JsonNode cadenceChanged =
        ok(
            "PATCH",
            "/api/v1/monitoring/" + recordId,
            f.adminA(),
            f.tenantId(),
            cadenceNoReason.replace("\"reason\":null", "\"reason\":\"monthly is enough\""));
    LocalDate monthlyNext = LocalDate.parse(cadenceChanged.get("nextReviewAt").asText());
    assertTrue(
        monthlyNext.equals(LocalDate.now().plusMonths(1))
            || monthlyNext.equals(LocalDate.now().plusMonths(1).minusDays(1)),
        "next review one month after last review: " + monthlyNext);

    // Overdue is derived: force the date into the past, ACTIVE reads overdue,
    // PAUSED never does, and a paused record cannot be reviewed.
    admin.update(
        "UPDATE public.monitoring_records SET last_reviewed_at = CURRENT_DATE - 40,"
            + " next_review_at = CURRENT_DATE - 1 WHERE id = ?",
        UUID.fromString(recordId));
    JsonNode overdueList =
        ok("GET", "/api/v1/monitoring?overdue=true", f.adminA(), f.tenantId(), null);
    assertEquals(1, overdueList.size());
    assertTrue(overdueList.get(0).get("overdue").asBoolean());
    int v3 = cadenceChanged.get("version").asInt();
    JsonNode paused =
        ok(
            "POST",
            "/api/v1/monitoring/" + recordId + "/pause",
            f.member2(),
            f.tenantId(),
            "{\"expectedVersion\":" + v3 + ",\"reason\":\"vendor onboarding hold\"}");
    assertEquals("PAUSED", paused.get("status").asText());
    JsonNode pausedDetail =
        ok("GET", "/api/v1/monitoring/" + recordId, f.adminA(), f.tenantId(), null);
    assertEquals(false, pausedDetail.get("record").get("overdue").asBoolean());
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/monitoring/" + recordId + "/reviews",
                f.member2(),
                f.tenantId(),
                "{\"outcome\":\"NO_CHANGE\",\"notes\":null}")
            .getResponse()
            .getStatus());

    // Close preserves history; a fresh active record may then be created.
    JsonNode closed =
        ok(
            "POST",
            "/api/v1/monitoring/" + recordId + "/close",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":" + paused.get("version").asInt() + ",\"reason\":\"replaced\"}");
    assertEquals("CLOSED", closed.get("status").asText());
    JsonNode fresh = createRecord(f, "VENDOR", f.vendorId(), "QUARTERLY");
    assertEquals("ACTIVE", fresh.get("status").asText());
    JsonNode history = ok("GET", "/api/v1/monitoring/" + recordId, f.adminA(), f.tenantId(), null);
    assertEquals(2, history.get("reviews").size());
  }

  @Test
  void generationFromSupportedChangesAndNoEventWithoutActiveMonitoring() throws Exception {
    Fixture f = fixture();
    createRecord(f, "FOURTH_PARTY", f.fourthPartyId(), "MONTHLY");
    createRecord(f, "ACCESS_GRANT", f.grantId(), "MONTHLY");
    createRecord(f, "VENDOR", f.vendorId(), "MONTHLY");

    // Fourth-party entity confirmation (proposer was the member).
    ok(
        "POST",
        "/api/v1/fourth-parties/" + f.fourthPartyId() + "/confirm",
        f.adminA(),
        f.tenantId(),
        "{\"verificationNote\":\"registry check\"}");
    JsonNode fpEvents = events(f, "?eventType=FOURTH_PARTY_RELATIONSHIP_CHANGE");
    assertEquals(1, fpEvents.size());
    assertEquals("FOURTH_PARTY_CONFIRMED", fpEvents.get(0).get("sourceAction").asText());
    assertEquals("FOURTH_PARTY", fpEvents.get(0).get("targetType").asText());
    assertEquals("UNASSESSED", fpEvents.get(0).get("severity").asText());

    // Access-grant confirmation.
    ok("POST", "/api/v1/access-grants/" + f.grantId() + "/confirm", f.adminA(), f.tenantId(), null);
    JsonNode grantEvents = events(f, "?eventType=ACCESS_GRANT_CHANGE");
    assertEquals(1, grantEvents.size());
    assertEquals("ACCESS_GRANT_CONFIRMED", grantEvents.get(0).get("sourceAction").asText());
    assertEquals("ACCESS_GRANT", grantEvents.get(0).get("targetType").asText());

    // Finding decision, linked to the finding, target the assessment vendor.
    ok(
        "POST",
        "/api/v1/assessments/" + f.assessmentId() + "/findings/" + f.findingId() + "/decision",
        f.adminA(),
        f.tenantId(),
        "{\"decision\":\"Approved\",\"reason\":\"evidence checked\"}");
    JsonNode findingEvents = events(f, "?eventType=ASSESSMENT_FINDING");
    assertEquals(1, findingEvents.size());
    assertEquals(f.findingId().toString(), findingEvents.get(0).get("findingId").asText());
    assertEquals(f.vendorId().toString(), findingEvents.get(0).get("targetId").asText());

    // No active monitoring -> no event. A second vendor has no record.
    UUID otherVendor = seedVendor(f.tenantId(), "Unmonitored");
    UUID otherAssessment = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 'In Review', ?)",
        otherAssessment,
        f.tenantId(),
        otherVendor,
        f.adminAId());
    UUID otherFinding = seedFinding(f.tenantId(), otherAssessment, "Unmonitored finding");
    ok(
        "POST",
        "/api/v1/assessments/" + otherAssessment + "/findings/" + otherFinding + "/decision",
        f.adminA(),
        f.tenantId(),
        "{\"decision\":\"Approved\",\"reason\":\"checked\"}");
    assertEquals(1, events(f, "?eventType=ASSESSMENT_FINDING").size());

    // Paused monitoring also generates nothing.
    JsonNode vendorRecords =
        ok(
            "GET",
            "/api/v1/monitoring?targetType=VENDOR&status=ACTIVE",
            f.adminA(),
            f.tenantId(),
            null);
    String vendorRecordId = vendorRecords.get(0).get("id").asText();
    int version = vendorRecords.get(0).get("version").asInt();
    ok(
        "POST",
        "/api/v1/monitoring/" + vendorRecordId + "/pause",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":" + version + ",\"reason\":\"hold\"}");
    UUID secondFinding = seedFinding(f.tenantId(), f.assessmentId(), "Second finding");
    ok(
        "POST",
        "/api/v1/assessments/" + f.assessmentId() + "/findings/" + secondFinding + "/decision",
        f.adminA(),
        f.tenantId(),
        "{\"decision\":\"Rejected\",\"reason\":\"not supported\"}");
    assertEquals(1, events(f, "?eventType=ASSESSMENT_FINDING").size());
  }

  @Test
  void manualProvenanceLifecycleAndIndependentDecisions() throws Exception {
    Fixture f = fixture();
    // Client-supplied source/reporter/tenant fields are ignored by contract.
    JsonNode manual =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Saw an outage notice\",\"description\":\"status page\","
                + "\"eventType\":\"EXTERNAL_OBSERVATION\",\"severity\":\"HIGH\","
                + "\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\",\"monitoringId\":null,\"findingId\":null,\"remediationPlanId\":null,"
                + "\"observedAt\":null,\"sourceType\":\"INTERNAL_DOMAIN_EVENT\","
                + "\"reporterUserId\":\""
                + f.adminBId()
                + "\",\"tenantId\":\""
                + UUID.randomUUID()
                + "\"}");
    String eventId = manual.get("id").asText();
    assertEquals("MANUAL_OBSERVATION", manual.get("sourceType").asText());
    assertEquals(f.memberId().toString(), manual.get("reporterUserId").asText());
    assertEquals("NEW", manual.get("status").asText());
    assertEquals(1, auditCount(f.tenantId(), "RISK_EVENT_MANUAL_CREATED"));

    // Manual entry cannot claim a generated event type.
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/risk-events",
                f.member(),
                f.tenantId(),
                "{\"title\":\"x\",\"description\":null,\"eventType\":\"ACCESS_GRANT_CHANGE\","
                    + "\"severity\":null,\"targetType\":\"VENDOR\",\"targetId\":\""
                    + f.vendorId()
                    + "\"}")
            .getResponse()
            .getStatus());

    // Triage requires owner/manager; assignment is manager-only with a reason.
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-events/" + eventId + "/triage",
                f.member(),
                f.tenantId(),
                "{\"expectedVersion\":1}")
            .getResponse()
            .getStatus());
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-events/" + eventId + "/assign",
                f.member(),
                f.tenantId(),
                "{\"expectedVersion\":1,\"ownerUserId\":\""
                    + f.memberId()
                    + "\",\"reason\":\"mine\"}")
            .getResponse()
            .getStatus());
    JsonNode assigned =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/assign",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":1,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reason\":\"vendor owner\"}");
    JsonNode triaged =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/triage",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + assigned.get("version").asInt() + "}");
    assertEquals("TRIAGED", triaged.get("status").asText());
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + triaged.get("version").asInt() + "}");
    assertEquals("IN_REVIEW", submitted.get("status").asText());
    assertEquals(f.memberId().toString(), submitted.get("submittedByUserId").asText());

    // Material change after submission clears it (severity needs a reason).
    int submittedVersion = submitted.get("version").asInt();
    String severityPatch =
        "{\"expectedVersion\":"
            + submittedVersion
            + ",\"title\":\"Saw an outage notice\",\"description\":\"status page\","
            + "\"severity\":\"MEDIUM\",\"notes\":null,\"reason\":null}";
    assertEquals(
        400,
        call("PATCH", "/api/v1/risk-events/" + eventId, f.member(), f.tenantId(), severityPatch)
            .getResponse()
            .getStatus());
    JsonNode cleared =
        ok(
            "PATCH",
            "/api/v1/risk-events/" + eventId,
            f.member(),
            f.tenantId(),
            severityPatch.replace("\"reason\":null", "\"reason\":\"downgraded after check\""));
    assertTrue(cleared.get("submittedByUserId").isNull());
    assertEquals(1, auditCount(f.tenantId(), "RISK_EVENT_SEVERITY_CHANGED"));
    assertEquals(1, auditCount(f.tenantId(), "RISK_EVENT_SUBMISSION_CLEARED"));

    // No pending submission -> no final decision.
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/risk-events/" + eventId + "/decisions",
                f.adminB(),
                f.tenantId(),
                "{\"expectedVersion\":"
                    + cleared.get("version").asInt()
                    + ",\"decisionType\":\"RESOLVE\",\"reason\":\"done\"}")
            .getResponse()
            .getStatus());

    // Resubmit; stale version is a conflict; independent manager resolves.
    JsonNode resubmitted =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + cleared.get("version").asInt() + "}");
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/risk-events/" + eventId + "/decisions",
                f.adminB(),
                f.tenantId(),
                "{\"expectedVersion\":1,\"decisionType\":\"RESOLVE\",\"reason\":\"done\"}")
            .getResponse()
            .getStatus());
    JsonNode decided =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/decisions",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + resubmitted.get("version").asInt()
                + ",\"decisionType\":\"RESOLVE\",\"reason\":\"vendor confirmed recovery\"}");
    assertEquals("RESOLVED", decided.get("event").get("status").asText());
    assertEquals(1, decided.get("decisions").size());
    assertEquals(1, auditCount(f.tenantId(), "RISK_EVENT_RESOLVED"));

    // Reopen preserves the decision history.
    JsonNode reopened =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + decided.get("event").get("version").asInt()
                + ",\"decisionType\":\"REOPEN\",\"reason\":\"regressed\"}");
    assertEquals("IN_REVIEW", reopened.get("event").get("status").asText());
    assertEquals(2, reopened.get("decisions").size());
    assertEquals("RESOLVE", reopened.get("decisions").get(0).get("decisionType").asText());
    assertEquals("REOPEN", reopened.get("decisions").get(1).get("decisionType").asText());

    // Invalid transition: triage from IN_REVIEW.
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/risk-events/" + eventId + "/triage",
                f.member(),
                f.tenantId(),
                "{\"expectedVersion\":" + reopened.get("event").get("version").asInt() + "}")
            .getResponse()
            .getStatus());
  }

  @Test
  void selfDecisionBlockedForReporterSubmitterAndOwner() throws Exception {
    Fixture f = fixture();
    // Reporter = adminA, owner/submitter = member: adminA cannot decide.
    JsonNode reported =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.adminA(),
            f.tenantId(),
            "{\"title\":\"Reporter case\",\"description\":null,\"eventType\":\"OTHER\","
                + "\"severity\":null,\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\"}");
    String eventId = reported.get("id").asText();
    JsonNode assigned =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/assign",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":1,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reason\":\"handle it\"}");
    JsonNode triaged =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/triage",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + assigned.get("version").asInt() + "}");
    JsonNode submitted =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/submit",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + triaged.get("version").asInt() + "}");
    MvcResult reporterDecides =
        call(
            "POST",
            "/api/v1/risk-events/" + eventId + "/decisions",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":"
                + submitted.get("version").asInt()
                + ",\"decisionType\":\"ACCEPT_RISK\",\"reason\":\"fine\"}");
    assertEquals(403, reporterDecides.getResponse().getStatus());
    assertTrue(reporterDecides.getResponse().getContentAsString().contains("SELF_DECISION"));

    // Owner = submitter = adminB: adminB cannot decide either.
    JsonNode second =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Owner case\",\"description\":null,\"eventType\":\"OTHER\","
                + "\"severity\":null,\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\"}");
    String secondId = second.get("id").asText();
    JsonNode assigned2 =
        ok(
            "POST",
            "/api/v1/risk-events/" + secondId + "/assign",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":1,\"ownerUserId\":\""
                + f.adminBId()
                + "\",\"reason\":\"handle it\"}");
    JsonNode triaged2 =
        ok(
            "POST",
            "/api/v1/risk-events/" + secondId + "/triage",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":" + assigned2.get("version").asInt() + "}");
    JsonNode submitted2 =
        ok(
            "POST",
            "/api/v1/risk-events/" + secondId + "/submit",
            f.adminB(),
            f.tenantId(),
            "{\"expectedVersion\":" + triaged2.get("version").asInt() + "}");
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-events/" + secondId + "/decisions",
                f.adminB(),
                f.tenantId(),
                "{\"expectedVersion\":"
                    + submitted2.get("version").asInt()
                    + ",\"decisionType\":\"FALSE_POSITIVE\",\"reason\":\"noise\"}")
            .getResponse()
            .getStatus());
    // A plain member cannot decide at all.
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/risk-events/" + secondId + "/decisions",
                f.member2(),
                f.tenantId(),
                "{\"expectedVersion\":"
                    + submitted2.get("version").asInt()
                    + ",\"decisionType\":\"FALSE_POSITIVE\",\"reason\":\"noise\"}")
            .getResponse()
            .getStatus());
  }

  @Test
  void evidenceLinksAndUnlinksPreserveTheDocument() throws Exception {
    Fixture f = fixture();
    JsonNode record = createRecord(f, "VENDOR", f.vendorId(), "MONTHLY");
    String recordId = record.get("id").asText();
    JsonNode manual =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Evidence case\",\"description\":null,\"eventType\":\"OTHER\","
                + "\"severity\":null,\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\"}");
    String eventId = manual.get("id").asText();
    JsonNode assigned =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/assign",
            f.adminA(),
            f.tenantId(),
            "{\"expectedVersion\":1,\"ownerUserId\":\""
                + f.memberId()
                + "\",\"reason\":\"handle it\"}");
    JsonNode triaged =
        ok(
            "POST",
            "/api/v1/risk-events/" + eventId + "/triage",
            f.member(),
            f.tenantId(),
            "{\"expectedVersion\":" + assigned.get("version").asInt() + "}");
    ok(
        "POST",
        "/api/v1/risk-events/" + eventId + "/submit",
        f.member(),
        f.tenantId(),
        "{\"expectedVersion\":" + triaged.get("version").asInt() + "}");

    String uploadBody =
        mvc.perform(
                multipart("/api/v1/documents")
                    .file(
                        new MockMultipartFile(
                            "file",
                            "evidence.txt",
                            "text/plain",
                            "vendor status export".getBytes()))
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
            "{\"targetType\":\"RISK_EVENT\",\"targetId\":\"" + eventId + "\"}");
    JsonNode detail = ok("GET", "/api/v1/risk-events/" + eventId, f.member(), f.tenantId(), null);
    assertEquals(1, detail.get("event").get("evidenceCount").asInt());
    // Evidence change on a submitted event clears the pending submission.
    assertTrue(detail.get("event").get("submittedByUserId").isNull());

    ok(
        "POST",
        "/api/v1/documents/" + documentId + "/evidence-links",
        f.member(),
        f.tenantId(),
        "{\"targetType\":\"MONITORING_RECORD\",\"targetId\":\"" + recordId + "\"}");
    JsonNode recordDetail =
        ok("GET", "/api/v1/monitoring/" + recordId, f.member(), f.tenantId(), null);
    assertEquals(1, recordDetail.get("record").get("evidenceCount").asInt());

    MvcResult unlink =
        call(
            "DELETE",
            "/api/v1/documents/" + documentId + "/evidence-links/" + link.get("id").asText(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(204, unlink.getResponse().getStatus());
    JsonNode after = ok("GET", "/api/v1/risk-events/" + eventId, f.member(), f.tenantId(), null);
    assertEquals(0, after.get("event").get("evidenceCount").asInt());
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
    JsonNode record = createRecord(f, "VENDOR", f.vendorId(), "MONTHLY");
    String recordId = record.get("id").asText();
    JsonNode manual =
        ok(
            "POST",
            "/api/v1/risk-events",
            f.member(),
            f.tenantId(),
            "{\"title\":\"Tenant case\",\"description\":null,\"eventType\":\"OTHER\","
                + "\"severity\":null,\"targetType\":\"VENDOR\",\"targetId\":\""
                + f.vendorId()
                + "\"}");
    String eventId = manual.get("id").asText();

    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String outsider = "mon-outsider-" + UUID.randomUUID();
    UUID outsiderId = addUser(outsider, otherTenant, "admin");

    assertEquals(
        404,
        call("GET", "/api/v1/monitoring/" + recordId, outsider, otherTenant, null)
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call("GET", "/api/v1/risk-events/" + eventId, outsider, otherTenant, null)
            .getResponse()
            .getStatus());
    assertEquals(0, ok("GET", "/api/v1/monitoring", outsider, otherTenant, null).size());
    assertEquals(0, ok("GET", "/api/v1/risk-events", outsider, otherTenant, null).size());
    // Knowing the vendor id grants nothing across tenants.
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/monitoring",
                outsider,
                otherTenant,
                createRecordBody("VENDOR", f.vendorId(), outsiderId, "MONTHLY"))
            .getResponse()
            .getStatus());
  }
}
