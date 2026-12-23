package com.validexia.remediation.application;

import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.remediation.application.RemediationData.Action;
import com.validexia.remediation.application.RemediationData.Decision;
import com.validexia.remediation.application.RemediationData.Detail;
import com.validexia.remediation.application.RemediationData.EligibleFinding;
import com.validexia.remediation.application.RemediationData.ListQuery;
import com.validexia.remediation.application.RemediationData.Plan;
import com.validexia.remediation.infrastructure.RemediationRepository;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Application layer for remediation and human decisions (V25, M3.13). The API layer talks to this
 * service, never to the repository directly.
 *
 * <p>Role matrix (no new global roles; the existing reviewer gate governs decisions):
 *
 * <ul>
 *   <li>Any active member: read plans/actions/decisions/eligible findings; create a plan for an
 *       approved finding, assigning an eligible same-tenant owner.
 *   <li>Plan owner / creator / manager (owner or admin): edit plan fields, add actions, edit action
 *       progress. Action owners edit their own actions.
 *   <li>Manager only: reassign plan or action owner (reason required, audited with
 *       previous/new/actor/time/reason).
 *   <li>Plan owner or manager: submit for review.
 *   <li>Manager only, and never the submitter / plan owner / an action owner: close, accept risk,
 *       or reject a submission (self-decision is blocked server-side and in the database).
 *   <li>Manager: reopen a closed/risk-accepted plan with a reason; prior decisions are preserved.
 * </ul>
 *
 * <p>Every consequential mutation and its audit append commit in one transaction. Audit details
 * carry before/after values and reasons, never document contents. Cross-tenant ids are
 * indistinguishable from missing ones (404).
 */
@Service
public class RemediationService {

  private static final Set<String> PLAN_STATUSES =
      Set.of("OPEN", "IN_PROGRESS", "SUBMITTED_FOR_REVIEW", "REOPENED", "CLOSED", "RISK_ACCEPTED");
  private static final Set<String> PATCHABLE_PLAN_STATUSES =
      Set.of("OPEN", "IN_PROGRESS", "REOPENED");
  private static final Set<String> ACTION_STATUSES =
      Set.of("NOT_STARTED", "IN_PROGRESS", "COMPLETED", "BLOCKED");
  private static final Set<String> DECISION_TYPES =
      Set.of("CLOSE_COMPLETED", "ACCEPT_RISK", "REJECT_SUBMISSION", "REOPEN");
  private static final Set<String> SEVERITIES = Set.of("Critical", "High", "Medium", "Low");

  private final RemediationRepository plans;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public RemediationService(
      RemediationRepository plans,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.plans = plans;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<Plan> listPlans(UUID tenantId, UUID userId, ListQuery query) {
    if (query.status() != null && !PLAN_STATUSES.contains(query.status())) {
      throw ApiException.validation("status must be one of " + PLAN_STATUSES);
    }
    if (query.severity() != null && !SEVERITIES.contains(query.severity())) {
      throw ApiException.validation("severity must be one of Critical, High, Medium, Low");
    }
    return call(() -> plans.listPlans(tenantId, userId, query));
  }

  public Detail detail(UUID tenantId, UUID userId, UUID planId) {
    Plan plan = requirePlan(tenantId, userId, planId);
    return new Detail(
        plan,
        call(() -> plans.listActions(tenantId, userId, planId)),
        call(() -> plans.listDecisions(tenantId, userId, planId, 500, 0)));
  }

  public List<EligibleFinding> eligibleFindings(UUID tenantId, UUID userId) {
    return call(() -> plans.listEligibleFindings(tenantId, userId));
  }

  /** Tenant-wide decision history for the Decisions workspace (read-only). */
  public List<Decision> decisionHistory(UUID tenantId, UUID userId, int limit, int offset) {
    return call(() -> plans.listDecisions(tenantId, userId, null, limit, offset));
  }

  public Plan createPlan(
      UUID tenantId,
      UUID userId,
      UUID findingId,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable LocalDate dueDate) {
    requireTitle(title);
    if (findingId == null) {
      throw ApiException.validation("findingId is required");
    }
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    UUID planId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  plans.createPlan(
                      tenantId, userId, findingId, title.trim(), description, ownerUserId, dueDate);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("findingId", findingId.toString());
              details.put("title", title.trim());
              details.put("ownerUserId", ownerUserId.toString());
              details.put("dueDate", dueDate == null ? null : dueDate.toString());
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "REMEDIATION_PLAN_CREATED",
                  "remediation_plan",
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return requirePlan(tenantId, userId, planId);
  }

  /**
   * Full-replace plan patch. Owner/due-date changes require a reason and are audited as their own
   * events with previous/new values; a material change to a submitted plan withdraws the submission
   * (audited) and resubmission is required.
   */
  public Plan updatePlan(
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
    requireTitle(title);
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    if (status == null || !PATCHABLE_PLAN_STATUSES.contains(status)) {
      throw ApiException.validation(
          "status can only be set to OPEN, IN_PROGRESS, or REOPENED here; use submit/decisions"
              + " for the rest of the lifecycle");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Plan before = requirePlan(tenantId, userId, planId);
          boolean changed =
              plans.updatePlan(
                  tenantId,
                  userId,
                  planId,
                  expectedVersion,
                  title.trim(),
                  description,
                  ownerUserId,
                  dueDate,
                  status,
                  reason);
          Plan after = requirePlan(tenantId, userId, planId);
          if (changed) {
            auditPlanUpdate(tenantId, userId, before, after, reason);
          }
          return after;
        });
  }

  public Action createAction(
      UUID tenantId,
      UUID userId,
      UUID planId,
      String title,
      @Nullable String description,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate dueDate) {
    requireTitle(title);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Plan before = requirePlan(tenantId, userId, planId);
          UUID actionId =
              plans.createAction(
                  tenantId, userId, planId, title.trim(), description, ownerUserId, dueDate);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("planId", planId.toString());
          details.put("title", title.trim());
          details.put("ownerUserId", ownerUserId == null ? null : ownerUserId.toString());
          details.put("dueDate", dueDate == null ? null : dueDate.toString());
          audit.appendForTenant(
              tenantId,
              userId,
              "REMEDIATION_ACTION_CREATED",
              "remediation_action",
              actionId.toString(),
              detailsJson(details));
          auditWithdrawalIfAny(tenantId, userId, before, requirePlan(tenantId, userId, planId));
          return requireAction(tenantId, userId, planId, actionId);
        });
  }

  public Action updateAction(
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
    requireTitle(title);
    if (status == null || !ACTION_STATUSES.contains(status)) {
      throw ApiException.validation("status must be one of " + ACTION_STATUSES);
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Plan planBefore = requirePlan(tenantId, userId, planId);
          Action before = requireAction(tenantId, userId, planId, actionId);
          boolean changed =
              plans.updateAction(
                  tenantId,
                  userId,
                  planId,
                  actionId,
                  expectedVersion,
                  title.trim(),
                  description,
                  ownerUserId,
                  dueDate,
                  status,
                  reason);
          Action after = requireAction(tenantId, userId, planId, actionId);
          if (changed) {
            auditActionUpdate(tenantId, userId, planId, before, after, reason);
            auditWithdrawalIfAny(
                tenantId, userId, planBefore, requirePlan(tenantId, userId, planId));
          }
          return after;
        });
  }

  /** Submits for independent review; records submission version + submitter server-side. */
  public Plan submit(UUID tenantId, UUID userId, UUID planId, int expectedVersion) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Plan before = requirePlan(tenantId, userId, planId);
          int submissionVersion = plans.submitPlan(tenantId, userId, planId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("submissionVersion", submissionVersion);
          details.put("evidenceCount", before.evidenceCount());
          details.put("actionTotal", before.actionTotal());
          details.put("actionCompleted", before.actionCompleted());
          audit.appendForTenant(
              tenantId,
              userId,
              "REMEDIATION_PLAN_SUBMITTED",
              "remediation_plan",
              planId.toString(),
              detailsJson(details));
          return requirePlan(tenantId, userId, planId);
        });
  }

  /**
   * Records one human decision. The decider is always the authenticated actor; any client-supplied
   * decider field is not part of the request contract and cannot influence this. Decision row,
   * status change, and audit append commit atomically.
   */
  public Detail decide(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID planId,
      int expectedVersion,
      String decisionType,
      String reason) {
    ReviewerRole.require(tenantRole);
    if (decisionType == null || !DECISION_TYPES.contains(decisionType)) {
      throw ApiException.validation("decisionType must be one of " + DECISION_TYPES);
    }
    if (reason == null || reason.isBlank()) {
      throw ApiException.validation("a reason is required for every decision");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Plan before = requirePlan(tenantId, userId, planId);
          UUID decisionId =
              plans.decidePlan(
                  tenantId, userId, planId, expectedVersion, decisionType, reason.trim());
          Plan after = requirePlan(tenantId, userId, planId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("decisionId", decisionId.toString());
          details.put("decisionType", decisionType);
          details.put("reason", reason.trim());
          details.put("submissionVersion", before.submissionVersion());
          details.put("previousStatus", before.status());
          details.put("newStatus", after.status());
          if ("ACCEPT_RISK".equals(decisionType)) {
            details.put("residualRiskRemains", true);
            details.put("severity", before.severity());
          }
          audit.appendForTenant(
              tenantId,
              userId,
              decisionAuditAction(decisionType),
              "remediation_plan",
              planId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, planId);
        });
  }

  private static String decisionAuditAction(String decisionType) {
    return switch (decisionType) {
      case "CLOSE_COMPLETED" -> "REMEDIATION_PLAN_CLOSED";
      case "ACCEPT_RISK" -> "REMEDIATION_RISK_ACCEPTED";
      case "REJECT_SUBMISSION" -> "REMEDIATION_SUBMISSION_REJECTED";
      default -> "REMEDIATION_PLAN_REOPENED";
    };
  }

  private void auditPlanUpdate(
      UUID tenantId, UUID userId, Plan before, Plan after, @Nullable String reason) {
    if (!before.ownerUserId().equals(after.ownerUserId())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("previousOwnerUserId", before.ownerUserId().toString());
      details.put("newOwnerUserId", after.ownerUserId().toString());
      details.put("reason", reason);
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_PLAN_REASSIGNED",
          "remediation_plan",
          after.id().toString(),
          detailsJson(details));
    }
    if (!Objects.equals(before.dueDate(), after.dueDate())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("previousDueDate", before.dueDate() == null ? null : before.dueDate().toString());
      details.put("newDueDate", after.dueDate() == null ? null : after.dueDate().toString());
      details.put("reason", reason);
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_PLAN_DUE_DATE_CHANGED",
          "remediation_plan",
          after.id().toString(),
          detailsJson(details));
    }
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("previousTitle", before.title());
    details.put("newTitle", after.title());
    details.put("previousStatus", before.status());
    details.put("newStatus", after.status());
    details.put("descriptionChanged", !Objects.equals(before.description(), after.description()));
    audit.appendForTenant(
        tenantId,
        userId,
        "REMEDIATION_PLAN_UPDATED",
        "remediation_plan",
        after.id().toString(),
        detailsJson(details));
    auditWithdrawalIfAny(tenantId, userId, before, after);
  }

  private void auditActionUpdate(
      UUID tenantId,
      UUID userId,
      UUID planId,
      Action before,
      Action after,
      @Nullable String reason) {
    if (!Objects.equals(before.ownerUserId(), after.ownerUserId())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("planId", planId.toString());
      details.put(
          "previousOwnerUserId",
          before.ownerUserId() == null ? null : before.ownerUserId().toString());
      details.put(
          "newOwnerUserId", after.ownerUserId() == null ? null : after.ownerUserId().toString());
      details.put("reason", reason);
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_ACTION_OWNER_CHANGED",
          "remediation_action",
          after.id().toString(),
          detailsJson(details));
    }
    if (!before.status().equals(after.status())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("planId", planId.toString());
      details.put("previousStatus", before.status());
      details.put("newStatus", after.status());
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_ACTION_STATUS_CHANGED",
          "remediation_action",
          after.id().toString(),
          detailsJson(details));
    }
    if (!Objects.equals(before.dueDate(), after.dueDate())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("planId", planId.toString());
      details.put("previousDueDate", before.dueDate() == null ? null : before.dueDate().toString());
      details.put("newDueDate", after.dueDate() == null ? null : after.dueDate().toString());
      details.put("reason", reason);
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_ACTION_DUE_DATE_CHANGED",
          "remediation_action",
          after.id().toString(),
          detailsJson(details));
    }
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("planId", planId.toString());
    details.put("previousTitle", before.title());
    details.put("newTitle", after.title());
    details.put("descriptionChanged", !Objects.equals(before.description(), after.description()));
    audit.appendForTenant(
        tenantId,
        userId,
        "REMEDIATION_ACTION_UPDATED",
        "remediation_action",
        after.id().toString(),
        detailsJson(details));
  }

  /** A material change to a submitted plan withdraws the submission; record that explicitly. */
  private void auditWithdrawalIfAny(UUID tenantId, UUID userId, Plan before, Plan after) {
    if ("SUBMITTED_FOR_REVIEW".equals(before.status())
        && !"SUBMITTED_FOR_REVIEW".equals(after.status())) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("withdrawnSubmissionVersion", before.submissionVersion());
      details.put(
          "withdrawnSubmitterUserId",
          before.submittedByUserId() == null ? null : before.submittedByUserId().toString());
      details.put("reason", "material change after submission; resubmission required");
      audit.appendForTenant(
          tenantId,
          userId,
          "REMEDIATION_SUBMISSION_WITHDRAWN",
          "remediation_plan",
          after.id().toString(),
          detailsJson(details));
    }
  }

  private Plan requirePlan(UUID tenantId, UUID userId, UUID planId) {
    return call(() -> plans.getPlan(tenantId, userId, planId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "REMEDIATION_PLAN_NOT_FOUND",
                    "No remediation plan " + planId));
  }

  private Action requireAction(UUID tenantId, UUID userId, UUID planId, UUID actionId) {
    return call(() -> plans.listActions(tenantId, userId, planId)).stream()
        .filter(action -> action.id().equals(actionId))
        .findFirst()
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "REMEDIATION_ACTION_NOT_FOUND",
                    "No remediation action " + actionId));
  }

  private static void requireTitle(@Nullable String title) {
    if (title == null || title.isBlank()) {
      throw ApiException.validation("title is required");
    }
    if (title.trim().length() > 300) {
      throw ApiException.validation("title must be at most 300 characters");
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

  /** Maps V25 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        if ("remediation_plans_one_active_per_finding".equals(constraint)) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "ACTIVE_PLAN_EXISTS",
              "an active remediation plan already exists for this finding");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already exists for this finding")) {
          return new ApiException(HttpStatus.CONFLICT, "ACTIVE_PLAN_EXISTS", message);
        }
        if (message.contains("stale version")) {
          return new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", message);
        }
        if (message.contains("not found in tenant")) {
          return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
        }
        if (message.contains("self-decision")) {
          return ApiException.forbidden("SELF_DECISION_NOT_ALLOWED", message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("not an active member")
            || message.contains("only a manager")
            || message.contains("only the plan owner")
            || message.contains("only the action owner")
            || message.contains("deciding requires")) {
          return ApiException.forbidden("FORBIDDEN", message);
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
