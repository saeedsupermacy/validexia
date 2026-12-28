package com.validexia.riskacceptance.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.riskacceptance.application.RiskAcceptanceData.Acceptance;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The risk-acceptance module's only door to its table: SECURITY DEFINER functions from V40, no
 * direct table grants for the app role. Calls join the service transaction so a mutation and its
 * audit append commit together.
 */
@Repository
public class RiskAcceptanceRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public RiskAcceptanceRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<Acceptance> list(
      UUID tenantId,
      UUID userId,
      @Nullable String targetType,
      @Nullable UUID targetId,
      @Nullable String effectiveStatus) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_risk_acceptances(?, ?, ?, ?, ?)",
                RiskAcceptanceRepository::map,
                tenantId,
                userId,
                targetType,
                targetId,
                effectiveStatus));
  }

  public Optional<Acceptance> get(UUID tenantId, UUID userId, UUID acceptanceId) {
    return list(tenantId, userId, null, null, null).stream()
        .filter(a -> a.id().equals(acceptanceId))
        .findFirst();
  }

  public UUID createRequest(
      UUID tenantId,
      UUID userId,
      String targetType,
      UUID targetId,
      String rationale,
      String compensatingControls,
      LocalDate expiresOn,
      @Nullable UUID supersedesId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_risk_acceptance_request(?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                targetType,
                targetId,
                rationale,
                compensatingControls,
                Date.valueOf(expiresOn),
                supersedesId,
                userId));
  }

  /** Returns the superseded prior acceptance id, or null. */
  public @Nullable UUID decide(
      UUID tenantId, UUID userId, UUID acceptanceId, boolean approve, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.decide_risk_acceptance(?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                acceptanceId,
                approve,
                reason,
                userId));
  }

  public void revoke(UUID tenantId, UUID userId, UUID acceptanceId, String reason) {
    inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.revoke_risk_acceptance(?, ?, ?, ?)",
                Boolean.class,
                tenantId,
                acceptanceId,
                reason,
                userId));
  }

  private static Acceptance map(ResultSet rs, int row) throws SQLException {
    return new Acceptance(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("target_type"),
        rs.getObject("target_id", UUID.class),
        rs.getString("target_title"),
        rs.getString("target_status"),
        rs.getString("rationale"),
        rs.getString("compensating_controls"),
        rs.getObject("expires_on", LocalDate.class),
        rs.getString("status"),
        rs.getString("effective_status"),
        rs.getBoolean("requires_decision"),
        rs.getObject("requested_by_user_id", UUID.class),
        rs.getObject("requested_at", OffsetDateTime.class).toInstant(),
        rs.getObject("decided_by_user_id", UUID.class),
        toInstant(rs.getObject("decided_at", OffsetDateTime.class)),
        rs.getString("decision_reason"),
        rs.getObject("revoked_by_user_id", UUID.class),
        toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
        rs.getString("revoke_reason"),
        rs.getObject("supersedes_id", UUID.class));
  }

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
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
