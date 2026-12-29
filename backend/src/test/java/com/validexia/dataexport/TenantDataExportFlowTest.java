package com.validexia.dataexport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tenant data export (M3.54): owner-only structured JSON bundle with manifest counts and a
 * verifiable checksum, foreign-tenant isolation, secrets excluded by explicit column lists, and the
 * export itself audited. Synthetic tokens only.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class TenantDataExportFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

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

  private UUID tenant(String name) {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, ?, ?)",
        tenantId,
        name,
        "t-" + tenantId);
    return tenantId;
  }

  @Test
  void ownerExportContainsSectionsCountsChecksumAndNoSecrets() throws Exception {
    UUID tenantId = tenant("Export Tenant");
    String suffix = UUID.randomUUID().toString();
    String owner = "export-owner-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    addUser("export-member-" + suffix, tenantId, "member");

    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Export Vendor', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    admin.update(
        "INSERT INTO public.documents (tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, uploaded_by_user_id)"
            + " VALUES (?, ?, 'soc2.pdf', 'application/pdf', 123, 'abc123',"
            + " 'secret-storage-key-value', ?)",
        tenantId,
        vendorId,
        ownerId);
    admin.update(
        "INSERT INTO public.tenant_member_invitations (tenant_id, invitee_subject,"
            + " invited_by_user_id, role, status, expires_at)"
            + " VALUES (?, 'secret-invitee-subject', ?, 'member', 'PENDING', now() + interval '7 days')",
        tenantId,
        ownerId);

    MvcResult result =
        mvc.perform(
                get("/api/v1/tenant-data-export")
                    .header("Authorization", "Bearer " + token(owner))
                    .header("X-Tenant-Id", tenantId.toString()))
            .andReturn();
    assertEquals(
        200,
        result.getResponse().getStatus(),
        () -> "export failed: " + result.getResponse().getContentAsString());
    assertTrue(
        result
            .getResponse()
            .getHeader(HttpHeaders.CONTENT_DISPOSITION)
            .contains("attachment"));
    String body = result.getResponse().getContentAsString();
    JsonNode bundle = json.readTree(body);
    JsonNode manifest = bundle.get("manifest");
    JsonNode sections = bundle.get("sections");

    assertEquals(1, manifest.get("schemaVersion").asInt());
    assertEquals(tenantId.toString(), manifest.get("tenantId").asText());
    assertEquals(1, manifest.get("counts").get("vendors").asInt());
    assertEquals(2, manifest.get("counts").get("members").asInt());
    assertEquals(1, manifest.get("counts").get("documents").asInt());
    assertEquals(1, manifest.get("counts").get("invitations").asInt());
    assertEquals("Export Vendor", sections.get("vendors").get(0).get("name").asText());
    assertEquals("Export Tenant", sections.get("tenant").get("name").asText());
    assertTrue(sections.has("auditLog"));
    assertTrue(sections.has("riskAcceptances"));
    assertTrue(sections.has("vendorControlAssessments"));

    // Checksum verifies over the sections payload exactly as delivered.
    String recomputed =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsString(sections).getBytes(StandardCharsets.UTF_8)));
    assertEquals(manifest.get("checksumSha256").asText(), recomputed);
    assertEquals(
        manifest.get("checksumSha256").asText(),
        result.getResponse().getHeader("X-Export-Checksum-Sha256"));

    // Secrets never leave: storage keys, external subjects, invitee subjects.
    assertFalse(body.contains("secret-storage-key-value"), "storage key leaked");
    assertFalse(body.contains("secret-invitee-subject"), "invitee subject leaked");
    assertFalse(body.contains(owner), "external subject leaked");
    assertFalse(body.contains("storage_key"), "storage_key column leaked");
    assertFalse(body.contains("external_subject"), "external_subject column leaked");

    // The export itself is audited (counts/checksum only).
    Integer auditCount =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'TENANT_DATA_EXPORTED'",
            Integer.class,
            tenantId.toString());
    assertEquals(1, auditCount);
  }

  @Test
  void nonOwnerDeniedAndForeignTenantIsolated() throws Exception {
    UUID tenantId = tenant("Isolated Tenant");
    UUID foreignId = tenant("Foreign Tenant");
    String suffix = UUID.randomUUID().toString();
    String owner = "iso-owner-" + suffix;
    String adminUser = "iso-admin-" + suffix;
    String member = "iso-member-" + suffix;
    String foreignOwner = "iso-foreign-" + suffix;
    addUser(owner, tenantId, "owner");
    addUser(adminUser, tenantId, "admin");
    addUser(member, tenantId, "member");
    addUser(foreignOwner, foreignId, "owner");
    admin.update(
        "INSERT INTO public.vendors (tenant_id, name, code) VALUES (?, 'Foreign Secret Vendor', ?)",
        foreignId,
        "V-" + UUID.randomUUID());

    for (String subject : new String[] {adminUser, member}) {
      mvc.perform(
              get("/api/v1/tenant-data-export")
                  .header("Authorization", "Bearer " + token(subject))
                  .header("X-Tenant-Id", tenantId.toString()))
          .andExpect(status().isForbidden());
    }
    // Foreign owner selecting this tenant is not a member: never a successful export.
    MvcResult foreign =
        mvc.perform(
                get("/api/v1/tenant-data-export")
                    .header("Authorization", "Bearer " + token(foreignOwner))
                    .header("X-Tenant-Id", tenantId.toString()))
            .andReturn();
    assertTrue(foreign.getResponse().getStatus() >= 400);

    MvcResult own =
        mvc.perform(
                get("/api/v1/tenant-data-export")
                    .header("Authorization", "Bearer " + token(owner))
                    .header("X-Tenant-Id", tenantId.toString()))
            .andExpect(status().isOk())
            .andReturn();
    assertFalse(
        own.getResponse().getContentAsString().contains("Foreign Secret Vendor"),
        "foreign tenant data leaked into export");
  }
}
