package com.validexia.arrangements.api;

import com.validexia.arrangements.application.ArrangementData;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Arrangement register endpoints (migration V18). Everything is scoped to the caller's per-request
 * tenant (the {@code X-Tenant-Id} header, verified by the authentication filter); there is no
 * cross-tenant view and no delete: ending an arrangement is a lifecycle status, so the register
 * keeps its history. Materiality is the firm's own recorded determination — the API accepts and
 * stores it, and never computes it.
 */
@RestController
@RequestMapping("/api/v1/arrangements")
public class ArrangementController {

  private static final Set<String> MATERIALITIES = Set.of("Material", "Not Material");
  private static final Set<String> STATUSES = Set.of("Active", "Ended");

  public record ArrangementCreateRequest(
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      @Nullable String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {}

  /**
   * Full-replace update body. {@code materiality} and {@code status} are required here: a replace
   * that omits them is a client error, not a silent reset of the firm's recorded determination or
   * the arrangement's lifecycle.
   */
  public record ArrangementUpdateRequest(
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {}

  public record ArrangementView(
      UUID id,
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate,
      String createdAt,
      String updatedAt) {}

  private final ArrangementService arrangements;

  public ArrangementController(ArrangementService arrangements) {
    this.arrangements = arrangements;
  }

  @PostMapping
  public ArrangementView createArrangement(@RequestBody ArrangementCreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateFields(
        request.vendorId(),
        request.serviceName(),
        request.materiality(),
        request.status(),
        request.startDate(),
        request.endDate(),
        false);
    UUID id;
    try {
      id =
          arrangements.createArrangement(
              tenantId,
              context.userId(),
              request.vendorId(),
              request.serviceName(),
              request.businessFunction(),
              request.description(),
              request.materiality(),
              request.materialityBasis(),
              request.ownerUserId(),
              request.status(),
              request.startDate(),
              request.endDate());
    } catch (DataIntegrityViolationException e) {
      throw integrityViolation(e);
    }
    return toView(requireArrangement(tenantId, context.userId(), id));
  }

  @GetMapping
  public List<ArrangementView> listArrangements() {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return arrangements.listArrangements(tenantId, context.userId()).stream()
        .map(ArrangementController::toView)
        .toList();
  }

  @GetMapping("/{arrangementId}")
  public ArrangementView getArrangement(@PathVariable UUID arrangementId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return toView(requireArrangement(tenantId, context.userId(), arrangementId));
  }

  @PutMapping("/{arrangementId}")
  public ArrangementView updateArrangement(
      @PathVariable UUID arrangementId, @RequestBody ArrangementUpdateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateFields(
        request.vendorId(),
        request.serviceName(),
        request.materiality(),
        request.status(),
        request.startDate(),
        request.endDate(),
        true);
    boolean updated;
    try {
      updated =
          arrangements.updateArrangement(
              tenantId,
              context.userId(),
              arrangementId,
              request.vendorId(),
              request.serviceName(),
              request.businessFunction(),
              request.description(),
              request.materiality(),
              request.materialityBasis(),
              request.ownerUserId(),
              request.status(),
              request.startDate(),
              request.endDate());
    } catch (DataIntegrityViolationException e) {
      throw integrityViolation(e);
    }
    if (!updated) {
      throw notFound(arrangementId);
    }
    return toView(requireArrangement(tenantId, context.userId(), arrangementId));
  }

  /**
   * Field validation shared by create and update, so routine client mistakes are 400s with an
   * accurate message instead of database errors. {@code statusRequired} is true for the
   * full-replace update and false for create (the database defaults a missing status to Active).
   * Materiality is required on both: there is no safe default for a firm's determination.
   */
  private static void validateFields(
      @Nullable UUID vendorId,
      @Nullable String serviceName,
      @Nullable String materiality,
      @Nullable String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate,
      boolean statusRequired) {
    if (vendorId == null) {
      throw ApiException.validation("vendorId is required");
    }
    if (serviceName == null || serviceName.isBlank()) {
      throw ApiException.validation("serviceName is required");
    }
    if (materiality == null || materiality.isBlank()) {
      throw ApiException.validation("materiality is required");
    }
    if (!MATERIALITIES.contains(materiality)) {
      throw ApiException.validation("materiality must be one of Material, Not Material");
    }
    if (status == null) {
      if (statusRequired) {
        throw ApiException.validation("status is required");
      }
    } else if (!STATUSES.contains(status)) {
      throw ApiException.validation("status must be one of Active, Ended");
    }
    if (startDate != null && endDate != null && endDate.isBefore(startDate)) {
      throw ApiException.validation("endDate must not be before startDate");
    }
  }

  /**
   * Maps a database integrity failure onto an accurate 400. The PostgreSQL server error in the
   * cause chain names the violated constraint, and each known constraint gets its own message — a
   * client is never told "vendor does not belong to this tenant" for an unrelated problem. The
   * owner-membership failure raised by the V18 functions carries no constraint name, so it is
   * recognised by its message text. Anything unrecognised still maps to a generic (but accurate)
   * constraint message: client data must never surface as a 500.
   */
  private static ApiException integrityViolation(DataIntegrityViolationException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        String message =
            switch (constraint == null ? "" : constraint) {
              case "third_party_arrangements_tenant_id_vendor_id_fkey" ->
                  "vendorId does not belong to this tenant";
              case "third_party_arrangements_materiality_check" ->
                  "materiality must be one of Material, Not Material";
              case "third_party_arrangements_status_check" -> "status must be one of Active, Ended";
              case "third_party_arrangements_check" -> "endDate must not be before startDate";
              case "third_party_arrangements_owner_user_id_fkey" ->
                  "ownerUserId does not reference an existing user";
              default -> null;
            };
        if (message != null) {
          return ApiException.validation(message);
        }
        String serverMessage = serverError.getMessage();
        if (serverMessage != null
            && serverMessage.contains("owner is not a member of the tenant")) {
          return ApiException.validation("owner is not a member of the tenant");
        }
        if (serverMessage != null
            && serverMessage.contains(
                "arrangement has fourth-party associations for a different vendor")) {
          return ApiException.validation(
              "vendor cannot change while fourth-party associations link this arrangement to"
                  + " another vendor's relationships");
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

  private ArrangementData requireArrangement(UUID tenantId, UUID userId, UUID arrangementId) {
    return arrangements
        .getArrangement(tenantId, userId, arrangementId)
        .orElseThrow(() -> notFound(arrangementId));
  }

  private static ApiException notFound(UUID arrangementId) {
    return new ApiException(
        HttpStatus.NOT_FOUND, "arrangement_not_found", "No arrangement " + arrangementId);
  }

  private static ArrangementView toView(ArrangementData arrangement) {
    return new ArrangementView(
        arrangement.id(),
        arrangement.vendorId(),
        arrangement.serviceName(),
        arrangement.businessFunction(),
        arrangement.description(),
        arrangement.materiality(),
        arrangement.materialityBasis(),
        arrangement.ownerUserId(),
        arrangement.status(),
        arrangement.startDate(),
        arrangement.endDate(),
        arrangement.createdAt().toString(),
        arrangement.updatedAt().toString());
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for arrangement endpoints");
    }
    return context.tenantId();
  }
}
