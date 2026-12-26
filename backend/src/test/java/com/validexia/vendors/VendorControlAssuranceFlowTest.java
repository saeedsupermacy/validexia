package com.validexia.vendors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * M3.32 vendor-bound control assurance: named controls in eight fixed domains, append-only
 * assessments keeping implementation and effectiveness separate, one terminal verification by a
 * different member than the assessor, pending-only verified evidence binding, linear supersession,
 * and derived PENDING/REJECTED/NOT_YET_VALID/EXPIRED/SUPERSEDED/CURRENT states. CURRENT never means
 * effective and no score exists.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class VendorControlAssuranceFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private static final String PAGE_TEXT =
      "Multi-factor authentication is enforced for all administrative access to the platform.";

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private static String sha256(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  private UUID newTenant() {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Control Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    return tenantId;
  }

  private UUID addMember(String subject, UUID tenantId, String memberStatus) throws Exception {
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role, status)"
            + " VALUES (?, ?, 'member', ?)",
        userId,
        tenantId,
        memberStatus);
    return userId;
  }

  private UUID createVendor(String token, UUID tenantId, String code) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\"Acme\",\"code\":\"" + code + "\",\"tieringComplete\":false}"))
            .andExpect(status().isOk())
            .andReturn();
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).path("id").asText());
  }

  private MvcResult call(String token, UUID tenantId, String method, String path, String body)
      throws Exception {
    var request =
        switch (method) {
          case "POST" -> post(path);
          case "DELETE" -> delete(path);
          default -> get(path);
        };
    request.header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenantId);
    if (body != null) {
      request.contentType(MediaType.APPLICATION_JSON).content(body);
    }
    return mvc.perform(request).andReturn();
  }

  private String controlsPath(UUID vendorId) {
    return "/api/v1/vendors/" + vendorId + "/controls";
  }

  private String assessmentsPath(UUID vendorId, UUID controlId) {
    return controlsPath(vendorId) + "/" + controlId + "/assessments";
  }

  private UUID registerControl(
      String token, UUID tenantId, UUID vendorId, String domain, String name) throws Exception {
    MvcResult result =
        call(
            token,
            tenantId,
            "POST",
            controlsPath(vendorId),
            "{\"domain\":\""
                + domain
                + "\",\"controlName\":\""
                + name
                + "\",\"controlDescription\":\"described control\"}");
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).path("id").asText());
  }

  private String assessmentBody(
      String implementation,
      String effectiveness,
      LocalDate from,
      LocalDate until,
      UUID supersedes) {
    return "{\"implementationStatus\":\""
        + implementation
        + "\",\"implementationRationale\":\"implementation judged\""
        + ",\"effectivenessStatus\":\""
        + effectiveness
        + "\",\"effectivenessRationale\":\"effectiveness judged\""
        + ",\"validFrom\":\""
        + from
        + "\",\"validUntil\":\""
        + until
        + "\""
        + (supersedes == null ? "" : ",\"supersedesAssessmentId\":\"" + supersedes + "\"")
        + "}";
  }

  private JsonNode recordAssessment(
      String token,
      UUID tenantId,
      UUID vendorId,
      UUID controlId,
      String implementation,
      String effectiveness,
      LocalDate from,
      LocalDate until,
      UUID supersedes)
      throws Exception {
    MvcResult result =
        call(
            token,
            tenantId,
            "POST",
            assessmentsPath(vendorId, controlId),
            assessmentBody(implementation, effectiveness, from, until, supersedes));
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private JsonNode verify(
      String token,
      UUID tenantId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      String decision)
      throws Exception {
    MvcResult result =
        call(
            token,
            tenantId,
            "POST",
            assessmentsPath(vendorId, controlId) + "/" + assessmentId + "/verification",
            "{\"decision\":\"" + decision + "\",\"rationale\":\"reviewed the basis\"}");
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private Map<String, String> derivedStates(
      String token, UUID tenantId, UUID vendorId, UUID controlId) throws Exception {
    MvcResult result = call(token, tenantId, "GET", assessmentsPath(vendorId, controlId), null);
    assertEquals(200, result.getResponse().getStatus());
    Map<String, String> states = new java.util.HashMap<>();
    for (JsonNode row : json.readTree(result.getResponse().getContentAsString())) {
      states.put(row.path("id").asText(), row.path("derivedState").asText());
    }
    return states;
  }

  private UUID seedDocument(UUID tenantId, UUID vendorId, String status) {
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, processing_status, page_count)"
            + " VALUES (?, ?, ?, 'soc2.pdf', 'application/pdf', 10, 'doc-hash',"
            + " 'SECRET-STORAGE-KEY-PATH', ?, 1)",
        documentId,
        tenantId,
        vendorId,
        status);
    return documentId;
  }

  private void seedPage(UUID tenantId, UUID documentId, String text) throws Exception {
    admin.update(
        "INSERT INTO public.document_pages (tenant_id, document_id, page_number, text_content,"
            + " text_sha256) VALUES (?, ?, 1, ?, ?)",
        tenantId,
        documentId,
        text,
        sha256(text));
  }

  private UUID seedEvidence(UUID tenantId, UUID documentId, String quote) throws Exception {
    UUID evidenceId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.evidence_records (id, tenant_id, document_id, page_number, quote_text,"
            + " quote_sha256) VALUES (?, ?, ?, 1, ?, ?)",
        evidenceId,
        tenantId,
        documentId,
        quote,
        sha256(quote));
    return evidenceId;
  }

  @Test
  void controlAssuranceLifecycleSupersessionEvidenceAndIsolation() throws Exception {
    String assessorSubject = "control-assessor-" + UUID.randomUUID();
    String verifierSubject = "control-verifier-" + UUID.randomUUID();
    String assessorToken = token(assessorSubject);
    String verifierToken = token(verifierSubject);
    UUID tenantId = newTenant();
    UUID assessorId = addMember(assessorSubject, tenantId, "active");
    UUID verifierId = addMember(verifierSubject, tenantId, "active");
    UUID vendorId = createVendor(assessorToken, tenantId, "VND-CTL-1");
    LocalDate today = LocalDate.now();

    // All eight fixed domains register; unknown domain and blank fields rejected.
    List<String> domains =
        List.of(
            "GOVERNANCE_SECURITY_MANAGEMENT",
            "IDENTITY_ACCESS_MANAGEMENT",
            "DATA_PROTECTION_PRIVACY",
            "VULNERABILITY_SECURITY_OPERATIONS",
            "INCIDENT_RESPONSE_BREACH_MANAGEMENT",
            "BUSINESS_CONTINUITY_DISASTER_RECOVERY",
            "SUBCONTRACTOR_FOURTH_PARTY_MANAGEMENT",
            "COMPLIANCE_INDEPENDENT_ASSURANCE");
    UUID controlId = null;
    for (String domain : domains) {
      UUID id = registerControl(assessorToken, tenantId, vendorId, domain, "Control " + domain);
      if (domain.equals("IDENTITY_ACCESS_MANAGEMENT")) {
        controlId = id;
      }
    }
    final UUID mainControlId = controlId;
    mvc.perform(
            get(controlsPath(vendorId))
                .header("Authorization", "Bearer " + assessorToken)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(8))
        .andExpect(jsonPath("$[0].latestAssessment").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$[0].assessmentCount").value(0));
    assertEquals(
        400,
        call(
                assessorToken,
                tenantId,
                "POST",
                controlsPath(vendorId),
                "{\"domain\":\"CUSTOM_DOMAIN\",\"controlName\":\"x\","
                    + "\"controlDescription\":\"y\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                assessorToken,
                tenantId,
                "POST",
                controlsPath(vendorId),
                "{\"domain\":\"IDENTITY_ACCESS_MANAGEMENT\",\"controlName\":\"  \","
                    + "\"controlDescription\":\"y\"}")
            .getResponse()
            .getStatus());

    // Assessment validation: unknown statuses, missing rationale, contradictory
    // combinations, missing/reversed/over-12-month validity (incl. month-end).
    String path = assessmentsPath(vendorId, controlId);
    List<String> invalidBodies =
        List.of(
            assessmentBody("DONE", "EFFECTIVE", today, today.plusMonths(6), null),
            assessmentBody("IMPLEMENTED", "GREAT", today, today.plusMonths(6), null),
            "{\"implementationStatus\":\"IMPLEMENTED\",\"implementationRationale\":\"\","
                + "\"effectivenessStatus\":\"EFFECTIVE\",\"effectivenessRationale\":\"ok\","
                + "\"validFrom\":\""
                + today
                + "\",\"validUntil\":\""
                + today.plusMonths(6)
                + "\"}",
            assessmentBody("NOT_APPLICABLE", "EFFECTIVE", today, today.plusMonths(6), null),
            assessmentBody("IMPLEMENTED", "NOT_APPLICABLE", today, today.plusMonths(6), null),
            assessmentBody("NOT_IMPLEMENTED", "EFFECTIVE", today, today.plusMonths(6), null),
            assessmentBody("NOT_ASSESSED", "PARTIALLY_EFFECTIVE", today, today.plusMonths(6), null),
            assessmentBody("IMPLEMENTED", "EFFECTIVE", today.plusMonths(6), today, null),
            assessmentBody(
                "IMPLEMENTED", "EFFECTIVE", today, today.plusMonths(12).plusDays(1), null),
            assessmentBody(
                "IMPLEMENTED",
                "EFFECTIVE",
                LocalDate.of(2024, 1, 31),
                LocalDate.of(2025, 2, 1),
                null),
            assessmentBody(
                "IMPLEMENTED",
                "EFFECTIVE",
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2025, 3, 1),
                null),
            "{\"implementationStatus\":\"IMPLEMENTED\",\"implementationRationale\":\"ok\","
                + "\"effectivenessStatus\":\"EFFECTIVE\",\"effectivenessRationale\":\"ok\"}");
    for (String body : invalidBodies) {
      assertEquals(
          400,
          call(assessorToken, tenantId, "POST", path, body).getResponse().getStatus(),
          "invalid assessment must be rejected: " + body);
    }

    // A1: exactly-12-month window, starts PENDING; client-supplied actor ignored.
    LocalDate a1From = today.minusDays(60);
    MvcResult a1Result =
        call(
            assessorToken,
            tenantId,
            "POST",
            path,
            "{\"implementationStatus\":\"IMPLEMENTED\","
                + "\"implementationRationale\":\"MFA enforced\","
                + "\"effectivenessStatus\":\"PARTIALLY_EFFECTIVE\","
                + "\"effectivenessRationale\":\"exceptions remain\","
                + "\"validFrom\":\""
                + a1From
                + "\",\"validUntil\":\""
                + a1From.plusMonths(12)
                + "\","
                + "\"assessedByUserId\":\""
                + verifierId
                + "\","
                + "\"tenantId\":\""
                + UUID.randomUUID()
                + "\"}");
    assertEquals(200, a1Result.getResponse().getStatus());
    JsonNode a1 = json.readTree(a1Result.getResponse().getContentAsString());
    UUID a1Id = UUID.fromString(a1.path("id").asText());
    assertEquals("PENDING_VERIFICATION", a1.path("derivedState").asText());
    assertEquals(assessorId.toString(), a1.path("assessedByUserId").asText());
    assertTrue(a1.path("verificationDecision").isNull());
    assertTrue(a1.path("score").isMissingNode());
    assertTrue(a1.path("confidence").isMissingNode());
    assertTrue(a1.path("grade").isMissingNode());

    // Supersession must name the current head.
    assertEquals(
        409,
        call(
                assessorToken,
                tenantId,
                "POST",
                path,
                assessmentBody("IMPLEMENTED", "EFFECTIVE", today, today.plusMonths(6), null))
            .getResponse()
            .getStatus());
    assertEquals(
        409,
        call(
                assessorToken,
                tenantId,
                "POST",
                path,
                assessmentBody(
                    "IMPLEMENTED", "EFFECTIVE", today, today.plusMonths(6), UUID.randomUUID()))
            .getResponse()
            .getStatus());

    // Evidence while pending: verified citation links, duplicate conflicts,
    // altered quote and other vendor's document rejected, soft unlink + relink.
    UUID documentId = seedDocument(tenantId, vendorId, "Ready");
    seedPage(tenantId, documentId, PAGE_TEXT);
    String quote = "Multi-factor authentication is enforced";
    UUID evidenceId = seedEvidence(tenantId, documentId, quote);
    UUID alteredId = seedEvidence(tenantId, documentId, "Biometric login is enforced everywhere");
    UUID otherVendorId = createVendor(assessorToken, tenantId, "VND-CTL-2");
    UUID otherDoc = seedDocument(tenantId, otherVendorId, "Ready");
    seedPage(tenantId, otherDoc, PAGE_TEXT);
    UUID otherEvidenceId = seedEvidence(tenantId, otherDoc, quote);
    String evidencePath = path + "/" + a1Id + "/evidence";
    MvcResult linked =
        call(
            assessorToken,
            tenantId,
            "POST",
            evidencePath,
            "{\"evidenceRecordId\":\"" + evidenceId + "\",\"quoteText\":\"fabricated\"}");
    assertEquals(200, linked.getResponse().getStatus());
    JsonNode link = json.readTree(linked.getResponse().getContentAsString());
    UUID linkId = UUID.fromString(link.path("id").asText());
    assertEquals(quote, link.path("quoteText").asText());
    assertEquals(assessorId.toString(), link.path("linkedByUserId").asText());
    assertFalse(linked.getResponse().getContentAsString().contains("SECRET-STORAGE-KEY-PATH"));
    assertEquals(
        409,
        call(
                assessorToken,
                tenantId,
                "POST",
                evidencePath,
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                assessorToken,
                tenantId,
                "POST",
                evidencePath,
                "{\"evidenceRecordId\":\"" + alteredId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                assessorToken,
                tenantId,
                "POST",
                evidencePath,
                "{\"evidenceRecordId\":\"" + otherEvidenceId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        200,
        call(assessorToken, tenantId, "DELETE", evidencePath + "/" + linkId, null)
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(assessorToken, tenantId, "DELETE", evidencePath + "/" + linkId, null)
            .getResponse()
            .getStatus(),
        "repeat unlink rejected");
    MvcResult relinked =
        call(
            assessorToken,
            tenantId,
            "POST",
            evidencePath,
            "{\"evidenceRecordId\":\"" + evidenceId + "\"}");
    assertEquals(200, relinked.getResponse().getStatus());
    UUID relinkId =
        UUID.fromString(
            json.readTree(relinked.getResponse().getContentAsString()).path("id").asText());
    assertNotEquals(linkId, relinkId);

    // Self-verification rejected; different member verifies; one terminal
    // decision; evidence frozen after the decision.
    assertEquals(
        400,
        call(
                assessorToken,
                tenantId,
                "POST",
                path + "/" + a1Id + "/verification",
                "{\"decision\":\"VERIFIED\",\"rationale\":\"self review\"}")
            .getResponse()
            .getStatus());
    JsonNode a1Verified = verify(verifierToken, tenantId, vendorId, controlId, a1Id, "VERIFIED");
    assertEquals("CURRENT", a1Verified.path("derivedState").asText());
    assertEquals(verifierId.toString(), a1Verified.path("verifiedByUserId").asText());
    assertEquals(
        409,
        call(
                verifierToken,
                tenantId,
                "POST",
                path + "/" + a1Id + "/verification",
                "{\"decision\":\"REJECTED\",\"rationale\":\"second decision\"}")
            .getResponse()
            .getStatus());
    UUID evidence2Id = seedEvidence(tenantId, documentId, "for all administrative access");
    assertEquals(
        409,
        call(
                assessorToken,
                tenantId,
                "POST",
                evidencePath,
                "{\"evidenceRecordId\":\"" + evidence2Id + "\"}")
            .getResponse()
            .getStatus(),
        "evidence cannot change after verification");
    assertEquals(
        409,
        call(assessorToken, tenantId, "DELETE", evidencePath + "/" + relinkId, null)
            .getResponse()
            .getStatus());

    // A2 supersedes A1 and verifies effective from yesterday: A1 SUPERSEDED.
    JsonNode a2 =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            controlId,
            "IMPLEMENTED",
            "EFFECTIVE",
            today.minusDays(1),
            today.plusMonths(11),
            a1Id);
    UUID a2Id = UUID.fromString(a2.path("id").asText());
    assertEquals(
        "CURRENT",
        derivedStates(assessorToken, tenantId, vendorId, controlId).get(a1Id.toString()),
        "pending successor does not invalidate prior verified assessment");
    verify(verifierToken, tenantId, vendorId, controlId, a2Id, "VERIFIED");
    Map<String, String> states = derivedStates(assessorToken, tenantId, vendorId, controlId);
    assertEquals("SUPERSEDED", states.get(a1Id.toString()));
    assertEquals("CURRENT", states.get(a2Id.toString()));

    // A3 rejected: REJECTED, A2 stays CURRENT. A4 future-valid verified:
    // NOT_YET_VALID, A2 stays CURRENT until A4's valid_from arrives.
    JsonNode a3 =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            controlId,
            "IMPLEMENTED",
            "EFFECTIVE",
            today,
            today.plusMonths(12),
            a2Id);
    UUID a3Id = UUID.fromString(a3.path("id").asText());
    verify(verifierToken, tenantId, vendorId, controlId, a3Id, "REJECTED");
    states = derivedStates(assessorToken, tenantId, vendorId, controlId);
    assertEquals("REJECTED", states.get(a3Id.toString()));
    assertEquals("CURRENT", states.get(a2Id.toString()), "rejected successor preserves prior");
    JsonNode a4 =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            controlId,
            "IMPLEMENTED",
            "EFFECTIVE",
            today.plusDays(30),
            today.plusDays(30).plusMonths(12),
            a3Id);
    UUID a4Id = UUID.fromString(a4.path("id").asText());
    verify(verifierToken, tenantId, vendorId, controlId, a4Id, "VERIFIED");
    states = derivedStates(assessorToken, tenantId, vendorId, controlId);
    assertEquals("NOT_YET_VALID", states.get(a4Id.toString()));
    assertEquals("CURRENT", states.get(a2Id.toString()));

    // Detail view: history newest first, latest summary is the head (A4).
    MvcResult detail =
        call(assessorToken, tenantId, "GET", controlsPath(vendorId) + "/" + controlId, null);
    JsonNode detailNode = json.readTree(detail.getResponse().getContentAsString());
    assertEquals(4, detailNode.path("assessments").size());
    assertEquals(a4Id.toString(), detailNode.path("assessments").get(0).path("id").asText());
    assertEquals(4, detailNode.path("control").path("assessmentCount").asInt());
    assertEquals(
        a4Id.toString(),
        detailNode.path("control").path("latestAssessment").path("assessmentId").asText());
    assertEquals(
        "NOT_YET_VALID",
        detailNode.path("control").path("latestAssessment").path("derivedState").asText());

    // EXPIRED, NOT_APPLICABLE pair, and NOT_IMPLEMENTED/INEFFECTIVE on other controls.
    UUID expiredControl =
        registerControl(assessorToken, tenantId, vendorId, "DATA_PROTECTION_PRIVACY", "Encryption");
    JsonNode expired =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            expiredControl,
            "IMPLEMENTED",
            "EFFECTIVE",
            today.minusDays(400),
            today.minusDays(40),
            null);
    UUID expiredId = UUID.fromString(expired.path("id").asText());
    verify(verifierToken, tenantId, vendorId, expiredControl, expiredId, "VERIFIED");
    assertEquals(
        "EXPIRED",
        derivedStates(assessorToken, tenantId, vendorId, expiredControl).get(expiredId.toString()));
    UUID naControl =
        registerControl(
            assessorToken, tenantId, vendorId, "COMPLIANCE_INDEPENDENT_ASSURANCE", "PCI scope");
    JsonNode na =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            naControl,
            "NOT_APPLICABLE",
            "NOT_APPLICABLE",
            today.minusDays(1),
            today.plusMonths(6),
            null);
    UUID naId = UUID.fromString(na.path("id").asText());
    verify(verifierToken, tenantId, vendorId, naControl, naId, "VERIFIED");
    assertEquals(
        "CURRENT",
        derivedStates(assessorToken, tenantId, vendorId, naControl).get(naId.toString()));
    UUID absentControl =
        registerControl(
            assessorToken, tenantId, vendorId, "BUSINESS_CONTINUITY_DISASTER_RECOVERY", "Backups");
    recordAssessment(
        assessorToken,
        tenantId,
        vendorId,
        absentControl,
        "NOT_IMPLEMENTED",
        "INEFFECTIVE",
        today.minusDays(1),
        today.plusMonths(6),
        null);

    // Concurrent successors of one head: exactly one wins, the chain never branches.
    UUID raceControl =
        registerControl(
            assessorToken, tenantId, vendorId, "VULNERABILITY_SECURITY_OPERATIONS", "Patching");
    JsonNode raceBase =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            raceControl,
            "PARTIALLY_IMPLEMENTED",
            "INEFFECTIVE",
            today.minusDays(1),
            today.plusMonths(6),
            null);
    UUID raceBaseId = UUID.fromString(raceBase.path("id").asText());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      futures.add(
          pool.submit(
              () -> {
                start.await();
                return call(
                        assessorToken,
                        tenantId,
                        "POST",
                        assessmentsPath(vendorId, raceControl),
                        assessmentBody(
                            "IMPLEMENTED",
                            "PARTIALLY_EFFECTIVE",
                            today,
                            today.plusMonths(6),
                            raceBaseId))
                    .getResponse()
                    .getStatus();
              }));
    }
    start.countDown();
    List<Integer> outcomes = new ArrayList<>();
    for (Future<Integer> future : futures) {
      outcomes.add(future.get());
    }
    pool.shutdown();
    assertTrue(outcomes.contains(200) && outcomes.contains(409), "outcomes: " + outcomes);
    Integer raceRows =
        admin.queryForObject(
            "SELECT count(*) FROM public.vendor_control_assessments WHERE control_id = ?",
            Integer.class,
            raceControl);
    assertEquals(2, raceRows);

    // Database boundary: append-only, branch, validity, cross-tenant FK, and
    // assessor != verifier enforced by the function itself.
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.vendor_control_assessments SET effectiveness_status = 'EFFECTIVE'"
                    + " WHERE id = ?",
                a1Id));
    assertThrows(
        DataAccessException.class,
        () -> admin.update("DELETE FROM public.vendor_controls WHERE id = ?", mainControlId));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "INSERT INTO public.vendor_control_assessments (tenant_id, vendor_id, control_id,"
                    + " implementation_status, implementation_rationale, effectiveness_status,"
                    + " effectiveness_rationale, valid_from, valid_until, assessed_by_user_id,"
                    + " supersedes_assessment_id) VALUES (?, ?, ?, 'IMPLEMENTED', 'x', 'EFFECTIVE',"
                    + " 'y', ?, ?, ?, ?)",
                tenantId,
                vendorId,
                mainControlId,
                today,
                today.plusMonths(6),
                assessorId,
                a1Id),
        "branching the chain is impossible even on direct insert");
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "INSERT INTO public.vendor_control_assessments (tenant_id, vendor_id, control_id,"
                    + " implementation_status, implementation_rationale, effectiveness_status,"
                    + " effectiveness_rationale, valid_from, valid_until, assessed_by_user_id)"
                    + " VALUES (?, ?, ?, 'IMPLEMENTED', 'x', 'EFFECTIVE', 'y', ?, ?, ?)",
                tenantId,
                vendorId,
                raceControl,
                today,
                today.plusMonths(13),
                assessorId),
        "validity over 12 months rejected by CHECK");
    JsonNode pending =
        recordAssessment(
            assessorToken,
            tenantId,
            vendorId,
            absentControl,
            "PARTIALLY_IMPLEMENTED",
            "INEFFECTIVE",
            today,
            today.plusMonths(6),
            UUID.fromString(
                json.readTree(
                        call(
                                assessorToken,
                                tenantId,
                                "GET",
                                assessmentsPath(vendorId, absentControl),
                                null)
                            .getResponse()
                            .getContentAsString())
                    .get(0)
                    .path("id")
                    .asText()));
    UUID pendingId = UUID.fromString(pending.path("id").asText());
    Connection connection = TestDatabase.appDataSource().getConnection();
    JdbcTemplate appSession = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    try {
      appSession.queryForObject(
          "SELECT set_config('app.tenant_id', ?, false)", String.class, tenantId.toString());
      appSession.queryForObject(
          "SELECT set_config('app.user_id', ?, false)", String.class, assessorId.toString());
      DataAccessException selfVerify =
          assertThrows(
              DataAccessException.class,
              () ->
                  appSession.queryForObject(
                      "SELECT public.verify_vendor_control_assessment(?, ?, ?, ?, 'VERIFIED',"
                          + " 'self', ?)",
                      UUID.class,
                      tenantId,
                      vendorId,
                      absentControl,
                      pendingId,
                      assessorId));
      assertTrue(selfVerify.getMessage().contains("verifier must differ from assessor"));
    } finally {
      ((SingleConnectionDataSource) appSession.getDataSource()).destroy();
    }

    // Suspended member cannot register (forbidden at auth or membership layer).
    String suspendedSubject = "control-suspended-" + UUID.randomUUID();
    addMember(suspendedSubject, tenantId, "suspended");
    assertEquals(
        403,
        call(
                token(suspendedSubject),
                tenantId,
                "POST",
                controlsPath(vendorId),
                "{\"domain\":\"IDENTITY_ACCESS_MANAGEMENT\",\"controlName\":\"x\","
                    + "\"controlDescription\":\"y\"}")
            .getResponse()
            .getStatus());

    // Audit: every mutation recorded atomically with ids/statuses, no storage keys.
    Map<String, Integer> expectedAudit =
        Map.of(
            "VENDOR_CONTROL_REGISTERED", 12,
            "VENDOR_CONTROL_ASSESSMENT_RECORDED", 10,
            "VENDOR_CONTROL_ASSESSMENT_VERIFIED", 5,
            "VENDOR_CONTROL_ASSESSMENT_REJECTED", 1,
            "VENDOR_CONTROL_EVIDENCE_LINKED", 2,
            "VENDOR_CONTROL_EVIDENCE_UNLINKED", 1);
    for (Map.Entry<String, Integer> entry : expectedAudit.entrySet()) {
      Integer count =
          admin.queryForObject(
              "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
              Integer.class,
              tenantId.toString(),
              entry.getKey());
      assertEquals(entry.getValue(), count, entry.getKey());
    }
    Integer leaked =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND details::text LIKE '%SECRET-STORAGE-KEY-PATH%'",
            Integer.class, tenantId.toString());
    assertEquals(0, leaked);

    // Regression: risk inputs untouched by control work.
    mvc.perform(
            post("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + assessorToken)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"dimension\":\"DATA_ACCESSED\",\"assessmentState\":\"ASSESSED\","
                        + "\"value\":\"NONE\",\"rationale\":\"no data access\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.inputStatus").value("INCOMPLETE"));

    // Cross-tenant: every control route is safe not-found.
    String otherSubject = "control-other-" + UUID.randomUUID();
    String otherToken = token(otherSubject);
    UUID otherTenant = newTenant();
    addMember(otherSubject, otherTenant, "active");
    assertEquals(
        404,
        call(otherToken, otherTenant, "GET", controlsPath(vendorId), null)
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                otherToken,
                otherTenant,
                "POST",
                controlsPath(vendorId),
                "{\"domain\":\"IDENTITY_ACCESS_MANAGEMENT\",\"controlName\":\"x\","
                    + "\"controlDescription\":\"y\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(otherToken, otherTenant, "GET", controlsPath(vendorId) + "/" + controlId, null)
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                otherToken,
                otherTenant,
                "POST",
                path,
                assessmentBody("IMPLEMENTED", "EFFECTIVE", today, today.plusMonths(6), a4Id))
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                otherToken,
                otherTenant,
                "POST",
                path + "/" + pendingId + "/verification",
                "{\"decision\":\"VERIFIED\",\"rationale\":\"foreign\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404, call(otherToken, otherTenant, "GET", evidencePath, null).getResponse().getStatus());
    assertEquals(
        404,
        call(
                otherToken,
                otherTenant,
                "POST",
                evidencePath,
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(otherToken, otherTenant, "DELETE", evidencePath + "/" + relinkId, null)
            .getResponse()
            .getStatus());
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "INSERT INTO public.vendor_controls (tenant_id, vendor_id, domain, name,"
                    + " description, created_by_user_id) VALUES (?, ?,"
                    + " 'IDENTITY_ACCESS_MANAGEMENT', 'x', 'y', ?)",
                otherTenant,
                vendorId,
                assessorId),
        "composite FK makes cross-tenant control references impossible");
  }
}
