package com.validexia.identity.application;

import com.validexia.audit.AuditService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.identity.infrastructure.DirectoryRepository.MemberChangeView;
import com.validexia.identity.infrastructure.DirectoryRepository.MemberRemovalView;
import com.validexia.identity.infrastructure.DirectoryRepository.MemberView;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.platform.tenancy.TenantContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Membership administration (M3.43): an active tenant owner lists members and changes roles,
 * suspends/reactivates, or removes memberships. Only owners administer — {@code admin} is a
 * reviewer role with no membership-administration semantics, so admin/member/suspended/foreign
 * access is an indistinguishable 404, enforced again inside the V39 database functions together
 * with the self-action and last-active-owner safeguards. Every real change and its audit event
 * commit in one transaction; idempotent no-ops append no audit. Removal deletes only the membership
 * row (never the directory user) and revokes pending invitations for the subject.
 */
@Service
public class MembershipAdminService {

  /** Service-layer member view; the API layer never sees repository types. */
  public record Member(
      UUID membershipId,
      UUID userId,
      String subject,
      String role,
      String status,
      Instant joinedAt,
      boolean self,
      boolean bootstrapOwner) {}

  /** Outcome of a role/status change; {@code changed} false means idempotent no-op. */
  public record MemberChange(
      UUID membershipId, UUID userId, String role, String status, boolean changed) {}

  /** Outcome of a removal, including pending invitations revoked with it. */
  public record MemberRemoval(
      UUID membershipId,
      UUID userId,
      String previousRole,
      String previousStatus,
      int revokedPendingInvitations) {}

  private final DirectoryRepository directory;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json;

  public MembershipAdminService(
      DirectoryRepository directory,
      AuditService audit,
      PlatformTransactionManager transactionManager,
      ObjectMapper json) {
    this.directory = directory;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.json = json;
  }

  public List<Member> list(RequestContext.Context context, UUID tenantId) {
    return inTenant(
        tenantId,
        context,
        () ->
            translate(() -> directory.listMembers(context.subject(), tenantId)).stream()
                .map(MembershipAdminService::toMember)
                .toList());
  }

  public MemberChange changeRole(
      RequestContext.Context context, UUID tenantId, UUID membershipId, @Nullable String rawRole) {
    String role = rawRole == null ? "" : rawRole.trim();
    if (!role.equals("owner") && !role.equals("admin") && !role.equals("member")) {
      throw ApiException.validation("role must be owner, admin, or member");
    }
    return inTenant(
        tenantId,
        context,
        () -> {
          MemberChangeView view =
              translate(
                  () ->
                      directory.changeMemberRole(context.subject(), tenantId, membershipId, role));
          if (view.changed()) {
            Map<String, Object> details = baseDetails(view.userId(), view.subject());
            details.put("previousRole", view.previousRole());
            details.put("role", view.role());
            details.put("status", view.status());
            audit.appendForTenant(
                tenantId,
                context.userId(),
                "TENANT_MEMBER_ROLE_CHANGED",
                "TENANT_MEMBER",
                membershipId.toString(),
                writeJson(details));
          }
          return new MemberChange(
              view.membershipId(), view.userId(), view.role(), view.status(), view.changed());
        });
  }

  public MemberChange suspend(RequestContext.Context context, UUID tenantId, UUID membershipId) {
    return setStatus(context, tenantId, membershipId, "suspended", "TENANT_MEMBER_SUSPENDED");
  }

  public MemberChange reactivate(RequestContext.Context context, UUID tenantId, UUID membershipId) {
    return setStatus(context, tenantId, membershipId, "active", "TENANT_MEMBER_REACTIVATED");
  }

  private MemberChange setStatus(
      RequestContext.Context context,
      UUID tenantId,
      UUID membershipId,
      String status,
      String action) {
    return inTenant(
        tenantId,
        context,
        () -> {
          MemberChangeView view =
              translate(
                  () ->
                      directory.setMemberStatus(context.subject(), tenantId, membershipId, status));
          if (view.changed()) {
            Map<String, Object> details = baseDetails(view.userId(), view.subject());
            details.put("role", view.role());
            details.put("previousStatus", view.previousStatus());
            details.put("status", view.status());
            audit.appendForTenant(
                tenantId,
                context.userId(),
                action,
                "TENANT_MEMBER",
                membershipId.toString(),
                writeJson(details));
          }
          return new MemberChange(
              view.membershipId(), view.userId(), view.role(), view.status(), view.changed());
        });
  }

  public MemberRemoval remove(RequestContext.Context context, UUID tenantId, UUID membershipId) {
    return inTenant(
        tenantId,
        context,
        () -> {
          MemberRemovalView view =
              translate(() -> directory.removeMember(context.subject(), tenantId, membershipId));
          Map<String, Object> details = baseDetails(view.userId(), view.subject());
          details.put("previousRole", view.previousRole());
          details.put("previousStatus", view.previousStatus());
          details.put("revokedPendingInvitations", view.revokedPendingInvitations());
          audit.appendForTenant(
              tenantId,
              context.userId(),
              "TENANT_MEMBER_REMOVED",
              "TENANT_MEMBER",
              membershipId.toString(),
              writeJson(details));
          return new MemberRemoval(
              view.membershipId(),
              view.userId(),
              view.previousRole(),
              view.previousStatus(),
              view.revokedPendingInvitations());
        });
  }

  private Map<String, Object> baseDetails(UUID userId, String subject) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("userId", userId.toString());
    details.put("subject", subject);
    return details;
  }

  private <T> T inTenant(
      UUID tenantId, RequestContext.Context context, java.util.function.Supplier<T> work) {
    TenantContext.set(tenantId.toString(), context.userId().toString());
    try {
      T result = transactions.execute(tx -> work.get());
      if (result == null) {
        throw new IllegalStateException("membership administration transaction returned no result");
      }
      return result;
    } finally {
      TenantContext.clear();
    }
  }

  private String writeJson(Map<String, Object> details) {
    try {
      return json.writeValueAsString(details);
    } catch (JacksonException e) {
      throw new IllegalStateException("audit details are not serializable", e);
    }
  }

  private static Member toMember(MemberView view) {
    return new Member(
        view.membershipId(),
        view.userId(),
        view.subject(),
        view.role(),
        view.status(),
        view.joinedAt(),
        view.self(),
        view.bootstrapOwner());
  }

  private static ApiException notFound() {
    return new ApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND", "member not found");
  }

  private interface DbCall<T> {
    T run();
  }

  /**
   * Maps V39 database failures onto safe API errors: authorization/foreign cases are an
   * indistinguishable 404, safeguard/lifecycle refusals are conflicts, malformed values are
   * validation. Database messages are never echoed where they could reveal another tenant's state.
   */
  private static <T> T translate(DbCall<T> call) {
    try {
      return call.run();
    } catch (DataAccessException failure) {
      PSQLException pg = findPostgresError(failure);
      if (pg != null) {
        ServerErrorMessage serverError = pg.getServerErrorMessage();
        String state = serverError == null ? "" : String.valueOf(serverError.getSQLState());
        String message =
            serverError == null || serverError.getMessage() == null ? "" : serverError.getMessage();
        if ("P0002".equals(state)) {
          throw notFound();
        }
        if ("23505".equals(state)) {
          throw new ApiException(HttpStatus.CONFLICT, "MEMBERSHIP_CONFLICT", message);
        }
        if ("22023".equals(state)) {
          throw ApiException.validation(message);
        }
        if ("42501".equals(state)) {
          throw ApiException.forbidden("MEMBERSHIP_FORBIDDEN", "membership action not permitted");
        }
      }
      throw failure;
    }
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
