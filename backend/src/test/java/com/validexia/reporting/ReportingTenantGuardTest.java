package com.validexia.reporting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Fail-closed tenant guards and schema contract for the V27 reporting functions (M3.15, M3.11
 * isolation): every report function rejects execution unless {@code app.tenant_id} exactly matches
 * the tenant argument, the application role holds no direct grants on reporting source tables, and
 * each function is SECURITY DEFINER with a pinned search_path, owned by validexia_reporting_owner,
 * executable by validexia_app only.
 */
class ReportingTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private static final List<String> FUNCTIONS =
      List.of(
          "report_overview",
          "report_assessments",
          "report_arrangements",
          "report_fourth_parties",
          "report_internal_systems",
          "report_remediation",
          "report_monitoring_risk_events",
          "report_evidence");

  private static final List<String> SOURCE_TABLES =
      List.of(
          "vendors",
          "vendor_dependent_systems",
          "third_party_arrangements",
          "fourth_parties",
          "vendor_fourth_parties",
          "arrangement_fourth_parties",
          "internal_systems",
          "access_grants",
          "assessments",
          "assessment_findings",
          "remediation_plans",
          "remediation_actions",
          "remediation_decisions",
          "monitoring_records",
          "monitoring_reviews",
          "risk_events",
          "risk_event_decisions",
          "documents",
          "document_evidence_links",
          "access_grant_evidence",
          "vendor_fourth_party_evidence",
          "arrangement_fourth_party_evidence",
          "users");

  private JdbcTemplate appSession() throws Exception {
    Connection connection = TestDatabase.appDataSource().getConnection();
    return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
  }

  private void close(JdbcTemplate session) {
    ((SingleConnectionDataSource) session.getDataSource()).destroy();
  }

  private void setTenant(JdbcTemplate session, UUID tenantId) {
    session.queryForObject(
        "SELECT set_config('app.tenant_id', ?, false)", String.class, tenantId.toString());
  }

  private static String call(String function) {
    return "SELECT * FROM public."
        + function
        + "(?, null, null, null, null, null, null, null, null, null, null, null)";
  }

  @Test
  void everyFunctionRejectsMissingOrMismatchedTenantContext() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Guard', ?)",
        tenantId,
        "t-" + tenantId);
    JdbcTemplate session = appSession();
    try {
      // No context at all: fail closed.
      for (String function : FUNCTIONS) {
        DataAccessException error =
            assertThrows(
                DataAccessException.class,
                () -> session.query(call(function), (RowCallbackHandler) rs -> {}, tenantId),
                function);
        assertTrue(
            error.getMessage() != null && error.getMessage().contains("tenant context mismatch"),
            function + ": " + error.getMessage());
      }
      // Context for a different tenant: still fail closed, no cross-tenant counts.
      setTenant(session, UUID.randomUUID());
      for (String function : FUNCTIONS) {
        assertThrows(
            DataAccessException.class,
            () -> session.query(call(function), (RowCallbackHandler) rs -> {}, tenantId),
            function);
      }
      // Matching context: executes and returns summary rows even for an empty tenant.
      setTenant(session, tenantId);
      for (String function : FUNCTIONS) {
        Long summaryRows =
            session.queryForObject(
                "SELECT count(*) FROM public."
                    + function
                    + "(?, null, null, null, null, null, null, null, null, null, null, null)"
                    + " WHERE section = 'summary'",
                Long.class,
                tenantId);
        assertTrue(summaryRows != null && summaryRows > 0, function);
      }
    } finally {
      close(session);
    }
  }

  @Test
  void appRoleHasNoDirectGrantsOnSourceTables() {
    for (String table : SOURCE_TABLES) {
      Boolean canSelect =
          admin.queryForObject(
              "SELECT has_table_privilege('validexia_app', 'public.' || ?, 'SELECT')",
              Boolean.class,
              table);
      assertEquals(Boolean.FALSE, canSelect, table);
    }
  }

  @Test
  void functionsAreDefinerPinnedAndOwnedByReportingOwner() {
    for (String function : FUNCTIONS) {
      List<String> rows =
          admin.query(
              "SELECT p.prosecdef::text || '|' || pg_get_userbyid(p.proowner) || '|'"
                  + " || coalesce(array_to_string(p.proconfig, ','), '') || '|'"
                  + " || has_function_privilege('validexia_app', p.oid, 'EXECUTE')::text || '|'"
                  + " || has_function_privilege('public', p.oid, 'EXECUTE')::text"
                  + " FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                  + " WHERE n.nspname = 'public' AND p.proname = ?",
              (rs, rowNum) -> rs.getString(1),
              function);
      assertEquals(1, rows.size(), function);
      String row = rows.get(0);
      assertTrue(row.startsWith("true|validexia_reporting_owner|"), function + ": " + row);
      assertTrue(row.contains("search_path=pg_catalog, pg_temp"), function + ": " + row);
      assertTrue(row.endsWith("|true|false"), function + ": " + row);
    }
    Boolean reportingOwnerBypassesRls =
        admin.queryForObject(
            "SELECT rolbypassrls FROM pg_roles WHERE rolname = 'validexia_reporting_owner'",
            Boolean.class);
    assertEquals(Boolean.FALSE, reportingOwnerBypassesRls);
  }
}
