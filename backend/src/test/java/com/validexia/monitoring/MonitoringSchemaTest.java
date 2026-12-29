package com.validexia.monitoring;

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
 * V26+V42 schema shape: the five monitoring tables exist under the monitoring owner role with
 * row-level security enabled AND forced, the twenty-one application functions are SECURITY DEFINER
 * with a pinned search_path owned by that role, neither PUBLIC nor the application role holds
 * direct table access, the one-active-record partial unique indexes and the source-event-key unique
 * index exist, and the evidence target check includes RISK_EVENT and MONITORING_RECORD.
 */
class MonitoringSchemaTest {

  private static final String OWNER = "validexia_monitoring_owner";
  private static final String APP = "validexia_app";

  private static final String TABLES =
      "('monitoring_records', 'monitoring_reviews', 'risk_events', 'risk_event_decisions',"
          + " 'monitoring_pause_periods')";

  private static final String APP_FUNCTIONS =
      "('list_monitoring_records', 'get_monitoring_record', 'create_monitoring_record',"
          + " 'update_monitoring_record', 'pause_monitoring_record', 'close_monitoring_record',"
          + " 'list_monitoring_reviews', 'create_monitoring_review', 'list_risk_events',"
          + " 'get_risk_event', 'list_risk_events_for_monitoring', 'create_manual_risk_event',"
          + " 'update_risk_event', 'assign_risk_event', 'triage_risk_event', 'submit_risk_event',"
          + " 'decide_risk_event', 'list_risk_event_decisions', 'record_system_risk_event',"
          + " 'resume_monitoring_record', 'list_monitoring_pause_periods')";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void monitoringTablesHaveRlsEnabledAndForcedAndAreOwnedByTheOwnerRole() {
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
    assertEquals(5, count);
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
            "monitoring_records",
            "monitoring_reviews",
            "risk_events",
            "risk_event_decisions",
            "monitoring_pause_periods")) {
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
    assertEquals(21, count);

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
  }

  @Test
  void tenantPoliciesExistOnAllMonitoringTables() {
    List<Map<String, Object>> policies =
        admin.queryForList(
            "SELECT tablename, policyname, cmd, qual, with_check FROM pg_policies"
                + " WHERE schemaname = 'public' AND tablename IN "
                + TABLES
                // M3.56 purge policies are tenant-context-keyed and pinned in
                // TenantAuthorizationAssuranceTest; this pin covers module policies.
                + " AND policyname NOT LIKE '%\\_purge\\_delete'"
                + " AND policyname <> 'documents_purge_due_select'");
    assertEquals(5, policies.size());
    for (Map<String, Object> policy : policies) {
      String table = (String) policy.get("tablename");
      assertEquals(table + "_owner_tenant", policy.get("policyname"));
      assertEquals("ALL", policy.get("cmd"));
      assertEquals(policy.get("qual"), policy.get("with_check"));
      assertTrue(String.valueOf(policy.get("qual")).contains("app.tenant_id"));
    }
  }

  @Test
  void oneActiveRecordAndSourceKeyIndexesAndEvidenceTargetsExist() {
    for (String index :
        List.of(
            "monitoring_records_one_active_per_vendor",
            "monitoring_records_one_active_per_fourth_party",
            "monitoring_records_one_active_per_arrangement",
            "monitoring_records_one_active_per_internal_system",
            "monitoring_records_one_active_per_access_grant")) {
      String indexDef =
          admin.queryForObject(
              "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?",
              String.class,
              index);
      assertTrue(indexDef != null && indexDef.contains("UNIQUE"), index + ": " + indexDef);
      assertTrue(indexDef.contains("ACTIVE"), index + ": " + indexDef);
    }
    String sourceKeyDef =
        admin.queryForObject(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public'"
                + " AND indexname = 'risk_events_source_event_key_unique'",
            String.class);
    assertTrue(sourceKeyDef != null && sourceKeyDef.contains("UNIQUE"), sourceKeyDef);
    assertTrue(sourceKeyDef.contains("source_event_key"), sourceKeyDef);

    String checkDef =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'document_evidence_links_target_type_check'",
            String.class);
    assertTrue(checkDef != null && checkDef.contains("RISK_EVENT"), checkDef);
    assertTrue(checkDef.contains("MONITORING_RECORD"), checkDef);
  }
}
