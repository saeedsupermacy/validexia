package com.validexia.outcomeassessment;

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
 * V30/V31 schema shape: the three outcome-assessment tables exist under the outcome-assessment
 * owner role with row-level security enabled AND forced, the fourteen application functions are
 * SECURITY DEFINER with a pinned search_path owned by that role, guard/trigger helpers are not
 * executable by the application, neither PUBLIC nor the application role holds direct table access,
 * the immutability/append-only triggers exist, one decision per submitted version is unique, causal
 * attribution is check-constrained to NOT_ESTABLISHED, and OUTCOME_ASSESSMENT is an evidence target
 * type.
 */
class OutcomeAssessmentSchemaTest {

  private static final String OWNER = "validexia_outcome_assessment_owner";
  private static final String APP = "validexia_app";

  private static final String TABLES =
      "('outcome_assessments', 'outcome_assessment_versions'," + " 'outcome_assessment_decisions')";

  private static final String APP_FUNCTIONS =
      "('list_outcome_assessments', 'get_outcome_assessment',"
          + " 'list_outcome_assessment_versions', 'list_outcome_assessment_decisions',"
          + " 'list_outcome_assessment_evidence', 'create_outcome_assessment',"
          + " 'update_outcome_assessment_draft', 'submit_outcome_assessment',"
          + " 'revise_outcome_assessment', 'withdraw_outcome_assessment',"
          + " 'decide_outcome_assessment', 'create_outcome_assessment_follow_up',"
          + " 'get_outcome_assessment_follow_up_eligibility',"
          + " 'list_outcome_assessment_lineage')";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void assessmentTablesHaveRlsEnabledAndForcedAndAreOwnedByTheOwnerRole() {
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
            "outcome_assessments", "outcome_assessment_versions", "outcome_assessment_decisions")) {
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
            "outcome_assessments_guard",
            "outcome_assessment_history_append_only_guard",
            "outcome_assessment_lineage_guard")) {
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
  void triggersUniquenessCausalCheckAndEvidenceTargetExist() {
    Integer triggers =
        admin.queryForObject(
            "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid"
                + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname IN "
                + TABLES
                + " AND NOT t.tgisinternal",
            Integer.class);
    assertEquals(4, triggers);

    Boolean uniqueDecision =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_index i"
                + " JOIN pg_class t ON t.oid = i.indrelid"
                + " WHERE t.relname = 'outcome_assessment_decisions' AND i.indisunique"
                + " AND pg_catalog.pg_get_indexdef(i.indexrelid)"
                + " LIKE '%tenant_id, assessment_id, submission_version%')",
            Boolean.class);
    assertTrue(
        Boolean.TRUE.equals(uniqueDecision), "one decision per submitted version must be unique");

    String causalCheck =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conrelid = 'public.outcome_assessments'::regclass"
                + " AND pg_catalog.pg_get_constraintdef(oid) LIKE '%causal_attribution%'",
            String.class);
    assertTrue(causalCheck.contains("NOT_ESTABLISHED"), causalCheck);

    String targetCheck =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'document_evidence_links_target_type_check'",
            String.class);
    assertTrue(targetCheck.contains("OUTCOME_ASSESSMENT"), targetCheck);
  }

  @Test
  void followUpLineageColumnsConstraintsAndTriggerExist() {
    Integer columns =
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = 'outcome_assessments'"
                + " AND column_name IN ('parent_assessment_id', 'parent_submission_version',"
                + " 'follow_up_trigger', 'follow_up_reason', 'follow_up_source_refs')",
            Integer.class);
    assertEquals(5, columns);

    String triggerCheck =
        admin.queryForObject(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'chk_outcome_assessments_follow_up_trigger'",
            String.class);
    for (String trigger :
        List.of(
            "NEW_EVIDENCE",
            "CHANGED_OPERATIONAL_CONDITION",
            "NEW_MONITORING_OBSERVATION",
            "REMEDIATION_STATUS_CHANGE",
            "PREVIOUSLY_UNAVAILABLE_SOURCE",
            "CONTRADICTORY_EVIDENCE",
            "CORRECTION_TO_PRIOR_ASSESSMENT",
            "OTHER_DOCUMENTED_REASON")) {
      assertTrue(triggerCheck.contains(trigger), trigger);
    }

    Boolean parentFk =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_constraint"
                + " WHERE conname = 'fk_outcome_assessments_parent' AND contype = 'f'"
                + " AND pg_catalog.pg_get_constraintdef(oid)"
                + " LIKE '%FOREIGN KEY (tenant_id, parent_assessment_id)%')",
            Boolean.class);
    assertTrue(Boolean.TRUE.equals(parentFk), "parent lineage must be a composite tenant FK");

    Boolean lineageTrigger =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_trigger"
                + " WHERE tgname = 'outcome_assessment_lineage_guard' AND NOT tgisinternal)",
            Boolean.class);
    assertTrue(Boolean.TRUE.equals(lineageTrigger));
  }
}
