package com.validexia.identity.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.audit.AuditService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.identity.infrastructure.DirectoryRepository.AcceptView;
import com.validexia.identity.infrastructure.DirectoryRepository.InvitationView;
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

/**
 * Tenant member invitations (M3.42): an active tenant owner invites an exact Clerk subject; only an
 * independently authenticated principal with that verified subject may accept, becoming an ordinary
 * member. No email, no bearer token, no directory record is created by inviting — the invitee is
 * provisioned by the existing lazy provisioning when they authenticate. Every transition and its
 * audit event commit in one transaction, with tenant context established before the transaction
 * begins (the M3.39 bootstrap pattern); authorization and lifecycle rules are enforced again inside
 * the V38 database functions.
 */
@Service
public class InvitationService {

  /** Service-layer invitation view; the API layer never sees repository types. */
  public record Invitation(
      UUID invitationId,
      UUID tenantId,
      String inviteeSubject,
      String role,
      String state,
      Instant createdAt,
      Instant expiresAt) {}

  /** Acceptance outcome: the membership now held and whether this accept created it. */
  public record Acceptance(UUID invitationId, UUID tenantId, String role, boolean newlyCreated) {}

  private final DirectoryRepository directory;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json;

  public InvitationService(
      DirectoryRepository directory,
      AuditService audit,
      PlatformTransactionManager transactionManager,
      ObjectMapper json) {
    this.directory = directory;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.json = json;
  }

  public Invitation create(RequestContext.Context context, UUID tenantId, @Nullable String raw) {
    String inviteeSubject = raw == null ? "" : raw.trim();
    if (inviteeSubject.isEmpty()
        || inviteeSubject.length() > 255
        || inviteeSubject
            .chars()
            .anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
      throw ApiException.validation("inviteeSubject must be a single subject identifier");
    }
    if (inviteeSubject.equals(context.subject())) {
      throw ApiException.validation("owner cannot invite themselves");
    }
    return inTenant(
        tenantId,
        context,
        () -> {
          InvitationView view =
              translate(
                  () -> directory.createInvitation(context.subject(), tenantId, inviteeSubject));
          if (view.supersededExpiredId() != null) {
            audit.appendForTenant(
                tenantId,
                context.userId(),
                "TENANT_MEMBER_INVITATION_EXPIRED",
                "TENANT_MEMBER_INVITATION",
                view.supersededExpiredId().toString(),
                details(view, null));
          }
          audit.appendForTenant(
              tenantId,
              context.userId(),
              "TENANT_MEMBER_INVITATION_CREATED",
              "TENANT_MEMBER_INVITATION",
              view.invitationId().toString(),
              details(view, null));
          return toInvitation(view);
        });
  }

  public List<Invitation> list(RequestContext.Context context, UUID tenantId) {
    return inTenant(
        tenantId,
        context,
        () ->
            translate(() -> directory.listInvitations(context.subject(), tenantId)).stream()
                .map(InvitationService::toInvitation)
                .toList());
  }

  public Invitation revoke(RequestContext.Context context, UUID tenantId, UUID invitationId) {
    return inTenant(
        tenantId,
        context,
        () -> {
          InvitationView view =
              translate(
                  () -> directory.revokeInvitation(context.subject(), tenantId, invitationId));
          String action =
              "EXPIRED".equals(view.transitionedTo())
                  ? "TENANT_MEMBER_INVITATION_EXPIRED"
                  : "TENANT_MEMBER_INVITATION_REVOKED";
          audit.appendForTenant(
              tenantId,
              context.userId(),
              action,
              "TENANT_MEMBER_INVITATION",
              view.invitationId().toString(),
              details(view, null));
          return toInvitation(view);
        });
  }

  /**
   * Accepts as the authenticated subject alone — no body identity is read. The invitation's tenant
   * is resolved through the subject-keyed database function first (empty for any other subject,
   * hence a safe 404), then tenant context is established so the membership creation, invitation
   * transition, and audit event commit atomically.
   */
  public Acceptance accept(RequestContext.Context context, UUID invitationId) {
    UUID tenantId =
        directory
            .resolveInvitationTenant(context.subject(), invitationId)
            .orElseThrow(InvitationService::notFound);
    return inTenant(
        tenantId,
        context,
        () -> {
          AcceptView view =
              translate(() -> directory.acceptInvitation(context.subject(), invitationId));
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("inviteeSubject", context.subject());
          details.put("role", view.membershipRole());
          details.put("newlyCreated", view.newlyCreated());
          audit.appendForTenant(
              tenantId,
              context.userId(),
              "TENANT_MEMBER_INVITATION_ACCEPTED",
              "TENANT_MEMBER_INVITATION",
              view.invitationId().toString(),
              writeJson(details));
          return new Acceptance(
              view.invitationId(), view.tenantId(), view.membershipRole(), view.newlyCreated());
        });
  }

  private <T> T inTenant(
      UUID tenantId, RequestContext.Context context, java.util.function.Supplier<T> work) {
    TenantContext.set(tenantId.toString(), context.userId().toString());
    try {
      T result = transactions.execute(tx -> work.get());
      if (result == null) {
        throw new IllegalStateException("invitation transaction returned no result");
      }
      return result;
    } finally {
      TenantContext.clear();
    }
  }

  private String details(InvitationView view, @Nullable String ignored) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("inviteeSubject", view.inviteeSubject());
    details.put("role", view.role());
    details.put("expiresAt", view.expiresAt().toString());
    return writeJson(details);
  }

  private String writeJson(Map<String, Object> details) {
    try {
      return json.writeValueAsString(details);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("audit details are not serializable", e);
    }
  }

  private static Invitation toInvitation(InvitationView view) {
    return new Invitation(
        view.invitationId(),
        view.tenantId(),
        view.inviteeSubject(),
        view.role(),
        view.state(),
        view.createdAt(),
        view.expiresAt());
  }

  private static ApiException notFound() {
    return new ApiException(HttpStatus.NOT_FOUND, "INVITATION_NOT_FOUND", "invitation not found");
  }

  private interface DbCall<T> {
    T run();
  }

  /**
   * Maps V38 database failures onto safe API errors: authorization/foreign cases are an
   * indistinguishable 404, lifecycle duplicates are conflicts, malformed subjects are validation.
   * Database messages are never echoed where they could reveal another tenant's state.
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
          throw new ApiException(HttpStatus.CONFLICT, "INVITATION_CONFLICT", message);
        }
        if ("22023".equals(state)) {
          throw ApiException.validation(message);
        }
        if ("42501".equals(state)) {
          throw ApiException.forbidden("INVITATION_FORBIDDEN", "invitation action not permitted");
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
