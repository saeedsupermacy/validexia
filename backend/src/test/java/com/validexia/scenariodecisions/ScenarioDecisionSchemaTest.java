package com.validexia.scenariodecisions;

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
 * V28 schema shape: the three package tables exist under the scenario-decision owner role with
 * row-level security enabled AND forced, the eleven application functions are SECURITY DEFINER with
 * a pinned search_path owned by that role, guard/trigger helpers are not executable by the
 * application, neither PUBLIC nor the application role holds direct table access, the immutability
 * and append-only triggers exist, and the evidence target check includes SCENARIO_DECISION_PACKAGE.
 */
class ScenarioDecisionSchemaTest {

  private static final String OWNER = "validexia_scenario_decision_owner";
  private static final String APP = "validexia_app";

  private static final String TABLES =
      "('scenario_decision_packages', 'scenario_decision_package_versions',"
          + " 'scenario_decision_package_decisions')";

  private static final String APP_FUNCTIONS =
      "('list_scenario_decision_packages', 'get_scenario_decision_package',"
          + " 'create_scenario_decision_package', 'update_scenario_decision_package_draft',"
          + " 'submit_scenario_decision_package', 'withdraw_scenario_decision_package',"
          + " 'revise_scenario_decision_package', 'decide_scenario_decision_package',"
          + " 'list_scenario_decision_package_decisions',"
          + " 'list_scenario_decision_package_versions',"
          + " 'list_scenario_decision_package_evidence')";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void packageTablesHaveRlsEnabledAndForcedAndAreOwnedByTheOwnerRole() {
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
        List.of(
            "scenario_decision_packages",
            "scenario_decision_package_versions",
            "scenario_decision_package_decisions")) {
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
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + APP_FUNCTIONS
                + " AND pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')",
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

    // Trigger guard helpers are not application-callable.
    List<String> helpers =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace"
                + " AND p.proname IN ('scenario_decision_packages_immutable_guard',"
                + " 'scenario_decision_history_append_only_guard')"
                + " AND (pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')"
                + " OR pg_catalog.has_function_privilege('"
                + APP
                + "', p.oid, 'EXECUTE'))",
            String.class);
    assertEquals(List.of(), helpers);
  }

  @Test
  void tenantPoliciesAndImmutabilityTriggersExist() {
    List<Map<String, Object>> policies =
        admin.queryForList(
            "SELECT tablename, policyname, cmd, qual, with_check FROM pg_policies"
                + " WHERE schemaname = 'public' AND tablename IN "
                + TABLES
                // M3.56 purge policies are tenant-context-keyed and pinned in
                // TenantAuthorizationAssuranceTest; this pin covers module policies.
                + " AND policyname NOT LIKE '%\\_purge\\_delete'"
                + " AND policyname <> 'documents_purge_due_select'");
    assertEquals(3, policies.size());
    for (Map<String, Object> policy : policies) {
      String table = (String) policy.get("tablename");
      assertEquals(table + "_owner_tenant", policy.get("policyname"));
      assertEquals("ALL", policy.get("cmd"));
      assertEquals(policy.get("qual"), policy.get("with_check"));
      assertTrue(String.valueOf(policy.get("qual")).contains("app.tenant_id"));
    }

    List<String> triggers =
        admin.queryForList(
            "SELECT tgname FROM pg_trigger WHERE NOT tgisinternal"
                + " AND tgname IN ('scenario_decision_packages_immutable_guard',"
                + " 'scenario_decision_package_versions_append_only',"
                + " 'scenario_decision_package_decisions_append_only')"
                + " ORDER BY tgname",
            String.class);
    assertEquals(3, triggers.size());
  }

  @Test
  void evidenceTargetCheckIncludesScenarioDecisionPackage() {
    String checkDef =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'document_evidence_links_target_type_check'",
            String.class);
    assertTrue(checkDef != null && checkDef.contains("SCENARIO_DECISION_PACKAGE"), checkDef);
    assertTrue(checkDef.contains("REMEDIATION_PLAN") && checkDef.contains("RISK_EVENT"), checkDef);
  }
}
