package com.validexia.remediation.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Application-layer data for the remediation slice (migration V25, M3.13). A plan remediates one
 * APPROVED finding; actions are the work items; decisions are the append-only human record (close /
 * accept risk / reject submission / reopen). Finding approval, remediation, and closure are
 * separate acts: nothing here changes a finding's decision or severity, completed actions never
 * auto-close a plan, and evidence links never prove resolution.
 */
public final class RemediationData {

  private RemediationData() {}

  /** One plan with finding context, derived overdue, action summary, and evidence count. */
  public record Plan(
      UUID id,
      UUID tenantId,
      UUID findingId,
      UUID assessmentId,
      UUID vendorId,
      String findingTitle,
      String findingStatus,
      String severity,
      String title,
      @Nullable String description,
      String status,
      UUID ownerUserId,
      @Nullable LocalDate dueDate,
      boolean overdue,
      UUID createdByUserId,
      int version,
      int submissionVersion,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      int cycle,
      long actionTotal,
      long actionCompleted,
      long actionBlocked,
      long evidenceCount,
      Instant createdAt,
      Instant updatedAt) {}

  /** One remediation action. Actions are never deleted; history is preserved. */
  public record Action(
      UUID id,
      UUID tenantId,
      UUID planId,
      String title,
      @Nullable String description,
      String status,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate dueDate,
      boolean overdue,
      UUID createdByUserId,
      int version,
      Instant createdAt,
      Instant updatedAt) {}

  /** One append-only human decision, with the plan/finding context for history views. */
  public record Decision(
      UUID id,
      UUID tenantId,
      UUID planId,
      String planTitle,
      String planStatus,
      UUID findingId,
      String findingTitle,
      String severity,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion,
      @Nullable UUID previousDecisionId) {}

  /** Plan detail: the plan, its actions, and its decision history (oldest first). */
  public record Detail(Plan plan, List<Action> actions, List<Decision> decisions) {}

  /** An approved finding that may receive a plan, and whether one is already active. */
  public record EligibleFinding(
      UUID findingId,
      UUID assessmentId,
      UUID vendorId,
      String title,
      String severity,
      String findingType,
      String status,
      @Nullable Instant decidedAt,
      boolean hasActivePlan,
      @Nullable UUID activePlanId) {}

  /** Portfolio filters; every field optional. {@code overdue} null means "either". */
  public record ListQuery(
      @Nullable String status,
      @Nullable UUID ownerUserId,
      @Nullable String severity,
      @Nullable LocalDate dueBefore,
      @Nullable Boolean overdue) {}
}
