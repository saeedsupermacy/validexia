package com.validexia.tenantdeletion.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.tenantdeletion.application.TenantDeletionService;
import com.validexia.tenantdeletion.application.TenantDeletionService.Deletion;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant deletion lifecycle endpoints (M3.56). Owner-only, enforced in the database; foreign,
 * member, and admin callers get an indistinguishable 404. During the 30-day grace period only these
 * endpoints and owner data export remain reachable for the tenant.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/deletion-requests")
public class TenantDeletionController {

  public record DeletionRequestBody(@Nullable String confirmationName, @Nullable String reason) {}

  public record DeletionResponse(
      UUID requestId,
      UUID tenantId,
      String status,
      Instant requestedAt,
      Instant purgeAfter,
      @Nullable Instant cancelledAt,
      String exportReminder) {}

  private final TenantDeletionService deletions;

  public TenantDeletionController(TenantDeletionService deletions) {
    this.deletions = deletions;
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public DeletionResponse request(
      @PathVariable UUID tenantId, @RequestBody DeletionRequestBody body) {
    Deletion deletion =
        deletions.request(
            RequestContext.require(), tenantId, body.confirmationName(), body.reason());
    return toResponse(deletion);
  }

  @GetMapping
  public DeletionResponse status(@PathVariable UUID tenantId) {
    return deletions
        .status(RequestContext.require(), tenantId)
        .map(TenantDeletionController::toResponse)
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "DELETION_NOT_FOUND",
                    "no deletion request for this tenant"));
  }

  @PostMapping("/cancel")
  public DeletionResponse cancel(@PathVariable UUID tenantId) {
    return toResponse(deletions.cancel(RequestContext.require(), tenantId));
  }

  private static DeletionResponse toResponse(Deletion deletion) {
    String reminder =
        "PENDING".equals(deletion.status())
            ? "Export your data before "
                + deletion.purgeAfter()
                + " via GET /api/v1/tenant-data-export; after that time the workspace and its"
                + " documents are permanently deleted. You may cancel deletion until then."
            : "No deletion is pending for this workspace.";
    return new DeletionResponse(
        deletion.requestId(),
        deletion.tenantId(),
        deletion.status(),
        deletion.requestedAt(),
        deletion.purgeAfter(),
        deletion.cancelledAt(),
        reminder);
  }
}
