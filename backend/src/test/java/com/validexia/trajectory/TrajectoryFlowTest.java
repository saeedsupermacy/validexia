package com.validexia.trajectory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * End-to-end Risk Trajectory flows (M3.9) through the real filter chain: replay of the audit chain
 * reproduces confirmed-record history with complete coverage, current counts reconcile with M3.8,
 * series/net change appear only when coverage is complete, a record without audit history makes
 * coverage incomplete and withholds aggregates while the timeline still shows, raw audit payloads
 * (verification notes) never leave the server, validation rejects bad metrics/ranges, and another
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
class TrajectoryFlowTest {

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

  private record Fixture(UUID tenantId, String proposer, String confirmer) {}

  private Fixture fixture(String label) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Trajectory Tenant', ?)",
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

  @Test
  void completeHistorySeriesTimelineAndEntityHistory() throws Exception {
    Fixture f = fixture("traj-complete");
    UUID vendor = createVendor(f, "Vendor A", "VND-TRAJ-1");
    UUID entity =
        UUID.fromString(
            postJson(
                    f.proposer(),
                    f.tenantId(),
                    "/api/v1/fourth-parties",
                    "{\"name\":\"Hyperscale Cloud\",\"partyType\":\"CLOUD_INFRASTRUCTURE_PROVIDER\"}")
                .get("id")
                .asText());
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
        "{\"verificationNote\":\"secret basis text must not leak\"}");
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
        "{\"verificationNote\":\"schedule reviewed\"}");

    JsonNode overview = getJson(f.proposer(), f.tenantId(), "/api/v1/risk-trajectory/overview");
    assertTrue(overview.get("coverage").get("complete").asBoolean(), overview.toString());
    assertTrue(overview.get("coverage").get("integrity").get("verified").asBoolean());
    assertEquals(1, overview.get("current").get("confirmedVendorRelationships").asLong());
    assertEquals(1, overview.get("current").get("confirmedArrangementAssociations").asLong());
    assertEquals(
        1, overview.get("current").get("materialityDistribution").get("Material").asLong());
    assertTrue(overview.get("changeCountsByCategory").get("VENDOR_RELATIONSHIP").asLong() >= 2);
    assertFalse(overview.get("netChanges").isEmpty());

    // Current counts reconcile with M3.8.
    JsonNode concentration =
        getJson(f.proposer(), f.tenantId(), "/api/v1/fourth-party-concentration/overview");
    assertEquals(
        concentration.get("eligibleRelationships").asLong(),
        overview.get("current").get("confirmedVendorRelationships").asLong());
    assertEquals(
        concentration.get("eligibleAssociations").asLong(),
        overview.get("current").get("confirmedArrangementAssociations").asLong());

    JsonNode series =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-trajectory/series?metric=confirmed_vendor_relationships");
    assertEquals(0, series.get("startValue").asLong());
    assertEquals(1, series.get("endValue").asLong());
    assertEquals(1, series.get("netChange").asLong());
    assertTrue(series.get("points").size() >= 2);

    JsonNode events = getJson(f.proposer(), f.tenantId(), "/api/v1/risk-trajectory/events");
    assertTrue(events.get("total").asLong() >= 6);
    assertFalse(
        events.toString().contains("secret basis text"), "raw audit payload leaked: " + events);
    // Newest first, stable by seq.
    assertTrue(
        events.get("events").get(0).get("seq").asLong()
            > events.get("events").get(1).get("seq").asLong());

    JsonNode history =
        getJson(
            f.proposer(), f.tenantId(), "/api/v1/risk-trajectory/entities/fourth_party/" + entity);
    assertEquals("UNVERIFIED", history.get("currentStatus").asText());
    assertFalse(history.get("events").isEmpty());
    assertFalse(history.get("distinctVendorSeries").isNull());

    // Validation: unknown metric / category / reversed range.
    mvc.perform(
            get("/api/v1/risk-trajectory/series?metric=risk_score")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/risk-trajectory/events?category=NOPE")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/risk-trajectory/series?metric=confirmed_fourth_parties"
                    + "&from=2026-02-01&to=2026-01-01")
                .header("Authorization", "Bearer " + f.proposer())
                .header("X-Tenant-Id", f.tenantId()))
        .andExpect(status().isBadRequest());

    // Cross-tenant: another tenant sees an empty, complete history and 404s the entity.
    Fixture other = fixture("traj-other");
    JsonNode otherOverview =
        getJson(other.proposer(), other.tenantId(), "/api/v1/risk-trajectory/overview");
    assertEquals(0, otherOverview.get("current").get("confirmedVendorRelationships").asLong());
    assertEquals(0, otherOverview.get("coverage").get("relevantEventCount").asLong());
    mvc.perform(
            get("/api/v1/risk-trajectory/entities/fourth_party/" + entity)
                .header("Authorization", "Bearer " + other.proposer())
                .header("X-Tenant-Id", other.tenantId()))
        .andExpect(status().isNotFound());
  }

  @Test
  void recordWithoutAuditHistoryWithholdsAggregates() throws Exception {
    Fixture f = fixture("traj-incomplete");
    // A fourth party that exists in current records with no audit creation
    // event (e.g. predating audit coverage): coverage must go incomplete.
    UUID entityId = UUID.randomUUID();
    UUID proposerId =
        admin.queryForObject(
            "SELECT user_id FROM public.memberships WHERE tenant_id = ? AND role = 'admin'",
            UUID.class,
            f.tenantId());
    admin.update(
        "INSERT INTO public.fourth_parties (id, tenant_id, name, party_type, status,"
            + " created_by_user_id) VALUES (?, ?, 'Pre-audit Party', 'SAAS_TECHNOLOGY_PROVIDER', 'UNVERIFIED', ?)",
        entityId,
        f.tenantId(),
        proposerId);

    JsonNode overview = getJson(f.proposer(), f.tenantId(), "/api/v1/risk-trajectory/overview");
    assertFalse(overview.get("coverage").get("complete").asBoolean(), overview.toString());
    assertTrue(
        overview.get("coverage").get("reasons").toString().contains("MISSING_CREATION_EVENT"));
    assertTrue(overview.get("netChanges").isEmpty());

    JsonNode series =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-trajectory/series?metric=confirmed_fourth_parties");
    assertTrue(series.get("points").isEmpty());
    assertTrue(series.get("netChange").isNull());

    // Timeline still serves (empty here), entity history still answers.
    JsonNode events = getJson(f.proposer(), f.tenantId(), "/api/v1/risk-trajectory/events");
    assertEquals(0, events.get("total").asLong());
    JsonNode history =
        getJson(
            f.proposer(),
            f.tenantId(),
            "/api/v1/risk-trajectory/entities/fourth_party/" + entityId);
    assertEquals("UNVERIFIED", history.get("currentStatus").asText());
    assertTrue(history.get("distinctVendorSeries").isNull());
  }
}
