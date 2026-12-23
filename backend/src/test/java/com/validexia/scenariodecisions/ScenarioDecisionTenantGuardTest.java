package com.validexia.scenariodecisions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Fail-closed tenant guards (V28, same contract as V6/V24/V25). Every package function must reject
 * execution unless the session's {@code app.tenant_id} exactly matches the tenant argument, and
 * mutations additionally bind the actor to {@code app.user_id} with an active membership. Also
 * covers cross-tenant invisibility under a valid context and the database-enforced snapshot
 * immutability / append-only history triggers.
 */
class ScenarioDecisionTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private static final String SNAPSHOT =
      "{\"schemaVersion\":1,\"kind\":\"SCENARIO_COMPARISON_SNAPSHOT\",\"historical\":true,"
          + "\"scenarios\":[{},{}]}";

  private record Seed(UUID tenantId, UUID adminId, UUID memberId, UUID packageId) {}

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

  private Seed seed() {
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
            + " comparison_snapshot, comparison_generated_at, created_by_user_id, owner_user_id)"
            + " VALUES (?, ?, 'Guard package', CAST(? AS jsonb), now(), ?, ?)",
        packageId,
        tenantId,
        SNAPSHOT,
        memberId,
        memberId);
    return new Seed(tenantId, adminId, memberId, packageId);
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

  @Test
  void everyFunctionRejectsWithoutTenantContext() throws Exception {
    Seed seed = seed();
    JdbcTemplate session = appSession();
    try {
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_decision_packages(?, null, null, null, null, 50, 0)",
          seed.tenantId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.get_scenario_decision_package(?, ?)",
          seed.tenantId(),
          seed.packageId());
      assertTenantRejected(
          session,
          "SELECT public.create_scenario_decision_package(?, 'T', null, CAST(? AS jsonb), now(),"
              + " ?, null, ?)",
          seed.tenantId(),
          SNAPSHOT,
          seed.memberId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.update_scenario_decision_package_draft(?, ?, 1, 'T', null, ?, null,"
              + " null, null, null, false, null, null, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.memberId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.submit_scenario_decision_package(?, ?, 1, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.withdraw_scenario_decision_package(?, ?, 1, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.revise_scenario_decision_package(?, ?, 1, ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.memberId());
      assertTenantRejected(
          session,
          "SELECT public.decide_scenario_decision_package(?, ?, 1, 'APPROVE_PREPARATION', 'ok',"
              + " ?)",
          seed.tenantId(),
          seed.packageId(),
          seed.adminId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_decision_package_decisions(?, ?, 100, 0)",
          seed.tenantId(),
          seed.packageId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_decision_package_versions(?, ?)",
          seed.tenantId(),
          seed.packageId());
      assertTenantRejected(
          session,
          "SELECT * FROM public.list_scenario_decision_package_evidence(?, ?)",
          seed.tenantId(),
          seed.packageId());
    } finally {
      close(session);
    }
  }

  @Test
  void mutationsRejectActorMismatchAndNonMembers() throws Exception {
    Seed seed = seed();
    JdbcTemplate session = appSession();
    try {
      // Tenant context matches, but app.user_id is a different user than the actor argument.
      setContext(session, seed.tenantId(), seed.adminId());
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.submit_scenario_decision_package(?, ?, 1, ?)",
                      seed.tenantId(),
                      seed.packageId(),
                      seed.memberId()));
      assertTrue(
          error.getMessage() != null && error.getMessage().contains("actor context mismatch"),
          error.getMessage());

      // Actor matches app.user_id but is not a member of the tenant.
      UUID outsider = UUID.randomUUID();
      admin.update(
          "INSERT INTO public.users (id, external_subject) VALUES (?, ?)",
          outsider,
          "sub-" + outsider);
      setContext(session, seed.tenantId(), outsider);
      error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      "SELECT public.withdraw_scenario_decision_package(?, ?, 1, ?)",
                      seed.tenantId(),
                      seed.packageId(),
                      outsider));
      assertTrue(
          error.getMessage() != null && error.getMessage().contains("not an active member"),
          error.getMessage());
    } finally {
      close(session);
    }
  }

  @Test
  void crossTenantPackageIsInvisibleUnderValidContext() throws Exception {
    Seed seed = seed();
    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    UUID otherAdmin = seedUser(otherTenant, "admin");
    JdbcTemplate session = appSession();
    try {
      setContext(session, otherTenant, otherAdmin);
      Integer visible =
          session.queryForObject(
              "SELECT count(*) FROM public.get_scenario_decision_package(?, ?)",
              Integer.class,
              otherTenant,
              seed.packageId());
      assertEquals(0, visible);
      Integer listed =
          session.queryForObject(
              "SELECT count(*) FROM public.list_scenario_decision_packages(?, null, null, null,"
                  + " null, 50, 0)",
              Integer.class,
              otherTenant);
      assertEquals(0, listed);
    } finally {
      close(session);
    }
  }

  @Test
  void snapshotAndHistoryAreImmutableInTheDatabase() {
    Seed seed = seed();
    // Even a direct table update (admin connection) cannot rewrite the snapshot.
    DataAccessException error =
        assertThrows(
            DataAccessException.class,
            () ->
                admin.update(
                    "UPDATE public.scenario_decision_packages"
                        + " SET comparison_snapshot = CAST(? AS jsonb) WHERE id = ?",
                    SNAPSHOT.replace("\"historical\":true", "\"historical\":false"),
                    seed.packageId()));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("immutable"), error.getMessage());

    // Invalid lifecycle jumps are rejected by the trigger.
    error =
        assertThrows(
            DataAccessException.class,
            () ->
                admin.update(
                    "UPDATE public.scenario_decision_packages SET status = 'APPROVED'"
                        + " WHERE id = ?",
                    seed.packageId()));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("invalid"), error.getMessage());

    // Submission versions and decisions are append-only.
    UUID versionId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_decision_package_versions (id, tenant_id, package_id,"
            + " submission_version, title, owner_user_id, proposed_disposition, summary,"
            + " observations, limitations_acknowledged, next_steps, rationale,"
            + " submitted_by_user_id)"
            + " VALUES (?, ?, ?, 1, 'T', ?, 'MONITOR', 's', 'o', true, 'n', 'r', ?)",
        versionId,
        seed.tenantId(),
        seed.packageId(),
        seed.memberId(),
        seed.memberId());
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.scenario_decision_package_versions SET summary = 'x'"
                    + " WHERE id = ?",
                versionId));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "DELETE FROM public.scenario_decision_package_versions WHERE id = ?", versionId));

    UUID decisionId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.scenario_decision_package_decisions (id, tenant_id, package_id,"
            + " decision_type, reason, decided_by_user_id, submission_version)"
            + " VALUES (?, ?, ?, 'APPROVE_PREPARATION', 'ok', ?, 1)",
        decisionId,
        seed.tenantId(),
        seed.packageId(),
        seed.adminId());
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "UPDATE public.scenario_decision_package_decisions SET reason = 'x'"
                    + " WHERE id = ?",
                decisionId));
    assertThrows(
        DataAccessException.class,
        () ->
            admin.update(
                "DELETE FROM public.scenario_decision_package_decisions WHERE id = ?", decisionId));
  }
}
