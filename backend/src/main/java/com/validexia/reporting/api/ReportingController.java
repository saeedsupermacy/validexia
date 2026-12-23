package com.validexia.reporting.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.reporting.application.ReportingData;
import com.validexia.reporting.application.ReportingService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reporting endpoints (migration V27, M3.15): {@code GET /api/v1/reports} (catalogue), {@code GET
 * /api/v1/reports/{slug}} and {@code GET /api/v1/reports/{slug}/export.csv} for the eight reports
 * (overview, assessments, arrangements, fourth-parties, internal-systems, remediation,
 * monitoring-risk-events, evidence). Everything is scoped to the caller's per-request tenant
 * ({@code X-Tenant-Id}, verified by the authentication filter); any active member may read and
 * export. Filters are parsed and validated server-side: invalid values and filters a report does
 * not support are rejected with {@code {code, message}}, never silently ignored.
 */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportingController {

  private final ReportingService reporting;

  public ReportingController(ReportingService reporting) {
    this.reporting = reporting;
  }

  @GetMapping
  public ReportingData.Catalogue catalogue() {
    requireTenant(RequestContext.require());
    return reporting.catalogue();
  }

  @GetMapping("/{slug}")
  public ReportingData.Report report(
      @PathVariable String slug,
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @RequestParam(value = "vendorId", required = false) @Nullable String vendorId,
      @RequestParam(value = "arrangementId", required = false) @Nullable String arrangementId,
      @RequestParam(value = "fourthPartyId", required = false) @Nullable String fourthPartyId,
      @RequestParam(value = "systemId", required = false) @Nullable String systemId,
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "severity", required = false) @Nullable String severity,
      @RequestParam(value = "ownerUserId", required = false) @Nullable String ownerUserId,
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "eventSource", required = false) @Nullable String eventSource) {
    RequestContext.Context context = RequestContext.require();
    return reporting.report(
        requireTenant(context),
        context.userId(),
        slug,
        filters(
            from,
            to,
            vendorId,
            arrangementId,
            fourthPartyId,
            systemId,
            status,
            severity,
            ownerUserId,
            targetType,
            eventSource));
  }

  @GetMapping("/{slug}/export.csv")
  public ResponseEntity<byte[]> exportCsv(
      @PathVariable String slug,
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @RequestParam(value = "vendorId", required = false) @Nullable String vendorId,
      @RequestParam(value = "arrangementId", required = false) @Nullable String arrangementId,
      @RequestParam(value = "fourthPartyId", required = false) @Nullable String fourthPartyId,
      @RequestParam(value = "systemId", required = false) @Nullable String systemId,
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "severity", required = false) @Nullable String severity,
      @RequestParam(value = "ownerUserId", required = false) @Nullable String ownerUserId,
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "eventSource", required = false) @Nullable String eventSource) {
    RequestContext.Context context = RequestContext.require();
    String csv =
        reporting.exportCsv(
            requireTenant(context),
            context.userId(),
            slug,
            filters(
                from,
                to,
                vendorId,
                arrangementId,
                fourthPartyId,
                systemId,
                status,
                severity,
                ownerUserId,
                targetType,
                eventSource));
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
    headers.setContentDisposition(
        ContentDisposition.attachment()
            .filename("validexia-report-" + slug + ".csv", StandardCharsets.UTF_8)
            .build());
    return new ResponseEntity<>(csv.getBytes(StandardCharsets.UTF_8), headers, HttpStatus.OK);
  }

  private static ReportingData.Filters filters(
      @Nullable String from,
      @Nullable String to,
      @Nullable String vendorId,
      @Nullable String arrangementId,
      @Nullable String fourthPartyId,
      @Nullable String systemId,
      @Nullable String status,
      @Nullable String severity,
      @Nullable String ownerUserId,
      @Nullable String targetType,
      @Nullable String eventSource) {
    return new ReportingData.Filters(
        parseInstant("from", from),
        parseInstant("to", to),
        parseUuid("vendorId", vendorId),
        parseUuid("arrangementId", arrangementId),
        parseUuid("fourthPartyId", fourthPartyId),
        parseUuid("systemId", systemId),
        blankToNull(status),
        blankToNull(severity),
        parseUuid("ownerUserId", ownerUserId),
        blankToNull(targetType),
        blankToNull(eventSource));
  }

  /** ISO-8601 instant with offset (e.g. 2026-12-01T00:00:00Z); boundaries are UTC half-open. */
  private static @Nullable Instant parseInstant(String name, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value.trim()).toInstant();
    } catch (DateTimeParseException e) {
      throw ApiException.validation(
          name + " must be an ISO-8601 timestamp with offset, e.g. 2026-12-01T00:00:00Z");
    }
  }

  private static @Nullable UUID parseUuid(String name, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(value.trim());
    } catch (IllegalArgumentException e) {
      throw ApiException.validation(name + " must be a UUID");
    }
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for reporting endpoints");
    }
    if (context.tenantRole() == null) {
      throw ApiException.forbidden(
          "FORBIDDEN", "An active tenant membership is required for reporting endpoints");
    }
    return context.tenantId();
  }
}
