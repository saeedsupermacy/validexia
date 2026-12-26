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
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * M3.30 risk input evidence binding: an assessment binds to an existing evidence citation only
 * after the stored quotation re-verifies against the stored page text (existing CitationVerifier).
 * Association is not confidence: linking changes neither the assessment nor input completeness,
 * unlinking preserves history, and foreign records are safe not-found.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class VendorRiskInputEvidenceFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private static final String PAGE_TEXT =
      "The vendor processes customer records in the EU region under the signed DPA.";

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private static String sha256(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Evidence Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'member')",
        userId,
        tenantId);
    return tenantId;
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

  /** Records one typed assessment and returns its id from the dimension view. */
  private UUID recordAssessment(
      String token, UUID tenantId, UUID vendorId, String dimension, String value) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/vendors/" + vendorId + "/risk-inputs")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"dimension\":\""
                            + dimension
                            + "\",\"assessmentState\":\"ASSESSED\",\"value\":\""
                            + value
                            + "\",\"rationale\":\"judgment recorded\"}"))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode dimensions =
        json.readTree(result.getResponse().getContentAsString()).path("dimensions");
    for (JsonNode row : dimensions) {
      if (dimension.equals(row.path("dimension").asText())) {
        return UUID.fromString(row.path("assessmentId").asText());
      }
    }
    throw new IllegalStateException("dimension not in view");
  }

  private UUID seedDocument(UUID tenantId, UUID vendorId, String status) {
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, processing_status, page_count)"
            + " VALUES (?, ?, ?, 'dpa.pdf', 'application/pdf', 10, 'doc-hash',"
            + " 'SECRET-STORAGE-KEY-PATH', ?, 1)",
        documentId,
        tenantId,
        vendorId,
        status);
    return documentId;
  }

  private void seedPage(UUID tenantId, UUID documentId, int pageNumber, String text)
      throws Exception {
    admin.update(
        "INSERT INTO public.document_pages (tenant_id, document_id, page_number, text_content,"
            + " text_sha256) VALUES (?, ?, ?, ?, ?)",
        tenantId,
        documentId,
        pageNumber,
        text,
        sha256(text));
  }

  private UUID seedEvidence(
      UUID tenantId, UUID documentId, Integer pageNumber, String quote, String quoteHash) {
    UUID evidenceId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.evidence_records (id, tenant_id, document_id, page_number, quote_text,"
            + " quote_sha256) VALUES (?, ?, ?, ?, ?, ?)",
        evidenceId,
        tenantId,
        documentId,
        pageNumber,
        quote,
        quoteHash);
    return evidenceId;
  }

  private String evidencePath(UUID vendorId, UUID assessmentId) {
    return "/api/v1/vendors/" + vendorId + "/risk-inputs/" + assessmentId + "/evidence";
  }

  private MvcResult postLink(
      String token, UUID tenantId, UUID vendorId, UUID assessmentId, String body) throws Exception {
    return mvc.perform(
            post(evidencePath(vendorId, assessmentId))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn();
  }

  @Test
  void linkVerifyUnlinkHistoryAndIsolation() throws Exception {
    String subject = "risk-evidence-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    UUID vendorId = createVendor(token, tenantId, "VND-EV-1");
    UUID assessmentId =
        recordAssessment(token, tenantId, vendorId, "DATA_ACCESSED", "CONFIDENTIAL");
    UUID secondAssessmentId =
        recordAssessment(token, tenantId, vendorId, "BUSINESS_IMPACT", "HIGH");

    UUID documentId = seedDocument(tenantId, vendorId, "Ready");
    seedPage(tenantId, documentId, 1, PAGE_TEXT);
    String quote = "processes customer records in the EU region";
    UUID evidenceId = seedEvidence(tenantId, documentId, 1, quote, sha256(quote));
    String quote2 = "under the signed DPA";
    UUID evidence2Id = seedEvidence(tenantId, documentId, 1, quote2, sha256(quote2));

    // No links yet; completeness reflects typed inputs only (2 of 3 dimensions).
    mvc.perform(
            get(evidencePath(vendorId, assessmentId))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));

    // Link: caller-supplied quote/actor/tenant fields are ignored; the stored
    // citation is what gets verified and returned, actor is the principal.
    MvcResult linked =
        postLink(
            token,
            tenantId,
            vendorId,
            assessmentId,
            "{\"evidenceRecordId\":\""
                + evidenceId
                + "\",\"quoteText\":\"fabricated quote\",\"pageNumber\":99,"
                + "\"linkedByUserId\":\""
                + UUID.randomUUID()
                + "\",\"tenantId\":\""
                + UUID.randomUUID()
                + "\"}");
    assertEquals(200, linked.getResponse().getStatus());
    String linkedBody = linked.getResponse().getContentAsString();
    JsonNode link = json.readTree(linkedBody);
    UUID linkId = UUID.fromString(link.path("id").asText());
    assertEquals(assessmentId.toString(), link.path("riskInputAssessmentId").asText());
    assertEquals(evidenceId.toString(), link.path("evidenceRecordId").asText());
    assertEquals(documentId.toString(), link.path("documentId").asText());
    assertEquals(1, link.path("pageNumber").asInt());
    assertEquals(quote, link.path("quoteText").asText());
    assertEquals(userId.toString(), link.path("linkedByUserId").asText());
    assertEquals("ACTIVE", link.path("state").asText());
    assertFalse(linkedBody.contains("SECRET-STORAGE-KEY-PATH"), "no storage key may leak");
    assertTrue(link.path("score").isMissingNode());
    assertTrue(link.path("confidence").isMissingNode());

    // Linking does not change completeness or the assessment itself.
    mvc.perform(
            get("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.inputStatus").value("INCOMPLETE"))
        .andExpect(jsonPath("$.dimensions[0].value").value("CONFIDENTIAL"));

    // Duplicate active link is a conflict; a second citation links fine; the
    // same citation may support a separate assessment.
    assertEquals(
        409,
        postLink(
                token,
                tenantId,
                vendorId,
                assessmentId,
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        200,
        postLink(
                token,
                tenantId,
                vendorId,
                assessmentId,
                "{\"evidenceRecordId\":\"" + evidence2Id + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        200,
        postLink(
                token,
                tenantId,
                vendorId,
                secondAssessmentId,
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    mvc.perform(
            get(evidencePath(vendorId, assessmentId))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.length()").value(2));

    // Unverifiable citations are rejected, never downgraded: altered quote,
    // missing page reference, cited page with no stored text, wrong stored
    // quote hash, failed-processing document, other vendor's document.
    String altered = "processes payment card numbers worldwide";
    UUID alteredId = seedEvidence(tenantId, documentId, 1, altered, sha256(altered));
    UUID noPageId = seedEvidence(tenantId, documentId, null, quote, sha256(quote));
    UUID missingPageId = seedEvidence(tenantId, documentId, 99, quote, sha256(quote));
    UUID badHashId = seedEvidence(tenantId, documentId, 1, quote2, sha256("something else"));
    UUID failedDoc = seedDocument(tenantId, vendorId, "Failed");
    seedPage(tenantId, failedDoc, 1, PAGE_TEXT);
    UUID failedEvidenceId = seedEvidence(tenantId, failedDoc, 1, quote, sha256(quote));
    UUID otherVendorId = createVendor(token, tenantId, "VND-EV-2");
    UUID otherDoc = seedDocument(tenantId, otherVendorId, "Ready");
    seedPage(tenantId, otherDoc, 1, PAGE_TEXT);
    UUID otherEvidenceId = seedEvidence(tenantId, otherDoc, 1, quote, sha256(quote));
    for (UUID rejected :
        new UUID[] {
          alteredId, noPageId, missingPageId, badHashId, failedEvidenceId, otherEvidenceId
        }) {
      assertEquals(
          400,
          postLink(
                  token,
                  tenantId,
                  vendorId,
                  secondAssessmentId,
                  "{\"evidenceRecordId\":\"" + rejected + "\"}")
              .getResponse()
              .getStatus(),
          "evidence " + rejected + " must be rejected");
    }
    Integer secondLinks =
        admin.queryForObject(
            "SELECT count(*) FROM public.vendor_risk_input_evidence_links"
                + " WHERE risk_input_assessment_id = ?",
            Integer.class,
            secondAssessmentId);
    assertEquals(1, secondLinks, "rejected citations write no link rows");

    // Soft unlink preserves history; repeat unlink rejected; relink is a new row.
    MvcResult unlinked =
        mvc.perform(
                delete(evidencePath(vendorId, assessmentId) + "/" + linkId)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode unlinkedView = json.readTree(unlinked.getResponse().getContentAsString());
    assertEquals("UNLINKED", unlinkedView.path("state").asText());
    assertEquals(userId.toString(), unlinkedView.path("unlinkedByUserId").asText());
    assertFalse(unlinkedView.path("unlinkedAt").isNull());
    mvc.perform(
            get(evidencePath(vendorId, assessmentId))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.length()").value(1));
    mvc.perform(
            get(evidencePath(vendorId, assessmentId) + "?includeUnlinked=true")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.length()").value(2));
    assertEquals(
        400,
        mvc.perform(
                delete(evidencePath(vendorId, assessmentId) + "/" + linkId)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andReturn()
            .getResponse()
            .getStatus(),
        "repeat unlink is rejected");
    MvcResult relinked =
        postLink(
            token,
            tenantId,
            vendorId,
            assessmentId,
            "{\"evidenceRecordId\":\"" + evidenceId + "\"}");
    assertEquals(200, relinked.getResponse().getStatus());
    UUID relinkId =
        UUID.fromString(
            json.readTree(relinked.getResponse().getContentAsString()).path("id").asText());
    assertNotEquals(linkId, relinkId, "relink creates a new association row");
    mvc.perform(
            get(evidencePath(vendorId, assessmentId) + "?includeUnlinked=true")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.length()").value(3));

    // Evidence record and document untouched by link/unlink.
    String storedQuote =
        admin.queryForObject(
            "SELECT quote_text FROM public.evidence_records WHERE id = ?",
            String.class,
            evidenceId);
    assertEquals(quote, storedQuote);
    Integer documents =
        admin.queryForObject(
            "SELECT count(*) FROM public.documents WHERE id = ?", Integer.class, documentId);
    assertEquals(1, documents);

    // Audit: link/unlink events atomic with ids, no storage key/path.
    Integer linkedEvents =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'VENDOR_RISK_INPUT_EVIDENCE_LINKED'",
            Integer.class,
            tenantId.toString());
    assertEquals(4, linkedEvents);
    Integer unlinkedEvents =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'VENDOR_RISK_INPUT_EVIDENCE_UNLINKED'",
            Integer.class,
            tenantId.toString());
    assertEquals(1, unlinkedEvents);
    Integer leaked =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND details::text LIKE '%SECRET-STORAGE-KEY-PATH%'",
            Integer.class, tenantId.toString());
    assertEquals(0, leaked, "audit details must never carry storage keys");

    // Database boundary: composite FKs make cross-tenant references
    // impossible even on direct insert; duplicate active pair rejected.
    String otherSubject = "risk-evidence-other-" + UUID.randomUUID();
    String otherToken = token(otherSubject);
    UUID otherTenant = tenantWithMember(otherSubject);
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "INSERT INTO public.vendor_risk_input_evidence_links"
                    + " (tenant_id, risk_input_assessment_id, evidence_record_id, linked_by_user_id)"
                    + " VALUES (?, ?, ?, ?)",
                otherTenant,
                assessmentId,
                evidenceId,
                userId));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "INSERT INTO public.vendor_risk_input_evidence_links"
                    + " (tenant_id, risk_input_assessment_id, evidence_record_id, linked_by_user_id)"
                    + " VALUES (?, ?, ?, ?)",
                tenantId,
                assessmentId,
                evidenceId,
                userId));

    // Cross-tenant API access is safe not-found for read, link, and unlink;
    // foreign evidence and nonexistent assessment likewise.
    mvc.perform(
            get(evidencePath(vendorId, assessmentId))
                .header("Authorization", "Bearer " + otherToken)
                .header("X-Tenant-Id", otherTenant))
        .andExpect(status().isNotFound());
    assertEquals(
        404,
        postLink(
                otherToken,
                otherTenant,
                vendorId,
                assessmentId,
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        mvc.perform(
                delete(evidencePath(vendorId, assessmentId) + "/" + relinkId)
                    .header("Authorization", "Bearer " + otherToken)
                    .header("X-Tenant-Id", otherTenant))
            .andReturn()
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        postLink(
                token,
                tenantId,
                vendorId,
                assessmentId,
                "{\"evidenceRecordId\":\"" + UUID.randomUUID() + "\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        postLink(
                token,
                tenantId,
                vendorId,
                UUID.randomUUID(),
                "{\"evidenceRecordId\":\"" + evidenceId + "\"}")
            .getResponse()
            .getStatus());
    mvc.perform(
            get(evidencePath(vendorId, UUID.randomUUID()))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isNotFound());
  }
}
