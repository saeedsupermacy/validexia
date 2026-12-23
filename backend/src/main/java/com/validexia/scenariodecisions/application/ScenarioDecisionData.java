package com.validexia.scenariodecisions.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Application-layer data for scenario decision packages (migration V28, M3.18). A package is
 * documented human preparation around one historical M3.17 comparison snapshot: the preparer's
 * rationale and proposed disposition, optional evidence links, and an independent manager review. A
 * simulation is not a finding, event, remediation, accepted risk, or fact, and approving a package
 * authorizes no execution of anything.
 */
public final class ScenarioDecisionData {

  private ScenarioDecisionData() {}

  /** Portfolio row: no snapshot body, no rationale text. */
  public record Summary(
      UUID id,
      UUID tenantId,
      String title,
      String status,
      @Nullable String proposedDisposition,
      UUID createdByUserId,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      Instant comparisonGeneratedAt,
      int scenarioCount,
      boolean comparisonComplete,
      long evidenceCount,
      int version,
      int submissionVersion,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * Full package. {@code comparisonSnapshot} is the bounded historical snapshot captured at
   * creation from a server-side recomputation; it is never recalculated or presented as live.
   */
  public record Package(
      UUID id,
      UUID tenantId,
      String title,
      @Nullable String description,
      String status,
      JsonNode comparisonSnapshot,
      Instant comparisonGeneratedAt,
      UUID createdByUserId,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      @Nullable String proposedDisposition,
      @Nullable String summary,
      @Nullable String observations,
      boolean limitationsAcknowledged,
      @Nullable String nextSteps,
      @Nullable String rationale,
      int version,
      int submissionVersion,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      @Nullable UUID withdrawnByUserId,
      @Nullable Instant withdrawnAt,
      long evidenceCount,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * One evidence link with document metadata only — no storage key, no URL, no content, and no
   * verification claim. Unlinked history is retained for provenance.
   */
  public record Evidence(
      UUID linkId,
      UUID documentId,
      String fileName,
      String fileType,
      long fileSize,
      String processingStatus,
      @Nullable UUID uploadedByUserId,
      Instant documentCreatedAt,
      UUID linkedByUserId,
      Instant linkedAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  /** One append-only independent-review decision. Approval is not execution authorization. */
  public record Decision(
      UUID id,
      UUID tenantId,
      UUID packageId,
      String packageTitle,
      String packageStatus,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion) {}

  /**
   * One frozen submission: the content and evidence set exactly as submitted. The snapshot is not
   * repeated because it is immutable on the package from creation.
   */
  public record SubmissionVersion(
      UUID id,
      UUID tenantId,
      UUID packageId,
      int submissionVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      String proposedDisposition,
      String summary,
      String observations,
      boolean limitationsAcknowledged,
      String nextSteps,
      String rationale,
      JsonNode evidenceRefs,
      UUID submittedByUserId,
      Instant submittedAt) {}

  /** Package detail: package, evidence links, decision history, and submission versions. */
  public record Detail(
      Package decisionPackage,
      List<Evidence> evidence,
      List<Decision> decisions,
      List<SubmissionVersion> versions) {}

  /** Portfolio filters; every field optional. Dates bound {@code createdAt}. */
  public record ListQuery(
      @Nullable String status,
      @Nullable UUID ownerUserId,
      @Nullable Instant createdFrom,
      @Nullable Instant createdTo,
      int limit,
      int offset) {}

  /** One bounded portfolio page with the filtered total. */
  public record Page(List<Summary> items, long total, int limit, int offset) {}
}
