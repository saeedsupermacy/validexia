package com.validexia.simulator.application;

import com.validexia.access.application.AccessService;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.fourthparties.application.FourthPartyService;
import com.validexia.platform.errors.ApiException;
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
import java.util.Arrays;
import java.util.List;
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
    ScenarioType type = parseScenarioType(scenarioType);
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    if (type.requiresMateriality()) {
      if (newMateriality == null || !SimulationData.MATERIALITY_OPTIONS.contains(newMateriality)) {
        throw ApiException.validation(
            "newMateriality must be one of Material, Not Material for MATERIALITY_CHANGED");
      }
    } else if (newMateriality != null) {
      throw ApiException.validation(
          "newMateriality is only accepted for MATERIALITY_CHANGED, not for " + type.name());
    }
    try {
      return engine.simulate(
          snapshot(tenantId, userId), type, targetId, newMateriality, Instant.now());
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
