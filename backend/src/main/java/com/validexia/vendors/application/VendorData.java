package com.validexia.vendors.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A vendor as the platform stores it: identity and lifecycle only. Risk scores, evidence status and
 * assessment state deliberately do NOT live here — they belong to the assessments/evidence slices
 * and the deterministic scoring design (migration V12).
 */
public record VendorData(
    UUID id,
    String name,
    @Nullable String legalName,
    @Nullable String lei,
    @Nullable String jurisdiction,
    String code,
    @Nullable String category,
    @Nullable String domain,
    @Nullable String website,
    @Nullable String description,
    String criticality,
    boolean criticalityExplicit,
    @Nullable UUID ownerUserId,
    String status,
    @Nullable LocalDate contractStart,
    @Nullable LocalDate contractEnd,
    boolean tieringComplete,
    Instant createdAt,
    Instant updatedAt) {

  /** A business system that depends on the vendor (frontend: dependentSystems). */
  public record DependentSystem(
      UUID id, String name, @Nullable String dataHandled, @Nullable String residency) {}

  /** One dependent-system name record with its vendor (bulk-read shape for projections, V20). */
  public record DependentSystemRecord(UUID vendorId, String name) {}

  /**
   * One append-only inherent-risk input assessment (M3.28, typed values M3.29). Dimension is
   * DATA_ACCESSED, BUSINESS_IMPACT or SUBSTITUTABILITY; state is ASSESSED or UNKNOWN.
   * dimensionValue is the founder-approved qualitative value for the dimension, or null for UNKNOWN
   * records and for historical M3.28 ASSESSED rows recorded before typed values existed (legacy
   * untyped, never backfilled). It is not a score and carries no numeric mapping.
   */
  public record RiskInputAssessment(
      UUID id,
      String dimension,
      String assessmentState,
      @Nullable String dimensionValue,
      String rationale,
      @Nullable String sourceDescription,
      UUID assessedByUserId,
      Instant createdAt) {}

  /**
   * One association between a risk input assessment and an existing evidence citation (M3.30).
   * unlinkedByUserId/unlinkedAt are null while the link is active; unlinking preserves the row as
   * history. A link records association only — it does not establish that the assessment is
   * correct, the evidence sufficient, or the document current, and carries no confidence or score.
   */
  public record RiskInputEvidenceLink(
      UUID id,
      UUID riskInputAssessmentId,
      UUID evidenceRecordId,
      UUID documentId,
      @Nullable Integer pageNumber,
      String quoteText,
      UUID linkedByUserId,
      Instant createdAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  /**
   * An evidence citation resolved from stored records for deterministic verification (M3.30): the
   * stored quotation/hash and the stored page text/hash, read from the database — never supplied by
   * a caller. Internal to the link flow; page text never leaves through the API. Page fields are
   * null when the citation has no page number or no stored page matches it.
   */
  public record ResolvedRiskInputEvidence(
      UUID evidenceRecordId,
      UUID documentId,
      @Nullable UUID documentVendorId,
      String documentProcessingStatus,
      @Nullable UUID pageId,
      @Nullable Integer pageNumber,
      String quoteText,
      String quoteSha256,
      @Nullable String pageText,
      @Nullable String pageTextSha256) {}

  /**
   * One named control registered against a vendor (M3.32), with its latest (chain-head) assessment
   * summary. Latest fields are null when no assessment exists — that means nothing was recorded,
   * never that the vendor has no controls. derivedState is PENDING_VERIFICATION, REJECTED,
   * NOT_YET_VALID, EXPIRED, or CURRENT for the head (SUPERSEDED cannot apply to the head); CURRENT
   * says nothing about implementation or effectiveness, which stay separate statuses. No vendor
   * aggregate or score exists.
   */
  public record VendorControl(
      UUID id,
      UUID vendorId,
      String domain,
      String name,
      String description,
      UUID createdByUserId,
      Instant createdAt,
      long assessmentCount,
      @Nullable UUID latestAssessmentId,
      @Nullable String latestImplementationStatus,
      @Nullable String latestEffectivenessStatus,
      @Nullable LocalDate latestValidFrom,
      @Nullable LocalDate latestValidUntil,
      @Nullable UUID latestAssessedByUserId,
      @Nullable Instant latestAssessedAt,
      @Nullable String latestVerificationDecision,
      @Nullable String latestDerivedState) {}

  /**
   * One append-only control assessment (M3.32): implementation and effectiveness are separate
   * explicit judgments with separate rationales and a validity window of at most 12 months.
   * verification fields are null while PENDING_VERIFICATION; the terminal decision (VERIFIED or
   * REJECTED) is by a different member than the assessor. VERIFIED means a second member reviewed
   * the assessment and its basis — not a technical test, certification, or proof the control works.
   * derivedState adds NOT_YET_VALID / EXPIRED / SUPERSEDED / CURRENT, computed at read time;
   * history is never rewritten and there is no automatic renewal.
   */
  public record VendorControlAssessment(
      UUID id,
      UUID controlId,
      String implementationStatus,
      String implementationRationale,
      String effectivenessStatus,
      String effectivenessRationale,
      @Nullable String sourceDescription,
      LocalDate validFrom,
      LocalDate validUntil,
      UUID assessedByUserId,
      Instant createdAt,
      @Nullable UUID supersedesAssessmentId,
      @Nullable String verificationDecision,
      @Nullable String verificationRationale,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      String derivedState) {}

  /**
   * One evidence association for a control assessment (M3.32), bound only while verification was
   * pending. A verified quotation proves only that it matches the stored page text — not
   * authenticity, issuer, currency, sufficiency, or effectiveness.
   */
  public record VendorControlEvidenceLink(
      UUID id,
      UUID assessmentId,
      UUID evidenceRecordId,
      UUID documentId,
      @Nullable Integer pageNumber,
      String quoteText,
      UUID linkedByUserId,
      Instant createdAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  /** A dependent system as supplied by a caller (no id yet). */
  public record DependentSystemInput(
      String name, @Nullable String dataHandled, @Nullable String residency) {}
}
