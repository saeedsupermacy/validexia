package com.validexia.outcomeassessment.api;

import com.validexia.outcomeassessment.application.OutcomeAssessmentData;
import com.validexia.outcomeassessment.application.OutcomeAssessmentService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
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
 * Outcome evidence capture and independent effectiveness review endpoints (migration V30, M3.21).
 * Everything is scoped to the caller's per-request tenant ({@code X-Tenant-Id}, verified by the
 * authentication filter); cross-tenant ids return the same 404 as missing ones. The actor and
 * tenant role always come from the verified request context — request bodies carry no assessor,
 * submitter, reviewer, tenant, status, or causal-attribution fields, and there is no generic status
 * patch: every lifecycle transition is its own explicit operation.
 *
 * <p>An assessment records a human observation and a proposed effectiveness conclusion over an
 * explicit scope; approval records the independent reviewer's conclusion and changes no operational
 * record. Causal attribution is always NOT_ESTABLISHED. Evidence documents are selected from
 * existing M3.12 documents and linked through the documents endpoints (target type {@code
 * OUTCOME_ASSESSMENT}, draft only) — there is no upload here.
 *
 * <p>M3.23 follow-up reassessment: {@code POST /{id}/follow-ups} explicitly starts a new draft
 * linked to that assessment's exact decided submission version (trigger + reason + identified
 * sources; parent context inherited, evidence never auto-copied, parent never rewritten). {@code
 * GET /{id}/follow-up-eligibility} explains whether a follow-up may start and why; {@code GET
 * /{id}/lineage} reads the whole parent/child tree with latest-submitted kept distinct from
 * latest-approved. The follow-up then uses the same draft/submit/decision endpoints above.
 */
@RestController
@RequestMapping("/api/v1/outcome-assessments")
public class OutcomeAssessmentController {

  private final OutcomeAssessmentService assessments;

  public OutcomeAssessmentController(OutcomeAssessmentService assessments) {
    this.assessments = assessments;
  }

  /** Bounded portfolio list; package / plan / status filters (status SUBMITTED is the queue). */
  @GetMapping
  public OutcomeAssessmentData.Page list(
      @RequestParam(value = "packageId", required = false) @Nullable UUID packageId,
      @RequestParam(value = "executionPlanId", required = false) @Nullable UUID executionPlanId,
      @RequestParam(value = "status", required = false) @Nullable String status,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 100);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return assessments.list(
        requireTenant(context),
        context.userId(),
        new OutcomeAssessmentData.ListQuery(
            packageId, executionPlanId, blankToNull(status), boundedLimit, boundedOffset));
  }

  /** Tenant-wide append-only decision history (Decisions workspace). */
  @GetMapping("/decisions")
  public OutcomeAssessmentData.DecisionPage decisionHistory(
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return assessments.decisionHistory(
        requireTenant(context), context.userId(), boundedLimit, boundedOffset);
  }

  /** Creates a draft assessment; eligibility and explicit scope are validated server-side. */
  @PostMapping
  public OutcomeAssessmentData.Detail create(@RequestBody CreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.create(
        requireTenant(context),
        context.userId(),
        request.packageId(),
        request.executionPlanId(),
        request.scopeType(),
        request.scopeRefs(),
        request.content(),
        request.supersedesAssessmentId());
  }

  /**
   * Detail with every submitted version, decision, and active evidence link; 404 outside tenant.
   */
  @GetMapping("/{assessmentId}")
  public OutcomeAssessmentData.Detail detail(@PathVariable UUID assessmentId) {
    RequestContext.Context context = RequestContext.require();
    return assessments.detail(requireTenant(context), context.userId(), assessmentId);
  }

  /** Updates a draft (assessor only). Submitted content is immutable; revise for a new version. */
  @PatchMapping("/{assessmentId}")
  public OutcomeAssessmentData.Detail updateDraft(
      @PathVariable UUID assessmentId, @RequestBody UpdateDraftRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.updateDraft(
        requireTenant(context),
        context.userId(),
        assessmentId,
        request.expectedVersion(),
        request.scopeType(),
        request.scopeRefs(),
        request.content());
  }

  /** Submits the draft, freezing the exact version for independent review. */
  @PostMapping("/{assessmentId}/submit")
  public OutcomeAssessmentData.Detail submit(
      @PathVariable UUID assessmentId, @RequestBody ExpectedVersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.submit(
        requireTenant(context), context.userId(), assessmentId, request.expectedVersion());
  }

  /** Revises a changes-requested or stale submitted assessment back to draft. */
  @PostMapping("/{assessmentId}/revise")
  public OutcomeAssessmentData.Detail revise(
      @PathVariable UUID assessmentId, @RequestBody ExpectedVersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.revise(
        requireTenant(context), context.userId(), assessmentId, request.expectedVersion());
  }

  /** Withdraws a draft, submitted, or changes-requested assessment (assessor only). */
  @PostMapping("/{assessmentId}/withdraw")
  public OutcomeAssessmentData.Detail withdraw(
      @PathVariable UUID assessmentId, @RequestBody ExpectedVersionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.withdraw(
        requireTenant(context), context.userId(), assessmentId, request.expectedVersion());
  }

  /**
   * Records the independent review decision on the exact submitted version: manager only, never the
   * submitter, reason required for rejection/changes, stale sources refused.
   */
  @PostMapping("/{assessmentId}/decisions")
  public OutcomeAssessmentData.Detail decide(
      @PathVariable UUID assessmentId, @RequestBody DecisionRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.decide(
        requireTenant(context),
        context.userId(),
        context.tenantRole(),
        assessmentId,
        request.submissionVersion(),
        request.decisionType(),
        request.reason());
  }

  /** Whether a follow-up may start from this assessment, with specific explanations. */
  @GetMapping("/{assessmentId}/follow-up-eligibility")
  public OutcomeAssessmentData.FollowUpEligibility followUpEligibility(
      @PathVariable UUID assessmentId) {
    RequestContext.Context context = RequestContext.require();
    return assessments.followUpEligibility(requireTenant(context), context.userId(), assessmentId);
  }

  /**
   * Starts a follow-up draft revisiting this assessment's exact decided version. Explicit
   * initiation only — nothing is created automatically and the parent is never rewritten.
   */
  @PostMapping("/{assessmentId}/follow-ups")
  public OutcomeAssessmentData.Detail createFollowUp(
      @PathVariable UUID assessmentId, @RequestBody CreateFollowUpRequest request) {
    RequestContext.Context context = RequestContext.require();
    return assessments.createFollowUp(
        requireTenant(context),
        context.userId(),
        assessmentId,
        request.followUpTrigger(),
        request.followUpReason(),
        request.followUpSourceRefs(),
        request.content());
  }

  /** The parent/child lineage tree containing this assessment; read-only, bounded. */
  @GetMapping("/{assessmentId}/lineage")
  public OutcomeAssessmentData.LineagePage lineage(
      @PathVariable UUID assessmentId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 200);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return assessments.lineage(
        requireTenant(context), context.userId(), assessmentId, boundedLimit, boundedOffset);
  }

  /** Body for creating a draft: explicit package, plan, and scope; no actor/status fields exist. */
  public record CreateRequest(
      UUID packageId,
      UUID executionPlanId,
      String scopeType,
      JsonNode scopeRefs,
      @Nullable JsonNode content,
      @Nullable UUID supersedesAssessmentId) {}

  /**
   * Body for starting a follow-up: controlled trigger, bounded reason, identified source records,
   * and optional draft content (including the structured comparison). No parent-context fields
   * exist — package, plan, and scope are inherited from the parent server-side.
   */
  public record CreateFollowUpRequest(
      String followUpTrigger,
      String followUpReason,
      @Nullable JsonNode followUpSourceRefs,
      @Nullable JsonNode content) {}

  public record UpdateDraftRequest(
      int expectedVersion, String scopeType, JsonNode scopeRefs, @Nullable JsonNode content) {}

  public record ExpectedVersionRequest(int expectedVersion) {}

  public record DecisionRequest(
      int submissionVersion, String decisionType, @Nullable String reason) {}

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation(
          "X-Tenant-Id header is required for outcome assessment endpoints");
    }
    return context.tenantId();
  }
}
