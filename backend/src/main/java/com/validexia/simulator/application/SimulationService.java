package com.validexia.simulator.application;

import com.validexia.access.application.AccessService;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.fourthparties.application.FourthPartyService;
import com.validexia.platform.errors.ApiException;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.ComparisonData.Refusal;
import com.validexia.simulator.application.ComparisonData.ScenarioOutcome;
import com.validexia.simulator.application.ComparisonData.ScenarioSpec;
import com.validexia.simulator.application.SimulationData.BoundsExceededException;
import com.validexia.simulator.application.SimulationData.InvalidScenarioException;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioType;
import com.validexia.simulator.application.SimulationData.ScenarioTypeInfo;
import com.validexia.simulator.application.SimulationData.Snapshot;
import com.validexia.simulator.application.SimulationData.TargetIneligibleException;
import com.validexia.simulator.application.SimulationData.TargetNotFoundException;
import com.validexia.simulator.application.SimulationData.Targets;
import com.validexia.vendors.application.VendorService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Risk Flight Simulator service (M3.10): loads one tenant snapshot through the existing
 * tenant-guarded bulk reads (the M3.8 concentration snapshot pattern) and hands it to the pure
 * {@link SimulationEngine}. Read-only end to end: this service calls no mutating method on any
 * module, writes no audit event and persists no scenario. Client-supplied records are never
 * accepted as authoritative — the only inputs are the scenario type, a target id validated against
 * the tenant snapshot, and a materiality value from the stored vocabulary.
 *
 * <p>Evidence-link bulk reads are deliberately not loaded: evidence presence does not change
 * eligibility or propagation, and the result states that limitation instead of paying for unused
 * queries.
 */
@Service
public class SimulationService {

  private final VendorService vendors;
  private final ArrangementService arrangements;
  private final AccessService access;
  private final FourthPartyService fourthParties;
  private final SimulationEngine engine = new SimulationEngine();
  private final ScenarioComparison comparison = new ScenarioComparison();

  /** One scenario selection as received on the wire; validated before any snapshot load. */
  public record ScenarioSelection(
      @Nullable String scenarioType, @Nullable UUID targetId, @Nullable String newMateriality) {}

  public SimulationService(
      VendorService vendors,
      ArrangementService arrangements,
      AccessService access,
      FourthPartyService fourthParties) {
    this.vendors = vendors;
    this.arrangements = arrangements;
    this.access = access;
    this.fourthParties = fourthParties;
  }

  /** The four scenario types with their target kinds and materiality options. */
  public List<ScenarioTypeInfo> scenarioTypes() {
    return Arrays.stream(ScenarioType.values())
        .map(
            type ->
                new ScenarioTypeInfo(
                    type.name(),
                    type.label(),
                    type.description(),
                    type.targetType(),
                    type.requiresMateriality(),
                    type.requiresMateriality() ? SimulationData.MATERIALITY_OPTIONS : List.of()))
        .toList();
  }

  /** Eligible targets for one scenario in this tenant, bounded with an explicit total. */
  public Targets targets(UUID tenantId, UUID userId, @Nullable String scenarioType) {
    ScenarioType type = parseScenarioType(scenarioType);
    return engine.targets(snapshot(tenantId, userId), type);
  }

  /**
   * One hypothetical preview. Request-shape validation happens before the snapshot load; target
   * existence, eligibility and bounds are decided by the engine over the tenant snapshot, so a
   * target id from another tenant is simply not found and discloses nothing.
   */
  public Result preview(
      UUID tenantId,
      UUID userId,
      @Nullable String scenarioType,
      @Nullable UUID targetId,
      @Nullable String newMateriality) {
    ScenarioSpec spec = validateSpec(new ScenarioSelection(scenarioType, targetId, newMateriality));
    try {
      return engine.simulate(
          snapshot(tenantId, userId),
          spec.scenarioType(),
          spec.targetId(),
          spec.newMateriality(),
          Instant.now());
    } catch (TargetNotFoundException e) {
      throw new ApiException(HttpStatus.NOT_FOUND, "TARGET_NOT_FOUND", message(e));
    } catch (TargetIneligibleException e) {
      throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TARGET_INELIGIBLE", message(e));
    } catch (InvalidScenarioException e) {
      throw ApiException.validation(message(e));
    } catch (BoundsExceededException e) {
      throw new ApiException(
          HttpStatus.UNPROCESSABLE_ENTITY, "SIMULATION_BOUNDS_EXCEEDED", message(e));
    }
  }

  /**
   * One comparison of 2–4 scenarios (M3.17). Request shape — count, supported types, required
   * targets, materiality only where the scenario takes it, and no exact duplicates — is validated
   * before the snapshot load and rejected whole with an explicit error; there are no silent
   * defaults. The tenant snapshot is then loaded once and each scenario runs sequentially through
   * the same engine over that one immutable snapshot, so every scenario sees exactly the same
   * loaded records. A scenario the engine refuses (target not found in this tenant, ineligible,
   * bounds exceeded, or a materiality equal to the stored value) is reported as refused inside the
   * comparison while the others complete; it is never rendered as zero or unaffected. Nothing is
   * persisted and no audit event is written.
   */
  public Comparison compare(
      UUID tenantId, UUID userId, @Nullable List<@Nullable ScenarioSelection> selections) {
    if (selections == null
        || selections.size() < ComparisonData.MIN_SCENARIOS
        || selections.size() > ComparisonData.MAX_SCENARIOS) {
      throw ApiException.validation(
          "scenarios must contain between "
              + ComparisonData.MIN_SCENARIOS
              + " and "
              + ComparisonData.MAX_SCENARIOS
              + " scenarios");
    }
    List<ScenarioSpec> specs = new ArrayList<>();
    Set<ScenarioSpec> seen = new HashSet<>();
    for (int i = 0; i < selections.size(); i++) {
      ScenarioSelection selection = selections.get(i);
      if (selection == null) {
        throw ApiException.validation("scenarios[" + i + "] must not be null");
      }
      ScenarioSpec spec;
      try {
        spec = validateSpec(selection);
      } catch (ApiException e) {
        throw ApiException.validation("scenarios[" + i + "]: " + e.getMessage());
      }
      if (!seen.add(spec)) {
        throw ApiException.validation(
            "scenarios["
                + i
                + "] duplicates an earlier scenario (same scenarioType, targetId and"
                + " newMateriality); choose a distinct target or parameter");
      }
      specs.add(spec);
    }
    Snapshot snapshot = snapshot(tenantId, userId);
    Instant generatedAt = Instant.now();
    List<ScenarioOutcome> outcomes = new ArrayList<>();
    for (ScenarioSpec spec : specs) {
      try {
        outcomes.add(
            new ScenarioOutcome(
                spec,
                engine.simulate(
                    snapshot,
                    spec.scenarioType(),
                    spec.targetId(),
                    spec.newMateriality(),
                    generatedAt),
                null));
      } catch (TargetNotFoundException e) {
        outcomes.add(new ScenarioOutcome(spec, null, new Refusal("TARGET_NOT_FOUND", message(e))));
      } catch (TargetIneligibleException e) {
        outcomes.add(new ScenarioOutcome(spec, null, new Refusal("TARGET_INELIGIBLE", message(e))));
      } catch (InvalidScenarioException e) {
        outcomes.add(new ScenarioOutcome(spec, null, new Refusal("VALIDATION_FAILED", message(e))));
      } catch (BoundsExceededException e) {
        outcomes.add(
            new ScenarioOutcome(spec, null, new Refusal("SIMULATION_BOUNDS_EXCEEDED", message(e))));
      }
    }
    return comparison.compare(outcomes, UUID.randomUUID(), generatedAt, snapshot.totalRecords());
  }

  /** Shape validation shared by preview and comparison; no silent defaults. */
  private static ScenarioSpec validateSpec(ScenarioSelection selection) {
    ScenarioType type = parseScenarioType(selection.scenarioType());
    if (selection.targetId() == null) {
      throw ApiException.validation("targetId is required");
    }
    if (type.requiresMateriality()) {
      if (selection.newMateriality() == null
          || !SimulationData.MATERIALITY_OPTIONS.contains(selection.newMateriality())) {
        throw ApiException.validation(
            "newMateriality must be one of Material, Not Material for MATERIALITY_CHANGED");
      }
    } else if (selection.newMateriality() != null) {
      throw ApiException.validation(
          "newMateriality is only accepted for MATERIALITY_CHANGED, not for " + type.name());
    }
    return new ScenarioSpec(type, selection.targetId(), selection.newMateriality());
  }

  private static String message(RuntimeException e) {
    String message = e.getMessage();
    return message == null ? "simulation preview refused" : message;
  }

  private static ScenarioType parseScenarioType(@Nullable String scenarioType) {
    if (scenarioType != null) {
      for (ScenarioType type : ScenarioType.values()) {
        if (type.name().equals(scenarioType)) {
          return type;
        }
      }
    }
    throw ApiException.validation(
        "scenarioType must be one of VENDOR_UNAVAILABLE, FOURTH_PARTY_UNAVAILABLE, GRANT_REVOKED,"
            + " MATERIALITY_CHANGED");
  }

  /** One consistent read of the source modules via their tenant-guarded bulk reads. */
  private Snapshot snapshot(UUID tenantId, UUID userId) {
    return new Snapshot(
        vendors.listVendors(tenantId, userId),
        vendors.listAllDependentSystems(tenantId, userId),
        arrangements.listArrangements(tenantId, userId),
        access.listSystemRecords(tenantId, userId),
        access.listGrants(tenantId, userId, null, null, null, null),
        fourthParties.listAllFourthParties(tenantId, userId),
        fourthParties.listAllVendorRelationships(tenantId, userId),
        fourthParties.listAllArrangementAssociations(tenantId, userId));
  }
}
