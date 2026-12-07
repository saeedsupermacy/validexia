package com.validexia.arrangements;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * End-to-end arrangement register flows through the real filter chain: create, read, list and
 * full-replace update for one tenant; a second tenant sees none of it; server-side validation
 * rejects bad materiality, bad dates, foreign vendors and foreign owners with accurate 400s; and
 * successful mutations land in the tenant's audit chain.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ArrangementFlowTest {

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

  /** Creates a tenant and a provisioned admin member; returns the tenant id. */
  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Arrangement Tenant', ?)",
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

  private UUID createVendor(String token, UUID tenantId, String code) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\"CloudScale Infrastructure\",\"code\":\""
                            + code
                            + "\",\"criticality\":\"Tier 1\",\"tieringComplete\":false}"))
            .andExpect(status().isOk())
            .andReturn();
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).get("id").asText());
  }

  private static String createBody(UUID vendorId) {
    return "{\"vendorId\":\""
        + vendorId
        + "\",\"serviceName\":\"Cloud hosting\",\"businessFunction\":\"Payments platform\","
        + "\"materiality\":\"Material\",\"materialityBasis\":\"Failure would halt payments\","
        + "\"startDate\":\"2026-01-01\"}";
  }

  private JsonNode createArrangement(String token, UUID tenantId, UUID vendorId) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/arrangements")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(createBody(vendorId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.serviceName").value("Cloud hosting"))
            .andExpect(jsonPath("$.materiality").value("Material"))
            .andExpect(jsonPath("$.status").value("Active"))
            .andExpect(jsonPath("$.startDate").value("2026-01-01"))
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  @Test
  void arrangementLifecycleEndToEnd() throws Exception {
    String subject = "arr-flow-admin";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-1");

    JsonNode created = createArrangement(token, tenantId, vendorId);
    String arrangementId = created.get("id").asText();

    mvc.perform(
            get("/api/v1/arrangements/" + arrangementId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.vendorId").value(vendorId.toString()))
        .andExpect(jsonPath("$.businessFunction").value("Payments platform"));

    mvc.perform(
            get("/api/v1/arrangements")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(arrangementId));

    String updateBody =
        "{\"vendorId\":\""
            + vendorId
            + "\",\"serviceName\":\"Cloud hosting\",\"businessFunction\":\"Payments platform\","
            + "\"materiality\":\"Not Material\",\"materialityBasis\":\"Re-assessed: substitutable\","
            + "\"status\":\"Ended\",\"startDate\":\"2026-01-01\",\"endDate\":\"2026-11-30\"}";
    mvc.perform(
            put("/api/v1/arrangements/" + arrangementId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(updateBody))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.materiality").value("Not Material"))
        .andExpect(jsonPath("$.status").value("Ended"))
        .andExpect(jsonPath("$.endDate").value("2026-11-30"));

    Integer createdEvents =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'ARRANGEMENT_CREATED' AND entity_id = ?",
            Integer.class,
            tenantId.toString(),
            arrangementId);
    assertEquals(1, createdEvents);
    Integer updatedEvents =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'ARRANGEMENT_UPDATED' AND entity_id = ?",
            Integer.class,
            tenantId.toString(),
            arrangementId);
    assertEquals(1, updatedEvents);
  }

  @Test
  void tenantsCannotSeeEachOthersArrangements() throws Exception {
    String subjectA = "arr-iso-a";
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    UUID vendorA = createVendor(tokenA, tenantA, "VND-ARR-A");
    String arrangementId = createArrangement(tokenA, tenantA, vendorA).get("id").asText();

    String subjectB = "arr-iso-b";
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);

    mvc.perform(
            get("/api/v1/arrangements")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));

    mvc.perform(
            get("/api/v1/arrangements/" + arrangementId)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("arrangement_not_found"));
  }

  @Test
  void tenantHeaderIsRequired() throws Exception {
    String subject = "arr-header-admin";
    String token = token(subject);
    tenantWithMember(subject);
    mvc.perform(get("/api/v1/arrangements").header("Authorization", "Bearer " + token))
        .andExpect(status().isBadRequest());
  }

  @Test
  void createWithMissingServiceNameIsA400() throws Exception {
    String subject = "arr-val-name";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-2");
    mvc.perform(
            post("/api/v1/arrangements")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"vendorId\":\"" + vendorId + "\",\"materiality\":\"Material\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("serviceName is required"));
  }

  @Test
  void createWithUnknownMaterialityIsA400AboutMateriality() throws Exception {
    String subject = "arr-val-mat";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-3");
    mvc.perform(
            post("/api/v1/arrangements")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"vendorId\":\""
                        + vendorId
                        + "\",\"serviceName\":\"Hosting\",\"materiality\":\"Critical\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(
            jsonPath("$.message").value("materiality must be one of Material, Not Material"));
  }

  @Test
  void createWithEndDateBeforeStartDateIsA400() throws Exception {
    String subject = "arr-val-dates";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-4");
    mvc.perform(
            post("/api/v1/arrangements")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"vendorId\":\""
                        + vendorId
                        + "\",\"serviceName\":\"Hosting\",\"materiality\":\"Material\","
                        + "\"startDate\":\"2026-06-01\",\"endDate\":\"2026-01-01\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("endDate must not be before startDate"));
  }

  @Test
  void createWithVendorFromAnotherTenantIsA400() throws Exception {
    String subjectA = "arr-xvendor-a";
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);

    String subjectB = "arr-xvendor-b";
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);
    UUID vendorB = createVendor(tokenB, tenantB, "VND-ARR-B");

    mvc.perform(
            post("/api/v1/arrangements")
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(vendorB)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("vendorId does not belong to this tenant"));
  }

  @Test
  void createWithNonexistentOwnerIsA400() throws Exception {
    String subject = "arr-val-owner";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-5");
    mvc.perform(
            post("/api/v1/arrangements")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"vendorId\":\""
                        + vendorId
                        + "\",\"serviceName\":\"Hosting\",\"materiality\":\"Material\","
                        + "\"ownerUserId\":\""
                        + UUID.randomUUID()
                        + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("ownerUserId does not reference an existing user"));
  }

  @Test
  void updateWithoutMaterialityIsA400NamingTheField() throws Exception {
    String subject = "arr-val-upd";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ARR-6");
    String arrangementId = createArrangement(token, tenantId, vendorId).get("id").asText();
    mvc.perform(
            put("/api/v1/arrangements/" + arrangementId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"vendorId\":\""
                        + vendorId
                        + "\",\"serviceName\":\"Hosting\",\"status\":\"Active\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("materiality is required"));
  }
}
