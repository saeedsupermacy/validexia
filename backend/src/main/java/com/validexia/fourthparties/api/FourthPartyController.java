package com.validexia.fourthparties.api;

import com.validexia.fourthparties.application.FourthPartyData;
import com.validexia.fourthparties.application.FourthPartyService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Fourth-party relationship intelligence endpoints (migration V21, M3.7). Three separate claims —
 * entity, vendor relationship, arrangement association — each born UNVERIFIED and confirmed only by
 * an owner/admin other than the proposer, with a mandatory verification note. Legacy
 * dependent-system names stay untouched; promotion is an explicit human action. No delete:
 * REVOKED/ENDED are terminal lifecycle states so history is preserved. Everything is scoped to the
 * caller's per-request tenant; cross-tenant ids are not found.
 */
@RestController
@RequestMapping("/api/v1/fourth-parties")
public class FourthPartyController {

  private static final Set<String> PARTY_TYPES =
      Set.of(
          "SUBPROCESSOR",
          "DATA_PROCESSOR",
          "CLOUD_INFRASTRUCTURE_PROVIDER",
          "SAAS_TECHNOLOGY_PROVIDER",
          "PROFESSIONAL_SERVICES_PROVIDER",
          "OTHER");
  private static final Set<String> RELATIONSHIP_TYPES =
      Set.of(
          "SUBCONTRACTOR",
          "SUBPROCESSOR",
          "SERVICE_PROVIDER",
          "TECHNOLOGY_PROVIDER",
          "INFRASTRUCTURE_PROVIDER",
          "OTHER");
  private static final Set<String> SOURCE_KINDS = Set.of("CUSTOMER_ENTERED", "VENDOR_PROVIDED");
  private static final Set<String> STATUSES = Set.of("UNVERIFIED", "CONFIRMED", "REVOKED", "ENDED");

  public record EntityRequest(String name, String partyType, @Nullable String description) {}

  public record EntityView(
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

  public record RelationshipCreateRequest(
      UUID vendorId,
      UUID fourthPartyId,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency,
      @Nullable String sourceKind,
      @Nullable String sourceReference) {}

  public record RelationshipUpdateRequest(
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable String dataHandled,
      @Nullable String residency) {}

  public record RelationshipView(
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

  public record AssociationCreateRequest(UUID vendorFourthPartyId, UUID arrangementId) {}

  public record AssociationView(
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

  public record ConfirmRequest(String verificationNote) {}

  public record EndRequest(String reason) {}

  public record EvidenceLinkRequest(UUID documentId) {}

  public record EvidenceLinkView(
      UUID id,
      UUID parentId,
      UUID documentId,
      UUID linkedByUserId,
      Instant createdAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt,
      boolean active) {}

  public record PromoteRequest(
      UUID dependentSystemId,
      String name,
      String partyType,
      @Nullable String description,
      String relationshipType,
      @Nullable String relationshipExplanation,
      @Nullable UUID existingFourthPartyId) {}

  public record PromotionView(UUID fourthPartyId, UUID relationshipId, boolean created) {}

  public record DetailView(
      EntityView entity,
      List<RelationshipView> relationships,
      List<AssociationView> associations) {}

  private final FourthPartyService fourthParties;

  public FourthPartyController(FourthPartyService fourthParties) {
    this.fourthParties = fourthParties;
  }

  // -- Overview + promotion ---------------------------------------------------

  @GetMapping("/overview")
  public FourthPartyData.Overview overview() {
    RequestContext.Context context = RequestContext.require();
    return fourthParties.overview(requireTenant(context), context.userId());
  }

  @PostMapping("/promote-dependent-system")
  public PromotionView promote(@RequestBody PromoteRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.dependentSystemId() == null) {
      throw ApiException.validation("dependentSystemId is required");
    }
    if (request.existingFourthPartyId() == null) {
      validateEntityFields(request.name(), request.partyType(), request.description());
    }
    validateRelationshipType(request.relationshipType(), request.relationshipExplanation());
    FourthPartyData.Promotion promotion =
        fourthParties.promoteDependentSystem(
            tenantId,
            context.userId(),
            request.dependentSystemId(),
            request.name(),
            request.partyType(),
            request.description(),
            request.relationshipType(),
            request.relationshipExplanation(),
            request.existingFourthPartyId());
    return new PromotionView(
        promotion.fourthPartyId(), promotion.relationshipId(), promotion.created());
  }

  // -- Entity -------------------------------------------------------------------

  @PostMapping
  public EntityView createEntity(@RequestBody EntityRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateEntityFields(request.name(), request.partyType(), request.description());
    UUID id =
        fourthParties.createFourthParty(
            tenantId, context.userId(), request.name(), request.partyType(), request.description());
    return toView(requireEntity(tenantId, context.userId(), id));
  }

  @GetMapping
  public List<EntityView> listEntities(
      @RequestParam(required = false) @Nullable String partyType,
      @RequestParam(required = false) @Nullable Integer limit,
      @RequestParam(required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (partyType != null && !PARTY_TYPES.contains(partyType)) {
      throw ApiException.validation("partyType is not a known fourth-party type");
    }
    return fourthParties
        .listFourthParties(
            tenantId, context.userId(), partyType, pageLimit(limit), pageOffset(offset))
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  @GetMapping("/{fourthPartyId}")
  public DetailView entityDetail(@PathVariable UUID fourthPartyId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    FourthPartyData.Detail detail =
        fourthParties
            .detail(tenantId, context.userId(), fourthPartyId)
            .orElseThrow(() -> notFound("fourth_party_not_found", fourthPartyId));
    return new DetailView(
        toView(detail.entity()),
        detail.relationships().stream().map(FourthPartyController::toView).toList(),
        detail.associations().stream().map(FourthPartyController::toView).toList());
  }

  @PatchMapping("/{fourthPartyId}")
  public EntityView updateEntity(
      @PathVariable UUID fourthPartyId, @RequestBody EntityRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateEntityFields(request.name(), request.partyType(), request.description());
    fourthParties.updateFourthParty(
        tenantId,
        context.userId(),
        fourthPartyId,
        request.name(),
        request.partyType(),
        request.description());
    return toView(requireEntity(tenantId, context.userId(), fourthPartyId));
  }

  @PostMapping("/{fourthPartyId}/confirm")
  public EntityView confirmEntity(
      @PathVariable UUID fourthPartyId, @RequestBody ConfirmRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.confirmFourthParty(
        tenantId,
        context.userId(),
        context.tenantRole(),
        fourthPartyId,
        requireNote(request.verificationNote()));
    return toView(requireEntity(tenantId, context.userId(), fourthPartyId));
  }

  @PostMapping("/{fourthPartyId}/revoke")
  public EntityView revokeEntity(
      @PathVariable UUID fourthPartyId, @RequestBody EndRequest request) {
    return endEntity(fourthPartyId, "REVOKED", request);
  }

  @PostMapping("/{fourthPartyId}/end")
  public EntityView endEntityEndpoint(
      @PathVariable UUID fourthPartyId, @RequestBody EndRequest request) {
    return endEntity(fourthPartyId, "ENDED", request);
  }

  private EntityView endEntity(UUID fourthPartyId, String newStatus, EndRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.endFourthParty(
        tenantId, context.userId(), fourthPartyId, newStatus, requireReason(request.reason()));
    return toView(requireEntity(tenantId, context.userId(), fourthPartyId));
  }

  // -- Vendor relationships -------------------------------------------------------

  @PostMapping("/vendor-relationships")
  public RelationshipView createRelationship(@RequestBody RelationshipCreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.vendorId() == null) {
      throw ApiException.validation("vendorId is required");
    }
    if (request.fourthPartyId() == null) {
      throw ApiException.validation("fourthPartyId is required");
    }
    validateRelationshipType(request.relationshipType(), request.relationshipExplanation());
    String sourceKind = request.sourceKind() == null ? "CUSTOMER_ENTERED" : request.sourceKind();
    if (!SOURCE_KINDS.contains(sourceKind)) {
      throw ApiException.validation(
          "sourceKind must be CUSTOMER_ENTERED or VENDOR_PROVIDED in this slice");
    }
    UUID id =
        fourthParties.createVendorRelationship(
            tenantId,
            context.userId(),
            request.vendorId(),
            request.fourthPartyId(),
            request.relationshipType(),
            request.relationshipExplanation(),
            request.dataHandled(),
            request.residency(),
            sourceKind,
            request.sourceReference());
    return toView(requireRelationship(tenantId, context.userId(), id));
  }

  @GetMapping("/vendor-relationships")
  public List<RelationshipView> listRelationships(
      @RequestParam(required = false) @Nullable UUID vendorId,
      @RequestParam(required = false) @Nullable UUID fourthPartyId,
      @RequestParam(required = false) @Nullable String status,
      @RequestParam(required = false) @Nullable Integer limit,
      @RequestParam(required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateStatus(status);
    return fourthParties
        .listVendorRelationships(
            tenantId,
            context.userId(),
            vendorId,
            fourthPartyId,
            status,
            pageLimit(limit),
            pageOffset(offset))
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  @GetMapping("/vendor-relationships/{relationshipId}")
  public RelationshipView getRelationship(@PathVariable UUID relationshipId) {
    RequestContext.Context context = RequestContext.require();
    return toView(requireRelationship(requireTenant(context), context.userId(), relationshipId));
  }

  @PatchMapping("/vendor-relationships/{relationshipId}")
  public RelationshipView updateRelationship(
      @PathVariable UUID relationshipId, @RequestBody RelationshipUpdateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateRelationshipType(request.relationshipType(), request.relationshipExplanation());
    fourthParties.updateVendorRelationship(
        tenantId,
        context.userId(),
        relationshipId,
        request.relationshipType(),
        request.relationshipExplanation(),
        request.dataHandled(),
        request.residency());
    return toView(requireRelationship(tenantId, context.userId(), relationshipId));
  }

  @PostMapping("/vendor-relationships/{relationshipId}/confirm")
  public RelationshipView confirmRelationship(
      @PathVariable UUID relationshipId, @RequestBody ConfirmRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.confirmVendorRelationship(
        tenantId,
        context.userId(),
        context.tenantRole(),
        relationshipId,
        requireNote(request.verificationNote()));
    return toView(requireRelationship(tenantId, context.userId(), relationshipId));
  }

  @PostMapping("/vendor-relationships/{relationshipId}/revoke")
  public RelationshipView revokeRelationship(
      @PathVariable UUID relationshipId, @RequestBody EndRequest request) {
    return endRelationship(relationshipId, "REVOKED", request);
  }

  @PostMapping("/vendor-relationships/{relationshipId}/end")
  public RelationshipView endRelationshipEndpoint(
      @PathVariable UUID relationshipId, @RequestBody EndRequest request) {
    return endRelationship(relationshipId, "ENDED", request);
  }

  private RelationshipView endRelationship(
      UUID relationshipId, String newStatus, EndRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.endVendorRelationship(
        tenantId, context.userId(), relationshipId, newStatus, requireReason(request.reason()));
    return toView(requireRelationship(tenantId, context.userId(), relationshipId));
  }

  @GetMapping("/vendor-relationships/{relationshipId}/evidence")
  public List<EvidenceLinkView> listRelationshipEvidence(@PathVariable UUID relationshipId) {
    RequestContext.Context context = RequestContext.require();
    return fourthParties
        .listVendorRelationshipEvidence(requireTenant(context), context.userId(), relationshipId)
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  @PostMapping("/vendor-relationships/{relationshipId}/evidence")
  public EvidenceLinkView linkRelationshipEvidence(
      @PathVariable UUID relationshipId, @RequestBody EvidenceLinkRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    UUID documentId = requireDocumentId(request);
    UUID linkId =
        fourthParties.linkVendorRelationshipEvidence(
            tenantId, context.userId(), relationshipId, documentId);
    return fourthParties
        .listVendorRelationshipEvidence(tenantId, context.userId(), relationshipId)
        .stream()
        .filter(link -> link.id().equals(linkId))
        .map(FourthPartyController::toView)
        .findFirst()
        .orElseThrow();
  }

  @PostMapping("/vendor-relationships/{relationshipId}/evidence/{linkId}/unlink")
  public List<EvidenceLinkView> unlinkRelationshipEvidence(
      @PathVariable UUID relationshipId, @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.unlinkVendorRelationshipEvidence(
        tenantId, context.userId(), relationshipId, linkId);
    return fourthParties
        .listVendorRelationshipEvidence(tenantId, context.userId(), relationshipId)
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  // -- Arrangement associations -----------------------------------------------------

  @PostMapping("/arrangement-associations")
  public AssociationView createAssociation(@RequestBody AssociationCreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.vendorFourthPartyId() == null) {
      throw ApiException.validation("vendorFourthPartyId is required");
    }
    if (request.arrangementId() == null) {
      throw ApiException.validation("arrangementId is required");
    }
    UUID id =
        fourthParties.createArrangementAssociation(
            tenantId, context.userId(), request.vendorFourthPartyId(), request.arrangementId());
    return toView(requireAssociation(tenantId, context.userId(), id));
  }

  @GetMapping("/arrangement-associations")
  public List<AssociationView> listAssociations(
      @RequestParam(required = false) @Nullable UUID arrangementId,
      @RequestParam(required = false) @Nullable UUID vendorFourthPartyId,
      @RequestParam(required = false) @Nullable String status,
      @RequestParam(required = false) @Nullable Integer limit,
      @RequestParam(required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateStatus(status);
    return fourthParties
        .listArrangementAssociations(
            tenantId,
            context.userId(),
            arrangementId,
            vendorFourthPartyId,
            status,
            pageLimit(limit),
            pageOffset(offset))
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  @GetMapping("/arrangement-associations/{associationId}")
  public AssociationView getAssociation(@PathVariable UUID associationId) {
    RequestContext.Context context = RequestContext.require();
    return toView(requireAssociation(requireTenant(context), context.userId(), associationId));
  }

  @PostMapping("/arrangement-associations/{associationId}/confirm")
  public AssociationView confirmAssociation(
      @PathVariable UUID associationId, @RequestBody ConfirmRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.confirmArrangementAssociation(
        tenantId,
        context.userId(),
        context.tenantRole(),
        associationId,
        requireNote(request.verificationNote()));
    return toView(requireAssociation(tenantId, context.userId(), associationId));
  }

  @PostMapping("/arrangement-associations/{associationId}/revoke")
  public AssociationView revokeAssociation(
      @PathVariable UUID associationId, @RequestBody EndRequest request) {
    return endAssociation(associationId, "REVOKED", request);
  }

  @PostMapping("/arrangement-associations/{associationId}/end")
  public AssociationView endAssociationEndpoint(
      @PathVariable UUID associationId, @RequestBody EndRequest request) {
    return endAssociation(associationId, "ENDED", request);
  }

  private AssociationView endAssociation(UUID associationId, String newStatus, EndRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.endArrangementAssociation(
        tenantId, context.userId(), associationId, newStatus, requireReason(request.reason()));
    return toView(requireAssociation(tenantId, context.userId(), associationId));
  }

  @GetMapping("/arrangement-associations/{associationId}/evidence")
  public List<EvidenceLinkView> listAssociationEvidence(@PathVariable UUID associationId) {
    RequestContext.Context context = RequestContext.require();
    return fourthParties
        .listArrangementAssociationEvidence(requireTenant(context), context.userId(), associationId)
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  @PostMapping("/arrangement-associations/{associationId}/evidence")
  public EvidenceLinkView linkAssociationEvidence(
      @PathVariable UUID associationId, @RequestBody EvidenceLinkRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    UUID documentId = requireDocumentId(request);
    UUID linkId =
        fourthParties.linkArrangementAssociationEvidence(
            tenantId, context.userId(), associationId, documentId);
    return fourthParties
        .listArrangementAssociationEvidence(tenantId, context.userId(), associationId)
        .stream()
        .filter(link -> link.id().equals(linkId))
        .map(FourthPartyController::toView)
        .findFirst()
        .orElseThrow();
  }

  @PostMapping("/arrangement-associations/{associationId}/evidence/{linkId}/unlink")
  public List<EvidenceLinkView> unlinkAssociationEvidence(
      @PathVariable UUID associationId, @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    fourthParties.unlinkArrangementAssociationEvidence(
        tenantId, context.userId(), associationId, linkId);
    return fourthParties
        .listArrangementAssociationEvidence(tenantId, context.userId(), associationId)
        .stream()
        .map(FourthPartyController::toView)
        .toList();
  }

  // -- Validation + views --------------------------------------------------------------

  private static void validateEntityFields(
      @Nullable String name, @Nullable String partyType, @Nullable String description) {
    if (name == null || name.isBlank()) {
      throw ApiException.validation("name is required");
    }
    if (partyType == null || !PARTY_TYPES.contains(partyType)) {
      throw ApiException.validation("partyType must be a known fourth-party type");
    }
    if ("OTHER".equals(partyType) && (description == null || description.isBlank())) {
      throw ApiException.validation("description is required when partyType is OTHER");
    }
  }

  private static void validateRelationshipType(
      @Nullable String relationshipType, @Nullable String explanation) {
    if (relationshipType == null || !RELATIONSHIP_TYPES.contains(relationshipType)) {
      throw ApiException.validation("relationshipType must be a known relationship type");
    }
    if ("OTHER".equals(relationshipType) && (explanation == null || explanation.isBlank())) {
      throw ApiException.validation(
          "relationshipExplanation is required when relationshipType is OTHER");
    }
  }

  private static void validateStatus(@Nullable String status) {
    if (status != null && !STATUSES.contains(status)) {
      throw ApiException.validation("status must be UNVERIFIED, CONFIRMED, REVOKED or ENDED");
    }
  }

  private static String requireNote(@Nullable String note) {
    if (note == null || note.isBlank()) {
      throw ApiException.validation("verificationNote is required to confirm");
    }
    return note;
  }

  private static String requireReason(@Nullable String reason) {
    if (reason == null || reason.isBlank()) {
      throw ApiException.validation("reason is required");
    }
    return reason;
  }

  private static UUID requireDocumentId(EvidenceLinkRequest request) {
    if (request.documentId() == null) {
      throw ApiException.validation("documentId is required");
    }
    return request.documentId();
  }

  private static int pageLimit(@Nullable Integer limit) {
    if (limit == null) {
      return 100;
    }
    if (limit < 1 || limit > 500) {
      throw ApiException.validation("limit must be between 1 and 500");
    }
    return limit;
  }

  private static int pageOffset(@Nullable Integer offset) {
    if (offset == null) {
      return 0;
    }
    if (offset < 0) {
      throw ApiException.validation("offset must not be negative");
    }
    return offset;
  }

  private FourthPartyData.Entity requireEntity(UUID tenantId, UUID userId, UUID id) {
    return fourthParties
        .getFourthParty(tenantId, userId, id)
        .orElseThrow(() -> notFound("fourth_party_not_found", id));
  }

  private FourthPartyData.VendorRelationship requireRelationship(
      UUID tenantId, UUID userId, UUID id) {
    return fourthParties
        .getVendorRelationship(tenantId, userId, id)
        .orElseThrow(() -> notFound("vendor_fourth_party_not_found", id));
  }

  private FourthPartyData.ArrangementAssociation requireAssociation(
      UUID tenantId, UUID userId, UUID id) {
    return fourthParties
        .getArrangementAssociation(tenantId, userId, id)
        .orElseThrow(() -> notFound("arrangement_fourth_party_not_found", id));
  }

  private static ApiException notFound(String code, UUID id) {
    return new ApiException(HttpStatus.NOT_FOUND, code, "No record " + id);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for fourth-party endpoints");
    }
    return context.tenantId();
  }

  private static EntityView toView(FourthPartyData.Entity entity) {
    return new EntityView(
        entity.id(),
        entity.name(),
        entity.partyType(),
        entity.description(),
        entity.status(),
        entity.createdByUserId(),
        entity.verifiedByUserId(),
        entity.verifiedAt(),
        entity.verificationNote(),
        entity.endedByUserId(),
        entity.endedAt(),
        entity.endReason(),
        entity.createdAt(),
        entity.updatedAt());
  }

  private static RelationshipView toView(FourthPartyData.VendorRelationship relationship) {
    return new RelationshipView(
        relationship.id(),
        relationship.vendorId(),
        relationship.vendorName(),
        relationship.fourthPartyId(),
        relationship.fourthPartyName(),
        relationship.relationshipType(),
        relationship.relationshipExplanation(),
        relationship.dataHandled(),
        relationship.residency(),
        relationship.status(),
        relationship.fourthPartyStatus(),
        relationship.sourceKind(),
        relationship.sourceReference(),
        relationship.sourceDependentSystemId(),
        relationship.createdByUserId(),
        relationship.verifiedByUserId(),
        relationship.verifiedAt(),
        relationship.verificationNote(),
        relationship.endedByUserId(),
        relationship.endedAt(),
        relationship.endReason(),
        relationship.createdAt(),
        relationship.updatedAt());
  }

  private static AssociationView toView(FourthPartyData.ArrangementAssociation association) {
    return new AssociationView(
        association.id(),
        association.vendorFourthPartyId(),
        association.arrangementId(),
        association.arrangementServiceName(),
        association.arrangementMateriality(),
        association.vendorId(),
        association.fourthPartyId(),
        association.fourthPartyName(),
        association.relationshipStatus(),
        association.status(),
        association.createdByUserId(),
        association.verifiedByUserId(),
        association.verifiedAt(),
        association.verificationNote(),
        association.endedByUserId(),
        association.endedAt(),
        association.endReason(),
        association.createdAt(),
        association.updatedAt());
  }

  private static EvidenceLinkView toView(FourthPartyData.EvidenceLink link) {
    return new EvidenceLinkView(
        link.id(),
        link.parentId(),
        link.documentId(),
        link.linkedByUserId(),
        link.createdAt(),
        link.unlinkedByUserId(),
        link.unlinkedAt(),
        link.active());
  }
}
