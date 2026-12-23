package com.validexia.fourthparties.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Fourth-party records (M3.7): three separate claims — the organization exists ({@link Entity}), a
 * vendor has a relationship with it ({@link VendorRelationship}), and that relationship is relevant
 * to a particular arrangement ({@link ArrangementAssociation}). Each claim carries its own
 * verification lifecycle; confirming one never confirms another.
 */
public final class FourthPartyData {

  private FourthPartyData() {}

  public record Entity(
      UUID id,
      String name,
      String partyType,
      @Nullable String description,
      String status,
      UUID createdByUserId,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      @Nullable String verificationNote,
      @Nullable UUID endedByUserId,
      @Nullable Instant endedAt,
      @Nullable String endReason,
      Instant createdAt,
      Instant updatedAt) {}

  public record VendorRelationship(
      UUID id,
      UUID vendorId,
      String vendorName,
      UUID fourthPartyId,
      String fourthPartyName,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency,
      String status,
      String fourthPartyStatus,
      String sourceKind,
      @Nullable String sourceReference,
      @Nullable UUID sourceDependentSystemId,
      UUID createdByUserId,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      @Nullable String verificationNote,
      @Nullable UUID endedByUserId,
      @Nullable Instant endedAt,
      @Nullable String endReason,
      Instant createdAt,
      Instant updatedAt) {}

  public record ArrangementAssociation(
      UUID id,
      UUID vendorFourthPartyId,
      UUID arrangementId,
      String arrangementServiceName,
      String arrangementMateriality,
      UUID vendorId,
      UUID fourthPartyId,
      String fourthPartyName,
      String relationshipStatus,
      String status,
      UUID createdByUserId,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      @Nullable String verificationNote,
      @Nullable UUID endedByUserId,
      @Nullable Instant endedAt,
      @Nullable String endReason,
      Instant createdAt,
      Instant updatedAt) {}

  public record EvidenceLink(
      UUID id,
      UUID parentId,
      UUID documentId,
      UUID linkedByUserId,
      Instant createdAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt,
      boolean active) {}

  public record Overview(
      long fourthParties,
      long relationshipsUnverified,
      long relationshipsConfirmed,
      long relationshipsRevoked,
      long relationshipsEnded,
      long associationsUnverified,
      long associationsConfirmed,
      long associationsRevoked,
      long associationsEnded,
      long evidenceLinks,
      long promotions,
      long dependentSystemNames) {}

  /** Entity detail: the claim, its vendor relationships, and their arrangement associations. */
  public record Detail(
      Entity entity,
      List<VendorRelationship> relationships,
      List<ArrangementAssociation> associations) {}

  public record Promotion(UUID fourthPartyId, UUID relationshipId, boolean created) {}

  /**
   * One active evidence link (claim -> document), bulk-read shape for projections (V22). {@code
   * kind} is {@code VENDOR_RELATIONSHIP} or {@code ARRANGEMENT_ASSOCIATION}; {@code parentId} is
   * the relationship or association id respectively.
   */
  public record ActiveEvidenceLink(String kind, UUID parentId, UUID documentId) {}

  /** Prior status + verification captured under the row lock during a relationship update. */
  public record RelationshipUpdate(
      String previousStatus,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      @Nullable String verificationNote) {}

  /** Prior verification captured atomically with a material-change reset. */
  public record VerificationSnapshot(
      String kind,
      UUID id,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      @Nullable String verificationNote) {}

  /** Result of an entity update: relationship ids reverted to UNVERIFIED by a material change. */
  public record EntityUpdate(List<UUID> revertedRelationshipIds) {}
}
