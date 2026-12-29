package com.validexia.identity.application;

import com.validexia.audit.AuditService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.identity.infrastructure.DirectoryRepository.BootstrapView;
import com.validexia.identity.infrastructure.DirectoryRepository.MembershipView;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.platform.tenancy.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Session-facing application service: the controllers' only path to directory data (layering rule —
 * repositories are used by services, never by the API layer directly).
 */
@Service
public class SessionService {

  private final DirectoryRepository directory;
  private final ClerkBackendClient clerk;
  private final AuditService audit;
  private final TransactionTemplate transactions;

  public SessionService(
      DirectoryRepository directory,
      ClerkBackendClient clerk,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.directory = directory;
    this.clerk = clerk;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** The service layer's own view of a membership — the API layer never sees repository types. */
  public record Membership(
      UUID tenantId,
      String tenantName,
      String role,
      String status,
      String tenantStatus,
      boolean deletionPending) {}

  public List<Membership> memberships(String subject) {
    return directory.listMemberships(subject).stream().map(SessionService::toMembership).toList();
  }

  public Optional<Membership> activeMembership(String subject, UUID tenantId) {
    return directory.listMemberships(subject).stream()
        .filter(
            m ->
                m.tenantId().equals(tenantId)
                    && "active".equals(m.status())
                    && !m.deletionPending())
        .map(SessionService::toMembership)
        .findFirst();
  }

  /** The service layer's own view of a bootstrap outcome. */
  public record Bootstrap(
      UUID tenantId, String tenantName, String tenantStatus, String role, boolean created) {}

  /**
   * Creates the caller's one bootstrap workspace tenant + owner membership (M3.39), or returns the
   * existing bootstrap tenant on an idempotent retry. Creation and its TENANT_BOOTSTRAPPED audit
   * event commit in one transaction: the tenant id is generated here and the tenant context
   * established before the transaction begins, so the audit INSERT policy sees the new tenant.
   * Never invoked implicitly — only the explicit bootstrap endpoint calls this.
   */
  public Bootstrap bootstrapTenant(RequestContext.Context context, @Nullable String rawName) {
    String name = rawName == null ? "" : rawName.trim();
    if (name.isEmpty() || name.length() > 80 || name.chars().anyMatch(Character::isISOControl)) {
      throw ApiException.validation(
          "Workspace name must be 1-80 characters without control characters");
    }
    UUID tenantId = UUID.randomUUID();
    TenantContext.set(tenantId.toString(), context.userId().toString());
    try {
      BootstrapView view =
          transactions.execute(
              tx -> {
                BootstrapView result = directory.bootstrapTenant(context.subject(), name, tenantId);
                if (result.created()) {
                  audit.appendForTenant(
                      result.tenantId(),
                      context.userId(),
                      "TENANT_BOOTSTRAPPED",
                      "TENANT",
                      result.tenantId().toString(),
                      "{\"method\": \"bootstrap\"}");
                }
                return result;
              });
      if (view == null) {
        throw new IllegalStateException("bootstrap transaction returned no result");
      }
      return new Bootstrap(
          view.tenantId(), view.tenantName(), view.tenantStatus(), view.role(), view.created());
    } finally {
      TenantContext.clear();
    }
  }

  private static Membership toMembership(MembershipView view) {
    return new Membership(
        view.tenantId(),
        view.tenantName(),
        view.role(),
        view.status(),
        view.tenantStatus(),
        view.deletionPending());
  }

  /** Establishing a tenant context is audited in that tenant's chain. */
  public void recordTenantContextEstablished(
      Membership membership, RequestContext.Context context) {
    audit.appendForTenant(
        membership.tenantId(),
        context.userId(),
        "TENANT_CONTEXT_ESTABLISHED",
        "SESSION",
        context.sessionId(),
        "{\"method\": \"clerk\"}");
  }

  /** Logout: local denylist first (authoritative), Clerk revocation second (best effort). */
  public void logout(RequestContext.Context context) {
    directory.recordSessionRevocation(
        context.sessionId(), context.subject(), Instant.now().plusSeconds(3600));
    clerk.revokeSession(context.sessionId());
    if (context.tenantId() != null) {
      audit.appendForTenant(
          context.tenantId(), context.userId(), "LOGOUT", "SESSION", context.sessionId(), "{}");
    } else {
      audit.appendSystem(
          "USER", context.userId().toString(), "LOGOUT", "SESSION", context.sessionId(), "{}");
    }
  }
}
