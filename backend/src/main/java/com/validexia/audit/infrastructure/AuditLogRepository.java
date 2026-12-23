package com.validexia.audit.infrastructure;

import com.validexia.audit.application.AuditLogData.EventDetail;
import com.validexia.audit.application.AuditLogData.EventSummary;
import com.validexia.audit.application.AuditLogData.Filters;
import com.validexia.platform.tenancy.TenantContext;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-only door to persisted audit events (M3.16). No new table, function, or grant: the
 * application role already holds {@code SELECT} on {@code audit_events} and the V2 row-level
 * security policy restricts it to the transaction tenant context, which is established exactly as
 * {@link com.validexia.audit.AuditService} establishes it for appends and verification. Every query
 * additionally filters {@code tenant_key} explicitly, so isolation does not rest on the policy
 * alone. There is no write path here.
 */
@Repository
public class AuditLogRepository {

  /** Chain shape for the verification panel: how many events, and the sequence range covered. */
  public record ChainShape(long totalEvents, @Nullable Long firstSeq, @Nullable Long lastSeq) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public AuditLogRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<EventSummary> list(
      UUID tenantId, UUID userId, Filters filters, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          StringBuilder sql =
              new StringBuilder(
                  "SELECT id, seq, created_at, actor_type, actor_id, action, entity_type,"
                      + " entity_id FROM public.audit_events WHERE tenant_key = ?");
          List<Object> args = new ArrayList<>();
          args.add(tenantId.toString());
          appendFilters(sql, args, filters);
          // Stable ordering: chain sequence is unique per tenant and monotonic with append time.
          sql.append(" ORDER BY created_at DESC, seq DESC LIMIT ? OFFSET ?");
          args.add(limit);
          args.add(offset);
          return jdbc.query(
              sql.toString(),
              (rs, rowNum) ->
                  new EventSummary(
                      rs.getObject("id", UUID.class),
                      rs.getLong("seq"),
                      rs.getTimestamp("created_at").toInstant(),
                      rs.getString("actor_type"),
                      rs.getString("actor_id"),
                      rs.getString("action"),
                      rs.getString("entity_type"),
                      rs.getString("entity_id")),
              args.toArray());
        });
  }

  public long count(UUID tenantId, UUID userId, Filters filters) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          StringBuilder sql =
              new StringBuilder("SELECT count(*) FROM public.audit_events WHERE tenant_key = ?");
          List<Object> args = new ArrayList<>();
          args.add(tenantId.toString());
          appendFilters(sql, args, filters);
          Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
          return total == null ? 0 : total;
        });
  }

  public Optional<EventDetail> detail(UUID tenantId, UUID userId, UUID eventId) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          List<EventDetail> rows =
              jdbc.query(
                  "SELECT id, seq, created_at, actor_type, actor_id, action, entity_type,"
                      + " entity_id, details::text AS details, encode(prev_hash, 'hex') AS"
                      + " prev_hash, encode(event_hash, 'hex') AS event_hash"
                      + " FROM public.audit_events WHERE tenant_key = ? AND id = ?",
                  (rs, rowNum) ->
                      new EventDetail(
                          rs.getObject("id", UUID.class),
                          rs.getLong("seq"),
                          rs.getTimestamp("created_at").toInstant(),
                          rs.getString("actor_type"),
                          rs.getString("actor_id"),
                          rs.getString("action"),
                          rs.getString("entity_type"),
                          rs.getString("entity_id"),
                          parseDetails(rs.getString("details")),
                          rs.getString("prev_hash"),
                          rs.getString("event_hash")),
                  tenantId.toString(),
                  eventId);
          return rows.stream().findFirst();
        });
  }

  public ChainShape chainShape(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT count(*) AS total, min(seq) AS first_seq, max(seq) AS last_seq"
                    + " FROM public.audit_events WHERE tenant_key = ?",
                (rs, rowNum) ->
                    new ChainShape(
                        rs.getLong("total"),
                        rs.getObject("first_seq", Long.class),
                        rs.getObject("last_seq", Long.class)),
                tenantId.toString()));
  }

  /**
   * Half-open UTC date boundaries ({@code from} inclusive, {@code to} exclusive), matching the
   * M3.15 reporting convention. All other filters are exact matches on persisted values.
   */
  private static void appendFilters(StringBuilder sql, List<Object> args, Filters filters) {
    if (filters.from() != null) {
      sql.append(" AND created_at >= ?");
      args.add(Timestamp.from(filters.from()));
    }
    if (filters.to() != null) {
      sql.append(" AND created_at < ?");
      args.add(Timestamp.from(filters.to()));
    }
    if (filters.actorId() != null) {
      sql.append(" AND actor_id = ?");
      args.add(filters.actorId());
    }
    if (filters.actorType() != null) {
      sql.append(" AND actor_type = ?");
      args.add(filters.actorType());
    }
    if (filters.action() != null) {
      sql.append(" AND action = ?");
      args.add(filters.action());
    }
    if (filters.entityType() != null) {
      sql.append(" AND entity_type = ?");
      args.add(filters.entityType());
    }
    if (filters.entityId() != null) {
      sql.append(" AND entity_id = ?");
      args.add(filters.entityId());
    }
  }

  private Map<String, Object> parseDetails(@Nullable String detailsJson) {
    if (detailsJson == null || detailsJson.isBlank()) {
      return Map.of();
    }
    Map<String, Object> parsed =
        json.readValue(detailsJson, new TypeReference<Map<String, Object>>() {});
    return parsed == null ? Map.of() : parsed;
  }

  private <T> T inTenant(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }
}
