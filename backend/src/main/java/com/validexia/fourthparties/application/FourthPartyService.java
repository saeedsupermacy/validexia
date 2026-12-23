package com.validexia.fourthparties.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.audit.AuditService;
import com.validexia.fourthparties.infrastructure.FourthPartiesRepository;
import com.validexia.monitoring.application.RiskEventRecorder;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application layer for fourth-party relationship intelligence (M3.7).
 *
 * <p><b>Authority.</b> Any active member may propose records; everything is born UNVERIFIED.
 * Confirmation requires an owner/admin who is not the proposer, with a mandatory verification note.
 * The checks run here for accurate API errors and again inside the V21 database functions, so a
 * direct function call cannot bypass them either.
 *
 * <p><b>Atomicity.</b> Each mutation and its audit append run in ONE transaction opened here
 * (arrangements pattern): if the append fails, the write rolls back — no fourth-party mutation
 * exists that the audit chain does not record. Audit details carry ids/status/source only, never
 * evidence contents.
 */
@Service
public class FourthPartyService {

  private final FourthPartiesRepository fourthParties;
  private final AuditService audit;
  private final RiskEventRecorder riskEvents;
  private static final ObjectMapper JSON = new ObjectMapper();
  private final TransactionTemplate transactions;

  public FourthPartyService(
      FourthPartiesRepository fourthParties,
      AuditService audit,
      RiskEventRecorder riskEvents,
      PlatformTransactionManager transactionManager) {
    this.fourthParties = fourthParties;
    this.audit = audit;
    this.riskEvents = riskEvents;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  // -- Entity ---------------------------------------------------------------

  public UUID createFourthParty(
      UUID tenantId, UUID userId, String name, String partyType, @Nullable String description) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id = fourthParties.createFourthParty(tenantId, userId, name, partyType, description);
          audit.appendForTenant(
              tenantId,
              userId,
              "FOURTH_PARTY_CREATED",
              "fourth_party",
              id.toString(),
              details("partyType", partyType));
          return id;
        });
  }

  public FourthPartyData.EntityUpdate updateFourthParty(
      UUID tenantId,
      UUID userId,
      UUID fourthPartyId,
      String name,
      String partyType,
      @Nullable String description) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          // Prior verification is snapshotted atomically inside
          // update_fourth_party (rows locked there), so no confirmation
          // can slip between snapshot and reset and lose its basis.
          List<FourthPartyData.VerificationSnapshot> snapshots =
              fourthParties.updateFourthParty(
                  tenantId, userId, fourthPartyId, name, partyType, description);
          List<UUID> reverted =
              snapshots.stream()
                  .filter(snapshot -> "RELATIONSHIP".equals(snapshot.kind()))
                  .map(FourthPartyData.VerificationSnapshot::id)
                  .toList();
          FourthPartyData.VerificationSnapshot entityPrior =
              snapshots.stream()
                  .filter(snapshot -> "ENTITY".equals(snapshot.kind()))
                  .findFirst()
                  .orElse(null);
          audit.appendForTenant(
              tenantId,
              userId,
              "FOURTH_PARTY_UPDATED",
              "fourth_party",
              fourthPartyId.toString(),
              details(
                  "partyType", partyType,
                  "revertedRelationships", reverted.size(),
                  "previousVerifiedByUserId",
                      entityPrior == null || entityPrior.verifiedByUserId() == null
                          ? null
                          : entityPrior.verifiedByUserId().toString(),
                  "previousVerifiedAt",
                      entityPrior == null || entityPrior.verifiedAt() == null
                          ? null
                          : entityPrior.verifiedAt().toString(),
                  "previousVerificationNote",
                      entityPrior == null ? null : entityPrior.verificationNote()));
          for (FourthPartyData.VerificationSnapshot prior : snapshots) {
            if (!"RELATIONSHIP".equals(prior.kind())) {
              continue;
            }
            audit.appendForTenant(
                tenantId,
                userId,
                "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED",
                "vendor_fourth_party",
                prior.id().toString(),
                details(
                    "fourthPartyId",
                    fourthPartyId.toString(),
                    "previousStatus",
                    "CONFIRMED",
                    "newStatus",
                    "UNVERIFIED",
                    "reason",
                    "fourth-party identity changed",
                    "previousVerifiedByUserId",
                    prior.verifiedByUserId() == null ? null : prior.verifiedByUserId().toString(),
                    "previousVerifiedAt",
                    prior.verifiedAt() == null ? null : prior.verifiedAt().toString(),
                    "previousVerificationNote",
                    prior.verificationNote()));
          }
          return new FourthPartyData.EntityUpdate(reverted);
        });
  }

  public Optional<FourthPartyData.Entity> getFourthParty(
      UUID tenantId, UUID userId, UUID fourthPartyId) {
    return fourthParties.getFourthParty(tenantId, userId, fourthPartyId);
  }

  public List<FourthPartyData.Entity> listFourthParties(
      UUID tenantId, UUID userId, @Nullable String partyType, int limit, int offset) {
    return fourthParties.listFourthParties(tenantId, userId, partyType, limit, offset);
  }

  public Optional<FourthPartyData.Detail> detail(UUID tenantId, UUID userId, UUID fourthPartyId) {
    Optional<FourthPartyData.Entity> entity = getFourthParty(tenantId, userId, fourthPartyId);
    if (entity.isEmpty()) {
      return Optional.empty();
    }
    List<FourthPartyData.VendorRelationship> relationships =
        fourthParties.listVendorRelationships(tenantId, userId, null, fourthPartyId, null, 500, 0);
    // One bounded query for the whole detail response (global cap 500).
    List<FourthPartyData.ArrangementAssociation> associations =
        fourthParties.listAssociationsForEntity(tenantId, userId, fourthPartyId, 500);
    return Optional.of(new FourthPartyData.Detail(entity.get(), relationships, associations));
  }

  public boolean confirmFourthParty(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID fourthPartyId,
      String verificationNote) {
    ReviewerRole.require(tenantRole);
    FourthPartyData.Entity current =
        fourthParties
            .getFourthParty(tenantId, userId, fourthPartyId)
            .orElseThrow(() -> notFound("fourth_party_not_found", fourthPartyId));
    requireNotProposer(current.createdByUserId(), userId);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.confirmFourthParty(tenantId, userId, fourthPartyId, verificationNote);
          if (applied) {
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "FOURTH_PARTY_CONFIRMED",
                    "fourth_party",
                    fourthPartyId.toString(),
                    details("previousStatus", "UNVERIFIED", "newStatus", "CONFIRMED"));
            riskEvents.record(
                tenantId,
                userId,
                "FOURTH_PARTY_RELATIONSHIP_CHANGE",
                "FOURTH_PARTY_CONFIRMED",
                auditEventId,
                "fourth_party:" + fourthPartyId,
                "Fourth party confirmed",
                "The fourth party was confirmed within Validexia.",
                "FOURTH_PARTY",
                fourthPartyId,
                null,
                null);
          }
          return applied;
        });
  }

  public boolean endFourthParty(
      UUID tenantId, UUID userId, UUID fourthPartyId, String newStatus, String reason) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.endFourthParty(tenantId, userId, fourthPartyId, newStatus, reason);
          if (applied) {
            String action =
                "REVOKED".equals(newStatus) ? "FOURTH_PARTY_REVOKED" : "FOURTH_PARTY_ENDED";
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    action,
                    "fourth_party",
                    fourthPartyId.toString(),
                    details("newStatus", newStatus));
            riskEvents.record(
                tenantId,
                userId,
                "FOURTH_PARTY_RELATIONSHIP_CHANGE",
                action,
                auditEventId,
                "fourth_party:" + fourthPartyId,
                "Fourth party " + newStatus.toLowerCase(),
                "The fourth party status changed to " + newStatus + " within Validexia.",
                "FOURTH_PARTY",
                fourthPartyId,
                null,
                null);
          }
          return applied;
        });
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
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              fourthParties.createVendorRelationship(
                  tenantId,
                  userId,
                  vendorId,
                  fourthPartyId,
                  relationshipType,
                  relationshipExplanation,
                  dataHandled,
                  residency,
                  sourceKind,
                  sourceReference);
          audit.appendForTenant(
              tenantId,
              userId,
              "VENDOR_FOURTH_PARTY_CREATED",
              "vendor_fourth_party",
              id.toString(),
              details(
                  "vendorId",
                  vendorId.toString(),
                  "fourthPartyId",
                  fourthPartyId.toString(),
                  "relationshipType",
                  relationshipType,
                  "sourceKind",
                  sourceKind,
                  "status",
                  "UNVERIFIED"));
          return id;
        });
  }

  public void updateVendorRelationship(
      UUID tenantId,
      UUID userId,
      UUID relationshipId,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency) {
    inTransaction(
        tenantId,
        userId,
        () -> {
          FourthPartyData.RelationshipUpdate before =
              fourthParties.updateVendorRelationship(
                  tenantId,
                  userId,
                  relationshipId,
                  relationshipType,
                  relationshipExplanation,
                  dataHandled,
                  residency);
          audit.appendForTenant(
              tenantId,
              userId,
              "VENDOR_FOURTH_PARTY_UPDATED",
              "vendor_fourth_party",
              relationshipId.toString(),
              details(
                  "relationshipType", relationshipType, "previousStatus", before.previousStatus()));
          if ("CONFIRMED".equals(before.previousStatus())) {
            FourthPartyData.VendorRelationship current =
                fourthParties.getVendorRelationship(tenantId, userId, relationshipId).orElseThrow();
            if ("UNVERIFIED".equals(current.status())) {
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED",
                  "vendor_fourth_party",
                  relationshipId.toString(),
                  details(
                      "previousStatus",
                      "CONFIRMED",
                      "newStatus",
                      "UNVERIFIED",
                      "reason",
                      "material change",
                      "previousVerifiedByUserId",
                      before == null || before.verifiedByUserId() == null
                          ? null
                          : before.verifiedByUserId().toString(),
                      "previousVerifiedAt",
                      before == null || before.verifiedAt() == null
                          ? null
                          : before.verifiedAt().toString(),
                      "previousVerificationNote",
                      before == null ? null : before.verificationNote()));
            }
          }
          return null;
        });
  }

  public boolean confirmVendorRelationship(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID relationshipId,
      String verificationNote) {
    ReviewerRole.require(tenantRole);
    FourthPartyData.VendorRelationship current =
        fourthParties
            .getVendorRelationship(tenantId, userId, relationshipId)
            .orElseThrow(() -> notFound("vendor_fourth_party_not_found", relationshipId));
    requireNotProposer(current.createdByUserId(), userId);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.confirmVendorRelationship(
                  tenantId, userId, relationshipId, verificationNote);
          if (applied) {
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "VENDOR_FOURTH_PARTY_CONFIRMED",
                    "vendor_fourth_party",
                    relationshipId.toString(),
                    details("previousStatus", "UNVERIFIED", "newStatus", "CONFIRMED"));
            riskEvents.record(
                tenantId,
                userId,
                "FOURTH_PARTY_RELATIONSHIP_CHANGE",
                "VENDOR_FOURTH_PARTY_CONFIRMED",
                auditEventId,
                "vendor_fourth_party:" + relationshipId,
                "Vendor fourth-party relationship confirmed",
                "A vendor to fourth-party relationship was confirmed within Validexia.",
                "FOURTH_PARTY",
                current.fourthPartyId(),
                null,
                null);
          }
          return applied;
        });
  }

  public boolean endVendorRelationship(
      UUID tenantId, UUID userId, UUID relationshipId, String newStatus, String reason) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.endVendorRelationship(
                  tenantId, userId, relationshipId, newStatus, reason);
          if (applied) {
            String action =
                "REVOKED".equals(newStatus)
                    ? "VENDOR_FOURTH_PARTY_REVOKED"
                    : "VENDOR_FOURTH_PARTY_ENDED";
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    action,
                    "vendor_fourth_party",
                    relationshipId.toString(),
                    details("newStatus", newStatus));
            fourthParties
                .getVendorRelationship(tenantId, userId, relationshipId)
                .ifPresent(
                    relationship ->
                        riskEvents.record(
                            tenantId,
                            userId,
                            "FOURTH_PARTY_RELATIONSHIP_CHANGE",
                            action,
                            auditEventId,
                            "vendor_fourth_party:" + relationshipId,
                            "Vendor fourth-party relationship " + newStatus.toLowerCase(),
                            "A vendor to fourth-party relationship changed to "
                                + newStatus
                                + " within Validexia.",
                            "FOURTH_PARTY",
                            relationship.fourthPartyId(),
                            null,
                            null));
          }
          return applied;
        });
  }

  public Optional<FourthPartyData.VendorRelationship> getVendorRelationship(
      UUID tenantId, UUID userId, UUID relationshipId) {
    return fourthParties.getVendorRelationship(tenantId, userId, relationshipId);
  }

  public List<FourthPartyData.VendorRelationship> listVendorRelationships(
      UUID tenantId,
      UUID userId,
      @Nullable UUID vendorId,
      @Nullable UUID fourthPartyId,
      @Nullable String status,
      int limit,
      int offset) {
    return fourthParties.listVendorRelationships(
        tenantId, userId, vendorId, fourthPartyId, status, limit, offset);
  }

  // -- Arrangement associations ----------------------------------------------

  public UUID createArrangementAssociation(
      UUID tenantId, UUID userId, UUID vendorFourthPartyId, UUID arrangementId) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              fourthParties.createArrangementAssociation(
                  tenantId, userId, vendorFourthPartyId, arrangementId);
          audit.appendForTenant(
              tenantId,
              userId,
              "ARRANGEMENT_FOURTH_PARTY_CREATED",
              "arrangement_fourth_party",
              id.toString(),
              details(
                  "vendorFourthPartyId", vendorFourthPartyId.toString(),
                  "arrangementId", arrangementId.toString(),
                  "status", "UNVERIFIED"));
          return id;
        });
  }

  public boolean confirmArrangementAssociation(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID associationId,
      String verificationNote) {
    ReviewerRole.require(tenantRole);
    FourthPartyData.ArrangementAssociation current =
        fourthParties
            .getArrangementAssociation(tenantId, userId, associationId)
            .orElseThrow(() -> notFound("arrangement_fourth_party_not_found", associationId));
    requireNotProposer(current.createdByUserId(), userId);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.confirmArrangementAssociation(
                  tenantId, userId, associationId, verificationNote);
          if (applied) {
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "ARRANGEMENT_FOURTH_PARTY_CONFIRMED",
                    "arrangement_fourth_party",
                    associationId.toString(),
                    details("previousStatus", "UNVERIFIED", "newStatus", "CONFIRMED"));
            riskEvents.record(
                tenantId,
                userId,
                "ARRANGEMENT_ASSOCIATION_CHANGE",
                "ARRANGEMENT_FOURTH_PARTY_CONFIRMED",
                auditEventId,
                "arrangement_fourth_party:" + associationId,
                "Arrangement fourth-party association confirmed",
                "An arrangement to fourth-party association was confirmed within Validexia.",
                "ARRANGEMENT",
                current.arrangementId(),
                null,
                null);
          }
          return applied;
        });
  }

  public boolean endArrangementAssociation(
      UUID tenantId, UUID userId, UUID associationId, String newStatus, String reason) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.endArrangementAssociation(
                  tenantId, userId, associationId, newStatus, reason);
          if (applied) {
            String action =
                "REVOKED".equals(newStatus)
                    ? "ARRANGEMENT_FOURTH_PARTY_REVOKED"
                    : "ARRANGEMENT_FOURTH_PARTY_ENDED";
            UUID auditEventId =
                audit.appendForTenant(
                    tenantId,
                    userId,
                    action,
                    "arrangement_fourth_party",
                    associationId.toString(),
                    details("newStatus", newStatus));
            fourthParties
                .getArrangementAssociation(tenantId, userId, associationId)
                .ifPresent(
                    association ->
                        riskEvents.record(
                            tenantId,
                            userId,
                            "ARRANGEMENT_ASSOCIATION_CHANGE",
                            action,
                            auditEventId,
                            "arrangement_fourth_party:" + associationId,
                            "Arrangement fourth-party association " + newStatus.toLowerCase(),
                            "An arrangement to fourth-party association changed to "
                                + newStatus
                                + " within Validexia.",
                            "ARRANGEMENT",
                            association.arrangementId(),
                            null,
                            null));
          }
          return applied;
        });
  }

  public Optional<FourthPartyData.ArrangementAssociation> getArrangementAssociation(
      UUID tenantId, UUID userId, UUID associationId) {
    return fourthParties.getArrangementAssociation(tenantId, userId, associationId);
  }

  public List<FourthPartyData.ArrangementAssociation> listArrangementAssociations(
      UUID tenantId,
      UUID userId,
      @Nullable UUID arrangementId,
      @Nullable UUID vendorFourthPartyId,
      @Nullable String status,
      int limit,
      int offset) {
    return fourthParties.listArrangementAssociations(
        tenantId, userId, arrangementId, vendorFourthPartyId, status, limit, offset);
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
    return inTransaction(
        tenantId,
        userId,
        () -> {
          FourthPartyData.Promotion promotion =
              fourthParties.promoteDependentSystem(
                  tenantId,
                  userId,
                  dependentSystemId,
                  name,
                  partyType,
                  description,
                  relationshipType,
                  relationshipExplanation,
                  existingFourthPartyId);
          if (promotion.created()) {
            audit.appendForTenant(
                tenantId,
                userId,
                "DEPENDENT_SYSTEM_PROMOTED",
                "vendor_fourth_party",
                promotion.relationshipId().toString(),
                details(
                    "dependentSystemId",
                    dependentSystemId.toString(),
                    "fourthPartyId",
                    promotion.fourthPartyId().toString(),
                    "existingFourthParty",
                    existingFourthPartyId != null,
                    "status",
                    "UNVERIFIED"));
          }
          return promotion;
        });
  }

  public FourthPartyData.Overview overview(UUID tenantId, UUID userId) {
    return fourthParties.overview(tenantId, userId);
  }

  // -- Bulk reads for the M3.8 concentration projection (V22) ------------------

  public List<FourthPartyData.Entity> listAllFourthParties(UUID tenantId, UUID userId) {
    return fourthParties.listAllFourthParties(tenantId, userId);
  }

  public List<FourthPartyData.VendorRelationship> listAllVendorRelationships(
      UUID tenantId, UUID userId) {
    return fourthParties.listAllVendorRelationships(tenantId, userId);
  }

  public List<FourthPartyData.ArrangementAssociation> listAllArrangementAssociations(
      UUID tenantId, UUID userId) {
    return fourthParties.listAllArrangementAssociations(tenantId, userId);
  }

  public List<FourthPartyData.ActiveEvidenceLink> listAllActiveEvidenceLinks(
      UUID tenantId, UUID userId) {
    return fourthParties.listAllActiveEvidenceLinks(tenantId, userId);
  }

  // -- Evidence ----------------------------------------------------------------

  public UUID linkVendorRelationshipEvidence(
      UUID tenantId, UUID userId, UUID relationshipId, UUID documentId) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              fourthParties.linkVendorRelationshipEvidence(
                  tenantId, userId, relationshipId, documentId);
          audit.appendForTenant(
              tenantId,
              userId,
              "VENDOR_FOURTH_PARTY_EVIDENCE_LINKED",
              "vendor_fourth_party_evidence",
              id.toString(),
              details(
                  "vendorFourthPartyId", relationshipId.toString(),
                  "documentId", documentId.toString()));
          return id;
        });
  }

  public boolean unlinkVendorRelationshipEvidence(
      UUID tenantId, UUID userId, UUID relationshipId, UUID linkId) {
    requireEvidenceLink(
        fourthParties.listVendorRelationshipEvidence(tenantId, userId, relationshipId), linkId);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.unlinkVendorRelationshipEvidence(tenantId, userId, linkId);
          if (applied) {
            audit.appendForTenant(
                tenantId,
                userId,
                "VENDOR_FOURTH_PARTY_EVIDENCE_UNLINKED",
                "vendor_fourth_party_evidence",
                linkId.toString(),
                details("vendorFourthPartyId", relationshipId.toString()));
          }
          return applied;
        });
  }

  public List<FourthPartyData.EvidenceLink> listVendorRelationshipEvidence(
      UUID tenantId, UUID userId, UUID relationshipId) {
    if (fourthParties.getVendorRelationship(tenantId, userId, relationshipId).isEmpty()) {
      throw notFound("vendor_fourth_party_not_found", relationshipId);
    }
    return fourthParties.listVendorRelationshipEvidence(tenantId, userId, relationshipId);
  }

  public UUID linkArrangementAssociationEvidence(
      UUID tenantId, UUID userId, UUID associationId, UUID documentId) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              fourthParties.linkArrangementAssociationEvidence(
                  tenantId, userId, associationId, documentId);
          audit.appendForTenant(
              tenantId,
              userId,
              "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_LINKED",
              "arrangement_fourth_party_evidence",
              id.toString(),
              details(
                  "arrangementFourthPartyId", associationId.toString(),
                  "documentId", documentId.toString()));
          return id;
        });
  }

  public boolean unlinkArrangementAssociationEvidence(
      UUID tenantId, UUID userId, UUID associationId, UUID linkId) {
    requireEvidenceLink(
        fourthParties.listArrangementAssociationEvidence(tenantId, userId, associationId), linkId);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean applied =
              fourthParties.unlinkArrangementAssociationEvidence(tenantId, userId, linkId);
          if (applied) {
            audit.appendForTenant(
                tenantId,
                userId,
                "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_UNLINKED",
                "arrangement_fourth_party_evidence",
                linkId.toString(),
                details("arrangementFourthPartyId", associationId.toString()));
          }
          return applied;
        });
  }

  public List<FourthPartyData.EvidenceLink> listArrangementAssociationEvidence(
      UUID tenantId, UUID userId, UUID associationId) {
    if (fourthParties.getArrangementAssociation(tenantId, userId, associationId).isEmpty()) {
      throw notFound("arrangement_fourth_party_not_found", associationId);
    }
    return fourthParties.listArrangementAssociationEvidence(tenantId, userId, associationId);
  }

  // -- Internals -----------------------------------------------------------------

  private static void requireNotProposer(UUID proposerId, UUID userId) {
    if (proposerId.equals(userId)) {
      throw ApiException.forbidden(
          "SELF_CONFIRMATION_NOT_ALLOWED",
          "The proposer cannot confirm their own record; another owner/admin must confirm it");
    }
  }

  private static void requireEvidenceLink(List<FourthPartyData.EvidenceLink> links, UUID linkId) {
    if (links.stream().noneMatch(link -> link.id().equals(linkId))) {
      throw notFound("evidence_link_not_found", linkId);
    }
  }

  private static ApiException notFound(String code, UUID id) {
    return new ApiException(HttpStatus.NOT_FOUND, code, "No record " + id);
  }

  private String details(Object... keyValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < keyValues.length; i += 2) {
      map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
    }
    try {
      return JSON.writeValueAsString(map);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("audit details are not serializable", e);
    }
  }

  /**
   * Opens the shared transaction for one mutation + audit append(s), translating database guard
   * failures into accurate API errors. Tenant context is published before the transaction begins
   * and cleared afterwards; repository and audit templates join by REQUIRED propagation.
   */
  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } catch (DataAccessException e) {
      throw translate(e);
    } finally {
      TenantContext.clear();
    }
  }

  /**
   * Maps V21 guard/constraint failures onto accurate API errors. Client data must never surface as
   * a 500; unrecognized integrity failures still map to a generic 400.
   */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        String byConstraint =
            switch (constraint == null ? "" : constraint) {
              case "vendor_fourth_parties_tenant_id_vendor_id_fkey" ->
                  "vendorId does not belong to this tenant";
              case "vendor_fourth_parties_tenant_id_fourth_party_id_fkey" ->
                  "fourthPartyId does not belong to this tenant";
              case "arrangement_fourth_parties_tenant_id_vendor_fourth_party_id_fkey" ->
                  "vendorFourthPartyId does not belong to this tenant";
              case "arrangement_fourth_parties_tenant_id_arrangement_id_fkey" ->
                  "arrangementId does not belong to this tenant";
              case "vendor_fourth_party_evidence_tenant_id_document_id_fkey",
                  "arrangement_fourth_party_evidence_tenant_id_document_id_fkey" ->
                  "documentId does not belong to this tenant";
              case "arrangement_fourth_parties_live_pair_key" ->
                  "a live association already exists for this relationship and arrangement";
              case "vendor_fourth_party_evidence_active_link_key",
                  "arrangement_fourth_party_evidence_active_link_key" ->
                  "evidence is already linked to this record";
              default -> null;
            };
        if (byConstraint != null) {
          boolean conflict =
              byConstraint.startsWith("a live association")
                  || byConstraint.startsWith("evidence is already");
          return new ApiException(
              conflict ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST,
              conflict ? "ALREADY_EXISTS" : "VALIDATION_FAILED",
              byConstraint);
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("terminal") || message.contains("vendor is terminated")) {
          return new ApiException(HttpStatus.CONFLICT, "transition_not_allowed", message);
        }
        if (message.contains("not found in tenant")) {
          return new ApiException(HttpStatus.NOT_FOUND, "not_found", message);
        }
        if (message.contains("proposer cannot confirm")) {
          return ApiException.forbidden("SELF_CONFIRMATION_NOT_ALLOWED", message);
        }
        if (message.contains("not permitted to confirm")
            || message.contains("not an active member")
            || message.contains("actor context mismatch")) {
          return ApiException.forbidden("FORBIDDEN", message);
        }
        if (message.contains("already linked")) {
          return new ApiException(HttpStatus.CONFLICT, "transition_not_allowed", message);
        }
        if (message.contains("different vendor")
            || message.contains("document is not Ready")
            || message.contains("verification note is required")
            || message.contains("end reason is required")
            || message.contains("not an active capture path")) {
          return ApiException.validation(message);
        }
      }
    }
    return ApiException.validation("the request violates a data constraint");
  }

  private static @Nullable PSQLException findPostgresError(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof PSQLException pg) {
        return pg;
      }
      current = current.getCause();
    }
    return null;
  }
}
