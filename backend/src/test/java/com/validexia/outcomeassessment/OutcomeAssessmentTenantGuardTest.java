package com.validexia.outcomeassessment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Fail-closed tenant guards (V30, same contract as V25/V26/V28/V29). Every outcome-assessment
 * function must reject execution unless the session's {@code app.tenant_id} exactly matches the
 * tenant argument, and mutations additionally bind the actor to {@code app.user_id} with an active
 * membership. Also covers cross-tenant invisibility, the append-only version/decision triggers,
 * submitted-content immutability, database-level self-decision blocking, stale-source decision
 * refusal, and the row lock serializing concurrent decisions so exactly one decision is recorded
 * per submitted version.
 */
class OutcomeAssessmentTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private static final String SNAPSHOT =
      "{\"schemaVersion\":1,\"kind\":\"SCENARIO_COMPARISON_SNAPSHOT\",\"historical\":true,"
          + "\"scenarios\":[{},{}]}";

  private record Seed(
      UUID tenantId,
      UUID ownerId,
      UUID adminId,
      UUID memberId,
      UUID packageId,
      UUID planId,
      UUID instructionId,
      UUID documentId,
      UUID assessmentId) {}

  private JdbcTemplate appSession() throws Exception {
    Connection connection = TestDatabase.appDataSource().getConnection();
    return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
  }

  private void close(JdbcTemplate session) {
    ((SingleConnectionDataSource) session.getDataSource()).destroy();
  }

  private void setContext(JdbcTemplate session, UUID tenantId, UUID userId) {
    session.queryForObject(
        "SELECT set_config('app.tenant_id', ?, false)", String.class, tenantId.toString());
    if (userId != null) {
      session.queryForObject(
          "SELECT set_config('app.user_id', ?, false)", String.class, userId.toString());
    }
  }

  private void probe(JdbcTemplate session, String sql, Object... args) {
    session.query(sql, (RowCallbackHandler) rs -> {}, args);
  }

  private void assertTenantRejected(JdbcTemplate session, String sql, Object... args) {
    DataAccessException error =
        assertThrows(DataAccessException.class, () -> probe(session, sql, args));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("tenant context mismatch"),
        "expected a tenant-guard rejection but got: " + error.getMessage());
  }

  private UUID seedUser(UUID tenantId, String role) {
    UUID userId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.users (id, external_subject) VALUES (?, ?)", userId, "sub-" + userId);
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return userId;
  }

  private String content(UUID documentId) {
    return "{\"observedClassification\":\"POSITIVE_CHANGE_OBSERVED\","
        + "\"observedExplanation\":\"reviews now weekly\","
        + "\"baseline\":{\"available\":true,\"description\":\"monthly reviews\","
        + "\"sourceType\":\"MANUAL_OBSERVATION\",\"sourceLabel\":\"notes\","
        + "\"observedDate\":\"2026-12-01\"},"
        + "\"current\":{\"available\":true,\"description\":\"weekly reviews\","
        + "\"sourceType\":\"MANUAL_OBSERVATION\",\"sourceLabel\":\"notes\","
        + "\"observedDate\":\"2026-12-20\"},"
        + "\"comparisonSupported\":true,"
        + "\"evidenceNotes\":[{\"documentId\":\""
        + documentId
        + "\",\"source\":\"vendor letter\",\"why\":\"shows weekly reviews\"}],"
        + "\"limitations\":[\"EXTERNAL_FACTORS\"],\"limitationNote\":\"other changes possible\","
        + "\"conclusion\":\"EFFECTIVE\",\"conclusionExplanation\":\"documented improvement\"}";
  }

  /** Approved package + plan + succeeded instruction + Ready document + submitted assessment. */
  private Seed seed(boolean submit) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T', ?)",
        tenantId,
        "t-" + tenantId);
    UUID ownerId = seedUser(tenantId, "owner");
    UUID adminId = seedUser(tenantId, "admin");
    UUID memberId = seedUser(tenantId, "member");
    UUID packageId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_decision_packages (id, tenant_id, title,"
            + " comparison_snapshot, comparison_generated_at, created_by_user_id, owner_user_id,"
            + " status, submission_version, submitted_by_user_id, submitted_at)"
            + " VALUES (?, ?, 'Guard package', CAST(? AS jsonb), now(), ?, ?, 'APPROVED', 1, ?,"
            + " now())",
        packageId,
        tenantId,
        SNAPSHOT,
        memberId,
        memberId,
        memberId);
    UUID approvalDecisionId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_decision_package_decisions (id, tenant_id, package_id,"
            + " decision_type, reason, decided_by_user_id, submission_version)"
            + " VALUES (?, ?, ?, 'APPROVE_PREPARATION', 'reviewed', ?, 1)",
        approvalDecisionId,
        tenantId,
        packageId,
        adminId);
    UUID planId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_execution_plans (id, tenant_id, package_id,"
            + " approved_submission_version, approval_decision_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 1, ?, 'COMPLETED', ?)",
        planId,
        tenantId,
        packageId,
        approvalDecisionId,
        memberId);
    UUID instructionId = UUID.randomUUID();
    UUID monitoringId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_execution_instructions (id, tenant_id, plan_id, action_type,"
            + " target_type, target_id, parameters, status, idempotency_key, created_by_user_id,"
            + " authorized_by_user_id, authorized_at, executed_by_user_id, executed_at,"
            + " attempt_count, result_type, result_id)"
            + " VALUES (?, ?, ?, 'MONITORING_CADENCE_CHANGE', 'MONITORING_RECORD', ?,"
            + " CAST('{}' AS jsonb), 'SUCCEEDED', ?, ?, ?, now(), ?, now(), 1,"
            + " 'MONITORING_RECORD', ?)",
        instructionId,
        tenantId,
        planId,
        monitoringId,
        "guard-key-" + UUID.randomUUID(),
        memberId,
        adminId,
        memberId,
        monitoringId);
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, file_name, file_type, file_size, sha256,"
            + " storage_key, processing_status, uploaded_by_user_id)"
            + " VALUES (?, ?, 'evidence.txt', 'text/plain', 10, 'abc123', 'k', 'Ready', ?)",
        documentId,
        tenantId,
        memberId);

    JdbcTemplate session = appSession();
    try {
      setContext(session, tenantId, memberId);
      UUID assessmentId =
          session.queryForObject(
              "SELECT public.create_outcome_assessment(?, ?, ?, 'INSTRUCTION', CAST(? AS jsonb),"
                  + " CAST(? AS jsonb), NULL, ?)",
              UUID.class,
              tenantId,
              packageId,
              planId,
              "[{\"type\":\"INSTRUCTION\",\"id\":\"" + instructionId + "\"}]",
              content(documentId),
              memberId);
      session.queryForObject(
          "SELECT public.link_document_evidence(?, ?, 'OUTCOME_ASSESSMENT', ?, ?)",
          UUID.class,
          tenantId,
          documentId,
          assessmentId,
          memberId);
      if (submit) {
        session.queryForObject(
            "SELECT public.submit_outcome_assessment(?, ?, 1, ?)",
            Integer.class,
            tenantId,
            assessmentId,
            memberId);
      }
      return new Seed(
          tenantId,
          ownerId,
          adminId,
          memberId,
          packageId,
          planId,
          instructionId,
          documentId,
          assessmentId);
    } finally {
      close(session);
    }
  }

  @Test
  void everyFunctionRejectsTenantContextMismatch() throws Exception {
    Seed seed = seed(true);
    UUID otherTenant = UUID.randomUUID();
    JdbcTemplate session = appSession();
    try {
      setContext(session, otherTenant, seed.memberId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_outcome_assessments(?, NULL, NULL, NULL, 50, 0)",
          seed.tenantId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.get_outcome_assessment(?, ?)",
          seed.tenantId(),
          seed.assessmentId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_outcome_assessment_versions(?, ?)",
          seed.tenantId(),
          seed.assessmentId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_outcome_assessment_decisions(?, NULL, 50, 0)",
          seed.tenantId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_outcome_assessment_evidence(?, ?)",
          seed.tenantId(),
          seed.assessmentId());
      assertTenantRejected(
          session,
          "SELECT public.create_outcome_assessment(?, ?, ?, 'INSTRUCTION', CAST('[]' AS jsonb),"
              + " CAST('{}' AS jsonb), NULL, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.planId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.update_outcome_assessment_draft(?, ?, 1, 'INSTRUCTION',"
              + " CAST('[]' AS jsonb), CAST('{}' AS jsonb), ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.submit_outcome_assessment(?, ?, 1, ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.revise_outcome_assessment(?, ?, 1, ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.withdraw_outcome_assessment(?, ?, 1, ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', NULL, ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.adminId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.get_outcome_assessment_follow_up_eligibility(?, ?)",
          seed.tenantId(),
          seed.assessmentId());
      assertTenantRejected(
          session,
          "SELECT public.create_outcome_assessment_follow_up(?, ?, 'NEW_EVIDENCE', 'reason',"
              + " CAST('[]' AS jsonb), CAST('{}' AS jsonb), ?)",
          seed.tenantId(),
          seed.assessmentId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_outcome_assessment_lineage(?, ?, 100, 0)",
          seed.tenantId(),
          seed.assessmentId());
    } finally {
      close(session);
    }
  }

  @Test
  void crossTenantReadsSeeNothingAndActorMismatchIsRejected() throws Exception {
    Seed seed = seed(true);
    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T2', ?)",
        otherTenant,
        "t-" + otherTenant);
    UUID otherMember = seedUser(otherTenant, "member");
    JdbcTemplate session = appSession();
    try {
      setContext(session, otherTenant, otherMember);
      Integer visible =
          session.queryForObject(
              "SELECT count(*) FROM public.get_outcome_assessment(?, ?)",
              Integer.class,
              otherTenant,
              seed.assessmentId());
      assertEquals(0, visible);
      Integer listed =
          session.queryForObject(
              "SELECT count(*) FROM public.list_outcome_assessments(?, ?, NULL, NULL, 50, 0)",
              Integer.class,
              otherTenant,
              seed.packageId());
      assertEquals(0, listed);

      // Actor argument must equal app.user_id.
      setContext(session, seed.tenantId(), seed.memberId());
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.withdraw_outcome_assessment(?, ?, 2, ?)",
                      seed.tenantId(),
                      seed.assessmentId(),
                      seed.adminId()));
      assertTrue(error.getMessage().contains("actor context mismatch"), error.getMessage());
    } finally {
      close(session);
    }
  }

  @Test
  void submittedContentAndHistoryAreImmutableInTheDatabase() throws Exception {
    Seed seed = seed(true);
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.outcome_assessment_versions SET conclusion = 'NOT_EFFECTIVE'"
                    + " WHERE assessment_id = ?",
                seed.assessmentId()));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "DELETE FROM public.outcome_assessment_versions WHERE assessment_id = ?",
                seed.assessmentId()));
    DataAccessException error =
        assertThrows(
            DataAccessException.class,
            () ->
                admin.update(
                    "UPDATE public.outcome_assessments SET conclusion = 'NOT_EFFECTIVE'"
                        + " WHERE id = ?",
                    seed.assessmentId()));
    assertTrue(error.getMessage().contains("immutable"), error.getMessage());
    // Causal attribution can never be established.
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.outcome_assessments SET causal_attribution = 'ESTABLISHED'"
                    + " WHERE id = ?",
                seed.assessmentId()));
  }

  @Test
  void selfDecisionAndNonManagerDecisionAreBlockedInTheDatabase() throws Exception {
    Seed seed = seed(true);
    // The assessor is a member: manager gate fires first.
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.memberId());
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', NULL, ?)",
                      seed.tenantId(),
                      seed.assessmentId(),
                      seed.memberId()));
      assertTrue(error.getMessage().contains("only a manager"), error.getMessage());
    } finally {
      close(session);
    }
    // Promote the submitter to admin: self-decision is still blocked.
    admin.update(
        "UPDATE public.memberships SET role = 'admin' WHERE user_id = ? AND tenant_id = ?",
        seed.memberId(),
        seed.tenantId());
    JdbcTemplate adminSession = appSession();
    try {
      setContext(adminSession, seed.tenantId(), seed.memberId());
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      adminSession,
                      "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', NULL, ?)",
                      seed.tenantId(),
                      seed.assessmentId(),
                      seed.memberId()));
      assertTrue(error.getMessage().contains("self-decision"), error.getMessage());
    } finally {
      close(adminSession);
    }
  }

  @Test
  void staleSourceChangeRefusesDecisionAndReviseRecovers() throws Exception {
    Seed seed = seed(true);
    // Material source change after submission: the plan state moves.
    admin.update(
        "UPDATE public.scenario_execution_plans SET status = 'BLOCKED', version = version + 1"
            + " WHERE id = ?",
        seed.planId());
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.adminId());
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', NULL, ?)",
                      seed.tenantId(),
                      seed.assessmentId(),
                      seed.adminId()));
      assertTrue(error.getMessage().contains("stale assessment"), error.getMessage());
      assertTrue(error.getMessage().contains("plan"), error.getMessage());

      // The assessor revises the stale submission and resubmits a corrected version.
      setContext(session, seed.tenantId(), seed.memberId());
      Integer version =
          session.queryForObject(
              "SELECT version FROM public.get_outcome_assessment(?, ?)",
              Integer.class,
              seed.tenantId(),
              seed.assessmentId());
      session.queryForObject(
          "SELECT public.revise_outcome_assessment(?, ?, ?, ?)",
          Boolean.class,
          seed.tenantId(),
          seed.assessmentId(),
          version,
          seed.memberId());
      Integer submission =
          session.queryForObject(
              "SELECT public.submit_outcome_assessment(?, ?, ?, ?)",
              Integer.class,
              seed.tenantId(),
              seed.assessmentId(),
              version + 1,
              seed.memberId());
      assertEquals(2, submission);
      setContext(session, seed.tenantId(), seed.adminId());
      UUID decisionId =
          session.queryForObject(
              "SELECT public.decide_outcome_assessment(?, ?, 2, 'APPROVED', 'reviewed', ?)",
              UUID.class,
              seed.tenantId(),
              seed.assessmentId(),
              seed.adminId());
      assertTrue(decisionId != null);
    } finally {
      close(session);
    }
    Integer versions =
        admin.queryForObject(
            "SELECT count(*) FROM public.outcome_assessment_versions WHERE assessment_id = ?",
            Integer.class,
            seed.assessmentId());
    assertEquals(2, versions, "the stale submitted version is preserved");
  }

  @Test
  void followUpLineageIsGuardedInTheDatabase() throws Exception {
    Seed seed = seed(true);
    Seed other = seed(true);
    JdbcTemplate session = appSession();
    try {
      // Approve the parent, then start a follow-up in the database.
      setContext(session, seed.tenantId(), seed.adminId());
      session.queryForObject(
          "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', 'reviewed', ?)",
          UUID.class,
          seed.tenantId(),
          seed.assessmentId(),
          seed.adminId());
      setContext(session, seed.tenantId(), seed.memberId());
      // Cross-tenant parent is indistinguishable from missing.
      DataAccessException crossTenant =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.create_outcome_assessment_follow_up(?, ?, 'NEW_EVIDENCE',"
                          + " 'reason', CAST(? AS jsonb), CAST('{}' AS jsonb), ?)",
                      seed.tenantId(),
                      other.assessmentId(),
                      "[{\"type\":\"DOCUMENT\",\"id\":\"" + seed.documentId() + "\"}]",
                      seed.memberId()));
      assertTrue(
          crossTenant.getMessage().contains("not found in tenant"), crossTenant.getMessage());
      UUID childId =
          session.queryForObject(
              "SELECT public.create_outcome_assessment_follow_up(?, ?, 'NEW_EVIDENCE', 'reason',"
                  + " CAST(? AS jsonb), CAST(? AS jsonb), ?)",
              UUID.class,
              seed.tenantId(),
              seed.assessmentId(),
              "[{\"type\":\"DOCUMENT\",\"id\":\"" + seed.documentId() + "\"}]",
              content(seed.documentId()),
              seed.memberId());
      // Evidence is never auto-copied from the parent.
      Integer childEvidence =
          admin.queryForObject(
              "SELECT count(*) FROM public.document_evidence_links"
                  + " WHERE target_type = 'OUTCOME_ASSESSMENT' AND target_id = ?"
                  + " AND unlinked_at IS NULL",
              Integer.class,
              childId);
      assertEquals(0, childEvidence);
      // Lineage provenance is immutable: reparenting (including circular/self) is refused.
      DataAccessException reparent =
          assertThrows(
              DataAccessException.class,
              () ->
                  admin.update(
                      "UPDATE public.outcome_assessments SET parent_assessment_id = id"
                          + " WHERE id = ?",
                      childId));
      assertTrue(
          reparent.getMessage().contains("immutable")
              || reparent.getMessage().contains("own follow-up parent")
              || reparent.getMessage().contains("tenant context mismatch"),
          reparent.getMessage());
      // Self-parentage is refused by check constraint even on direct insert.
      UUID selfId = UUID.randomUUID();
      admin.queryForObject(
          "SELECT set_config('app.tenant_id', ?, false)", String.class, seed.tenantId().toString());
      assertThrows(
          DataAccessException.class,
          () ->
              admin.update(
                  "INSERT INTO public.outcome_assessments (id, tenant_id, package_id,"
                      + " approved_submission_version, approval_decision_id, execution_plan_id,"
                      + " scope_type, scope_refs, assessor_user_id, parent_assessment_id,"
                      + " parent_submission_version, follow_up_trigger, follow_up_reason)"
                      + " SELECT ?, tenant_id, package_id, approved_submission_version,"
                      + " approval_decision_id, execution_plan_id, scope_type, scope_refs,"
                      + " assessor_user_id, ?, 1, 'NEW_EVIDENCE', 'self'"
                      + " FROM public.outcome_assessments WHERE id = ?",
                  selfId,
                  selfId,
                  childId));
      admin.queryForObject("SELECT set_config('app.tenant_id', '', false)", String.class);
      // Submission without the structured comparison is refused in the database.
      session.queryForObject(
          "SELECT public.link_document_evidence(?, ?, 'OUTCOME_ASSESSMENT', ?, ?)",
          UUID.class,
          seed.tenantId(),
          seed.documentId(),
          childId,
          seed.memberId());
      DataAccessException noComparison =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.submit_outcome_assessment(?, ?, 1, ?)",
                      seed.tenantId(),
                      childId,
                      seed.memberId()));
      assertTrue(
          noComparison.getMessage().contains("structured comparison"), noComparison.getMessage());
      // The parent record is untouched by all of the above.
      String parentStatus =
          admin.queryForObject(
              "SELECT status FROM public.outcome_assessments WHERE id = ?",
              String.class,
              seed.assessmentId());
      assertEquals("APPROVED", parentStatus);
    } finally {
      close(session);
    }
  }

  @Test
  void concurrentDecisionsRecordExactlyOneDecision() throws Exception {
    Seed seed = seed(true);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger failures = new AtomicInteger();
    try {
      Future<?> first =
          pool.submit(
              () -> {
                decideConcurrently(seed, seed.adminId(), start, successes, failures);
                return null;
              });
      Future<?> second =
          pool.submit(
              () -> {
                decideConcurrently(seed, seed.ownerId(), start, successes, failures);
                return null;
              });
      start.countDown();
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, successes.get(), "exactly one concurrent decision may succeed");
    assertEquals(1, failures.get(), "the duplicate decision must be refused");
    Integer decisions =
        admin.queryForObject(
            "SELECT count(*) FROM public.outcome_assessment_decisions WHERE assessment_id = ?",
            Integer.class,
            seed.assessmentId());
    assertEquals(1, decisions);
  }

  private void decideConcurrently(
      Seed seed,
      UUID decider,
      CountDownLatch start,
      AtomicInteger successes,
      AtomicInteger failures) {
    try {
      JdbcTemplate session = appSession();
      try {
        setContext(session, seed.tenantId(), decider);
        start.await(10, TimeUnit.SECONDS);
        session.queryForObject(
            "SELECT public.decide_outcome_assessment(?, ?, 1, 'APPROVED', 'reviewed', ?)",
            UUID.class,
            seed.tenantId(),
            seed.assessmentId(),
            decider);
        successes.incrementAndGet();
      } finally {
        close(session);
      }
    } catch (Exception e) {
      failures.incrementAndGet();
    }
  }
}
