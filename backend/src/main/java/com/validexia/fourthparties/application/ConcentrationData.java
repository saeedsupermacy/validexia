package com.validexia.fourthparties.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Fourth-Party Dependency Impact &amp; Concentration records (M3.8): a read-only projection over
 * the M3.7 fourth-party claims, the arrangements register, vendors and access grants.
 *
 * <p>Every metric is a distinct-id count over CONFIRMED records only (see {@link
 * ConcentrationService} for the exact eligibility rules). Unverified, revoked and ended records
 * never enter a metric; they are reported separately as incomplete counts. There is no composite
 * score, no weighting and no inferred criticality: ranking is "most connected" by recorded counts,
 * materiality is the firm's stored determination shown as-is, and vendor-associated systems are
 * context about the vendor — never a claim that the fourth party can access them.
 */
public final class ConcentrationData {

  private ConcentrationData() {}

  /** Materiality bucket for an arrangement whose stored materiality is absent. */
  public static final String MATERIALITY_UNKNOWN = "Unknown";

  /**
   * Distinct eligible arrangements grouped by their stored materiality value. Only values that
   * actually occur are listed; a missing materiality is {@link #MATERIALITY_UNKNOWN}, never a new
   * category invented by the platform.
   */
  public record MaterialityCount(String materiality, long arrangements) {}

  /**
   * A share with its named denominator. {@code sharePercent} is null when the denominator is zero —
   * no percentage is shown without the population it is a share of.
   */
  public record Share(long numerator, long denominator, @Nullable Double sharePercent) {}

  /** Portfolio counts, always over the tenant's full recorded data (never the filtered page). */
  public record Overview(
      long fourthParties,
      long fourthPartiesUnverified,
      long fourthPartiesConfirmed,
      long fourthPartiesRevoked,
      long fourthPartiesEnded,
      long fourthPartiesWithConfirmedVendors,
      long eligibleRelationships,
      long excludedRelationships,
      long eligibleAssociations,
      long excludedAssociations,
      long distinctConfirmedVendors,
      long distinctConfirmedArrangements,
      List<MaterialityCount> materialityDistribution,
      long dependentSystemNames,
      List<String> gaps) {}

  /** One vendor confirmed to use the fourth party, with the relationship records behind it. */
  public record VendorContext(
      UUID vendorId,
      String vendorName,
      String vendorStatus,
      List<UUID> relationshipIds,
      List<String> relationshipTypes,
      List<String> sourceKinds) {}

  /**
   * One fourth party's concentration entry. Counts are distinct ids over eligible (confirmed)
   * records; excluded records are counted separately and never merged into the metrics.
   */
  public record Entry(
      UUID fourthPartyId,
      String name,
      String partyType,
      String status,
      long confirmedVendorCount,
      List<VendorContext> confirmedVendors,
      long eligibleRelationshipCount,
      long excludedRelationshipCount,
      long confirmedArrangementCount,
      long eligibleAssociationCount,
      long excludedAssociationCount,
      long incompleteCount,
      List<MaterialityCount> materialityDistribution,
      Share arrangementShare,
      boolean hasEvidence,
      long evidenceLinkCount,
      long eligibleRecordsWithoutEvidence) {}

  /** A page of concentration entries plus the share denominator and honest incompleteness notes. */
  public record Entries(
      List<Entry> entries,
      long totalEntries,
      int limit,
      int offset,
      long arrangementDenominator,
      List<String> gaps) {}

  /** Explorer filters; every field optional, validated by the API layer. */
  public record Filters(
      @Nullable String partyType,
      @Nullable String materiality,
      String sort,
      int limit,
      int offset) {}

  /** One confirmed arrangement association, with provenance for both claims behind it. */
  public record ConfirmedArrangement(
      UUID arrangementId,
      String serviceName,
      @Nullable String businessFunction,
      String materiality,
      @Nullable String materialityBasis,
      String arrangementStatus,
      UUID vendorId,
      String vendorName,
      UUID associationId,
      UUID relationshipId,
      @Nullable UUID associationVerifiedByUserId,
      @Nullable Instant associationVerifiedAt,
      @Nullable String associationVerificationNote,
      @Nullable UUID relationshipVerifiedByUserId,
      @Nullable Instant relationshipVerifiedAt,
      @Nullable String relationshipVerificationNote,
      List<UUID> evidenceDocumentIds) {}

  /**
   * Vendor-associated system context: an internal system a confirmed vendor has a confirmed, active
   * access grant to. This describes the vendor's recorded access. It is NOT evidence that the
   * fourth party accesses, or can access, the system — no such relationship is recorded.
   */
  public record VendorAssociatedSystem(
      UUID systemId,
      String systemName,
      @Nullable String systemDescription,
      String systemStatus,
      UUID vendorId,
      String vendorName,
      UUID grantId,
      String privilegeLevel,
      String accessMethod,
      String sourceKind,
      String lifecycleStatus,
      String verificationStatus,
      List<UUID> evidenceDocumentIds,
      String provenance) {}

  /** Structured missing-information counts behind the impact detail's missing-info section. */
  public record MissingInfo(
      long unverifiedRelationships,
      long revokedOrEndedRelationships,
      long unconfirmedAssociations,
      long associationsExcludedForRelationship,
      long arrangementsMissingMateriality,
      long confirmedVendorsWithoutConfirmedGrants,
      long eligibleRecordsWithoutEvidence,
      long dependentSystemNamesOnConfirmedVendors,
      List<String> notes) {}

  /**
   * One fourth party's impact detail: confirmed arrangements and vendors (direct claims),
   * vendor-associated system context (explicitly not fourth-party access), a deterministic
   * record-derived explanation, and what is missing. Missing information is reported as missing —
   * never as proof that a dependency does not exist.
   */
  public record Impact(
      Entry entry,
      @Nullable String description,
      List<ConfirmedArrangement> confirmedArrangements,
      List<VendorAssociatedSystem> vendorAssociatedSystems,
      long distinctVendorAssociatedSystems,
      String systemContextExplanation,
      String explanation,
      MissingInfo missingInfo) {}
}
