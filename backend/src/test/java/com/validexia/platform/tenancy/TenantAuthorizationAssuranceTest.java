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
 * docs/security/m3.11-tenant-authorization-assurance.md (M3.25 refresh section covers V24-V31).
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
          "bootstrap_tenant",
          "check_session_revoked",
          "claim_resync",
          "find_user_by_subject",
          "list_due_tenant_deletions",
          "list_memberships",
          "mark_webhook_event",
          "merge_users",
          "provision_user",
          "purge_expired_security_rows",
          "record_session_revocation",
          "record_webhook_event",
          "resolve_tenant_member_invitation",
          "evidence_provenance_guard",
          "monitoring_pause_periods_guard",
          "risk_acceptances_guard",
          "tenant_member_invitation_guard",
          "scenario_decision_history_append_only_guard",
          "scenario_decision_packages_immutable_guard",
          "scenario_execution_history_append_only_guard",
          "scenario_execution_instructions_guard",
          "tenant_deletion_require_owner",
          "scenario_execution_plans_guard",
          "outcome_assessment_history_append_only_guard",
          "outcome_assessments_guard",
          "sync_user_profile",
          "vendor_control_append_only_guard",
          "vendor_risk_input_append_only_guard",
          "vendor_risk_input_value_guard");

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
    // Every policy on a tenant table must key on app.tenant_id (audit_owner_all and
    // tenant_member_invitations_owner_all are owner-only ALL policies; the owner roles are
    // NOLOGIN and unreachable except through definer functions, which enforce their own
    // actor/subject/tenant-context checks — M3.42 resolve must read before context exists).
    // USING and WITH CHECK are checked individually (M3.25): a policy keyed on only one side
    // would leave reads or writes unscoped.
    Integer unkeyed =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE schemaname = 'public'"
                + " AND tablename <> 'rls_probe'"
                + " AND policyname NOT IN ('audit_owner_all', 'tenant_member_invitations_owner_all',"
                + " 'tenant_deletion_requests_owner_all', 'documents_purge_due_select')"
                + " AND ((qual IS NOT NULL AND qual NOT LIKE '%app.tenant_id%')"
                + "   OR (with_check IS NOT NULL AND with_check NOT LIKE '%app.tenant_id%'))",
            Integer.class);
    assertEquals(0, unkeyed, "every app-facing policy side must be tenant-context keyed");
  }

  /**
   * M3.25 refresh: pin the exact owner-role inventory (15 owners at V31) and prove every table and
   * function is owned by one of them, so a future migration cannot introduce an unreviewed owner or
   * leave objects with the migration role.
   */
  @Test
  void ownerInventoryIsExactlyTheReviewedSet() {
    List<String> owners =
        admin.queryForList(
            "SELECT rolname FROM pg_roles WHERE rolname LIKE 'validexia%_owner' ORDER BY 1",
            String.class);
    assertEquals(
        List.of(
            "validexia_access_owner",
            "validexia_agents_owner",
            "validexia_arrangements_owner",
            "validexia_assessments_owner",
            "validexia_audit_owner",
            "validexia_directory_owner",
            "validexia_documents_owner",
            "validexia_fourth_parties_owner",
            "validexia_monitoring_owner",
            "validexia_outcome_assessment_owner",
            "validexia_remediation_owner",
            "validexia_reporting_owner",
            "validexia_risk_acceptance_owner",
            "validexia_scenario_decision_owner",
            "validexia_scenario_execution_owner",
            "validexia_tenant_purge_owner",
            "validexia_vendors_owner"),
        owners,
        "adding an owner role requires a security review and a doc update");
    Integer foreignTableOwners =
        admin.queryForObject(
            "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " JOIN pg_roles r ON r.oid = c.relowner"
                + " WHERE n.nspname = 'public' AND c.relkind = 'r'"
                + " AND c.relname NOT IN ('rls_probe', 'flyway_schema_history')"
                + " AND r.rolname NOT LIKE 'validexia%_owner'",
            Integer.class);
    assertEquals(0, foreignTableOwners, "every product table must have a module owner");
    Integer foreignFunctionOwners =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " JOIN pg_roles r ON r.oid = p.proowner"
                + " WHERE n.nspname = 'public' AND r.rolname NOT LIKE 'validexia%_owner'",
            Integer.class);
    assertEquals(0, foreignFunctionOwners, "every product function must have a module owner");
    // Reporting is read-only by design: it owns functions but no tables.
    Integer reportingTables =
        admin.queryForObject(
            "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " JOIN pg_roles r ON r.oid = c.relowner"
                + " WHERE n.nspname = 'public' AND c.relkind = 'r'"
                + " AND r.rolname = 'validexia_reporting_owner'",
            Integer.class);
    assertEquals(0, reportingTables, "reporting owner must stay table-less (read-only)");
  }

  /**
   * M3.25 refresh: cross-module table grants to owner roles are SELECT-only (validation/read
   * requirements), except the four documented evidence-link column UPDATEs held by
   * validexia_documents_owner so link/unlink can bump the target's version/submission columns
   * inside the guarded definer functions. The M3.56 purge owner is the one reviewed exception:
   * cross-module DELETE exists only behind tenant-context-keyed RLS policies and the due/grace
   * checks inside purge_tenant_data. Any other new cross-module write grant fails here.
   */
  @Test
  void crossModuleGrantsAreSelectOnlyExceptDocumentedColumnUpdates() {
    Integer crossWrites =
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.table_privileges tp"
                + " WHERE tp.table_schema = 'public' AND tp.grantee LIKE 'validexia%_owner'"
                + " AND tp.grantee <> 'validexia_tenant_purge_owner'"
                + " AND tp.privilege_type <> 'SELECT'"
                + " AND NOT EXISTS (SELECT 1 FROM pg_class c"
                + "   JOIN pg_namespace n ON n.oid = c.relnamespace"
                + "   JOIN pg_roles r ON r.oid = c.relowner"
                + "   WHERE n.nspname = 'public' AND c.relname = tp.table_name"
                + "   AND r.rolname = tp.grantee)",
            Integer.class);
    assertEquals(0, crossWrites, "no owner may hold cross-module table write privileges");
    List<String> columnGrants =
        admin.queryForList(
            "SELECT c.relname || '.' || a.attname || '=' || a.attacl::text"
                + " FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid"
                + " JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'public' AND a.attacl IS NOT NULL ORDER BY 1",
            String.class);
    assertEquals(
        List.of(
            "outcome_assessments.updated_at={validexia_documents_owner=w/validexia_outcome_assessment_owner}",
            "outcome_assessments.version={validexia_documents_owner=w/validexia_outcome_assessment_owner}",
            "remediation_plans.status={validexia_documents_owner=w/validexia_remediation_owner}",
            "remediation_plans.submitted_at={validexia_documents_owner=w/validexia_remediation_owner}",
            "remediation_plans.submitted_by_user_id={validexia_documents_owner=w/validexia_remediation_owner}",
            "remediation_plans.updated_at={validexia_documents_owner=w/validexia_remediation_owner}",
            "remediation_plans.version={validexia_documents_owner=w/validexia_remediation_owner}",
            "risk_events.submitted_at={validexia_documents_owner=w/validexia_monitoring_owner}",
            "risk_events.submitted_by_user_id={validexia_documents_owner=w/validexia_monitoring_owner}",
            "risk_events.updated_at={validexia_documents_owner=w/validexia_monitoring_owner}",
            "risk_events.version={validexia_documents_owner=w/validexia_monitoring_owner}",
            "scenario_decision_packages.updated_at={validexia_documents_owner=w/validexia_scenario_decision_owner}",
            "scenario_decision_packages.version={validexia_documents_owner=w/validexia_scenario_decision_owner}",
            "tenants.status={validexia_tenant_purge_owner=w/validexia_directory_owner}"),
        columnGrants,
        "only the documented evidence-link and tenant-deletion column UPDATEs may exist");
  }

  /**
   * M3.25 refresh: V29 introduced the first public sequence (execution history ordering). Pin the
   * sequence/view surface and prove neither the app role nor PUBLIC can use it.
   */
  @Test
  void sequenceAndViewSurfaceIsPinnedAndLockedDown() {
    List<String> sequences =
        admin.queryForList(
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'public' AND c.relkind = 'S' ORDER BY 1",
            String.class);
    assertEquals(List.of("scenario_execution_history_seq_seq"), sequences);
    List<String> views =
        admin.queryForList(
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'public' AND c.relkind IN ('v', 'm') ORDER BY 1",
            String.class);
    assertEquals(List.of(), views, "no views may bypass the function surface");
    Boolean sequenceAccess =
        admin.queryForObject(
            "SELECT has_sequence_privilege('validexia_app',"
                + " 'public.scenario_execution_history_seq_seq', 'USAGE,SELECT,UPDATE')"
                + " OR has_sequence_privilege('public',"
                + " 'public.scenario_execution_history_seq_seq', 'USAGE,SELECT,UPDATE')",
            Boolean.class);
    assertEquals(Boolean.FALSE, sequenceAccess, "app/PUBLIC must not touch the sequence");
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
            "evidence_provenance_guard",
            "monitoring_pause_periods_guard",
            "outcome_assessment_history_append_only_guard",
            "outcome_assessment_lineage_guard",
            "outcome_assessments_guard",
            "risk_acceptances_guard",
            "scenario_decision_history_append_only_guard",
            "scenario_decision_packages_immutable_guard",
            "scenario_execution_history_append_only_guard",
            "scenario_execution_instructions_guard",
            "scenario_execution_plans_guard",
            "tenant_deletion_require_owner",
            "tenant_member_invitation_guard",
            "vendor_control_append_only_guard",
            "vendor_risk_input_append_only_guard",
            "vendor_risk_input_value_guard"),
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
              // M3.25: tables added V24-V31 get the same direct-access probe.
              "document_evidence_links",
              "remediation_plans",
              "remediation_actions",
              "remediation_decisions",
              "monitoring_records",
              "monitoring_reviews",
              "risk_events",
              "risk_event_decisions",
              "scenario_decision_packages",
              "scenario_decision_package_versions",
              "scenario_decision_package_decisions",
              "scenario_execution_plans",
              "scenario_execution_instructions",
              "scenario_execution_history",
              "outcome_assessments",
              "outcome_assessment_versions",
              "outcome_assessment_decisions",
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
      // M3.25: SET ROLE must stay denied for every owner, not just the original nine.
      for (String owner :
          admin.queryForList(
              "SELECT rolname FROM pg_roles WHERE rolname LIKE 'validexia%_owner' ORDER BY 1",
              String.class)) {
        assertThrows(
            DataAccessException.class,
            () -> session.execute("SET ROLE " + owner),
            "app must not be able to SET ROLE to " + owner);
      }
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
