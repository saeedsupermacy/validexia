package com.validexia.outcomesreview.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Application-layer data for the execution outcomes and effectiveness review (M3.20). The review is
 * a read-only, derived reconciliation over one scenario decision package, its execution plan(s),
 * and the domain records those instructions explicitly target or produced. Four things are kept
 * strictly separate and never interchanged: the execution outcome (what the instruction did), the
 * operational outcome (the actual current domain states), effectiveness evidence (whether an
 * explicit record documents a before/after change), and causal attribution (whether the change is
 * established as caused by the decision). A completed action is not a resolved finding, a closed
 * review is not decreased risk, and attached evidence is not proof an outcome occurred. There are
 * deliberately no scores, percentages, probabilities, ROI figures, confidence values, or predictive
 * rankings anywhere in this shape.
 */
public final class OutcomesReviewData {

  private OutcomesReviewData() {}

  /**
   * One row of the review Capability Matrix: an area, the existing source it reads, what that
   * source can establish, and its limitations. {@code status} is SUPPORTED, PARTIAL, or
   * UNSUPPORTED; unsupported areas are shown for honesty and are never manufactured.
   */
  public record Capability(
      String area, String source, String status, String establishable, String limitations) {}

  /** One scenario named by the package's historical comparison snapshot (reference only). */
  public record ComparisonScenario(
      @Nullable String scenarioId,
      @Nullable String scenarioType,
      @Nullable UUID targetId,
      @Nullable String targetName,
      @Nullable String status) {}

  /** Reference to the historical comparison the package was prepared around. Never recalculated. */
  public record ComparisonRef(
      @Nullable UUID comparisonId,
      Instant generatedAt,
      boolean historical,
      List<ComparisonScenario> scenarios) {}

  /** One frozen submission version of the package, as submitted. */
  public record SubmissionRef(
      UUID id,
      int submissionVersion,
      String title,
      String proposedDisposition,
      String summary,
      String rationale,
      List<String> evidenceFileNames,
      UUID submittedByUserId,
      Instant submittedAt,
      boolean approvedVersion) {}

  /** One append-only package review decision. Approval approves preparation only. */
  public record PackageDecisionRef(
      UUID id,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion) {}

  /**
   * Decision context: the package, the exact approved submission version (identifiable even if
   * newer versions exist), the approval actor/time/rationale, and every submission version and
   * decision. {@code eligibility} is ELIGIBLE when an approval decision exists, otherwise
   * NOT_APPROVED — a non-approved package can have no execution plan, and the review says so
   * instead of inventing outcomes.
   */
  public record DecisionContext(
      UUID packageId,
      String title,
      @Nullable String description,
      String packageStatus,
      String eligibility,
      @Nullable String proposedDisposition,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      ComparisonRef comparison,
      @Nullable Integer approvedSubmissionVersion,
      @Nullable UUID approvalDecisionId,
      @Nullable UUID approvedByUserId,
      @Nullable Instant approvedAt,
      @Nullable String approvalReason,
      @Nullable SubmissionRef approvedVersion,
      List<SubmissionRef> versions,
      List<PackageDecisionRef> decisions,
      Instant packageCreatedAt,
      Instant packageUpdatedAt) {}

  /** One execution plan bound to the package, with instruction counts by actual state. */
  public record PlanSummary(
      UUID id,
      String status,
      int approvedSubmissionVersion,
      UUID approvalDecisionId,
      UUID createdByUserId,
      @Nullable UUID cancelledByUserId,
      @Nullable Instant cancelledAt,
      @Nullable String cancelReason,
      long instructionTotal,
      long instructionProposed,
      long instructionAuthorized,
      long instructionSucceeded,
      long instructionFailed,
      long instructionBlocked,
      long instructionCancelled,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * Execution summary across the package's plan(s). Counts are by reconciled classification;
   * authorized is never counted as successful.
   */
  public record ExecutionSummary(
      int planCount,
      boolean plansIncomplete,
      List<PlanSummary> plans,
      long instructionTotal,
      long succeeded,
      long failed,
      long blocked,
      long cancelled,
      long authorizedNotExecuted,
      long executing,
      long unknown,
      boolean instructionsIncomplete) {}

  /**
   * One instruction reconciled against its actual recorded state. {@code classification} is one of
   * SUCCEEDED / FAILED / BLOCKED / CANCELLED / AUTHORIZED_NOT_EXECUTED / EXECUTING / UNKNOWN,
   * mapped from {@code actualStatus}; a merely proposed instruction is UNKNOWN (not authorized, not
   * executed) with the reason in {@code classificationNote}. Parameters are redacted to the
   * allowlisted summary fields; free-text bodies and unknown keys are withheld and named in {@code
   * redactedParameterKeys}. No secrets or payloads are ever carried.
   */
  public record InstructionReview(
      UUID id,
      UUID planId,
      String actionType,
      String targetType,
      UUID targetId,
      Map<String, String> parameterSummary,
      List<String> redactedParameterKeys,
      String actualStatus,
      String classification,
      String classificationNote,
      UUID createdByUserId,
      Instant createdAt,
      @Nullable UUID authorizedByUserId,
      @Nullable Instant authorizedAt,
      @Nullable UUID executedByUserId,
      @Nullable Instant executedAt,
      int attemptCount,
      @Nullable String failureCode,
      @Nullable String failureDescription,
      @Nullable String resultType,
      @Nullable UUID resultId,
      Map<String, String> resultSummary,
      boolean resultVerifiable,
      @Nullable UUID cancelledByUserId,
      @Nullable Instant cancelledAt,
      @Nullable String cancelReason,
      List<HistoryRef> history) {}

  /** One append-only execution history event, details redacted to safe provenance keys. */
  public record HistoryRef(
      UUID id,
      UUID planId,
      @Nullable UUID instructionId,
      String eventType,
      UUID actorUserId,
      Map<String, String> details,
      Instant createdAt) {}

  /** One remediation action in its actual state. Completion never auto-closes anything. */
  public record RemediationActionRef(
      UUID id,
      String title,
      @Nullable String description,
      String status,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate dueDate,
      boolean overdue,
      UUID createdByUserId,
      Instant createdAt,
      Instant updatedAt,
      boolean createdByInstruction) {}

  /** One append-only remediation decision (closure / risk acceptance / rejection / reopen). */
  public record RemediationDecisionRef(
      UUID id,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion,
      @Nullable UUID previousDecisionId) {}

  /**
   * Remediation follow-through for one explicitly linked plan. Plan created, action created, action
   * completed, finding closed, and risk accepted are separate facts, each reported from its own
   * record: {@code closedByDecision} and {@code riskAcceptedByDecision} require the matching
   * append-only decision and terminal plan state, and the finding's own status is reported verbatim
   * (findings have no closed state in this platform; closure lives in the remediation decision).
   * {@code linkage} names the explicit instruction target/result references that linked this plan;
   * nothing is matched by text.
   */
  public record RemediationReview(
      UUID planId,
      String linkage,
      List<UUID> linkedInstructionIds,
      UUID findingId,
      String findingTitle,
      String findingStatus,
      String severity,
      UUID assessmentId,
      UUID vendorId,
      String title,
      @Nullable String description,
      String status,
      UUID ownerUserId,
      @Nullable LocalDate dueDate,
      boolean overdue,
      UUID createdByUserId,
      Instant createdAt,
      Instant updatedAt,
      int cycle,
      boolean planCreatedByInstruction,
      long actionTotal,
      long actionCompleted,
      long actionBlocked,
      List<RemediationActionRef> actions,
      List<RemediationDecisionRef> decisions,
      boolean closedByDecision,
      boolean riskAcceptedByDecision,
      long evidenceCount) {}

  /** One append-only monitoring review. Reviews are manual records, never external verification. */
  public record MonitoringReviewRef(
      UUID id,
      String outcome,
      @Nullable String notes,
      UUID reviewedByUserId,
      Instant reviewedAt,
      boolean recordedByInstruction) {}

  /** One append-only risk-event decision. */
  public record RiskEventDecisionRef(
      UUID id,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion,
      String previousStatus,
      @Nullable UUID previousDecisionId) {}

  /**
   * One risk event explicitly linked to the reviewed records (monitoring_id, remediation_plan_id,
   * or finding_id foreign keys only). {@code sourceType} distinguishes INTERNAL_DOMAIN_EVENT
   * (generated inside Validexia from an allowlisted change) from MANUAL_OBSERVATION (user-reported,
   * labelled as such). Neither is external monitoring.
   */
  public record RiskEventReview(
      UUID id,
      String linkage,
      String title,
      @Nullable String description,
      String eventType,
      String severity,
      String status,
      boolean unresolved,
      String sourceType,
      @Nullable String sourceAction,
      String targetType,
      UUID targetId,
      @Nullable String targetLabel,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId,
      @Nullable UUID remediationPlanId,
      @Nullable UUID ownerUserId,
      @Nullable UUID reporterUserId,
      Instant detectedAt,
      @Nullable Instant observedAt,
      long evidenceCount,
      List<RiskEventDecisionRef> decisions,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * Monitoring follow-through for one explicitly linked record, in its actual state. Monitoring in
   * this platform is manual/internal record-keeping: {@code monitoringKind} is always
   * MANUAL_INTERNAL and no external or continuous monitoring is claimed. Overdue is the existing
   * derived semantics (next review date passed while ACTIVE).
   */
  public record MonitoringReview(
      UUID recordId,
      String linkage,
      List<UUID> linkedInstructionIds,
      String targetType,
      UUID targetId,
      @Nullable String targetLabel,
      UUID ownerUserId,
      String status,
      String cadence,
      @Nullable LocalDate lastReviewedAt,
      LocalDate nextReviewAt,
      boolean overdue,
      String monitoringKind,
      UUID createdByUserId,
      Instant createdAt,
      Instant updatedAt,
      List<MonitoringReviewRef> reviews,
      List<RiskEventReview> linkedEvents,
      long evidenceCount) {}

  /**
   * Evidence metadata for one active document link to a reviewed record. A link records that a
   * document is evidence for a record; it is never proof that an outcome occurred. Metadata only —
   * no copies, no storage keys, no content. {@code sha256} is the recorded document checksum when
   * the read path exposes it; {@code available} reflects the document processing state.
   */
  public record EvidenceRef(
      String targetType,
      UUID targetId,
      @Nullable UUID linkId,
      UUID documentId,
      String fileName,
      String fileType,
      long fileSize,
      @Nullable String sha256,
      String processingStatus,
      boolean available,
      @Nullable UUID linkedByUserId,
      @Nullable Instant linkedAt,
      @Nullable Instant unlinkedAt,
      boolean active) {}

  /**
   * One outstanding item, always linked to its source record. Unknown and unverifiable items are
   * listed, never omitted.
   */
  public record OutstandingItem(
      String type,
      String sourceType,
      UUID sourceId,
      @Nullable UUID planId,
      @Nullable UUID instructionId,
      String description,
      @Nullable Instant since) {}

  /**
   * Effectiveness and causal attribution, stated plainly. {@code classification} is one of
   * DOCUMENTED_POSITIVE_CHANGE / NO_CHANGE / NEGATIVE_CHANGE / INSUFFICIENT_EVIDENCE /
   * NOT_ASSESSED, grounded only in explicit records; completion, closure, evidence attachment,
   * approval, and instruction success never make a decision "effective" here. {@code
   * causalAttribution} defaults to NOT_ESTABLISHED: a change after a decision is not established as
   * caused by it without explicit evidence and an independent decision, and no source record in
   * this platform establishes that today.
   */
  public record Effectiveness(
      String classification,
      String basis,
      List<String> documentedChangeEvidence,
      String causalAttribution,
      String causalBasis,
      List<String> whatChanged,
      List<String> unknown) {}

  /** Coverage of one review section: how much was read, and whether the read was bounded. */
  public record CoverageSection(
      String section, long returned, @Nullable Long total, boolean incomplete, String note) {}

  /** What the review could and could not cover, stated explicitly. */
  public record Coverage(
      List<CoverageSection> sections, List<String> unavailable, boolean complete) {}

  /**
   * One human outcome assessment (M3.21, follow-up lineage M3.23) for this package, displayed
   * separately from the derived outcomes above: the proposed conclusion is the assessor's, {@code
   * approvedConclusion} exists only after an independent reviewer approves the exact submitted
   * version, and neither rewrites any execution or operational state. A follow-up names its parent,
   * the pinned parent version, and its trigger/reason; {@code evidenceAddedCount} is the derived
   * count of evidence documents this assessment links that its parent's active set does not (null
   * when the parent is outside this bounded read — unavailable, never guessed). Causal attribution
   * is always NOT_ESTABLISHED.
   */
  public record AssessmentSummary(
      UUID id,
      UUID executionPlanId,
      int approvedSubmissionVersion,
      String scopeType,
      String status,
      int submissionVersion,
      UUID assessorUserId,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      @Nullable String observedClassification,
      @Nullable String proposedConclusion,
      @Nullable String approvedConclusion,
      @Nullable UUID reviewerUserId,
      @Nullable Instant reviewedAt,
      @Nullable String decisionType,
      long evidenceCount,
      @Nullable UUID parentAssessmentId,
      @Nullable Integer parentSubmissionVersion,
      @Nullable String followUpTrigger,
      @Nullable String followUpReason,
      @Nullable Long evidenceAddedCount,
      List<String> limitations,
      @Nullable String limitationNote,
      String causalAttribution,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * Lineage labels across this package's assessments (M3.23): latest submitted is kept strictly
   * distinct from latest approved, the previous approved conclusion stays labelled, and pending
   * (submitted, undecided) follow-ups are listed as pending — a pending follow-up never displaces
   * the latest approved conclusion, a draft is never an approved conclusion, and a follow-up's
   * existence never invalidates an earlier approval.
   */
  public record AssessmentLineage(
      @Nullable UUID latestSubmittedAssessmentId,
      @Nullable UUID latestApprovedAssessmentId,
      @Nullable UUID previousApprovedAssessmentId,
      List<UUID> pendingAssessmentIds,
      List<UUID> rejectedOrWithdrawnAssessmentIds,
      String note) {}

  /** The full read-only review for one package. */
  public record Review(
      DecisionContext decisionContext,
      ExecutionSummary executionSummary,
      List<InstructionReview> instructions,
      List<RemediationReview> remediation,
      List<MonitoringReview> monitoring,
      List<RiskEventReview> riskEvents,
      List<EvidenceRef> evidence,
      List<OutstandingItem> outstanding,
      Effectiveness effectiveness,
      List<AssessmentSummary> assessments,
      AssessmentLineage assessmentLineage,
      Coverage coverage,
      List<String> limitations,
      Instant generatedAt) {}

  /** Overview: decision context, execution summary, effectiveness, outstanding, coverage. */
  public record Overview(
      DecisionContext decisionContext,
      ExecutionSummary executionSummary,
      List<OutstandingItem> outstanding,
      Effectiveness effectiveness,
      List<AssessmentSummary> assessments,
      AssessmentLineage assessmentLineage,
      Coverage coverage,
      List<String> limitations,
      Instant generatedAt) {}

  /** One bounded page of instruction reconciliation. */
  public record InstructionPage(
      List<InstructionReview> items, long total, int limit, int offset, boolean incomplete) {}

  /** One bounded page of execution history for one plan of the package. */
  public record HistoryPage(
      UUID planId, List<HistoryRef> items, int limit, int offset, boolean incomplete) {}
}
