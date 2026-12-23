package com.validexia.fourthparties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
 * End-to-end Fourth-Party Concentration flows (M3.8) through the real filter chain: metrics count
 * distinct ids over confirmed records only (duplicate relationship rows and repeat associations
 * never double-count), unverified/revoked/ended records are excluded and reported as incomplete,
 * materiality distribution uses stored values, shares carry their denominator (and vanish at zero
 * denominator), ranking is deterministic most-connected, vendor-associated systems come only from
 * confirmed active grants and are never labelled fourth-party access, terminal entities leave the
 * explorer, and another tenant sees none of it.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ConcentrationFlowTest {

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
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Concentration Tenant', ?)",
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

  private UUID createEntity(Fixture f, String name, String partyType) throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/fourth-parties",
                "{\"name\":\"" + name + "\",\"partyType\":\"" + partyType + "\"}")
            .get("id")
            .asText());
  }

  private UUID createRelationship(Fixture f, UUID vendorId, UUID entityId) throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/fourth-parties/vendor-relationships",
                "{\"vendorId\":\""
                    + vendorId
                    + "\",\"fourthPartyId\":\""
                    + entityId
                    + "\",\"relationshipType\":\"INFRASTRUCTURE_PROVIDER\","
                    + "\"sourceKind\":\"VENDOR_PROVIDED\"}")
            .get("id")
            .asText());
  }

  private void confirmRelationship(Fixture f, UUID relationshipId) throws Exception {
    postJson(
        f.confirmer(),
        f.tenantId(),
        "/api/v1/fourth-parties/vendor-relationships/" + relationshipId + "/confirm",
        "{\"verificationNote\":\"vendor sub-processor list reviewed\"}");
  }

  private UUID createArrangement(Fixture f, UUID vendorId, String service, String materiality)
      throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/arrangements",
                "{\"vendorId\":\""
                    + vendorId
                    + "\",\"serviceName\":\""
                    + service
                    + "\",\"materiality\":\""
                    + materiality
                    + "\"}")
            .get("id")
            .asText());
  }

  private UUID createAssociation(Fixture f, UUID relationshipId, UUID arrangementId)
      throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/fourth-parties/arrangement-associations",
                "{\"vendorFourthPartyId\":\""
                    + relationshipId
                    + "\",\"arrangementId\":\""
                    + arrangementId
                    + "\"}")
            .get("id")
            .asText());
  }

  private void confirmAssociation(Fixture f, UUID associationId) throws Exception {
    postJson(
        f.confirmer(),
        f.tenantId(),
        "/api/v1/fourth-parties/arrangement-associations/" + associationId + "/confirm",
        "{\"verificationNote\":\"arrangement schedule names this sub-processor\"}");
  }

  private JsonNode entryFor(JsonNode entries, UUID entityId) {
    for (JsonNode entry : entries.get("entries")) {
      if (entityId.toString().equals(entry.get("fourthPartyId").asText())) {
        return entry;
      }
    }
    throw new AssertionError("no concentration entry for " + entityId + " in " + entries);
  }

  @Test
  void confirmedOnlyDistinctCountsMaterialityAndShare() throws Exception {
    Fixture f = fixture("conc-metrics");
    UUID vendorA = createVendor(f, "Vendor A", "VND-CONC-1");
    UUID vendorB = createVendor(f, "Vendor B", "VND-CONC-2");
    UUID cloud = createEntity(f, "Hyperscale Cloud", "CLOUD_INFRASTRUCTURE_PROVIDER");
    UUID mailer = createEntity(f, "Mail Relay", "SAAS_TECHNOLOGY_PROVIDER");

    // Two confirmed relationship rows for the same vendor+entity (duplicates
    // are possible in M3.7) plus one for vendor B: distinct vendors = 2.
    UUID relA = createRelationship(f, vendorA, cloud);
    UUID relADuplicate = createRelationship(f, vendorA, cloud);
    UUID relB = createRelationship(f, vendorB, cloud);
    confirmRelationship(f, relA);
    confirmRelationship(f, relADuplicate);
    confirmRelationship(f, relB);
    // Unverified relationship + confirmed association on an unverified
    // relationship: both excluded, counted as incomplete.
    UUID relMailer = createRelationship(f, vendorA, mailer);

    UUID arrA1 = createArrangement(f, vendorA, "Hosting", "Material");
    UUID arrA2 = createArrangement(f, vendorA, "Support desk", "Not Material");
    UUID arrB1 = createArrangement(f, vendorB, "Payments", "Material");
    confirmAssociation(f, createAssociation(f, relA, arrA1));
    // Same arrangement again through the duplicate relationship row.
    confirmAssociation(f, createAssociation(f, relADuplicate, arrA1));
    confirmAssociation(f, createAssociation(f, relB, arrB1));
    createAssociation(f, relA, arrA2); // left unverified
    confirmAssociation(f, createAssociation(f, relMailer, arrA2));

    JsonNode overview =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/overview");
    assertEquals(2, overview.get("fourthParties").asLong());
    assertEquals(1, overview.get("fourthPartiesWithConfirmedVendors").asLong());
    assertEquals(3, overview.get("eligibleRelationships").asLong());
    assertEquals(1, overview.get("excludedRelationships").asLong());
    assertEquals(3, overview.get("eligibleAssociations").asLong());
    assertEquals(2, overview.get("excludedAssociations").asLong());
    assertEquals(2, overview.get("distinctConfirmedVendors").asLong());
    // Denominator: distinct arrangements with >=1 eligible association.
    assertEquals(2, overview.get("distinctConfirmedArrangements").asLong());
    assertEquals(1, overview.get("materialityDistribution").size());
    assertEquals(
        "Material", overview.get("materialityDistribution").get(0).get("materiality").asText());
    assertEquals(2, overview.get("materialityDistribution").get(0).get("arrangements").asLong());

    JsonNode entries =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/entries");
    assertEquals(2, entries.get("totalEntries").asLong());
    assertEquals(2, entries.get("arrangementDenominator").asLong());
    // Most connected first.
    assertEquals(cloud.toString(), entries.get("entries").get(0).get("fourthPartyId").asText());
    JsonNode cloudEntry = entryFor(entries, cloud);
    assertEquals(2, cloudEntry.get("confirmedVendorCount").asLong());
    assertEquals(3, cloudEntry.get("eligibleRelationshipCount").asLong());
    assertEquals(0, cloudEntry.get("excludedRelationshipCount").asLong());
    assertEquals(2, cloudEntry.get("confirmedArrangementCount").asLong());
    assertEquals(3, cloudEntry.get("eligibleAssociationCount").asLong());
    assertEquals(1, cloudEntry.get("excludedAssociationCount").asLong());
    assertEquals(1, cloudEntry.get("incompleteCount").asLong());
    assertEquals(2, cloudEntry.get("arrangementShare").get("numerator").asLong());
    assertEquals(2, cloudEntry.get("arrangementShare").get("denominator").asLong());
    assertEquals(100.0, cloudEntry.get("arrangementShare").get("sharePercent").asDouble());
    JsonNode mailerEntry = entryFor(entries, mailer);
    assertEquals(0, mailerEntry.get("confirmedVendorCount").asLong());
    assertEquals(0, mailerEntry.get("confirmedArrangementCount").asLong());
    assertEquals(1, mailerEntry.get("excludedRelationshipCount").asLong());
    assertEquals(1, mailerEntry.get("excludedAssociationCount").asLong());
    assertEquals(0.0, mailerEntry.get("arrangementShare").get("sharePercent").asDouble());

    // Materiality filter view: only entries with a confirmed Not Material
    // arrangement (none — that association is unverified / ineligible).
    JsonNode notMaterial =
        json.readTree(
            mvc.perform(
                    get("/api/v1/fourth-party-concentration/entries")
                        .queryParam("materiality", "Not Material")
                        .header("Authorization", "Bearer " + f.proposer())
                        .header("X-Tenant-Id", f.tenantId()))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    assertEquals(0, notMaterial.get("totalEntries").asLong());
    JsonNode material =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/fourth-party-concentration/entries?materiality=Material");
    assertEquals(1, material.get("totalEntries").asLong());
    JsonNode byType =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/fourth-party-concentration/entries?partyType=SAAS_TECHNOLOGY_PROVIDER");
    assertEquals(1, byType.get("totalEntries").asLong());
    assertEquals(mailer.toString(), byType.get("entries").get(0).get("fourthPartyId").asText());
  }

  @Test
  void impactDetailContextProvenanceAndMissingInfo() throws Exception {
    Fixture f = fixture("conc-impact");
    UUID vendor = createVendor(f, "Vendor A", "VND-CONC-3");
    UUID cloud = createEntity(f, "Hyperscale Cloud", "CLOUD_INFRASTRUCTURE_PROVIDER");
    UUID relationship = createRelationship(f, vendor, cloud);
    confirmRelationship(f, relationship);
    UUID arrangement = createArrangement(f, vendor, "Hosting", "Material");
    confirmAssociation(f, createAssociation(f, relationship, arrangement));

    // Evidence on the confirmed relationship.
    UUID document = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, processing_status) VALUES (?, ?, ?, 'evidence.pdf',"
            + " 'application/pdf', 128, ?, ?, 'Ready')",
        document,
        f.tenantId(),
        vendor,
        "sha-" + document,
        "key-" + document);
    postJson(
        f.proposer(),
        f.tenantId(),
        "/api/v1/fourth-parties/vendor-relationships/" + relationship + "/evidence",
        "{\"documentId\":\"" + document + "\"}");

    // Vendor-associated system context: only confirmed + active grants.
    UUID iam = createSystem(f, "IAM");
    UUID ledger = createSystem(f, "Ledger");
    UUID vault = createSystem(f, "Vault");
    UUID confirmedGrant = createGrant(f, vendor, iam, "Admin");
    postJson(
        f.proposer(), f.tenantId(), "/api/v1/access-grants/" + confirmedGrant + "/confirm", "{}");
    createGrant(f, vendor, ledger, "Read"); // unverified: excluded
    UUID revokedGrant = createGrant(f, vendor, vault, "Write");
    postJson(
        f.proposer(), f.tenantId(), "/api/v1/access-grants/" + revokedGrant + "/confirm", "{}");
    postJson(
        f.proposer(),
        f.tenantId(),
        "/api/v1/access-grants/" + revokedGrant + "/revoke",
        "{\"reason\":\"contract ended\"}");

    // Legacy dependent-system name on the vendor: name-only missing context.
    mvc.perform(
            put("/api/v1/vendors/" + vendor + "/dependent-systems")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"name\":\"Hyperscale Cloud\"}]"))
        .andExpect(status().isOk());

    JsonNode impact =
        getJson(
            f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/" + cloud + "/impact");
    assertEquals(1, impact.get("confirmedArrangements").size());
    JsonNode confirmed = impact.get("confirmedArrangements").get(0);
    assertEquals("Material", confirmed.get("materiality").asText());
    assertEquals("Active", confirmed.get("arrangementStatus").asText());
    assertEquals(
        "arrangement schedule names this sub-processor",
        confirmed.get("associationVerificationNote").asText());
    assertTrue(impact.get("entry").get("hasEvidence").asBoolean());
    assertEquals(1, impact.get("entry").get("evidenceLinkCount").asLong());
    // Association has no evidence; relationship does.
    assertEquals(1, impact.get("entry").get("eligibleRecordsWithoutEvidence").asLong());

    assertEquals(1, impact.get("vendorAssociatedSystems").size());
    JsonNode system = impact.get("vendorAssociatedSystems").get(0);
    assertEquals("IAM", system.get("systemName").asText());
    assertEquals("Admin", system.get("privilegeLevel").asText());
    assertEquals("Confirmed", system.get("verificationStatus").asText());
    assertEquals("Active", system.get("lifecycleStatus").asText());
    assertTrue(system.get("provenance").asText().contains("not fourth-party access"));
    assertEquals(1, impact.get("distinctVendorAssociatedSystems").asLong());
    assertTrue(impact.get("systemContextExplanation").asText().contains("not evidence"));
    assertTrue(impact.get("explanation").asText().contains("Hyperscale Cloud"));
    assertTrue(impact.get("explanation").asText().contains("not a risk score"));
    assertEquals(
        1, impact.get("missingInfo").get("dependentSystemNamesOnConfirmedVendors").asLong());
    assertTrue(impact.get("missingInfo").get("notes").toString().contains("never matched"));
  }

  private UUID createSystem(Fixture f, String name) throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/internal-systems",
                "{\"name\":\"" + name + "\",\"description\":null,\"ownerUserId\":null}")
            .get("id")
            .asText());
  }

  private UUID createGrant(Fixture f, UUID vendorId, UUID systemId, String privilege)
      throws Exception {
    return UUID.fromString(
        postJson(
                f.proposer(),
                f.tenantId(),
                "/api/v1/access-grants",
                "{\"vendorId\":\""
                    + vendorId
                    + "\",\"internalSystemId\":\""
                    + systemId
                    + "\",\"privilegeLevel\":\""
                    + privilege
                    + "\",\"accessMethod\":\"API\",\"sourceKind\":\"Customer Entered\"}")
            .get("id")
            .asText());
  }

  @Test
  void deterministicRankingPaginationAndTerminalEntity() throws Exception {
    Fixture f = fixture("conc-rank");
    UUID vendorA = createVendor(f, "Vendor A", "VND-CONC-4");
    UUID vendorB = createVendor(f, "Vendor B", "VND-CONC-5");
    UUID big = createEntity(f, "Big Cloud", "CLOUD_INFRASTRUCTURE_PROVIDER");
    UUID midArrangements = createEntity(f, "Mid Arrangements", "SUBPROCESSOR");
    UUID midPlain = createEntity(f, "Mid Plain", "SUBPROCESSOR");
    confirmRelationship(f, createRelationship(f, vendorA, big));
    confirmRelationship(f, createRelationship(f, vendorB, big));
    UUID midRelationship = createRelationship(f, vendorA, midArrangements);
    confirmRelationship(f, midRelationship);
    confirmRelationship(f, createRelationship(f, vendorB, midPlain));
    UUID arrangement = createArrangement(f, vendorA, "Hosting", "Material");
    confirmAssociation(f, createAssociation(f, midRelationship, arrangement));

    JsonNode entries =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/entries");
    assertEquals(big.toString(), entries.get("entries").get(0).get("fourthPartyId").asText());
    // Tie on vendor count (1 each): arrangement count breaks it.
    assertEquals(
        midArrangements.toString(), entries.get("entries").get(1).get("fourthPartyId").asText());
    assertEquals(midPlain.toString(), entries.get("entries").get(2).get("fourthPartyId").asText());

    JsonNode page =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/fourth-party-concentration/entries?limit=1&offset=2");
    assertEquals(1, page.get("entries").size());
    assertEquals(3, page.get("totalEntries").asLong());
    assertEquals(midPlain.toString(), page.get("entries").get(0).get("fourthPartyId").asText());

    JsonNode byName =
        getJson(
            f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/entries?sort=name_asc");
    assertEquals(big.toString(), byName.get("entries").get(0).get("fourthPartyId").asText());
    assertEquals(
        midArrangements.toString(), byName.get("entries").get(1).get("fourthPartyId").asText());

    // Ending the entity removes it from the explorer and from metrics even
    // though its relationships stay CONFIRMED in storage (no cascade in V21).
    postJson(
        f.proposer(),
        f.tenantId(),
        "/api/v1/fourth-parties/" + big + "/end",
        "{\"reason\":\"no longer used\"}");
    JsonNode afterEnd =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/entries");
    assertEquals(2, afterEnd.get("totalEntries").asLong());
    JsonNode overview =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/overview");
    assertEquals(1, overview.get("fourthPartiesEnded").asLong());
    assertEquals(2, overview.get("eligibleRelationships").asLong());
    assertEquals(2, overview.get("excludedRelationships").asLong());
    JsonNode impact =
        getJson(
            f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/" + big + "/impact");
    assertEquals(0, impact.get("entry").get("confirmedVendorCount").asLong());
    assertTrue(impact.get("missingInfo").get("notes").toString().contains("history"));
  }

  @Test
  void emptyZeroDenominatorValidationAndTenantIsolation() throws Exception {
    Fixture f = fixture("conc-empty");
    JsonNode overview =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/overview");
    assertEquals(0, overview.get("fourthParties").asLong());
    assertEquals(0, overview.get("distinctConfirmedArrangements").asLong());
    assertEquals(0, overview.get("materialityDistribution").size());
    assertTrue(overview.get("gaps").toString().contains("no denominator"));

    // Entity with nothing confirmed: share has no percentage at zero denominator.
    UUID lonely = createEntity(f, "Lonely Party", "SUBPROCESSOR");
    JsonNode entries =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/entries");
    JsonNode entry = entryFor(entries, lonely);
    assertEquals(0, entry.get("arrangementShare").get("denominator").asLong());
    assertTrue(entry.get("arrangementShare").get("sharePercent").isNull());

    for (String bad :
        new String[] {
          "/api/v1/fourth-party-concentration/entries?sort=highest_risk",
          "/api/v1/fourth-party-concentration/entries?materiality=Critical",
          "/api/v1/fourth-party-concentration/entries?partyType=UNKNOWN_TYPE",
          "/api/v1/fourth-party-concentration/entries?limit=0",
          "/api/v1/fourth-party-concentration/entries?limit=501",
          "/api/v1/fourth-party-concentration/entries?offset=-1"
        }) {
      mvc.perform(
              get(bad)
                  .header("Authorization", "Bearer " + f.proposer())
                  .header("X-Tenant-Id", f.tenantId()))
          .andExpect(status().isBadRequest());
    }
    // Missing tenant header fails closed on every endpoint.
    for (String path :
        new String[] {
          "/api/v1/fourth-party-concentration/overview",
          "/api/v1/fourth-party-concentration/entries",
          "/api/v1/fourth-party-concentration/" + lonely + "/impact"
        }) {
      mvc.perform(get(path).header("Authorization", "Bearer " + f.proposer()))
          .andExpect(status().isBadRequest());
    }

    // Another tenant: impact id is not found, overview stays empty.
    Fixture other = fixture("conc-other");
    mvc.perform(
            get("/api/v1/fourth-party-concentration/" + lonely + "/impact")
                .header("Authorization", "Bearer " + other.proposer())
                .header("X-Tenant-Id", other.tenantId()))
        .andExpect(status().isNotFound());
    JsonNode otherOverview =
        getJson(other.proposer(), other.tenantId(), "/api/v1/fourth-party-concentration/overview");
    assertEquals(0, otherOverview.get("fourthParties").asLong());
    JsonNode otherEntries =
        getJson(other.proposer(), other.tenantId(), "/api/v1/fourth-party-concentration/entries");
    assertEquals(0, otherEntries.get("totalEntries").asLong());
  }
}
