package com.validexia.reporting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.reporting.application.ReportDefinitions;
import com.validexia.reporting.application.ReportingData;
import com.validexia.reporting.application.ReportingService;
import com.validexia.reporting.infrastructure.ReportingRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for M3.15 reporting validation, assembly and CSV rendering: unsupported filters are
 * rejected (never silently ignored), vocabularies and date ranges are validated, percentages need a
 * reliable non-zero denominator, unavailable metrics stay unavailable, and CSV is parity-rendered
 * from the report object with formula-injection guarding and a hard row limit.
 */
class ReportingServiceTest {

  private static ReportingData.Filters filters(
      Instant from, Instant to, UUID vendorId, String status, String severity) {
    return new ReportingData.Filters(
        from, to, vendorId, null, null, null, status, severity, null, null, null);
  }

  private static final class FakeRepository extends ReportingRepository {
    List<ReportingData.AggregateRow> rows = List.of();
    String lastFunction;

    FakeRepository() {
      super(null, null);
    }

    @Override
    public List<ReportingData.AggregateRow> aggregate(
        UUID tenantId, UUID userId, String functionName, ReportingData.Filters filters) {
      lastFunction = functionName;
      return rows;
    }
  }

  private static final class FakeAudit extends AuditService {
    final List<String> actions = new ArrayList<>();
    String lastDetails;

    FakeAudit() {
      super(null, null);
    }

    @Override
    public UUID appendForTenant(
        UUID tenantId,
        UUID actorUserId,
        String action,
        String entityType,
        String entityId,
        String detailsJson) {
      actions.add(action + ":" + entityType + ":" + entityId);
      lastDetails = detailsJson;
      return UUID.randomUUID();
    }
  }

  /** Summary rows for every defined metric of a report, value 0 unless overridden. */
  private static List<ReportingData.AggregateRow> summaryRows(String slug) {
    List<ReportingData.AggregateRow> rows = new ArrayList<>();
    for (ReportDefinitions.MetricDef def : ReportDefinitions.bySlug(slug).summary()) {
      rows.add(new ReportingData.AggregateRow("summary", def.id(), def.id(), 0, null, null));
    }
    return rows;
  }

  @Test
  void catalogueListsEightReportsWithDisclaimer() {
    ReportingService service = new ReportingService(new FakeRepository(), new FakeAudit());
    ReportingData.Catalogue catalogue = service.catalogue();
    assertEquals(8, catalogue.reports().size());
    assertEquals(ReportingData.DISCLAIMER, catalogue.disclaimer());
    assertTrue(catalogue.reports().stream().anyMatch(e -> e.slug().equals("overview")));
    assertTrue(
        catalogue.reports().stream()
            .filter(e -> e.slug().equals("overview"))
            .allMatch(e -> e.supportedFilters().equals(List.of("from", "to"))));
  }

  @Test
  void unsupportedFilterIsRejectedNeverIgnored() {
    ReportingService service = new ReportingService(new FakeRepository(), new FakeAudit());
    ApiException error =
        assertThrows(
            ApiException.class,
            () ->
                service.report(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "overview",
                    filters(null, null, UUID.randomUUID(), null, null)));
    assertTrue(error.getMessage().contains("vendorId"));
    assertTrue(error.getMessage().contains("never silently ignored"));
  }

  @Test
  void invalidVocabularyAndDateRangeRejected() {
    ReportingService service = new ReportingService(new FakeRepository(), new FakeAudit());
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    assertThrows(
        ApiException.class,
        () ->
            service.report(tenant, user, "assessments", filters(null, null, null, "Bogus", null)));
    assertThrows(
        ApiException.class,
        () ->
            service.report(
                tenant, user, "assessments", filters(null, null, null, null, "UNASSESSED")));
    Instant from = Instant.parse("2026-12-02T00:00:00Z");
    Instant to = Instant.parse("2026-12-01T00:00:00Z");
    assertThrows(
        ApiException.class,
        () -> service.report(tenant, user, "overview", filters(from, to, null, null, null)));
    assertThrows(
        ApiException.class,
        () -> service.report(tenant, user, "overview", filters(from, from, null, null, null)));
    assertThrows(
        ApiException.class,
        () ->
            service.report(
                tenant,
                user,
                "overview",
                filters(
                    Instant.parse("2000-01-01T00:00:00Z"),
                    Instant.parse("2026-01-01T00:00:00Z"),
                    null,
                    null,
                    null)));
  }

  @Test
  void unknownReportIs404() {
    ReportingService service = new ReportingService(new FakeRepository(), new FakeAudit());
    ApiException error =
        assertThrows(
            ApiException.class,
            () ->
                service.report(
                    UUID.randomUUID(), UUID.randomUUID(), "nope", ReportingData.Filters.none()));
    assertEquals(404, error.status().value());
  }

  @Test
  void assemblyAttachesDefinitionsCoverageAndUnavailable() {
    FakeRepository repository = new FakeRepository();
    List<ReportingData.AggregateRow> rows = summaryRows("overview");
    rows.add(new ReportingData.AggregateRow("vendors_by_status", "Active", "Active", 3, 3L, 4L));
    repository.rows = rows;
    ReportingService service = new ReportingService(repository, new FakeAudit());
    ReportingData.Report report =
        service.report(
            UUID.randomUUID(), UUID.randomUUID(), "overview", ReportingData.Filters.none());
    assertEquals("report_overview", repository.lastFunction);
    assertEquals(ReportingData.DISCLAIMER, report.disclaimer());
    assertEquals("PARTIAL", report.coverage());
    assertNull(report.notice());
    ReportingData.Metric unavailable =
        report.summary().stream()
            .filter(m -> m.id().equals("overall_risk_score"))
            .findFirst()
            .orElseThrow();
    assertNull(unavailable.value());
    assertEquals("UNAVAILABLE", unavailable.coverage());
    ReportingData.BreakdownRow active = report.breakdowns().get(0).rows().get(0);
    assertEquals(75.0, active.percentage());
    assertFalse(report.limitations().isEmpty());
    for (ReportingData.Metric metric : report.summary()) {
      assertFalse(metric.definition().isBlank(), metric.id());
    }
  }

  @Test
  void emptyPopulationPercentageIsNullNever100() {
    FakeRepository repository = new FakeRepository();
    List<ReportingData.AggregateRow> rows = new ArrayList<>();
    for (ReportDefinitions.MetricDef def : ReportDefinitions.bySlug("assessments").summary()) {
      rows.add(new ReportingData.AggregateRow("summary", def.id(), def.id(), 0, 0L, 0L));
    }
    repository.rows = rows;
    ReportingService service = new ReportingService(repository, new FakeAudit());
    ReportingData.Report report =
        service.report(
            UUID.randomUUID(), UUID.randomUUID(), "assessments", ReportingData.Filters.none());
    for (ReportingData.Metric metric : report.summary()) {
      assertNull(metric.percentage(), metric.id());
    }
  }

  @Test
  void undefinedSectionFailsLoudly() {
    FakeRepository repository = new FakeRepository();
    List<ReportingData.AggregateRow> rows = summaryRows("overview");
    rows.add(new ReportingData.AggregateRow("mystery_section", "x", "x", 1, 1L, 1L));
    repository.rows = rows;
    ReportingService service = new ReportingService(repository, new FakeAudit());
    assertThrows(
        IllegalStateException.class,
        () ->
            service.report(
                UUID.randomUUID(), UUID.randomUUID(), "overview", ReportingData.Filters.none()));
  }

  @Test
  void csvParityFormulaGuardAndMetadata() {
    FakeRepository repository = new FakeRepository();
    List<ReportingData.AggregateRow> rows = summaryRows("arrangements");
    rows.add(
        new ReportingData.AggregateRow(
            "arrangements_by_vendor",
            UUID.randomUUID().toString(),
            "=HYPERLINK(\"http://evil.example\",\"click\")",
            2,
            2L,
            2L));
    rows.add(
        new ReportingData.AggregateRow(
            "arrangements_by_vendor",
            UUID.randomUUID().toString(),
            "Acme, Inc. \"quoted\"",
            1,
            1L,
            2L));
    repository.rows = rows;
    FakeAudit audit = new FakeAudit();
    ReportingService service = new ReportingService(repository, audit);
    UUID vendorId = UUID.randomUUID();
    String csv =
        service.exportCsv(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "arrangements",
            filters(null, null, vendorId, null, null));
    assertTrue(csv.startsWith("\uFEFFreport_title,Arrangements register\n"));
    assertTrue(csv.contains("report_type,arrangements\n"));
    assertTrue(csv.contains("generated_at,"));
    assertTrue(csv.contains("filter_vendorId," + vendorId));
    assertTrue(csv.contains(ReportingData.DISCLAIMER));
    assertTrue(
        csv.contains(
            "section,bucket_key,bucket_label,value,numerator,denominator,percentage,definition,coverage\n"));
    // Formula guard: the vendor name can never become a spreadsheet formula.
    assertTrue(csv.contains("'=HYPERLINK"));
    assertFalse(csv.contains(",=HYPERLINK"));
    // Quoting/escaping of commas and quotes.
    assertTrue(csv.contains("\"Acme, Inc. \"\"quoted\"\"\""));
    // Unavailable renders distinctly from an empty field.
    assertTrue(csv.contains("arrangement_system_links"));
    assertTrue(csv.contains(",UNAVAILABLE,"));
    // Export audited with type+filters only.
    assertEquals(List.of("REPORT_EXPORTED:REPORT:arrangements"), audit.actions);
    assertTrue(audit.lastDetails.contains(vendorId.toString()));
    assertFalse(audit.lastDetails.contains("HYPERLINK"));
  }

  @Test
  void csvRowLimitFailsClearly() {
    FakeRepository repository = new FakeRepository();
    List<ReportingData.AggregateRow> rows = summaryRows("arrangements");
    for (int i = 0; i < 1001; i++) {
      rows.add(
          new ReportingData.AggregateRow(
              "arrangements_by_vendor", "k" + i, "Vendor " + i, 1, 1L, 1001L));
    }
    repository.rows = rows;
    ReportingService service = new ReportingService(repository, new FakeAudit());
    ApiException error =
        assertThrows(
            ApiException.class,
            () ->
                service.report(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "arrangements",
                    ReportingData.Filters.none()));
    assertTrue(error.getMessage().contains("narrow the filters"));
  }

  @Test
  void monitoringReportCarriesVerbatimNotice() {
    FakeRepository repository = new FakeRepository();
    repository.rows = summaryRows("monitoring-risk-events");
    ReportingService service = new ReportingService(repository, new FakeAudit());
    ReportingData.Report report =
        service.report(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "monitoring-risk-events",
            ReportingData.Filters.none());
    assertEquals(ReportingData.MONITORING_NOTICE, report.notice());
    assertTrue(
        report.summary().stream()
            .anyMatch(m -> m.id().equals("external_monitoring_coverage") && m.value() == null));
  }
}
