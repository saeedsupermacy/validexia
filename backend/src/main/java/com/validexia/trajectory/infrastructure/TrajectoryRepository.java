package com.validexia.trajectory.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import java.sql.Array;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only door to the tenant's audit chain for trajectory replay (M3.9). The application role
 * already holds SELECT on {@code audit_events} under FORCE RLS ({@code tenant_key = app.tenant_id},
 * V2), so reads run inside the tenant-aware transaction with the tenant context set first and
 * additionally filter {@code tenant_key} explicitly: a missing or mismatched context reads nothing
 * (fail closed), and another tenant's events are unreachable even by id. Every query is bounded by
 * an explicit LIMIT; the {@code UNIQUE (tenant_key, seq)} index serves chain order. No writes, no
 * new grants, no migration.
 */
@Repository
public class TrajectoryRepository {

  /** One raw audit row; details stay as JSON text until the service allowlists fields. */
  public record AuditRow(
      long seq,
      Instant at,
      @Nullable String actorId,
      String action,
      String entityType,
      @Nullable String entityId,
      String detailsJson) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public TrajectoryRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Relevant events in chain order, at most {@code limit} rows (caller passes cap + 1). */
  public List<AuditRow> relevantEvents(
      UUID tenantId, UUID userId, List<String> actions, int limit) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT seq, created_at, actor_id, action, entity_type, entity_id, details::text"
                    + " AS details FROM public.audit_events WHERE tenant_key = ? AND action ="
                    + " ANY (?) ORDER BY seq LIMIT ?",
                TrajectoryRepository::mapRow,
                tenantId.toString(),
                actionsArray(actions),
                limit));
  }

  public record TimelinePage(List<AuditRow> rows, long total) {}

  /** Filtered timeline page, newest first, stable by seq. */
  public TimelinePage timeline(
      UUID tenantId,
      UUID userId,
      List<String> actions,
      @Nullable Instant from,
      @Nullable Instant toExclusive,
      @Nullable String entityType,
      @Nullable String entityId,
      int limit,
      int offset) {
    StringBuilder where = new StringBuilder(" WHERE tenant_key = ? AND action = ANY (?)");
    List<Object> params = new ArrayList<>(List.of(tenantId.toString(), actionsArray(actions)));
    if (from != null) {
      where.append(" AND created_at >= ?");
      params.add(OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC));
    }
    if (toExclusive != null) {
      where.append(" AND created_at < ?");
      params.add(OffsetDateTime.ofInstant(toExclusive, java.time.ZoneOffset.UTC));
    }
    if (entityType != null) {
      where.append(" AND entity_type = ?");
      params.add(entityType);
    }
    if (entityId != null) {
      where.append(" AND entity_id = ?");
      params.add(entityId);
    }
    return inTenant(
        tenantId,
        userId,
        () -> {
          Long total =
              jdbc.queryForObject(
                  "SELECT count(*) FROM public.audit_events" + where, Long.class, params.toArray());
          List<Object> pageParams = new ArrayList<>(params);
          pageParams.add(limit);
          pageParams.add(offset);
          List<AuditRow> rows =
              jdbc.query(
                  "SELECT seq, created_at, actor_id, action, entity_type, entity_id, details::text"
                      + " AS details FROM public.audit_events"
                      + where
                      + " ORDER BY seq DESC LIMIT ? OFFSET ?",
                  TrajectoryRepository::mapRow,
                  pageParams.toArray());
          return new TimelinePage(rows, total == null ? 0 : total);
        });
  }

  /**
   * Events touching one record: as the event entity, or referenced from allowlisted detail keys.
   * Bounded; caller passes cap + 1 to detect truncation.
   */
  public List<AuditRow> entityEvents(
      UUID tenantId, UUID userId, List<String> actions, UUID entityId, int limit) {
    String id = entityId.toString();
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT seq, created_at, actor_id, action, entity_type, entity_id, details::text"
                    + " AS details FROM public.audit_events WHERE tenant_key = ? AND action ="
                    + " ANY (?) AND (entity_id = ? OR details ->> 'fourthPartyId' = ? OR details"
                    + " ->> 'vendorFourthPartyId' = ? OR details ->> 'arrangementFourthPartyId' ="
                    + " ? OR details ->> 'arrangementId' = ? OR details ->> 'grantId' = ?)"
                    + " ORDER BY seq LIMIT ?",
                TrajectoryRepository::mapRow,
                tenantId.toString(),
                actionsArray(actions),
                id,
                id,
                id,
                id,
                id,
                id,
                limit));
  }

  private Array actionsArray(List<String> actions) {
    return jdbc.execute(
        (java.sql.Connection connection) ->
            connection.createArrayOf("text", actions.toArray(new String[0])));
  }

  private static AuditRow mapRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    OffsetDateTime at = rs.getObject("created_at", OffsetDateTime.class);
    return new AuditRow(
        rs.getLong("seq"),
        at == null ? Instant.EPOCH : at.toInstant(),
        rs.getString("actor_id"),
        rs.getString("action"),
        rs.getString("entity_type"),
        rs.getString("entity_id"),
        rs.getString("details"));
  }

  private <T> T inTenant(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }
}
