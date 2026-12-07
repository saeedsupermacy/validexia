package com.validexia.arrangements;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Fail-closed tenant guards (V18, same contract as V6/V12). Every arrangement function must reject
 * execution unless the session's {@code app.tenant_id} exactly matches the tenant argument: missing
 * context, empty context and a different tenant's context are all rejected, for reads as well as
 * mutations. Also covers cross-tenant invisibility under a VALID context (tenant B asking about
 * tenant A's arrangement simply sees nothing).
 *
 * <p>All calls run as the restricted application role on pinned single connections, because the
 * guard reads the session's tenant setting.
 */
class ArrangementsTenantGuardTest {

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

  private void probe(JdbcTemplate session, String sql, Object... args) {
    session.query(sql, (RowCallbackHandler) rs -> {}, args);
  }

  private void assertRejected(JdbcTemplate session, String sql, Object... args) {
    DataAccessException error =
        assertThrows(DataAccessException.class, () -> probe(session, sql, args));
    assertTrue(
        error.getMessage() != null && error.getMessage().contains("tenant context mismatch"),
        "expected a tenant-guard rejection but got: " + error.getMessage());
  }

  private UUID seedTenant(String slug) {
    UUID tenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'T', ?)", tenant, slug + tenant);
    return tenant;
  }

  private UUID seedVendor(UUID tenant, String code) {
    UUID vendor = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Vendor', ?)",
        vendor,
        tenant,
        code);
    return vendor;
  }

  private static final String CREATE_SQL =
      "SELECT public.create_arrangement(?, ?, 'Cloud hosting', 'Payments', null, 'Material',"
          + " 'basis', null, null, DATE '2026-01-01', null)";

  private static final String UPDATE_SQL =
      "SELECT public.update_arrangement(?, ?, ?, 'Cloud hosting', 'Payments', null, 'Material',"
          + " 'basis', null, 'Active', DATE '2026-01-01', null)";

  private static final String GET_SQL = "SELECT * FROM public.get_arrangement(?, ?)";

  private static final String LIST_SQL = "SELECT * FROM public.list_arrangements(?)";

  @Test
  void everyFunctionRejectsAMismatchedTenantContext() throws Exception {
    UUID tenantA = seedTenant("guard-a-");
    UUID tenantB = seedTenant("guard-b-");
    UUID vendorA = seedVendor(tenantA, "VND-GA");
    UUID arrangement = UUID.randomUUID();
    JdbcTemplate session = appSession();
    try {
      setContext(session, tenantB.toString());
      assertRejected(session, CREATE_SQL, tenantA, vendorA);
      assertRejected(session, UPDATE_SQL, tenantA, arrangement, vendorA);
      assertRejected(session, GET_SQL, tenantA, arrangement);
      assertRejected(session, LIST_SQL, tenantA);
    } finally {
      close(session);
    }
  }

  @Test
  void everyFunctionRejectsAMissingTenantContext() throws Exception {
    UUID tenantA = seedTenant("guard-none-");
    UUID vendorA = seedVendor(tenantA, "VND-GN");
    UUID arrangement = UUID.randomUUID();
    JdbcTemplate session = appSession();
    try {
      // No set_config at all: the guard must fail closed, not open.
      assertRejected(session, CREATE_SQL, tenantA, vendorA);
      assertRejected(session, UPDATE_SQL, tenantA, arrangement, vendorA);
      assertRejected(session, GET_SQL, tenantA, arrangement);
      assertRejected(session, LIST_SQL, tenantA);
    } finally {
      close(session);
    }
  }

  @Test
  void crossTenantArrangementsAreInvisibleUnderAValidContext() throws Exception {
    UUID tenantA = seedTenant("guard-vis-a-");
    UUID tenantB = seedTenant("guard-vis-b-");
    UUID vendorA = seedVendor(tenantA, "VND-GVA");
    JdbcTemplate session = appSession();
    try {
      setContext(session, tenantA.toString());
      UUID arrangement = session.queryForObject(CREATE_SQL, UUID.class, tenantA, vendorA);
      setContext(session, tenantB.toString());
      Integer seen =
          session.queryForObject(
              "SELECT count(*) FROM public.get_arrangement(?, ?)",
              Integer.class,
              tenantB,
              arrangement);
      assertEquals(0, seen);
      Integer listed =
          session.queryForObject(
              "SELECT count(*) FROM public.list_arrangements(?)", Integer.class, tenantB);
      assertEquals(0, listed);
    } finally {
      close(session);
    }
  }
}
