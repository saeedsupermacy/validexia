package com.validexia.remediation.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.remediation.application.RemediationData.Action;
import com.validexia.remediation.application.RemediationData.Decision;
import com.validexia.remediation.application.RemediationData.EligibleFinding;
import com.validexia.remediation.application.RemediationData.ListQuery;
import com.validexia.remediation.application.RemediationData.Plan;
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
 * The remediation module's only door to its tables. Every method calls a SECURITY DEFINER function
 * from migration V25; the application role holds no direct grants on the remediation tables. Each
 * call runs through the tenant-aware transaction manager with the tenant context set first, so
 * {@code app.tenant_id} / {@code app.user_id} are the transaction's first settings and the
 * functions' fail-closed guards see them. When the service already runs inside a transaction these
 * calls join it (REQUIRED propagation), so a mutation and its audit append commit together.
 */
@Repository
public class RemediationRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public RemediationRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<Plan> listPlans(UUID tenantId, UUID userId, ListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_remediation_plans(?, ?, ?, ?, ?, ?)",
                RemediationRepository::mapPlan,
                tenantId,
                query.status(),
                query.ownerUserId(),
                query.severity(),
                toSqlDate(query.dueBefore()),
                query.overdue()));
  }

  public Optional<Plan> getPlan(UUID tenantId, UUID userId, UUID planId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_remediation_plan(?, ?)",
                    RemediationRepository::mapPlan,
                    tenantId,
                    planId)
                .stream()
                .findFirst());
  }

  public List<EligibleFinding> listEligibleFindings(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_eligible_remediation_findings(?)",
                (rs, row) ->
                    new EligibleFinding(
                        rs.getObject("finding_id", UUID.class),
                        rs.getObject("assessment_id", UUID.class),
                        rs.getObject("vendor_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("severity"),
                        rs.getString("finding_type"),
                        rs.getString("status"),
                        toInstant(rs.getObject("decided_at", OffsetDateTime.class)),
                        rs.getBoolean("has_active_plan"),
                        rs.getObject("active_plan_id", UUID.class)),
                tenantId));
  }

  public UUID createPlan(
      UUID tenantId,
      UUID userId,
      UUID findingId,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable LocalDate dueDate) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_remediation_plan(?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                findingId,
                title,
                description,
                ownerUserId,
                toSqlDate(dueDate),
                userId));
  }

  /** Full-replace plan patch; false when nothing changed. */
  public boolean updatePlan(
      UUID tenantId,
      UUID userId,
      UUID planId,
      int expectedVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable LocalDate dueDate,
      String status,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_remediation_plan(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    planId,
                    expectedVersion,
                    title,
                    description,
                    ownerUserId,
                    toSqlDate(dueDate),
                    status,
                    reason,
                    userId)));
  }

  public List<Action> listActions(UUID tenantId, UUID userId, UUID planId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_remediation_actions(?, ?)",
                RemediationRepository::mapAction,
                tenantId,
                planId));
  }

  public UUID createAction(
      UUID tenantId,
      UUID userId,
      UUID planId,
      String title,
      @Nullable String description,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate dueDate) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_remediation_action(?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                planId,
                title,
                description,
                ownerUserId,
                toSqlDate(dueDate),
                userId));
  }

  /** Full-replace action patch; false when nothing changed. */
  public boolean updateAction(
      UUID tenantId,
      UUID userId,
      UUID planId,
      UUID actionId,
      int expectedVersion,
      String title,
      @Nullable String description,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate dueDate,
      String status,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_remediation_action(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    planId,
                    actionId,
                    expectedVersion,
                    title,
                    description,
                    ownerUserId,
                    toSqlDate(dueDate),
                    status,
                    reason,
                    userId)));
  }

  /** Submits for independent review; returns the new submission version. */
  public int submitPlan(UUID tenantId, UUID userId, UUID planId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          Integer version =
              jdbc.queryForObject(
                  "SELECT public.submit_remediation_plan(?, ?, ?, ?)",
                  Integer.class,
                  tenantId,
                  planId,
                  expectedVersion,
                  userId);
          return version == null ? 0 : version;
        });
  }

  /** Records a decision + status change atomically; returns the decision id. */
  public UUID decidePlan(
      UUID tenantId,
      UUID userId,
      UUID planId,
      int expectedVersion,
      String decisionType,
      String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.decide_remediation_plan(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                planId,
                expectedVersion,
                decisionType,
                reason,
                userId));
  }

  /** Decision history in stable order; {@code planId} null reads the tenant-wide history. */
  public List<Decision> listDecisions(
      UUID tenantId, UUID userId, @Nullable UUID planId, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_remediation_decisions(?, ?, ?, ?)",
                RemediationRepository::mapDecision,
                tenantId,
                planId,
                limit,
                offset));
  }

  private static Plan mapPlan(ResultSet rs, int row) throws SQLException {
    return new Plan(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("finding_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("vendor_id", UUID.class),
        rs.getString("finding_title"),
        rs.getString("finding_status"),
        rs.getString("severity"),
        rs.getString("title"),
        rs.getString("description"),
        rs.getString("status"),
        rs.getObject("owner_user_id", UUID.class),
        toLocalDate(rs.getObject("due_date", LocalDate.class)),
        rs.getBoolean("overdue"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getInt("version"),
        rs.getInt("submission_version"),
        rs.getObject("submitted_by_user_id", UUID.class),
        toInstant(rs.getObject("submitted_at", OffsetDateTime.class)),
        rs.getInt("cycle"),
        rs.getLong("action_total"),
        rs.getLong("action_completed"),
        rs.getLong("action_blocked"),
        rs.getLong("evidence_count"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static Action mapAction(ResultSet rs, int row) throws SQLException {
    return new Action(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getString("title"),
        rs.getString("description"),
        rs.getString("status"),
        rs.getObject("owner_user_id", UUID.class),
        toLocalDate(rs.getObject("due_date", LocalDate.class)),
        rs.getBoolean("overdue"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getInt("version"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static Decision mapDecision(ResultSet rs, int row) throws SQLException {
    return new Decision(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getString("plan_title"),
        rs.getString("plan_status"),
        rs.getObject("finding_id", UUID.class),
        rs.getString("finding_title"),
        rs.getString("severity"),
        rs.getString("decision_type"),
        rs.getString("reason"),
        rs.getObject("decided_by_user_id", UUID.class),
        toInstant(rs.getObject("decided_at", OffsetDateTime.class)),
        rs.getInt("submission_version"),
        rs.getObject("previous_decision_id", UUID.class));
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static @Nullable Date toSqlDate(@Nullable LocalDate value) {
    return value == null ? null : Date.valueOf(value);
  }

  private static @Nullable LocalDate toLocalDate(@Nullable LocalDate value) {
    return value;
  }

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
