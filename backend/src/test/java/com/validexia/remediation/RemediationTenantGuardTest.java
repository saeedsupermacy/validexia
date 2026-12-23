package com.validexia.remediation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.util.List;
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
 * Fail-closed tenant guards (V25, same contract as V6/V24). Every remediation function must reject
 * execution unless the session's {@code app.tenant_id} exactly matches the tenant argument, and
 * mutations additionally bind the actor to {@code app.user_id} with an active membership. Also
 * covers cross-tenant invisibility under a valid context and the database-enforced one-active-plan
 * rule under concurrent creates.
 */
class RemediationTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private record Seed(UUID tenantId, UUID adminId, UUID memberId, UUID findingId) {}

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
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'V', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, status, created_by_user_id)"
            + " VALUES (?, ?, ?, 'Approved', ?)",
        assessmentId,
        tenantId,
        vendorId,
        adminId);
    UUID findingId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessment_findings (id, tenant_id, assessment_id, finding_type,"
            + " severity, title, explanation, status)"
            + " VALUES (?, ?, ?, 'Missing', 'High', 'F', 'x', 'Approved')",
        findingId,
        tenantId,
        assessmentId);
    return new Seed(tenantId, adminId, memberId, findingId);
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

  private static final String LIST_PLANS =
      "SELECT * FROM public.list_remediation_plans(?, null, null, null, null, null)";
  private static final String GET_PLAN = "SELECT * FROM public.get_remediation_plan(?, ?)";
  private static final String ELIGIBLE =
      "SELECT * FROM public.list_eligible_remediation_findings(?)";
  private static final String CREATE_PLAN =
      "SELECT public.create_remediation_plan(?, ?, 'Fix', null, ?, null, ?)";
  private static final String UPDATE_PLAN =
      "SELECT public.update_remediation_plan(?, ?, 1, 'Fix', null, ?, null, 'OPEN', null, ?)";
  private static final String LIST_ACTIONS = "SELECT * FROM public.list_remediation_actions(?, ?)";
  private static final String CREATE_ACTION =
      "SELECT public.create_remediation_action(?, ?, 'Work', null, null, null, ?)";
  private static final String UPDATE_ACTION =
      "SELECT public.update_remediation_action(?, ?, ?, 1, 'Work', null, null, null,"
          + " 'IN_PROGRESS', null, ?)";
  private static final String SUBMIT = "SELECT public.submit_remediation_plan(?, ?, 1, ?)";
  private static final String DECIDE =
      "SELECT public.decide_remediation_plan(?, ?, 1, 'REOPEN', 'reason', ?)";
  private static final String LIST_DECISIONS =
      "SELECT * FROM public.list_remediation_decisions(?, null, 10, 0)";

  private void probeAll(JdbcTemplate session, Seed seed) {
    UUID random = UUID.randomUUID();
    assertTenantRejected(session, LIST_PLANS, seed.tenantId());
    assertTenantRejected(session, GET_PLAN, seed.tenantId(), random);
    assertTenantRejected(session, ELIGIBLE, seed.tenantId());
    assertTenantRejected(
        session, CREATE_PLAN, seed.tenantId(), seed.findingId(), seed.memberId(), seed.adminId());
    assertTenantRejected(
        session, UPDATE_PLAN, seed.tenantId(), random, seed.memberId(), seed.adminId());
    assertTenantRejected(session, LIST_ACTIONS, seed.tenantId(), random);
    assertTenantRejected(session, CREATE_ACTION, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, UPDATE_ACTION, seed.tenantId(), random, random, seed.adminId());
    assertTenantRejected(session, SUBMIT, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, DECIDE, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, LIST_DECISIONS, seed.tenantId());
  }

  @Test
  void missingAndForeignContextsAreAllRejected() throws Exception {
    Seed seed = seed();
    Seed other = seed();

    JdbcTemplate noContext = appSession();
    try {
      probeAll(noContext, seed);
    } finally {
      close(noContext);
    }

    JdbcTemplate foreign = appSession();
    try {
      setContext(foreign, other.tenantId(), other.adminId());
      probeAll(foreign, seed);
    } finally {
      close(foreign);
    }
  }

  @Test
  void actorMustMatchSessionAndBeAnActiveMember() throws Exception {
    Seed seed = seed();
    JdbcTemplate session = appSession();
    try {
      // Tenant context valid, but no actor context: mutations fail closed.
      setContext(session, seed.tenantId(), null);
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      CREATE_PLAN,
                      seed.tenantId(),
                      seed.findingId(),
                      seed.memberId(),
                      seed.adminId()));
      assertTrue(error.getMessage().contains("actor context mismatch"));

      // Actor argument different from app.user_id is rejected even for a real member.
      setContext(session, seed.tenantId(), seed.memberId());
      DataAccessException mismatch =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      CREATE_PLAN,
                      seed.tenantId(),
                      seed.findingId(),
                      seed.memberId(),
                      seed.adminId()));
      assertTrue(mismatch.getMessage().contains("actor context mismatch"));
    } finally {
      close(session);
    }
  }

  @Test
  void validContextRunsTheLifecycleAndForeignTenantSeesNothing() throws Exception {
    Seed seed = seed();
    Seed other = seed();
    UUID planId;
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.adminId());
      planId =
          session.queryForObject(
              CREATE_PLAN,
              UUID.class,
              seed.tenantId(),
              seed.findingId(),
              seed.memberId(),
              seed.adminId());
      assertNotNull(planId);
      assertEquals(1, session.query(LIST_PLANS, (rs, row) -> 1, seed.tenantId()).size());
      assertEquals(1, session.query(ELIGIBLE, (rs, row) -> 1, seed.tenantId()).size());
    } finally {
      close(session);
    }

    JdbcTemplate foreign = appSession();
    try {
      setContext(foreign, other.tenantId(), other.adminId());
      assertEquals(0, foreign.query(GET_PLAN, (rs, row) -> 1, other.tenantId(), planId).size());
      assertEquals(0, foreign.query(LIST_PLANS, (rs, row) -> 1, other.tenantId()).size());
      assertEquals(0, foreign.query(LIST_DECISIONS, (rs, row) -> 1, other.tenantId()).size());
    } finally {
      close(foreign);
    }
  }

  @Test
  void concurrentCreatesYieldExactlyOneActivePlan() throws Exception {
    Seed seed = seed();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<String>> futures =
          List.of(
              pool.submit(() -> createConcurrently(seed, start)),
              pool.submit(() -> createConcurrently(seed, start)));
      start.countDown();
      List<String> outcomes =
          List.of(
              futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
      assertEquals(1, outcomes.stream().filter("created"::equals).count(), outcomes.toString());
      assertEquals(1, outcomes.stream().filter("rejected"::equals).count(), outcomes.toString());
    } finally {
      pool.shutdownNow();
    }
    Integer active =
        admin.queryForObject(
            "SELECT count(*) FROM public.remediation_plans WHERE tenant_id = ?"
                + " AND status NOT IN ('CLOSED', 'RISK_ACCEPTED')",
            Integer.class,
            seed.tenantId());
    assertEquals(1, active);
  }

  private String createConcurrently(Seed seed, CountDownLatch start) throws Exception {
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.adminId());
      start.await(10, TimeUnit.SECONDS);
      session.queryForObject(
          CREATE_PLAN,
          UUID.class,
          seed.tenantId(),
          seed.findingId(),
          seed.memberId(),
          seed.adminId());
      return "created";
    } catch (DataAccessException e) {
      return "rejected";
    } finally {
      close(session);
    }
  }
}
