package com.validexia.fourthparties.infrastructure;

import com.validexia.fourthparties.application.FourthPartyData;
import com.validexia.platform.tenancy.TenantContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The fourth-parties module's only door to its tables. Every method calls a SECURITY DEFINER
 * function from migration V21; the application role holds no direct grants on the tables. Each call
 * runs through the tenant-aware transaction manager with the tenant context set first, so {@code
 * app.tenant_id}/{@code app.user_id} are the transaction's first statements and the functions'
 * fail-closed guards see them. When the service already opened a transaction (mutation + audit),
 * REQUIRED propagation joins it.
 */
@Repository
public class FourthPartiesRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public FourthPartiesRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  // -- Entity ---------------------------------------------------------------

  public UUID createFourthParty(
      UUID tenantId, UUID userId, String name, String partyType, @Nullable String description) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_fourth_party(?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                name,
                partyType,
                description,
                userId));
  }

  /**
   * Returns prior-verification snapshots captured atomically with the reset: one ENTITY row plus
   * one RELATIONSHIP row per CONFIRMED relationship reverted by a material change (empty when the
   * change was not material).
   */
  public List<FourthPartyData.VerificationSnapshot> updateFourthParty(
      UUID tenantId,
      UUID userId,
      UUID fourthPartyId,
      String name,
      String partyType,
      @Nullable String description) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.update_fourth_party(?, ?, ?, ?, ?, ?)",
                (rs, row) ->
                    new FourthPartyData.VerificationSnapshot(
                        rs.getString("kind"),
                        rs.getObject("id", UUID.class),
                        rs.getObject("verified_by_user_id", UUID.class),
                        toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
                        rs.getString("verification_note")),
                tenantId,
                fourthPartyId,
                name,
                partyType,
                description,
                userId));
  }

  public Optional<FourthPartyData.Entity> getFourthParty(
      UUID tenantId, UUID userId, UUID fourthPartyId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_fourth_party(?, ?)",
                    FourthPartiesRepository::mapEntity,
                    tenantId,
                    fourthPartyId)
                .stream()
                .findFirst());
  }

  public List<FourthPartyData.Entity> listFourthParties(
      UUID tenantId, UUID userId, @Nullable String partyType, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_fourth_parties(?, ?, ?, ?)",
                FourthPartiesRepository::mapEntity,
                tenantId,
                partyType,
                limit,
                offset));
  }

  public boolean confirmFourthParty(
      UUID tenantId, UUID userId, UUID fourthPartyId, String verificationNote) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.confirm_fourth_party(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    fourthPartyId,
                    verificationNote,
                    userId)));
  }

  public boolean endFourthParty(
      UUID tenantId, UUID userId, UUID fourthPartyId, String newStatus, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.end_fourth_party(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    fourthPartyId,
                    newStatus,
                    reason,
                    userId)));
  }

  // -- Vendor relationships ---------------------------------------------------

  public UUID createVendorRelationship(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID fourthPartyId,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency,
      String sourceKind,
      @Nullable String sourceReference) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_vendor_fourth_party(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                fourthPartyId,
                relationshipType,
                relationshipExplanation,
                dataHandled,
                residency,
                sourceKind,
                sourceReference,
                userId));
  }

  /** Returns the status before the update (a material change may revert CONFIRMED). */
  public FourthPartyData.RelationshipUpdate updateVendorRelationship(
      UUID tenantId,
      UUID userId,
      UUID relationshipId,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT * FROM public.update_vendor_fourth_party(?, ?, ?, ?, ?, ?, ?)",
                (rs, row) ->
                    new FourthPartyData.RelationshipUpdate(
                        rs.getString("previous_status"),
                        rs.getObject("verified_by_user_id", UUID.class),
                        toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
                        rs.getString("verification_note")),
                tenantId,
                relationshipId,
                relationshipType,
                relationshipExplanation,
                dataHandled,
                residency,
                userId));
  }

  public boolean confirmVendorRelationship(
      UUID tenantId, UUID userId, UUID relationshipId, String verificationNote) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.confirm_vendor_fourth_party(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    relationshipId,
                    verificationNote,
                    userId)));
  }

  public boolean endVendorRelationship(
      UUID tenantId, UUID userId, UUID relationshipId, String newStatus, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.end_vendor_fourth_party(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    relationshipId,
                    newStatus,
                    reason,
                    userId)));
  }

  public Optional<FourthPartyData.VendorRelationship> getVendorRelationship(
      UUID tenantId, UUID userId, UUID relationshipId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_vendor_fourth_party(?, ?)",
                    FourthPartiesRepository::mapVendorRelationship,
                    tenantId,
                    relationshipId)
                .stream()
                .findFirst());
  }

  public List<FourthPartyData.VendorRelationship> listVendorRelationships(
      UUID tenantId,
      UUID userId,
      @Nullable UUID vendorId,
      @Nullable UUID fourthPartyId,
      @Nullable String status,
      int limit,
      int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_fourth_parties(?, ?, ?, ?, ?, ?)",
                FourthPartiesRepository::mapVendorRelationship,
                tenantId,
                vendorId,
                fourthPartyId,
                status,
                limit,
                offset));
  }

  // -- Arrangement associations ----------------------------------------------

  public UUID createArrangementAssociation(
      UUID tenantId, UUID userId, UUID vendorFourthPartyId, UUID arrangementId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_arrangement_fourth_party(?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorFourthPartyId,
                arrangementId,
                userId));
  }

  public boolean confirmArrangementAssociation(
      UUID tenantId, UUID userId, UUID associationId, String verificationNote) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.confirm_arrangement_fourth_party(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    associationId,
                    verificationNote,
                    userId)));
  }

  public boolean endArrangementAssociation(
      UUID tenantId, UUID userId, UUID associationId, String newStatus, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.end_arrangement_fourth_party(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    associationId,
                    newStatus,
                    reason,
                    userId)));
  }

  public Optional<FourthPartyData.ArrangementAssociation> getArrangementAssociation(
      UUID tenantId, UUID userId, UUID associationId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_arrangement_fourth_party(?, ?)",
                    FourthPartiesRepository::mapArrangementAssociation,
                    tenantId,
                    associationId)
                .stream()
                .findFirst());
  }

  public List<FourthPartyData.ArrangementAssociation> listArrangementAssociations(
      UUID tenantId,
      UUID userId,
      @Nullable UUID arrangementId,
      @Nullable UUID vendorFourthPartyId,
      @Nullable String status,
      int limit,
      int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_arrangement_fourth_parties(?, ?, ?, ?, ?, ?)",
                FourthPartiesRepository::mapArrangementAssociation,
                tenantId,
                arrangementId,
                vendorFourthPartyId,
                status,
                limit,
                offset));
  }

  public List<FourthPartyData.ArrangementAssociation> listAssociationsForEntity(
      UUID tenantId, UUID userId, UUID fourthPartyId, int limit) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_arrangement_fourth_parties_for_entity(?, ?, ?)",
                FourthPartiesRepository::mapArrangementAssociation,
                tenantId,
                fourthPartyId,
                limit));
  }

  // -- Promotion + overview ----------------------------------------------------

  public FourthPartyData.Promotion promoteDependentSystem(
      UUID tenantId,
      UUID userId,
      UUID dependentSystemId,
      String name,
      String partyType,
      @Nullable String description,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable UUID existingFourthPartyId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT * FROM public.promote_dependent_system(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (rs, row) ->
                    new FourthPartyData.Promotion(
                        rs.getObject("fourth_party_id", UUID.class),
                        rs.getObject("relationship_id", UUID.class),
                        rs.getBoolean("created")),
                tenantId,
                dependentSystemId,
                name,
                partyType,
                description,
                relationshipType,
                relationshipExplanation,
                existingFourthPartyId,
                userId));
  }

  public FourthPartyData.Overview overview(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT * FROM public.fourth_party_overview(?)",
                (rs, row) ->
                    new FourthPartyData.Overview(
                        rs.getLong("fourth_parties"),
                        rs.getLong("relationships_unverified"),
                        rs.getLong("relationships_confirmed"),
                        rs.getLong("relationships_revoked"),
                        rs.getLong("relationships_ended"),
                        rs.getLong("associations_unverified"),
                        rs.getLong("associations_confirmed"),
                        rs.getLong("associations_revoked"),
                        rs.getLong("associations_ended"),
                        rs.getLong("evidence_links"),
                        rs.getLong("promotions"),
                        rs.getLong("dependent_system_names")),
                tenantId));
  }

  // -- Evidence ----------------------------------------------------------------

  public UUID linkVendorRelationshipEvidence(
      UUID tenantId, UUID userId, UUID relationshipId, UUID documentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.link_vendor_fourth_party_evidence(?, ?, ?, ?)",
                UUID.class,
                tenantId,
                relationshipId,
                documentId,
                userId));
  }

  public boolean unlinkVendorRelationshipEvidence(UUID tenantId, UUID userId, UUID linkId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.unlink_vendor_fourth_party_evidence(?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    linkId,
                    userId)));
  }

  public List<FourthPartyData.EvidenceLink> listVendorRelationshipEvidence(
      UUID tenantId, UUID userId, UUID relationshipId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_fourth_party_evidence(?, ?)",
                FourthPartiesRepository::mapEvidenceLink,
                tenantId,
                relationshipId));
  }

  public UUID linkArrangementAssociationEvidence(
      UUID tenantId, UUID userId, UUID associationId, UUID documentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.link_arrangement_fourth_party_evidence(?, ?, ?, ?)",
                UUID.class,
                tenantId,
                associationId,
                documentId,
                userId));
  }

  public boolean unlinkArrangementAssociationEvidence(UUID tenantId, UUID userId, UUID linkId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.unlink_arrangement_fourth_party_evidence(?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    linkId,
                    userId)));
  }

  public List<FourthPartyData.EvidenceLink> listArrangementAssociationEvidence(
      UUID tenantId, UUID userId, UUID associationId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_arrangement_fourth_party_evidence(?, ?)",
                FourthPartiesRepository::mapEvidenceLink,
                tenantId,
                associationId));
  }

  // -- Bulk reads for concentration projection (M3.8, V22) ---------------------

  /** Every fourth party in the tenant (complete set; concentration counts must not truncate). */
  public List<FourthPartyData.Entity> listAllFourthParties(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_all_fourth_parties(?)",
                FourthPartiesRepository::mapEntity,
                tenantId));
  }

  /** Every vendor relationship in the tenant, all statuses. */
  public List<FourthPartyData.VendorRelationship> listAllVendorRelationships(
      UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_all_vendor_fourth_parties(?)",
                FourthPartiesRepository::mapVendorRelationship,
                tenantId));
  }

  /** Every arrangement association in the tenant, all statuses. */
  public List<FourthPartyData.ArrangementAssociation> listAllArrangementAssociations(
      UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_all_arrangement_fourth_parties(?)",
                FourthPartiesRepository::mapArrangementAssociation,
                tenantId));
  }

  /** Every active evidence link for both claim kinds in the tenant. */
  public List<FourthPartyData.ActiveEvidenceLink> listAllActiveEvidenceLinks(
      UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_all_fourth_party_evidence_links(?)",
                (rs, row) ->
                    new FourthPartyData.ActiveEvidenceLink(
                        rs.getString("kind"),
                        rs.getObject("parent_id", UUID.class),
                        rs.getObject("document_id", UUID.class)),
                tenantId));
  }

  // -- Mapping + tenant wrapper --------------------------------------------------

  private static FourthPartyData.Entity mapEntity(ResultSet rs, int row) throws SQLException {
    return new FourthPartyData.Entity(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("party_type"),
        rs.getString("description"),
        rs.getString("status"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("verified_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
        rs.getString("verification_note"),
        rs.getObject("ended_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("ended_at", OffsetDateTime.class)),
        rs.getString("end_reason"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static FourthPartyData.VendorRelationship mapVendorRelationship(ResultSet rs, int row)
      throws SQLException {
    return new FourthPartyData.VendorRelationship(
        rs.getObject("id", UUID.class),
        rs.getObject("vendor_id", UUID.class),
        rs.getString("vendor_name"),
        rs.getObject("fourth_party_id", UUID.class),
        rs.getString("fourth_party_name"),
        rs.getString("relationship_type"),
        rs.getString("relationship_explanation"),
        rs.getString("data_handled"),
        rs.getString("residency"),
        rs.getString("status"),
        rs.getString("fourth_party_status"),
        rs.getString("source_kind"),
        rs.getString("source_reference"),
        rs.getObject("source_dependent_system_id", UUID.class),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("verified_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
        rs.getString("verification_note"),
        rs.getObject("ended_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("ended_at", OffsetDateTime.class)),
        rs.getString("end_reason"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static FourthPartyData.ArrangementAssociation mapArrangementAssociation(
      ResultSet rs, int row) throws SQLException {
    return new FourthPartyData.ArrangementAssociation(
        rs.getObject("id", UUID.class),
        rs.getObject("vendor_fourth_party_id", UUID.class),
        rs.getObject("arrangement_id", UUID.class),
        rs.getString("arrangement_service_name"),
        rs.getString("arrangement_materiality"),
        rs.getObject("vendor_id", UUID.class),
        rs.getObject("fourth_party_id", UUID.class),
        rs.getString("fourth_party_name"),
        rs.getString("relationship_status"),
        rs.getString("status"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("verified_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
        rs.getString("verification_note"),
        rs.getObject("ended_by_user_id", UUID.class),
        toInstantOrNull(rs.getObject("ended_at", OffsetDateTime.class)),
        rs.getString("end_reason"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static FourthPartyData.EvidenceLink mapEvidenceLink(ResultSet rs, int row)
      throws SQLException {
    Instant unlinkedAt = toInstantOrNull(rs.getObject("unlinked_at", OffsetDateTime.class));
    return new FourthPartyData.EvidenceLink(
        rs.getObject("id", UUID.class),
        rs.getObject("parent_id", UUID.class),
        rs.getObject("document_id", UUID.class),
        rs.getObject("linked_by_user_id", UUID.class),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        rs.getObject("unlinked_by_user_id", UUID.class),
        unlinkedAt,
        unlinkedAt == null);
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? Instant.EPOCH : value.toInstant();
  }

  private static @Nullable Instant toInstantOrNull(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
