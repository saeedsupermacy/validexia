package com.validexia.scenarioexecution.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.HistoryEvent;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Instruction;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.ListQuery;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Plan;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The scenario-execution module's only door to its tables. Every method calls a SECURITY DEFINER
 * function from migration V29; the application role holds no direct grants on the execution tables.
 * Each call runs through the tenant-aware transaction manager with the tenant context set first, so
 * {@code app.tenant_id} / {@code app.user_id} are the transaction's first settings and the
 * functions' fail-closed guards see them. When the service already runs inside a transaction these
 * calls join it (REQUIRED propagation), so a claim, the domain operation, the outcome, and the
 * audit append commit together.
 */
@Repository
public class ScenarioExecutionRepository {

  /** One portfolio row plus the filtered total the list function carries on every row. */
  public record PlanRow(Plan plan, long totalCount) {}

  /**
   * The claim result: the instruction row (EXECUTING, or unchanged SUCCEEDED on idempotent replay),
   * its status before the claim, and the revalidated package-approval binding.
   */
  public record Claim(
      Instruction instruction,
      String previousStatus,
      UUID packageId,
      int approvedSubmissionVersion,
      UUID approvalDecisionId,
      boolean approvalValid) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public ScenarioExecutionRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<PlanRow> listPlans(UUID tenantId, UUID userId, ListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_execution_plans(?, ?, ?, ?, ?)",
                (rs, row) -> new PlanRow(mapPlan(rs), rs.getLong("total_count")),
                tenantId,
                query.packageId(),
                query.status(),
                query.limit(),
                query.offset()));
  }

  public Optional<Plan> getPlan(UUID tenantId, UUID userId, UUID planId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_scenario_execution_plan(?, ?)",
                    (rs, row) -> mapPlan(rs),
                    tenantId,
                    planId)
                .stream()
                .findFirst());
  }

  public UUID createPlan(UUID tenantId, UUID userId, UUID packageId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_scenario_execution_plan(?, ?, ?)",
                UUID.class,
                tenantId,
                packageId,
                userId));
  }

  public List<Instruction> listInstructions(UUID tenantId, UUID userId, UUID planId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_execution_instructions(?, ?)",
                (rs, row) -> mapInstruction(rs),
                tenantId,
                planId));
  }

  public Optional<Instruction> getInstruction(UUID tenantId, UUID userId, UUID instructionId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_scenario_execution_instruction(?, ?)",
                    (rs, row) -> mapInstruction(rs),
                    tenantId,
                    instructionId)
                .stream()
                .findFirst());
  }

  public UUID addInstruction(
      UUID tenantId,
      UUID userId,
      UUID planId,
      String actionType,
      String targetType,
      UUID targetId,
      String parametersJson,
      String idempotencyKey) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.add_scenario_execution_instruction(?, ?, ?, ?, ?,"
                    + " CAST(? AS jsonb), ?, ?)",
                UUID.class,
                tenantId,
                planId,
                actionType,
                targetType,
                targetId,
                parametersJson,
                idempotencyKey,
                userId));
  }

  public boolean updateInstructionDraft(
      UUID tenantId, UUID userId, UUID instructionId, String parametersJson) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_scenario_execution_instruction_draft(?, ?,"
                        + " CAST(? AS jsonb), ?)",
                    Boolean.class,
                    tenantId,
                    instructionId,
                    parametersJson,
                    userId)));
  }

  public boolean authorizeInstruction(UUID tenantId, UUID userId, UUID instructionId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.authorize_scenario_execution_instruction(?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    instructionId,
                    userId)));
  }

  public boolean cancelInstruction(UUID tenantId, UUID userId, UUID instructionId, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.cancel_scenario_execution_instruction(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    instructionId,
                    reason,
                    userId)));
  }

  public boolean cancelPlan(UUID tenantId, UUID userId, UUID planId, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.cancel_scenario_execution_plan(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    planId,
                    reason,
                    userId)));
  }

  /**
   * Claims the instruction for execution. Must run inside the service's execution transaction: the
   * row lock is held until that transaction commits, which is what serializes concurrent and double
   * executions.
   */
  public Claim claimInstruction(UUID tenantId, UUID userId, UUID instructionId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT * FROM public.claim_scenario_execution_instruction(?, ?, ?)",
                (rs, row) ->
                    new Claim(
                        mapInstruction(rs),
                        rs.getString("previous_status"),
                        rs.getObject("package_id", UUID.class),
                        rs.getInt("approved_submission_version"),
                        rs.getObject("approval_decision_id", UUID.class),
                        rs.getBoolean("approval_valid")),
                tenantId,
                instructionId,
                userId));
  }

  public boolean completeInstruction(
      UUID tenantId,
      UUID userId,
      UUID instructionId,
      String outcome,
      @Nullable String failureCode,
      @Nullable String failureDescription,
      @Nullable String resultType,
      @Nullable UUID resultId,
      @Nullable String resultSummaryJson) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.complete_scenario_execution_instruction(?, ?, ?, ?, ?, ?,"
                        + " ?, CAST(? AS jsonb), ?)",
                    Boolean.class,
                    tenantId,
                    instructionId,
                    outcome,
                    failureCode,
                    failureDescription,
                    resultType,
                    resultId,
                    resultSummaryJson,
                    userId)));
  }

  public boolean setPlanStatus(UUID tenantId, UUID userId, UUID planId, String status) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.set_scenario_execution_plan_status(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    planId,
                    status,
                    userId)));
  }

  public List<HistoryEvent> listHistory(
      UUID tenantId, UUID userId, UUID planId, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_execution_history(?, ?, ?, ?)",
                (rs, row) -> mapHistory(rs),
                tenantId,
                planId,
                limit,
                offset));
  }

  private static Plan mapPlan(ResultSet rs) throws SQLException {
    return new Plan(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("package_id", UUID.class),
        rs.getString("package_title"),
        rs.getString("package_status"),
        rs.getInt("approved_submission_version"),
        rs.getObject("approval_decision_id", UUID.class),
        rs.getString("status"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("cancelled_by_user_id", UUID.class),
        toInstant(rs.getObject("cancelled_at", OffsetDateTime.class)),
        rs.getString("cancel_reason"),
        rs.getLong("instruction_total"),
        rs.getLong("instruction_proposed"),
        rs.getLong("instruction_authorized"),
        rs.getLong("instruction_succeeded"),
        rs.getLong("instruction_failed"),
        rs.getLong("instruction_blocked"),
        rs.getLong("instruction_cancelled"),
        rs.getInt("version"),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private Instruction mapInstruction(ResultSet rs) throws SQLException {
    return new Instruction(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getString("action_type"),
        rs.getString("target_type"),
        rs.getObject("target_id", UUID.class),
        parseJson(rs.getString("parameters")),
        rs.getString("status"),
        rs.getString("idempotency_key"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("authorized_by_user_id", UUID.class),
        toInstant(rs.getObject("authorized_at", OffsetDateTime.class)),
        rs.getObject("executed_by_user_id", UUID.class),
        toInstant(rs.getObject("executed_at", OffsetDateTime.class)),
        rs.getInt("attempt_count"),
        rs.getString("failure_code"),
        rs.getString("failure_description"),
        rs.getString("result_type"),
        rs.getObject("result_id", UUID.class),
        parseJsonNullable(rs.getString("result_summary")),
        rs.getObject("cancelled_by_user_id", UUID.class),
        toInstant(rs.getObject("cancelled_at", OffsetDateTime.class)),
        rs.getString("cancel_reason"),
        null,
        rs.getInt("version"),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private HistoryEvent mapHistory(ResultSet rs) throws SQLException {
    return new HistoryEvent(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getObject("instruction_id", UUID.class),
        rs.getString("event_type"),
        rs.getObject("actor_user_id", UUID.class),
        parseJson(rs.getString("details")),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)));
  }

  private JsonNode parseJson(@Nullable String value) {
    if (value == null) {
      return json.createObjectNode();
    }
    return json.readTree(value);
  }

  private @Nullable JsonNode parseJsonNullable(@Nullable String value) {
    return value == null ? null : json.readTree(value);
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  private static Instant requireInstant(@Nullable OffsetDateTime value) {
    if (value == null) {
      throw new IllegalStateException("a required timestamp column was null");
    }
    return value.toInstant();
  }
}
