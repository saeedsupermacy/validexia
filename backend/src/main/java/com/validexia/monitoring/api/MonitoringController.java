package com.validexia.monitoring.api;

import com.validexia.monitoring.application.MonitoringData;
import com.validexia.monitoring.application.MonitoringService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Monitoring record endpoints (migration V26, M3.14). Everything is scoped to the caller's
 * per-request tenant ({@code X-Tenant-Id}, verified by the authentication filter); cross-tenant ids
 * return the same 404 as missing ones. Monitoring records track review ownership and cadence;
 * external continuous monitoring is not enabled.
 *
 * <p>Evidence attaches through the documents API with target type {@code MONITORING_RECORD} (M3.12
 * links); there is no second upload or storage path here.
 */
@RestController
@RequestMapping("/api/v1/monitoring")
public class MonitoringController {

  private final MonitoringService monitoring;

  public MonitoringController(MonitoringService monitoring) {
    this.monitoring = monitoring;
  }

  /** Portfolio list with target-type / owner / status / overdue filters, bounded pagination. */
  @GetMapping
  public List<MonitoringData.Record> listRecords(
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "ownerUserId", required = false) @Nullable UUID ownerUserId,
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "overdue", required = false) @Nullable Boolean overdue,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.listRecords(
        requireTenant(context),
        context.userId(),
        new MonitoringData.RecordListQuery(
            blankToNull(targetType),
            ownerUserId,
            blankToNull(status),
            overdue,
            boundedLimit(limit),
            boundedOffset(offset)));
  }

  /** Creates a record for one typed target; one ACTIVE record per target is DB-enforced. */
  @PostMapping
  public MonitoringData.Record createRecord(@RequestBody CreateRecordRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.createRecord(
        requireTenant(context),
        context.userId(),
        request.targetType(),
        request.targetId(),
        request.ownerUserId(),
        request.cadence(),
        request.notes());
  }

  /** Record detail with review history and related risk events; 404 outside the tenant. */
  @GetMapping("/{monitoringId}")
  public MonitoringData.RecordDetail getRecord(@PathVariable UUID monitoringId) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.recordDetail(requireTenant(context), context.userId(), monitoringId);
  }

  /**
   * Full-replace patch of owner/cadence/notes (optimistic concurrency via {@code expectedVersion}).
   * Owner reassignment and cadence changes require {@code reason}.
   */
  @PatchMapping("/{monitoringId}")
  public MonitoringData.Record updateRecord(
      @PathVariable UUID monitoringId, @RequestBody UpdateRecordRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.updateRecord(
        requireTenant(context),
        context.userId(),
        monitoringId,
        request.expectedVersion(),
        request.ownerUserId(),
        request.cadence(),
        request.notes(),
        request.reason());
  }

  /** Completes a review; last/next review update atomically, issue outcomes raise a risk event. */
  @PostMapping("/{monitoringId}/reviews")
  public MonitoringData.RecordDetail createReview(
      @PathVariable UUID monitoringId, @RequestBody CreateReviewRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.createReview(
        requireTenant(context), context.userId(), monitoringId, request.outcome(), request.notes());
  }

  @PostMapping("/{monitoringId}/pause")
  public MonitoringData.Record pauseRecord(
      @PathVariable UUID monitoringId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.pauseRecord(
        requireTenant(context),
        context.userId(),
        monitoringId,
        request.expectedVersion(),
        request.reason());
  }

  /** Resumes a paused record with a reason; next review recomputed from the resume date. */
  @PostMapping("/{monitoringId}/resume")
  public MonitoringData.Record resumeRecord(
      @PathVariable UUID monitoringId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.resumeRecord(
        requireTenant(context),
        context.userId(),
        monitoringId,
        request.expectedVersion(),
        request.reason());
  }

  @PostMapping("/{monitoringId}/close")
  public MonitoringData.Record closeRecord(
      @PathVariable UUID monitoringId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.closeRecord(
        requireTenant(context),
        context.userId(),
        monitoringId,
        request.expectedVersion(),
        request.reason());
  }

  public record CreateRecordRequest(
      String targetType, UUID targetId, UUID ownerUserId, String cadence, @Nullable String notes) {}

  public record UpdateRecordRequest(
      int expectedVersion,
      UUID ownerUserId,
      String cadence,
      @Nullable String notes,
      @Nullable String reason) {}

  public record CreateReviewRequest(String outcome, @Nullable String notes) {}

  public record ReasonRequest(int expectedVersion, String reason) {}

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static int boundedLimit(@Nullable Integer limit) {
    return limit == null ? 100 : Math.min(Math.max(limit, 1), 500);
  }

  private static int boundedOffset(@Nullable Integer offset) {
    return offset == null ? 0 : Math.max(offset, 0);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for monitoring endpoints");
    }
    return context.tenantId();
  }
}
