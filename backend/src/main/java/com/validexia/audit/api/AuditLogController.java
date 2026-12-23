package com.validexia.audit.api;

import com.validexia.audit.application.AuditLogData;
import com.validexia.audit.application.AuditLogService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Audit Log endpoints (M3.16): {@code GET /api/v1/audit-log} (paginated, server-filtered), {@code
 * GET /api/v1/audit-log/{id}} (safe detail), and {@code POST /api/v1/audit-log/verify} (explicit,
 * read-only chain verification). Read-only integration over the persisted audit backend — there is
 * no create, edit, delete, repair, or rehash endpoint. Everything is scoped to the caller's
 * per-request tenant ({@code X-Tenant-Id}, verified by the authentication filter) and restricted to
 * tenant owners/admins; the tenant is never accepted from parameters, so no caller can read or
 * verify another tenant's chain. Filters are validated server-side and invalid values are rejected
 * with {@code {code, message}}, never silently ignored. Free-text search is intentionally not
 * offered: structured filters only, so no unbounded scan of the chain is exposed.
 */
@RestController
@RequestMapping("/api/v1/audit-log")
public class AuditLogController {

  private static final Set<String> MANAGER_ROLES = Set.of("owner", "admin");

  private final AuditLogService auditLog;

  public AuditLogController(AuditLogService auditLog) {
    this.auditLog = auditLog;
  }

  @GetMapping
  public AuditLogData.EventPage list(
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @RequestParam(value = "actorId", required = false) @Nullable String actorId,
      @RequestParam(value = "actorType", required = false) @Nullable String actorType,
      @RequestParam(value = "action", required = false) @Nullable String action,
      @RequestParam(value = "entityType", required = false) @Nullable String entityType,
      @RequestParam(value = "entityId", required = false) @Nullable String entityId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    return auditLog.list(
        requireManagerTenant(context),
        context.userId(),
        new AuditLogData.Filters(
            parseInstant("from", from),
            parseInstant("to", to),
            actorId,
            actorType,
            action,
            entityType,
            entityId),
        limit,
        offset);
  }

  @GetMapping("/{id}")
  public AuditLogData.EventDetail detail(@PathVariable String id) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireManagerTenant(context);
    UUID eventId;
    try {
      eventId = UUID.fromString(id.trim());
    } catch (IllegalArgumentException e) {
      throw ApiException.validation("id must be a UUID");
    }
    return auditLog.detail(tenantId, context.userId(), eventId);
  }

  @PostMapping("/verify")
  public AuditLogData.Verification verify() {
    RequestContext.Context context = RequestContext.require();
    return auditLog.verify(requireManagerTenant(context), context.userId());
  }

  /** ISO-8601 instant with offset (e.g. 2026-12-01T00:00:00Z); boundaries are UTC half-open. */
  private static @Nullable Instant parseInstant(String name, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value.trim()).toInstant();
    } catch (DateTimeParseException e) {
      throw ApiException.validation(
          name + " must be an ISO-8601 timestamp with offset, e.g. 2026-12-01T00:00:00Z");
    }
  }

  private static UUID requireManagerTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for audit log endpoints");
    }
    if (context.tenantRole() == null || !MANAGER_ROLES.contains(context.tenantRole())) {
      throw ApiException.forbidden(
          "FORBIDDEN", "Tenant owner or admin role is required for audit log endpoints");
    }
    return context.tenantId();
  }
}
