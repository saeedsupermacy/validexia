package com.validexia.reporting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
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
 * End-to-end reporting flows through the real filter chain (V27, M3.15): all eight reports over a
 * seeded tenant with exact counts/denominators, confirmed-vs-unverified separation, derived
 * overdue, manual-vs-internal provenance, shared filters (individual, combined, half-open UTC date
 * boundaries), invalid/unsupported filter rejection, CSV parity with formula guarding and export
 * audit, empty-tenant behaviour, and tenant isolation including exports.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-reporting-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ReportingFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private static final JsonMapper json = JsonMapper.builder().build();

  private record Fixture(
      UUID tenantId,
      String adminSubject,
      UUID adminId,
      String memberSubject,
      UUID memberId,
      UUID vendor1,
      UUID vendor2,
      UUID arrangement1,
      UUID fourthParty1,
      UUID system1) {}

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

  private UUID newTenant(String name) {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, ?, ?)",
        tenantId,
        name,
        "t-" + tenantId);
    return tenantId;
  }

  private UUID seedVendor(UUID tenantId, String name, String status, String createdAt) {
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
        vendorId,
        tenantId,
        name,
        "V-" + vendorId,
        status,
        Timestamp.from(Instant.parse(createdAt)),
        Timestamp.from(Instant.parse(createdAt)));
    return vendorId;
  }

  private Fixture fixture() throws Exception {
    UUID tenantId = newTenant("Reporting Tenant");
    String suffix = UUID.randomUUID().toString();
    String adminSubject = "rep-admin-" + suffix;
    String memberSubject = "rep-member-" + suffix;
    UUID adminId = addUser(adminSubject, tenantId, "admin");
    UUID memberId = addUser(memberSubject, tenantId, "member");
    admin.update("UPDATE public.users SET display_name = '=Formula Owner' WHERE id = ?", memberId);

    UUID vendor1 = seedVendor(tenantId, "Acme", "Active", "2026-01-15T00:00:00Z");
    UUID vendor2 = seedVendor(tenantId, "Beta", "Terminated", "2026-02-01T00:00:00Z");
    UUID vendor3 = seedVendor(tenantId, "Gamma", "Active", "2026-03-15T00:00:00Z");

    UUID arrangement1 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.third_party_arrangements (id, tenant_id, vendor_id, service_name,"
            + " business_function, materiality, materiality_basis, owner_user_id, status,"
            + " start_date) VALUES (?, ?, ?, 'Hosting', 'Infrastructure', 'Material', 'Core', ?,"
            + " 'Active', DATE '2026-01-01')",
        arrangement1,
        tenantId,
        vendor1,
        memberId);
    UUID arrangement2 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.third_party_arrangements (id, tenant_id, vendor_id, service_name,"
            + " materiality, status) VALUES (?, ?, ?, 'Support', 'Not Material', 'Ended')",
        arrangement2,
        tenantId,
        vendor1);

    UUID fourthParty1 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.fourth_parties (id, tenant_id, name, party_type, status,"
            + " created_by_user_id, verified_by_user_id, verified_at, verification_note)"
            + " VALUES (?, ?, 'SubCo', 'SUBPROCESSOR', 'CONFIRMED', ?, ?, now(), 'checked')",
        fourthParty1,
        tenantId,
        memberId,
        adminId);
    UUID fourthParty2 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.fourth_parties (id, tenant_id, name, party_type, status,"
            + " created_by_user_id) VALUES (?, ?, 'MaybeCo', 'SAAS_TECHNOLOGY_PROVIDER', 'UNVERIFIED', ?)",
        fourthParty2,
        tenantId,
        memberId);
    UUID relationship1 =
        seedRelationship(tenantId, vendor1, fourthParty1, "CONFIRMED", memberId, adminId);
    seedRelationship(tenantId, vendor1, fourthParty2, "UNVERIFIED", memberId, null);
    seedRelationship(tenantId, vendor3, fourthParty1, "CONFIRMED", memberId, adminId);
    admin.update(
        "INSERT INTO public.arrangement_fourth_parties (id, tenant_id, vendor_fourth_party_id,"
            + " arrangement_id, status, created_by_user_id, verified_by_user_id, verified_at,"
            + " verification_note) VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, now(), 'checked')",
        UUID.randomUUID(),
        tenantId,
        relationship1,
        arrangement1,
        memberId,
        adminId);

    UUID system1 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.internal_systems (id, tenant_id, name, status, owner_user_id)"
            + " VALUES (?, ?, 'CRM', 'Active', ?)",
        system1,
        tenantId,
        memberId);
    UUID system2 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.internal_systems (id, tenant_id, name, status, retired_by_user_id,"
            + " retired_at) VALUES (?, ?, 'Legacy', 'Retired', ?, now())",
        system2,
        tenantId,
        adminId);
    seedGrant(tenantId, vendor1, system1, "Admin", "Active", "Unverified", memberId, null);
    seedGrant(tenantId, vendor1, system1, "Read", "Active", "Confirmed", memberId, adminId);
    seedGrant(tenantId, vendor1, system2, "Write", "Active", "Unverified", memberId, null);
    admin.update(
        "INSERT INTO public.access_grants (id, tenant_id, vendor_id, internal_system_id,"
            + " privilege_level, access_method, source_kind, lifecycle_status,"
            + " verification_status, created_by_user_id, revoked_by_user_id, revoked_at,"
            + " revocation_reason)"
            + " VALUES (?, ?, ?, ?, 'Read', 'API', 'Customer Entered', 'Revoked', 'Unverified',"
            + " ?, ?, now(), 'contract ended')",
        UUID.randomUUID(),
        tenantId,
        vendor1,
        system1,
        memberId,
        adminId);

    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id,"
            + " created_at, updated_at) VALUES (?, ?, ?, 'In Review', ?,"
            + " '2026-06-01T00:00:00Z'::timestamptz, '2026-06-01T00:00:00Z'::timestamptz)",
        assessmentId,
        tenantId,
        vendor1,
        adminId);
    UUID finding1 = seedFinding(tenantId, assessmentId, "High", "Approved");
    seedFinding(tenantId, assessmentId, "Low", "Pending Approval");
    seedFinding(tenantId, assessmentId, "Medium", "Approved");
    seedFinding(tenantId, assessmentId, "Critical", "Rejected");

    UUID planId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.remediation_plans (id, tenant_id, finding_id, title, status,"
            + " owner_user_id, due_date, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Fix MFA', 'OPEN', ?, ?, ?)",
        planId,
        tenantId,
        finding1,
        memberId,
        java.sql.Date.valueOf(LocalDate.now().minusDays(1)),
        memberId);
    admin.update(
        "INSERT INTO public.remediation_actions (id, tenant_id, plan_id, title, status,"
            + " owner_user_id, due_date, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Enable MFA', 'IN_PROGRESS', NULL, ?, ?)",
        UUID.randomUUID(),
        tenantId,
        planId,
        java.sql.Date.valueOf(LocalDate.now().minusDays(2)),
        memberId);
    admin.update(
        "INSERT INTO public.remediation_actions (id, tenant_id, plan_id, title, status,"
            + " owner_user_id, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Document it', 'COMPLETED', ?, ?)",
        UUID.randomUUID(),
        tenantId,
        planId,
        memberId,
        memberId);
    admin.update(
        "INSERT INTO public.remediation_decisions (id, tenant_id, plan_id, decision_type, reason,"
            + " decided_by_user_id, submission_version)"
            + " VALUES (?, ?, ?, 'REJECT_SUBMISSION', 'evidence missing', ?, 1)",
        UUID.randomUUID(),
        tenantId,
        planId,
        adminId);

    UUID monitoringId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.monitoring_records (id, tenant_id, target_type, vendor_id,"
            + " owner_user_id, status, cadence, next_review_at, created_by_user_id)"
            + " VALUES (?, ?, 'VENDOR', ?, ?, 'ACTIVE', 'MONTHLY', ?, ?)",
        monitoringId,
        tenantId,
        vendor1,
        memberId,
        java.sql.Date.valueOf(LocalDate.now().minusDays(3)),
        memberId);
    admin.update(
        "INSERT INTO public.monitoring_reviews (id, tenant_id, monitoring_id, outcome,"
            + " reviewed_by_user_id) VALUES (?, ?, ?, 'ISSUE_IDENTIFIED', ?)",
        UUID.randomUUID(),
        tenantId,
        monitoringId,
        memberId);

    UUID manualEvent = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.risk_events (id, tenant_id, title, event_type, severity, status,"
            + " source_type, target_type, vendor_id, reporter_user_id)"
            + " VALUES (?, ?, 'Observed outage', 'EXTERNAL_OBSERVATION', 'UNASSESSED', 'NEW',"
            + " 'MANUAL_OBSERVATION', 'VENDOR', ?, ?)",
        manualEvent,
        tenantId,
        vendor1,
        memberId);
    UUID grantForEvent =
        admin.queryForObject(
            "SELECT id FROM public.access_grants WHERE tenant_id = ? AND privilege_level = 'Admin'",
            UUID.class,
            tenantId);
    admin.update(
        "INSERT INTO public.risk_events (id, tenant_id, title, event_type, severity, status,"
            + " source_type, source_action, source_event_key, target_type, access_grant_id,"
            + " finding_id, remediation_plan_id)"
            + " VALUES (?, ?, 'Grant changed', 'ACCESS_GRANT_CHANGE', 'HIGH', 'TRIAGED',"
            + " 'INTERNAL_DOMAIN_EVENT', 'GRANT_CONFIRMED', ?, 'ACCESS_GRANT', ?, ?, ?)",
        UUID.randomUUID(),
        tenantId,
        "key-" + UUID.randomUUID(),
        grantForEvent,
        finding1,
        planId);

    UUID document1 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, processing_status, uploaded_by_user_id)"
            + " VALUES (?, ?, ?, 'soc2.pdf', 'application/pdf', 10, 'abc', ?, 'Ready', ?)",
        document1,
        tenantId,
        vendor1,
        "k-" + document1,
        memberId);
    UUID document2 = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, file_name, file_type, file_size, sha256,"
            + " storage_key, processing_status, uploaded_by_user_id)"
            + " VALUES (?, ?, 'notes.txt', 'text/plain', 5, 'def', ?, 'Pending', ?)",
        document2,
        tenantId,
        "k-" + document2,
        memberId);
    admin.update(
        "INSERT INTO public.document_evidence_links (id, tenant_id, document_id, target_type,"
            + " target_id, linked_by_user_id) VALUES (?, ?, ?, 'VENDOR', ?, ?)",
        UUID.randomUUID(),
        tenantId,
        document1,
        vendor1,
        memberId);
    admin.update(
        "INSERT INTO public.document_evidence_links (id, tenant_id, document_id, target_type,"
            + " target_id, linked_by_user_id) VALUES (?, ?, ?, 'RISK_EVENT', ?, ?)",
        UUID.randomUUID(),
        tenantId,
        document1,
        manualEvent,
        memberId);

    return new Fixture(
        tenantId,
        adminSubject,
        adminId,
        memberSubject,
        memberId,
        vendor1,
        vendor2,
        arrangement1,
        fourthParty1,
        system1);
  }

  private UUID seedRelationship(
      UUID tenantId,
      UUID vendorId,
      UUID fourthPartyId,
      String status,
      UUID creatorId,
      UUID verifierId) {
    UUID id = UUID.randomUUID();
    if (verifierId == null) {
      admin.update(
          "INSERT INTO public.vendor_fourth_parties (id, tenant_id, vendor_id, fourth_party_id,"
              + " relationship_type, status, source_kind, created_by_user_id)"
              + " VALUES (?, ?, ?, ?, 'SUBPROCESSOR', ?, 'CUSTOMER_ENTERED', ?)",
          id,
          tenantId,
          vendorId,
          fourthPartyId,
          status,
          creatorId);
    } else {
      admin.update(
          "INSERT INTO public.vendor_fourth_parties (id, tenant_id, vendor_id, fourth_party_id,"
              + " relationship_type, status, source_kind, created_by_user_id, verified_by_user_id,"
              + " verified_at, verification_note)"
              + " VALUES (?, ?, ?, ?, 'SUBPROCESSOR', ?, 'CUSTOMER_ENTERED', ?, ?, now(),"
              + " 'checked')",
          id,
          tenantId,
          vendorId,
          fourthPartyId,
          status,
          creatorId,
          verifierId);
    }
    return id;
  }

  private UUID seedGrant(
      UUID tenantId,
      UUID vendorId,
      UUID systemId,
      String privilege,
      String lifecycle,
      String verification,
      UUID creatorId,
      UUID verifierId) {
    UUID id = UUID.randomUUID();
    if (verifierId == null) {
      admin.update(
          "INSERT INTO public.access_grants (id, tenant_id, vendor_id, internal_system_id,"
              + " privilege_level, access_method, source_kind, lifecycle_status,"
              + " verification_status, created_by_user_id)"
              + " VALUES (?, ?, ?, ?, ?, 'API', 'Customer Entered', ?, ?, ?)",
          id,
          tenantId,
          vendorId,
          systemId,
          privilege,
          lifecycle,
          verification,
          creatorId);
    } else {
      admin.update(
          "INSERT INTO public.access_grants (id, tenant_id, vendor_id, internal_system_id,"
              + " privilege_level, access_method, source_kind, lifecycle_status,"
              + " verification_status, created_by_user_id, verified_by_user_id, verified_at)"
              + " VALUES (?, ?, ?, ?, ?, 'API', 'Customer Entered', ?, ?, ?, ?, now())",
          id,
          tenantId,
          vendorId,
          systemId,
          privilege,
          lifecycle,
          verification,
          creatorId,
          verifierId);
    }
    return id;
  }

  private UUID seedFinding(UUID tenantId, UUID assessmentId, String severity, String status) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status)"
            + " VALUES (?, ?, ?, 'Missing', ?, 'Finding', 'x', ?)",
        id,
        tenantId,
        assessmentId,
        severity,
        status);
    return id;
  }

  private JsonNode report(Fixture fixture, String path) throws Exception {
    MvcResult result =
        mvc.perform(
                get(java.net.URI.create(path))
                    .header("Authorization", "Bearer " + token(fixture.memberSubject()))
                    .header("X-Tenant-Id", fixture.tenantId()))
            .andReturn();
    assertEquals(
        200,
        result.getResponse().getStatus(),
        path + " -> " + result.getResponse().getContentAsString());
    return json.readTree(result.getResponse().getContentAsString());
  }

  private static JsonNode metric(JsonNode report, String id) {
    for (JsonNode metric : report.get("summary")) {
      if (metric.get("id").asText().equals(id)) {
        return metric;
      }
    }
    throw new AssertionError("missing metric " + id);
  }

  private static JsonNode breakdownRow(JsonNode report, String section, String key) {
    for (JsonNode breakdown : report.get("breakdowns")) {
      if (breakdown.get("id").asText().equals(section)) {
        for (JsonNode row : breakdown.get("rows")) {
          if (row.get("key").asText().equals(key)) {
            return row;
          }
        }
      }
    }
    throw new AssertionError("missing row " + section + "/" + key);
  }

  @Test
  void allEightReportsWithExactCounts() throws Exception {
    Fixture f = fixture();

    JsonNode catalogue = report(f, "/api/v1/reports");
    assertEquals(8, catalogue.get("reports").size());
    assertTrue(catalogue.get("disclaimer").asText().startsWith("Reports summarize records"));

    JsonNode overview = report(f, "/api/v1/reports/overview");
    assertEquals(3, metric(overview, "vendors_total").get("value").asLong());
    assertEquals(1, metric(overview, "arrangements_material").get("numerator").asLong());
    assertEquals(2, metric(overview, "arrangements_material").get("denominator").asLong());
    assertEquals(50.0, metric(overview, "arrangements_material").get("percentage").asDouble());
    assertEquals(2, metric(overview, "fourth_party_entities_total").get("value").asLong());
    assertEquals(2, metric(overview, "fourth_party_relationships_confirmed").get("value").asLong());
    assertEquals(
        1, metric(overview, "fourth_party_relationships_unverified").get("value").asLong());
    assertEquals(3, metric(overview, "access_grants_active").get("value").asLong());
    assertEquals(2, metric(overview, "access_grants_active_unverified").get("value").asLong());
    assertEquals(1, metric(overview, "access_grants_revoked").get("value").asLong());
    assertEquals(1, metric(overview, "assessments_open").get("value").asLong());
    assertEquals(1, metric(overview, "findings_awaiting_review").get("value").asLong());
    assertEquals(1, metric(overview, "remediation_actions_overdue").get("value").asLong());
    assertEquals(1, metric(overview, "monitoring_reviews_overdue").get("value").asLong());
    assertEquals(2, metric(overview, "risk_events_open").get("value").asLong());
    assertTrue(metric(overview, "overall_risk_score").get("value").isNull());
    assertEquals("UNAVAILABLE", metric(overview, "overall_risk_score").get("coverage").asText());
    assertEquals(2, breakdownRow(overview, "vendors_by_status", "Active").get("value").asLong());

    JsonNode assessments = report(f, "/api/v1/reports/assessments");
    assertEquals(1, metric(assessments, "vendors_with_assessment").get("numerator").asLong());
    assertEquals(3, metric(assessments, "vendors_with_assessment").get("denominator").asLong());
    assertEquals(33.3, metric(assessments, "vendors_with_assessment").get("percentage").asDouble());
    assertEquals(
        "PARTIAL", metric(assessments, "vendors_with_assessment").get("coverage").asText());
    assertEquals(
        1, metric(assessments, "approved_findings_with_remediation").get("value").asLong());
    assertEquals(
        1, metric(assessments, "approved_findings_without_remediation").get("value").asLong());

    JsonNode arrangements = report(f, "/api/v1/reports/arrangements");
    assertEquals(1, metric(arrangements, "arrangements_missing_owner").get("value").asLong());
    assertEquals(
        1, metric(arrangements, "arrangements_with_confirmed_association").get("value").asLong());
    assertEquals(
        "Acme",
        breakdownRow(arrangements, "arrangements_by_vendor", f.vendor1().toString())
            .get("label")
            .asText());

    JsonNode fourthParties = report(f, "/api/v1/reports/fourth-parties");
    assertEquals(
        2,
        metric(fourthParties, "relationships_confirmed_with_confirmed_entity")
            .get("value")
            .asLong());
    assertEquals(
        1, metric(fourthParties, "associations_confirmed_valid_parent").get("value").asLong());
    assertEquals(
        2,
        breakdownRow(fourthParties, "concentration_distinct_vendors", f.fourthParty1().toString())
            .get("value")
            .asLong());
    assertTrue(
        breakdownRow(fourthParties, "concentration_distinct_vendors", f.fourthParty1().toString())
            .get("percentage")
            .isNull());

    JsonNode systems = report(f, "/api/v1/reports/internal-systems");
    assertEquals(2, metric(systems, "systems_with_vendor_associated_grant").get("value").asLong());
    assertEquals(0, metric(systems, "systems_without_grants").get("value").asLong());
    assertEquals(1, metric(systems, "active_grants_to_retired_systems").get("value").asLong());
    assertTrue(metric(systems, "system_criticality").get("value").isNull());

    JsonNode remediation = report(f, "/api/v1/reports/remediation");
    assertEquals(1, metric(remediation, "plans_overdue").get("value").asLong());
    assertEquals(1, metric(remediation, "actions_unassigned_open").get("value").asLong());
    assertEquals(0, metric(remediation, "plans_risk_accepted").get("value").asLong());
    assertEquals(
        1,
        breakdownRow(remediation, "decisions_by_type", "REJECT_SUBMISSION").get("value").asLong());
    assertEquals(
        "Unassigned",
        breakdownRow(remediation, "open_actions_by_owner", "UNASSIGNED").get("label").asText());

    JsonNode monitoring = report(f, "/api/v1/reports/monitoring-risk-events");
    assertEquals(1, metric(monitoring, "risk_events_manual").get("value").asLong());
    assertEquals(1, metric(monitoring, "risk_events_internal").get("value").asLong());
    assertEquals(1, metric(monitoring, "reviews_in_range").get("value").asLong());
    assertTrue(monitoring.get("notice").asText().contains("External continuous monitoring"));
    assertEquals(
        1,
        breakdownRow(monitoring, "reviews_by_outcome", "ISSUE_IDENTIFIED").get("value").asLong());

    JsonNode evidence = report(f, "/api/v1/reports/evidence");
    assertEquals(1, metric(evidence, "documents_linked").get("value").asLong());
    assertEquals(1, metric(evidence, "documents_unlinked").get("value").asLong());
    assertEquals(1, metric(evidence, "vendors_with_evidence_link").get("numerator").asLong());
    assertEquals(3, metric(evidence, "vendors_with_evidence_link").get("denominator").asLong());
    assertEquals(
        1, breakdownRow(evidence, "links_by_target_type", "RISK_EVENT").get("value").asLong());
  }

  @Test
  void filtersIndividualCombinedAndDateBoundaries() throws Exception {
    Fixture f = fixture();

    // Half-open [from, to): vendor2 created exactly at from counts; vendor3 after to does not.
    JsonNode ranged =
        report(f, "/api/v1/reports/overview?from=2026-02-01T00:00:00Z&to=2026-03-01T00:00:00Z");
    assertEquals(1, metric(ranged, "vendors_total").get("value").asLong());

    JsonNode byVendor = report(f, "/api/v1/reports/assessments?vendorId=" + f.vendor1());
    assertEquals(1, metric(byVendor, "assessments_total").get("value").asLong());
    assertEquals(1, metric(byVendor, "vendors_with_assessment").get("denominator").asLong());

    JsonNode bySeverity = report(f, "/api/v1/reports/assessments?severity=High");
    assertEquals(1, metric(bySeverity, "findings_total").get("value").asLong());

    JsonNode combined =
        report(
            f,
            "/api/v1/reports/assessments?vendorId="
                + f.vendor1()
                + "&status=In%20Review&severity=Medium");
    assertEquals(1, metric(combined, "findings_total").get("value").asLong());

    JsonNode manualOnly =
        report(f, "/api/v1/reports/monitoring-risk-events?eventSource=MANUAL_OBSERVATION");
    assertEquals(1, metric(manualOnly, "risk_events_total").get("value").asLong());
    assertEquals(0, metric(manualOnly, "risk_events_internal").get("value").asLong());

    JsonNode unassessed = report(f, "/api/v1/reports/monitoring-risk-events?severity=UNASSESSED");
    assertEquals(1, metric(unassessed, "risk_events_total").get("value").asLong());

    // Vendor filter narrows both sides of the evidence coverage ratio (never over 100%).
    JsonNode evidenceByVendor = report(f, "/api/v1/reports/evidence?vendorId=" + f.vendor2());
    assertEquals(
        0, metric(evidenceByVendor, "vendors_with_evidence_link").get("numerator").asLong());
    assertEquals(
        1, metric(evidenceByVendor, "vendors_with_evidence_link").get("denominator").asLong());
    // Vendor filter applies to the grant side of system association metrics.
    JsonNode systemsByVendor =
        report(f, "/api/v1/reports/internal-systems?vendorId=" + f.vendor2());
    assertEquals(
        0, metric(systemsByVendor, "systems_with_vendor_associated_grant").get("value").asLong());
    assertEquals(2, metric(systemsByVendor, "systems_without_grants").get("value").asLong());
  }

  @Test
  void invalidAndUnsupportedFiltersRejected() throws Exception {
    Fixture f = fixture();
    String[][] bad = {
      {"/api/v1/reports/overview?vendorId=" + f.vendor1(), "400"},
      {"/api/v1/reports/assessments?status=Bogus", "400"},
      {"/api/v1/reports/assessments?severity=UNASSESSED", "400"},
      {"/api/v1/reports/overview?from=not-a-date", "400"},
      {"/api/v1/reports/assessments?vendorId=abc", "400"},
      {"/api/v1/reports/overview?from=2026-02-01T00:00:00Z&to=2026-02-01T00:00:00Z", "400"},
      {"/api/v1/reports/nope", "404"},
      {"/api/v1/reports/evidence?ownerUserId=" + f.memberId(), "400"},
    };
    for (String[] entry : bad) {
      MvcResult result =
          mvc.perform(
                  get(entry[0])
                      .header("Authorization", "Bearer " + token(f.memberSubject()))
                      .header("X-Tenant-Id", f.tenantId()))
              .andReturn();
      assertEquals(Integer.parseInt(entry[1]), result.getResponse().getStatus(), entry[0]);
      JsonNode error = json.readTree(result.getResponse().getContentAsString());
      assertTrue(error.has("code") && error.has("message"), entry[0]);
    }
    // No tenant header: rejected, never a cross-tenant report.
    mvc.perform(
            get("/api/v1/reports/overview")
                .header("Authorization", "Bearer " + token(f.memberSubject())))
        .andExpect(status().isBadRequest());
  }

  @Test
  void csvExportParityFormulaGuardAndAudit() throws Exception {
    Fixture f = fixture();
    MvcResult result =
        mvc.perform(
                get("/api/v1/reports/remediation/export.csv")
                    .header("Authorization", "Bearer " + token(f.memberSubject()))
                    .header("X-Tenant-Id", f.tenantId()))
            .andExpect(status().isOk())
            .andReturn();
    assertTrue(result.getResponse().getContentType().contains("text/csv"));
    String csv = result.getResponse().getContentAsString();
    assertTrue(csv.contains("report_type,remediation"));
    assertTrue(csv.contains("Reports summarize records currently stored in Validexia."));
    assertTrue(csv.contains("summary,plans_total,Remediation plans,1,"));
    assertTrue(csv.contains(",UNAVAILABLE,"));
    // Owner display name is formula-shaped; the export must guard it.
    assertTrue(csv.contains("'=Formula Owner"));
    assertFalse(csv.contains(",=Formula Owner"));
    Long audits =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'REPORT_EXPORTED' AND entity_type = 'REPORT'"
                + " AND entity_id = 'remediation'",
            Long.class,
            f.tenantId().toString());
    assertEquals(1L, audits);
  }

  @Test
  void tenantIsolationAndEmptyTenant() throws Exception {
    Fixture f = fixture();
    UUID otherTenant = newTenant("Other Tenant");
    String otherSubject = "rep-other-" + UUID.randomUUID();
    addUser(otherSubject, otherTenant, "member");
    seedVendor(otherTenant, "OtherVendor", "Active", "2026-01-01T00:00:00Z");

    // Other tenant sees only its own vendor.
    MvcResult otherResult =
        mvc.perform(
                get("/api/v1/reports/overview")
                    .header("Authorization", "Bearer " + token(otherSubject))
                    .header("X-Tenant-Id", otherTenant))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode other = json.readTree(otherResult.getResponse().getContentAsString());
    assertEquals(1, metric(other, "vendors_total").get("value").asLong());
    assertEquals(0, metric(other, "risk_events_open").get("value").asLong());

    // Filtering by tenant A's vendor inside tenant B yields zeros, never A's data (no oracle).
    MvcResult leakResult =
        mvc.perform(
                get("/api/v1/reports/assessments?vendorId=" + f.vendor1())
                    .header("Authorization", "Bearer " + token(otherSubject))
                    .header("X-Tenant-Id", otherTenant))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode leak = json.readTree(leakResult.getResponse().getContentAsString());
    assertEquals(0, metric(leak, "assessments_total").get("value").asLong());
    assertEquals(0, metric(leak, "vendors_with_assessment").get("denominator").asLong());
    assertTrue(metric(leak, "vendors_with_assessment").get("percentage").isNull());

    // Tenant A's member cannot select tenant B at all.
    mvc.perform(
            get("/api/v1/reports/overview")
                .header("Authorization", "Bearer " + token(f.memberSubject()))
                .header("X-Tenant-Id", otherTenant))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/reports/overview/export.csv")
                .header("Authorization", "Bearer " + token(f.memberSubject()))
                .header("X-Tenant-Id", otherTenant))
        .andExpect(status().isForbidden());

    // Empty tenant: zeros, null percentages, no fabricated 100%.
    UUID emptyTenant = newTenant("Empty Tenant");
    String emptySubject = "rep-empty-" + UUID.randomUUID();
    addUser(emptySubject, emptyTenant, "member");
    MvcResult emptyResult =
        mvc.perform(
                get("/api/v1/reports/assessments")
                    .header("Authorization", "Bearer " + token(emptySubject))
                    .header("X-Tenant-Id", emptyTenant))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode empty = json.readTree(emptyResult.getResponse().getContentAsString());
    assertEquals(0, metric(empty, "assessments_total").get("value").asLong());
    assertTrue(metric(empty, "vendors_with_assessment").get("percentage").isNull());
  }
}
