package com.validexia.scenariodecisions.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.scenariodecisions.application.ScenarioDecisionData;
import com.validexia.scenariodecisions.application.ScenarioDecisionService;
import com.validexia.simulator.application.SimulationService;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Scenario decision package endpoints (migration V28, M3.18). Everything is scoped to the caller's
 * per-request tenant ({@code X-Tenant-Id}, verified by the authentication filter); cross-tenant ids
 * return the same 404 as missing ones. The actor and tenant role always come from the verified
 * request context — request bodies carry no creator, submitter, decider, tenant, status, or
 * snapshot fields, and any such extra field is ignored by the record contract.
 *
 * <p>Creation accepts only scenario definitions; the comparison is recomputed server-side and the
 * stored snapshot is built from that recomputation. Approving a package authorizes no execution.
 */
@RestController
@RequestMapping("/api/v1/scenario-decision-packages")
public class ScenarioDecisionController {

  private final ScenarioDecisionService packages;

  public ScenarioDecisionController(ScenarioDecisionService packages) {
    this.packages = packages;
  }

  /** Portfolio list with status / owner / created-date filters, bounded and paged. */
  @GetMapping
  public ScenarioDecisionData.Page listPackages(
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "ownerUserId", required = false) @Nullable UUID ownerUserId,
      @RequestParam(value = "createdFrom", required = false) @Nullable String createdFrom,
      @RequestParam(value = "createdTo", required = false) @Nullable String createdTo,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 100);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return packages.listPackages(
        requireTenant(context),
        context.userId(),
        new ScenarioDecisionData.ListQuery(
            blankToNull(status),
            ownerUserId,
            parseInstant("createdFrom", createdFrom),
            parseInstant("createdTo", createdTo),
            boundedLimit,
            boundedOffset));
  }

  /**
   * Creates a draft package from validated scenario definitions. The comparison is recomputed
   * server-side; no snapshot or outcome can be supplied by the client.
   */
  @PostMapping
  public ScenarioDecisionData.Detail createPackage(@RequestBody CreatePackageRequest request) {
    RequestContext.Context context = RequestContext.require();
    List<SimulationService.@Nullable ScenarioSelection> selections =
        request.scenarios() == null
            ? null
            : request.scenarios().stream()
                .map(
                    scenario ->
                        scenario == null
                            ? null
                            : new SimulationService.ScenarioSelection(
                                scenario.scenarioType(),
                                scenario.targetId(),
                                scenario.newMateriality()))
                .toList();
    return packages.createPackage(
        requireTenant(context),
        context.userId(),
        request.title(),
        request.description(),
        selections,
        request.ownerUserId(),
        request.reviewerUserId());
  }

  /** Package detail with evidence, decisions, and submission versions; 404 outside the tenant. */
  @GetMapping("/{packageId}")
  public ScenarioDecisionData.Detail getPackage(@PathVariable UUID packageId) {
    RequestContext.Context context = RequestContext.require();
    return packages.detail(requireTenant(context), context.userId(), packageId);
  }

  /**
   * Full-replace draft patch (optimistic concurrency via {@code expectedVersion}). No status or
   * snapshot field exists here by design.
   */
  @PatchMapping("/{packageId}")
  public ScenarioDecisionData.Detail updateDraft(
      @PathVariable UUID packageId, @RequestBody UpdateDraftRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.updateDraft(
        requireTenant(context),
        context.userId(),
        packageId,
        request.expectedVersion(),
        request.title(),
        request.description(),
        request.ownerUserId(),
        request.reviewerUserId(),
        request.proposedDisposition(),
        request.summary(),
        request.observations(),
        request.limitationsAcknowledged(),
        request.nextSteps(),
        request.rationale());
  }

  /** Links a Ready same-tenant document as evidence; draft only, never a verification claim. */
  @PostMapping("/{packageId}/evidence-links")
  public ScenarioDecisionData.Detail linkEvidence(
      @PathVariable UUID packageId, @RequestBody LinkEvidenceRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.linkEvidence(
        requireTenant(context), context.userId(), packageId, request.documentId());
  }

  /** Unlinks one evidence link; draft only. The document and link history are preserved. */
  @DeleteMapping("/{packageId}/evidence-links/{linkId}")
  public ScenarioDecisionData.Detail unlinkEvidence(
      @PathVariable UUID packageId, @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    return packages.unlinkEvidence(requireTenant(context), context.userId(), packageId, linkId);
  }

  /** Submits for independent review; submitter, timestamp, and version are server-derived. */
  @PostMapping("/{packageId}/submit")
  public ScenarioDecisionData.Detail submit(
      @PathVariable UUID packageId, @RequestBody VersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.submit(
        requireTenant(context), context.userId(), packageId, request.expectedVersion());
  }

  /** Withdraws a draft, submitted, or changes-requested package. History stays readable. */
  @PostMapping("/{packageId}/withdraw")
  public ScenarioDecisionData.Detail withdraw(
      @PathVariable UUID packageId, @RequestBody WithdrawRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.withdraw(
        requireTenant(context),
        context.userId(),
        packageId,
        request.expectedVersion(),
        request.reason());
  }

  /** Returns a changes-requested package to draft for revision and resubmission. */
  @PostMapping("/{packageId}/revise")
  public ScenarioDecisionData.Detail revise(
      @PathVariable UUID packageId, @RequestBody VersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.revise(
        requireTenant(context), context.userId(), packageId, request.expectedVersion());
  }

  /** This package's decision history, oldest first (stable order). */
  @GetMapping("/{packageId}/decisions")
  public List<ScenarioDecisionData.Decision> packageDecisions(@PathVariable UUID packageId) {
    RequestContext.Context context = RequestContext.require();
    return packages.detail(requireTenant(context), context.userId(), packageId).decisions();
  }

  /**
   * Records an independent-review decision (approve preparation / reject preparation / request
   * changes). Owner/admin only, rationale required, self-decision blocked; approval authorizes no
   * execution.
   */
  @PostMapping("/{packageId}/decisions")
  public ScenarioDecisionData.Detail decide(
      @PathVariable UUID packageId, @RequestBody DecisionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return packages.decide(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        packageId,
        request.expectedVersion(),
        request.decisionType(),
        request.reason());
  }

  /** Tenant-wide read-only decision history for the Decisions workspace. */
  @GetMapping("/decisions/history")
  public List<ScenarioDecisionData.Decision> decisionHistory(
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 500);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return packages.decisionHistory(
        requireTenant(context), context.userId(), boundedLimit, boundedOffset);
  }

  /** One scenario definition, same shape as the simulator preview/compare requests. */
  public record ScenarioRequest(
      @Nullable String scenarioType, @Nullable UUID targetId, @Nullable String newMateriality) {}

  /**
   * Body for creating a package. Only scenario definitions are accepted — there is deliberately no
   * snapshot, outcome, creator, or status field.
   */
  public record CreatePackageRequest(
      String title,
      @Nullable String description,
      @Nullable List<@Nullable ScenarioRequest> scenarios,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId) {}

  /** Full-replace draft patch; no status or snapshot field exists by design. */
  public record UpdateDraftRequest(
      int expectedVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      @Nullable String proposedDisposition,
      @Nullable String summary,
      @Nullable String observations,
      boolean limitationsAcknowledged,
      @Nullable String nextSteps,
      @Nullable String rationale) {}

  public record LinkEvidenceRequest(UUID documentId) {}

  public record VersionRequest(int expectedVersion) {}

  public record WithdrawRequest(int expectedVersion, @Nullable String reason) {}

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

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation(
          "X-Tenant-Id header is required for scenario decision package endpoints");
    }
    return context.tenantId();
  }
}
