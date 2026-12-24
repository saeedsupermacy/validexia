package com.validexia.platform.tenancy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * M3.11 PostgreSQL tenant authorization assurance: catalog-wide proof that database roles, RLS,
 * function permissions and tenant context prevent unauthorized access even if the application
 * misbehaves. Assertions run against the real PostgreSQL catalog and, for behavioural probes, as
 * the actual {@code validexia_app} role (and a freshly created untrusted role) — never as the
 * schema owner. Per-module guard tests cover individual functions; this suite pins the whole
 * surface so a future migration cannot silently widen it. Full matrices:
 * docs/security/m3.11-tenant-authorization-assurance.md.
 */
class TenantAuthorizationAssuranceTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  /** Tables with no tenant column by design; the app role must hold zero privileges on them. */
  private static final Set<String> NON_TENANT_TABLES =
      Set.of(
          "tenants",
          "users",
          "memberships",
          "revoked_sessions",
          "webhook_events",
          "audit_chain_heads");

  /**
   * Definer functions that legitimately run before/outside a tenant context: identity directory
   * (subject-keyed, trusted subject comes from the verified token), session/webhook bookkeeping,
   * the hard-coded retention purge, the pure audit hash helpers, and the M3.18 package, M3.19
   * execution, and M3.21 outcome-assessment immutability/append-only trigger guards (they only
   * compare OLD/NEW or raise, access no tables, and are not executable by the app role). Anything
   * else must reference {@code app.tenant_id} (fail-closed guard). Adding a name here requires a
   * security review.
   */
  private static final Set<String> CONTEXT_FREE_FUNCTIONS =
      Set.of(
          "apply_user_lifecycle",
          "apply_user_lifecycle_snapshot",
          "audit_encode_text",
          "audit_event_hash",
          "audit_events_chain_trigger",
          "check_session_revoked",
          "claim_resync",
          "find_user_by_subject",
          "list_memberships",
          "mark_webhook_event",
          "merge_users",
          "provision_user",
          "purge_expired_security_rows",
          "record_session_revocation",
          "record_webhook_event",
          "scenario_decision_history_append_only_guard",
          "scenario_decision_packages_immutable_guard",
          "scenario_execution_history_append_only_guard",
          "scenario_execution_instructions_guard",
          "scenario_execution_plans_guard",
          "outcome_assessment_history_append_only_guard",
          "outcome_assessments_guard",
          "sync_user_profile");

  private JdbcTemplate appSession() throws Exception {
    Connection connection = TestDatabase.appDataSource().getConnection();
    return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
  }

  private void close(JdbcTemplate session) {
    ((SingleConnectionDataSource) session.getDataSource()).destroy();
  }

  private void setContext(JdbcTemplate session, String tenantId) {
    session.queryForObject("SELECT set_config('app.tenant_id', ?, false)", String.class, tenantId);
  }

  private UUID seedTenant(String slug) {
    UUID tenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T', ?)", tenant, slug + tenant);
    return tenant;
  }

  @Test
  void roleSurfaceIsExactlyOneLoginRoleAndLockedDownOwners() {
    List<String> loginRoles =
        admin.queryForList(
            "SELECT rolname FROM pg_roles WHERE rolname LIKE 'validexia%' AND rolcanlogin",
            String.class);
    assertEquals(List.of("validexia_app"), loginRoles);
    Integer weakOwners =
        admin.queryForObject(
            "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'validexia%'"
                + " AND (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication)",
            Integer.class);
    assertEquals(0, weakOwners, "no validexia role may hold super/bypass/create/replication");
    Integer memberships =
        admin.queryForObject(
            "SELECT count(*) FROM pg_auth_members m"
                + " JOIN pg_roles r ON r.oid = m.member JOIN pg_roles g ON g.oid = m.roleid"
                + " WHERE r.rolname LIKE 'validexia%' OR g.rolname LIKE 'validexia%'",
            Integer.class);
    assertEquals(0, memberships, "app must not inherit any owner role (SET ROLE must stay denied)");
  }

  @Test
  void applicationRoleDirectTablePrivilegesAreExactlyAuditSelectInsert() {
    // rls_probe is a scratch table owned by RlsIsolationTest, not a product table.
    List<String> privs =
        admin.queryForList(
            "SELECT table_name || ':' || privilege_type FROM information_schema.table_privileges"
                + " WHERE grantee = 'validexia_app' AND table_schema = 'public'"
                + " AND table_name <> 'rls_probe' ORDER BY 1",
            String.class);
    assertEquals(List.of("audit_events:INSERT", "audit_events:SELECT"), privs);
    Integer publicPrivs =
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.table_privileges"
                + " WHERE grantee = 'PUBLIC' AND table_schema = 'public'",
            Integer.class);
    assertEquals(0, publicPrivs, "PUBLIC must hold no table privileges");
    Boolean schemaCreate =
        admin.queryForObject(
            "SELECT has_schema_privilege('validexia_app', 'public', 'CREATE')"
                + " OR has_schema_privilege('public', 'public', 'CREATE')",
            Boolean.class);
    assertEquals(Boolean.FALSE, schemaCreate, "nobody untrusted may create objects in public");
  }

  @Test
  void everyTenantTableForcesRlsWithTenantContextPolicy() {
    List<String> unforced =
        admin.queryForList(
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relname NOT IN ('rls_probe', 'flyway_schema_history')"
                + " AND NOT (c.relrowsecurity AND c.relforcerowsecurity) ORDER BY 1",
            String.class);
    assertEquals(
        new TreeSet<>(NON_TENANT_TABLES),
        new TreeSet<>(unforced),
        "only the documented non-tenant tables may lack FORCE RLS");
    for (String table : NON_TENANT_TABLES) {
      Boolean any =
          admin.queryForObject(
              "SELECT has_table_privilege('validexia_app', 'public.' || ?,"
                  + " 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')",
              Boolean.class,
              table);
      assertEquals(Boolean.FALSE, any, "app must hold zero privileges on " + table);
    }
    // Every policy on a tenant table must key on app.tenant_id (audit_owner_all is the owner-only
    // ALL policy; the owner role is NOLOGIN and unreachable except through definer functions).
    Integer unkeyed =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE schemaname = 'public'"
                + " AND tablename <> 'rls_probe' AND policyname <> 'audit_owner_all'"
                + " AND coalesce(qual, '') || coalesce(with_check, '') NOT LIKE '%app.tenant_id%'",
            Integer.class);
    assertEquals(0, unkeyed, "every app-facing policy must be tenant-context keyed");
  }

  @Test
  void definerFunctionSurfaceIsPinnedGuardedAndNotPublic() {
    Integer unpinned =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE n.nspname = 'public'"
                + " AND NOT EXISTS (SELECT 1 FROM unnest(coalesce(p.proconfig, ARRAY[]::text[])) c"
                + "   WHERE c = 'search_path=pg_catalog, pg_temp')",
            Integer.class);
    assertEquals(0, unpinned, "every public function must pin search_path");
    List<String> invokers =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE n.nspname = 'public' AND NOT p.prosecdef ORDER BY 1",
            String.class);
    assertEquals(
        List.of("audit_encode_text", "audit_event_hash"),
        invokers,
        "only the pure audit hash helpers may be SECURITY INVOKER");
    Integer publicExecute =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE n.nspname = 'public' AND has_function_privilege('public', p.oid, 'EXECUTE')",
            Integer.class);
    assertEquals(0, publicExecute, "PUBLIC must not execute any product function");
    List<String> notAppExecutable =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE n.nspname = 'public'"
                + " AND NOT has_function_privilege('validexia_app', p.oid, 'EXECUTE') ORDER BY 1",
            String.class);
    assertEquals(
        List.of(
            "audit_encode_text",
            "audit_event_hash",
            "audit_events_chain_trigger",
            "outcome_assessment_history_append_only_guard",
            "outcome_assessment_lineage_guard",
            "outcome_assessments_guard",
            "scenario_decision_history_append_only_guard",
            "scenario_decision_packages_immutable_guard",
            "scenario_execution_history_append_only_guard",
            "scenario_execution_instructions_guard",
            "scenario_execution_plans_guard"),
        notAppExecutable,
        "hash helpers and trigger guards must stay non-executable by the app role");
    List<String> contextFree =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE n.nspname = 'public' AND p.prosrc NOT LIKE '%app.tenant_id%' ORDER BY 1",
            String.class);
    assertEquals(
        new TreeSet<>(CONTEXT_FREE_FUNCTIONS),
        new TreeSet<>(contextFree),
        "only the reviewed pre-tenant functions may omit the tenant guard");
  }

  @Test
  void crossTenantAccessIsDeniedAcrossReadWriteAuditAndVerify() throws Exception {
    UUID tenantA = seedTenant("m311-a-");
    UUID tenantB = seedTenant("m311-b-");
    JdbcTemplate session = appSession();
    try {
      setContext(session, tenantA.toString());
      UUID vendorA =
          session.queryForObject(
              "SELECT public.create_vendor(?, 'AcmeA', 'Acme A Ltd', null, 'GB', 'VND-A',"
                  + " 'Cloud', null, null, null, 'Tier 1', null, null, null, true)",
              UUID.class,
              tenantA);
      // Own-tenant read works; foreign tenant sees exactly zero rows (not an error, not the row).
      assertEquals(
          1,
          session
              .query("SELECT * FROM public.get_vendor(?, ?)", (rs, row) -> 1, tenantA, vendorA)
              .size());
      setContext(session, tenantB.toString());
      assertEquals(
          0,
          session
              .query("SELECT * FROM public.get_vendor(?, ?)", (rs, row) -> 1, tenantB, vendorA)
              .size(),
          "tenant B must see zero rows for tenant A's vendor");
      assertEquals(
          0, session.query("SELECT * FROM public.list_vendors(?)", (rs, row) -> 1, tenantB).size());
      // Tenant argument/context mismatch, missing and malformed contexts all fail closed.
      assertGuardRejected(session, "SELECT * FROM public.list_vendors(?)", tenantA);
      setContext(session, "");
      assertGuardRejected(session, "SELECT * FROM public.list_vendors(?)", tenantA);
      setContext(session, "not-a-uuid");
      assertGuardRejected(session, "SELECT * FROM public.list_vendors(?)", tenantA);
      // Audit: foreign rows invisible, foreign insert rejected by RLS, verify is not an oracle.
      setContext(session, tenantB.toString());
      assertEquals(
          0,
          session.queryForObject(
              "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?",
              Integer.class,
              tenantA.toString()));
      assertThrows(
          DataAccessException.class,
          () ->
              session.update(
                  "INSERT INTO public.audit_events"
                      + " (tenant_key, actor_type, actor_id, action, entity_type, entity_id)"
                      + " VALUES (?, 'USER', 'x', 'FORGE', 'vendor', ?)",
                  tenantA.toString(),
                  vendorA.toString()),
          "forging a foreign tenant's audit event must be rejected");
      assertGuardRejected(
          session, "SELECT * FROM public.audit_verify_chain(?)", tenantA.toString());
      // Own chain verifies; SYSTEM verifies only with the pre-tenant empty context.
      Boolean ownOk =
          session.queryForObject(
              "SELECT ok FROM public.audit_verify_chain(?)", Boolean.class, tenantB.toString());
      assertTrue(ownOk);
      setContext(session, "");
      Boolean systemOk =
          session.queryForObject(
              "SELECT ok FROM public.audit_verify_chain('SYSTEM')", Boolean.class);
      assertTrue(systemOk);
      // Composite FK: even the admin cannot pair tenant B with tenant A's vendor.
      assertThrows(
          DataAccessException.class,
          () ->
              admin.update(
                  "INSERT INTO public.vendor_dependent_systems (tenant_id, vendor_id, name)"
                      + " VALUES (?, ?, 'cross-tenant')",
                  tenantB,
                  vendorA),
          "composite FK must reject a cross-tenant vendor reference");
    } finally {
      close(session);
    }
  }

  @Test
  void directTableAccessAndRoleEscalationAreDeniedForAppRole() throws Exception {
    JdbcTemplate session = appSession();
    try {
      for (String table :
          List.of(
              "vendors",
              "documents",
              "assessments",
              "access_grants",
              "internal_systems",
              "third_party_arrangements",
              "fourth_parties",
              "agent_runs",
              "users",
              "memberships",
              "audit_chain_heads")) {
        DataAccessException error =
            assertThrows(
                DataAccessException.class,
                () -> session.queryForObject("SELECT count(*) FROM public." + table, Integer.class),
                "direct SELECT on " + table + " must be denied");
        assertTrue(
            chainContains(error, "permission denied"),
            "expected permission denied in cause chain: " + error);
      }
      assertThrows(
          DataAccessException.class,
          () -> session.update("UPDATE public.audit_events SET action = 'x'"));
      assertThrows(
          DataAccessException.class, () -> session.update("DELETE FROM public.audit_events"));
      assertThrows(
          DataAccessException.class,
          () -> session.execute("SET ROLE validexia_vendors_owner"),
          "app must not be able to SET ROLE to an owner");
      assertThrows(
          DataAccessException.class,
          () -> session.execute("CREATE TABLE public.m311_evil (x int)"),
          "app must not create objects in public");
    } finally {
      close(session);
    }
  }

  @Test
  void untrustedRoleCanExecuteNothingAndReadNothing() throws Exception {
    admin.execute(
        "DO $$ BEGIN CREATE ROLE m311_untrusted LOGIN PASSWORD 'm311-untrusted-pw'"
            + " NOSUPERUSER NOBYPASSRLS; EXCEPTION WHEN duplicate_object THEN NULL; END $$");
    String url = TestDatabase.appDataSource().getUrl();
    try (Connection connection =
        DriverManager.getConnection(url, "m311_untrusted", "m311-untrusted-pw")) {
      JdbcTemplate untrusted = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      UUID tenant = seedTenant("m311-untrusted-");
      assertThrows(
          DataAccessException.class,
          () -> untrusted.query("SELECT * FROM public.list_vendors(?)", (rs, row) -> 1, tenant));
      assertThrows(
          DataAccessException.class,
          () -> untrusted.queryForObject("SELECT count(*) FROM public.vendors", Integer.class));
      assertThrows(
          DataAccessException.class,
          () ->
              untrusted.queryForObject("SELECT count(*) FROM public.audit_events", Integer.class));
      assertThrows(
          DataAccessException.class,
          () ->
              untrusted.query(
                  "SELECT * FROM public.audit_verify_chain(?)", (rs, row) -> 1, tenant.toString()));
    }
  }

  @Test
  void transactionLocalContextDoesNotLeakAcrossCommitRollbackOrReuse() throws Exception {
    UUID tenantA = seedTenant("m311-life-a-");
    JdbcTemplate session = appSession();
    try {
      // TenantTransactionManager sets app.tenant_id transaction-locally (set_config(..., true)).
      session.execute("BEGIN");
      session.queryForObject(
          "SELECT set_config('app.tenant_id', ?, true)", String.class, tenantA.toString());
      session.execute("COMMIT");
      String afterCommit =
          session.queryForObject(
              "SELECT coalesce(current_setting('app.tenant_id', true), '')", String.class);
      assertEquals("", afterCommit, "context must not survive commit on a pooled connection");
      assertGuardRejected(session, "SELECT * FROM public.list_vendors(?)", tenantA);
      session.execute("BEGIN");
      session.queryForObject(
          "SELECT set_config('app.tenant_id', ?, true)", String.class, tenantA.toString());
      session.execute("ROLLBACK");
      String afterRollback =
          session.queryForObject(
              "SELECT coalesce(current_setting('app.tenant_id', true), '')", String.class);
      assertEquals("", afterRollback, "context must not survive rollback");
      assertGuardRejected(session, "SELECT * FROM public.list_vendors(?)", tenantA);
      // Temp-table shadowing cannot redirect definer functions (pinned search_path + qualified
      // references): a pg_temp.vendors must not change what list_vendors returns.
      setContext(session, tenantA.toString());
      session.execute("CREATE TEMP TABLE vendors (id uuid)");
      assertEquals(
          0, session.query("SELECT * FROM public.list_vendors(?)", (rs, row) -> 1, tenantA).size());
      session.execute("DROP TABLE pg_temp.vendors");
    } finally {
      close(session);
    }
  }

  private static boolean chainContains(Throwable error, String needle) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause.getMessage() != null && cause.getMessage().contains(needle)) {
        return true;
      }
    }
    return false;
  }

  private void assertGuardRejected(JdbcTemplate session, String sql, Object... args) {
    DataAccessException error =
        assertThrows(
            DataAccessException.class,
            () -> session.query(sql, (RowCallbackHandler) rs -> {}, args));
    assertTrue(
        chainContains(error, "tenant context mismatch"),
        "expected a tenant-guard rejection but got: " + error);
  }
}
