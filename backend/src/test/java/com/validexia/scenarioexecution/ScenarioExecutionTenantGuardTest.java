package com.validexia.scenarioexecution;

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
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Fail-closed tenant guards (V29, same contract as V25/V26/V28). Every execution function must
 * reject execution unless the session's {@code app.tenant_id} exactly matches the tenant argument,
 * and mutations additionally bind the actor to {@code app.user_id} with an active membership. Also
 * covers cross-tenant invisibility, the append-only history trigger, parameter immutability after
 * authorization, and the claim lock serializing concurrent executions so the second caller observes
 * the committed SUCCEEDED outcome instead of executing twice.
 */
class ScenarioExecutionTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private static final String SNAPSHOT =
      "{\"schemaVersion\":1,\"kind\":\"SCENARIO_COMPARISON_SNAPSHOT\",\"historical\":true,"
          + "\"scenarios\":[{},{}]}";

  private record Seed(
      UUID tenantId,
      UUID adminId,
      UUID memberId,
      UUID packageId,
      UUID planId,
      UUID instructionId) {}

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

  /**
   * Approved package + execution plan + one authorized instruction, built through the functions.
   */
  private Seed seed() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T', ?)",
        tenantId,
        "t-" + tenantId);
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
    admin.update(
        "INSERT INTO public.scenario_decision_package_decisions (tenant_id, package_id,"
            + " decision_type, reason, decided_by_user_id, submission_version)"
            + " VALUES (?, ?, 'APPROVE_PREPARATION', 'reviewed', ?, 1)",
        tenantId,
        packageId,
        adminId);

    JdbcTemplate session = appSession();
    try {
      setContext(session, tenantId, memberId);
      UUID planId =
          session.queryForObject(
              "SELECT public.create_scenario_execution_plan(?, ?, ?)",
              UUID.class,
              tenantId,
              packageId,
              memberId);
      UUID instructionId =
          session.queryForObject(
              "SELECT public.add_scenario_execution_instruction(?, ?,"
                  + " 'MONITORING_FOLLOW_UP_REVIEW', 'MONITORING_RECORD', ?,"
                  + " CAST(? AS jsonb), ?, ?)",
              UUID.class,
              tenantId,
              planId,
              UUID.randomUUID(),
              "{\"outcome\":\"NO_CHANGE\"}",
              "guard-key-" + UUID.randomUUID(),
              memberId);
      setContext(session, tenantId, adminId);
      session.queryForObject(
          "SELECT public.authorize_scenario_execution_instruction(?, ?, ?)",
          Boolean.class,
          tenantId,
          instructionId,
          adminId);
      return new Seed(tenantId, adminId, memberId, packageId, planId, instructionId);
    } finally {
      close(session);
    }
  }

  @Test
  void everyFunctionRejectsWithoutTenantContext() throws Exception {
    Seed seed = seed();
    JdbcTemplate session = appSession();
    try {
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_execution_plans(?, null, null, 50, 0)",
          seed.tenantId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.get_scenario_execution_plan(?, ?)",
          seed.tenantId(),
          seed.planId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_execution_instructions(?, ?)",
          seed.tenantId(),
          seed.planId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.get_scenario_execution_instruction(?, ?)",
          seed.tenantId(),
          seed.instructionId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_execution_history(?, ?, 200, 0)",
          seed.tenantId(),
          seed.planId());
      assertTenantRejected(
          session,
          "SELECT public.create_scenario_execution_plan(?, ?, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.add_scenario_execution_instruction(?, ?,"
              + " 'MONITORING_FOLLOW_UP_REVIEW', 'MONITORING_RECORD', ?, '{}'::jsonb, 'k', ?)",
          seed.tenantId(),
          seed.planId(),
          UUID.randomUUID(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.update_scenario_execution_instruction_draft(?, ?, '{}'::jsonb, ?)",
          seed.tenantId(),
          seed.instructionId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.authorize_scenario_execution_instruction(?, ?, ?)",
          seed.tenantId(),
          seed.instructionId(),
          seed.adminId());
      assertTenantRejected(
          session,
          "SELECT public.cancel_scenario_execution_instruction(?, ?, 'x', ?)",
          seed.tenantId(),
          seed.instructionId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.cancel_scenario_execution_plan(?, ?, 'x', ?)",
          seed.tenantId(),
          seed.planId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.claim_scenario_execution_instruction(?, ?, ?)",
          seed.tenantId(),
          seed.instructionId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.complete_scenario_execution_instruction(?, ?, 'FAILED', 'X', 'x',"
              + " null, null, null, ?)",
          seed.tenantId(),
          seed.instructionId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.set_scenario_execution_plan_status(?, ?, 'READY', ?)",
          seed.tenantId(),
          seed.planId(),
          seed.memberId());
    } finally {
      close(session);
    }
  }

  @Test
  void crossTenantContextSeesNothingAndCannotMutate() throws Exception {
    Seed seed = seed();
    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    UUID otherMember = seedUser(otherTenant, "member");
    JdbcTemplate session = appSession();
    try {
      setContext(session, otherTenant, otherMember);
      Integer visible =
          session.queryForObject(
              "SELECT count(*) FROM public.get_scenario_execution_plan(?, ?)",
              Integer.class,
              otherTenant,
              seed.planId());
      assertEquals(0, visible);
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT * FROM public.claim_scenario_execution_instruction(?, ?, ?)",
                      otherTenant,
                      seed.instructionId(),
                      otherMember));
      assertTrue(
          error.getMessage() != null && error.getMessage().contains("not found in tenant"),
          "expected cross-tenant invisibility but got: " + error.getMessage());
    } finally {
      close(session);
    }
  }

  @Test
  void historyIsAppendOnlyAndAuthorizedParametersAreImmutable() throws Exception {
    Seed seed = seed();
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.scenario_execution_history SET event_type = 'PLAN_CREATED'"
                    + " WHERE tenant_id = ?",
                seed.tenantId()));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "DELETE FROM public.scenario_execution_history WHERE tenant_id = ?",
                seed.tenantId()));
    // The instruction is AUTHORIZED: rewriting its parameters must fail in the database.
    DataAccessException error =
        assertThrows(
            DataAccessException.class,
            () ->
                admin.update(
                    "UPDATE public.scenario_execution_instructions"
                        + " SET parameters = '{\"outcome\":\"ISSUE_IDENTIFIED\"}'::jsonb"
                        + " WHERE id = ?",
                    seed.instructionId()));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("immutable"),
        "expected parameter immutability but got: " + error.getMessage());
  }

  @Test
  void concurrentClaimSerializesAndSecondCallerSeesCommittedSuccess() throws Exception {
    Seed seed = seed();
    JdbcTemplate first = appSession();
    JdbcTemplate second = appSession();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      first.execute("BEGIN");
      setContext(first, seed.tenantId(), seed.memberId());
      String firstPrevious =
          first.queryForObject(
              "SELECT previous_status FROM public.claim_scenario_execution_instruction(?, ?, ?)",
              String.class,
              seed.tenantId(),
              seed.instructionId(),
              seed.memberId());
      assertEquals("AUTHORIZED", firstPrevious);

      CountDownLatch started = new CountDownLatch(1);
      Future<String> secondClaim =
          pool.submit(
              () -> {
                second.execute("BEGIN");
                setContext(second, seed.tenantId(), seed.adminId());
                started.countDown();
                String previous =
                    second.queryForObject(
                        "SELECT previous_status FROM"
                            + " public.claim_scenario_execution_instruction(?, ?, ?)",
                        String.class,
                        seed.tenantId(),
                        seed.instructionId(),
                        seed.adminId());
                second.execute("COMMIT");
                return previous;
              });
      assertTrue(started.await(10, TimeUnit.SECONDS));
      // The second claim must block on the first transaction's row lock.
      Thread.sleep(500);
      assertTrue(!secondClaim.isDone(), "second claim should wait for the first execution");

      UUID resultId = UUID.randomUUID();
      first.queryForObject(
          "SELECT public.complete_scenario_execution_instruction(?, ?, 'SUCCEEDED', null, null,"
              + " 'MONITORING_REVIEW', ?, '{}'::jsonb, ?)",
          Boolean.class,
          seed.tenantId(),
          seed.instructionId(),
          resultId,
          seed.memberId());
      first.execute("COMMIT");

      // After commit the second caller observes SUCCEEDED: idempotent replay, no re-execution.
      assertEquals("SUCCEEDED", secondClaim.get(30, TimeUnit.SECONDS));
      Integer attempts =
          admin.queryForObject(
              "SELECT attempt_count FROM public.scenario_execution_instructions WHERE id = ?",
              Integer.class,
              seed.instructionId());
      assertEquals(1, attempts);
    } finally {
      pool.shutdownNow();
      close(first);
      close(second);
    }
  }
}
