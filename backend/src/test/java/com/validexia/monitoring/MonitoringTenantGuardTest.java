package com.validexia.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * Fail-closed tenant guards (V26, same contract as V6/V24/V25). Every monitoring function must
 * reject execution unless the session's {@code app.tenant_id} exactly matches the tenant argument,
 * and mutations additionally bind the actor to {@code app.user_id} with an active membership. Also
 * covers cross-tenant invisibility, the database-enforced one-active-record rule under concurrent
 * creates, and generation idempotency / active-monitoring gating / allowlist enforcement at the
 * database boundary.
 */
class MonitoringTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private record Seed(UUID tenantId, UUID adminId, UUID memberId, UUID vendorId) {}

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
    return new Seed(tenantId, adminId, memberId, vendorId);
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

  private static final String LIST_RECORDS =
      "SELECT * FROM public.list_monitoring_records(?, null, null, null, null, 10, 0)";
  private static final String GET_RECORD = "SELECT * FROM public.get_monitoring_record(?, ?)";
  private static final String CREATE_RECORD =
      "SELECT public.create_monitoring_record(?, 'VENDOR', ?, ?, 'MONTHLY', null, ?)";
  private static final String UPDATE_RECORD =
      "SELECT public.update_monitoring_record(?, ?, 1, ?, 'MONTHLY', null, null, ?)";
  private static final String PAUSE_RECORD =
      "SELECT public.pause_monitoring_record(?, ?, 1, 'reason', ?)";
  private static final String CLOSE_RECORD =
      "SELECT public.close_monitoring_record(?, ?, 1, 'reason', ?)";
  private static final String LIST_REVIEWS =
      "SELECT * FROM public.list_monitoring_reviews(?, ?, 10, 0)";
  private static final String CREATE_REVIEW =
      "SELECT public.create_monitoring_review(?, ?, 'NO_CHANGE', null, ?)";
  private static final String LIST_EVENTS =
      "SELECT * FROM public.list_risk_events(?, null, null, null, null, null, null, 10, 0)";
  private static final String GET_EVENT = "SELECT * FROM public.get_risk_event(?, ?)";
  private static final String LIST_FOR_MONITORING =
      "SELECT * FROM public.list_risk_events_for_monitoring(?, ?, 10, 0)";
  private static final String CREATE_MANUAL =
      "SELECT public.create_manual_risk_event(?, 'T', null, 'OTHER', null, 'VENDOR', ?,"
          + " null, null, null, null, ?)";
  private static final String UPDATE_EVENT =
      "SELECT public.update_risk_event(?, ?, 1, 'T', null, 'LOW', null, 'reason', ?)";
  private static final String ASSIGN_EVENT =
      "SELECT public.assign_risk_event(?, ?, 1, ?, 'reason', ?)";
  private static final String TRIAGE_EVENT = "SELECT public.triage_risk_event(?, ?, 1, ?)";
  private static final String SUBMIT_EVENT = "SELECT public.submit_risk_event(?, ?, 1, ?)";
  private static final String DECIDE_EVENT =
      "SELECT public.decide_risk_event(?, ?, 1, 'REOPEN', 'reason', ?)";
  private static final String LIST_DECISIONS =
      "SELECT * FROM public.list_risk_event_decisions(?, null, 10, 0)";
  private static final String RECORD_SYSTEM =
      "SELECT public.record_system_risk_event(?, 'ASSESSMENT_FINDING',"
          + " 'ASSESSMENT_FINDING_DECIDED', 'audit:probe', 'finding:x', 'T', null, 'VENDOR', ?,"
          + " null, null, ?)";

  private void probeAll(JdbcTemplate session, Seed seed) {
    UUID random = UUID.randomUUID();
    assertTenantRejected(session, LIST_RECORDS, seed.tenantId());
    assertTenantRejected(session, GET_RECORD, seed.tenantId(), random);
    assertTenantRejected(
        session, CREATE_RECORD, seed.tenantId(), seed.vendorId(), seed.memberId(), seed.adminId());
    assertTenantRejected(
        session, UPDATE_RECORD, seed.tenantId(), random, seed.memberId(), seed.adminId());
    assertTenantRejected(session, PAUSE_RECORD, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, CLOSE_RECORD, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, LIST_REVIEWS, seed.tenantId(), random);
    assertTenantRejected(session, CREATE_REVIEW, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, LIST_EVENTS, seed.tenantId());
    assertTenantRejected(session, GET_EVENT, seed.tenantId(), random);
    assertTenantRejected(session, LIST_FOR_MONITORING, seed.tenantId(), random);
    assertTenantRejected(session, CREATE_MANUAL, seed.tenantId(), seed.vendorId(), seed.adminId());
    assertTenantRejected(session, UPDATE_EVENT, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(
        session, ASSIGN_EVENT, seed.tenantId(), random, seed.memberId(), seed.adminId());
    assertTenantRejected(session, TRIAGE_EVENT, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, SUBMIT_EVENT, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, DECIDE_EVENT, seed.tenantId(), random, seed.adminId());
    assertTenantRejected(session, LIST_DECISIONS, seed.tenantId());
    assertTenantRejected(session, RECORD_SYSTEM, seed.tenantId(), seed.vendorId(), seed.adminId());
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
      setContext(session, seed.tenantId(), null);
      DataAccessException error =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      CREATE_RECORD,
                      seed.tenantId(),
                      seed.vendorId(),
                      seed.memberId(),
                      seed.adminId()));
      assertTrue(error.getMessage().contains("actor context mismatch"));

      setContext(session, seed.tenantId(), seed.memberId());
      DataAccessException mismatch =
          assertThrows(
              DataAccessException.class,
              () ->
                  probe(
                      session,
                      CREATE_RECORD,
                      seed.tenantId(),
                      seed.vendorId(),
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
    UUID recordId;
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.adminId());
      recordId =
          session.queryForObject(
              CREATE_RECORD,
              UUID.class,
              seed.tenantId(),
              seed.vendorId(),
              seed.memberId(),
              seed.adminId());
      assertNotNull(recordId);
      assertEquals(1, session.query(LIST_RECORDS, (rs, row) -> 1, seed.tenantId()).size());
    } finally {
      close(session);
    }

    JdbcTemplate foreign = appSession();
    try {
      setContext(foreign, other.tenantId(), other.adminId());
      assertEquals(0, foreign.query(GET_RECORD, (rs, row) -> 1, other.tenantId(), recordId).size());
      assertEquals(0, foreign.query(LIST_RECORDS, (rs, row) -> 1, other.tenantId()).size());
      assertEquals(0, foreign.query(LIST_EVENTS, (rs, row) -> 1, other.tenantId()).size());
      assertEquals(0, foreign.query(LIST_DECISIONS, (rs, row) -> 1, other.tenantId()).size());
    } finally {
      close(foreign);
    }
  }

  @Test
  void concurrentCreatesYieldExactlyOneActiveRecord() throws Exception {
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
            "SELECT count(*) FROM public.monitoring_records WHERE tenant_id = ?"
                + " AND status = 'ACTIVE'",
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
          CREATE_RECORD,
          UUID.class,
          seed.tenantId(),
          seed.vendorId(),
          seed.memberId(),
          seed.adminId());
      return "created";
    } catch (DataAccessException e) {
      return "rejected";
    } finally {
      close(session);
    }
  }

  @Test
  void generationIsGatedIdempotentAndAllowlisted() throws Exception {
    Seed seed = seed();
    JdbcTemplate session = appSession();
    try {
      setContext(session, seed.tenantId(), seed.adminId());
      // No active monitoring record: no event, null return.
      UUID none =
          session.queryForObject(
              RECORD_SYSTEM, UUID.class, seed.tenantId(), seed.vendorId(), seed.adminId());
      assertNull(none);
      assertEquals(0, session.query(LIST_EVENTS, (rs, row) -> 1, seed.tenantId()).size());

      session.queryForObject(
          CREATE_RECORD,
          UUID.class,
          seed.tenantId(),
          seed.vendorId(),
          seed.memberId(),
          seed.adminId());
      UUID created =
          session.queryForObject(
              RECORD_SYSTEM, UUID.class, seed.tenantId(), seed.vendorId(), seed.adminId());
      assertNotNull(created);
      // Same source key again: idempotent no-op.
      UUID duplicate =
          session.queryForObject(
              RECORD_SYSTEM, UUID.class, seed.tenantId(), seed.vendorId(), seed.adminId());
      assertNull(duplicate);
      assertEquals(1, session.query(LIST_EVENTS, (rs, row) -> 1, seed.tenantId()).size());

      // Unsupported mappings are rejected at the database boundary: a vendor
      // lifecycle event and a remediation-overdue event have no mapping.
      for (String[] mapping :
          List.of(
              new String[] {"VENDOR_STATUS_CHANGE", "VENDOR_TERMINATED"},
              new String[] {"REMEDIATION_OVERDUE", "REMEDIATION_PLAN_OVERDUE"},
              new String[] {"ACCESS_GRANT_CHANGE", "ACCESS_GRANT_CONFIRMED"})) {
        DataAccessException error =
            assertThrows(
                DataAccessException.class,
                () ->
                    session.queryForObject(
                        "SELECT public.record_system_risk_event(?, ?, ?, 'audit:x', 'ref', 'T',"
                            + " null, 'VENDOR', ?, null, null, ?)",
                        UUID.class,
                        seed.tenantId(),
                        mapping[0],
                        mapping[1],
                        seed.vendorId(),
                        seed.adminId()));
        assertTrue(
            error.getMessage().contains("unsupported risk event mapping"),
            mapping[0] + ": " + error.getMessage());
      }
    } finally {
      close(session);
    }
  }
}
