package com.validexia.dependencies.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Vendor Dependency Intelligence projection records (M3.6): a read-only view composed from the
 * persisted records of the arrangements, vendors and access modules. Every relationship here is
 * traceable to an explicit source row — an arrangement's vendor foreign key, or an access grant row
 * joining a vendor to an internal system. Nothing is inferred: there is no persisted
 * arrangement-to-system relationship, so an arrangement never inherits its vendor's systems, and a
 * vendor with no recorded grant is reported as exactly that, never as having no system access.
 */
public final class DependencyData {

  private DependencyData() {}

  /** Relationship kinds the persisted model actually supports. */
  public static final String ARRANGEMENT_VENDOR = "arrangement_vendor";

  public static final String VENDOR_SYSTEM_ACCESS = "vendor_system_access";

  /**
   * One explicit relationship. For {@code arrangement_vendor} the source is the arrangement and the
   * target its vendor ({@code status} is the arrangement lifecycle, {@code materiality} the firm's
   * recorded determination). For {@code vendor_system_access} the source is the vendor, the target
   * the internal system, and the relationship record itself is the access grant ({@code id} is the
   * grant id; {@code status} its lifecycle, {@code verificationStatus} its verification axis,
   * {@code privilegeLevel}/{@code accessMethod}/{@code sourceKind} its remaining axes, {@code
   * evidenceDocumentIds} its active evidence links).
   */
  public record Relationship(
      UUID id,
      String type,
      String sourceType,
      UUID sourceId,
      String sourceName,
      String targetType,
      UUID targetId,
      String targetName,
      String status,
      @Nullable String verificationStatus,
      @Nullable String privilegeLevel,
      @Nullable String accessMethod,
      @Nullable String sourceKind,
      @Nullable String materiality,
      List<UUID> evidenceDocumentIds,
      String provenance,
      Instant createdAt,
      Instant updatedAt) {}

  /** Portfolio counts, always over the tenant's full recorded data (never the filtered page). */
  public record Counts(
      long arrangements,
      long materialArrangements,
      long vendors,
      long internalSystems,
      long recordedAccessRelationships,
      long activeGrants,
      long suspendedGrants,
      long revokedGrants,
      long unverifiedGrants,
      long confirmedGrants,
      long rejectedGrants,
      long grantsWithoutEvidence,
      long vendorsWithNoRecordedGrant,
      long systemsWithNoRecordedGrant,
      long vendorsOnMultipleSystems) {}

  /** A page of relationships plus the portfolio counts and honest incompleteness notes. */
  public record Overview(
      Counts counts,
      List<Relationship> relationships,
      long totalRelationships,
      int limit,
      int offset,
      List<String> gaps) {}

  /** Entity summary carried by the detail views. */
  public record EntitySummary(
      String type,
      UUID id,
      String name,
      String status,
      @Nullable String detail,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * One entity's dependency detail. {@code relationships} are the explicit relationships touching
   * the entity; {@code related} are summaries of connected records one explicit step away (for an
   * arrangement: its vendor; the vendor's own access relationships are listed separately in {@code
   * vendorAccessRelationships} and are never presented as the arrangement's systems).
   */
  public record Detail(
      EntitySummary entity,
      List<Relationship> relationships,
      List<EntitySummary> related,
      List<Relationship> vendorAccessRelationships,
      List<String> gaps) {}

  /** Overview filters; every field optional, validated by the API layer. */
  public record Filters(
      @Nullable UUID vendorId,
      @Nullable UUID arrangementId,
      @Nullable UUID systemId,
      @Nullable String status,
      @Nullable String privilegeLevel,
      @Nullable String accessMethod,
      int limit,
      int offset) {}
}
