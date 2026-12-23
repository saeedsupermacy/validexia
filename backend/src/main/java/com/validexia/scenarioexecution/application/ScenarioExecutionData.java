package com.validexia.scenarioexecution.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Application-layer data for decision execution and follow-through (migration V29, M3.19). Package
 * approval confirms independent review of the proposal; operational execution requires separate
 * authorization. A plan binds one approved package version, each instruction is one explicitly
 * authorized allowlisted action against the existing remediation/monitoring workflows, and history
 * keeps authorization and execution as distinct recorded acts.
 */
public final class ScenarioExecutionData {

  private ScenarioExecutionData() {}

  /** One execution plan with package provenance and instruction counts by state. */
  public record Plan(
      UUID id,
      UUID tenantId,
      UUID packageId,
      String packageTitle,
      String packageStatus,
      int approvedSubmissionVersion,
      UUID approvalDecisionId,
      String status,
      UUID createdByUserId,
      @Nullable UUID cancelledByUserId,
      @Nullable Instant cancelledAt,
      @Nullable String cancelReason,
      long instructionTotal,
      long instructionProposed,
      long instructionAuthorized,
      long instructionSucceeded,
      long instructionFailed,
      long instructionBlocked,
      long instructionCancelled,
      int version,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * One instruction. {@code parameters} is the bounded allowlisted parameter set, immutable after
   * authorization. {@code precondition} is a live, read-only assessment computed at read time for
   * pending instructions (never stored, never a success claim); null once the instruction is
   * terminal.
   */
  public record Instruction(
      UUID id,
      UUID tenantId,
      UUID planId,
      String actionType,
      String targetType,
      UUID targetId,
      JsonNode parameters,
      String status,
      String idempotencyKey,
      UUID createdByUserId,
      @Nullable UUID authorizedByUserId,
      @Nullable Instant authorizedAt,
      @Nullable UUID executedByUserId,
      @Nullable Instant executedAt,
      int attemptCount,
      @Nullable String failureCode,
      @Nullable String failureDescription,
      @Nullable String resultType,
      @Nullable UUID resultId,
      @Nullable JsonNode resultSummary,
      @Nullable UUID cancelledByUserId,
      @Nullable Instant cancelledAt,
      @Nullable String cancelReason,
      @Nullable Precondition precondition,
      int version,
      Instant createdAt,
      Instant updatedAt) {}

  /** Live precondition assessment for a pending instruction: satisfied, or why it would block. */
  public record Precondition(boolean satisfied, @Nullable String code, @Nullable String message) {}

  /** One append-only history event with its actor and bounded details. */
  public record HistoryEvent(
      UUID id,
      UUID tenantId,
      UUID planId,
      @Nullable UUID instructionId,
      String eventType,
      UUID actorUserId,
      JsonNode details,
      Instant createdAt) {}

  /** Plan detail: plan, instructions (with live preconditions), and history, oldest first. */
  public record Detail(Plan plan, List<Instruction> instructions, List<HistoryEvent> history) {}

  /** Portfolio filters; every field optional. */
  public record ListQuery(
      @Nullable UUID packageId, @Nullable String status, int limit, int offset) {}

  /** One bounded portfolio page with the filtered total. */
  public record Page(List<Plan> items, long total, int limit, int offset) {}

  /**
   * One row of the Execution Capability Matrix: a candidate action, the existing operation it maps
   * to (or why it is excluded), and whether this layer can execute it. Unsupported actions are
   * shown for honesty and are never executable or simulated.
   */
  public record Capability(
      String actionType,
      String label,
      boolean supported,
      @Nullable String existingOperation,
      String authorization,
      String note) {}
}
