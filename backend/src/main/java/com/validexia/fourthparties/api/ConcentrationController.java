package com.validexia.fourthparties.api;

import com.validexia.fourthparties.application.ConcentrationData.Entries;
import com.validexia.fourthparties.application.ConcentrationData.Filters;
import com.validexia.fourthparties.application.ConcentrationData.Impact;
import com.validexia.fourthparties.application.ConcentrationData.Overview;
import com.validexia.fourthparties.application.ConcentrationService;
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
 * Fourth-Party Dependency Impact &amp; Concentration endpoints (M3.8): read-only projection of the
 * tenant's confirmed fourth-party relationships and arrangement associations. Scoped to the
 * caller's per-request tenant; an id from another tenant is simply not found. There are no mutation
 * endpoints, no audit writes and no computed risk score — distinct confirmed counts, stored
 * materiality and recorded provenance only. The materiality distribution is served inside the
 * overview (and per entry) rather than as a separate endpoint.
 */
@RestController
@RequestMapping("/api/v1/fourth-party-concentration")
public class ConcentrationController {

  private static final Set<String> PARTY_TYPES =
      Set.of(
          "SUBPROCESSOR",
          "DATA_PROCESSOR",
          "CLOUD_INFRASTRUCTURE_PROVIDER",
          "SAAS_TECHNOLOGY_PROVIDER",
          "PROFESSIONAL_SERVICES_PROVIDER",
          "OTHER");
  private static final Set<String> MATERIALITIES = Set.of("Material", "Not Material", "Unknown");
  private static final Set<String> SORTS =
      Set.of("most_connected", "arrangements_desc", "name_asc");
  private static final int MAX_LIMIT = 500;

  private final ConcentrationService concentration;

  public ConcentrationController(ConcentrationService concentration) {
    this.concentration = concentration;
  }

  @GetMapping("/overview")
  public Overview overview() {
    RequestContext.Context context = RequestContext.require();
    return concentration.overview(requireTenant(context), context.userId());
  }

  @GetMapping("/entries")
  public Entries entries(
      @RequestParam(required = false) @Nullable String partyType,
      @RequestParam(required = false) @Nullable String materiality,
      @RequestParam(defaultValue = "most_connected") String sort,
      @RequestParam(defaultValue = "50") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (partyType != null && !PARTY_TYPES.contains(partyType)) {
      throw ApiException.validation("partyType is not a known fourth-party type");
    }
    if (materiality != null && !MATERIALITIES.contains(materiality)) {
      throw ApiException.validation("materiality must be one of Material, Not Material, Unknown");
    }
    if (!SORTS.contains(sort)) {
      throw ApiException.validation(
          "sort must be one of most_connected, arrangements_desc," + " name_asc");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw ApiException.validation("limit must be between 1 and " + MAX_LIMIT);
    }
    if (offset < 0) {
      throw ApiException.validation("offset must not be negative");
    }
    return concentration.entries(
        tenantId, context.userId(), new Filters(partyType, materiality, sort, limit, offset));
  }

  @GetMapping("/{fourthPartyId}/impact")
  public Impact impact(@PathVariable UUID fourthPartyId) {
    RequestContext.Context context = RequestContext.require();
    return concentration.impact(requireTenant(context), context.userId(), fourthPartyId);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for concentration endpoints");
    }
    return context.tenantId();
  }
}
