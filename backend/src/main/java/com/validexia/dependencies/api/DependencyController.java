package com.validexia.dependencies.api;

import com.validexia.dependencies.application.DependencyData.Detail;
import com.validexia.dependencies.application.DependencyData.Filters;
import com.validexia.dependencies.application.DependencyData.Overview;
import com.validexia.dependencies.application.DependencyService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Vendor Dependency Intelligence endpoints (M3.6): read-only projection of the tenant's recorded
 * arrangement, vendor, access-grant and internal-system relationships. Scoped to the caller's
 * per-request tenant; an entity id from another tenant is simply not found. There are no mutation
 * endpoints and no computed risk score — relationships, statuses and recorded determinations only.
 */
@RestController
@RequestMapping("/api/v1/dependencies")
public class DependencyController {

  private static final Set<String> STATUSES =
      Set.of("Active", "Suspended", "Revoked", "Ended", "Unverified", "Confirmed", "Rejected");
  private static final Set<String> PRIVILEGE_LEVELS = Set.of("Read", "Write", "Admin");
  private static final Set<String> ACCESS_METHODS =
      Set.of("Direct Login", "API", "Network", "File Exchange");
  private static final int MAX_LIMIT = 500;

  private final DependencyService dependencies;

  public DependencyController(DependencyService dependencies) {
    this.dependencies = dependencies;
  }

  @GetMapping("/overview")
  public Overview overview(
      @RequestParam(required = false) @Nullable UUID vendorId,
      @RequestParam(required = false) @Nullable UUID arrangementId,
      @RequestParam(required = false) @Nullable UUID systemId,
      @RequestParam(required = false) @Nullable String status,
      @RequestParam(required = false) @Nullable String privilegeLevel,
      @RequestParam(required = false) @Nullable String accessMethod,
      @RequestParam(defaultValue = "100") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (status != null && !STATUSES.contains(status)) {
      throw ApiException.validation(
          "status must be one of Active, Suspended, Revoked, Ended, Unverified, Confirmed,"
              + " Rejected");
    }
    if (privilegeLevel != null && !PRIVILEGE_LEVELS.contains(privilegeLevel)) {
      throw ApiException.validation("privilegeLevel must be one of Read, Write, Admin");
    }
    if (accessMethod != null && !ACCESS_METHODS.contains(accessMethod)) {
      throw ApiException.validation(
          "accessMethod must be one of Direct Login, API, Network, File Exchange");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw ApiException.validation("limit must be between 1 and " + MAX_LIMIT);
    }
    if (offset < 0) {
      throw ApiException.validation("offset must not be negative");
    }
    return dependencies.overview(
        tenantId,
        context.userId(),
        new Filters(
            vendorId,
            arrangementId,
            systemId,
            status,
            privilegeLevel,
            accessMethod,
            limit,
            offset));
  }

  @GetMapping("/vendors/{vendorId}")
  public Detail vendorDetail(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    return dependencies.vendorDetail(requireTenant(context), context.userId(), vendorId);
  }

  @GetMapping("/arrangements/{arrangementId}")
  public Detail arrangementDetail(@PathVariable UUID arrangementId) {
    RequestContext.Context context = RequestContext.require();
    return dependencies.arrangementDetail(requireTenant(context), context.userId(), arrangementId);
  }

  @GetMapping("/systems/{systemId}")
  public Detail systemDetail(@PathVariable UUID systemId) {
    RequestContext.Context context = RequestContext.require();
    return dependencies.systemDetail(requireTenant(context), context.userId(), systemId);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for dependency endpoints");
    }
    return context.tenantId();
  }
}
