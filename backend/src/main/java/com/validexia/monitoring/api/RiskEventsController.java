package com.validexia.monitoring.api;

import com.validexia.monitoring.application.MonitoringData;
import com.validexia.monitoring.application.MonitoringService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.time.Instant;
import java.time.format.DateTimeParseException;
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
 * Risk event endpoints (migration V26, M3.14). Everything is scoped to the caller's per-request
 * tenant; cross-tenant ids return the same 404 as missing ones. System events are generated from
 * supported changes within Validexia; manual events are user-reported observations — the reporter
 * and source type are always server-derived, so no request body carries them (any such extra field
 * is ignored by the record contract). External continuous monitoring is not enabled.
 *
 * <p>Evidence attaches through the documents API with target type {@code RISK_EVENT} (M3.12 links);
 * there is no second upload or storage path here.
 */
@RestController
@RequestMapping("/api/v1/risk-events")
public class RiskEventsController {

  private final MonitoringService monitoring;

  public RiskEventsController(MonitoringService monitoring) {
    this.monitoring = monitoring;
  }

  /** Portfolio list with status/severity/type/source/target/owner filters, bounded pagination. */
  @GetMapping
  public List<MonitoringData.RiskEvent> listEvents(
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "severity", required = false) @Nullable String severity,
      @RequestParam(value = "eventType", required = false) @Nullable String eventType,
      @RequestParam(value = "sourceType", required = false) @Nullable String sourceType,
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "ownerUserId", required = false) @Nullable UUID ownerUserId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.listEvents(
        requireTenant(context),
        context.userId(),
        new MonitoringData.EventListQuery(
            blankToNull(status),
            blankToNull(severity),
            blankToNull(eventType),
            blankToNull(sourceType),
            blankToNull(targetType),
            ownerUserId,
            boundedLimit(limit),
            boundedOffset(offset)));
  }

  /** Manual entry only (EXTERNAL_OBSERVATION / OTHER); reporter is the authenticated actor. */
  @PostMapping
  public MonitoringData.RiskEvent createManualEvent(@RequestBody CreateEventRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.createManualEvent(
        requireTenant(context),
        context.userId(),
        request.title(),
        request.description(),
        request.eventType(),
        request.severity(),
        request.targetType(),
        request.targetId(),
        request.monitoringId(),
        request.findingId(),
        request.remediationPlanId(),
        parseInstant("observedAt", request.observedAt()));
  }

  /** Event detail with decision history; 404 outside the caller's tenant. */
  @GetMapping("/{riskEventId}")
  public MonitoringData.EventDetail getEvent(@PathVariable UUID riskEventId) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.eventDetail(requireTenant(context), context.userId(), riskEventId);
  }

  /**
   * Full-replace patch of title/description/severity/notes. Status is never patchable; a severity
   * change requires {@code reason}; a material change clears any pending submission.
   */
  @PatchMapping("/{riskEventId}")
  public MonitoringData.RiskEvent updateEvent(
      @PathVariable UUID riskEventId, @RequestBody UpdateEventRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.updateEvent(
        requireTenant(context),
        context.userId(),
        riskEventId,
        request.expectedVersion(),
        request.title(),
        request.description(),
        request.severity(),
        request.notes(),
        request.reason());
  }

  /** Manager assign/reassign (owner may be cleared) with a mandatory reason. */
  @PostMapping("/{riskEventId}/assign")
  public MonitoringData.RiskEvent assignEvent(
      @PathVariable UUID riskEventId, @RequestBody AssignRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.assignEvent(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        riskEventId,
        request.expectedVersion(),
        request.ownerUserId(),
        request.reason());
  }

  @PostMapping("/{riskEventId}/triage")
  public MonitoringData.RiskEvent triageEvent(
      @PathVariable UUID riskEventId, @RequestBody VersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.triageEvent(
        requireTenant(context), context.userId(), riskEventId, request.expectedVersion());
  }

  /** Submits for independent decision; submitter + version are recorded server-side. */
  @PostMapping("/{riskEventId}/submit")
  public MonitoringData.RiskEvent submitEvent(
      @PathVariable UUID riskEventId, @RequestBody VersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.submitEvent(
        requireTenant(context), context.userId(), riskEventId, request.expectedVersion());
  }

  /** This event's decision history, oldest first (read-only). */
  @GetMapping("/{riskEventId}/decisions")
  public List<MonitoringData.Decision> eventDecisions(@PathVariable UUID riskEventId) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.eventDecisions(requireTenant(context), context.userId(), riskEventId);
  }

  /**
   * Records a human decision (resolve / accept risk / false positive / reopen). Owner/admin only,
   * reason required, self-decision blocked; the decider is the authenticated actor.
   */
  @PostMapping("/{riskEventId}/decisions")
  public MonitoringData.EventDetail decideEvent(
      @PathVariable UUID riskEventId, @RequestBody DecisionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return monitoring.decideEvent(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        riskEventId,
        request.expectedVersion(),
        request.decisionType(),
        request.reason());
  }

  /**
   * Manual-entry body. No source type, reporter, or tenant field exists by design; {@code
   * observedAt} is an ISO instant or null.
   */
  public record CreateEventRequest(
      String title,
      @Nullable String description,
      String eventType,
      @Nullable String severity,
      String targetType,
      UUID targetId,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId,
      @Nullable UUID remediationPlanId,
      @Nullable String observedAt) {}

  public record UpdateEventRequest(
      int expectedVersion,
      String title,
      @Nullable String description,
      String severity,
      @Nullable String notes,
      @Nullable String reason) {}

  public record AssignRequest(int expectedVersion, @Nullable UUID ownerUserId, String reason) {}

  public record VersionRequest(int expectedVersion) {}

  /** No decider field exists by design: the decider is the authenticated actor. */
  public record DecisionRequest(int expectedVersion, String decisionType, String reason) {}

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static @Nullable Instant parseInstant(String field, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw ApiException.validation(field + " must be an ISO instant or null");
    }
  }

  private static int boundedLimit(@Nullable Integer limit) {
    return limit == null ? 100 : Math.min(Math.max(limit, 1), 500);
  }

  private static int boundedOffset(@Nullable Integer offset) {
    return offset == null ? 0 : Math.max(offset, 0);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for risk-event endpoints");
    }
    return context.tenantId();
  }
}
