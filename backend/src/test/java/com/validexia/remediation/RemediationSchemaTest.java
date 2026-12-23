package com.validexia.remediation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * V25 schema shape: the three remediation tables exist under the remediation owner role with
 * row-level security enabled AND forced, the eleven application functions are SECURITY DEFINER with
 * a pinned search_path owned by that role, helpers are not executable by the application, neither
 * PUBLIC nor the application role holds direct table access, the one-active-plan partial unique
 * index exists, and the evidence target check includes REMEDIATION_PLAN.
 */
class RemediationSchemaTest {

  private static final String OWNER = "validexia_remediation_owner";
  private static final String APP = "validexia_app";

  private static final String TABLES =
      "('remediation_plans', 'remediation_actions', 'remediation_decisions')";

  private static final String APP_FUNCTIONS =
      "('list_remediation_plans', 'get_remediation_plan', 'list_eligible_remediation_findings',"
          + " 'create_remediation_plan', 'update_remediation_plan', 'list_remediation_actions',"
          + " 'create_remediation_action', 'update_remediation_action', 'submit_remediation_plan',"
          + " 'decide_remediation_plan', 'list_remediation_decisions')";

  private static final String HELPERS =
      "('remediation_assert_tenant', 'remediation_assert_actor',"
          + " 'remediation_withdraw_submission')";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void remediationTablesHaveRlsEnabledAndForcedAndAreOwnedByTheOwnerRole() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_class c JOIN pg_roles r ON r.oid = c.relowner"
                + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname IN "
                + TABLES
                + " AND c.relrowsecurity = true AND c.relforcerowsecurity = true"
                + " AND r.rolname = '"
                + OWNER
                + "'",
            Integer.class);
    assertEquals(3, count);
  }

  @Test
  void ownerRoleIsNoLoginAndCannotBypassRls() {
    Map<String, Object> role =
        admin.queryForMap(
            "SELECT rolcanlogin, rolsuper, rolbypassrls, rolcreatedb, rolcreaterole"
                + " FROM pg_roles WHERE rolname = '"
                + OWNER
                + "'");
    assertEquals(false, role.get("rolcanlogin"));
    assertEquals(false, role.get("rolsuper"));
    assertEquals(false, role.get("rolbypassrls"));
    assertEquals(false, role.get("rolcreatedb"));
    assertEquals(false, role.get("rolcreaterole"));
  }

  @Test
  void appRoleHasNoDirectTableAccess() {
    for (String table :
        List.of("remediation_plans", "remediation_actions", "remediation_decisions")) {
      assertThrows(
          DataAccessException.class,
          () -> app.queryForObject("SELECT count(*) FROM public." + table, Integer.class),
          table);
    }
    List<String> privileged =
        admin.queryForList(
            "SELECT t.tablename FROM pg_tables t WHERE t.schemaname = 'public'"
                + " AND t.tablename IN "
                + TABLES
                + " AND (pg_catalog.has_table_privilege('"
                + APP
                + "', 'public.' || t.tablename, 'SELECT')"
                + " OR pg_catalog.has_table_privilege('"
                + APP
                + "', 'public.' || t.tablename, 'INSERT')"
                + " OR pg_catalog.has_table_privilege('"
                + APP
                + "', 'public.' || t.tablename, 'UPDATE')"
                + " OR pg_catalog.has_table_privilege('"
                + APP
                + "', 'public.' || t.tablename, 'DELETE'))",
            String.class);
    assertEquals(List.of(), privileged);
  }

  @Test
  void functionsAreSecurityDefinerWithPinnedSearchPathAndOwnedByTheOwnerRole() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner"
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + APP_FUNCTIONS
                + " AND r.rolname = '"
                + OWNER
                + "'",
            Integer.class);
    assertEquals(11, count);

    List<String> offenders =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + APP_FUNCTIONS
                + " AND (p.prosecdef = false OR p.proconfig IS NULL"
                + " OR (SELECT count(*) FROM pg_catalog.unnest(p.proconfig)) <> 1"
                + " OR NOT EXISTS (SELECT 1 FROM pg_catalog.unnest(p.proconfig) AS c(item)"
                + " WHERE pg_catalog.replace(c.item, ' ', '')"
                + " = 'search_path=pg_catalog,pg_temp'))",
            String.class);
    assertEquals(List.of(), offenders);
  }

  @Test
  void publicHasNoExecuteAndAppExecutesOnlyTheApplicationFunctions() {
    List<String> publicOffenders =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace AND (p.proname IN "
                + APP_FUNCTIONS
                + " OR p.proname IN "
                + HELPERS
                + ") AND pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')",
            String.class);
    assertEquals(List.of(), publicOffenders);

    List<String> missing =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + APP_FUNCTIONS
                + " AND NOT pg_catalog.has_function_privilege('"
                + APP
                + "', p.oid, 'EXECUTE')",
            String.class);
    assertEquals(List.of(), missing);

    // Guard helpers are owner-only: the application cannot call them directly.
    List<String> helperAccess =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + HELPERS
                + " AND pg_catalog.has_function_privilege('"
                + APP
                + "', p.oid, 'EXECUTE')",
            String.class);
    assertEquals(List.of(), helperAccess);
  }

  @Test
  void tenantPoliciesExistOnAllRemediationTables() {
    List<Map<String, Object>> policies =
        admin.queryForList(
            "SELECT tablename, policyname, cmd, qual, with_check FROM pg_policies"
                + " WHERE schemaname = 'public' AND tablename IN "
                + TABLES);
    assertEquals(3, policies.size());
    for (Map<String, Object> policy : policies) {
      String table = (String) policy.get("tablename");
      assertEquals(table + "_owner_tenant", policy.get("policyname"));
      assertEquals("ALL", policy.get("cmd"));
      assertEquals(policy.get("qual"), policy.get("with_check"));
      assertTrue(String.valueOf(policy.get("qual")).contains("app.tenant_id"));
    }
  }

  @Test
  void oneActivePlanPartialUniqueIndexAndEvidenceTargetExist() {
    String indexDef =
        admin.queryForObject(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public'"
                + " AND indexname = 'remediation_plans_one_active_per_finding'",
            String.class);
    assertTrue(indexDef != null && indexDef.contains("UNIQUE"), indexDef);
    assertTrue(indexDef.contains("CLOSED") && indexDef.contains("RISK_ACCEPTED"), indexDef);

    String checkDef =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'document_evidence_links_target_type_check'",
            String.class);
    assertTrue(checkDef != null && checkDef.contains("REMEDIATION_PLAN"), checkDef);
  }
}
