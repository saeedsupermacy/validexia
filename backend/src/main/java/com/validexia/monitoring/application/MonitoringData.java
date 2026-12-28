package com.validexia.monitoring.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Application-layer data for monitoring and risk events (migration V26, M3.14). Monitoring records
 * track review ownership and cadence for one typed target; risk events are generated from a small
 * allowlist of supported changes within Validexia or entered by users as labelled observations.
 * External continuous monitoring is not enabled. Overdue is derived server-side, never stored;
 * severity is never inferred (system events are born UNASSESSED).
 */
public final class MonitoringData {

  private MonitoringData() {}

  /** One monitoring record with target label, derived overdue, and counts. */
  public record Record(
      UUID id,
      UUID tenantId,
      String targetType,
      UUID targetId,
      @Nullable String targetLabel,
      @Nullable UUID vendorId,
      @Nullable UUID fourthPartyId,
      @Nullable UUID arrangementId,
      @Nullable UUID internalSystemId,
      @Nullable UUID accessGrantId,
      UUID ownerUserId,
      String status,
      String cadence,
      @Nullable String notes,
      @Nullable LocalDate lastReviewedAt,
      LocalDate nextReviewAt,
      boolean overdue,
      UUID createdByUserId,
      int version,
      long reviewCount,
      long openEventCount,
      long evidenceCount,
      Instant createdAt,
      Instant updatedAt) {}

  /** One append-only monitoring review. */
  public record Review(
      UUID id,
      UUID tenantId,
      UUID monitoringId,
      String outcome,
      @Nullable String notes,
      UUID reviewedByUserId,
      Instant reviewedAt) {}

  /**
   * One immutable paused period (V42, M3.46). {@code legacyPause} marks a record paused before V42:
   * pause fields are honestly null and only the resume/close that ended it is recorded.
   */
  public record PausePeriod(
      UUID id,
      UUID tenantId,
      UUID monitoringId,
      boolean legacyPause,
      @Nullable Instant pausedAt,
      @Nullable UUID pausedByUserId,
      @Nullable String pauseReason,
      @Nullable Instant resumedAt,
      @Nullable UUID resumedByUserId,
      @Nullable String resumeReason,
      @Nullable Instant closedAt,
      @Nullable UUID closedByUserId,
      @Nullable String closeReason,
      Instant createdAt) {}

  /** Monitoring detail: record, review history, pause history, and related risk events. */
  public record RecordDetail(
      Record record,
      List<Review> reviews,
      List<PausePeriod> pausePeriods,
      List<RiskEvent> relatedEvents) {}

  /** Portfolio filters for monitoring records; every field optional. */
  public record RecordListQuery(
      @Nullable String targetType,
      @Nullable UUID ownerUserId,
      @Nullable String status,
      @Nullable Boolean overdue,
      int limit,
      int offset) {}

  /**
   * One risk event. {@code sourceType} is INTERNAL_DOMAIN_EVENT (allowlisted generation, traceable
   * {@code sourceAction}) or MANUAL_OBSERVATION (user-reported, {@code reporterUserId}
   * server-derived). Links never change finding or remediation state.
   */
  public record RiskEvent(
      UUID id,
      UUID tenantId,
      String title,
      @Nullable String description,
      String eventType,
      String severity,
      String status,
      String sourceType,
      @Nullable String sourceAction,
      @Nullable String sourceReference,
      String targetType,
      UUID targetId,
      @Nullable String targetLabel,
      @Nullable UUID vendorId,
      @Nullable UUID fourthPartyId,
      @Nullable UUID arrangementId,
      @Nullable UUID internalSystemId,
      @Nullable UUID accessGrantId,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId,
      @Nullable String findingTitle,
      @Nullable UUID remediationPlanId,
      @Nullable String remediationTitle,
      @Nullable UUID ownerUserId,
      @Nullable UUID reporterUserId,
      @Nullable String notes,
      Instant detectedAt,
      @Nullable Instant observedAt,
      int version,
      int submissionVersion,
      @Nullable UUID submittedByUserId,
      @Nullable Instant submittedAt,
      long evidenceCount,
      Instant createdAt,
      Instant updatedAt) {}

  /** One append-only human decision on a risk event. */
  public record Decision(
      UUID id,
      UUID tenantId,
      UUID riskEventId,
      String eventTitle,
      String eventStatus,
      String decisionType,
      String reason,
      UUID decidedByUserId,
      Instant decidedAt,
      int submissionVersion,
      String previousStatus,
      @Nullable UUID previousDecisionId) {}

  /** Risk event detail: the event and its decision history (oldest first). */
  public record EventDetail(RiskEvent event, List<Decision> decisions) {}

  /** Portfolio filters for risk events; every field optional. */
  public record EventListQuery(
      @Nullable String status,
      @Nullable String severity,
      @Nullable String eventType,
      @Nullable String sourceType,
      @Nullable String targetType,
      @Nullable UUID ownerUserId,
      int limit,
      int offset) {}
}
