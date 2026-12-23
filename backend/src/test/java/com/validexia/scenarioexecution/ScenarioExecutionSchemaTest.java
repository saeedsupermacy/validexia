package com.validexia.scenarioexecution;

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
 * V29 schema shape: the three execution tables exist under the scenario-execution owner role with
 * row-level security enabled AND forced, the fourteen application functions are SECURITY DEFINER
 * with a pinned search_path owned by that role, guard/trigger helpers are not executable by the
 * application, neither PUBLIC nor the application role holds direct table access, the
 * immutability/append-only triggers exist, and the tenant-scoped idempotency key is unique.
 */
class ScenarioExecutionSchemaTest {

  private static final String OWNER = "validexia_scenario_execution_owner";
  private static final String APP = "validexia_app";

  private static final String TABLES =
      "('scenario_execution_plans', 'scenario_execution_instructions',"
          + " 'scenario_execution_history')";

  private static final String APP_FUNCTIONS =
      "('list_scenario_execution_plans', 'get_scenario_execution_plan',"
          + " 'list_scenario_execution_instructions', 'get_scenario_execution_instruction',"
          + " 'list_scenario_execution_history', 'create_scenario_execution_plan',"
          + " 'add_scenario_execution_instruction',"
          + " 'update_scenario_execution_instruction_draft',"
          + " 'authorize_scenario_execution_instruction',"
          + " 'cancel_scenario_execution_instruction', 'cancel_scenario_execution_plan',"
          + " 'claim_scenario_execution_instruction',"
          + " 'complete_scenario_execution_instruction', 'set_scenario_execution_plan_status')";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void executionTablesHaveRlsEnabledAndForcedAndAreOwnedByTheOwnerRole() {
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
            "scenario_execution_plans",
            "scenario_execution_instructions",
            "scenario_execution_history")) {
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
    assertEquals(14, count);

    List<String> offenders =
        admin.queryForList(
            "SELECT p.proname FROM pg_proc p"
                + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname IN "
                + APP_FUNCTIONS
                + " AND (NOT p.prosecdef"
                + " OR NOT EXISTS (SELECT 1 FROM unnest(coalesce(p.proconfig, ARRAY[]::text[])) c"
                + "   WHERE c = 'search_path=pg_catalog, pg_temp')"
                + " OR NOT pg_catalog.has_function_privilege('"
                + APP
                + "', p.oid, 'EXECUTE')"
                + " OR pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE'))",
            String.class);
    assertEquals(List.of(), offenders);
  }

  @Test
  void guardFunctionsAreNotExecutableByTheApplication() {
    for (String guard :
        List.of(
            "scenario_execution_plans_guard",
            "scenario_execution_instructions_guard",
            "scenario_execution_history_append_only_guard")) {
      Boolean executable =
          admin.queryForObject(
              "SELECT pg_catalog.has_function_privilege(?, p.oid, 'EXECUTE') FROM pg_proc p"
                  + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname = ?",
              Boolean.class,
              APP,
              guard);
      assertEquals(false, executable, guard);
    }
  }

  @Test
  void triggersAndIdempotencyUniquenessExist() {
    Integer triggers =
        admin.queryForObject(
            "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid"
                + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname IN "
                + TABLES
                + " AND NOT t.tgisinternal",
            Integer.class);
    assertEquals(3, triggers);

    Boolean uniqueKey =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_index i"
                + " JOIN pg_class t ON t.oid = i.indrelid"
                + " WHERE t.relname = 'scenario_execution_instructions' AND i.indisunique"
                + " AND pg_catalog.pg_get_indexdef(i.indexrelid) LIKE '%tenant_id, idempotency_key%')",
            Boolean.class);
    assertTrue(Boolean.TRUE.equals(uniqueKey), "tenant-scoped idempotency key must be unique");
  }
}
