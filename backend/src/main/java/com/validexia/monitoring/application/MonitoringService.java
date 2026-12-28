package com.validexia.monitoring.application;

import com.validexia.audit.AuditService;
import com.validexia.monitoring.application.MonitoringData.Decision;
import com.validexia.monitoring.application.MonitoringData.EventDetail;
import com.validexia.monitoring.application.MonitoringData.EventListQuery;
import com.validexia.monitoring.application.MonitoringData.Record;
import com.validexia.monitoring.application.MonitoringData.RecordDetail;
import com.validexia.monitoring.application.MonitoringData.RecordListQuery;
import com.validexia.monitoring.application.MonitoringData.RiskEvent;
import com.validexia.monitoring.infrastructure.MonitoringRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import java.time.Instant;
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
 * Application layer for monitoring and risk events (V26, M3.14). The API layer talks to this
 * service, never to the repository directly.
 *
 * <p>Role matrix (no new global roles; the existing reviewer gate governs decisions):
 *
 * <ul>
 *   <li>Any active member: read records/reviews/events/decisions; create a monitoring record for a
 *       typed target assigning an eligible same-tenant owner; report a manual risk event (reporter
 *       is always the authenticated actor, labelled user-reported).
 *   <li>Monitoring owner / creator / manager (owner or admin): edit notes/cadence (cadence change
 *       needs a reason). Manager only: reassign the monitoring owner (reason, audited prev/new).
 *   <li>Monitoring owner or manager: complete a review, pause, close.
 *   <li>Event owner or manager: triage and submit for decision. Event owner / reporter / manager:
 *       edit fields; severity change needs a reason. Manager only: assign/reassign (reason, audited
 *       prev/new).
 *   <li>Manager only, and never the reporter / submitter / event owner: resolve, accept risk, or
 *       mark false positive on a pending submission (self-decision blocked server-side and in the
 *       database). Manager: reopen a terminal event with a reason; history is preserved.
 * </ul>
 *
 * <p>Every consequential mutation and its audit append commit in one transaction. A review with
 * outcome ISSUE_IDENTIFIED or FOLLOW_UP_REQUIRED also generates a MONITORING_REVIEW_ISSUE risk
 * event in that transaction (the record is ACTIVE by construction). Cross-tenant ids are
 * indistinguishable from missing ones (404).
 */
@Service
public class MonitoringService {

  private static final Set<String> TARGET_TYPES =
      Set.of("VENDOR", "FOURTH_PARTY", "ARRANGEMENT", "INTERNAL_SYSTEM", "ACCESS_GRANT");
  private static final Set<String> RECORD_STATUSES = Set.of("ACTIVE", "PAUSED", "CLOSED");
  private static final Set<String> CADENCES =
      Set.of("WEEKLY", "MONTHLY", "QUARTERLY", "SEMIANNUALLY", "ANNUALLY");
  private static final Set<String> REVIEW_OUTCOMES =
      Set.of("NO_CHANGE", "ISSUE_IDENTIFIED", "FOLLOW_UP_REQUIRED");
  private static final Set<String> EVENT_STATUSES =
      Set.of("NEW", "TRIAGED", "IN_REVIEW", "RESOLVED", "ACCEPTED", "FALSE_POSITIVE");
  private static final Set<String> EVENT_TYPES =
      Set.of(
          "FOURTH_PARTY_RELATIONSHIP_CHANGE",
          "ARRANGEMENT_ASSOCIATION_CHANGE",
          "ACCESS_GRANT_CHANGE",
          "ASSESSMENT_FINDING",
          "MONITORING_REVIEW_ISSUE",
          "EXTERNAL_OBSERVATION",
          "OTHER");
  private static final Set<String> MANUAL_EVENT_TYPES = Set.of("EXTERNAL_OBSERVATION", "OTHER");
  private static final Set<String> SEVERITIES =
      Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL", "UNASSESSED");
  private static final Set<String> SOURCE_TYPES =
      Set.of("INTERNAL_DOMAIN_EVENT", "MANUAL_OBSERVATION");
  private static final Set<String> DECISION_TYPES =
      Set.of("RESOLVE", "ACCEPT_RISK", "FALSE_POSITIVE", "REOPEN");

  private final MonitoringRepository monitoring;
  private final RiskEventRecorder recorder;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public MonitoringService(
      MonitoringRepository monitoring,
      RiskEventRecorder recorder,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.monitoring = monitoring;
    this.recorder = recorder;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  // -- Monitoring records ------------------------------------------------------

  public List<Record> listRecords(UUID tenantId, UUID userId, RecordListQuery query) {
    requireEnum("targetType", query.targetType(), TARGET_TYPES);
    requireEnum("status", query.status(), RECORD_STATUSES);
    return call(() -> monitoring.listRecords(tenantId, userId, query));
  }

  public RecordDetail recordDetail(UUID tenantId, UUID userId, UUID monitoringId) {
    Record record = requireRecord(tenantId, userId, monitoringId);
    return new RecordDetail(
        record,
        call(() -> monitoring.listReviews(tenantId, userId, monitoringId)),
        call(() -> monitoring.listPausePeriods(tenantId, userId, monitoringId)),
        call(() -> monitoring.listEventsForMonitoring(tenantId, userId, monitoringId)));
  }

  public Record createRecord(
      UUID tenantId,
      UUID userId,
      String targetType,
      UUID targetId,
      UUID ownerUserId,
      String cadence,
      @Nullable String notes) {
    requireEnum("targetType", targetType, TARGET_TYPES);
    if (targetType == null) {
      throw ApiException.validation("targetType is required");
    }
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    requireEnum("cadence", cadence, CADENCES);
    if (cadence == null) {
      throw ApiException.validation("cadence is required");
    }
    UUID recordId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  monitoring.createRecord(
                      tenantId, userId, targetType, targetId, ownerUserId, cadence, notes);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("targetType", targetType);
              details.put("targetId", targetId.toString());
              details.put("ownerUserId", ownerUserId.toString());
              details.put("cadence", cadence);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "MONITORING_RECORD_CREATED",
                  "monitoring_record",
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return requireRecord(tenantId, userId, recordId);
  }

  /**
   * Full-replace patch of owner/cadence/notes. Owner reassignment is manager-only with a reason; a
   * cadence change also requires a reason and re-derives the next review date.
   */
  public Record updateRecord(
      UUID tenantId,
      UUID userId,
      UUID monitoringId,
      int expectedVersion,
      UUID ownerUserId,
      String cadence,
      @Nullable String notes,
      @Nullable String reason) {
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    requireEnum("cadence", cadence, CADENCES);
    if (cadence == null) {
      throw ApiException.validation("cadence is required");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Record before = requireRecord(tenantId, userId, monitoringId);
          boolean changed =
              monitoring.updateRecord(
                  tenantId,
                  userId,
                  monitoringId,
                  expectedVersion,
                  ownerUserId,
                  cadence,
                  notes,
                  reason);
          Record after = requireRecord(tenantId, userId, monitoringId);
          if (changed) {
            if (!before.ownerUserId().equals(after.ownerUserId())) {
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("previousOwnerUserId", before.ownerUserId().toString());
              details.put("newOwnerUserId", after.ownerUserId().toString());
              details.put("reason", reason);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "MONITORING_OWNER_CHANGED",
                  "monitoring_record",
                  monitoringId.toString(),
                  detailsJson(details));
            }
            if (!before.cadence().equals(after.cadence())) {
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("previousCadence", before.cadence());
              details.put("newCadence", after.cadence());
              details.put("previousNextReviewAt", before.nextReviewAt().toString());
              details.put("newNextReviewAt", after.nextReviewAt().toString());
              details.put("reason", reason);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "MONITORING_CADENCE_CHANGED",
                  "monitoring_record",
                  monitoringId.toString(),
                  detailsJson(details));
            }
            if (before.ownerUserId().equals(after.ownerUserId())
                && before.cadence().equals(after.cadence())) {
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("notesChanged", !Objects.equals(before.notes(), after.notes()));
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "MONITORING_RECORD_UPDATED",
                  "monitoring_record",
                  monitoringId.toString(),
                  detailsJson(details));
            }
          }
          return after;
        });
  }

  public Record pauseRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    requireReason(reason);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Record before = requireRecord(tenantId, userId, monitoringId);
          monitoring.pauseRecord(tenantId, userId, monitoringId, expectedVersion, reason.trim());
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", before.status());
          details.put("newStatus", "PAUSED");
          details.put("reason", reason.trim());
          audit.appendForTenant(
              tenantId,
              userId,
              "MONITORING_RECORD_PAUSED",
              "monitoring_record",
              monitoringId.toString(),
              detailsJson(details));
          return requireRecord(tenantId, userId, monitoringId);
        });
  }

  /**
   * Resumes a paused record (V42, M3.46): reason mandatory, monitoring owner or manager only, and
   * the database rechecks tenant/owner/target state and recomputes the next review date from the
   * resume date so paused time never creates an instant overdue. CLOSED never resumes.
   */
  public Record resumeRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    requireReason(reason);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Record before = requireRecord(tenantId, userId, monitoringId);
          monitoring.resumeRecord(tenantId, userId, monitoringId, expectedVersion, reason.trim());
          Record after = requireRecord(tenantId, userId, monitoringId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", before.status());
          details.put("newStatus", "ACTIVE");
          details.put("reason", reason.trim());
          details.put("previousNextReviewAt", before.nextReviewAt().toString());
          details.put("nextReviewAt", after.nextReviewAt().toString());
          audit.appendForTenant(
              tenantId,
              userId,
              "MONITORING_RECORD_RESUMED",
              "monitoring_record",
              monitoringId.toString(),
              detailsJson(details));
          return after;
        });
  }

  public Record closeRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    requireReason(reason);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Record before = requireRecord(tenantId, userId, monitoringId);
          monitoring.closeRecord(tenantId, userId, monitoringId, expectedVersion, reason.trim());
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", before.status());
          details.put("newStatus", "CLOSED");
          details.put("reason", reason.trim());
          audit.appendForTenant(
              tenantId,
              userId,
              "MONITORING_RECORD_CLOSED",
              "monitoring_record",
              monitoringId.toString(),
              detailsJson(details));
          return requireRecord(tenantId, userId, monitoringId);
        });
  }

  /**
   * Completes a review: the append-only review row and the last/next review update commit
   * atomically. An issue or follow-up outcome also generates a MONITORING_REVIEW_ISSUE risk event
   * in the same transaction; a review never auto-closes any event.
   */
  public RecordDetail createReview(
      UUID tenantId, UUID userId, UUID monitoringId, String outcome, @Nullable String notes) {
    requireEnum("outcome", outcome, REVIEW_OUTCOMES);
    if (outcome == null) {
      throw ApiException.validation("outcome is required");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Record before = requireRecord(tenantId, userId, monitoringId);
          UUID reviewId = monitoring.createReview(tenantId, userId, monitoringId, outcome, notes);
          Record after = requireRecord(tenantId, userId, monitoringId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("reviewId", reviewId.toString());
          details.put("outcome", outcome);
          details.put(
              "previousNextReviewAt",
              before.nextReviewAt() == null ? null : before.nextReviewAt().toString());
          details.put("nextReviewAt", after.nextReviewAt().toString());
          UUID auditEventId =
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "MONITORING_REVIEW_RECORDED",
                  "monitoring_record",
                  monitoringId.toString(),
                  detailsJson(details));
          if (!"NO_CHANGE".equals(outcome)) {
            recorder.record(
                tenantId,
                userId,
                "MONITORING_REVIEW_ISSUE",
                "MONITORING_REVIEW_RECORDED",
                auditEventId,
                "monitoring_review:" + reviewId,
                "Monitoring review issue: "
                    + (after.targetLabel() == null ? after.targetType() : after.targetLabel()),
                "Review outcome " + outcome + " recorded for this monitoring record.",
                after.targetType(),
                after.targetId(),
                monitoringId,
                null);
          }
          return recordDetail(tenantId, userId, monitoringId);
        });
  }

  // -- Risk events -------------------------------------------------------------

  public List<RiskEvent> listEvents(UUID tenantId, UUID userId, EventListQuery query) {
    requireEnum("status", query.status(), EVENT_STATUSES);
    requireEnum("severity", query.severity(), SEVERITIES);
    requireEnum("eventType", query.eventType(), EVENT_TYPES);
    requireEnum("sourceType", query.sourceType(), SOURCE_TYPES);
    requireEnum("targetType", query.targetType(), TARGET_TYPES);
    return call(() -> monitoring.listEvents(tenantId, userId, query));
  }

  public EventDetail eventDetail(UUID tenantId, UUID userId, UUID riskEventId) {
    RiskEvent event = requireEvent(tenantId, userId, riskEventId);
    return new EventDetail(
        event, call(() -> monitoring.listDecisions(tenantId, userId, riskEventId)));
  }

  public List<Decision> eventDecisions(UUID tenantId, UUID userId, UUID riskEventId) {
    requireEvent(tenantId, userId, riskEventId);
    return call(() -> monitoring.listDecisions(tenantId, userId, riskEventId));
  }

  /**
   * Manual entry: the reporter is the authenticated actor and the source is hard-coded
   * MANUAL_OBSERVATION in the database function. Any client-supplied source type, reporter, or
   * tenant field is not part of the request contract and cannot influence this.
   */
  public RiskEvent createManualEvent(
      UUID tenantId,
      UUID userId,
      String title,
      @Nullable String description,
      String eventType,
      @Nullable String severity,
      String targetType,
      UUID targetId,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId,
      @Nullable UUID remediationPlanId,
      @Nullable Instant observedAt) {
    requireTitle(title);
    requireEnum("eventType", eventType, MANUAL_EVENT_TYPES);
    if (eventType == null) {
      throw ApiException.validation("eventType is required");
    }
    requireEnum("severity", severity, SEVERITIES);
    requireEnum("targetType", targetType, TARGET_TYPES);
    if (targetType == null) {
      throw ApiException.validation("targetType is required");
    }
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    UUID eventId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  monitoring.createManualEvent(
                      tenantId,
                      userId,
                      title.trim(),
                      description,
                      eventType,
                      severity,
                      targetType,
                      targetId,
                      monitoringId,
                      findingId,
                      remediationPlanId,
                      observedAt);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("eventType", eventType);
              details.put("sourceType", "MANUAL_OBSERVATION");
              details.put("reporterUserId", userId.toString());
              details.put("severity", severity == null ? "UNASSESSED" : severity);
              details.put("targetType", targetType);
              details.put("targetId", targetId.toString());
              details.put("monitoringId", monitoringId == null ? null : monitoringId.toString());
              details.put("findingId", findingId == null ? null : findingId.toString());
              details.put(
                  "remediationPlanId",
                  remediationPlanId == null ? null : remediationPlanId.toString());
              details.put("observedAt", observedAt == null ? null : observedAt.toString());
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "RISK_EVENT_MANUAL_CREATED",
                  "risk_event",
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return requireEvent(tenantId, userId, eventId);
  }

  /**
   * Full-replace patch of title/description/severity/notes. Status is never patchable here. A
   * severity change requires a reason; any material change clears a pending submission (audited).
   */
  public RiskEvent updateEvent(
      UUID tenantId,
      UUID userId,
      UUID riskEventId,
      int expectedVersion,
      String title,
      @Nullable String description,
      String severity,
      @Nullable String notes,
      @Nullable String reason) {
    requireTitle(title);
    requireEnum("severity", severity, SEVERITIES);
    if (severity == null) {
      throw ApiException.validation("severity is required");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          RiskEvent before = requireEvent(tenantId, userId, riskEventId);
          boolean changed =
              monitoring.updateEvent(
                  tenantId,
                  userId,
                  riskEventId,
                  expectedVersion,
                  title.trim(),
                  description,
                  severity,
                  notes,
                  reason);
          RiskEvent after = requireEvent(tenantId, userId, riskEventId);
          if (changed) {
            if (!before.severity().equals(after.severity())) {
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("previousSeverity", before.severity());
              details.put("newSeverity", after.severity());
              details.put("reason", reason);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "RISK_EVENT_SEVERITY_CHANGED",
                  "risk_event",
                  riskEventId.toString(),
                  detailsJson(details));
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("previousTitle", before.title());
            details.put("newTitle", after.title());
            details.put(
                "descriptionChanged", !Objects.equals(before.description(), after.description()));
            details.put("notesChanged", !Objects.equals(before.notes(), after.notes()));
            audit.appendForTenant(
                tenantId,
                userId,
                "RISK_EVENT_UPDATED",
                "risk_event",
                riskEventId.toString(),
                detailsJson(details));
            auditSubmissionClearedIfAny(tenantId, userId, before, after);
          }
          return after;
        });
  }

  /** Manager assign/reassign (owner may be cleared) with a mandatory reason. */
  public RiskEvent assignEvent(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID riskEventId,
      int expectedVersion,
      @Nullable UUID ownerUserId,
      String reason) {
    ReviewerRole.require(tenantRole);
    requireReason(reason);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          RiskEvent before = requireEvent(tenantId, userId, riskEventId);
          boolean changed =
              monitoring.assignEvent(
                  tenantId, userId, riskEventId, expectedVersion, ownerUserId, reason.trim());
          RiskEvent after = requireEvent(tenantId, userId, riskEventId);
          if (changed) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put(
                "previousOwnerUserId",
                before.ownerUserId() == null ? null : before.ownerUserId().toString());
            details.put(
                "newOwnerUserId",
                after.ownerUserId() == null ? null : after.ownerUserId().toString());
            details.put("reason", reason.trim());
            audit.appendForTenant(
                tenantId,
                userId,
                "RISK_EVENT_OWNER_CHANGED",
                "risk_event",
                riskEventId.toString(),
                detailsJson(details));
            auditSubmissionClearedIfAny(tenantId, userId, before, after);
          }
          return after;
        });
  }

  public RiskEvent triageEvent(UUID tenantId, UUID userId, UUID riskEventId, int expectedVersion) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          requireEvent(tenantId, userId, riskEventId);
          monitoring.triageEvent(tenantId, userId, riskEventId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", "NEW");
          details.put("newStatus", "TRIAGED");
          audit.appendForTenant(
              tenantId,
              userId,
              "RISK_EVENT_TRIAGED",
              "risk_event",
              riskEventId.toString(),
              detailsJson(details));
          return requireEvent(tenantId, userId, riskEventId);
        });
  }

  /** Submits for independent decision; submitter + version are recorded server-side. */
  public RiskEvent submitEvent(UUID tenantId, UUID userId, UUID riskEventId, int expectedVersion) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          RiskEvent before = requireEvent(tenantId, userId, riskEventId);
          int submissionVersion =
              monitoring.submitEvent(tenantId, userId, riskEventId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("submissionVersion", submissionVersion);
          details.put("previousStatus", before.status());
          details.put("newStatus", "IN_REVIEW");
          details.put("evidenceCount", before.evidenceCount());
          audit.appendForTenant(
              tenantId,
              userId,
              "RISK_EVENT_SUBMITTED",
              "risk_event",
              riskEventId.toString(),
              detailsJson(details));
          return requireEvent(tenantId, userId, riskEventId);
        });
  }

  /**
   * Records one human decision. The decider is always the authenticated actor. Decision row, status
   * change, and audit append commit atomically; closing or accepting an event never closes a linked
   * remediation plan or finding.
   */
  public EventDetail decideEvent(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID riskEventId,
      int expectedVersion,
      String decisionType,
      String reason) {
    ReviewerRole.require(tenantRole);
    requireEnum("decisionType", decisionType, DECISION_TYPES);
    if (decisionType == null) {
      throw ApiException.validation("decisionType is required");
    }
    requireReason(reason);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          RiskEvent before = requireEvent(tenantId, userId, riskEventId);
          UUID decisionId =
              monitoring.decideEvent(
                  tenantId, userId, riskEventId, expectedVersion, decisionType, reason.trim());
          RiskEvent after = requireEvent(tenantId, userId, riskEventId);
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
              "risk_event",
              riskEventId.toString(),
              detailsJson(details));
          return eventDetail(tenantId, userId, riskEventId);
        });
  }

  private static String decisionAuditAction(String decisionType) {
    return switch (decisionType) {
      case "RESOLVE" -> "RISK_EVENT_RESOLVED";
      case "ACCEPT_RISK" -> "RISK_EVENT_ACCEPTED";
      case "FALSE_POSITIVE" -> "RISK_EVENT_FALSE_POSITIVE";
      default -> "RISK_EVENT_REOPENED";
    };
  }

  /** A material change after submission clears it; record that explicitly. */
  private void auditSubmissionClearedIfAny(
      UUID tenantId, UUID userId, RiskEvent before, RiskEvent after) {
    if (before.submittedByUserId() != null && after.submittedByUserId() == null) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("clearedSubmissionVersion", before.submissionVersion());
      details.put("clearedSubmitterUserId", before.submittedByUserId().toString());
      details.put("reason", "material change after submission; resubmission required");
      audit.appendForTenant(
          tenantId,
          userId,
          "RISK_EVENT_SUBMISSION_CLEARED",
          "risk_event",
          after.id().toString(),
          detailsJson(details));
    }
  }

  private Record requireRecord(UUID tenantId, UUID userId, UUID monitoringId) {
    return call(() -> monitoring.getRecord(tenantId, userId, monitoringId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "MONITORING_RECORD_NOT_FOUND",
                    "No monitoring record " + monitoringId));
  }

  private RiskEvent requireEvent(UUID tenantId, UUID userId, UUID riskEventId) {
    return call(() -> monitoring.getEvent(tenantId, userId, riskEventId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND, "RISK_EVENT_NOT_FOUND", "No risk event " + riskEventId));
  }

  private static void requireEnum(String field, @Nullable String value, Set<String> allowed) {
    if (value != null && !allowed.contains(value)) {
      throw ApiException.validation(field + " must be one of " + allowed);
    }
  }

  private static void requireTitle(@Nullable String title) {
    if (title == null || title.isBlank()) {
      throw ApiException.validation("title is required");
    }
    if (title.trim().length() > 300) {
      throw ApiException.validation("title must be at most 300 characters");
    }
  }

  private static void requireReason(@Nullable String reason) {
    if (reason == null || reason.isBlank()) {
      throw ApiException.validation("a reason is required");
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

  /** Maps V26 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        if (constraint != null && constraint.startsWith("monitoring_records_one_active_per_")) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "ACTIVE_MONITORING_EXISTS",
              "an active monitoring record already exists for this target");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already exists for this target")) {
          return new ApiException(HttpStatus.CONFLICT, "ACTIVE_MONITORING_EXISTS", message);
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
        if (message.contains("reassign first")
            || message.contains("terminal state")
            || message.contains("the tenant is not active")) {
          return ApiException.validation(message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("not an active member")
            || message.contains("only a manager")
            || message.contains("only the monitoring owner")
            || message.contains("only the event owner")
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
