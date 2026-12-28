package com.validexia.riskacceptance.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.riskacceptance.application.RiskAcceptanceData.Acceptance;
import com.validexia.riskacceptance.application.RiskAcceptanceService;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Risk acceptance lifecycle endpoints (V40, M3.44), scoped to the caller's verified tenant ({@code
 * X-Tenant-Id}). Any active member requests; an independent owner/admin approves/rejects/revokes.
 * Expired approvals surface as EXPIRED with {@code requiresDecision} — never silently valid.
 * Acceptance never changes the target plan/event/finding.
 */
@RestController
@RequestMapping("/api/v1/risk-acceptances")
public class RiskAcceptanceController {

  public record CreateRequest(
      @Nullable String targetType,
      @Nullable UUID targetId,
      @Nullable String rationale,
      @Nullable String compensatingControls,
      @Nullable String expiresOn,
      @Nullable UUID supersedesId) {}

  public record ReasonRequest(@Nullable String reason) {}

  private final RiskAcceptanceService acceptances;

  public RiskAcceptanceController(RiskAcceptanceService acceptances) {
    this.acceptances = acceptances;
  }

  @GetMapping
  public List<Acceptance> list(
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "targetId", required = false) @Nullable UUID targetId,
      @RequestParam(value = "status", required = false) @Nullable String status) {
    RequestContext.Context context = RequestContext.require();
    return acceptances.list(
        requireTenant(context),
        context.userId(),
        blankToNull(targetType),
        targetId,
        blankToNull(status));
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public Acceptance create(@RequestBody CreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    return acceptances.createRequest(
        requireTenant(context),
        context.userId(),
        request.targetType(),
        request.targetId(),
        request.rationale(),
        request.compensatingControls(),
        parseDate(request.expiresOn()),
        request.supersedesId());
  }

  @PostMapping("/{acceptanceId}/approve")
  public Acceptance approve(@PathVariable UUID acceptanceId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return acceptances.decide(
        requireTenant(context), context.userId(), acceptanceId, true, request.reason());
  }

  @PostMapping("/{acceptanceId}/reject")
  public Acceptance reject(@PathVariable UUID acceptanceId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return acceptances.decide(
        requireTenant(context), context.userId(), acceptanceId, false, request.reason());
  }

  @PostMapping("/{acceptanceId}/revoke")
  public Acceptance revoke(@PathVariable UUID acceptanceId, @RequestBody ReasonRequest request) {
    RequestContext.Context context = RequestContext.require();
    return acceptances.revoke(
        requireTenant(context), context.userId(), acceptanceId, request.reason());
  }

  private static @Nullable LocalDate parseDate(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw ApiException.validation("expiresOn must be an ISO date (yyyy-MM-dd)");
    }
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for risk acceptance endpoints");
    }
    return context.tenantId();
  }
}
