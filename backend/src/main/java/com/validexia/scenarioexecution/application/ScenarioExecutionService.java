package com.validexia.scenarioexecution.application;

import com.validexia.audit.AuditService;
import com.validexia.monitoring.application.MonitoringData;
import com.validexia.monitoring.application.MonitoringService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.remediation.application.RemediationData;
import com.validexia.remediation.application.RemediationService;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Capability;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Detail;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.HistoryEvent;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Instruction;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.ListQuery;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Page;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Plan;
import com.validexia.scenarioexecution.application.ScenarioExecutionData.Precondition;
import com.validexia.scenarioexecution.infrastructure.ScenarioExecutionRepository;
import com.validexia.scenarioexecution.infrastructure.ScenarioExecutionRepository.Claim;
import com.validexia.scenarioexecution.infrastructure.ScenarioExecutionRepository.PlanRow;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Application layer for decision execution and follow-through (V29, M3.19). The API layer talks to
 * this service, never to the repository directly.
 *
 * <p>Boundary: package approval confirms independent review of the proposal; operational execution
 * requires separate authorization. Three distinct human acts are recorded separately — package
 * approval (M3.18), per-instruction execution authorization (manager, never the instruction
 * author), and execution itself. Nothing executes on approval or authorization, and there is no
 * automation, queue, schedule, or external call.
 *
 * <p>Only the verified allowlist in {@link #capabilities()} can execute, each through the existing
 * M3.13 remediation / M3.14 monitoring service so domain rules, permissions, and audit are reused
 * rather than duplicated. Risk acceptance stays with the M3.13 decision workflow; grant revocation
 * and vendor status changes are excluded and rejected as unsupported, never simulated. Domain
 * permissions are never weakened: the executor must satisfy the same rule the domain operation
 * enforces, checked at execution time and again inside the domain function.
 *
 * <p>Execution guarantee: claim (row lock), approval/target/permission revalidation, the domain
 * operation, its audit append, the instruction outcome, history, and the derived plan status commit
 * in ONE transaction. The domain operation runs under a savepoint so a domain refusal can be
 * recorded as FAILED/BLOCKED in that same transaction. A concurrent or double execution serializes
 * on the claim lock and then returns the committed outcome; retrying after success returns the
 * original result and creates no second domain record. Partial execution is honest per instruction;
 * there is no auto-retry, auto-skip, or compensation/undo.
 *
 * <p>Role matrix (no new global roles):
 *
 * <ul>
 *   <li>Any active member: read plans/instructions/history/capabilities; create a plan from an
 *       approved package; execute an authorized instruction when the domain operation permits that
 *       actor.
 *   <li>Plan creator or manager (owner/admin): propose/edit/cancel instructions, cancel the plan.
 *   <li>Manager only, never the instruction author: authorize an instruction.
 * </ul>
 *
 * <p>Cross-tenant ids are indistinguishable from missing ones (404).
 */
@Service
public class ScenarioExecutionService {

  private static final Set<String> PLAN_STATUSES =
      Set.of("DRAFT", "READY", "PARTIALLY_EXECUTED", "COMPLETED", "CANCELLED", "BLOCKED");
  private static final Set<String> CADENCES =
      Set.of("WEEKLY", "MONTHLY", "QUARTERLY", "SEMIANNUALLY", "ANNUALLY");
  private static final Set<String> REVIEW_OUTCOMES =
      Set.of("NO_CHANGE", "ISSUE_IDENTIFIED", "FOLLOW_UP_REQUIRED");
  private static final String ENTITY_TYPE = "scenario_execution_plan";
  private static final String INSTRUCTION_ENTITY_TYPE = "scenario_execution_instruction";

  /** Allowlisted action -> target type. Anything else is unsupported and rejected. */
  private static final Map<String, String> ACTION_TARGETS =
      Map.of(
          "REMEDIATION_PLAN_CREATE", "ASSESSMENT_FINDING",
          "REMEDIATION_ACTION_CREATE", "REMEDIATION_PLAN",
          "REMEDIATION_OWNER_ASSIGN", "REMEDIATION_PLAN",
          "MONITORING_OWNER_ASSIGN", "MONITORING_RECORD",
          "MONITORING_CADENCE_CHANGE", "MONITORING_RECORD",
          "MONITORING_FOLLOW_UP_REVIEW", "MONITORING_RECORD");

  private final ScenarioExecutionRepository execution;
  private final RemediationService remediation;
  private final MonitoringService monitoring;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final TransactionTemplate nestedTransactions;
  private final ObjectMapper json = new ObjectMapper();

  public ScenarioExecutionService(
      ScenarioExecutionRepository execution,
      RemediationService remediation,
      MonitoringService monitoring,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.execution = execution;
    this.remediation = remediation;
    this.monitoring = monitoring;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.nestedTransactions = new TransactionTemplate(transactionManager);
    this.nestedTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  /** The Execution Capability Matrix: supported actions and honest exclusions. */
  public List<Capability> capabilities() {
    return List.of(
        new Capability(
            "REMEDIATION_PLAN_CREATE",
            "Create remediation plan",
            true,
            "M3.13 create remediation plan",
            "Any active member may execute; finding must be Approved; one active plan per"
                + " finding (database-enforced)",
            "Explicit title, owner, and due date from the authorized parameters."),
        new Capability(
            "REMEDIATION_ACTION_CREATE",
            "Create remediation action",
            true,
            "M3.13 create remediation action",
            "Executor must be the plan owner, its creator, or a manager",
            "Born NOT_STARTED; never completed on create; no silent status change."),
        new Capability(
            "REMEDIATION_OWNER_ASSIGN",
            "Assign remediation plan owner",
            true,
            "M3.13 plan owner reassignment",
            "Manager-only with reason (domain rule, enforced at execution)",
            "Reassigning a submitted plan withdraws its submission, per M3.13."),
        new Capability(
            "MONITORING_OWNER_ASSIGN",
            "Assign monitoring owner",
            true,
            "M3.14 monitoring owner reassignment",
            "Manager-only with reason (domain rule, enforced at execution)",
            "History and cadence are preserved."),
        new Capability(
            "MONITORING_CADENCE_CHANGE",
            "Change monitoring cadence",
            true,
            "M3.14 monitoring cadence change",
            "Executor must be the monitoring owner, its creator, or a manager; reason required",
            "Next review date is re-derived by the existing workflow; overdue stays derived."),
        new Capability(
            "MONITORING_FOLLOW_UP_REVIEW",
            "Record monitoring follow-up review",
            true,
            "M3.14 monitoring review",
            "Executor must be the monitoring owner or a manager; record must be ACTIVE",
            "Issue outcomes generate the existing MONITORING_REVIEW_ISSUE risk event."),
        new Capability(
            "RISK_ACCEPTANCE",
            "Accept risk",
            false,
            null,
            "Routed to the M3.13 remediation decision workflow only",
            "Never duplicated here: risk acceptance is a remediation decision on a submitted"
                + " plan, not an execution instruction."),
        new Capability(
            "GRANT_REVOCATION",
            "Revoke access grant",
            false,
            null,
            "Excluded",
            "No verified safe operation is wired to this layer; blocked, never simulated."),
        new Capability(
            "VENDOR_STATUS_CHANGE",
            "Change vendor status",
            false,
            null,
            "Excluded",
            "Unsupported in this layer; blocked, never simulated."));
  }

  public Page listPlans(UUID tenantId, UUID userId, ListQuery query) {
    if (query.status() != null && !PLAN_STATUSES.contains(query.status())) {
      throw ApiException.validation("status must be one of " + PLAN_STATUSES);
    }
    List<PlanRow> rows = call(() -> execution.listPlans(tenantId, userId, query));
    long total;
    if (!rows.isEmpty()) {
      total = rows.get(0).totalCount();
    } else if (query.offset() > 0) {
      List<PlanRow> first =
          call(
              () ->
                  execution.listPlans(
                      tenantId, userId, new ListQuery(query.packageId(), query.status(), 1, 0)));
      total = first.isEmpty() ? 0 : first.get(0).totalCount();
    } else {
      total = 0;
    }
    return new Page(
        rows.stream().map(PlanRow::plan).toList(), total, query.limit(), query.offset());
  }

  public Detail detail(UUID tenantId, UUID userId, @Nullable String tenantRole, UUID planId) {
    Plan plan = requirePlan(tenantId, userId, planId);
    List<Instruction> instructions =
        call(() -> execution.listInstructions(tenantId, userId, planId)).stream()
            .map(instruction -> withPrecondition(tenantId, userId, tenantRole, instruction))
            .toList();
    return new Detail(
        plan, instructions, call(() -> execution.listHistory(tenantId, userId, planId, 500, 0)));
  }

  public List<HistoryEvent> history(
      UUID tenantId, UUID userId, UUID planId, int limit, int offset) {
    requirePlan(tenantId, userId, planId);
    return call(() -> execution.listHistory(tenantId, userId, planId, limit, offset));
  }

  /** Creates a DRAFT plan from an approved package. Executes nothing. */
  public Detail createPlan(
      UUID tenantId, UUID userId, @Nullable String tenantRole, UUID packageId) {
    if (packageId == null) {
      throw ApiException.validation("packageId is required");
    }
    UUID planId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id = execution.createPlan(tenantId, userId, packageId);
              Plan plan = requirePlan(tenantId, userId, id);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("packageId", packageId.toString());
              details.put("approvedSubmissionVersion", plan.approvedSubmissionVersion());
              details.put("approvalDecisionId", plan.approvalDecisionId().toString());
              details.put("approvalIsExecutionAuthorization", false);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "SCENARIO_EXECUTION_PLAN_CREATED",
                  ENTITY_TYPE,
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /**
   * Proposes one instruction. The target must exist in the tenant and the parameters must match the
   * action's allowlist; expected-current values for owner/cadence changes are pinned server-side
   * from the target's current state so a later change blocks execution instead of executing stale.
   * Replaying the same idempotency key with identical content returns the existing instruction.
   */
  public Detail addInstruction(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID planId,
      String actionType,
      UUID targetId,
      @Nullable JsonNode parameters,
      String idempotencyKey) {
    String targetType = requireSupportedAction(actionType);
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
      throw ApiException.validation("idempotencyKey is required (at most 200 characters)");
    }
    ObjectNode params = validateParameters(actionType, parameters);
    inTransaction(
        tenantId,
        userId,
        () -> {
          requirePlan(tenantId, userId, planId);
          // Idempotent replay of an identical proposal returns the existing instruction
          // without a duplicate audit append; the database unique key is the race backstop.
          boolean replay =
              execution.listInstructions(tenantId, userId, planId).stream()
                  .anyMatch(
                      existing ->
                          existing.idempotencyKey().equals(idempotencyKey.trim())
                              && existing.actionType().equals(actionType)
                              && existing.targetId().equals(targetId)
                              && paramsMatch(existing.parameters(), params));
          if (replay) {
            return null;
          }
          pinExpectedCurrent(tenantId, userId, actionType, targetId, params);
          UUID instructionId =
              execution.addInstruction(
                  tenantId,
                  userId,
                  planId,
                  actionType,
                  targetType,
                  targetId,
                  json.writeValueAsString(params),
                  idempotencyKey.trim());
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("planId", planId.toString());
          details.put("actionType", actionType);
          details.put("targetType", targetType);
          details.put("targetId", targetId.toString());
          details.put("idempotencyKey", idempotencyKey.trim());
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_EXECUTION_INSTRUCTION_PROPOSED",
              INSTRUCTION_ENTITY_TYPE,
              instructionId.toString(),
              detailsJson(details));
          recomputePlanStatus(tenantId, userId, planId);
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /** Updates a still-PROPOSED instruction's parameters; frozen after authorization. */
  public Detail updateInstructionDraft(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID planId,
      UUID instructionId,
      @Nullable JsonNode parameters) {
    inTransaction(
        tenantId,
        userId,
        () -> {
          Instruction before = requireInstruction(tenantId, userId, planId, instructionId);
          ObjectNode params = validateParameters(before.actionType(), parameters);
          pinExpectedCurrent(tenantId, userId, before.actionType(), before.targetId(), params);
          boolean changed =
              execution.updateInstructionDraft(
                  tenantId, userId, instructionId, json.writeValueAsString(params));
          if (changed) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("planId", planId.toString());
            details.put("actionType", before.actionType());
            audit.appendForTenant(
                tenantId,
                userId,
                "SCENARIO_EXECUTION_INSTRUCTION_UPDATED",
                INSTRUCTION_ENTITY_TYPE,
                instructionId.toString(),
                detailsJson(details));
          }
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /**
   * Authorizes one instruction: manager-only, never its author, package approval revalidated in the
   * database. Authorization is not execution and changes no domain record.
   */
  public Detail authorize(
      UUID tenantId, UUID userId, @Nullable String tenantRole, UUID planId, UUID instructionId) {
    ReviewerRole.require(tenantRole);
    inTransaction(
        tenantId,
        userId,
        () -> {
          Plan plan = requirePlan(tenantId, userId, planId);
          Instruction before = requireInstruction(tenantId, userId, planId, instructionId);
          execution.authorizeInstruction(tenantId, userId, instructionId);
          Map<String, Object> details = provenance(plan, before);
          details.put("authorizedByUserId", userId.toString());
          details.put("authorizationIsExecution", false);
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_EXECUTION_INSTRUCTION_AUTHORIZED",
              INSTRUCTION_ENTITY_TYPE,
              instructionId.toString(),
              detailsJson(details));
          recomputePlanStatus(tenantId, userId, planId);
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /** Cancels one pending instruction with a reason; succeeded instructions cannot be cancelled. */
  public Detail cancelInstruction(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID planId,
      UUID instructionId,
      String reason) {
    requireReason(reason);
    inTransaction(
        tenantId,
        userId,
        () -> {
          Plan plan = requirePlan(tenantId, userId, planId);
          Instruction before = requireInstruction(tenantId, userId, planId, instructionId);
          execution.cancelInstruction(tenantId, userId, instructionId, reason.trim());
          Map<String, Object> details = provenance(plan, before);
          details.put("previousStatus", before.status());
          details.put("reason", reason.trim());
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_EXECUTION_INSTRUCTION_CANCELLED",
              INSTRUCTION_ENTITY_TYPE,
              instructionId.toString(),
              detailsJson(details));
          recomputePlanStatus(tenantId, userId, planId);
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /** Cancels the plan and its pending instructions; succeeded history stands. */
  public Detail cancelPlan(
      UUID tenantId, UUID userId, @Nullable String tenantRole, UUID planId, String reason) {
    requireReason(reason);
    inTransaction(
        tenantId,
        userId,
        () -> {
          Plan before = requirePlan(tenantId, userId, planId);
          execution.cancelPlan(tenantId, userId, planId, reason.trim());
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("packageId", before.packageId().toString());
          details.put("previousStatus", before.status());
          details.put("reason", reason.trim());
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_EXECUTION_PLAN_CANCELLED",
              ENTITY_TYPE,
              planId.toString(),
              detailsJson(details));
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /**
   * Executes (or explicitly retries) one authorized instruction. The outcome — SUCCEEDED, FAILED,
   * or BLOCKED with a code and explanation — is returned as data, never as a fabricated success.
   * Executing an already-succeeded instruction returns the original result unchanged.
   */
  public Detail execute(
      UUID tenantId, UUID userId, @Nullable String tenantRole, UUID planId, UUID instructionId) {
    inTransaction(
        tenantId,
        userId,
        () -> {
          Plan plan = requirePlan(tenantId, userId, planId);
          requireInstruction(tenantId, userId, planId, instructionId);
          Claim claim = execution.claimInstruction(tenantId, userId, instructionId);
          Instruction instruction = claim.instruction();
          if ("SUCCEEDED".equals(claim.previousStatus())) {
            return null; // Idempotent replay: original result stands, nothing re-executes.
          }
          Map<String, Object> started = provenance(plan, instruction);
          started.put("attempt", instruction.attemptCount());
          started.put("previousStatus", claim.previousStatus());
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_EXECUTION_STARTED",
              INSTRUCTION_ENTITY_TYPE,
              instructionId.toString(),
              detailsJson(started));

          Outcome outcome;
          if (!claim.approvalValid()) {
            outcome =
                Outcome.blocked(
                    "PACKAGE_APPROVAL_INVALID",
                    "The package approval for this execution plan is no longer valid; execution"
                        + " is blocked and no domain record was changed.");
          } else {
            Precondition precondition =
                checkPrecondition(tenantId, userId, tenantRole, instruction);
            if (!precondition.satisfied()) {
              outcome = Outcome.blocked(precondition.code(), precondition.message());
            } else {
              outcome = runDomainOperation(tenantId, userId, instruction);
            }
          }

          execution.completeInstruction(
              tenantId,
              userId,
              instructionId,
              outcome.status(),
              outcome.failureCode(),
              outcome.failureDescription(),
              outcome.resultType(),
              outcome.resultId(),
              outcome.resultSummary() == null
                  ? null
                  : json.writeValueAsString(outcome.resultSummary()));
          Map<String, Object> details = provenance(plan, instruction);
          details.put("attempt", instruction.attemptCount());
          details.put("outcome", outcome.status());
          details.put("failureCode", outcome.failureCode());
          details.put("failureDescription", outcome.failureDescription());
          details.put("resultType", outcome.resultType());
          details.put(
              "resultId", outcome.resultId() == null ? null : outcome.resultId().toString());
          audit.appendForTenant(
              tenantId,
              userId,
              switch (outcome.status()) {
                case "SUCCEEDED" -> "SCENARIO_EXECUTION_SUCCEEDED";
                case "FAILED" -> "SCENARIO_EXECUTION_FAILED";
                default -> "SCENARIO_EXECUTION_BLOCKED";
              },
              INSTRUCTION_ENTITY_TYPE,
              instructionId.toString(),
              detailsJson(details));
          recomputePlanStatus(tenantId, userId, planId);
          return null;
        });
    return detail(tenantId, userId, tenantRole, planId);
  }

  /** One execution outcome, recorded verbatim on the instruction. */
  private record Outcome(
      String status,
      @Nullable String failureCode,
      @Nullable String failureDescription,
      @Nullable String resultType,
      @Nullable UUID resultId,
      @Nullable Map<String, Object> resultSummary) {

    static Outcome succeeded(String resultType, UUID resultId, Map<String, Object> summary) {
      return new Outcome("SUCCEEDED", null, null, resultType, resultId, summary);
    }

    static Outcome failed(String code, String description) {
      return new Outcome("FAILED", code, description, null, null, null);
    }

    static Outcome blocked(@Nullable String code, @Nullable String description) {
      return new Outcome(
          "BLOCKED",
          code == null ? "PRECONDITION_NOT_MET" : code,
          description == null ? "A precondition is not met." : description,
          null,
          null,
          null);
    }
  }

  /**
   * Runs the domain operation through the existing remediation/monitoring service under a
   * savepoint: a domain refusal rolls back only the domain operation (and its audit), leaving the
   * execution transaction able to record the FAILED/BLOCKED outcome. Known precondition conflicts
   * that raced the revalidation are BLOCKED, not FAILED.
   */
  private Outcome runDomainOperation(UUID tenantId, UUID userId, Instruction instruction) {
    try {
      return nestedTransactions.execute(
          tx -> performDomainOperation(tenantId, userId, instruction));
    } catch (ApiException e) {
      if ("ACTIVE_PLAN_EXISTS".equals(e.code())) {
        return Outcome.blocked(
            "ACTIVE_PLAN_EXISTS",
            "An active remediation plan already exists for this finding; no duplicate was"
                + " created.");
      }
      return Outcome.failed(
          e.code(), e.getMessage() == null ? "The domain operation refused." : e.getMessage());
    } catch (DataAccessException e) {
      ApiException translated = translate(e);
      return Outcome.failed(
          translated.code(),
          translated.getMessage() == null
              ? "The domain operation refused."
              : translated.getMessage());
    }
  }

  private Outcome performDomainOperation(UUID tenantId, UUID userId, Instruction instruction) {
    JsonNode params = instruction.parameters();
    return switch (instruction.actionType()) {
      case "REMEDIATION_PLAN_CREATE" -> {
        RemediationData.Plan plan =
            remediation.createPlan(
                tenantId,
                userId,
                instruction.targetId(),
                requiredText(params, "title"),
                text(params, "description"),
                requiredUuid(params, "ownerUserId"),
                date(params, "dueDate"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("findingId", instruction.targetId().toString());
        summary.put("title", plan.title());
        summary.put("ownerUserId", plan.ownerUserId().toString());
        summary.put("status", plan.status());
        yield Outcome.succeeded("REMEDIATION_PLAN", plan.id(), summary);
      }
      case "REMEDIATION_ACTION_CREATE" -> {
        RemediationData.Action action =
            remediation.createAction(
                tenantId,
                userId,
                instruction.targetId(),
                requiredText(params, "title"),
                text(params, "description"),
                uuid(params, "ownerUserId"),
                date(params, "dueDate"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("planId", instruction.targetId().toString());
        summary.put("title", action.title());
        summary.put("status", action.status());
        yield Outcome.succeeded("REMEDIATION_ACTION", action.id(), summary);
      }
      case "REMEDIATION_OWNER_ASSIGN" -> {
        RemediationData.Plan before = remediationPlan(tenantId, userId, instruction.targetId());
        String status =
            "SUBMITTED_FOR_REVIEW".equals(before.status()) ? "IN_PROGRESS" : before.status();
        RemediationData.Plan after =
            remediation.updatePlan(
                tenantId,
                userId,
                before.id(),
                before.version(),
                before.title(),
                before.description(),
                requiredUuid(params, "newOwnerUserId"),
                before.dueDate(),
                status,
                requiredText(params, "reason"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("previousOwnerUserId", before.ownerUserId().toString());
        summary.put("newOwnerUserId", after.ownerUserId().toString());
        summary.put("previousStatus", before.status());
        summary.put("status", after.status());
        yield Outcome.succeeded("REMEDIATION_PLAN", after.id(), summary);
      }
      case "MONITORING_OWNER_ASSIGN", "MONITORING_CADENCE_CHANGE" -> {
        MonitoringData.Record before = monitoringRecord(tenantId, userId, instruction.targetId());
        boolean ownerChange = "MONITORING_OWNER_ASSIGN".equals(instruction.actionType());
        MonitoringData.Record after =
            monitoring.updateRecord(
                tenantId,
                userId,
                before.id(),
                before.version(),
                ownerChange ? requiredUuid(params, "newOwnerUserId") : before.ownerUserId(),
                ownerChange ? before.cadence() : requiredText(params, "newCadence"),
                before.notes(),
                requiredText(params, "reason"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("previousOwnerUserId", before.ownerUserId().toString());
        summary.put("newOwnerUserId", after.ownerUserId().toString());
        summary.put("previousCadence", before.cadence());
        summary.put("newCadence", after.cadence());
        summary.put("nextReviewAt", after.nextReviewAt().toString());
        yield Outcome.succeeded("MONITORING_RECORD", after.id(), summary);
      }
      case "MONITORING_FOLLOW_UP_REVIEW" -> {
        Set<UUID> beforeIds = new HashSet<>();
        monitoring
            .recordDetail(tenantId, userId, instruction.targetId())
            .reviews()
            .forEach(review -> beforeIds.add(review.id()));
        MonitoringData.RecordDetail after =
            monitoring.createReview(
                tenantId,
                userId,
                instruction.targetId(),
                requiredText(params, "outcome"),
                text(params, "notes"));
        MonitoringData.Review created =
            after.reviews().stream()
                .filter(review -> !beforeIds.contains(review.id()))
                .findFirst()
                .orElseThrow(
                    () -> new IllegalStateException("the recorded review could not be identified"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("monitoringRecordId", instruction.targetId().toString());
        summary.put("outcome", created.outcome());
        summary.put("nextReviewAt", after.record().nextReviewAt().toString());
        yield Outcome.succeeded("MONITORING_REVIEW", created.id(), summary);
      }
      default ->
          throw new ApiException(
              HttpStatus.BAD_REQUEST,
              "UNSUPPORTED_ACTION",
              "Unsupported execution action: " + instruction.actionType());
    };
  }

  /**
   * Execution-time revalidation of target tenant/state and executor permission, mirroring the
   * domain rules (the domain function enforces them again). A changed target blocks with a reason;
   * stale instructions never execute.
   */
  private Precondition checkPrecondition(
      UUID tenantId, UUID userId, @Nullable String tenantRole, Instruction instruction) {
    boolean manager = ReviewerRole.isReviewer(tenantRole);
    JsonNode params = instruction.parameters();
    try {
      return switch (instruction.actionType()) {
        case "REMEDIATION_PLAN_CREATE" -> {
          RemediationData.EligibleFinding finding =
              remediation.eligibleFindings(tenantId, userId).stream()
                  .filter(candidate -> candidate.findingId().equals(instruction.targetId()))
                  .findFirst()
                  .orElse(null);
          if (finding == null) {
            yield blocked(
                "TARGET_NOT_ELIGIBLE",
                "The target finding is not an approved finding in this tenant.");
          }
          if (finding.hasActivePlan()) {
            yield blocked(
                "ACTIVE_PLAN_EXISTS",
                "An active remediation plan already exists for this finding; no duplicate will"
                    + " be created.");
          }
          yield satisfied();
        }
        case "REMEDIATION_ACTION_CREATE" -> {
          RemediationData.Plan plan = remediationPlan(tenantId, userId, instruction.targetId());
          if ("CLOSED".equals(plan.status()) || "RISK_ACCEPTED".equals(plan.status())) {
            yield blocked(
                "TARGET_STATE_CHANGED",
                "The remediation plan is " + plan.status() + " and cannot gain actions.");
          }
          if (!manager
              && !userId.equals(plan.ownerUserId())
              && !userId.equals(plan.createdByUserId())) {
            yield blocked(
                "EXECUTOR_NOT_PERMITTED",
                "Only the plan owner, its creator, or a manager can add actions; a permitted"
                    + " actor can retry this instruction.");
          }
          yield satisfied();
        }
        case "REMEDIATION_OWNER_ASSIGN" -> {
          RemediationData.Plan plan = remediationPlan(tenantId, userId, instruction.targetId());
          if ("CLOSED".equals(plan.status()) || "RISK_ACCEPTED".equals(plan.status())) {
            yield blocked(
                "TARGET_STATE_CHANGED",
                "The remediation plan is " + plan.status() + " and cannot be reassigned.");
          }
          if (!manager) {
            yield blocked(
                "EXECUTOR_NOT_PERMITTED",
                "Only a manager (owner or admin) can reassign the plan owner; a manager can"
                    + " retry this instruction.");
          }
          UUID expected = uuid(params, "expectedCurrentOwnerUserId");
          if (expected != null && !expected.equals(plan.ownerUserId())) {
            yield blocked(
                "TARGET_CHANGED",
                "The plan owner changed since this instruction was proposed; cancel it and"
                    + " propose a new instruction against the current owner.");
          }
          if (plan.ownerUserId().equals(uuid(params, "newOwnerUserId"))) {
            yield blocked(
                "TARGET_UNCHANGED",
                "The plan is already owned by the proposed owner; nothing to execute.");
          }
          yield satisfied();
        }
        case "MONITORING_OWNER_ASSIGN" -> {
          MonitoringData.Record record = monitoringRecord(tenantId, userId, instruction.targetId());
          if ("CLOSED".equals(record.status())) {
            yield blocked(
                "TARGET_STATE_CHANGED", "The monitoring record is CLOSED and cannot be edited.");
          }
          if (!manager) {
            yield blocked(
                "EXECUTOR_NOT_PERMITTED",
                "Only a manager (owner or admin) can reassign the monitoring owner; a manager"
                    + " can retry this instruction.");
          }
          UUID expected = uuid(params, "expectedCurrentOwnerUserId");
          if (expected != null && !expected.equals(record.ownerUserId())) {
            yield blocked(
                "TARGET_CHANGED",
                "The monitoring owner changed since this instruction was proposed; cancel it"
                    + " and propose a new instruction against the current owner.");
          }
          if (record.ownerUserId().equals(uuid(params, "newOwnerUserId"))) {
            yield blocked(
                "TARGET_UNCHANGED",
                "The monitoring record is already owned by the proposed owner; nothing to"
                    + " execute.");
          }
          yield satisfied();
        }
        case "MONITORING_CADENCE_CHANGE" -> {
          MonitoringData.Record record = monitoringRecord(tenantId, userId, instruction.targetId());
          if ("CLOSED".equals(record.status())) {
            yield blocked(
                "TARGET_STATE_CHANGED", "The monitoring record is CLOSED and cannot be edited.");
          }
          if (!manager
              && !userId.equals(record.ownerUserId())
              && !userId.equals(record.createdByUserId())) {
            yield blocked(
                "EXECUTOR_NOT_PERMITTED",
                "Only the monitoring owner, its creator, or a manager can change the cadence;"
                    + " a permitted actor can retry this instruction.");
          }
          String expected = text(params, "expectedCurrentCadence");
          if (expected != null && !expected.equals(record.cadence())) {
            yield blocked(
                "TARGET_CHANGED",
                "The monitoring cadence changed since this instruction was proposed; cancel it"
                    + " and propose a new instruction against the current cadence.");
          }
          if (record.cadence().equals(text(params, "newCadence"))) {
            yield blocked(
                "TARGET_UNCHANGED",
                "The monitoring record already has the proposed cadence; nothing to execute.");
          }
          yield satisfied();
        }
        case "MONITORING_FOLLOW_UP_REVIEW" -> {
          MonitoringData.Record record = monitoringRecord(tenantId, userId, instruction.targetId());
          if (!"ACTIVE".equals(record.status())) {
            yield blocked(
                "TARGET_STATE_CHANGED",
                "Only an ACTIVE monitoring record can be reviewed; this record is "
                    + record.status()
                    + ".");
          }
          if (!manager && !userId.equals(record.ownerUserId())) {
            yield blocked(
                "EXECUTOR_NOT_PERMITTED",
                "Only the monitoring owner or a manager can complete this review; a permitted"
                    + " actor can retry this instruction.");
          }
          yield satisfied();
        }
        default ->
            blocked(
                "UNSUPPORTED_ACTION", "Unsupported execution action: " + instruction.actionType());
      };
    } catch (ApiException e) {
      if (e.status() == HttpStatus.NOT_FOUND) {
        return blocked("TARGET_NOT_FOUND", "The target record does not exist in this tenant.");
      }
      throw e;
    }
  }

  private static Precondition satisfied() {
    return new Precondition(true, null, null);
  }

  private static Precondition blocked(String code, String message) {
    return new Precondition(false, code, message);
  }

  /** Live precondition for pending instructions at read time; terminal ones carry none. */
  private Instruction withPrecondition(
      UUID tenantId, UUID userId, @Nullable String tenantRole, Instruction instruction) {
    if (!Set.of("PROPOSED", "AUTHORIZED", "FAILED", "BLOCKED").contains(instruction.status())) {
      return instruction;
    }
    Precondition precondition;
    try {
      precondition = checkPrecondition(tenantId, userId, tenantRole, instruction);
    } catch (RuntimeException e) {
      precondition =
          blocked("PRECONDITION_UNAVAILABLE", "Preconditions could not be assessed right now.");
    }
    return new Instruction(
        instruction.id(),
        instruction.tenantId(),
        instruction.planId(),
        instruction.actionType(),
        instruction.targetType(),
        instruction.targetId(),
        instruction.parameters(),
        instruction.status(),
        instruction.idempotencyKey(),
        instruction.createdByUserId(),
        instruction.authorizedByUserId(),
        instruction.authorizedAt(),
        instruction.executedByUserId(),
        instruction.executedAt(),
        instruction.attemptCount(),
        instruction.failureCode(),
        instruction.failureDescription(),
        instruction.resultType(),
        instruction.resultId(),
        instruction.resultSummary(),
        instruction.cancelledByUserId(),
        instruction.cancelledAt(),
        instruction.cancelReason(),
        precondition,
        instruction.version(),
        instruction.createdAt(),
        instruction.updatedAt());
  }

  /**
   * Derives and persists the plan status from instruction states after a transition. COMPLETED only
   * when every instruction succeeded or was explicitly cancelled (with at least one success);
   * all-cancelled is CANCELLED; some succeeded with outstanding work is PARTIALLY_EXECUTED; nothing
   * executable left but failures outstanding is BLOCKED; proposed work remaining is DRAFT;
   * otherwise READY.
   */
  private void recomputePlanStatus(UUID tenantId, UUID userId, UUID planId) {
    Plan plan = requirePlan(tenantId, userId, planId);
    if ("COMPLETED".equals(plan.status()) || "CANCELLED".equals(plan.status())) {
      return;
    }
    List<Instruction> instructions = execution.listInstructions(tenantId, userId, planId);
    long proposed = count(instructions, "PROPOSED");
    long authorized = count(instructions, "AUTHORIZED");
    long succeeded = count(instructions, "SUCCEEDED");
    long failed = count(instructions, "FAILED");
    long blockedCount = count(instructions, "BLOCKED");
    long cancelled = count(instructions, "CANCELLED");
    String status;
    if (instructions.isEmpty()) {
      status = "DRAFT";
    } else if (succeeded > 0 && proposed + authorized + failed + blockedCount == 0) {
      status = "COMPLETED";
    } else if (cancelled == instructions.size()) {
      status = "CANCELLED";
    } else if (succeeded > 0) {
      status = "PARTIALLY_EXECUTED";
    } else if ((failed + blockedCount) > 0 && proposed + authorized == 0) {
      status = "BLOCKED";
    } else if (proposed > 0) {
      status = "DRAFT";
    } else {
      status = "READY";
    }
    execution.setPlanStatus(tenantId, userId, planId, status);
  }

  private static long count(List<Instruction> instructions, String status) {
    return instructions.stream().filter(i -> status.equals(i.status())).count();
  }

  // -- Parameter validation ----------------------------------------------------
  // Strict per-action allowlists: unknown keys, wrong types, and over-length
  // values are rejected, so no secret or arbitrary payload can ride along.
  // Expected-current pins are server-written and stripped from client input.

  private String requireSupportedAction(@Nullable String actionType) {
    String targetType = actionType == null ? null : ACTION_TARGETS.get(actionType);
    if (targetType == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "UNSUPPORTED_ACTION",
          "Unsupported execution action: "
              + actionType
              + ". Risk acceptance routes to the M3.13 remediation decision workflow; grant"
              + " revocation and vendor status changes are excluded and never simulated.");
    }
    return targetType;
  }

  private ObjectNode validateParameters(String actionType, @Nullable JsonNode parameters) {
    if (parameters == null || !parameters.isObject()) {
      throw ApiException.validation("parameters must be an object");
    }
    Set<String> allowed =
        switch (actionType) {
          case "REMEDIATION_PLAN_CREATE", "REMEDIATION_ACTION_CREATE" ->
              Set.of("title", "description", "ownerUserId", "dueDate");
          case "REMEDIATION_OWNER_ASSIGN", "MONITORING_OWNER_ASSIGN" ->
              Set.of("newOwnerUserId", "reason");
          case "MONITORING_CADENCE_CHANGE" -> Set.of("newCadence", "reason");
          case "MONITORING_FOLLOW_UP_REVIEW" -> Set.of("outcome", "notes");
          default -> Set.of();
        };
    ObjectNode params = json.createObjectNode();
    for (String field : parameters.propertyNames()) {
      if (!allowed.contains(field)) {
        throw ApiException.validation("parameter '" + field + "' is not allowed for " + actionType);
      }
      JsonNode value = parameters.get(field);
      if (value != null && !value.isNull()) {
        params.set(field, value);
      }
    }
    switch (actionType) {
      case "REMEDIATION_PLAN_CREATE" -> {
        requireText(params, "title", 300);
        optionalText(params, "description", 5000);
        requireUuid(params, "ownerUserId");
        optionalDate(params, "dueDate");
      }
      case "REMEDIATION_ACTION_CREATE" -> {
        requireText(params, "title", 300);
        optionalText(params, "description", 5000);
        optionalUuid(params, "ownerUserId");
        optionalDate(params, "dueDate");
      }
      case "REMEDIATION_OWNER_ASSIGN", "MONITORING_OWNER_ASSIGN" -> {
        requireUuid(params, "newOwnerUserId");
        requireText(params, "reason", 2000);
      }
      case "MONITORING_CADENCE_CHANGE" -> {
        String cadence = requireText(params, "newCadence", 50);
        if (!CADENCES.contains(cadence)) {
          throw ApiException.validation("newCadence must be one of " + CADENCES);
        }
        requireText(params, "reason", 2000);
      }
      case "MONITORING_FOLLOW_UP_REVIEW" -> {
        String outcome = requireText(params, "outcome", 50);
        if (!REVIEW_OUTCOMES.contains(outcome)) {
          throw ApiException.validation("outcome must be one of " + REVIEW_OUTCOMES);
        }
        optionalText(params, "notes", 5000);
      }
      default -> throw ApiException.validation("unsupported execution action: " + actionType);
    }
    return params;
  }

  /** True when every client-supplied parameter matches the stored (pinned) parameter set. */
  private static boolean paramsMatch(JsonNode stored, ObjectNode supplied) {
    for (String field : supplied.propertyNames()) {
      JsonNode storedValue = stored.get(field);
      if (storedValue == null || !storedValue.equals(supplied.get(field))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Verifies the target exists in the tenant and pins the expected-current owner/cadence from live
   * state. The pin is part of the authorized parameters, so execution against a changed target
   * blocks instead of applying stale intent.
   */
  private void pinExpectedCurrent(
      UUID tenantId, UUID userId, String actionType, UUID targetId, ObjectNode params) {
    switch (actionType) {
      case "REMEDIATION_PLAN_CREATE" -> {
        boolean exists =
            remediation.eligibleFindings(tenantId, userId).stream()
                .anyMatch(finding -> finding.findingId().equals(targetId));
        if (!exists) {
          throw ApiException.validation("target finding is not an approved finding in this tenant");
        }
      }
      case "REMEDIATION_ACTION_CREATE" -> remediationPlan(tenantId, userId, targetId);
      case "REMEDIATION_OWNER_ASSIGN" ->
          params.put(
              "expectedCurrentOwnerUserId",
              remediationPlan(tenantId, userId, targetId).ownerUserId().toString());
      case "MONITORING_OWNER_ASSIGN" ->
          params.put(
              "expectedCurrentOwnerUserId",
              monitoringRecord(tenantId, userId, targetId).ownerUserId().toString());
      case "MONITORING_CADENCE_CHANGE" ->
          params.put(
              "expectedCurrentCadence", monitoringRecord(tenantId, userId, targetId).cadence());
      case "MONITORING_FOLLOW_UP_REVIEW" -> monitoringRecord(tenantId, userId, targetId);
      default -> throw ApiException.validation("unsupported execution action: " + actionType);
    }
  }

  private String requireText(ObjectNode params, String field, int max) {
    JsonNode value = params.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank()) {
      throw ApiException.validation(field + " is required");
    }
    if (value.asText().trim().length() > max) {
      throw ApiException.validation(field + " must be at most " + max + " characters");
    }
    params.put(field, value.asText().trim());
    return value.asText().trim();
  }

  private void optionalText(ObjectNode params, String field, int max) {
    JsonNode value = params.get(field);
    if (value == null) {
      return;
    }
    if (!value.isTextual()) {
      throw ApiException.validation(field + " must be text");
    }
    if (value.asText().length() > max) {
      throw ApiException.validation(field + " must be at most " + max + " characters");
    }
    if (value.asText().isBlank()) {
      params.remove(field);
    }
  }

  private void requireUuid(ObjectNode params, String field) {
    JsonNode value = params.get(field);
    if (value == null || !value.isTextual()) {
      throw ApiException.validation(field + " is required");
    }
    try {
      params.put(field, UUID.fromString(value.asText()).toString());
    } catch (IllegalArgumentException e) {
      throw ApiException.validation(field + " must be a user ID (UUID)");
    }
  }

  private void optionalUuid(ObjectNode params, String field) {
    if (params.has(field)) {
      requireUuid(params, field);
    }
  }

  private void optionalDate(ObjectNode params, String field) {
    JsonNode value = params.get(field);
    if (value == null) {
      return;
    }
    if (!value.isTextual()) {
      throw ApiException.validation(field + " must be a date (YYYY-MM-DD)");
    }
    try {
      params.put(field, LocalDate.parse(value.asText()).toString());
    } catch (DateTimeParseException e) {
      throw ApiException.validation(field + " must be a date (YYYY-MM-DD)");
    }
  }

  private static @Nullable String text(JsonNode params, String field) {
    JsonNode value = params.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static @Nullable UUID uuid(JsonNode params, String field) {
    String value = text(params, field);
    return value == null ? null : UUID.fromString(value);
  }

  /** Required parameter value; presence was enforced when the instruction was proposed. */
  private static String requiredText(JsonNode params, String field) {
    String value = text(params, field);
    if (value == null) {
      throw new IllegalStateException("authorized instruction is missing parameter " + field);
    }
    return value;
  }

  private static UUID requiredUuid(JsonNode params, String field) {
    UUID value = uuid(params, field);
    if (value == null) {
      throw new IllegalStateException("authorized instruction is missing parameter " + field);
    }
    return value;
  }

  private static @Nullable LocalDate date(JsonNode params, String field) {
    String value = text(params, field);
    return value == null ? null : LocalDate.parse(value);
  }

  // -- Shared helpers ------------------------------------------------------------

  private RemediationData.Plan remediationPlan(UUID tenantId, UUID userId, UUID planId) {
    return remediation.detail(tenantId, userId, planId).plan();
  }

  private MonitoringData.Record monitoringRecord(UUID tenantId, UUID userId, UUID monitoringId) {
    return monitoring.recordDetail(tenantId, userId, monitoringId).record();
  }

  private Map<String, Object> provenance(Plan plan, Instruction instruction) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("planId", plan.id().toString());
    details.put("packageId", plan.packageId().toString());
    details.put("approvedSubmissionVersion", plan.approvedSubmissionVersion());
    details.put("approvalDecisionId", plan.approvalDecisionId().toString());
    details.put("actionType", instruction.actionType());
    details.put("targetType", instruction.targetType());
    details.put("targetId", instruction.targetId().toString());
    details.put("idempotencyKey", instruction.idempotencyKey());
    details.put("instructionCreatedByUserId", instruction.createdByUserId().toString());
    details.put(
        "authorizedByUserId",
        instruction.authorizedByUserId() == null
            ? null
            : instruction.authorizedByUserId().toString());
    return details;
  }

  private Plan requirePlan(UUID tenantId, UUID userId, UUID planId) {
    return call(() -> execution.getPlan(tenantId, userId, planId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "SCENARIO_EXECUTION_PLAN_NOT_FOUND",
                    "No scenario execution plan " + planId));
  }

  private Instruction requireInstruction(
      UUID tenantId, UUID userId, UUID planId, UUID instructionId) {
    Instruction instruction =
        call(() -> execution.getInstruction(tenantId, userId, instructionId))
            .orElseThrow(
                () ->
                    new ApiException(
                        HttpStatus.NOT_FOUND,
                        "SCENARIO_EXECUTION_INSTRUCTION_NOT_FOUND",
                        "No scenario execution instruction " + instructionId));
    if (!instruction.planId().equals(planId)) {
      throw new ApiException(
          HttpStatus.NOT_FOUND,
          "SCENARIO_EXECUTION_INSTRUCTION_NOT_FOUND",
          "No scenario execution instruction " + instructionId);
    }
    return instruction;
  }

  private static void requireReason(@Nullable String reason) {
    if (reason == null || reason.isBlank()) {
      throw ApiException.validation("a reason is required");
    }
    if (reason.trim().length() > 2000) {
      throw ApiException.validation("reason must be at most 2000 characters");
    }
  }

  private String detailsJson(Map<String, Object> details) {
    return json.writeValueAsString(details);
  }

  private <T> T call(Supplier<T> work) {
    try {
      return work.get();
    } catch (DataAccessException e) {
      throw translate(e);
    }
  }

  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } catch (DataAccessException e) {
      throw translate(e);
    } finally {
      TenantContext.clear();
    }
  }

  /** Maps V29 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("idempotency key already used")) {
          return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", message);
        }
        if (message.contains("not found in tenant")) {
          return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
        }
        if (message.contains("self-authorization")) {
          return ApiException.forbidden("SELF_AUTHORIZATION_NOT_ALLOWED", message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("not an active member")
            || message.contains("only a manager")
            || message.contains("only the execution plan creator")
            || message.contains("only the execution plan creator, the instruction creator")) {
          return ApiException.forbidden("FORBIDDEN", message);
        }
        if (message.contains("unsupported execution action")) {
          return new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_ACTION", message);
        }
        if (!message.isBlank()) {
          return ApiException.validation(message);
        }
      }
    }
    return ApiException.validation("the request violates a data constraint");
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
