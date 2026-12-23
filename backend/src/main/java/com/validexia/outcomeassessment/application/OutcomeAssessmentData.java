package com.validexia.outcomeassessment.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Application-layer data for outcome evidence capture and independent effectiveness review
 * (migration V30, M3.21). An assessor records a structured human observation over an explicit scope
 * of one approved package version and its execution plan, proposes an effectiveness conclusion, and
 * an independent manager reviews the exact submitted version. Execution outcome, operational
 * outcome, documented change, reviewed assessment, and causal attribution are kept strictly
 * separate: {@code causalAttribution} is always {@code NOT_ESTABLISHED} in M3.21, there are no
 * scores, percentages, or probabilities anywhere in this shape, and an approved conclusion is a
 * human conclusion — it changes no operational record.
 *
 * <p>The structured {@code content} shape (validated server-side, bounded, unknown keys refused):
 * {@code observedClassification} + {@code observedExplanation}; {@code baseline} and {@code
 * current} each {@code {available, description, sourceType, sourceId, sourceLabel, observedDate}}
 * with unavailability explicit and no invented dates; {@code comparisonSupported}; {@code
 * evidenceNotes} {@code [{documentId, source, why}]} naming existing M3.12 documents; {@code
 * limitations} from the controlled vocabulary plus a bounded {@code limitationNote}; {@code
 * conclusion} + {@code conclusionExplanation} + {@code remainingGap}. The conclusion is proposed
 * until an independent reviewer decides it.
 */
public final class OutcomeAssessmentData {

  private OutcomeAssessmentData() {}

  /** One outcome assessment with its proposed conclusion and latest decision, if any. */
  public record Assessment(
      UUID id,
      UUID tenantId,
      UUID packageId,
      String packageTitle,
      String packageStatus,
      int approvedSubmissionVersion,
      UUID approvalDecisionId,
      UUID executionPlanId,
      String scopeType,
      JsonNode scopeRefs,
      String status,
      UUID assessorUserId,
      @Nullable UUID supersedesAssessmentId,
      JsonNode content,
      @Nullable String observedClassification,
      @Nullable String conclusion,
      String causalAttribution,
      int submissionVersion,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      @Nullable UUID withdrawnByUserId,
      @Nullable Instant withdrawnAt,
      long evidenceCount,
      @Nullable String latestDecisionType,
      @Nullable UUID latestDecidedByUserId,
      @Nullable Instant latestDecidedAt,
      @Nullable String latestDecisionReason,
      int version,
      Instant createdAt,
      Instant updatedAt) {}

  /** One frozen submitted version: exact scope, content, and evidence set as submitted. */
  public record AssessmentVersion(
      UUID id,
      UUID assessmentId,
      int submissionVersion,
      String scopeType,
      JsonNode scopeRefs,
      JsonNode content,
      String observedClassification,
      String conclusion,
      String causalAttribution,
      JsonNode evidenceRefs,
      UUID submittedByUserId,
      Instant submittedAt) {}

  /** One append-only independent-review decision on an exact submitted version. */
  public record Decision(
      UUID id,
      UUID assessmentId,
      int submissionVersion,
      String decisionType,
      @Nullable String reason,
      UUID decidedByUserId,
      Instant decidedAt) {}

  /**
   * One active M3.12 evidence link with document metadata. A link is supporting material, never
   * proof an outcome occurred; metadata only — no copies, no storage keys, no content.
   */
  public record Evidence(
      UUID linkId,
      UUID documentId,
      String fileName,
      String fileType,
      long fileSize,
      @Nullable String sha256,
      String processingStatus,
      boolean available,
      UUID linkedByUserId,
      Instant linkedAt) {}

  /**
   * Assessment detail: the assessment, every submitted version, every decision, active evidence.
   */
  public record Detail(
      Assessment assessment,
      List<AssessmentVersion> versions,
      List<Decision> decisions,
      List<Evidence> evidence) {}

  /** List filters; every field optional. */
  public record ListQuery(
      @Nullable UUID packageId,
      @Nullable UUID executionPlanId,
      @Nullable String status,
      int limit,
      int offset) {}

  /** One bounded page with the filtered total. */
  public record Page(List<Assessment> items, long total, int limit, int offset) {}

  /** One bounded page of tenant-wide decision history. */
  public record DecisionPage(List<Decision> items, long total, int limit, int offset) {}
}
