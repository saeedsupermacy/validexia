package com.validexia.fourthparties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
 * End-to-end fourth-party flows (M3.7) through the real filter chain: records are born UNVERIFIED,
 * the proposer can never confirm their own record (even as admin), a plain member cannot confirm,
 * confirmation needs a verification note, material changes revert CONFIRMED to UNVERIFIED, terminal
 * records reject further transitions, arrangement associations enforce vendor consistency and
 * confirm independently of the vendor relationship, evidence linking follows the M1 rules,
 * dependent-system promotion is explicit and idempotent with the legacy row untouched, and another
 * tenant sees none of it.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class FourthPartyFlowTest {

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

  private UUID tenantWithMember(String subject, String role) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Fourth Party Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    addMember(tenantId, subject, role);
    return tenantId;
  }

  private void addMember(UUID tenantId, String subject, String role) throws Exception {
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
  }

  private MvcResult perform(
      org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder,
      String token,
      UUID tenantId)
      throws Exception {
    return mvc.perform(
            builder.header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenantId))
        .andReturn();
  }

  private JsonNode postJson(String token, UUID tenantId, String path, String body, int expected)
      throws Exception {
    MvcResult result =
        perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body), token, tenantId);
    assertEquals(
        expected, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    String content = result.getResponse().getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content);
  }

  private UUID postForId(String token, UUID tenantId, String path, String body) throws Exception {
    return UUID.fromString(postJson(token, tenantId, path, body, 200).get("id").asText());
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

  private UUID createEntity(String token, UUID tenantId, String name) throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/fourth-parties",
        "{\"name\":\"" + name + "\",\"partyType\":\"CLOUD_INFRASTRUCTURE_PROVIDER\"}");
  }

  private UUID createRelationship(String token, UUID tenantId, UUID vendorId, UUID entityId)
      throws Exception {
    return postForId(
        token,
        tenantId,
        "/api/v1/fourth-parties/vendor-relationships",
        "{\"vendorId\":\""
            + vendorId
            + "\",\"fourthPartyId\":\""
            + entityId
            + "\",\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\",\"dataHandled\":\"Customer PII\","
            + "\"residency\":\"eu-west-1\",\"sourceKind\":\"VENDOR_PROVIDED\"}");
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
  void confirmationAuthorityLifecycleAndMaterialChange() throws Exception {
    String proposerSubject = "fp-proposer-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(proposerSubject, "admin");
    String proposer = token(proposerSubject);
    String confirmerSubject = "fp-confirmer-" + UUID.randomUUID();
    addMember(tenantId, confirmerSubject, "owner");
    String confirmer = token(confirmerSubject);
    String memberSubject = "fp-member-" + UUID.randomUUID();
    addMember(tenantId, memberSubject, "member");
    String member = token(memberSubject);

    UUID vendor = createVendor(proposer, tenantId, "CloudScale", "VND-FP-1");
    UUID entity = createEntity(proposer, tenantId, "Hyperscale Cloud");
    UUID relationship = createRelationship(proposer, tenantId, vendor, entity);

    mvc.perform(
            get("/api/v1/fourth-parties/vendor-relationships/" + relationship)
                .header("Authorization", "Bearer " + proposer)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UNVERIFIED"))
        .andExpect(jsonPath("$.sourceKind").value("VENDOR_PROVIDED"));

    // The entity claim has its own lifecycle: born UNVERIFIED, proposer
    // cannot confirm, another owner/admin can.
    mvc.perform(
            get("/api/v1/fourth-parties/" + entity)
                .header("Authorization", "Bearer " + proposer)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.entity.status").value("UNVERIFIED"));
    postJson(
        proposer,
        tenantId,
        "/api/v1/fourth-parties/" + entity + "/confirm",
        "{\"verificationNote\":\"self\"}",
        403);
    JsonNode entityConfirmed =
        postJson(
            confirmer,
            tenantId,
            "/api/v1/fourth-parties/" + entity + "/confirm",
            "{\"verificationNote\":\"registry check\"}",
            200);
    assertEquals("CONFIRMED", entityConfirmed.get("status").asText());
    assertEquals(1, auditCount(tenantId, "FOURTH_PARTY_CONFIRMED"));

    String confirmPath = "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/confirm";
    // The proposer can never confirm their own record, even as admin.
    postJson(proposer, tenantId, confirmPath, "{\"verificationNote\":\"looks right\"}", 403);
    // A plain member cannot confirm at all.
    postJson(member, tenantId, confirmPath, "{\"verificationNote\":\"looks right\"}", 403);
    // Confirmation requires a documented basis.
    postJson(confirmer, tenantId, confirmPath, "{\"verificationNote\":\"  \"}", 400);
    JsonNode confirmed =
        postJson(
            confirmer,
            tenantId,
            confirmPath,
            "{\"verificationNote\":\"Checked vendor sub-processor list v14\"}",
            200);
    assertEquals("CONFIRMED", confirmed.get("status").asText());
    assertTrue(confirmed.hasNonNull("verifiedByUserId"));
    // Re-confirm is idempotent, not an error, and writes no second audit event.
    postJson(confirmer, tenantId, confirmPath, "{\"verificationNote\":\"again\"}", 200);
    assertEquals(1, auditCount(tenantId, "VENDOR_FOURTH_PARTY_CONFIRMED"));

    // A material change returns the record to UNVERIFIED.
    MvcResult patched =
        perform(
            patch("/api/v1/fourth-parties/vendor-relationships/" + relationship)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\","
                        + "\"dataHandled\":\"Customer PII and payment tokens\","
                        + "\"residency\":\"eu-west-1\"}"),
            proposer,
            tenantId);
    assertEquals(200, patched.getResponse().getStatus());
    JsonNode reverted = json.readTree(patched.getResponse().getContentAsString());
    assertEquals("UNVERIFIED", reverted.get("status").asText());
    assertTrue(reverted.get("verifiedByUserId").isNull());
    assertEquals(1, auditCount(tenantId, "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED"));

    postJson(confirmer, tenantId, confirmPath, "{\"verificationNote\":\"re-checked\"}", 200);
    // Revoke requires a reason and is terminal.
    postJson(
        confirmer,
        tenantId,
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/revoke",
        "{\"reason\":\"\"}",
        400);
    JsonNode revoked =
        postJson(
            proposer,
            tenantId,
            "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/revoke",
            "{\"reason\":\"vendor removed this sub-processor\"}",
            200);
    assertEquals("REVOKED", revoked.get("status").asText());
    postJson(confirmer, tenantId, confirmPath, "{\"verificationNote\":\"undo\"}", 409);
    MvcResult patchTerminal =
        perform(
            patch("/api/v1/fourth-parties/vendor-relationships/" + relationship)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"relationshipType\":\"SERVICE_PROVIDER\"}"),
            proposer,
            tenantId);
    assertEquals(409, patchTerminal.getResponse().getStatus());
    assertEquals(1, auditCount(tenantId, "VENDOR_FOURTH_PARTY_REVOKED"));
  }

  @Test
  void entityIdentityChangeRevertsConfirmedRelationships() throws Exception {
    String proposerSubject = "fp-entity-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(proposerSubject, "admin");
    String proposer = token(proposerSubject);
    String confirmerSubject = "fp-entity-confirmer-" + UUID.randomUUID();
    addMember(tenantId, confirmerSubject, "admin");
    String confirmer = token(confirmerSubject);

    UUID vendor = createVendor(proposer, tenantId, "CloudScale", "VND-FP-2");
    UUID entity = createEntity(proposer, tenantId, "Hyperscale Cloud");
    UUID relationship = createRelationship(proposer, tenantId, vendor, entity);
    postJson(
        confirmer,
        tenantId,
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/confirm",
        "{\"verificationNote\":\"verified\"}",
        200);

    MvcResult renamed =
        perform(
            patch("/api/v1/fourth-parties/" + entity)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"Hyperscale Cloud International\","
                        + "\"partyType\":\"CLOUD_INFRASTRUCTURE_PROVIDER\"}"),
            proposer,
            tenantId);
    assertEquals(200, renamed.getResponse().getStatus());
    mvc.perform(
            get("/api/v1/fourth-parties/vendor-relationships/" + relationship)
                .header("Authorization", "Bearer " + proposer)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UNVERIFIED"))
        .andExpect(jsonPath("$.fourthPartyName").value("Hyperscale Cloud International"));
  }

  @Test
  void arrangementAssociationVendorConsistencyEvidenceAndIndependence() throws Exception {
    String proposerSubject = "fp-assoc-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(proposerSubject, "admin");
    String proposer = token(proposerSubject);
    String confirmerSubject = "fp-assoc-confirmer-" + UUID.randomUUID();
    addMember(tenantId, confirmerSubject, "owner");
    String confirmer = token(confirmerSubject);

    UUID vendor = createVendor(proposer, tenantId, "CloudScale", "VND-FP-3");
    UUID otherVendor = createVendor(proposer, tenantId, "Other Vendor", "VND-FP-4");
    UUID entity = createEntity(proposer, tenantId, "Hyperscale Cloud");
    UUID relationship = createRelationship(proposer, tenantId, vendor, entity);
    UUID arrangement = createArrangement(proposer, tenantId, vendor, "Cloud hosting");
    UUID otherArrangement = createArrangement(proposer, tenantId, otherVendor, "Other service");

    // Cross-vendor association is rejected.
    postJson(
        proposer,
        tenantId,
        "/api/v1/fourth-parties/arrangement-associations",
        "{\"vendorFourthPartyId\":\""
            + relationship
            + "\",\"arrangementId\":\""
            + otherArrangement
            + "\"}",
        400);
    UUID association =
        postForId(
            proposer,
            tenantId,
            "/api/v1/fourth-parties/arrangement-associations",
            "{\"vendorFourthPartyId\":\""
                + relationship
                + "\",\"arrangementId\":\""
                + arrangement
                + "\"}");
    // A second live association for the same pair conflicts.
    postJson(
        proposer,
        tenantId,
        "/api/v1/fourth-parties/arrangement-associations",
        "{\"vendorFourthPartyId\":\""
            + relationship
            + "\",\"arrangementId\":\""
            + arrangement
            + "\"}",
        409);

    // Changing the arrangement's vendor would strand the live association
    // on another vendor's relationship: refused.
    MvcResult vendorChange =
        perform(
            put("/api/v1/arrangements/" + arrangement)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"vendorId\":\""
                        + otherVendor
                        + "\",\"serviceName\":\"Cloud hosting\",\"materiality\":\"Material\","
                        + "\"status\":\"Active\"}"),
            proposer,
            tenantId);
    assertEquals(400, vendorChange.getResponse().getStatus());

    // Confirming the association does not confirm the vendor relationship.
    JsonNode confirmedAssociation =
        postJson(
            confirmer,
            tenantId,
            "/api/v1/fourth-parties/arrangement-associations/" + association + "/confirm",
            "{\"verificationNote\":\"arrangement schedule names this sub-processor\"}",
            200);
    assertEquals("CONFIRMED", confirmedAssociation.get("status").asText());
    assertEquals("UNVERIFIED", confirmedAssociation.get("relationshipStatus").asText());
    assertEquals("Material", confirmedAssociation.get("arrangementMateriality").asText());

    // Evidence: Ready document of the same vendor links; wrong-vendor and duplicate are rejected.
    UUID document = insertDocument(tenantId, vendor, "Ready");
    UUID wrongVendorDocument = insertDocument(tenantId, otherVendor, "Ready");
    UUID pendingDocument = insertDocument(tenantId, vendor, "Pending");
    String evidencePath =
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/evidence";
    JsonNode link =
        postJson(proposer, tenantId, evidencePath, "{\"documentId\":\"" + document + "\"}", 200);
    assertTrue(link.get("active").asBoolean());
    postJson(proposer, tenantId, evidencePath, "{\"documentId\":\"" + document + "\"}", 409);
    postJson(
        proposer, tenantId, evidencePath, "{\"documentId\":\"" + wrongVendorDocument + "\"}", 400);
    postJson(proposer, tenantId, evidencePath, "{\"documentId\":\"" + pendingDocument + "\"}", 400);
    // Linking evidence never confirms the relationship.
    mvc.perform(
            get("/api/v1/fourth-parties/vendor-relationships/" + relationship)
                .header("Authorization", "Bearer " + proposer)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UNVERIFIED"));
    UUID linkId = UUID.fromString(link.get("id").asText());
    JsonNode afterUnlink =
        postJson(proposer, tenantId, evidencePath + "/" + linkId + "/unlink", "{}", 200);
    assertEquals(1, afterUnlink.size());
    assertEquals(false, afterUnlink.get(0).get("active").asBoolean());
    assertEquals(1, auditCount(tenantId, "VENDOR_FOURTH_PARTY_EVIDENCE_LINKED"));
    assertEquals(1, auditCount(tenantId, "VENDOR_FOURTH_PARTY_EVIDENCE_UNLINKED"));

    JsonNode overview =
        json.readTree(
            perform(get("/api/v1/fourth-parties/overview"), proposer, tenantId)
                .getResponse()
                .getContentAsString());
    assertEquals(1, overview.get("fourthParties").asLong());
    assertEquals(1, overview.get("relationshipsUnverified").asLong());
    assertEquals(1, overview.get("associationsConfirmed").asLong());
    assertEquals(0, overview.get("evidenceLinks").asLong());
  }

  @Test
  void dependentSystemPromotionIsExplicitIdempotentAndLeavesLegacyUntouched() throws Exception {
    String subject = "fp-promote-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject, "admin");
    String token = token(subject);
    UUID vendor = createVendor(token, tenantId, "CloudScale", "VND-FP-5");
    mvc.perform(
            put("/api/v1/vendors/" + vendor + "/dependent-systems")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "[{\"name\":\"Hyperscale Cloud\",\"dataHandled\":\"Backups\","
                        + "\"residency\":\"eu-west-1\"}]"))
        .andExpect(status().isOk());
    MvcResult listed =
        perform(get("/api/v1/vendors/" + vendor + "/dependent-systems"), token, tenantId);
    UUID dependentSystemId =
        UUID.fromString(
            json.readTree(listed.getResponse().getContentAsString()).get(0).get("id").asText());

    String promoteBody =
        "{\"dependentSystemId\":\""
            + dependentSystemId
            + "\",\"name\":\"Hyperscale Cloud\",\"partyType\":\"CLOUD_INFRASTRUCTURE_PROVIDER\","
            + "\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\"}";
    JsonNode promotion =
        postJson(
            token, tenantId, "/api/v1/fourth-parties/promote-dependent-system", promoteBody, 200);
    assertTrue(promotion.get("created").asBoolean());
    UUID relationshipId = UUID.fromString(promotion.get("relationshipId").asText());
    mvc.perform(
            get("/api/v1/fourth-parties/vendor-relationships/" + relationshipId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UNVERIFIED"))
        .andExpect(jsonPath("$.sourceKind").value("VENDOR_DEPENDENT_SYSTEM_PROMOTION"))
        .andExpect(jsonPath("$.dataHandled").value("Backups"))
        .andExpect(jsonPath("$.residency").value("eu-west-1"));

    // Second promotion returns the same relationship, creating nothing.
    JsonNode again =
        postJson(
            token, tenantId, "/api/v1/fourth-parties/promote-dependent-system", promoteBody, 200);
    assertEquals(false, again.get("created").asBoolean());
    assertEquals(relationshipId.toString(), again.get("relationshipId").asText());
    assertEquals(1, auditCount(tenantId, "DEPENDENT_SYSTEM_PROMOTED"));

    // The legacy name is still there, unchanged.
    MvcResult legacy =
        perform(get("/api/v1/vendors/" + vendor + "/dependent-systems"), token, tenantId);
    JsonNode legacyRows = json.readTree(legacy.getResponse().getContentAsString());
    assertEquals(1, legacyRows.size());
    assertEquals("Hyperscale Cloud", legacyRows.get(0).get("name").asText());
  }

  @Test
  void validationAndTenantIsolation() throws Exception {
    String subject = "fp-isolation-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject, "admin");
    String token = token(subject);
    UUID vendor = createVendor(token, tenantId, "CloudScale", "VND-FP-6");
    UUID entity = createEntity(token, tenantId, "Hyperscale Cloud");
    UUID relationship = createRelationship(token, tenantId, vendor, entity);

    postJson(
        token,
        tenantId,
        "/api/v1/fourth-parties",
        "{\"name\":\"Mystery\",\"partyType\":\"OTHER\"}",
        400);
    postJson(
        token,
        tenantId,
        "/api/v1/fourth-parties",
        "{\"name\":\"X\",\"partyType\":\"WIZARD\"}",
        400);
    postJson(
        token,
        tenantId,
        "/api/v1/fourth-parties/vendor-relationships",
        "{\"vendorId\":\""
            + vendor
            + "\",\"fourthPartyId\":\""
            + entity
            + "\",\"relationshipType\":\"OTHER\"}",
        400);
    MvcResult badLimit = perform(get("/api/v1/fourth-parties?limit=0"), token, tenantId);
    assertEquals(400, badLimit.getResponse().getStatus());
    mvc.perform(get("/api/v1/fourth-parties/overview").header("Authorization", "Bearer " + token))
        .andExpect(status().isBadRequest());

    String otherSubject = "fp-other-" + UUID.randomUUID();
    UUID otherTenant = tenantWithMember(otherSubject, "admin");
    String otherToken = token(otherSubject);
    for (String path :
        new String[] {
          "/api/v1/fourth-parties/" + entity,
          "/api/v1/fourth-parties/vendor-relationships/" + relationship
        }) {
      MvcResult result = perform(get(path), otherToken, otherTenant);
      assertEquals(404, result.getResponse().getStatus(), path);
    }
    postJson(
        otherToken,
        otherTenant,
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/confirm",
        "{\"verificationNote\":\"cross-tenant\"}",
        404);
    JsonNode otherOverview =
        json.readTree(
            perform(get("/api/v1/fourth-parties/overview"), otherToken, otherTenant)
                .getResponse()
                .getContentAsString());
    assertEquals(0, otherOverview.get("fourthParties").asLong());
  }

  private UUID insertDocument(UUID tenantId, UUID vendorId, String processingStatus) {
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, processing_status) VALUES (?, ?, ?, 'evidence.pdf',"
            + " 'application/pdf', 128, ?, ?, ?)",
        documentId,
        tenantId,
        vendorId,
        "sha-" + documentId,
        "key-" + documentId,
        processingStatus);
    return documentId;
  }
}
