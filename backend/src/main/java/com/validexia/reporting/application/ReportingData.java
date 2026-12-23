package com.validexia.reporting.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Application-layer data for reporting and export (migration V27, M3.15). Reports are deterministic
 * read-only aggregates over records currently stored in Validexia: every metric carries its
 * definition, numerator/denominator where a population exists, and a coverage label (COMPLETE /
 * PARTIAL / UNAVAILABLE). Unsupported metrics are UNAVAILABLE with a null value, never
 * approximated. There is no overall risk score, no inferred relationship, and no
 * external-monitoring claim.
 */
public final class ReportingData {

  private ReportingData() {}

  /** Verbatim disclaimer shown on every report and export. */
  public static final String DISCLAIMER =
      "Reports summarize records currently stored in Validexia. Completeness depends on the data"
          + " entered and supported integrations. Reports do not independently verify external"
          + " conditions.";

  /** Verbatim M3.14 notice carried by the monitoring/risk-events report (R7). */
  public static final String MONITORING_NOTICE =
      "Monitoring records track review ownership and cadence. Risk events are generated from"
          + " supported changes within Validexia or entered by users. External continuous"
          + " monitoring is not enabled.";

  /**
   * Shared report filters. Every field is optional; each report declares which filters it supports
   * and unsupported non-null filters are rejected, never silently ignored. The date range is
   * half-open [from, to) in UTC over the timestamp named in each metric definition.
   */
  public record Filters(
      @Nullable Instant from,
      @Nullable Instant to,
      @Nullable UUID vendorId,
      @Nullable UUID arrangementId,
      @Nullable UUID fourthPartyId,
      @Nullable UUID systemId,
      @Nullable String status,
      @Nullable String severity,
      @Nullable UUID ownerUserId,
      @Nullable String targetType,
      @Nullable String eventSource) {

    public static Filters none() {
      return new Filters(null, null, null, null, null, null, null, null, null, null, null);
    }
  }

  /**
   * One summary metric. {@code value} is null exactly when coverage is UNAVAILABLE. {@code
   * percentage} is present only when a reliable non-zero denominator exists (never 100% of an empty
   * population).
   */
  public record Metric(
      String id,
      String label,
      @Nullable Long value,
      @Nullable Long numerator,
      @Nullable Long denominator,
      @Nullable Double percentage,
      String definition,
      String coverage) {}

  /**
   * One breakdown bucket. Denominator is the section population, or null where none is reliable.
   */
  public record BreakdownRow(
      String key,
      String label,
      long value,
      @Nullable Long numerator,
      @Nullable Long denominator,
      @Nullable Double percentage) {}

  /** One grouped breakdown with its own definition and coverage. */
  public record Breakdown(
      String id, String title, String definition, String coverage, List<BreakdownRow> rows) {}

  /** A complete report: summary metrics, breakdowns, coverage, limitations, disclaimer. */
  public record Report(
      String reportType,
      String title,
      String description,
      Instant generatedAt,
      Filters filtersApplied,
      List<Metric> summary,
      List<Breakdown> breakdowns,
      String coverage,
      List<String> limitations,
      String disclaimer,
      @Nullable String notice) {}

  /** One catalogue entry: what the report is and which filters it supports. */
  public record CatalogueEntry(
      String slug, String title, String description, List<String> supportedFilters) {}

  /** The report catalogue. */
  public record Catalogue(String disclaimer, List<CatalogueEntry> reports) {}

  /** Raw aggregate row from the V27 functions, before definitions are attached. */
  public record AggregateRow(
      String section,
      String bucketKey,
      String bucketLabel,
      long value,
      @Nullable Long numerator,
      @Nullable Long denominator) {}
}
