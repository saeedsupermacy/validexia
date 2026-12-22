package com.validexia.dependencies;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/**
 * End-to-end Vendor Dependency Intelligence flows (M3.6) through the real filter chain: the
 * overview composes only persisted relationships (arrangement -> vendor, vendor -> system via
 * grant), counts distinguish unverified/confirmed/revoked, missing relationships are reported as
 * missing rather than absent, an arrangement never inherits its vendor's systems, filters and
 * pagination bound the page, invalid filters are 400s, and another tenant sees none of it —
 * direct-id detail reads across tenants are 404s.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class DependencyFlowTest {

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
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Dependency Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String token = token(subject);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'admin')",
        userId,
        tenantId);
    return tenantId;
  }

  private UUID postForId(String token, UUID tenantId, String path, String body) throws Exception {
    MvcResult result =
        mvc.perform(
                post(path)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().is2xxSuccessful())
            .andReturn();
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).get("id").asText());
  }

  private UUID createVendor(String token, UUID tenantId, String name, String code)
      throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/vendors",
        "{\"name\":\""
            + name
            + "\",\"code\":\""
            + code
            + "\",\"criticality\":\"Tier 1\",\"tieringComplete\":false}");
  }

  private UUID createSystem(String token, UUID tenantId, String name) throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/internal-systems",
        "{\"name\":\"" + name + "\",\"description\":null,\"ownerUserId\":null}");
  }

  private UUID createGrant(
      String token, UUID tenantId, UUID vendorId, UUID systemId, String privilege)
      throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/access-grants",
        "{\"vendorId\":\""
            + vendorId
            + "\",\"internalSystemId\":\""
            + systemId
            + "\",\"privilegeLevel\":\""
            + privilege
            + "\",\"accessMethod\":\"API\",\"sourceKind\":\"Customer Entered\"}");
  }

  private UUID createArrangement(String token, UUID tenantId, UUID vendorId, String service)
      throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/arrangements",
        "{\"vendorId\":\""
            + vendorId
            + "\",\"serviceName\":\""
            + service
            + "\",\"materiality\":\"Material\"}");
  }

  private JsonNode overview(String token, UUID tenantId, String query) throws Exception {
    MvcResult result =
        mvc.perform(
                get("/api/v1/dependencies/overview" + query)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  @Test
  void overviewComposesOnlyRecordedRelationshipsWithHonestCounts() throws Exception {
    String subject = "dep-overview-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);

    UUID cloudVendor = createVendor(token, tenantId, "CloudScale", "VND-DEP-1");
    UUID lonelyVendor = createVendor(token, tenantId, "NoGrants Ltd", "VND-DEP-2");
    UUID iam = createSystem(token, tenantId, "IAM");
    UUID ledger = createSystem(token, tenantId, "Ledger");
    createSystem(token, tenantId, "Untouched System");

    UUID confirmedGrant = createGrant(token, tenantId, cloudVendor, iam, "Admin");
    mvc.perform(
            post("/api/v1/access-grants/" + confirmedGrant + "/confirm")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk());
    UUID revokedGrant = createGrant(token, tenantId, cloudVendor, ledger, "Read");
    mvc.perform(
            post("/api/v1/access-grants/" + revokedGrant + "/revoke")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"contract ended\"}"))
        .andExpect(status().isOk());
    mvc.perform(
            put("/api/v1/vendors/" + cloudVendor + "/dependent-systems")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"name\":\"Payments Ledger (name only)\"}]"))
        .andExpect(status().isOk());
    createArrangement(token, tenantId, cloudVendor, "Cloud hosting");
    createArrangement(token, tenantId, cloudVendor, "Backup service");

    JsonNode overview = overview(token, tenantId, "");
    JsonNode counts = overview.get("counts");
    assertEquals(2, counts.get("arrangements").asLong());
    assertEquals(2, counts.get("materialArrangements").asLong());
    assertEquals(2, counts.get("vendors").asLong());
    assertEquals(3, counts.get("internalSystems").asLong());
    assertEquals(2, counts.get("recordedAccessRelationships").asLong());
    assertEquals(1, counts.get("activeGrants").asLong());
    assertEquals(1, counts.get("revokedGrants").asLong());
    assertEquals(1, counts.get("unverifiedGrants").asLong());
    assertEquals(1, counts.get("confirmedGrants").asLong());
    assertEquals(2, counts.get("grantsWithoutEvidence").asLong());
    assertEquals(1, counts.get("vendorsWithNoRecordedGrant").asLong());
    assertEquals(1, counts.get("systemsWithNoRecordedGrant").asLong());
    assertEquals(1, counts.get("vendorsOnMultipleSystems").asLong());
    // 2 arrangement->vendor + 2 vendor->system relationships, nothing invented.
    assertEquals(4, overview.get("totalRelationships").asLong());
    assertEquals(4, overview.get("relationships").size());
    assertTrue(overview.get("gaps").toString().contains("not proof"));
    assertTrue(overview.get("gaps").toString().contains("no expiry date"));
    assertTrue(
        overview.get("gaps").toString().contains("dependent-system name record"),
        "unlinked dependent-system names must surface as a gap, not a relationship");

    // Filters: status matches lifecycle or verification axis; privilege narrows access rows.
    assertEquals(
        1, overview(token, tenantId, "?status=Revoked").get("totalRelationships").asLong());
    assertEquals(
        1, overview(token, tenantId, "?status=Confirmed").get("totalRelationships").asLong());
    assertEquals(
        1, overview(token, tenantId, "?privilegeLevel=Admin").get("totalRelationships").asLong());
    assertEquals(
        4,
        overview(token, tenantId, "?vendorId=" + cloudVendor).get("totalRelationships").asLong());
    assertEquals(
        0,
        overview(token, tenantId, "?vendorId=" + lonelyVendor).get("totalRelationships").asLong());
    assertEquals(
        1, overview(token, tenantId, "?systemId=" + iam).get("totalRelationships").asLong());

    // Pagination bounds the page; counts stay portfolio-wide.
    JsonNode page = overview(token, tenantId, "?limit=2&offset=3");
    assertEquals(1, page.get("relationships").size());
    assertEquals(4, page.get("totalRelationships").asLong());
    assertEquals(2, page.get("counts").get("vendors").asLong());
  }

  @Test
  void arrangementDetailNeverInheritsVendorSystems() throws Exception {
    String subject = "dep-arrangement-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    UUID vendor = createVendor(token, tenantId, "CloudScale", "VND-DEP-3");
    UUID system = createSystem(token, tenantId, "IAM");
    createGrant(token, tenantId, vendor, system, "Write");
    UUID arrangement = createArrangement(token, tenantId, vendor, "Cloud hosting");

    mvc.perform(
            get("/api/v1/dependencies/arrangements/" + arrangement)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.entity.type").value("arrangement"))
        .andExpect(jsonPath("$.relationships.length()").value(1))
        .andExpect(jsonPath("$.relationships[0].type").value("arrangement_vendor"))
        .andExpect(jsonPath("$.vendorAccessRelationships.length()").value(1))
        .andExpect(jsonPath("$.vendorAccessRelationships[0].type").value("vendor_system_access"))
        .andExpect(
            jsonPath("$.gaps[0]").value(org.hamcrest.Matchers.containsString("must not be read")));

    mvc.perform(
            get("/api/v1/dependencies/vendors/" + vendor)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.relationships.length()").value(2));

    mvc.perform(
            get("/api/v1/dependencies/systems/" + system)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.relationships.length()").value(1))
        .andExpect(jsonPath("$.relationships[0].verificationStatus").value("Unverified"));
  }

  @Test
  void emptyPortfolioAndValidationAndTenantIsolation() throws Exception {
    String subject = "dep-empty-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);

    JsonNode overview = overview(token, tenantId, "");
    assertEquals(0, overview.get("totalRelationships").asLong());
    assertEquals(0, overview.get("counts").get("vendors").asLong());

    mvc.perform(
            get("/api/v1/dependencies/overview?status=Expired")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/dependencies/overview?limit=0")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/dependencies/overview?offset=-1")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/dependencies/overview").header("Authorization", "Bearer " + token))
        .andExpect(status().isBadRequest());

    // Another tenant's vendor id is not found here, and vice versa.
    String otherSubject = "dep-other-" + UUID.randomUUID();
    UUID otherTenant = tenantWithMember(otherSubject);
    String otherToken = token(otherSubject);
    UUID otherVendor = createVendor(otherToken, otherTenant, "Other Vendor", "VND-DEP-4");
    mvc.perform(
            get("/api/v1/dependencies/vendors/" + otherVendor)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isNotFound());
    assertEquals(0, overview(token, tenantId, "").get("counts").get("vendors").asLong());
  }
}
