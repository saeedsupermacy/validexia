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
   * One append-only inherent-risk input assessment (M3.28). Dimension is DATA_ACCESSED,
   * BUSINESS_IMPACT or SUBSTITUTABILITY; state is ASSESSED or UNKNOWN. There is deliberately no
   * value/score field: no taxonomy for these dimensions is founder-approved yet, so the recorded
   * fact is the human assessment, its rationale, source and provenance.
   */
  public record RiskInputAssessment(
      UUID id,
      String dimension,
      String assessmentState,
      String rationale,
      @Nullable String sourceDescription,
      UUID assessedByUserId,
      Instant createdAt) {}

  /** A dependent system as supplied by a caller (no id yet). */
  public record DependentSystemInput(
      String name, @Nullable String dataHandled, @Nullable String residency) {}
}
