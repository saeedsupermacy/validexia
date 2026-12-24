package com.validexia.vendors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.time.Instant;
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
 * M3.28 vendor risk input foundation: explicit not-assessed/incomplete/complete input states,
 * append-only provenance history, Tier 3 explicitness, tenant isolation. No score exists.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class VendorRiskInputFlowTest {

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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Risk Input Tenant', ?)",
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

  private JsonNode createVendor(String token, UUID tenantId, String body) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private MvcResult postInput(String token, UUID tenantId, UUID vendorId, String body)
      throws Exception {
    return mvc.perform(
            post("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn();
  }

  @Test
  void riskInputLifecycleExplicitnessAndIsolation() throws Exception {
    String subject = "risk-input-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID userId = directory.findUser(subject).orElseThrow().userId();

    // Omitted criticality: Tier 3 stored but explicitly NOT explicit (no masquerade).
    JsonNode vendor =
        createVendor(
            token, tenantId, "{\"name\":\"Acme\",\"code\":\"VND-RI-1\",\"tieringComplete\":false}");
    UUID vendorId = UUID.fromString(vendor.path("id").asText());
    assertEquals("Tier 3", vendor.path("criticality").asText());
    assertEquals(false, vendor.path("criticalityExplicit").asBoolean());

    // Explicit Tier 3 is distinguishable.
    JsonNode explicit =
        createVendor(
            token,
            tenantId,
            "{\"name\":\"Beta\",\"code\":\"VND-RI-2\",\"criticality\":\"Tier 3\","
                + "\"tieringComplete\":true}");
    assertEquals(true, explicit.path("criticalityExplicit").asBoolean());

    // New vendor: NOT_ASSESSED, all dimensions explicit, no score-like fields.
    mvc.perform(
            get("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.inputStatus").value("NOT_ASSESSED"))
        .andExpect(jsonPath("$.dimensions.length()").value(3))
        .andExpect(jsonPath("$.dimensions[0].state").value("NOT_ASSESSED"))
        .andExpect(jsonPath("$.score").doesNotExist())
        .andExpect(jsonPath("$.confidence").doesNotExist());

    // Invalid dimension/state/rationale rejected.
    assertEquals(
        400,
        postInput(
                token,
                tenantId,
                vendorId,
                "{\"dimension\":\"TIER\",\"assessmentState\":\"ASSESSED\",\"rationale\":\"x\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        postInput(
                token,
                tenantId,
                vendorId,
                "{\"dimension\":\"DATA_ACCESSED\",\"assessmentState\":\"LOW\",\"rationale\":\"x\"}")
            .getResponse()
            .getStatus());
    assertEquals(
        400,
        postInput(
                token,
                tenantId,
                vendorId,
                "{\"dimension\":\"DATA_ACCESSED\",\"assessmentState\":\"ASSESSED\",\"rationale\":\" \"}")
            .getResponse()
            .getStatus());

    // Record ASSESSED (client actor/tenant fields ignored; assessor = principal).
    MvcResult recorded =
        postInput(
            token,
            tenantId,
            vendorId,
            "{\"dimension\":\"DATA_ACCESSED\",\"assessmentState\":\"ASSESSED\","
                + "\"rationale\":\"Processes customer PII in EU region\","
                + "\"sourceDescription\":\"DPA dated 2026-01-01\","
                + "\"assessedByUserId\":\""
                + UUID.randomUUID()
                + "\",\"tenantId\":\""
                + UUID.randomUUID()
                + "\"}");
    assertEquals(200, recorded.getResponse().getStatus());
    JsonNode view = json.readTree(recorded.getResponse().getContentAsString());
    assertEquals("INCOMPLETE", view.path("inputStatus").asText());
    assertEquals("ASSESSED", view.path("dimensions").get(0).path("state").asText());
    assertEquals(
        userId.toString(),
        view.path("dimensions").get(0).path("assessedByUserId").asText(),
        "assessor must be the verified principal, never client-supplied");
    assertEquals(1, view.path("dimensions").get(0).path("historyCount").asInt());

    // UNKNOWN is explicit and keeps inputs INCOMPLETE.
    postInput(
        token,
        tenantId,
        vendorId,
        "{\"dimension\":\"SUBSTITUTABILITY\",\"assessmentState\":\"UNKNOWN\","
            + "\"rationale\":\"No exit analysis performed yet\"}");
    postInput(
        token,
        tenantId,
        vendorId,
        "{\"dimension\":\"BUSINESS_IMPACT\",\"assessmentState\":\"ASSESSED\","
            + "\"rationale\":\"Supports core billing path\"}");
    mvc.perform(
            get("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(jsonPath("$.inputStatus").value("INCOMPLETE"))
        .andExpect(jsonPath("$.dimensions[2].state").value("UNKNOWN"));

    // Update appends history; latest wins, prior retained, then COMPLETE inputs.
    MvcResult updated =
        postInput(
            token,
            tenantId,
            vendorId,
            "{\"dimension\":\"SUBSTITUTABILITY\",\"assessmentState\":\"ASSESSED\","
                + "\"rationale\":\"Two qualified alternatives identified in exit review\"}");
    JsonNode complete = json.readTree(updated.getResponse().getContentAsString());
    assertEquals("COMPLETE", complete.path("inputStatus").asText());
    assertEquals(2, complete.path("dimensions").get(2).path("historyCount").asInt());
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM public.vendor_risk_input_assessments WHERE vendor_id = ?",
            Integer.class,
            vendorId);
    assertEquals(4, rows);
    Integer auditRows =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'VENDOR_RISK_INPUT_RECORDED'",
            Integer.class,
            tenantId.toString());
    assertEquals(4, auditRows, "each recording audited atomically");

    // Append-only: even admin-role direct update/delete hits the guard trigger.
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.vendor_risk_input_assessments SET rationale = 'x'"
                    + " WHERE vendor_id = ?",
                vendorId));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "DELETE FROM public.vendor_risk_input_assessments WHERE vendor_id = ?", vendorId));

    // Cross-tenant: foreign vendor is safe not-found for read and write.
    String otherSubject = "risk-input-other-" + UUID.randomUUID();
    String otherToken = token(otherSubject);
    UUID otherTenant = tenantWithMember(otherSubject);
    mvc.perform(
            get("/api/v1/vendors/" + vendorId + "/risk-inputs")
                .header("Authorization", "Bearer " + otherToken)
                .header("X-Tenant-Id", otherTenant))
        .andExpect(status().isNotFound());
    assertEquals(
        404,
        postInput(
                otherToken,
                otherTenant,
                vendorId,
                "{\"dimension\":\"DATA_ACCESSED\",\"assessmentState\":\"ASSESSED\","
                    + "\"rationale\":\"foreign\"}")
            .getResponse()
            .getStatus());
  }
}
