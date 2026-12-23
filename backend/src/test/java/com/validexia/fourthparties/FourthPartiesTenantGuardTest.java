package com.validexia.fourthparties;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Fail-closed tenant guards (V21, same contract as V6/V16). Every fourth-party function must reject
 * execution unless the session's {@code app.tenant_id} exactly matches the tenant argument, for
 * reads as well as mutations. All calls run as the restricted application role on a pinned single
 * connection, because the guard reads the session's tenant setting.
 */
class FourthPartiesTenantGuardTest {

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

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

  private void assertRejected(JdbcTemplate session, String sql, Object... args) {
    DataAccessException error =
        assertThrows(
            DataAccessException.class,
            () -> session.query(sql, (RowCallbackHandler) rs -> {}, args));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("tenant context mismatch"),
        "expected a tenant-guard rejection but got: " + error.getMessage());
  }

  @Test
  void everyFunctionRejectsAMismatchedOrMissingTenantContext() throws Exception {
    UUID tenantA = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T', ?)",
        tenantA,
        "fp-guard-" + tenantA);
    UUID other = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    String[] probes = {
      "SELECT public.create_fourth_party(?, 'X', 'SUBPROCESSOR', null, ?)",
      "SELECT public.update_fourth_party(?, ?, 'X', 'SUBPROCESSOR', null, ?)",
      "SELECT * FROM public.get_fourth_party(?, ?)",
      "SELECT * FROM public.list_fourth_parties(?, null, 10, 0)",
      "SELECT public.confirm_fourth_party(?, ?, 'note', ?)",
      "SELECT public.end_fourth_party(?, ?, 'ENDED', 'reason', ?)",
      "SELECT public.create_vendor_fourth_party(?, ?, ?, 'SUBCONTRACTOR', null, null, null,"
          + " 'CUSTOMER_ENTERED', null, ?)",
      "SELECT public.update_vendor_fourth_party(?, ?, 'SUBCONTRACTOR', null, null, null, ?)",
      "SELECT public.confirm_vendor_fourth_party(?, ?, 'note', ?)",
      "SELECT public.end_vendor_fourth_party(?, ?, 'ENDED', 'reason', ?)",
      "SELECT * FROM public.get_vendor_fourth_party(?, ?)",
      "SELECT * FROM public.list_vendor_fourth_parties(?, null, null, null, 10, 0)",
      "SELECT public.create_arrangement_fourth_party(?, ?, ?, ?)",
      "SELECT public.confirm_arrangement_fourth_party(?, ?, 'note', ?)",
      "SELECT public.end_arrangement_fourth_party(?, ?, 'ENDED', 'reason', ?)",
      "SELECT * FROM public.get_arrangement_fourth_party(?, ?)",
      "SELECT * FROM public.list_arrangement_fourth_parties(?, null, null, null, 10, 0)",
      "SELECT * FROM public.promote_dependent_system(?, ?, 'X', 'SUBPROCESSOR', null,"
          + " 'SUBCONTRACTOR', null, null, ?)",
      "SELECT public.link_vendor_fourth_party_evidence(?, ?, ?, ?)",
      "SELECT public.unlink_vendor_fourth_party_evidence(?, ?, ?)",
      "SELECT * FROM public.list_vendor_fourth_party_evidence(?, ?)",
      "SELECT public.link_arrangement_fourth_party_evidence(?, ?, ?, ?)",
      "SELECT public.unlink_arrangement_fourth_party_evidence(?, ?, ?)",
      "SELECT * FROM public.list_arrangement_fourth_party_evidence(?, ?)",
      "SELECT * FROM public.fourth_party_overview(?)",
      "SELECT * FROM public.list_arrangement_fourth_parties_for_entity(?, ?, 10)",
      // V22 bulk reads for the M3.8 concentration projection.
      "SELECT * FROM public.list_all_fourth_parties(?)",
      "SELECT * FROM public.list_all_vendor_fourth_parties(?)",
      "SELECT * FROM public.list_all_arrangement_fourth_parties(?)",
      "SELECT * FROM public.list_all_fourth_party_evidence_links(?)"
    };
    JdbcTemplate session = appSession();
    try {
      // Missing context first, then another tenant's context: both fail closed. Every probe's
      // first argument is the tenant; remaining uuid arguments are inert dummies because the
      // guard fires before any of them is used.
      for (String probe : probes) {
        int params = probe.length() - probe.replace("?", "").length();
        Object[] args = new Object[params];
        args[0] = tenantA;
        for (int i = 1; i < params; i++) {
          args[i] = id;
        }
        assertRejected(session, probe, args);
      }
      setContext(session, other.toString());
      for (String probe : probes) {
        int params = probe.length() - probe.replace("?", "").length();
        Object[] args = new Object[params];
        args[0] = tenantA;
        for (int i = 1; i < params; i++) {
          args[i] = id;
        }
        assertRejected(session, probe, args);
      }
    } finally {
      close(session);
    }
  }
}
