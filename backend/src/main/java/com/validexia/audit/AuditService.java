package com.validexia.audit;

import com.validexia.platform.tenancy.TenantContext;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Audit append path (M02-1 v2.6 §6). Appends run through a {@link TransactionTemplate} with
 * REQUIRED propagation over the tenant-aware transaction manager: when the caller already runs
 * inside a transaction, the append JOINS it, so the event and the caller's mutation commit or roll
 * back together (the M1 access pattern, U1 freeze v1.4.1 §9); with no surrounding transaction, the
 * append opens its own. The tenant context is set BEFORE the template runs, so when a transaction
 * does begin here, {@code set_config} is its first statement. Ordering and hashing are enforced by
 * the database trigger; this service only supplies the event fields.
 */
@Service
public class AuditService {

  public static final String SYSTEM_TENANT = "SYSTEM";

  public record ChainVerification(boolean ok, @Nullable Long firstBadSeq) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public AuditService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /**
   * Append an event to a tenant's chain (tenantKey = canonical tenant UUID string) and return the
   * appended event's id. The id is the stable per-occurrence identity M3.14 risk-event generation
   * uses as its idempotency key; existing callers may ignore it.
   */
  public UUID appendForTenant(
      UUID tenantId,
      UUID actorUserId,
      String action,
      String entityType,
      @Nullable String entityId,
      String detailsJson) {
    return append(
        tenantId.toString(),
        "USER",
        actorUserId.toString(),
        action,
        entityType,
        entityId,
        detailsJson);
  }

  /** Append a pre-tenant event to the SYSTEM bucket. */
  public void appendSystem(
      String actorType,
      @Nullable String actorId,
      String action,
      String entityType,
      @Nullable String entityId,
      String detailsJson) {
    append(SYSTEM_TENANT, actorType, actorId, action, entityType, entityId, detailsJson);
  }

  private UUID append(
      String tenantKey,
      String actorType,
      @Nullable String actorId,
      String action,
      String entityType,
      @Nullable String entityId,
      String detailsJson) {
    TenantContext.set(SYSTEM_TENANT.equals(tenantKey) ? null : tenantKey, actorId);
    try {
      // Supply the id instead of INSERT ... RETURNING: SYSTEM-bucket rows are
      // intentionally invisible to the app role's SELECT policy, so RETURNING
      // would yield no row for pre-tenant events even though the insert lands.
      UUID eventId = UUID.randomUUID();
      transactions.executeWithoutResult(
          tx ->
              jdbc.update(
                  "INSERT INTO public.audit_events (id, tenant_key, actor_type, actor_id, action,"
                      + " entity_type, entity_id, details) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS"
                      + " jsonb))",
                  eventId,
                  tenantKey,
                  actorType,
                  actorId,
                  action,
                  entityType,
                  entityId,
                  detailsJson == null ? "{}" : detailsJson));
      return eventId;
    } finally {
      TenantContext.clear();
    }
  }

  /**
   * Chain verification through the read-only definer function. Since V23 the function fails closed
   * unless the transaction tenant context matches the requested chain, so establish that context
   * exactly as {@link #append} does (joining any surrounding transaction), restoring any previous
   * explicit context afterwards.
   */
  public ChainVerification verifyChain(String tenantKey) {
    TenantContext.Values previous = TenantContext.current().orElse(null);
    TenantContext.set(SYSTEM_TENANT.equals(tenantKey) ? null : tenantKey, null);
    try {
      return transactions.execute(
          tx ->
              jdbc.queryForObject(
                  "SELECT ok, first_bad_seq FROM public.audit_verify_chain(?)",
                  (rs, rowNum) ->
                      new ChainVerification(
                          rs.getBoolean("ok"),
                          rs.getObject("first_bad_seq") == null
                              ? null
                              : rs.getLong("first_bad_seq")),
                  tenantKey));
    } finally {
      if (previous == null) {
        TenantContext.clear();
      } else {
        TenantContext.set(previous.tenantId(), previous.userId());
      }
    }
  }
}
