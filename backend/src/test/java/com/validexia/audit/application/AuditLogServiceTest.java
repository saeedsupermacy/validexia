package com.validexia.audit.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.validexia.audit.application.AuditLogData.Filters;
import com.validexia.platform.errors.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit checks for Audit Log filter validation and detail redaction (M3.16): invalid filters are
 * rejected rather than ignored, blank filters mean "not applied", and credential-shaped detail keys
 * never reach the inspector.
 */
class AuditLogServiceTest {

  @Test
  void blankFiltersAreNotAppliedAndValidTokensPass() {
    Filters validated =
        AuditLogService.validate(
            new Filters(null, null, "  ", "", "REPORT_EXPORTED", "REPORT", " overview "));
    assertNull(validated.actorId());
    assertNull(validated.actorType());
    assertEquals("REPORT_EXPORTED", validated.action());
    assertEquals("REPORT", validated.entityType());
    assertEquals("overview", validated.entityId());
  }

  @Test
  void invalidFiltersAreRejected() {
    assertThrows(
        ApiException.class,
        () -> AuditLogService.validate(new Filters(null, null, null, null, "lower", null, null)));
    assertThrows(
        ApiException.class,
        () ->
            AuditLogService.validate(
                new Filters(
                    Instant.parse("2026-12-02T00:00:00Z"),
                    Instant.parse("2026-12-01T00:00:00Z"),
                    null,
                    null,
                    null,
                    null,
                    null)));
    assertThrows(
        ApiException.class,
        () ->
            AuditLogService.validate(
                new Filters(null, null, "x".repeat(129), null, null, null, null)));
    assertThrows(ApiException.class, () -> AuditLogService.validateLimit(0));
    assertThrows(ApiException.class, () -> AuditLogService.validateLimit(101));
    assertThrows(ApiException.class, () -> AuditLogService.validateOffset(-1));
    assertEquals(25, AuditLogService.validateLimit(null));
    assertEquals(0, AuditLogService.validateOffset(null));
  }

  @Test
  void credentialShapedDetailKeysAreRedactedRecursively() {
    Map<String, Object> safe =
        AuditLogService.redact(
            Map.of(
                "name",
                "Acme",
                "api_key",
                "leak",
                "nested",
                Map.of("accessToken", "leak", "status", "Active"),
                "items",
                List.of(Map.of("password", "leak", "id", "1"))));
    assertEquals("Acme", safe.get("name"));
    assertEquals("[redacted]", safe.get("api_key"));
    @SuppressWarnings("unchecked")
    Map<String, Object> nested = (Map<String, Object>) safe.get("nested");
    assertEquals("[redacted]", nested.get("accessToken"));
    assertEquals("Active", nested.get("status"));
    @SuppressWarnings("unchecked")
    Map<String, Object> item = (Map<String, Object>) ((List<?>) safe.get("items")).get(0);
    assertEquals("[redacted]", item.get("password"));
    assertEquals("1", item.get("id"));
  }
}
