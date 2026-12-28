package com.validexia.monitoring.infrastructure;

import com.validexia.monitoring.application.MonitoringData.Decision;
import com.validexia.monitoring.application.MonitoringData.EventListQuery;
import com.validexia.monitoring.application.MonitoringData.PausePeriod;
import com.validexia.monitoring.application.MonitoringData.Record;
import com.validexia.monitoring.application.MonitoringData.RecordListQuery;
import com.validexia.monitoring.application.MonitoringData.Review;
import com.validexia.monitoring.application.MonitoringData.RiskEvent;
import com.validexia.platform.tenancy.TenantContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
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
 * The monitoring module's only door to its tables. Every method calls a SECURITY DEFINER function
 * from migration V26; the application role holds no direct grants on the monitoring tables. Each
 * call runs through the tenant-aware transaction manager with the tenant context set first, so
 * {@code app.tenant_id} / {@code app.user_id} are the transaction's first settings and the
 * functions' fail-closed guards see them. When the caller already runs inside a transaction these
 * calls join it (REQUIRED propagation), so a source mutation, its audit append, and a generated
 * risk event commit together.
 */
@Repository
public class MonitoringRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public MonitoringRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  // -- Monitoring records ------------------------------------------------------

  public List<Record> listRecords(UUID tenantId, UUID userId, RecordListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_monitoring_records(?, ?, ?, ?, ?, ?, ?)",
                MonitoringRepository::mapRecord,
                tenantId,
                query.targetType(),
                query.ownerUserId(),
                query.status(),
                query.overdue(),
                query.limit(),
                query.offset()));
  }

  public Optional<Record> getRecord(UUID tenantId, UUID userId, UUID monitoringId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_monitoring_record(?, ?)",
                    MonitoringRepository::mapRecord,
                    tenantId,
                    monitoringId)
                .stream()
                .findFirst());
  }

  public UUID createRecord(
      UUID tenantId,
      UUID userId,
      String targetType,
      UUID targetId,
      UUID ownerUserId,
      String cadence,
      @Nullable String notes) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_monitoring_record(?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                targetType,
                targetId,
                ownerUserId,
                cadence,
                notes,
                userId));
  }

  /** Full-replace patch of owner/cadence/notes; false when nothing changed. */
  public boolean updateRecord(
      UUID tenantId,
      UUID userId,
      UUID monitoringId,
      int expectedVersion,
      UUID ownerUserId,
      String cadence,
      @Nullable String notes,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_monitoring_record(?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    monitoringId,
                    expectedVersion,
                    ownerUserId,
                    cadence,
                    notes,
                    reason,
                    userId)));
  }

  public boolean pauseRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.pause_monitoring_record(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    monitoringId,
                    expectedVersion,
                    reason,
                    userId)));
  }

  public boolean resumeRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.resume_monitoring_record(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    monitoringId,
                    expectedVersion,
                    reason,
                    userId)));
  }

  public List<PausePeriod> listPausePeriods(UUID tenantId, UUID userId, UUID monitoringId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_monitoring_pause_periods(?, ?, ?, ?)",
                MonitoringRepository::mapPausePeriod,
                tenantId,
                monitoringId,
                500,
                0));
  }

  public boolean closeRecord(
      UUID tenantId, UUID userId, UUID monitoringId, int expectedVersion, String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.close_monitoring_record(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    monitoringId,
                    expectedVersion,
                    reason,
                    userId)));
  }

  public List<Review> listReviews(UUID tenantId, UUID userId, UUID monitoringId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_monitoring_reviews(?, ?, ?, ?)",
                MonitoringRepository::mapReview,
                tenantId,
                monitoringId,
                500,
                0));
  }

  /** Records a review and moves last/next review atomically; returns the review id. */
  public UUID createReview(
      UUID tenantId, UUID userId, UUID monitoringId, String outcome, @Nullable String notes) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_monitoring_review(?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                monitoringId,
                outcome,
                notes,
                userId));
  }

  // -- Risk events -------------------------------------------------------------

  public List<RiskEvent> listEvents(UUID tenantId, UUID userId, EventListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_risk_events(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                MonitoringRepository::mapEvent,
                tenantId,
                query.status(),
                query.severity(),
                query.eventType(),
                query.sourceType(),
                query.targetType(),
                query.ownerUserId(),
                query.limit(),
                query.offset()));
  }

  public Optional<RiskEvent> getEvent(UUID tenantId, UUID userId, UUID riskEventId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_risk_event(?, ?)",
                    MonitoringRepository::mapEvent,
                    tenantId,
                    riskEventId)
                .stream()
                .findFirst());
  }

  public List<RiskEvent> listEventsForMonitoring(UUID tenantId, UUID userId, UUID monitoringId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_risk_events_for_monitoring(?, ?, ?, ?)",
                MonitoringRepository::mapEvent,
                tenantId,
                monitoringId,
                500,
                0));
  }

  public UUID createManualEvent(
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
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_manual_risk_event(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                title,
                description,
                eventType,
                severity,
                targetType,
                targetId,
                monitoringId,
                findingId,
                remediationPlanId,
                observedAt == null ? null : Timestamp.from(observedAt),
                userId));
  }

  /** Full-replace patch of title/description/severity/notes; false when nothing changed. */
  public boolean updateEvent(
      UUID tenantId,
      UUID userId,
      UUID riskEventId,
      int expectedVersion,
      String title,
      @Nullable String description,
      String severity,
      @Nullable String notes,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_risk_event(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    riskEventId,
                    expectedVersion,
                    title,
                    description,
                    severity,
                    notes,
                    reason,
                    userId)));
  }

  public boolean assignEvent(
      UUID tenantId,
      UUID userId,
      UUID riskEventId,
      int expectedVersion,
      @Nullable UUID ownerUserId,
      String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.assign_risk_event(?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    riskEventId,
                    expectedVersion,
                    ownerUserId,
                    reason,
                    userId)));
  }

  public boolean triageEvent(UUID tenantId, UUID userId, UUID riskEventId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.triage_risk_event(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    riskEventId,
                    expectedVersion,
                    userId)));
  }

  /** Submits for independent decision; returns the new submission version. */
  public int submitEvent(UUID tenantId, UUID userId, UUID riskEventId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          Integer version =
              jdbc.queryForObject(
                  "SELECT public.submit_risk_event(?, ?, ?, ?)",
                  Integer.class,
                  tenantId,
                  riskEventId,
                  expectedVersion,
                  userId);
          return version == null ? 0 : version;
        });
  }

  /** Records a decision + status change atomically; returns the decision id. */
  public UUID decideEvent(
      UUID tenantId,
      UUID userId,
      UUID riskEventId,
      int expectedVersion,
      String decisionType,
      String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.decide_risk_event(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                riskEventId,
                expectedVersion,
                decisionType,
                reason,
                userId));
  }

  public List<Decision> listDecisions(UUID tenantId, UUID userId, UUID riskEventId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_risk_event_decisions(?, ?, ?, ?)",
                MonitoringRepository::mapDecision,
                tenantId,
                riskEventId,
                500,
                0));
  }

  /**
   * Internal generation (V26 allowlist): inserts only when an ACTIVE monitoring record exists for
   * the target; idempotent on {@code sourceEventKey}. Returns the new event id, or null when no
   * active monitoring record exists or the occurrence was already recorded.
   */
  public @Nullable UUID recordSystemEvent(
      UUID tenantId,
      UUID userId,
      String eventType,
      String sourceAction,
      String sourceEventKey,
      @Nullable String sourceReference,
      String title,
      @Nullable String description,
      String targetType,
      UUID targetId,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.record_system_risk_event(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                eventType,
                sourceAction,
                sourceEventKey,
                sourceReference,
                title,
                description,
                targetType,
                targetId,
                monitoringId,
                findingId,
                userId));
  }

  // -- Mapping -----------------------------------------------------------------

  private static Record mapRecord(ResultSet rs, int row) throws SQLException {
    return new Record(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("target_type"),
        rs.getObject("target_id", UUID.class),
        rs.getString("target_label"),
        rs.getObject("vendor_id", UUID.class),
        rs.getObject("fourth_party_id", UUID.class),
        rs.getObject("arrangement_id", UUID.class),
        rs.getObject("internal_system_id", UUID.class),
        rs.getObject("access_grant_id", UUID.class),
        rs.getObject("owner_user_id", UUID.class),
        rs.getString("status"),
        rs.getString("cadence"),
        rs.getString("notes"),
        rs.getObject("last_reviewed_at", LocalDate.class),
        rs.getObject("next_review_at", LocalDate.class),
        rs.getBoolean("overdue"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getInt("version"),
        rs.getLong("review_count"),
        rs.getLong("open_event_count"),
        rs.getLong("evidence_count"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static PausePeriod mapPausePeriod(ResultSet rs, int row) throws SQLException {
    return new PausePeriod(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("monitoring_id", UUID.class),
        rs.getBoolean("legacy_pause"),
        toInstant(rs.getObject("paused_at", OffsetDateTime.class)),
        rs.getObject("paused_by_user_id", UUID.class),
        rs.getString("pause_reason"),
        toInstant(rs.getObject("resumed_at", OffsetDateTime.class)),
        rs.getObject("resumed_by_user_id", UUID.class),
        rs.getString("resume_reason"),
        toInstant(rs.getObject("closed_at", OffsetDateTime.class)),
        rs.getObject("closed_by_user_id", UUID.class),
        rs.getString("close_reason"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)));
  }

  private static Review mapReview(ResultSet rs, int row) throws SQLException {
    return new Review(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("monitoring_id", UUID.class),
        rs.getString("outcome"),
        rs.getString("notes"),
        rs.getObject("reviewed_by_user_id", UUID.class),
        toInstant(rs.getObject("reviewed_at", OffsetDateTime.class)));
  }

  private static RiskEvent mapEvent(ResultSet rs, int row) throws SQLException {
    return new RiskEvent(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("title"),
        rs.getString("description"),
        rs.getString("event_type"),
        rs.getString("severity"),
        rs.getString("status"),
        rs.getString("source_type"),
        rs.getString("source_action"),
        rs.getString("source_reference"),
        rs.getString("target_type"),
        rs.getObject("target_id", UUID.class),
        rs.getString("target_label"),
        rs.getObject("vendor_id", UUID.class),
        rs.getObject("fourth_party_id", UUID.class),
        rs.getObject("arrangement_id", UUID.class),
        rs.getObject("internal_system_id", UUID.class),
        rs.getObject("access_grant_id", UUID.class),
        rs.getObject("monitoring_id", UUID.class),
        rs.getObject("finding_id", UUID.class),
        rs.getString("finding_title"),
        rs.getObject("remediation_plan_id", UUID.class),
        rs.getString("remediation_title"),
        rs.getObject("owner_user_id", UUID.class),
        rs.getObject("reporter_user_id", UUID.class),
        rs.getString("notes"),
        toInstant(rs.getObject("detected_at", OffsetDateTime.class)),
        toInstant(rs.getObject("observed_at", OffsetDateTime.class)),
        rs.getInt("version"),
        rs.getInt("submission_version"),
        rs.getObject("submitted_by_user_id", UUID.class),
        toInstant(rs.getObject("submitted_at", OffsetDateTime.class)),
        rs.getLong("evidence_count"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static Decision mapDecision(ResultSet rs, int row) throws SQLException {
    return new Decision(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("risk_event_id", UUID.class),
        rs.getString("event_title"),
        rs.getString("event_status"),
        rs.getString("decision_type"),
        rs.getString("reason"),
        rs.getObject("decided_by_user_id", UUID.class),
        toInstant(rs.getObject("decided_at", OffsetDateTime.class)),
        rs.getInt("submission_version"),
        rs.getString("previous_status"),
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

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
