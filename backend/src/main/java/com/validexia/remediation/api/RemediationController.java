package com.validexia.remediation.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.remediation.application.RemediationData;
import com.validexia.remediation.application.RemediationService;
import java.time.LocalDate;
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
 * Remediation and human-decision endpoints (migration V25, M3.13). Everything is scoped to the
 * caller's per-request tenant ({@code X-Tenant-Id}, verified by the authentication filter);
 * cross-tenant ids return the same 404 as missing ones. The actor and tenant role always come from
 * the verified request context — request bodies carry no decider, submitter, or tenant fields, and
 * any such extra field is ignored by the record contract.
 *
 * <p>Evidence attaches through the documents API with target type {@code REMEDIATION_PLAN} (M3.12
 * links); there is no second upload or storage path here.
 */
@RestController
@RequestMapping("/api/v1/remediation")
public class RemediationController {

  private final RemediationService remediation;

  public RemediationController(RemediationService remediation) {
    this.remediation = remediation;
  }

  /** Portfolio list with status / owner / severity / due / overdue filters. */
  @GetMapping("/plans")
  public List<RemediationData.Plan> listPlans(
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "ownerUserId", required = false) @Nullable UUID ownerUserId,
      @RequestParam(value = "severity", required = false) @Nullable String severity,
      @RequestParam(value = "dueBefore", required = false) @Nullable String dueBefore,
      @RequestParam(value = "overdue", required = false) @Nullable Boolean overdue) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return remediation.listPlans(
        tenantId,
        context.userId(),
        new RemediationData.ListQuery(
            blankToNull(status),
            ownerUserId,
            blankToNull(severity),
            parseDate("dueBefore", dueBefore),
            overdue));
  }

  /** Approved findings that may receive a plan (pending/rejected findings never appear). */
  @GetMapping("/eligible-findings")
  public List<RemediationData.EligibleFinding> eligibleFindings() {
    RequestContext.Context context = RequestContext.require();
    return remediation.eligibleFindings(requireTenant(context), context.userId());
  }

  /** Creates a plan for an approved finding; one active plan per finding is DB-enforced. */
  @PostMapping("/plans")
  public RemediationData.Plan createPlan(@RequestBody CreatePlanRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.createPlan(
        requireTenant(context),
        context.userId(),
        request.findingId(),
        request.title(),
        request.description(),
        request.ownerUserId(),
        parseDate("dueDate", request.dueDate()));
  }

  /** Plan detail with actions and decision history; 404 outside the caller's tenant. */
  @GetMapping("/plans/{planId}")
  public RemediationData.Detail getPlan(@PathVariable UUID planId) {
    RequestContext.Context context = RequestContext.require();
    return remediation.detail(requireTenant(context), context.userId(), planId);
  }

  /**
   * Full-replace patch of editable plan fields (optimistic concurrency via {@code
   * expectedVersion}). Owner/due-date changes require {@code reason}.
   */
  @PatchMapping("/plans/{planId}")
  public RemediationData.Plan updatePlan(
      @PathVariable UUID planId, @RequestBody UpdatePlanRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.updatePlan(
        requireTenant(context),
        context.userId(),
        planId,
        request.expectedVersion(),
        request.title(),
        request.description(),
        request.ownerUserId(),
        parseDate("dueDate", request.dueDate()),
        request.status(),
        request.reason());
  }

  @PostMapping("/plans/{planId}/actions")
  public RemediationData.Action createAction(
      @PathVariable UUID planId, @RequestBody CreateActionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.createAction(
        requireTenant(context),
        context.userId(),
        planId,
        request.title(),
        request.description(),
        request.ownerUserId(),
        parseDate("dueDate", request.dueDate()));
  }

  @PatchMapping("/plans/{planId}/actions/{actionId}")
  public RemediationData.Action updateAction(
      @PathVariable UUID planId,
      @PathVariable UUID actionId,
      @RequestBody UpdateActionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.updateAction(
        requireTenant(context),
        context.userId(),
        planId,
        actionId,
        request.expectedVersion(),
        request.title(),
        request.description(),
        request.ownerUserId(),
        parseDate("dueDate", request.dueDate()),
        request.status(),
        request.reason());
  }

  /** Submits the plan for independent review; submitter + version are recorded server-side. */
  @PostMapping("/plans/{planId}/submit")
  public RemediationData.Plan submit(
      @PathVariable UUID planId, @RequestBody SubmitRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.submit(
        requireTenant(context), context.userId(), planId, request.expectedVersion());
  }

  /** This plan's decision history, oldest first (stable order). */
  @GetMapping("/plans/{planId}/decisions")
  public List<RemediationData.Decision> planDecisions(@PathVariable UUID planId) {
    RequestContext.Context context = RequestContext.require();
    return remediation.detail(requireTenant(context), context.userId(), planId).decisions();
  }

  /**
   * Records a human decision (close / accept risk / reject submission / reopen). Owner/admin only,
   * reason required, self-decision blocked; the decider is the authenticated actor.
   */
  @PostMapping("/plans/{planId}/decisions")
  public RemediationData.Detail decide(
      @PathVariable UUID planId, @RequestBody DecisionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return remediation.decide(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        planId,
        request.expectedVersion(),
        request.decisionType(),
        request.reason());
  }

  /** Tenant-wide read-only decision history for the Decisions workspace. */
  @GetMapping("/decisions")
  public List<RemediationData.Decision> decisionHistory(
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 500);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return remediation.decisionHistory(
        requireTenant(context), context.userId(), boundedLimit, boundedOffset);
  }

  /** Body for creating a plan. {@code dueDate} is an ISO date or null (not scheduled). */
  public record CreatePlanRequest(
      UUID findingId,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable String dueDate) {}

  /** Full-replace plan patch; {@code reason} is required for owner/due-date changes. */
  public record UpdatePlanRequest(
      int expectedVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable String dueDate,
      String status,
      @Nullable String reason) {}

  public record CreateActionRequest(
      String title,
      @Nullable String description,
      @Nullable UUID ownerUserId,
      @Nullable String dueDate) {}

  public record UpdateActionRequest(
      int expectedVersion,
      String title,
      @Nullable String description,
      @Nullable UUID ownerUserId,
      @Nullable String dueDate,
      String status,
      @Nullable String reason) {}

  public record SubmitRequest(int expectedVersion) {}

  /** No decider field exists by design: the decider is the authenticated actor. */
  public record DecisionRequest(int expectedVersion, String decisionType, String reason) {}

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static @Nullable LocalDate parseDate(String field, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw ApiException.validation(field + " must be an ISO date (yyyy-mm-dd) or null");
    }
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for remediation endpoints");
    }
    return context.tenantId();
  }
}
