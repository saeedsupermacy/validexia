package com.validexia.fourthparties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.validexia.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * V21 schema shape: all five fourth-party tables exist under the fourth-parties owner role with
 * row-level security enabled AND forced, the application role has no direct table access, and every
 * fourth-party function is owned by the owner role (so FORCE RLS binds the SECURITY DEFINER
 * functions too).
 */
class FourthPartiesSchemaTest {

  private static final String TABLES =
      "'fourth_parties', 'vendor_fourth_parties', 'arrangement_fourth_parties',"
          + " 'vendor_fourth_party_evidence', 'arrangement_fourth_party_evidence'";

  private final JdbcTemplate app = TestDatabase.appJdbc();
  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  @Test
  void tablesExistWithRlsEnabledAndForced() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_class WHERE relname IN ("
                + TABLES
                + ") AND relrowsecurity = true AND relforcerowsecurity = true",
            Integer.class);
    assertEquals(5, count);
  }

  @Test
  void tablesAreOwnedByTheFourthPartiesOwner() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_tables WHERE tablename IN ("
                + TABLES
                + ") AND tableowner = 'validexia_fourth_parties_owner'",
            Integer.class);
    assertEquals(5, count);
  }

  @Test
  void appRoleHasNoDirectTableAccess() {
    for (String table :
        new String[] {
          "fourth_parties",
          "vendor_fourth_parties",
          "arrangement_fourth_parties",
          "vendor_fourth_party_evidence",
          "arrangement_fourth_party_evidence"
        }) {
      assertThrows(
          DataAccessException.class,
          () -> app.queryForObject("SELECT count(*) FROM public." + table, Integer.class),
          table);
    }
  }

  @Test
  void functionsAreOwnedByTheFourthPartiesOwner() {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner"
                + " WHERE p.proname IN ('create_fourth_party', 'update_fourth_party',"
                + " 'get_fourth_party', 'list_fourth_parties', 'confirm_fourth_party', 'end_fourth_party', 'create_vendor_fourth_party',"
                + " 'update_vendor_fourth_party', 'confirm_vendor_fourth_party',"
                + " 'end_vendor_fourth_party', 'get_vendor_fourth_party',"
                + " 'list_vendor_fourth_parties', 'create_arrangement_fourth_party',"
                + " 'confirm_arrangement_fourth_party', 'end_arrangement_fourth_party',"
                + " 'get_arrangement_fourth_party', 'list_arrangement_fourth_parties',"
                + " 'promote_dependent_system', 'link_vendor_fourth_party_evidence',"
                + " 'unlink_vendor_fourth_party_evidence', 'list_vendor_fourth_party_evidence',"
                + " 'link_arrangement_fourth_party_evidence',"
                + " 'unlink_arrangement_fourth_party_evidence',"
                + " 'list_arrangement_fourth_party_evidence', 'fourth_party_overview', 'list_arrangement_fourth_parties_for_entity',"
                + " 'list_all_fourth_parties', 'list_all_vendor_fourth_parties',"
                + " 'list_all_arrangement_fourth_parties', 'list_all_fourth_party_evidence_links')"
                + " AND r.rolname = 'validexia_fourth_parties_owner'",
            Integer.class);
    assertEquals(30, count);
  }
}
