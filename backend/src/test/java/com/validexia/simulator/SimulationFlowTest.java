package com.validexia.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * End-to-end Risk Flight Simulator flows (M3.10) through the real filter chain: scenario types and
 * eligible targets come from real records, previews for all four scenarios return direct/downstream
 * effects with before/after counts, validation and eligibility errors are explicit, a target id
 * from another tenant is not found, and — the core guarantee — row counts of every source table
 * plus the tenant's audit events are identical before and after previews: nothing is written.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class SimulationFlowTest {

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

  /**
   * A tenant with an admin proposer and an owner confirmer (confirmation needs a second person).
   */
  private record Fixture(UUID tenantId, String proposer, String confirmer) {}

  private Fixture fixture(String label) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Simulator Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String proposerSubject = label + "-proposer-" + UUID.randomUUID();
    String confirmerSubject = label + "-confirmer-" + UUID.randomUUID();
    addMember(tenantId, proposerSubject, "admin");
    addMember(tenantId, confirmerSubject, "owner");
    return new Fixture(tenantId, token(proposerSubject), token(confirmerSubject));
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

  private JsonNode postJson(String token, UUID tenantId, String path, String body)
      throws Exception {
    MvcResult result =
        mvc.perform(
                post(path)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().is2xxSuccessful())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private JsonNode getJson(String token, UUID tenantId, String path) throws Exception {
    MvcResult result =
        mvc.perform(
                get(path)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private MvcResult previewRaw(Fixture f, String body) throws Exception {
    return mvc.perform(
            post("/api/v1/risk-simulator/preview")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn();
  }

  private JsonNode preview(Fixture f, String body) throws Exception {
    MvcResult result = previewRaw(f, body);
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private void assertError(Fixture f, String body, int status, String code) throws Exception {
    MvcResult result = previewRaw(f, body);
    assertEquals(
        status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    assertEquals(
        code, json.readTree(result.getResponse().getContentAsString()).get("code").asText());
  }

  private UUID createVendor(Fixture f, String name, String code) throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/vendors",
                "{\"name\":\""
                    + name
                    + "\",\"code\":\""
                    + code
                    + "\",\"criticality\":\"Tier 1\",\"tieringComplete\":false}")
            .get("id")
            .asText());
  }

  /** Records behind the main preview test, all confirmed/active. */
  private record World(
      UUID vendor,
      UUID entity,
      UUID relationship,
      UUID arrangement,
      UUID association,
      UUID system,
      UUID grant) {}

  private World world(Fixture f) throws Exception {
    UUID vendor = createVendor(f, "Vendor A", "VND-SIM-1");
    UUID entity =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties",
                    "{\"name\":\"Hyperscale Cloud\",\"partyType\":"
                        + "\"CLOUD_INFRASTRUCTURE_PROVIDER\"}")
                .get("id")
                .asText());
    postJson(
        f.confirmer(),
        f.tenantId(),
        "/api/v1/fourth-parties/" + entity + "/confirm",
        "{\"verificationNote\":\"entity verified against provider listing\"}");
    UUID relationship =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties/vendor-relationships",
                    "{\"vendorId\":\""
                        + vendor
                        + "\",\"fourthPartyId\":\""
                        + entity
                        + "\",\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\","
                        + "\"sourceKind\":\"VENDOR_PROVIDED\"}")
                .get("id")
                .asText());
    postJson(
        f.confirmer(),
        f.tenantId(),
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/confirm",
        "{\"verificationNote\":\"vendor sub-processor list reviewed\"}");
    UUID arrangement =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/arrangements",
                    "{\"vendorId\":\""
                        + vendor
                        + "\",\"serviceName\":\"Hosting\",\"materiality\":\"Material\"}")
                .get("id")
                .asText());
    UUID association =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties/arrangement-associations",
                    "{\"vendorFourthPartyId\":\""
                        + relationship
                        + "\",\"arrangementId\":\""
                        + arrangement
                        + "\"}")
                .get("id")
                .asText());
    postJson(
        f.confirmer(),
        f.tenantId(),
        "/api/v1/fourth-parties/arrangement-associations/" + association + "/confirm",
        "{\"verificationNote\":\"arrangement schedule names this sub-processor\"}");
    UUID system =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/internal-systems",
                    "{\"name\":\"IAM\",\"description\":null,\"ownerUserId\":null}")
                .get("id")
                .asText());
    UUID grant =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/access-grants",
                    "{\"vendorId\":\""
                        + vendor
                        + "\",\"internalSystemId\":\""
                        + system
                        + "\",\"privilegeLevel\":\"Admin\",\"accessMethod\":\"API\","
                        + "\"sourceKind\":\"Customer Entered\"}")
                .get("id")
                .asText());
    postJson(f.proposer(), f.tenantId(), "/api/v1/access-grants/" + grant + "/confirm", "{}");
    return new World(vendor, entity, relationship, arrangement, association, system, grant);
  }

  /** Row counts of every table a preview could conceivably touch, plus tenant audit events. */
  private Map<String, Long> tableCounts(UUID tenantId) {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table :
        new String[] {
          "vendors",
          "vendor_dependent_systems",
          "third_party_arrangements",
          "internal_systems",
          "access_grants",
          "access_grant_evidence",
          "fourth_parties",
          "vendor_fourth_parties",
          "arrangement_fourth_parties",
          "vendor_fourth_party_evidence",
          "arrangement_fourth_party_evidence"
        }) {
      counts.put(
          table,
          admin.queryForObject(
              "SELECT count(*) FROM public." + table + " WHERE tenant_id = ?",
              Long.class,
              tenantId));
    }
    counts.put(
        "audit_events",
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?",
            Long.class,
            tenantId.toString()));
    return counts;
  }

  @Test
  void previewsAllScenariosAndWritesNothing() throws Exception {
    Fixture f = fixture("sim-main");
    World w = world(f);

    JsonNode types = getJson(f.proposer(), f.tenantId(), "/api/v1/risk-simulator/scenario-types");
    assertEquals(4, types.size());
    assertEquals("VENDOR_UNAVAILABLE", types.get(0).get("type").asText());
    assertEquals("VENDOR", types.get(0).get("targetType").asText());
    assertEquals(false, types.get(0).get("requiresMateriality").asBoolean());
    JsonNode materialityType = types.get(3);
    assertEquals("MATERIALITY_CHANGED", materialityType.get("type").asText());
    assertEquals(true, materialityType.get("requiresMateriality").asBoolean());
    assertEquals("Material", materialityType.get("materialityOptions").get(0).asText());
    assertEquals("Not Material", materialityType.get("materialityOptions").get(1).asText());

    for (String scenario :
        new String[] {
          "VENDOR_UNAVAILABLE", "FOURTH_PARTY_UNAVAILABLE", "GRANT_REVOKED", "MATERIALITY_CHANGED"
        }) {
      JsonNode targets =
          getJson(
              f.proposer(),
              f.tenantId(),
              "/api/v1/risk-simulator/targets?scenarioType=" + scenario);
      assertEquals(scenario, targets.get("scenarioType").asText());
      assertEquals(1, targets.get("totalTargets").asLong(), scenario);
      assertEquals(false, targets.get("truncated").asBoolean());
    }
    JsonNode vendorTargets =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-simulator/targets?scenarioType=VENDOR_UNAVAILABLE");
    assertEquals(w.vendor().toString(), vendorTargets.get("targets").get(0).get("id").asText());

    Map<String, Long> before = tableCounts(f.tenantId());

    JsonNode vendorPreview =
        preview(f, "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\"" + w.vendor() + "\"}");
    assertEquals("Vendor A", vendorPreview.get("targetName").asText());
    assertTrue(vendorPreview.get("hypotheticalStatement").asText().contains("nothing was changed"));
    assertEquals(1, vendorPreview.get("startingCounts").get("eligibleRelationships").asLong());
    assertEquals(1, vendorPreview.get("startingCounts").get("eligibleAssociations").asLong());
    assertEquals(1, vendorPreview.get("startingCounts").get("activeConfirmedGrants").asLong());
    assertEquals(0, vendorPreview.get("unchangedCounts").get("eligibleRelationships").asLong());
    assertEquals(0, vendorPreview.get("unchangedCounts").get("systemsWithRecordedAccess").asLong());
    assertTrue(vendorPreview.get("directEffects").size() >= 4);
    assertTrue(
        vendorPreview.get("downstreamEffects").toString().contains(w.association().toString()));
    assertEquals(7, vendorPreview.get("beforeAfterCounts").size());
    assertEquals(true, vendorPreview.get("completeness").get("complete").asBoolean());

    JsonNode fourthPartyPreview =
        preview(
            f,
            "{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\"" + w.entity() + "\"}");
    assertEquals("Hyperscale Cloud", fourthPartyPreview.get("targetName").asText());
    // Vendor system access context is unchanged by a fourth-party scenario.
    assertEquals(
        1, fourthPartyPreview.get("unchangedCounts").get("activeConfirmedGrants").asLong());
    assertEquals(
        1, fourthPartyPreview.get("unchangedCounts").get("systemsWithRecordedAccess").asLong());

    JsonNode grantPreview =
        preview(f, "{\"scenarioType\":\"GRANT_REVOKED\",\"targetId\":\"" + w.grant() + "\"}");
    assertEquals(
        "Hypothetically revoked", grantPreview.get("directEffects").get(0).get("after").asText());
    assertEquals(0, grantPreview.get("unchangedCounts").get("activeConfirmedGrants").asLong());

    JsonNode materialityPreview =
        preview(
            f,
            "{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\""
                + w.arrangement()
                + "\",\"newMateriality\":\"Not Material\"}");
    assertEquals(
        1,
        materialityPreview
            .get("materialityDistributionBefore")
            .get(0)
            .get("arrangements")
            .asLong());
    assertEquals(
        0,
        materialityPreview.get("materialityDistributionAfter").get(0).get("arrangements").asLong());
    assertEquals(
        1,
        materialityPreview.get("materialityDistributionAfter").get(1).get("arrangements").asLong());

    // No-write proof: identical row counts everywhere, audit included, and the target records
    // still carry their stored states.
    assertEquals(before, tableCounts(f.tenantId()));
    assertEquals(
        "Active",
        admin.queryForObject(
            "SELECT status FROM public.vendors WHERE id = ?", String.class, w.vendor()));
    assertEquals(
        "Material",
        admin.queryForObject(
            "SELECT materiality FROM public.third_party_arrangements WHERE id = ?",
            String.class,
            w.arrangement()));
    assertEquals(
        "Active",
        admin.queryForObject(
            "SELECT lifecycle_status FROM public.access_grants WHERE id = ?",
            String.class,
            w.grant()));
    assertEquals(
        "CONFIRMED",
        admin.queryForObject(
            "SELECT status FROM public.fourth_parties WHERE id = ?", String.class, w.entity()));
  }

  @Test
  void validationEligibilityAndTenantIsolation() throws Exception {
    Fixture f = fixture("sim-validation");
    World w = world(f);

    // Request-shape validation.
    assertError(
        f,
        "{\"scenarioType\":\"VENDOR_GONE\",\"targetId\":\"" + w.vendor() + "\"}",
        400,
        "VALIDATION_FAILED");
    assertError(f, "{\"scenarioType\":\"VENDOR_UNAVAILABLE\"}", 400, "VALIDATION_FAILED");
    assertError(
        f,
        "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
            + w.vendor()
            + "\",\"newMateriality\":\"Material\"}",
        400,
        "VALIDATION_FAILED");
    assertError(
        f,
        "{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\"" + w.arrangement() + "\"}",
        400,
        "VALIDATION_FAILED");
    assertError(
        f,
        "{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\""
            + w.arrangement()
            + "\",\"newMateriality\":\"Critical\"}",
        400,
        "VALIDATION_FAILED");
    // Same as the stored value.
    assertError(
        f,
        "{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\""
            + w.arrangement()
            + "\",\"newMateriality\":\"Material\"}",
        400,
        "VALIDATION_FAILED");
    mvc.perform(
            get("/api/v1/risk-simulator/targets?scenarioType=VENDOR_GONE")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().isBadRequest());
    // Missing tenant header fails closed.
    mvc.perform(
            get("/api/v1/risk-simulator/scenario-types")
                .header("Authorization", "Bearer " + f.proposer()))
        .andExpect(status().isBadRequest());

    // Ineligible targets: unverified fourth party, terminated vendor, unconfirmed grant.
    UUID unverifiedEntity =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties",
                    "{\"name\":\"Unverified Party\",\"partyType\":\"SUBPROCESSOR\"}")
                .get("id")
                .asText());
    assertError(
        f,
        "{\"scenarioType\":\"FOURTH_PARTY_UNAVAILABLE\",\"targetId\":\"" + unverifiedEntity + "\"}",
        422,
        "TARGET_INELIGIBLE");
    UUID terminatedVendor = createVendor(f, "Gone Vendor", "VND-SIM-2");
    mvc.perform(
            post("/api/v1/vendors/" + terminatedVendor + "/terminate")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().is2xxSuccessful());
    assertError(
        f,
        "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\"" + terminatedVendor + "\"}",
        422,
        "TARGET_INELIGIBLE");
    UUID unconfirmedGrant =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/access-grants",
                    "{\"vendorId\":\""
                        + w.vendor()
                        + "\",\"internalSystemId\":\""
                        + w.system()
                        + "\",\"privilegeLevel\":\"Read\",\"accessMethod\":\"API\","
                        + "\"sourceKind\":\"Customer Entered\"}")
                .get("id")
                .asText());
    assertError(
        f,
        "{\"scenarioType\":\"GRANT_REVOKED\",\"targetId\":\"" + unconfirmedGrant + "\"}",
        422,
        "TARGET_INELIGIBLE");

    // Targets exclude the ineligible records.
    JsonNode vendorTargets =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-simulator/targets?scenarioType=VENDOR_UNAVAILABLE");
    assertEquals(1, vendorTargets.get("totalTargets").asLong());
    JsonNode fourthPartyTargets =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-simulator/targets?scenarioType=FOURTH_PARTY_UNAVAILABLE");
    assertEquals(1, fourthPartyTargets.get("totalTargets").asLong());

    // Another tenant: the same target id is simply not found, and targets stay empty.
    Fixture other = fixture("sim-other");
    MvcResult crossTenant =
        mvc.perform(
                post("/api/v1/risk-simulator/preview")
                    .header("Authorization", "Bearer " + other.proposer())
                    .header("X-Tenant-Id", other.tenantId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
                            + w.vendor()
                            + "\"}"))
            .andReturn();
    assertEquals(404, crossTenant.getResponse().getStatus());
    assertEquals(
        "TARGET_NOT_FOUND",
        json.readTree(crossTenant.getResponse().getContentAsString()).get("code").asText());
    JsonNode otherTargets =
        getJson(
            other.proposer(),
            other.tenantId(),
            "/api/v1/risk-simulator/targets?scenarioType=VENDOR_UNAVAILABLE");
    assertEquals(0, otherTargets.get("totalTargets").asLong());
    assertEquals(0, otherTargets.get("targets").size());
  }

  // --- M3.17 scenario comparison -------------------------------------------

  private MvcResult compareRaw(Fixture f, String body) throws Exception {
    return mvc.perform(
            post("/api/v1/risk-simulator/compare")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn();
  }

  private JsonNode compare(Fixture f, String body) throws Exception {
    MvcResult result = compareRaw(f, body);
    assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private void assertCompareError(Fixture f, String body, int status, String code)
      throws Exception {
    MvcResult result = compareRaw(f, body);
    assertEquals(
        status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    assertEquals(
        code, json.readTree(result.getResponse().getContentAsString()).get("code").asText());
  }

  private static String scenario(String type, UUID targetId) {
    return "{\"scenarioType\":\"" + type + "\",\"targetId\":\"" + targetId + "\"}";
  }

  @Test
  void comparesScenariosAndWritesNothing() throws Exception {
    Fixture f = fixture("sim-compare");
    World w = world(f);
    Map<String, Long> before = tableCounts(f.tenantId());

    JsonNode result =
        compare(
            f,
            "{\"scenarios\":["
                + scenario("VENDOR_UNAVAILABLE", w.vendor())
                + ","
                + scenario("FOURTH_PARTY_UNAVAILABLE", w.entity())
                + ","
                + scenario("GRANT_REVOKED", w.grant())
                + ",{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\""
                + w.arrangement()
                + "\",\"newMateriality\":\"Not Material\"}]}");

    assertTrue(result.hasNonNull("comparisonId"));
    assertTrue(result.hasNonNull("generatedAt"));
    assertEquals(
        "Scenario comparisons are deterministic simulations based on currently stored Validexia"
            + " records and explicit user-selected assumptions. They do not predict likelihood,"
            + " establish financial loss or represent external monitoring.",
        result.get("notice").asText());
    assertEquals(4, result.get("scenarioResults").size());
    assertEquals("scenario-1", result.get("scenarioResults").get(0).get("scenarioId").asText());
    assertEquals("COMPLETED", result.get("scenarioResults").get(0).get("status").asText());
    assertTrue(result.get("scenarioResults").get(0).get("affectedCountsByCategory").size() > 0);
    assertTrue(result.get("sourceConsistency").get("sharedSnapshot").asBoolean());
    assertTrue(result.get("sourceConsistency").get("description").asText().contains("loaded once"));
    assertTrue(result.has("shared"));
    assertTrue(result.has("scenarioSpecific"));
    assertTrue(result.get("quantitativeDifferences").size() > 0);
    assertTrue(result.get("limitations").size() > 0);
    assertEquals(true, result.get("completeness").get("complete").asBoolean());
    // The association is scenario-specific here (the grant scenario does not list it), with
    // explicit membership for every scenario.
    boolean associationSpecific = false;
    for (JsonNode impact : result.get("scenarioSpecific")) {
      if (impact.get("recordId").asText().equals(w.association().toString())) {
        associationSpecific = true;
        assertEquals(4, impact.get("membership").size());
        assertEquals("NOT_AFFECTED", impact.get("membership").get(2).get("state").asText());
      }
    }
    assertTrue(associationSpecific);

    // Two-scenario comparison: relationship and association are shared by stable id.
    JsonNode two =
        compare(
            f,
            "{\"scenarios\":["
                + scenario("VENDOR_UNAVAILABLE", w.vendor())
                + ","
                + scenario("FOURTH_PARTY_UNAVAILABLE", w.entity())
                + "]}");
    boolean relationshipShared = false;
    for (JsonNode impact : two.get("shared")) {
      if (impact.get("recordId").asText().equals(w.relationship().toString())) {
        relationshipShared = true;
        assertEquals("VENDOR_RELATIONSHIP", impact.get("category").asText());
        assertEquals(2, impact.get("presentInScenarioIds").size());
      }
    }
    assertTrue(relationshipShared);

    // No-write proof for successful comparisons: row counts and audit identical.
    assertEquals(before, tableCounts(f.tenantId()));
  }

  @Test
  void refusedComparisonWritesNothingAndIsNotZero() throws Exception {
    Fixture f = fixture("sim-compare-refused");
    World w = world(f);
    UUID unverifiedEntity =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties",
                    "{\"name\":\"Unverified Party\",\"partyType\":\"SUBPROCESSOR\"}")
                .get("id")
                .asText());
    Map<String, Long> before = tableCounts(f.tenantId());

    JsonNode result =
        compare(
            f,
            "{\"scenarios\":["
                + scenario("VENDOR_UNAVAILABLE", w.vendor())
                + ","
                + scenario("FOURTH_PARTY_UNAVAILABLE", unverifiedEntity)
                + "]}");
    JsonNode refused = result.get("scenarioResults").get(1);
    assertEquals("REFUSED", refused.get("status").asText());
    assertEquals("TARGET_INELIGIBLE", refused.get("refusal").get("code").asText());
    assertEquals(0, refused.get("affectedCountsByCategory").size());
    assertTrue(refused.get("totalAffectedRecords").isNull());
    assertEquals(0, result.get("shared").size());
    assertEquals(false, result.get("completeness").get("complete").asBoolean());
    assertEquals(
        "scenario-2", result.get("completeness").get("refusedScenarioIds").get(0).asText());

    // No-write proof for a comparison containing a refusal.
    assertEquals(before, tableCounts(f.tenantId()));
  }

  @Test
  void comparisonValidationAuthAndTenantIsolation() throws Exception {
    Fixture f = fixture("sim-compare-validation");
    World w = world(f);
    String vendor = scenario("VENDOR_UNAVAILABLE", w.vendor());
    String grant = scenario("GRANT_REVOKED", w.grant());

    // Count bounds: fewer than 2, more than 4, missing list.
    assertCompareError(f, "{\"scenarios\":[" + vendor + "]}", 400, "VALIDATION_FAILED");
    assertCompareError(
        f,
        "{\"scenarios\":["
            + vendor
            + ","
            + grant
            + ","
            + vendor
            + ","
            + grant
            + ","
            + vendor
            + "]}",
        400,
        "VALIDATION_FAILED");
    assertCompareError(f, "{}", 400, "VALIDATION_FAILED");
    // Exact duplicates rejected; distinct targets of one type are not duplicates (covered by the
    // engine-level tests and the two-vendor case would need a second vendor here).
    assertCompareError(
        f, "{\"scenarios\":[" + vendor + "," + vendor + "]}", 400, "VALIDATION_FAILED");
    // Unsupported type and unsupported parameters.
    assertCompareError(
        f,
        "{\"scenarios\":[" + scenario("VENDOR_GONE", w.vendor()) + "," + grant + "]}",
        400,
        "VALIDATION_FAILED");
    assertCompareError(
        f,
        "{\"scenarios\":[{\"scenarioType\":\"VENDOR_UNAVAILABLE\",\"targetId\":\""
            + w.vendor()
            + "\",\"newMateriality\":\"Material\"},"
            + grant
            + "]}",
        400,
        "VALIDATION_FAILED");
    assertCompareError(
        f,
        "{\"scenarios\":[{\"scenarioType\":\"MATERIALITY_CHANGED\",\"targetId\":\""
            + w.arrangement()
            + "\"},"
            + grant
            + "]}",
        400,
        "VALIDATION_FAILED");
    assertCompareError(
        f,
        "{\"scenarios\":[{\"scenarioType\":\"GRANT_REVOKED\"}," + vendor + "]}",
        400,
        "VALIDATION_FAILED");

    // Missing tenant header fails closed; no token is unauthorized.
    mvc.perform(
            post("/api/v1/risk-simulator/compare")
                .header("Authorization", "Bearer " + f.proposer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"scenarios\":[" + vendor + "," + grant + "]}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/risk-simulator/compare")
                .header("X-Tenant-Id", f.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"scenarios\":[" + vendor + "," + grant + "]}"))
        .andExpect(status().isUnauthorized());

    // Cross-tenant target ids are refused as not found inside the comparison and disclose no
    // record data; the caller's own scenario still completes over its own tenant only.
    Fixture other = fixture("sim-compare-other");
    World otherWorld = world(other);
    JsonNode crossTenant =
        compare(
            f,
            "{\"scenarios\":["
                + vendor
                + ","
                + scenario("VENDOR_UNAVAILABLE", otherWorld.vendor())
                + "]}");
    JsonNode refused = crossTenant.get("scenarioResults").get(1);
    assertEquals("REFUSED", refused.get("status").asText());
    assertEquals("TARGET_NOT_FOUND", refused.get("refusal").get("code").asText());
    assertTrue(refused.get("targetName").isNull());
    assertTrue(refused.get("result").isNull());
  }
}
