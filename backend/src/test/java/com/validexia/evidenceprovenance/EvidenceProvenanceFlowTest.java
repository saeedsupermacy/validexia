package com.validexia.evidenceprovenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.audit.AuditService;
import com.validexia.evidenceprovenance.application.EvidenceProvenanceService;
import com.validexia.evidenceprovenance.infrastructure.EvidenceProvenanceRepository;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.errors.ApiException;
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
 * Evidence issuer/validity provenance (M3.45): explicit unknown issuer, derived validity states,
 * supersession history, independent manager review (metadata only, never authenticity), tenant
 * isolation, concurrency one-current, and audit atomicity. Synthetic tokens only.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class EvidenceProvenanceFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired EvidenceProvenanceService service;
  @Autowired EvidenceProvenanceRepository repository;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactionManager;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private record Fixture(
      UUID tenantId,
      String owner,
      UUID ownerId,
      String adminUser,
      UUID adminId,
      String member,
      UUID memberId,
      UUID documentId,
      UUID evidenceId) {}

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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Provenance Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String owner = "ep-owner-" + suffix;
    String adminUser = "ep-admin-" + suffix;
    String member = "ep-member-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    UUID adminId = addUser(adminUser, tenantId, "admin");
    UUID memberId = addUser(member, tenantId, "member");
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, file_name, file_type, file_size, sha256,"
            + " storage_key, processing_status, page_count, uploaded_by_user_id)"
            + " VALUES (?, ?, 'soc2.pdf', 'application/pdf', 10, 'abc', 'k', 'Ready', 1, ?)",
        documentId,
        tenantId,
        memberId);
    UUID evidenceId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.evidence_records (id, tenant_id, document_id, page_number,"
            + " quote_text, quote_sha256) VALUES (?, ?, ?, 1, 'controls operate', 'def')",
        evidenceId,
        tenantId,
        documentId);
    return new Fixture(
        tenantId, owner, ownerId, adminUser, adminId, member, memberId, documentId, evidenceId);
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

  private String body(String issuerType, String issuerName, LocalDate from, LocalDate until) {
    return "{\"issuerType\":\""
        + issuerType
        + "\""
        + (issuerName == null ? "" : ",\"issuerName\":\"" + issuerName + "\"")
        + (from == null ? "" : ",\"validFrom\":\"" + from + "\"")
        + (until == null ? "" : ",\"validUntil\":\"" + until + "\"")
        + ",\"scopeLimitations\":\"Covers cloud hosting only; excludes subprocessors\""
        + ",\"sourceReference\":\"cert-123\"}";
  }

  private JsonNode recordOk(Fixture f, String subject, String requestBody) throws Exception {
    MvcResult result =
        call(
            "POST",
            "/api/v1/evidence-provenance/documents/" + f.documentId(),
            subject,
            f.tenantId(),
            requestBody);
    assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private int auditCount(UUID tenantId, String action) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
        Integer.class,
        tenantId.toString(),
        action);
  }

  @Test
  void recordReviewSupersedeAndDerivedValidity() throws Exception {
    Fixture f = fixture();
    LocalDate today = LocalDate.now();

    // Validation: known issuer needs a name, UNKNOWN must not carry one, dates ordered,
    // scope/limitations mandatory, foreign document 404.
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/evidence-provenance/documents/" + f.documentId(),
                f.member(),
                f.tenantId(),
                body("VENDOR", null, today.minusMonths(1), today.plusMonths(6)))
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/evidence-provenance/documents/" + f.documentId(),
                f.member(),
                f.tenantId(),
                body("UNKNOWN", "Someone", null, null))
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/evidence-provenance/documents/" + f.documentId(),
                f.member(),
                f.tenantId(),
                body("VENDOR", "Acme", today.plusMonths(6), today.minusMonths(1)))
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                "POST",
                "/api/v1/evidence-provenance/documents/" + f.documentId(),
                f.member(),
                f.tenantId(),
                "{\"issuerType\":\"UNKNOWN\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/evidence-provenance/documents/" + UUID.randomUUID(),
                f.member(),
                f.tenantId(),
                body("UNKNOWN", null, null, null))
            .getResponse()
            .getStatus());

    // Explicit unknown issuer + no dates = UNKNOWN_VALIDITY, recorded by ordinary member.
    JsonNode first = recordOk(f, f.member(), body("UNKNOWN", null, null, null));
    assertEquals("UNKNOWN_VALIDITY", first.path("validityStatus").asText());
    assertTrue(first.path("issuerName").isNull());
    assertEquals("RECORDED", first.path("reviewStatus").asText());
    UUID firstId = UUID.fromString(first.path("id").asText());

    // Member cannot review; recorder (even if manager) cannot self-review — admin reviews.
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/evidence-provenance/" + firstId + "/review",
                f.member(),
                f.tenantId(),
                "{\"note\":\"checked\"}")
            .getResponse()
            .getStatus());
    MvcResult reviewed =
        call(
            "POST",
            "/api/v1/evidence-provenance/" + firstId + "/review",
            f.adminUser(),
            f.tenantId(),
            "{\"note\":\"metadata matches document as presented\"}");
    assertEquals(200, reviewed.getResponse().getStatus());
    assertEquals(
        "REVIEWED",
        json.readTree(reviewed.getResponse().getContentAsString()).path("reviewStatus").asText());
    // Re-review conflicts.
    assertEquals(
        409,
        call(
                "POST",
                "/api/v1/evidence-provenance/" + firstId + "/review",
                f.owner(),
                f.tenantId(),
                "{\"note\":\"again\"}")
            .getResponse()
            .getStatus());

    // New provenance supersedes; expired window derives EXPIRED and surfaces via filter.
    JsonNode second =
        recordOk(
            f,
            f.member(),
            body("THIRD_PARTY_AUDITOR", "Audit LLP", today.minusYears(2), today.minusDays(1)));
    assertEquals("EXPIRED", second.path("validityStatus").asText());
    assertEquals(firstId.toString(), second.path("supersedesId").asText());
    assertEquals(
        "SUPERSEDED",
        admin.queryForObject(
            "SELECT record_status FROM public.evidence_provenance_records WHERE id = ?",
            String.class,
            firstId));
    MvcResult expired =
        call(
            "GET",
            "/api/v1/evidence-provenance?validityStatus=EXPIRED",
            f.owner(),
            f.tenantId(),
            null);
    assertEquals(1, json.readTree(expired.getResponse().getContentAsString()).size());
    // Superseded UNKNOWN_VALIDITY history does not surface in the current-only filter.
    MvcResult unknown =
        call(
            "GET",
            "/api/v1/evidence-provenance?validityStatus=UNKNOWN_VALIDITY",
            f.owner(),
            f.tenantId(),
            null);
    assertEquals(0, json.readTree(unknown.getResponse().getContentAsString()).size());

    // Future window derives NOT_YET_VALID; history keeps all three records.
    JsonNode third =
        recordOk(f, f.owner(), body("REGULATOR", "Regulator", today.plusMonths(1), null));
    assertEquals("NOT_YET_VALID", third.path("validityStatus").asText());
    // Owner recorded it, so owner self-review is forbidden; admin may review.
    UUID thirdId = UUID.fromString(third.path("id").asText());
    assertEquals(
        403,
        call(
                "POST",
                "/api/v1/evidence-provenance/" + thirdId + "/review",
                f.owner(),
                f.tenantId(),
                "{\"note\":\"mine\"}")
            .getResponse()
            .getStatus());
    MvcResult history =
        call(
            "GET",
            "/api/v1/evidence-provenance/documents/" + f.documentId(),
            f.member(),
            f.tenantId(),
            null);
    assertEquals(3, json.readTree(history.getResponse().getContentAsString()).size());
    assertEquals(3, auditCount(f.tenantId(), "EVIDENCE_PROVENANCE_RECORDED"));
    assertEquals(2, auditCount(f.tenantId(), "EVIDENCE_PROVENANCE_SUPERSEDED"));
    assertEquals(1, auditCount(f.tenantId(), "EVIDENCE_PROVENANCE_REVIEWED"));

    // Document and citation untouched.
    assertEquals(
        "Ready",
        admin.queryForObject(
            "SELECT processing_status FROM public.documents WHERE id = ?",
            String.class,
            f.documentId()));
    assertEquals(
        "controls operate",
        admin.queryForObject(
            "SELECT quote_text FROM public.evidence_records WHERE id = ?",
            String.class,
            f.evidenceId()));
  }

  @Test
  void currentValidityAndForeignTenantIsolation() throws Exception {
    Fixture f = fixture();
    LocalDate today = LocalDate.now();
    JsonNode current =
        recordOk(f, f.member(), body("VENDOR", "Acme", today.minusMonths(1), today.plusMonths(6)));
    assertEquals("CURRENT", current.path("validityStatus").asText());
    UUID provenanceId = UUID.fromString(current.path("id").asText());

    Fixture foreign = fixture();
    MvcResult foreignList =
        call("GET", "/api/v1/evidence-provenance", foreign.owner(), foreign.tenantId(), null);
    assertEquals(0, json.readTree(foreignList.getResponse().getContentAsString()).size());
    assertEquals(
        404,
        call(
                "GET",
                "/api/v1/evidence-provenance/documents/" + f.documentId(),
                foreign.owner(),
                foreign.tenantId(),
                null)
            .getResponse()
            .getStatus());
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/evidence-provenance/" + provenanceId + "/review",
                foreign.owner(),
                foreign.tenantId(),
                "{\"note\":\"foreign\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        call(
                "GET",
                "/api/v1/evidence-provenance?validityStatus=STALE",
                f.owner(),
                f.tenantId(),
                null)
            .getResponse()
            .getStatus());
  }

  @Test
  void concurrentRecordsLeaveExactlyOneCurrent() throws Exception {
    Fixture f = fixture();
    List<Callable<String>> calls =
        List.of(
            () -> record(f, f.memberId(), "Acme"),
            () -> record(f, f.ownerId(), "Other LLP"),
            () -> record(f, f.adminId(), "Third"),
            () -> record(f, f.memberId(), "Fourth"));
    try (var pool = Executors.newFixedThreadPool(4)) {
      List<Future<String>> futures = new ArrayList<>();
      for (Callable<String> call : calls) {
        futures.add(pool.submit(call));
      }
      for (Future<String> future : futures) {
        assertEquals("recorded", future.get());
      }
    }
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.evidence_provenance_records"
                + " WHERE tenant_id = ? AND record_status = 'ACTIVE'",
            Integer.class,
            f.tenantId()));
    assertEquals(
        4,
        admin.queryForObject(
            "SELECT count(*) FROM public.evidence_provenance_records WHERE tenant_id = ?",
            Integer.class,
            f.tenantId()));
    assertEquals(4, auditCount(f.tenantId(), "EVIDENCE_PROVENANCE_RECORDED"));
    assertEquals(3, auditCount(f.tenantId(), "EVIDENCE_PROVENANCE_SUPERSEDED"));
  }

  private String record(Fixture f, UUID userId, String issuer) {
    try {
      service.record(
          f.tenantId(),
          userId,
          f.documentId(),
          "VENDOR",
          issuer,
          null,
          LocalDate.now().minusMonths(1),
          LocalDate.now().plusMonths(6),
          "scope",
          null);
      return "recorded";
    } catch (ApiException e) {
      return e.code();
    }
  }

  @Test
  void failedAuditAppendRollsBackTheRecord() throws Exception {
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
    EvidenceProvenanceService failingService =
        new EvidenceProvenanceService(repository, failing, transactionManager, json);
    assertThrows(
        IllegalStateException.class,
        () ->
            failingService.record(
                f.tenantId(),
                f.memberId(),
                f.documentId(),
                "UNKNOWN",
                null,
                null,
                null,
                null,
                "scope unknown",
                null));
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.evidence_provenance_records WHERE tenant_id = ?",
            Integer.class,
            f.tenantId()));
  }
}
