package com.validexia.scenariodecisions.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Decision;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Evidence;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.ListQuery;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Package;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.SubmissionVersion;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Summary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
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
 * The scenario-decision module's only door to its tables. Every method calls a SECURITY DEFINER
 * function from migration V28 (evidence link/unlink reuse the M3.12 functions); the application
 * role holds no direct grants on the package tables. Each call runs through the tenant-aware
 * transaction manager with the tenant context set first, so {@code app.tenant_id} / {@code
 * app.user_id} are the transaction's first settings and the functions' fail-closed guards see them.
 * When the service already runs inside a transaction these calls join it (REQUIRED propagation), so
 * a mutation and its audit append commit together.
 */
@Repository
public class ScenarioDecisionRepository {

  /** One portfolio row plus the filtered total the list function carries on every row. */
  public record SummaryRow(Summary summary, long totalCount) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public ScenarioDecisionRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<SummaryRow> listPackages(UUID tenantId, UUID userId, ListQuery query) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_decision_packages(?, ?, ?, ?, ?, ?, ?)",
                (rs, row) -> new SummaryRow(mapSummary(rs), rs.getLong("total_count")),
                tenantId,
                query.status(),
                query.ownerUserId(),
                toTimestamp(query.createdFrom()),
                toTimestamp(query.createdTo()),
                query.limit(),
                query.offset()));
  }

  public Optional<Package> getPackage(UUID tenantId, UUID userId, UUID packageId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_scenario_decision_package(?, ?)",
                    (rs, row) -> mapPackage(rs),
                    tenantId,
                    packageId)
                .stream()
                .findFirst());
  }

  public UUID createPackage(
      UUID tenantId,
      UUID userId,
      String title,
      @Nullable String description,
      String snapshotJson,
      Instant comparisonGeneratedAt,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_scenario_decision_package(?, ?, ?, CAST(? AS jsonb), ?, ?,"
                    + " ?, ?)",
                UUID.class,
                tenantId,
                title,
                description,
                snapshotJson,
                Timestamp.from(comparisonGeneratedAt),
                ownerUserId,
                reviewerUserId,
                userId));
  }

  /** Full-replace draft patch; false when nothing changed. The snapshot is never a parameter. */
  public boolean updateDraft(
      UUID tenantId,
      UUID userId,
      UUID packageId,
      int expectedVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      @Nullable String proposedDisposition,
      @Nullable String summary,
      @Nullable String observations,
      boolean limitationsAcknowledged,
      @Nullable String nextSteps,
      @Nullable String rationale) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_scenario_decision_package_draft(?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    packageId,
                    expectedVersion,
                    title,
                    description,
                    ownerUserId,
                    reviewerUserId,
                    proposedDisposition,
                    summary,
                    observations,
                    limitationsAcknowledged,
                    nextSteps,
                    rationale,
                    userId)));
  }

  /** Submits for independent review; returns the new submission version. */
  public int submitPackage(UUID tenantId, UUID userId, UUID packageId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          Integer version =
              jdbc.queryForObject(
                  "SELECT public.submit_scenario_decision_package(?, ?, ?, ?)",
                  Integer.class,
                  tenantId,
                  packageId,
                  expectedVersion,
                  userId);
          return version == null ? 0 : version;
        });
  }

  public boolean withdrawPackage(UUID tenantId, UUID userId, UUID packageId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.withdraw_scenario_decision_package(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    packageId,
                    expectedVersion,
                    userId)));
  }

  public boolean revisePackage(UUID tenantId, UUID userId, UUID packageId, int expectedVersion) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.revise_scenario_decision_package(?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    packageId,
                    expectedVersion,
                    userId)));
  }

  /** Records a decision + status change atomically; returns the decision id. */
  public UUID decidePackage(
      UUID tenantId,
      UUID userId,
      UUID packageId,
      int expectedVersion,
      String decisionType,
      String reason) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.decide_scenario_decision_package(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                packageId,
                expectedVersion,
                decisionType,
                reason,
                userId));
  }

  /** Decision history in stable order; {@code packageId} null reads the tenant-wide history. */
  public List<Decision> listDecisions(
      UUID tenantId, UUID userId, @Nullable UUID packageId, int limit, int offset) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_decision_package_decisions(?, ?, ?, ?)",
                ScenarioDecisionRepository::mapDecision,
                tenantId,
                packageId,
                limit,
                offset));
  }

  public List<SubmissionVersion> listVersions(UUID tenantId, UUID userId, UUID packageId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_decision_package_versions(?, ?)",
                (rs, row) -> mapVersion(rs),
                tenantId,
                packageId));
  }

  public List<Evidence> listEvidence(UUID tenantId, UUID userId, UUID packageId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_scenario_decision_package_evidence(?, ?)",
                ScenarioDecisionRepository::mapEvidence,
                tenantId,
                packageId));
  }

  /**
   * Links a document as package evidence through the M3.12 function, whose package branch refuses
   * unless the package is DRAFT. Returns the link id.
   */
  public UUID linkEvidence(UUID tenantId, UUID userId, UUID packageId, UUID documentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.link_document_evidence(?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                documentId,
                "SCENARIO_DECISION_PACKAGE",
                packageId,
                userId));
  }

  /** Unlinks one evidence link; false when it was already unlinked (idempotent). */
  public boolean unlinkEvidence(UUID tenantId, UUID userId, UUID linkId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.unlink_document_evidence(?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    linkId,
                    userId)));
  }

  private static Summary mapSummary(ResultSet rs) throws SQLException {
    return new Summary(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("title"),
        rs.getString("status"),
        rs.getString("proposed_disposition"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("owner_user_id", UUID.class),
        rs.getObject("reviewer_user_id", UUID.class),
        requireInstant(rs.getObject("comparison_generated_at", OffsetDateTime.class)),
        rs.getInt("scenario_count"),
        rs.getBoolean("comparison_complete"),
        rs.getLong("evidence_count"),
        rs.getInt("version"),
        rs.getInt("submission_version"),
        rs.getObject("submitted_by_user_id", UUID.class),
        toInstant(rs.getObject("submitted_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private Package mapPackage(ResultSet rs) throws SQLException {
    return new Package(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("title"),
        rs.getString("description"),
        rs.getString("status"),
        parseJson(rs.getString("comparison_snapshot")),
        requireInstant(rs.getObject("comparison_generated_at", OffsetDateTime.class)),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getObject("owner_user_id", UUID.class),
        rs.getObject("reviewer_user_id", UUID.class),
        rs.getString("proposed_disposition"),
        rs.getString("summary"),
        rs.getString("observations"),
        rs.getBoolean("limitations_acknowledged"),
        rs.getString("next_steps"),
        rs.getString("rationale"),
        rs.getInt("version"),
        rs.getInt("submission_version"),
        rs.getObject("submitted_by_user_id", UUID.class),
        toInstant(rs.getObject("submitted_at", OffsetDateTime.class)),
        rs.getObject("withdrawn_by_user_id", UUID.class),
        toInstant(rs.getObject("withdrawn_at", OffsetDateTime.class)),
        rs.getLong("evidence_count"),
        requireInstant(rs.getObject("created_at", OffsetDateTime.class)),
        requireInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private static Decision mapDecision(ResultSet rs, int row) throws SQLException {
    return new Decision(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("package_id", UUID.class),
        rs.getString("package_title"),
        rs.getString("package_status"),
        rs.getString("decision_type"),
        rs.getString("reason"),
        rs.getObject("decided_by_user_id", UUID.class),
        requireInstant(rs.getObject("decided_at", OffsetDateTime.class)),
        rs.getInt("submission_version"));
  }

  private SubmissionVersion mapVersion(ResultSet rs) throws SQLException {
    return new SubmissionVersion(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("package_id", UUID.class),
        rs.getInt("submission_version"),
        rs.getString("title"),
        rs.getString("description"),
        rs.getObject("owner_user_id", UUID.class),
        rs.getObject("reviewer_user_id", UUID.class),
        rs.getString("proposed_disposition"),
        rs.getString("summary"),
        rs.getString("observations"),
        rs.getBoolean("limitations_acknowledged"),
        rs.getString("next_steps"),
        rs.getString("rationale"),
        parseJson(rs.getString("evidence_refs")),
        rs.getObject("submitted_by_user_id", UUID.class),
        requireInstant(rs.getObject("submitted_at", OffsetDateTime.class)));
  }

  private static Evidence mapEvidence(ResultSet rs, int row) throws SQLException {
    return new Evidence(
        rs.getObject("link_id", UUID.class),
        rs.getObject("document_id", UUID.class),
        rs.getString("file_name"),
        rs.getString("file_type"),
        rs.getLong("file_size"),
        rs.getString("processing_status"),
        rs.getObject("uploaded_by_user_id", UUID.class),
        requireInstant(rs.getObject("document_created_at", OffsetDateTime.class)),
        rs.getObject("linked_by_user_id", UUID.class),
        requireInstant(rs.getObject("linked_at", OffsetDateTime.class)),
        rs.getObject("unlinked_by_user_id", UUID.class),
        toInstant(rs.getObject("unlinked_at", OffsetDateTime.class)));
  }

  private JsonNode parseJson(@Nullable String value) {
    if (value == null) {
      return json.nullNode();
    }
    return json.readTree(value);
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static @Nullable Timestamp toTimestamp(@Nullable Instant value) {
    return value == null ? null : Timestamp.from(value);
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
