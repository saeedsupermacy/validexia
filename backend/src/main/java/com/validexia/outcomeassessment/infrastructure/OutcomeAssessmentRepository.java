package com.validexia.outcomeassessment.infrastructure;

import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Assessment;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.AssessmentVersion;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Decision;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Evidence;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.ListQuery;
import com.validexia.platform.tenancy.TenantContext;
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
 * The outcome-assessment module's only door to its tables. Every method calls a SECURITY DEFINER
 * function from migration V30; the application role holds no direct grants on the assessment
 * tables. Each call runs through the tenant-aware transaction manager with the tenant context set
 * first, so {@code app.tenant_id} / {@code app.user_id} are the transaction's first settings and
 * the functions' fail-closed guards see them. When the service already runs inside a transaction
 * these calls join it (REQUIRED propagation), so a mutation and its audit append commit together.
 */
@Repository
public class OutcomeAssessmentRepository {

  /** One list row plus the filtered total the list function carries on every row. */
  public record AssessmentRow(Assessment assessment, long totalCount) {}

  /** One decision-history row plus the filtered total. */
  public record DecisionRow(Decision decision, long totalCount) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public OutcomeAssessmentRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<AssessmentRow> listAssessments(UUID tenantId, UUID userId, ListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_outcome_assessments(?, ?, ?, ?, ?, ?)",
                (rs, row) -> new AssessmentRow(mapAssessment(rs), rs.getLong("total_count")),
                tenantId,
                query.packageId(),
                query.executionPlanId(),
                query.status(),
                query.limit(),
                query.offset()));
  }

  public Optional<Assessment> getAssessment(UUID tenantId, UUID userId, UUID assessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_outcome_assessment(?, ?)",
                    (rs, row) -> mapAssessment(rs),
                    tenantId,
                    assessmentId)
                .stream()
                .findFirst());
  }

  public List<AssessmentVersion> listVersions(UUID tenantId, UUID userId, UUID assessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_outcome_assessment_versions(?, ?)",
                (rs, row) ->
                    new AssessmentVersion(
                        rs.getObject("id", UUID.class),
                        rs.getObject("assessment_id", UUID.class),
                        rs.getInt("submission_version"),
                        rs.getString("scope_type"),
                        parseJson(rs.getString("scope_refs")),
                        parseJson(rs.getString("content")),
                        rs.getString("observed_classification"),
                        rs.getString("conclusion"),
                        rs.getString("causal_attribution"),
                        parseJson(rs.getString("evidence_refs")),
                        rs.getObject("submitted_by_user_id", UUID.class),
                        requireInstant(rs.getObject("submitted_at", OffsetDateTime.class))),
                tenantId,
                assessmentId));
  }

  public List<DecisionRow> listDecisions(
      UUID tenantId, UUID userId, @Nullable UUID assessmentId, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_outcome_assessment_decisions(?, ?, ?, ?)",
                (rs, row) -> new DecisionRow(mapDecision(rs), rs.getLong("total_count")),
                tenantId,
                assessmentId,
                limit,
                offset));
  }

  public List<Evidence> listEvidence(UUID tenantId, UUID userId, UUID assessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_outcome_assessment_evidence(?, ?)",
                (rs, row) ->
                    new Evidence(
                        rs.getObject("link_id", UUID.class),
                        rs.getObject("document_id", UUID.class),
                        rs.getString("file_name"),
                        rs.getString("file_type"),
                        rs.getLong("file_size"),
                        rs.getString("sha256"),
                        rs.getString("processing_status"),
                        "Ready".equals(rs.getString("processing_status")),
                        rs.getObject("linked_by_user_id", UUID.class),
                        requireInstant(rs.getObject("linked_at", OffsetDateTime.class))),
                tenantId,
                assessmentId));
  }

  public UUID createAssessment(
      UUID tenantId,
      UUID userId,
      UUID packageId,
      UUID executionPlanId,
      String scopeType,
      JsonNode scopeRefs,
      JsonNode content,
      @Nullable UUID supersedesAssessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_outcome_assessment(?, ?, ?, ?, CAST(? AS jsonb),"
                    + " CAST(? AS jsonb), ?, ?)",
                UUID.class,
                tenantId,
                packageId,
                executionPlanId,
                scopeType,
                json.writeValueAsString(scopeRefs),
                json.writeValueAsString(content),
                supersedesAssessmentId,
                userId));
  }

  public void updateDraft(
      UUID tenantId,
      UUID userId,
      UUID assessmentId,
      int expectedVersion,
      String scopeType,
      JsonNode scopeRefs,
      JsonNode content) {
    inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.update_outcome_assessment_draft(?, ?, ?, ?, CAST(? AS jsonb),"
                    + " CAST(? AS jsonb), ?)",
                Boolean.class,
                tenantId,
                assessmentId,
                expectedVersion,
                scopeType,
                json.writeValueAsString(scopeRefs),
                json.writeValueAsString(content),
                userId));
  }

  public int submit(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    Integer submissionVersion =
        inTenant(
            tenantId,
            userId,
            () ->
                jdbc.queryForObject(
                    "SELECT public.submit_outcome_assessment(?, ?, ?, ?)",
                    Integer.class,
                    tenantId,
                    assessmentId,
                    expectedVersion,
                    userId));
    return submissionVersion == null ? 0 : submissionVersion;
  }

  public void revise(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.revise_outcome_assessment(?, ?, ?, ?)",
                Boolean.class,
                tenantId,
                assessmentId,
                expectedVersion,
                userId));
  }

  public void withdraw(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.withdraw_outcome_assessment(?, ?, ?, ?)",
                Boolean.class,
                tenantId,
                assessmentId,
                expectedVersion,
                userId));
  }

  public UUID decide(
      UUID tenantId,
      UUID userId,
      UUID assessmentId,
      int submissionVersion,
      String decisionType,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.decide_outcome_assessment(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                assessmentId,
                submissionVersion,
                decisionType,
                reason,
                userId));
  }

  private Assessment mapAssessment(ResultSet rs) throws SQLException {
    return new Assessment(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("package_id", UUID.class),
        rs.getString("package_title"),
        rs.getString("package_status"),
        rs.getInt("approved_submission_version"),
        rs.getObject("approval_decision_id", UUID.class),
        rs.getObject("execution_plan_id", UUID.class),
        rs.getString("scope_type"),
        parseJson(rs.getString("scope_refs")),
        rs.getString("status"),
        rs.getObject("assessor_user_id", UUID.class),
        rs.getObject("supersedes_assessment_id", UUID.class),
        parseJson(rs.getString("content")),
        rs.getString("observed_classification"),
        rs.getString("conclusion"),
        rs.getString("causal_attribution"),
        rs.getInt("submission_version"),
        rs.getObject("submitted_by_user_id", UUID.class),
        requireInstant(rs.getObject("submitted_at", OffsetDateTime.class)),
        rs.getObject("withdrawn_by_user_id", UUID.class),
        toInstant(rs.getObject("withdrawn_at", OffsetDateTime.class)),
        rs.getLong("evidence_count"),
        rs.getString("latest_decision_type"),
        rs.getObject("latest_decided_by_user_id", UUID.class),
        toInstant(rs.getObject("latest_decided_at", OffsetDateTime.class)),
        rs.getString("latest_decision_reason"),
        rs.getInt("version"),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static Decision mapDecision(ResultSet rs) throws SQLException {
    return new Decision(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getInt("submission_version"),
        rs.getString("decision_type"),
        rs.getString("reason"),
        rs.getObject("decided_by_user_id", UUID.class),
        requireInstant(rs.getObject("decided_at", OffsetDateTime.class)));
  }

  private JsonNode parseJson(@Nullable String value) {
    return value == null ? json.createObjectNode() : json.readTree(value);
  }

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  private static Instant requireInstant(@Nullable OffsetDateTime value) {
    return value == null ? Instant.EPOCH : value.toInstant();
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
