package com.validexia.reporting.application;

import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.reporting.application.ReportDefinitions.BreakdownDef;
import com.validexia.reporting.application.ReportDefinitions.MetricDef;
import com.validexia.reporting.application.ReportDefinitions.ReportDef;
import com.validexia.reporting.application.ReportingData.AggregateRow;
import com.validexia.reporting.application.ReportingData.Breakdown;
import com.validexia.reporting.application.ReportingData.BreakdownRow;
import com.validexia.reporting.application.ReportingData.Catalogue;
import com.validexia.reporting.application.ReportingData.CatalogueEntry;
import com.validexia.reporting.application.ReportingData.Filters;
import com.validexia.reporting.application.ReportingData.Metric;
import com.validexia.reporting.application.ReportingData.Report;
import com.validexia.reporting.infrastructure.ReportingRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Application layer for reporting and export (V27, M3.15). Deterministic read-only aggregates over
 * stored records: the database aggregates, this service validates filters against each report's
 * declared support (unsupported filters are rejected, never silently ignored), attaches the
 * definition/coverage of every metric, and renders CSV from the exact same report object the API
 * returns, so export and screen cannot diverge. Any active tenant member may read and export;
 * tenant and actor come from the authenticated request context, never from parameters. Exports are
 * audited (report type and filters only, never report data).
 */
@Service
public class ReportingService {

  /** Maximum breakdown buckets per section; beyond this the caller must narrow filters. */
  static final int MAX_SECTION_ROWS = 1000;

  /** Maximum CSV data rows; exceeding exports fail with a clear error, never silent truncation. */
  static final int MAX_CSV_ROWS = 10_000;

  private static final Duration MAX_DATE_RANGE = Duration.ofDays(3662);

  private final ReportingRepository reports;
  private final AuditService audit;
  private final Clock clock;
  private final ObjectMapper json = new ObjectMapper();

  @Autowired
  public ReportingService(ReportingRepository reports, AuditService audit) {
    this(reports, audit, Clock.systemUTC());
  }

  ReportingService(ReportingRepository reports, AuditService audit, Clock clock) {
    this.reports = reports;
    this.audit = audit;
    this.clock = clock;
  }

  public Catalogue catalogue() {
    List<CatalogueEntry> entries = new ArrayList<>();
    for (ReportDef def : ReportDefinitions.ALL) {
      List<String> supported = new ArrayList<>(def.supportedFilters());
      supported.sort(Comparator.naturalOrder());
      entries.add(new CatalogueEntry(def.slug(), def.title(), def.description(), supported));
    }
    return new Catalogue(ReportingData.DISCLAIMER, entries);
  }

  public Report report(UUID tenantId, UUID userId, String slug, Filters filters) {
    ReportDef def = requireDef(slug);
    validateFilters(def, filters);
    List<AggregateRow> rows = reports.aggregate(tenantId, userId, def.functionName(), filters);
    return assemble(def, filters, rows);
  }

  /** CSV export of the same report object, audited before the bytes are returned. */
  public String exportCsv(UUID tenantId, UUID userId, String slug, Filters filters) {
    Report report = report(tenantId, userId, slug, filters);
    String csv = toCsv(report);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("reportType", report.reportType());
    details.put("filters", filterDetails(filters));
    audit.appendForTenant(
        tenantId,
        userId,
        "REPORT_EXPORTED",
        "REPORT",
        report.reportType(),
        json.writeValueAsString(details));
    return csv;
  }

  // -- validation -------------------------------------------------------------

  static ReportDef requireDef(String slug) {
    ReportDef def = ReportDefinitions.bySlug(slug);
    if (def == null) {
      throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Unknown report: " + slug);
    }
    return def;
  }

  static void validateFilters(ReportDef def, Filters filters) {
    Map<String, Object> applied = new LinkedHashMap<>();
    if (filters.from() != null) applied.put("from", filters.from());
    if (filters.to() != null) applied.put("to", filters.to());
    if (filters.vendorId() != null) applied.put("vendorId", filters.vendorId());
    if (filters.arrangementId() != null) applied.put("arrangementId", filters.arrangementId());
    if (filters.fourthPartyId() != null) applied.put("fourthPartyId", filters.fourthPartyId());
    if (filters.systemId() != null) applied.put("systemId", filters.systemId());
    if (filters.status() != null) applied.put("status", filters.status());
    if (filters.severity() != null) applied.put("severity", filters.severity());
    if (filters.ownerUserId() != null) applied.put("ownerUserId", filters.ownerUserId());
    if (filters.targetType() != null) applied.put("targetType", filters.targetType());
    if (filters.eventSource() != null) applied.put("eventSource", filters.eventSource());
    for (String name : applied.keySet()) {
      if (!def.supportedFilters().contains(name)) {
        throw ApiException.validation(
            "Filter '"
                + name
                + "' is not supported by the "
                + def.slug()
                + " report and is never silently ignored; supported filters: "
                + String.join(", ", sorted(def.supportedFilters())));
      }
    }
    if (filters.from() != null && filters.to() != null) {
      if (!filters.from().isBefore(filters.to())) {
        throw ApiException.validation(
            "from must be before to; the date range is half-open [from, to) in UTC");
      }
      if (Duration.between(filters.from(), filters.to()).compareTo(MAX_DATE_RANGE) > 0) {
        throw ApiException.validation("Date range must not exceed 10 years");
      }
    }
    requireVocabulary("status", filters.status(), def.statusVocabulary());
    requireVocabulary("severity", filters.severity(), def.severityVocabulary());
    requireVocabulary("targetType", filters.targetType(), def.targetTypeVocabulary());
    requireVocabulary("eventSource", filters.eventSource(), def.eventSourceVocabulary());
  }

  private static void requireVocabulary(
      String name, @Nullable String value, Set<String> vocabulary) {
    if (value != null && !vocabulary.contains(value)) {
      throw ApiException.validation(
          name + " must be one of: " + String.join(", ", sorted(vocabulary)));
    }
  }

  private static List<String> sorted(Set<String> values) {
    List<String> list = new ArrayList<>(values);
    list.sort(Comparator.naturalOrder());
    return list;
  }

  // -- assembly -----------------------------------------------------------------

  Report assemble(ReportDef def, Filters filters, List<AggregateRow> rows) {
    Map<String, AggregateRow> summaryRows = new LinkedHashMap<>();
    Map<String, List<AggregateRow>> sections = new LinkedHashMap<>();
    for (AggregateRow row : rows) {
      if (row.section().equals("summary")) {
        summaryRows.put(row.bucketKey(), row);
      } else {
        sections.computeIfAbsent(row.section(), key -> new ArrayList<>()).add(row);
      }
    }
    List<Metric> summary = new ArrayList<>();
    for (MetricDef metricDef : def.summary()) {
      AggregateRow row = summaryRows.remove(metricDef.id());
      if (row == null) {
        throw new IllegalStateException(
            "Report " + def.slug() + " is missing summary metric " + metricDef.id());
      }
      summary.add(
          new Metric(
              metricDef.id(),
              metricDef.label(),
              row.value(),
              row.numerator(),
              row.denominator(),
              percentage(row.numerator(), row.denominator()),
              metricDef.definition(),
              metricDef.coverage()));
    }
    if (!summaryRows.isEmpty()) {
      throw new IllegalStateException(
          "Report " + def.slug() + " returned undefined summary metrics " + summaryRows.keySet());
    }
    for (MetricDef unavailable : def.unavailable()) {
      summary.add(
          new Metric(
              unavailable.id(),
              unavailable.label(),
              null,
              null,
              null,
              null,
              unavailable.definition(),
              "UNAVAILABLE"));
    }
    List<Breakdown> breakdowns = new ArrayList<>();
    for (BreakdownDef breakdownDef : def.breakdowns()) {
      List<AggregateRow> sectionRows = sections.remove(breakdownDef.id());
      List<BreakdownRow> breakdownRows = new ArrayList<>();
      if (sectionRows != null) {
        if (sectionRows.size() > MAX_SECTION_ROWS) {
          throw ApiException.validation(
              "Report section '"
                  + breakdownDef.id()
                  + "' has more than "
                  + MAX_SECTION_ROWS
                  + " groups; narrow the filters");
        }
        sectionRows.sort(
            Comparator.comparing(AggregateRow::bucketLabel).thenComparing(AggregateRow::bucketKey));
        for (AggregateRow row : sectionRows) {
          breakdownRows.add(
              new BreakdownRow(
                  row.bucketKey(),
                  row.bucketLabel(),
                  row.value(),
                  row.numerator(),
                  row.denominator(),
                  percentage(row.numerator(), row.denominator())));
        }
      }
      breakdowns.add(
          new Breakdown(
              breakdownDef.id(),
              breakdownDef.title(),
              breakdownDef.definition(),
              breakdownDef.coverage(),
              breakdownRows));
    }
    if (!sections.isEmpty()) {
      throw new IllegalStateException(
          "Report " + def.slug() + " returned undefined sections " + sections.keySet());
    }
    return new Report(
        def.slug(),
        def.title(),
        def.description(),
        Instant.now(clock),
        filters,
        summary,
        breakdowns,
        "PARTIAL",
        def.limitations(),
        ReportingData.DISCLAIMER,
        def.monitoringNotice() ? ReportingData.MONITORING_NOTICE : null);
  }

  /** Percentage only with a reliable non-zero denominator; never 100% of an empty population. */
  static @Nullable Double percentage(@Nullable Long numerator, @Nullable Long denominator) {
    if (numerator == null || denominator == null || denominator <= 0) {
      return null;
    }
    return Math.round(numerator * 1000.0 / denominator) / 10.0;
  }

  private static Map<String, String> filterDetails(Filters filters) {
    Map<String, String> details = new LinkedHashMap<>();
    if (filters.from() != null) details.put("from", filters.from().toString());
    if (filters.to() != null) details.put("to", filters.to().toString());
    if (filters.vendorId() != null) details.put("vendorId", filters.vendorId().toString());
    if (filters.arrangementId() != null) {
      details.put("arrangementId", filters.arrangementId().toString());
    }
    if (filters.fourthPartyId() != null) {
      details.put("fourthPartyId", filters.fourthPartyId().toString());
    }
    if (filters.systemId() != null) details.put("systemId", filters.systemId().toString());
    if (filters.status() != null) details.put("status", filters.status());
    if (filters.severity() != null) details.put("severity", filters.severity());
    if (filters.ownerUserId() != null) details.put("ownerUserId", filters.ownerUserId().toString());
    if (filters.targetType() != null) details.put("targetType", filters.targetType());
    if (filters.eventSource() != null) details.put("eventSource", filters.eventSource());
    return details;
  }

  // -- CSV ------------------------------------------------------------------------

  /**
   * Renders the report object as CSV: metadata rows (title, type, generated-at, disclaimer, notice,
   * applied filters, coverage), then one row per summary metric and breakdown bucket with the same
   * values, definitions and coverage as the JSON report, then limitation rows. Text fields are
   * formula-injection guarded; unavailable values render as UNAVAILABLE, distinct from an empty
   * (null) field.
   */
  static String toCsv(Report report) {
    int dataRows = report.summary().size() + report.limitations().size();
    for (Breakdown breakdown : report.breakdowns()) {
      dataRows += breakdown.rows().size();
    }
    if (dataRows > MAX_CSV_ROWS) {
      throw ApiException.validation(
          "Export would contain "
              + dataRows
              + " rows, over the "
              + MAX_CSV_ROWS
              + " row limit; narrow the filters. Exports are never silently truncated.");
    }
    StringBuilder csv = new StringBuilder();
    csv.append('\uFEFF'); // UTF-8 BOM so spreadsheet tools read the encoding correctly.
    metadata(csv, "report_title", report.title());
    metadata(csv, "report_type", report.reportType());
    metadata(csv, "generated_at", report.generatedAt().toString());
    metadata(csv, "coverage", report.coverage());
    metadata(csv, "disclaimer", report.disclaimer());
    if (report.notice() != null) {
      metadata(csv, "notice", report.notice());
    }
    for (Map.Entry<String, String> filter : filterDetails(report.filtersApplied()).entrySet()) {
      metadata(csv, "filter_" + filter.getKey(), filter.getValue());
    }
    csv.append('\n');
    csv.append(
        "section,bucket_key,bucket_label,value,numerator,denominator,percentage,definition,coverage\n");
    for (Metric metric : report.summary()) {
      csv.append(
          row(
              "summary",
              metric.id(),
              metric.label(),
              metric.value() == null ? "UNAVAILABLE" : metric.value().toString(),
              number(metric.numerator()),
              number(metric.denominator()),
              number(metric.percentage()),
              metric.definition(),
              metric.coverage()));
    }
    for (Breakdown breakdown : report.breakdowns()) {
      for (BreakdownRow breakdownRow : breakdown.rows()) {
        csv.append(
            row(
                breakdown.id(),
                breakdownRow.key(),
                breakdownRow.label(),
                Long.toString(breakdownRow.value()),
                number(breakdownRow.numerator()),
                number(breakdownRow.denominator()),
                number(breakdownRow.percentage()),
                breakdown.definition(),
                breakdown.coverage()));
      }
    }
    for (String limitation : report.limitations()) {
      csv.append(row("limitation", "", limitation, "", "", "", "", "", report.coverage()));
    }
    return csv.toString();
  }

  private static void metadata(StringBuilder csv, String key, String value) {
    csv.append(escape(key)).append(',').append(escape(value)).append('\n');
  }

  private static String row(String... fields) {
    StringBuilder line = new StringBuilder();
    for (int i = 0; i < fields.length; i++) {
      if (i > 0) {
        line.append(',');
      }
      line.append(escape(fields[i]));
    }
    return line.append('\n').toString();
  }

  private static String number(@Nullable Number value) {
    return value == null ? "" : value.toString();
  }

  /**
   * CSV escaping plus spreadsheet formula-injection guard: a text field whose first non-space
   * character is one of {@code = + - @} (or that starts with a tab/CR) is prefixed with a single
   * quote so spreadsheet tools treat it as text, never as a formula.
   */
  static String escape(String value) {
    String guarded = value;
    String stripped = value.stripLeading();
    if (!value.isEmpty()
        && (value.charAt(0) == '\t'
            || value.charAt(0) == '\r'
            || (!stripped.isEmpty() && "=+-@".indexOf(stripped.charAt(0)) >= 0))) {
      guarded = "'" + value;
    }
    if (guarded.contains(",")
        || guarded.contains("\"")
        || guarded.contains("\n")
        || guarded.contains("\r")) {
      return '"' + guarded.replace("\"", "\"\"") + '"';
    }
    return guarded;
  }
}
