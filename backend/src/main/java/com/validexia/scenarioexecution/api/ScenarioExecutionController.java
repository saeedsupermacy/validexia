package com.validexia.scenarioexecution.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.scenarioexecution.application.ScenarioExecutionData;
import com.validexia.scenarioexecution.application.ScenarioExecutionService;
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
import tools.jackson.databind.JsonNode;

/**
 * Decision execution endpoints (migration V29, M3.19). Everything is scoped to the caller's
 * per-request tenant ({@code X-Tenant-Id}, verified by the authentication filter); cross-tenant ids
 * return the same 404 as missing ones. The actor and tenant role always come from the verified
 * request context — request bodies carry no creator, authorizer, executor, tenant, or status
 * fields, and there is no arbitrary status/command endpoint: every transition is its own explicit
 * operation.
 *
 * <p>Package approval confirms independent review of the proposal. Operational execution requires
 * separate authorization: each instruction is proposed, separately authorized by a manager who did
 * not author it, and only then executed through the existing remediation / monitoring workflows.
 */
@RestController
@RequestMapping("/api/v1/scenario-execution-plans")
public class ScenarioExecutionController {

  private final ScenarioExecutionService execution;

  public ScenarioExecutionController(ScenarioExecutionService execution) {
    this.execution = execution;
  }

  /** The Execution Capability Matrix, including honest exclusions that are never executable. */
  @GetMapping("/capabilities")
  public List<ScenarioExecutionData.Capability> capabilities() {
    RequestContext.Context context = RequestContext.require();
    requireTenant(context);
    return execution.capabilities();
  }

  /** Portfolio list with package / status filters, bounded and paged. */
  @GetMapping
  public ScenarioExecutionData.Page listPlans(
      @RequestParam(value = "packageId", required = false) @Nullable UUID packageId,
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 100);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return execution.listPlans(
        requireTenant(context),
        context.userId(),
        new ScenarioExecutionData.ListQuery(
            packageId, blankToNull(status), boundedLimit, boundedOffset));
  }

  /** Creates a draft execution plan from an approved package. Executes nothing. */
  @PostMapping
  public ScenarioExecutionData.Detail createPlan(@RequestBody CreatePlanRequest request) {
    RequestContext.Context context = RequestContext.require();
    return execution.createPlan(
        requireTenant(context), context.userId(), context.tenantRole(), request.packageId());
  }

  /** Plan detail with instructions (live preconditions) and history; 404 outside the tenant. */
  @GetMapping("/{planId}")
  public ScenarioExecutionData.Detail getPlan(@PathVariable UUID planId) {
    RequestContext.Context context = RequestContext.require();
    return execution.detail(requireTenant(context), context.userId(), context.tenantRole(), planId);
  }

  /** Append-only execution history for one plan, oldest first. */
  @GetMapping("/{planId}/history")
  public List<ScenarioExecutionData.HistoryEvent> history(
      @PathVariable UUID planId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 200 : Math.min(Math.max(limit, 1), 500);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return execution.history(
        requireTenant(context), context.userId(), planId, boundedLimit, boundedOffset);
  }

  /**
   * Proposes one instruction. Only allowlisted actions with allowlisted parameters are accepted;
   * unsupported actions (risk acceptance, grant revocation, vendor status) are rejected, never
   * simulated. The idempotency key makes double-submit safe.
   */
  @PostMapping("/{planId}/instructions")
  public ScenarioExecutionData.Detail addInstruction(
      @PathVariable UUID planId, @RequestBody AddInstructionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return execution.addInstruction(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        planId,
        request.actionType(),
        request.targetId(),
        request.parameters(),
        request.idempotencyKey());
  }

  /** Updates a still-proposed instruction's parameters; frozen after authorization. */
  @PatchMapping("/{planId}/instructions/{instructionId}")
  public ScenarioExecutionData.Detail updateInstructionDraft(
      @PathVariable UUID planId,
      @PathVariable UUID instructionId,
      @RequestBody UpdateInstructionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return execution.updateInstructionDraft(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        planId,
        instructionId,
        request.parameters());
  }

  /**
   * Authorizes one instruction: manager-only, never its author. Authorization is not execution and
   * changes no domain record.
   */
  @PostMapping("/{planId}/instructions/{instructionId}/authorize")
  public ScenarioExecutionData.Detail authorize(
      @PathVariable UUID planId, @PathVariable UUID instructionId) {
    RequestContext.Context context = RequestContext.require();
    return execution.authorize(
        requireTenant(context), context.userId(), context.tenantRole(), planId, instructionId);
  }

  /**
   * Executes one authorized instruction through the existing domain workflow. The outcome
   * (succeeded / failed / blocked, with code and explanation) is returned as data; executing an
   * already-succeeded instruction returns the original result.
   */
  @PostMapping("/{planId}/instructions/{instructionId}/execute")
  public ScenarioExecutionData.Detail execute(
      @PathVariable UUID planId, @PathVariable UUID instructionId) {
    RequestContext.Context context = RequestContext.require();
    return execution.execute(
        requireTenant(context), context.userId(), context.tenantRole(), planId, instructionId);
  }

  /** Explicit retry of a failed or blocked instruction; identical claim/revalidation path. */
  @PostMapping("/{planId}/instructions/{instructionId}/retry")
  public ScenarioExecutionData.Detail retry(
      @PathVariable UUID planId, @PathVariable UUID instructionId) {
    RequestContext.Context context = RequestContext.require();
    return execution.execute(
        requireTenant(context), context.userId(), context.tenantRole(), planId, instructionId);
  }

  /** Cancels one pending instruction with a reason; succeeded instructions cannot be cancelled. */
  @PostMapping("/{planId}/instructions/{instructionId}/cancel")
  public ScenarioExecutionData.Detail cancelInstruction(
      @PathVariable UUID planId,
      @PathVariable UUID instructionId,
      @RequestBody CancelRequest request) {
    RequestContext.Context context = RequestContext.require();
    return execution.cancelInstruction(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        planId,
        instructionId,
        request.reason());
  }

  /** Cancels the plan and its pending instructions; succeeded history stands. */
  @PostMapping("/{planId}/cancel")
  public ScenarioExecutionData.Detail cancelPlan(
      @PathVariable UUID planId, @RequestBody CancelRequest request) {
    RequestContext.Context context = RequestContext.require();
    return execution.cancelPlan(
        requireTenant(context), context.userId(), context.tenantRole(), planId, request.reason());
  }

  /** Body for creating a plan: only the approved package id; no status or actor fields exist. */
  public record CreatePlanRequest(UUID packageId) {}

  /**
   * Body for proposing an instruction. Parameters are validated against the action's allowlist
   * server-side; expected-current pins are server-written and cannot be supplied.
   */
  public record AddInstructionRequest(
      String actionType, UUID targetId, @Nullable JsonNode parameters, String idempotencyKey) {}

  /** Draft parameter replacement; action, target, and idempotency key never change. */
  public record UpdateInstructionRequest(@Nullable JsonNode parameters) {}

  public record CancelRequest(String reason) {}

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation(
          "X-Tenant-Id header is required for scenario execution endpoints");
    }
    return context.tenantId();
  }
}
