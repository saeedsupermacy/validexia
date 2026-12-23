package com.validexia.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * End-to-end Audit Log flows through the real filter chain (M3.16): paginated stable listing,
 * server-side structured filters with half-open UTC boundaries, invalid-filter rejection, safe
 * detail with redaction and chain hashes, owner/admin-only authorization, tenant isolation for
 * reads and verification (no cross-tenant oracle), honest VERIFIED / FAILED / INCOMPLETE states,
 * and the M3.15 audited-export regression (a report export appears as a persisted audit event).
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-audit-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class AuditLogFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired AuditService audit;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private static final JsonMapper json = JsonMapper.builder().build();

  private record Fixture(
      UUID tenantId, String ownerSubject, UUID ownerId, String memberSubject, UUID memberId) {}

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

  private Fixture fixture(String label) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, ?, ?)",
        tenantId,
        label,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String ownerSubject = "audit-owner-" + suffix;
    String memberSubject = "audit-member-" + suffix;
    UUID ownerId = addUser(ownerSubject, tenantId, "owner");
    UUID memberId = addUser(memberSubject, tenantId, "member");
    return new Fixture(tenantId, ownerSubject, ownerId, memberSubject, memberId);
  }

  private MvcResult call(String subject, UUID tenantId, String path) throws Exception {
    var request = get(URI.create(path)).header("Authorization", "Bearer " + token(subject));
    if (tenantId != null) {
      request.header("X-Tenant-Id", tenantId);
    }
    return mvc.perform(request).andReturn();
  }

  private JsonNode ok(String subject, UUID tenantId, String path) throws Exception {
    MvcResult result = call(subject, tenantId, path);
    assertEquals(
        200,
        result.getResponse().getStatus(),
        path + " -> " + result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private JsonNode verify(String subject, UUID tenantId) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/audit-log/verify")
                    .header("Authorization", "Bearer " + token(subject))
                    .header("X-Tenant-Id", tenantId))
            .andReturn();
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  @Test
  void listingPaginationFiltersAndDetailAreRealAndStable() throws Exception {
    Fixture f = fixture("audit-list");
    UUID vendor = UUID.randomUUID();
    UUID first =
        audit.appendForTenant(
            f.tenantId(),
            f.ownerId(),
            "VENDOR_CREATED",
            "VENDOR",
            vendor.toString(),
            "{\"name\":\"Acme\",\"apiKey\":\"should-not-leak\"}");
    audit.appendForTenant(
        f.tenantId(), f.memberId(), "REPORT_EXPORTED", "REPORT", "overview", "{}");
    audit.appendForTenant(
        f.tenantId(), f.ownerId(), "VENDOR_UPDATED", "VENDOR", vendor.toString(), "{}");

    JsonNode page = ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log");
    assertEquals(
        "Audit Log displays persisted audit events generated by supported Validexia operations."
            + " It does not prove that every external action or every business change has been"
            + " captured.",
        page.get("notice").asText());
    assertEquals(3, page.get("total").asLong());
    assertEquals(25, page.get("limit").asInt());
    // Newest first, stable chain order; list rows carry no payload or hashes.
    assertEquals("VENDOR_UPDATED", page.get("events").get(0).get("action").asText());
    assertEquals(3, page.get("events").get(0).get("seq").asLong());
    assertFalse(page.get("events").get(0).has("details"));
    assertFalse(page.get("events").get(0).has("eventHash"));

    JsonNode secondPage = ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?limit=2&offset=2");
    assertEquals(3, secondPage.get("total").asLong());
    assertEquals(1, secondPage.get("events").size());
    assertEquals("VENDOR_CREATED", secondPage.get("events").get(0).get("action").asText());

    // Structured filters, individually and combined.
    assertEquals(
        1,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?action=REPORT_EXPORTED")
            .get("total")
            .asLong());
    assertEquals(
        2,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?entityType=VENDOR")
            .get("total")
            .asLong());
    assertEquals(
        2,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?entityId=" + vendor)
            .get("total")
            .asLong());
    assertEquals(
        2,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?actorId=" + f.ownerId())
            .get("total")
            .asLong());
    assertEquals(
        3,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?actorType=USER")
            .get("total")
            .asLong());
    assertEquals(
        1,
        ok(
                f.ownerSubject(),
                f.tenantId(),
                "/api/v1/audit-log?entityType=VENDOR&action=VENDOR_CREATED")
            .get("total")
            .asLong());
    // Half-open UTC date range: everything is after 2020 and before 2100, nothing before 2020.
    assertEquals(
        3,
        ok(
                f.ownerSubject(),
                f.tenantId(),
                "/api/v1/audit-log?from=2020-01-01T00:00:00Z&to=2100-01-01T00:00:00Z")
            .get("total")
            .asLong());
    assertEquals(
        0,
        ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?to=2020-01-01T00:00:00Z")
            .get("total")
            .asLong());

    // Detail: persisted fields, redacted credential-shaped keys, chain hashes.
    JsonNode detail = ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log/" + first);
    assertEquals(1, detail.get("seq").asLong());
    assertEquals("Acme", detail.get("details").get("name").asText());
    assertEquals("[redacted]", detail.get("details").get("apiKey").asText());
    assertEquals("0".repeat(64), detail.get("prevHash").asText());
    assertEquals(64, detail.get("eventHash").asText().length());

    // Invalid filters are rejected, never ignored.
    for (String path :
        new String[] {
          "/api/v1/audit-log?action=lowercase",
          "/api/v1/audit-log?entityType=Vendor",
          "/api/v1/audit-log?limit=0",
          "/api/v1/audit-log?limit=101",
          "/api/v1/audit-log?offset=-1",
          "/api/v1/audit-log?from=not-a-date",
          "/api/v1/audit-log?from=2100-01-01T00:00:00Z&to=2020-01-01T00:00:00Z",
          "/api/v1/audit-log/not-a-uuid"
        }) {
      assertEquals(400, call(f.ownerSubject(), f.tenantId(), path).getResponse().getStatus(), path);
    }
  }

  @Test
  void authorizationAndTenantIsolationFailClosed() throws Exception {
    Fixture a = fixture("audit-tenant-a");
    Fixture b = fixture("audit-tenant-b");
    UUID eventA =
        audit.appendForTenant(a.tenantId(), a.ownerId(), "VENDOR_CREATED", "VENDOR", "v1", "{}");
    audit.appendForTenant(b.tenantId(), b.ownerId(), "VENDOR_CREATED", "VENDOR", "v2", "{}");

    // Members cannot read or verify; missing tenant selection is rejected.
    assertEquals(
        403, call(a.memberSubject(), a.tenantId(), "/api/v1/audit-log").getResponse().getStatus());
    assertEquals(
        403,
        mvc.perform(
                post("/api/v1/audit-log/verify")
                    .header("Authorization", "Bearer " + token(a.memberSubject()))
                    .header("X-Tenant-Id", a.tenantId()))
            .andReturn()
            .getResponse()
            .getStatus());
    assertEquals(400, call(a.ownerSubject(), null, "/api/v1/audit-log").getResponse().getStatus());

    // Tenant B sees only its own chain; tenant A's event is indistinguishable from missing.
    JsonNode pageB = ok(b.ownerSubject(), b.tenantId(), "/api/v1/audit-log");
    assertEquals(1, pageB.get("total").asLong());
    assertEquals("v2", pageB.get("events").get(0).get("entityId").asText());
    assertEquals(
        404,
        call(b.ownerSubject(), b.tenantId(), "/api/v1/audit-log/" + eventA)
            .getResponse()
            .getStatus());

    // Verification always covers the caller's own chain only: tampering tenant A does not
    // change tenant B's result, and B learns nothing about A's first bad sequence.
    admin.update(
        "UPDATE public.audit_events SET action = 'FORGED' WHERE tenant_key = ? AND seq = 1",
        a.tenantId().toString());
    JsonNode verifyB = verify(b.ownerSubject(), b.tenantId());
    assertEquals("VERIFIED", verifyB.get("state").asText());
    assertEquals(1, verifyB.get("totalEvents").asLong());
    assertTrue(verifyB.get("firstBadSeq").isNull());

    // No mutation endpoints exist: the attempt is rejected and records nothing.
    int mutationStatus =
        mvc.perform(
                post("/api/v1/audit-log")
                    .header("Authorization", "Bearer " + token(a.ownerSubject()))
                    .header("X-Tenant-Id", a.tenantId()))
            .andReturn()
            .getResponse()
            .getStatus();
    assertTrue(mutationStatus >= 400, "status=" + mutationStatus);
    assertEquals(1, ok(a.ownerSubject(), a.tenantId(), "/api/v1/audit-log").get("total").asLong());
  }

  @Test
  void verificationStatesAreHonest() throws Exception {
    Fixture empty = fixture("audit-empty");
    JsonNode incomplete = verify(empty.ownerSubject(), empty.tenantId());
    assertEquals("INCOMPLETE", incomplete.get("state").asText());
    assertEquals(0, incomplete.get("totalEvents").asLong());
    assertEquals(0, incomplete.get("eventsChecked").asLong());

    Fixture f = fixture("audit-verify");
    audit.appendForTenant(f.tenantId(), f.ownerId(), "ONE", "SESSION", null, "{}");
    audit.appendForTenant(f.tenantId(), f.ownerId(), "TWO", "SESSION", null, "{}");
    audit.appendForTenant(f.tenantId(), f.ownerId(), "THREE", "SESSION", null, "{}");

    JsonNode verified = verify(f.ownerSubject(), f.tenantId());
    assertEquals("VERIFIED", verified.get("state").asText());
    assertEquals(3, verified.get("totalEvents").asLong());
    assertEquals(3, verified.get("eventsChecked").asLong());
    assertEquals(1, verified.get("firstSeq").asLong());
    assertEquals(3, verified.get("lastSeq").asLong());
    assertTrue(verified.get("firstBadSeq").isNull());
    assertFalse(verified.get("verifiedAt").asText().isBlank());

    admin.update(
        "UPDATE public.audit_events SET action = 'FORGED' WHERE tenant_key = ? AND seq = 2",
        f.tenantId().toString());
    JsonNode failed = verify(f.ownerSubject(), f.tenantId());
    assertEquals("FAILED", failed.get("state").asText());
    assertEquals(2, failed.get("firstBadSeq").asLong());
    assertTrue(failed.get("eventsChecked").isNull(), "partial checks are not invented");
    assertEquals(3, failed.get("totalEvents").asLong());
  }

  @Test
  void auditedReportExportAppearsAsPersistedEvent() throws Exception {
    Fixture f = fixture("audit-export-regression");
    MvcResult export =
        mvc.perform(
                get("/api/v1/reports/overview/export.csv")
                    .header("Authorization", "Bearer " + token(f.memberSubject()))
                    .header("X-Tenant-Id", f.tenantId()))
            .andReturn();
    assertEquals(200, export.getResponse().getStatus(), export.getResponse().getContentAsString());

    JsonNode page = ok(f.ownerSubject(), f.tenantId(), "/api/v1/audit-log?action=REPORT_EXPORTED");
    assertEquals(1, page.get("total").asLong());
    assertEquals("REPORT", page.get("events").get(0).get("entityType").asText());
    assertEquals(f.memberId().toString(), page.get("events").get(0).get("actorId").asText());
    assertEquals("VERIFIED", verify(f.ownerSubject(), f.tenantId()).get("state").asText());
  }
}
