package com.validexia.identity.api;

import com.validexia.identity.application.SessionService;
import com.validexia.identity.application.SessionService.Membership;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Session + tenant-selection endpoints (M02-1 v2.6 §5). */
@RestController
@RequestMapping("/api/v1")
public class SessionController {

  public record UserView(UUID id, String subject) {}

  public record MembershipDto(
      UUID tenantId,
      String tenantName,
      String role,
      String status,
      String tenantStatus,
      boolean deletionPending) {}

  public record SessionResponse(
      UserView user, List<MembershipDto> memberships, @Nullable UUID activeTenantId) {}

  public record ActiveTenantRequest(@Nullable UUID tenantId) {}

  public record ActiveTenantResponse(UUID tenantId, String tenantName, String role) {}

  public record BootstrapTenantRequest(@Nullable String name) {}

  public record BootstrapTenantResponse(
      UUID tenantId, String tenantName, String role, String status, boolean created) {}

  private final SessionService sessions;

  public SessionController(SessionService sessions) {
    this.sessions = sessions;
  }

  @GetMapping("/session")
  public SessionResponse session() {
    RequestContext.Context context = RequestContext.require();
    List<MembershipDto> memberships =
        sessions.memberships(context.subject()).stream().map(SessionController::toDto).toList();
    return new SessionResponse(
        new UserView(context.userId(), context.subject()), memberships, context.tenantId());
  }

  /**
   * Validates the requested tenant selection against the caller's memberships. Selection is
   * per-request and stateless (the client sends {@code X-Tenant-Id} on subsequent calls); this
   * endpoint exists so the client can establish and audit the choice.
   */
  @PostMapping("/session/active-tenant")
  public ActiveTenantResponse selectActiveTenant(@RequestBody ActiveTenantRequest request) {
    if (request.tenantId() == null) {
      throw ApiException.validation("tenantId is required");
    }
    RequestContext.Context context = RequestContext.require();
    Membership membership =
        sessions
            .activeMembership(context.subject(), request.tenantId())
            .orElseThrow(
                () ->
                    ApiException.forbidden(
                        "TENANT_ACCESS_DENIED", "Not an active member of the selected tenant"));
    sessions.recordTenantContextEstablished(membership, context);
    return new ActiveTenantResponse(
        membership.tenantId(), membership.tenantName(), membership.role());
  }

  /**
   * Explicit first-workspace creation (M3.39): an authenticated user creates their one bootstrap
   * tenant and becomes its owner, atomically and audit-logged. A repeat call returns the existing
   * bootstrap tenant with {@code created=false} (200 instead of 201) and creates nothing. This is
   * the only tenant-creation path; GET /session never auto-creates, and no request field can name
   * another user or tenant — the subject comes from the verified token alone.
   */
  @PostMapping("/tenants/bootstrap")
  public ResponseEntity<BootstrapTenantResponse> bootstrapTenant(
      @RequestBody BootstrapTenantRequest request) {
    RequestContext.Context context = RequestContext.require();
    SessionService.Bootstrap bootstrap = sessions.bootstrapTenant(context, request.name());
    if (!"active".equals(bootstrap.tenantStatus())) {
      throw ApiException.forbidden(
          "TENANT_NOT_ACTIVE", "Your workspace is not active; contact support");
    }
    return ResponseEntity.status(bootstrap.created() ? HttpStatus.CREATED : HttpStatus.OK)
        .body(
            new BootstrapTenantResponse(
                bootstrap.tenantId(),
                bootstrap.tenantName(),
                bootstrap.role(),
                bootstrap.tenantStatus(),
                bootstrap.created()));
  }

  private static MembershipDto toDto(Membership membership) {
    return new MembershipDto(
        membership.tenantId(),
        membership.tenantName(),
        membership.role(),
        membership.status(),
        membership.tenantStatus(),
        membership.deletionPending());
  }
}
