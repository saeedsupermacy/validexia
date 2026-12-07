package com.validexia.arrangements;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.validexia.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * V18 schema shape: the arrangements table exists under the arrangements owner role with row-level
 * security enabled AND forced, the application role has no direct table access, and every
 * arrangement function is owned by the arrangements owner role (so FORCE RLS binds the SECURITY
 * DEFINER functions too).
 */
class ArrangementsSchemaTest {

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void arrangementsTableExistsWithRlsEnabledAndForced() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_class WHERE relname = 'third_party_arrangements'"
                + " AND relrowsecurity = true AND relforcerowsecurity = true",
            Integer.class);
    assertEquals(1, count);
  }

  @Test
  void arrangementsTableIsOwnedByTheArrangementsOwner() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_tables WHERE tablename = 'third_party_arrangements'"
                + " AND tableowner = 'validexia_arrangements_owner'",
            Integer.class);
    assertEquals(1, count);
  }

  @Test
  void appRoleHasNoDirectTableAccess() {
    assertThrows(
        DataAccessException.class,
        () ->
            app.queryForObject(
                "SELECT count(*) FROM public.third_party_arrangements", Integer.class));
    assertThrows(
        DataAccessException.class,
        () ->
            app.update(
                "INSERT INTO public.third_party_arrangements (tenant_id, vendor_id, service_name,"
                    + " materiality) VALUES (NULL, NULL, 'x', 'Material')"));
  }

  @Test
  void arrangementFunctionsAreOwnedByTheArrangementsOwner() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner"
                + " WHERE p.proname IN ('create_arrangement', 'update_arrangement',"
                + " 'get_arrangement', 'list_arrangements')"
                + " AND r.rolname = 'validexia_arrangements_owner'",
            Integer.class);
    assertEquals(4, count);
  }
}
