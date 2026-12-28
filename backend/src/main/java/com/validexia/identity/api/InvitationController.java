package com.validexia.identity.api;

import com.validexia.identity.application.InvitationService;
import com.validexia.identity.application.InvitationService.Acceptance;
import com.validexia.identity.application.InvitationService.Invitation;
import com.validexia.platform.security.RequestContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant member invitations (M3.42). Subject-bound only: the owner names an exact Clerk subject,
 * and only that independently authenticated subject can accept. No email, no bearer token, and the
 * invitation id alone grants nothing. Create/list/revoke are active-owner only (enforced again in
 * the database); foreign or non-owner access is an indistinguishable 404.
 */
@RestController
@RequestMapping("/api/v1")
public class InvitationController {

  public record CreateInvitationRequest(@Nullable String inviteeSubject) {}

  public record InvitationDto(
      UUID invitationId,
      UUID tenantId,
      String inviteeSubject,
      String role,
      String state,
      Instant createdAt,
      Instant expiresAt) {}

  public record AcceptInvitationResponse(
      UUID invitationId, UUID tenantId, String role, boolean newlyCreated) {}

  private final InvitationService invitations;

  public InvitationController(InvitationService invitations) {
    this.invitations = invitations;
  }

  @PostMapping("/tenants/{tenantId}/invitations")
  public ResponseEntity<InvitationDto> create(
      @PathVariable UUID tenantId, @RequestBody CreateInvitationRequest request) {
    Invitation invitation =
        invitations.create(RequestContext.require(), tenantId, request.inviteeSubject());
    return ResponseEntity.status(HttpStatus.CREATED).body(toDto(invitation));
  }

  @GetMapping("/tenants/{tenantId}/invitations")
  public List<InvitationDto> list(@PathVariable UUID tenantId) {
    return invitations.list(RequestContext.require(), tenantId).stream()
        .map(InvitationController::toDto)
        .toList();
  }

  @DeleteMapping("/tenants/{tenantId}/invitations/{invitationId}")
  public InvitationDto revoke(@PathVariable UUID tenantId, @PathVariable UUID invitationId) {
    return toDto(invitations.revoke(RequestContext.require(), tenantId, invitationId));
  }

  /**
   * Accepts as the verified token subject alone; any request body is ignored by design (there is
   * deliberately no body parameter), so a caller can never name another identity.
   */
  @PostMapping("/invitations/{invitationId}/accept")
  public AcceptInvitationResponse accept(@PathVariable UUID invitationId) {
    Acceptance acceptance = invitations.accept(RequestContext.require(), invitationId);
    return new AcceptInvitationResponse(
        acceptance.invitationId(),
        acceptance.tenantId(),
        acceptance.role(),
        acceptance.newlyCreated());
  }

  private static InvitationDto toDto(Invitation invitation) {
    return new InvitationDto(
        invitation.invitationId(),
        invitation.tenantId(),
        invitation.inviteeSubject(),
        invitation.role(),
        invitation.state(),
        invitation.createdAt(),
        invitation.expiresAt());
  }
}
