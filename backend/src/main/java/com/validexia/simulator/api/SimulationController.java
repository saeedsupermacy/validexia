package com.validexia.simulator.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioTypeInfo;
import com.validexia.simulator.application.SimulationData.Targets;
import com.validexia.simulator.application.SimulationService;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Risk Flight Simulator endpoints (M3.10): hypothetical single-change previews over the tenant's
 * confirmed/active records. {@code POST /preview} is a computation, not a mutation: it persists
 * nothing, writes no audit event and starts no job. Scoped to the caller's per-request tenant; a
 * target id from another tenant is simply not found. There are no save, apply, approve, revoke or
 * execute endpoints.
 */
@RestController
@RequestMapping("/api/v1/risk-simulator")
public class SimulationController {

  private final SimulationService simulator;

  public SimulationController(SimulationService simulator) {
    this.simulator = simulator;
  }

  /**
   * Preview request. All components are nullable at the wire level and validated by the service:
   * {@code scenarioType} must name a known scenario, {@code targetId} is required, and {@code
   * newMateriality} is required (from the stored vocabulary) only for MATERIALITY_CHANGED and
   * rejected for every other scenario.
   */
  public record PreviewRequest(
      @Nullable String scenarioType, @Nullable UUID targetId, @Nullable String newMateriality) {}

  @GetMapping("/scenario-types")
  public List<ScenarioTypeInfo> scenarioTypes() {
    RequestContext.Context context = RequestContext.require();
    requireTenant(context);
    return simulator.scenarioTypes();
  }

  @GetMapping("/targets")
  public Targets targets(@RequestParam(required = false) @Nullable String scenarioType) {
    RequestContext.Context context = RequestContext.require();
    return simulator.targets(requireTenant(context), context.userId(), scenarioType);
  }

  @PostMapping("/preview")
  public Result preview(@RequestBody PreviewRequest request) {
    RequestContext.Context context = RequestContext.require();
    return simulator.preview(
        requireTenant(context),
        context.userId(),
        request.scenarioType(),
        request.targetId(),
        request.newMateriality());
  }

  /**
   * Comparison request (M3.17): 2–4 scenario selections of the same shape as {@link
   * PreviewRequest}. No tenant is accepted from the client — the tenant comes from the
   * authenticated request context — and no other parameters exist. Malformed selections (unknown
   * type, missing target, materiality where the scenario takes none, exact duplicates, fewer than 2
   * or more than 4 scenarios) are rejected whole; a scenario the engine refuses is reported as
   * refused inside the comparison.
   */
  public record CompareRequest(@Nullable List<@Nullable PreviewRequest> scenarios) {}

  @PostMapping("/compare")
  public Comparison compare(@RequestBody CompareRequest request) {
    RequestContext.Context context = RequestContext.require();
    List<SimulationService.ScenarioSelection> selections =
        request.scenarios() == null
            ? null
            : request.scenarios().stream()
                .map(
                    scenario ->
                        scenario == null
                            ? null
                            : new SimulationService.ScenarioSelection(
                                scenario.scenarioType(),
                                scenario.targetId(),
                                scenario.newMateriality()))
                .toList();
    return simulator.compare(requireTenant(context), context.userId(), selections);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for risk simulator endpoints");
    }
    return context.tenantId();
  }
}
