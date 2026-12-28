package com.validexia.identity.api;

import com.validexia.identity.application.MembershipAdminService;
import com.validexia.identity.application.MembershipAdminService.Member;
import com.validexia.identity.application.MembershipAdminService.MemberChange;
import com.validexia.identity.application.MembershipAdminService.MemberRemoval;
import com.validexia.platform.security.RequestContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Membership administration (M3.43). Active-owner only, enforced again in the database;
 * admin/member/suspended/foreign access is an indistinguishable 404. An owner can never demote,
 * suspend, or remove themselves, and the last active owner can never be demoted, suspended, or
 * removed. Removal deletes only the membership and revokes pending invitations for the subject.
 */
@RestController
@RequestMapping("/api/v1")
public class MembershipAdminController {

  public record MemberDto(
      UUID membershipId,
      UUID userId,
      String subject,
      String role,
      String status,
      Instant joinedAt,
      boolean self,
      boolean bootstrapOwner) {}

  public record ChangeRoleRequest(@Nullable String role) {}

  public record MemberChangeDto(
      UUID membershipId, UUID userId, String role, String status, boolean changed) {}

  public record MemberRemovalDto(
      UUID membershipId,
      UUID userId,
      String previousRole,
      String previousStatus,
      int revokedPendingInvitations) {}

  private final MembershipAdminService members;

  public MembershipAdminController(MembershipAdminService members) {
    this.members = members;
  }

  @GetMapping("/tenants/{tenantId}/members")
  public List<MemberDto> list(@PathVariable UUID tenantId) {
    return members.list(RequestContext.require(), tenantId).stream()
        .map(MembershipAdminController::toDto)
        .toList();
  }

  @PatchMapping("/tenants/{tenantId}/members/{membershipId}/role")
  public MemberChangeDto changeRole(
      @PathVariable UUID tenantId,
      @PathVariable UUID membershipId,
      @RequestBody ChangeRoleRequest request) {
    return toDto(
        members.changeRole(RequestContext.require(), tenantId, membershipId, request.role()));
  }

  @PostMapping("/tenants/{tenantId}/members/{membershipId}/suspend")
  public MemberChangeDto suspend(@PathVariable UUID tenantId, @PathVariable UUID membershipId) {
    return toDto(members.suspend(RequestContext.require(), tenantId, membershipId));
  }

  @PostMapping("/tenants/{tenantId}/members/{membershipId}/reactivate")
  public MemberChangeDto reactivate(@PathVariable UUID tenantId, @PathVariable UUID membershipId) {
    return toDto(members.reactivate(RequestContext.require(), tenantId, membershipId));
  }

  @DeleteMapping("/tenants/{tenantId}/members/{membershipId}")
  public MemberRemovalDto remove(@PathVariable UUID tenantId, @PathVariable UUID membershipId) {
    MemberRemoval removal = members.remove(RequestContext.require(), tenantId, membershipId);
    return new MemberRemovalDto(
        removal.membershipId(),
        removal.userId(),
        removal.previousRole(),
        removal.previousStatus(),
        removal.revokedPendingInvitations());
  }

  private static MemberDto toDto(Member member) {
    return new MemberDto(
        member.membershipId(),
        member.userId(),
        member.subject(),
        member.role(),
        member.status(),
        member.joinedAt(),
        member.self(),
        member.bootstrapOwner());
  }

  private static MemberChangeDto toDto(MemberChange change) {
    return new MemberChangeDto(
        change.membershipId(), change.userId(), change.role(), change.status(), change.changed());
  }
}
