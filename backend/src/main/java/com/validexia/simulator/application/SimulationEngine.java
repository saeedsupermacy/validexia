package com.validexia.simulator.application;

import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.fourthparties.application.FourthPartyData.ArrangementAssociation;
import com.validexia.fourthparties.application.FourthPartyData.Entity;
import com.validexia.fourthparties.application.FourthPartyData.VendorRelationship;
import com.validexia.simulator.application.SimulationData.BeforeAfter;
import com.validexia.simulator.application.SimulationData.BoundsExceededException;
import com.validexia.simulator.application.SimulationData.Completeness;
import com.validexia.simulator.application.SimulationData.Counts;
import com.validexia.simulator.application.SimulationData.Effect;
import com.validexia.simulator.application.SimulationData.Excluded;
import com.validexia.simulator.application.SimulationData.InvalidScenarioException;
import com.validexia.simulator.application.SimulationData.MaterialityCount;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioType;
import com.validexia.simulator.application.SimulationData.Snapshot;
import com.validexia.simulator.application.SimulationData.Target;
import com.validexia.simulator.application.SimulationData.TargetIneligibleException;
import com.validexia.simulator.application.SimulationData.TargetNotFoundException;
import com.validexia.simulator.application.SimulationData.Targets;
import com.validexia.vendors.application.VendorData;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The pure simulation engine (M3.10): snapshot records in, hypothetical preview out. No Spring, no
 * database, no clock of its own (the caller passes the timestamp), no writes of any kind, and no
 * external calls. Output is deterministic: source lists are sorted by id before use and effects are
 * sorted by record type then record id, so input row order never changes the result.
 *
 * <p>Propagation follows recorded relationships only. A vendor shown as hypothetically unavailable
 * takes its eligible relationships, its Active arrangements (arrangement-vendor context) and its
 * Active+Confirmed grants (vendor-system access context) out of the hypothetical starting state;
 * downstream, the eligible associations behind those relationships leave with them, systems lose
 * that vendor's recorded access context (the system itself is never shown as unavailable), and
 * fourth parties lose that confirmed vendor path. A fourth party shown as hypothetically
 * unavailable takes its eligible relationships and their eligible associations; vendors and
 * arrangements lose that confirmed path, and vendor system access context is explicitly unchanged
 * because no fourth-party-to-system relationship is recorded. A grant shown as hypothetically
 * revoked removes that vendor-to-system access context unless another Active+Confirmed grant from
 * the same vendor to the same system keeps the pair in place, which the result then says. A
 * materiality change restates the arrangement's stored determination and the context of its
 * eligible associations, with before/after counts over all of the tenant's arrangements.
 *
 * <p>Bounds are explicit: a snapshot over {@link #MAX_SNAPSHOT_RECORDS} records or a preview over
 * {@link #MAX_EFFECTS} effects is refused with {@link BoundsExceededException} rather than
 * truncated into a partial result.
 */
public final class SimulationEngine {

  public static final long MAX_SNAPSHOT_RECORDS = 10_000;
  public static final int MAX_EFFECTS = 2_000;
  public static final int MAX_TARGETS = 500;

  private static final String HYPOTHETICAL_STATEMENT =
      "Hypothetical preview only — nothing was changed. No record was created, updated, revoked"
          + " or deleted, and no audit event was written. The counts below describe recorded"
          + " confirmed/active records under one hypothetical change.";

  private static final Comparator<Effect> EFFECT_ORDER =
      Comparator.comparing(Effect::recordType)
          .thenComparing(effect -> effect.recordId().toString());

  /** Eligible targets for a scenario, name-ordered and bounded with an explicit total. */
  public Targets targets(Snapshot snapshot, ScenarioType scenarioType) {
    Analysis analysis = analyze(snapshot);
    List<Target> eligible = new ArrayList<>();
    switch (scenarioType) {
      case VENDOR_UNAVAILABLE -> {
        for (VendorData vendor : analysis.vendors()) {
          if ("Active".equals(vendor.status())) {
            eligible.add(
                new Target(vendor.id(), vendor.name(), vendor.code() + " · Status: Active"));
          }
        }
      }
      case FOURTH_PARTY_UNAVAILABLE -> {
        for (Entity entity : analysis.entities()) {
          if ("CONFIRMED".equals(entity.status())) {
            eligible.add(
                new Target(
                    entity.id(), entity.name(), entity.partyType() + " · Status: CONFIRMED"));
          }
        }
      }
      case GRANT_REVOKED -> {
        for (GrantData grant : analysis.activeConfirmedGrants()) {
          eligible.add(
              new Target(
                  grant.id(),
                  analysis.vendorName(grant.vendorId())
                      + " -> "
                      + analysis.systemName(grant.internalSystemId()),
                  grant.privilegeLevel() + " · " + grant.accessMethod() + " · Active / Confirmed"));
        }
      }
      case MATERIALITY_CHANGED -> {
        for (ArrangementData arrangement : analysis.arrangements()) {
          eligible.add(
              new Target(
                  arrangement.id(),
                  arrangement.serviceName(),
                  analysis.vendorName(arrangement.vendorId())
                      + " · Materiality: "
                      + arrangement.materiality()
                      + " · Status: "
                      + arrangement.status()));
        }
      }
    }
    eligible.sort(
        Comparator.comparing(Target::name).thenComparing(target -> target.id().toString()));
    long total = eligible.size();
    boolean truncated = total > MAX_TARGETS;
    List<Target> bounded = truncated ? eligible.subList(0, MAX_TARGETS) : eligible;
    return new Targets(scenarioType.name(), List.copyOf(bounded), total, truncated);
  }

  /** Runs one single-change hypothetical preview over the snapshot. Pure and repeatable. */
  public Result simulate(
      Snapshot snapshot,
      ScenarioType scenarioType,
      UUID targetId,
      @Nullable String newMateriality,
      Instant generatedAt) {
    if (snapshot.totalRecords() > MAX_SNAPSHOT_RECORDS) {
      throw new BoundsExceededException(
          "simulation snapshot has "
              + snapshot.totalRecords()
              + " records, over the bound of "
              + MAX_SNAPSHOT_RECORDS
              + "; the preview is refused rather than computed over a partial snapshot");
    }
    if (scenarioType.requiresMateriality()) {
      if (newMateriality == null || !SimulationData.MATERIALITY_OPTIONS.contains(newMateriality)) {
        throw new InvalidScenarioException(
            "newMateriality must be one of Material, Not Material for MATERIALITY_CHANGED");
      }
    } else if (newMateriality != null) {
      throw new InvalidScenarioException(
          "newMateriality is only accepted for MATERIALITY_CHANGED, not for "
              + scenarioType.name());
    }

    Analysis analysis = analyze(snapshot);
    Outcome outcome =
        switch (scenarioType) {
          case VENDOR_UNAVAILABLE -> vendorUnavailable(analysis, targetId);
          case FOURTH_PARTY_UNAVAILABLE -> fourthPartyUnavailable(analysis, targetId);
          case GRANT_REVOKED -> grantRevoked(analysis, targetId);
          case MATERIALITY_CHANGED -> materialityChanged(analysis, targetId, newMateriality);
        };

    List<Effect> direct = sorted(outcome.directEffects());
    List<Effect> downstream = sorted(outcome.downstreamEffects());
    if (direct.size() + downstream.size() > MAX_EFFECTS) {
      throw new BoundsExceededException(
          "simulation would list "
              + (direct.size() + downstream.size())
              + " effects, over the bound of "
              + MAX_EFFECTS
              + "; the preview is refused rather than truncated");
    }

    Counts starting = analysis.startingCounts();
    Counts unchanged = outcome.unchangedCounts();
    return new Result(
        scenarioType.name(),
        targetId,
        outcome.targetName(),
        scenarioType.requiresMateriality() ? newMateriality : null,
        HYPOTHETICAL_STATEMENT,
        generatedAt,
        assumptions(scenarioType),
        starting,
        direct,
        downstream,
        unchanged,
        beforeAfter(starting, unchanged),
        outcome.materialityBefore(),
        outcome.materialityAfter(),
        analysis.excluded(),
        completeness(analysis.excluded()),
        "Bounds: snapshot records "
            + snapshot.totalRecords()
            + " of at most "
            + MAX_SNAPSHOT_RECORDS
            + "; listed effects "
            + (direct.size() + downstream.size())
            + " of at most "
            + MAX_EFFECTS
            + ". Exceeding a bound returns an explicit error instead of a partial result.");
  }

  // --- Scenarios --------------------------------------------------------------

  private record Outcome(
      String targetName,
      List<Effect> directEffects,
      List<Effect> downstreamEffects,
      Counts unchangedCounts,
      List<MaterialityCount> materialityBefore,
      List<MaterialityCount> materialityAfter) {}

  private Outcome vendorUnavailable(Analysis analysis, UUID vendorId) {
    VendorData vendor = analysis.vendorsById().get(vendorId);
    if (vendor == null) {
      throw new TargetNotFoundException("simulation target not found in tenant");
    }
    if (!"Active".equals(vendor.status())) {
      throw new TargetIneligibleException(
          "vendor is not Active (status: "
              + vendor.status()
              + "); only an Active vendor can be simulated as unavailable");
    }
    List<VendorRelationship> removedRelationships =
        analysis.eligibleRelationships().stream()
            .filter(relationship -> relationship.vendorId().equals(vendorId))
            .toList();
    Set<UUID> removedRelationshipIds = ids(removedRelationships, VendorRelationship::id);
    List<ArrangementAssociation> removedAssociations =
        analysis.eligibleAssociations().stream()
            .filter(
                association -> removedRelationshipIds.contains(association.vendorFourthPartyId()))
            .toList();
    List<GrantData> removedGrants =
        analysis.activeConfirmedGrants().stream()
            .filter(grant -> grant.vendorId().equals(vendorId))
            .toList();

    List<Effect> direct = new ArrayList<>();
    direct.add(
        new Effect(
            "VENDOR",
            vendor.id(),
            vendor.name(),
            "Active",
            "Hypothetically unavailable",
            "The vendor itself is the hypothetical change; every effect below follows from"
                + " recorded confirmed/active records that reference it.",
            "vendor:" + vendor.id()));
    for (VendorRelationship relationship : removedRelationships) {
      direct.add(
          new Effect(
              "VENDOR_RELATIONSHIP",
              relationship.id(),
              relationship.vendorName() + " / " + relationship.fourthPartyName(),
              "CONFIRMED",
              "Hypothetically removed (vendor unavailable)",
              "Confirmed relationship between this vendor and fourth party "
                  + relationship.fourthPartyName()
                  + " would leave the starting state with the vendor.",
              "vendor:"
                  + vendorId
                  + " -> relationship:"
                  + relationship.id()
                  + " -> fourth-party:"
                  + relationship.fourthPartyId()));
    }
    for (ArrangementData arrangement : analysis.arrangements()) {
      if (arrangement.vendorId().equals(vendorId) && "Active".equals(arrangement.status())) {
        direct.add(
            new Effect(
                "ARRANGEMENT",
                arrangement.id(),
                arrangement.serviceName(),
                "Active arrangement (materiality: " + arrangement.materiality() + ")",
                "Arrangement vendor hypothetically unavailable",
                "Arrangement-vendor context: this Active arrangement is recorded with the"
                    + " vendor. The arrangement record itself is unchanged in the preview.",
                "vendor:" + vendorId + " -> arrangement:" + arrangement.id()));
      }
    }
    for (GrantData grant : removedGrants) {
      direct.add(
          new Effect(
              "ACCESS_GRANT",
              grant.id(),
              vendor.name() + " -> " + analysis.systemName(grant.internalSystemId()),
              "Active / Confirmed",
              "Hypothetically removed (vendor unavailable)",
              "Recorded vendor-to-system access context ("
                  + grant.privilegeLevel()
                  + ", "
                  + grant.accessMethod()
                  + ") would leave the starting state with the vendor.",
              "vendor:"
                  + vendorId
                  + " -> grant:"
                  + grant.id()
                  + " -> system:"
                  + grant.internalSystemId()));
    }

    List<Effect> downstream = new ArrayList<>();
    for (ArrangementAssociation association : removedAssociations) {
      downstream.add(
          associationRemovedEffect(
              association,
              "vendor:"
                  + vendorId
                  + " -> relationship:"
                  + association.vendorFourthPartyId()
                  + " -> association:"
                  + association.id()
                  + " -> arrangement:"
                  + association.arrangementId(),
              "Confirmed association of arrangement "
                  + association.arrangementServiceName()
                  + " to fourth party "
                  + association.fourthPartyName()
                  + " would leave the starting state because its parent relationship would."));
    }
    // Systems losing this vendor's recorded access context (one effect per system).
    Map<UUID, List<GrantData>> grantsBySystem = new TreeMap<>();
    for (GrantData grant : removedGrants) {
      grantsBySystem.computeIfAbsent(grant.internalSystemId(), key -> new ArrayList<>()).add(grant);
    }
    for (Map.Entry<UUID, List<GrantData>> entry : grantsBySystem.entrySet()) {
      UUID systemId = entry.getKey();
      long otherVendorGrants =
          analysis.activeConfirmedGrants().stream()
              .filter(grant -> grant.internalSystemId().equals(systemId))
              .filter(grant -> !grant.vendorId().equals(vendorId))
              .count();
      downstream.add(
          new Effect(
              "INTERNAL_SYSTEM",
              systemId,
              analysis.systemName(systemId),
              "Recorded access context from vendor " + vendor.name(),
              "That vendor's access context hypothetically removed",
              "Access-context-removed only: the system itself is not shown as unavailable."
                  + (otherVendorGrants > 0
                      ? " "
                          + otherVendorGrants
                          + " Active+Confirmed grant(s) from other vendors"
                          + " to this system remain in the hypothetical state."
                      : " No other Active+Confirmed grant to this system remains in the"
                          + " hypothetical state."),
              "vendor:"
                  + vendorId
                  + " -> grant:"
                  + entry.getValue().get(0).id()
                  + " -> system:"
                  + systemId));
    }
    // Fourth parties losing this confirmed vendor path (one effect per fourth party).
    Map<UUID, List<VendorRelationship>> removedByFourthParty = new TreeMap<>();
    for (VendorRelationship relationship : removedRelationships) {
      removedByFourthParty
          .computeIfAbsent(relationship.fourthPartyId(), key -> new ArrayList<>())
          .add(relationship);
    }
    for (Map.Entry<UUID, List<VendorRelationship>> entry : removedByFourthParty.entrySet()) {
      UUID fourthPartyId = entry.getKey();
      long remaining =
          analysis.eligibleRelationships().stream()
              .filter(relationship -> relationship.fourthPartyId().equals(fourthPartyId))
              .filter(relationship -> !relationship.vendorId().equals(vendorId))
              .count();
      downstream.add(
          new Effect(
              "FOURTH_PARTY",
              fourthPartyId,
              entry.getValue().get(0).fourthPartyName(),
              "Confirmed relationship with vendor " + vendor.name(),
              remaining > 0
                  ? "Confirmed path via this vendor hypothetically removed; "
                      + remaining
                      + " other confirmed vendor relationship(s) remain"
                  : "No confirmed vendor relationship remains in the hypothetical state",
              "The fourth party record itself is unchanged in the preview; only its confirmed"
                  + " path through this vendor is removed.",
              "vendor:"
                  + vendorId
                  + " -> relationship:"
                  + entry.getValue().get(0).id()
                  + " -> fourth-party:"
                  + fourthPartyId));
    }

    Counts unchanged =
        referencedCounts(
            analysis,
            analysis.eligibleRelationships().stream()
                .filter(relationship -> !relationship.vendorId().equals(vendorId))
                .toList(),
            analysis.eligibleAssociations().stream()
                .filter(
                    association ->
                        !removedRelationshipIds.contains(association.vendorFourthPartyId()))
                .toList(),
            analysis.activeConfirmedGrants().stream()
                .filter(grant -> !grant.vendorId().equals(vendorId))
                .toList());
    return new Outcome(vendor.name(), direct, downstream, unchanged, List.of(), List.of());
  }

  private Outcome fourthPartyUnavailable(Analysis analysis, UUID fourthPartyId) {
    Entity entity = analysis.entitiesById().get(fourthPartyId);
    if (entity == null) {
      throw new TargetNotFoundException("simulation target not found in tenant");
    }
    if (!"CONFIRMED".equals(entity.status())) {
      throw new TargetIneligibleException(
          "fourth party is not CONFIRMED (status: "
              + entity.status()
              + "); only a CONFIRMED fourth party can be simulated as unavailable");
    }
    List<VendorRelationship> removedRelationships =
        analysis.eligibleRelationships().stream()
            .filter(relationship -> relationship.fourthPartyId().equals(fourthPartyId))
            .toList();
    Set<UUID> removedRelationshipIds = ids(removedRelationships, VendorRelationship::id);
    List<ArrangementAssociation> removedAssociations =
        analysis.eligibleAssociations().stream()
            .filter(
                association -> removedRelationshipIds.contains(association.vendorFourthPartyId()))
            .toList();

    List<Effect> direct = new ArrayList<>();
    direct.add(
        new Effect(
            "FOURTH_PARTY",
            entity.id(),
            entity.name(),
            "CONFIRMED",
            "Hypothetically unavailable",
            "The fourth party itself is the hypothetical change. Vendor system access context is"
                + " unchanged: no fourth-party-to-system relationship is recorded.",
            "fourth-party:" + entity.id()));
    for (VendorRelationship relationship : removedRelationships) {
      direct.add(
          new Effect(
              "VENDOR_RELATIONSHIP",
              relationship.id(),
              relationship.vendorName() + " / " + relationship.fourthPartyName(),
              "CONFIRMED",
              "Hypothetically removed (fourth party unavailable)",
              "Confirmed relationship between vendor "
                  + relationship.vendorName()
                  + " and this fourth party would leave the starting state.",
              "fourth-party:"
                  + fourthPartyId
                  + " -> relationship:"
                  + relationship.id()
                  + " -> vendor:"
                  + relationship.vendorId()));
    }

    List<Effect> downstream = new ArrayList<>();
    for (ArrangementAssociation association : removedAssociations) {
      downstream.add(
          associationRemovedEffect(
              association,
              "fourth-party:"
                  + fourthPartyId
                  + " -> relationship:"
                  + association.vendorFourthPartyId()
                  + " -> association:"
                  + association.id()
                  + " -> arrangement:"
                  + association.arrangementId(),
              "Confirmed association of arrangement "
                  + association.arrangementServiceName()
                  + " to this fourth party would leave the starting state because its parent"
                  + " relationship would."));
    }
    Map<UUID, List<VendorRelationship>> removedByVendor = new TreeMap<>();
    for (VendorRelationship relationship : removedRelationships) {
      removedByVendor
          .computeIfAbsent(relationship.vendorId(), key -> new ArrayList<>())
          .add(relationship);
    }
    for (Map.Entry<UUID, List<VendorRelationship>> entry : removedByVendor.entrySet()) {
      UUID vendorId = entry.getKey();
      long remaining =
          analysis.eligibleRelationships().stream()
              .filter(relationship -> relationship.vendorId().equals(vendorId))
              .filter(relationship -> !relationship.fourthPartyId().equals(fourthPartyId))
              .count();
      downstream.add(
          new Effect(
              "VENDOR",
              vendorId,
              entry.getValue().get(0).vendorName(),
              "Confirmed relationship with fourth party " + entity.name(),
              remaining > 0
                  ? "Confirmed path to this fourth party hypothetically removed; "
                      + remaining
                      + " other confirmed fourth-party relationship(s) remain"
                  : "No confirmed fourth-party relationship remains in the hypothetical state",
              "The vendor record and its recorded system access context are unchanged in the"
                  + " preview; only its confirmed path to this fourth party is removed.",
              "fourth-party:"
                  + fourthPartyId
                  + " -> relationship:"
                  + entry.getValue().get(0).id()
                  + " -> vendor:"
                  + vendorId));
    }
    Map<UUID, List<ArrangementAssociation>> removedByArrangement = new TreeMap<>();
    for (ArrangementAssociation association : removedAssociations) {
      removedByArrangement
          .computeIfAbsent(association.arrangementId(), key -> new ArrayList<>())
          .add(association);
    }
    for (Map.Entry<UUID, List<ArrangementAssociation>> entry : removedByArrangement.entrySet()) {
      UUID arrangementId = entry.getKey();
      ArrangementAssociation first = entry.getValue().get(0);
      long remaining =
          analysis.eligibleAssociations().stream()
              .filter(association -> association.arrangementId().equals(arrangementId))
              .filter(
                  association ->
                      !removedRelationshipIds.contains(association.vendorFourthPartyId()))
              .count();
      downstream.add(
          new Effect(
              "ARRANGEMENT",
              arrangementId,
              first.arrangementServiceName(),
              "Confirmed association to fourth party " + entity.name(),
              remaining > 0
                  ? "That confirmed association hypothetically removed; "
                      + remaining
                      + " other eligible association(s) remain"
                  : "No eligible association remains in the hypothetical state",
              "The arrangement record itself, including its stored materiality, is unchanged in"
                  + " the preview.",
              "fourth-party:"
                  + fourthPartyId
                  + " -> relationship:"
                  + first.vendorFourthPartyId()
                  + " -> association:"
                  + first.id()
                  + " -> arrangement:"
                  + arrangementId));
    }

    Counts unchanged =
        referencedCounts(
            analysis,
            analysis.eligibleRelationships().stream()
                .filter(relationship -> !relationship.fourthPartyId().equals(fourthPartyId))
                .toList(),
            analysis.eligibleAssociations().stream()
                .filter(
                    association ->
                        !removedRelationshipIds.contains(association.vendorFourthPartyId()))
                .toList(),
            analysis.activeConfirmedGrants());
    return new Outcome(entity.name(), direct, downstream, unchanged, List.of(), List.of());
  }

  private Outcome grantRevoked(Analysis analysis, UUID grantId) {
    GrantData grant = analysis.grantsById().get(grantId);
    if (grant == null) {
      throw new TargetNotFoundException("simulation target not found in tenant");
    }
    if (!isActiveConfirmed(grant)) {
      throw new TargetIneligibleException(
          "access grant is not Active and Confirmed (lifecycle: "
              + grant.lifecycleStatus()
              + ", verification: "
              + grant.verificationStatus()
              + "); only an Active, Confirmed grant can be simulated as revoked");
    }
    String vendorName = analysis.vendorName(grant.vendorId());
    String systemName = analysis.systemName(grant.internalSystemId());
    String path =
        "vendor:"
            + grant.vendorId()
            + " -> grant:"
            + grant.id()
            + " -> system:"
            + grant.internalSystemId();
    List<Effect> direct =
        List.of(
            new Effect(
                "ACCESS_GRANT",
                grant.id(),
                vendorName + " -> " + systemName,
                "Active / Confirmed",
                "Hypothetically revoked",
                "The grant itself is the hypothetical change ("
                    + grant.privilegeLevel()
                    + ", "
                    + grant.accessMethod()
                    + "). No grant record is changed by the preview.",
                path));
    long otherPairGrants =
        analysis.activeConfirmedGrants().stream()
            .filter(other -> !other.id().equals(grantId))
            .filter(other -> other.vendorId().equals(grant.vendorId()))
            .filter(other -> other.internalSystemId().equals(grant.internalSystemId()))
            .count();
    List<Effect> downstream =
        List.of(
            new Effect(
                "INTERNAL_SYSTEM",
                grant.internalSystemId(),
                systemName,
                "Recorded access context from vendor " + vendorName,
                otherPairGrants > 0
                    ? "Access context remains via "
                        + otherPairGrants
                        + " other Active+Confirmed grant(s) from this vendor; pair unchanged"
                    : "That vendor's access context hypothetically removed",
                "Access-context-removed only: the system itself is not shown as unavailable."
                    + (otherPairGrants > 0
                        ? " Because another Active+Confirmed grant from the same vendor to the"
                            + " same system remains, the vendor-system pair stays in the"
                            + " hypothetical state."
                        : " No other Active+Confirmed grant from this vendor to this system"
                            + " remains in the hypothetical state."),
                path));
    Counts unchanged =
        referencedCounts(
            analysis,
            analysis.eligibleRelationships(),
            analysis.eligibleAssociations(),
            analysis.activeConfirmedGrants().stream()
                .filter(other -> !other.id().equals(grantId))
                .toList());
    return new Outcome(
        vendorName + " -> " + systemName, direct, downstream, unchanged, List.of(), List.of());
  }

  private Outcome materialityChanged(
      Analysis analysis, UUID arrangementId, @Nullable String newMateriality) {
    ArrangementData arrangement = analysis.arrangementsById().get(arrangementId);
    if (arrangement == null) {
      throw new TargetNotFoundException("simulation target not found in tenant");
    }
    // Vocab membership was checked before dispatch; equality with the stored value is invalid.
    if (arrangement.materiality().equals(newMateriality)) {
      throw new InvalidScenarioException(
          "newMateriality equals the arrangement's stored materiality ("
              + arrangement.materiality()
              + "); choose the other stored value");
    }
    List<Effect> direct =
        List.of(
            new Effect(
                "ARRANGEMENT",
                arrangement.id(),
                arrangement.serviceName(),
                arrangement.materiality(),
                String.valueOf(newMateriality),
                "The arrangement's stored materiality determination is the hypothetical change;"
                    + " the arrangement record itself is unchanged in the preview.",
                "arrangement:" + arrangement.id()));
    List<Effect> downstream = new ArrayList<>();
    for (ArrangementAssociation association : analysis.eligibleAssociations()) {
      if (!association.arrangementId().equals(arrangementId)) {
        continue;
      }
      downstream.add(
          new Effect(
              "ARRANGEMENT_ASSOCIATION",
              association.id(),
              association.arrangementServiceName() + " / " + association.fourthPartyName(),
              "Arrangement materiality: " + arrangement.materiality(),
              "Arrangement materiality hypothetically: " + newMateriality,
              "Confirmed association to fourth party "
                  + association.fourthPartyName()
                  + " stays in the starting state; only the materiality context of its"
                  + " arrangement changes in the preview.",
              "arrangement:"
                  + arrangementId
                  + " -> association:"
                  + association.id()
                  + " -> relationship:"
                  + association.vendorFourthPartyId()
                  + " -> fourth-party:"
                  + association.fourthPartyId()));
    }
    return new Outcome(
        arrangement.serviceName(),
        direct,
        downstream,
        analysis.startingCounts(),
        materialityDistribution(analysis.arrangements(), null, null),
        materialityDistribution(analysis.arrangements(), arrangementId, newMateriality));
  }

  private static Effect associationRemovedEffect(
      ArrangementAssociation association, String path, String explanation) {
    return new Effect(
        "ARRANGEMENT_ASSOCIATION",
        association.id(),
        association.arrangementServiceName() + " / " + association.fourthPartyName(),
        "CONFIRMED",
        "Hypothetically removed (parent relationship removed)",
        explanation,
        path);
  }

  // --- Analysis: eligibility, exclusions, starting counts ---------------------

  private record Analysis(
      List<VendorData> vendors,
      List<ArrangementData> arrangements,
      List<Entity> entities,
      Map<UUID, VendorData> vendorsById,
      Map<UUID, ArrangementData> arrangementsById,
      Map<UUID, SystemData> systemsById,
      Map<UUID, GrantData> grantsById,
      Map<UUID, Entity> entitiesById,
      List<VendorRelationship> eligibleRelationships,
      List<ArrangementAssociation> eligibleAssociations,
      List<GrantData> activeConfirmedGrants,
      Counts startingCounts,
      Excluded excluded) {

    String vendorName(UUID vendorId) {
      VendorData vendor = vendorsById.get(vendorId);
      return vendor == null ? vendorId.toString() : vendor.name();
    }

    String systemName(UUID systemId) {
      SystemData system = systemsById.get(systemId);
      return system == null ? systemId.toString() : system.name();
    }
  }

  private Analysis analyze(Snapshot snapshot) {
    List<VendorData> vendors = sortedById(snapshot.vendors(), VendorData::id);
    List<ArrangementData> arrangements = sortedById(snapshot.arrangements(), ArrangementData::id);
    List<SystemData> systems = sortedById(snapshot.systems(), SystemData::id);
    List<GrantData> grants = sortedById(snapshot.grants(), GrantData::id);
    List<Entity> entities = sortedById(snapshot.fourthParties(), Entity::id);
    List<VendorRelationship> relationships =
        sortedById(snapshot.relationships(), VendorRelationship::id);
    List<ArrangementAssociation> associations =
        sortedById(snapshot.associations(), ArrangementAssociation::id);

    Map<UUID, VendorData> vendorsById = index(vendors, VendorData::id);
    Map<UUID, ArrangementData> arrangementsById = index(arrangements, ArrangementData::id);
    Map<UUID, SystemData> systemsById = index(systems, SystemData::id);
    Map<UUID, GrantData> grantsById = index(grants, GrantData::id);
    Map<UUID, Entity> entitiesById = index(entities, Entity::id);
    Map<UUID, VendorRelationship> relationshipsById = index(relationships, VendorRelationship::id);

    List<VendorRelationship> eligibleRelationships = new ArrayList<>();
    long unverifiedRelationships = 0;
    long terminalRelationships = 0;
    for (VendorRelationship relationship : relationships) {
      if (relationshipEligible(relationship)) {
        eligibleRelationships.add(relationship);
      } else if ("UNVERIFIED".equals(relationship.status())) {
        unverifiedRelationships++;
      } else {
        // REVOKED/ENDED row, or CONFIRMED under a terminal entity.
        terminalRelationships++;
      }
    }

    List<ArrangementAssociation> eligibleAssociations = new ArrayList<>();
    long unverifiedAssociations = 0;
    long terminalAssociations = 0;
    long associationsExcludedForParent = 0;
    for (ArrangementAssociation association : associations) {
      if (associationEligible(association, relationshipsById, arrangementsById)) {
        eligibleAssociations.add(association);
      } else if ("UNVERIFIED".equals(association.status())) {
        unverifiedAssociations++;
      } else if (isTerminal(association.status())) {
        terminalAssociations++;
      } else {
        associationsExcludedForParent++;
      }
    }

    List<GrantData> activeConfirmedGrants =
        grants.stream().filter(SimulationEngine::isActiveConfirmed).toList();
    long grantsNotActiveOrUnconfirmed = (long) grants.size() - activeConfirmedGrants.size();
    long legacyNames = snapshot.dependentSystemNames().size();

    Excluded excluded =
        new Excluded(
            unverifiedRelationships,
            terminalRelationships,
            unverifiedAssociations,
            terminalAssociations,
            associationsExcludedForParent,
            grantsNotActiveOrUnconfirmed,
            legacyNames,
            excludedNotes(
                unverifiedRelationships,
                terminalRelationships,
                unverifiedAssociations,
                terminalAssociations,
                associationsExcludedForParent,
                grantsNotActiveOrUnconfirmed,
                legacyNames));

    Analysis partial =
        new Analysis(
            vendors,
            arrangements,
            entities,
            vendorsById,
            arrangementsById,
            systemsById,
            grantsById,
            entitiesById,
            List.copyOf(eligibleRelationships),
            List.copyOf(eligibleAssociations),
            activeConfirmedGrants,
            new Counts(0, 0, 0, 0, 0, 0, 0),
            excluded);
    Counts starting =
        referencedCounts(
            partial, eligibleRelationships, eligibleAssociations, activeConfirmedGrants);
    return new Analysis(
        vendors,
        arrangements,
        entities,
        vendorsById,
        arrangementsById,
        systemsById,
        grantsById,
        entitiesById,
        partial.eligibleRelationships(),
        partial.eligibleAssociations(),
        activeConfirmedGrants,
        starting,
        excluded);
  }

  /** M3.8 eligibility, reused exactly: CONFIRMED and fourth-party entity not terminal. */
  private static boolean relationshipEligible(VendorRelationship relationship) {
    return "CONFIRMED".equals(relationship.status())
        && !isTerminal(relationship.fourthPartyStatus());
  }

  /**
   * M3.8 eligibility, reused exactly: CONFIRMED, parent relationship eligible, and the
   * arrangement's vendor matching the relationship's vendor.
   */
  private static boolean associationEligible(
      ArrangementAssociation association,
      Map<UUID, VendorRelationship> relationshipsById,
      Map<UUID, ArrangementData> arrangementsById) {
    if (!"CONFIRMED".equals(association.status())) {
      return false;
    }
    VendorRelationship relationship = relationshipsById.get(association.vendorFourthPartyId());
    if (relationship == null || !relationshipEligible(relationship)) {
      return false;
    }
    ArrangementData arrangement = arrangementsById.get(association.arrangementId());
    return arrangement != null && arrangement.vendorId().equals(relationship.vendorId());
  }

  private static boolean isTerminal(String status) {
    return "REVOKED".equals(status) || "ENDED".equals(status);
  }

  private static boolean isActiveConfirmed(GrantData grant) {
    return "Active".equals(grant.lifecycleStatus())
        && "Confirmed".equals(grant.verificationStatus());
  }

  /**
   * Distinct referenced ids plus eligible row counts over the given eligible lists. The same
   * function computes the starting counts and each scenario's unchanged counts from its filtered
   * lists, so before/after can never drift apart in definition.
   */
  private static Counts referencedCounts(
      Analysis analysis,
      List<VendorRelationship> relationships,
      List<ArrangementAssociation> associations,
      List<GrantData> grants) {
    Set<UUID> vendorIds = new HashSet<>();
    Set<UUID> fourthPartyIds = new HashSet<>();
    for (VendorRelationship relationship : relationships) {
      vendorIds.add(relationship.vendorId());
      fourthPartyIds.add(relationship.fourthPartyId());
    }
    Set<UUID> arrangementIds = new HashSet<>();
    for (ArrangementAssociation association : associations) {
      arrangementIds.add(association.arrangementId());
      ArrangementData arrangement = analysis.arrangementsById().get(association.arrangementId());
      if (arrangement != null) {
        vendorIds.add(arrangement.vendorId());
      }
    }
    Set<UUID> systemIds = new HashSet<>();
    for (GrantData grant : grants) {
      vendorIds.add(grant.vendorId());
      systemIds.add(grant.internalSystemId());
    }
    return new Counts(
        vendorIds.size(),
        arrangementIds.size(),
        fourthPartyIds.size(),
        relationships.size(),
        associations.size(),
        grants.size(),
        systemIds.size());
  }

  /**
   * Materiality counts over all of the tenant's arrangements. Both stored values are always listed
   * (zero shown as zero); any other stored value would be listed after them in name order rather
   * than dropped. When {@code changedArrangementId} is set, that arrangement is counted under
   * {@code newMateriality} instead of its stored value.
   */
  private static List<MaterialityCount> materialityDistribution(
      List<ArrangementData> arrangements,
      @Nullable UUID changedArrangementId,
      @Nullable String newMateriality) {
    Map<String, Long> counts = new TreeMap<>();
    for (String option : SimulationData.MATERIALITY_OPTIONS) {
      counts.put(option, 0L);
    }
    for (ArrangementData arrangement : arrangements) {
      String value =
          arrangement.id().equals(changedArrangementId) && newMateriality != null
              ? newMateriality
              : arrangement.materiality();
      counts.merge(value, 1L, Long::sum);
    }
    List<MaterialityCount> distribution = new ArrayList<>();
    for (String option : SimulationData.MATERIALITY_OPTIONS) {
      distribution.add(new MaterialityCount(option, counts.getOrDefault(option, 0L)));
      counts.remove(option);
    }
    counts.forEach((value, count) -> distribution.add(new MaterialityCount(value, count)));
    return List.copyOf(distribution);
  }

  // --- Wording ------------------------------------------------------------------

  private static List<String> assumptions(ScenarioType scenarioType) {
    List<String> assumptions = new ArrayList<>();
    assumptions.add(
        "Starting state is confirmed/active only: CONFIRMED vendor relationships whose fourth"
            + " party is not REVOKED/ENDED, CONFIRMED arrangement associations whose parent"
            + " relationship is eligible and whose arrangement vendor matches the relationship"
            + " vendor, and access grants that are lifecycle Active and verification Confirmed.");
    assumptions.add(
        "Unverified, revoked, ended and inactive records are excluded from the starting state and"
            + " counted by reason; an excluded record is missing confirmation, not proof that a"
            + " relationship does not exist.");
    assumptions.add(
        "Legacy dependent-system names are name-only records: excluded, counted, and never"
            + " matched to a fourth party or an internal system by name.");
    assumptions.add(
        "No fourth-party-to-system relationship and no arrangement-to-system relationship is"
            + " recorded, so none is simulated; system entries describe recorded vendor access"
            + " context only.");
    assumptions.add(
        "Materiality is the firm's stored determination (Material / Not Material), shown as"
            + " recorded; the preview does not compute or re-derive it.");
    assumptions.add(
        "The preview is repeatable over the records as they stand now; it is not a reconstruction"
            + " of any earlier state.");
    switch (scenarioType) {
      case VENDOR_UNAVAILABLE ->
          assumptions.add(
              "Only the vendor's Active arrangements are listed as direct arrangement context; Ended"
                  + " arrangements are not listed.");
      case FOURTH_PARTY_UNAVAILABLE ->
          assumptions.add(
              "Vendor records and vendor system access context are unchanged in this scenario; only"
                  + " confirmed paths to the fourth party are removed.");
      case GRANT_REVOKED ->
          assumptions.add(
              "Revoking one grant removes the vendor-system access context only when no other"
                  + " Active+Confirmed grant from the same vendor to the same system remains.");
      case MATERIALITY_CHANGED ->
          assumptions.add(
              "Materiality counts cover all of the tenant's arrangements, before and after the"
                  + " hypothetical change; associations stay in the starting state.");
    }
    return List.copyOf(assumptions);
  }

  private static List<String> excludedNotes(
      long unverifiedRelationships,
      long terminalRelationships,
      long unverifiedAssociations,
      long terminalAssociations,
      long associationsExcludedForParent,
      long grantsNotActiveOrUnconfirmed,
      long legacyNames) {
    List<String> notes = new ArrayList<>();
    if (unverifiedRelationships > 0) {
      notes.add(
          unverifiedRelationships
              + " unverified vendor relationship(s) excluded: not yet confirmed, so not part of"
              + " the starting state.");
    }
    if (terminalRelationships > 0) {
      notes.add(
          terminalRelationships
              + " terminal vendor relationship(s) excluded: revoked/ended, or confirmed under a"
              + " revoked/ended fourth party.");
    }
    if (unverifiedAssociations > 0) {
      notes.add(
          unverifiedAssociations
              + " unverified arrangement association(s) excluded: not yet confirmed.");
    }
    if (terminalAssociations > 0) {
      notes.add(
          terminalAssociations + " revoked/ended arrangement association(s) excluded as history.");
    }
    if (associationsExcludedForParent > 0) {
      notes.add(
          associationsExcludedForParent
              + " confirmed arrangement association(s) excluded because the parent relationship is"
              + " not eligible, the arrangement is missing, or the arrangement vendor does not"
              + " match the relationship vendor.");
    }
    if (grantsNotActiveOrUnconfirmed > 0) {
      notes.add(
          grantsNotActiveOrUnconfirmed
              + " access grant(s) excluded: not both lifecycle Active and verification"
              + " Confirmed.");
    }
    if (legacyNames > 0) {
      notes.add(
          legacyNames
              + " legacy dependent-system name(s) excluded: name-only records, never matched to a"
              + " fourth party or system.");
    }
    if (notes.isEmpty()) {
      notes.add("No records were excluded from the starting state.");
    }
    return List.copyOf(notes);
  }

  private static Completeness completeness(Excluded excluded) {
    List<String> limitations = new ArrayList<>();
    if (excluded.total() > 0) {
      limitations.add(
          excluded.total()
              + " recorded item(s) are excluded from the starting state (see excluded counts);"
              + " the preview covers confirmed/active records only and may understate recorded"
              + " relationships that are not yet confirmed.");
    }
    limitations.add(
        "Only recorded relationships are simulated; relationships that were never recorded cannot"
            + " appear, and their absence here is not evidence they do not exist.");
    limitations.add(
        "Evidence links are not evaluated by the preview; a record with or without evidence is"
            + " treated the same once confirmed/active.");
    return new Completeness(excluded.total() == 0, List.copyOf(limitations));
  }

  private static List<BeforeAfter> beforeAfter(Counts before, Counts after) {
    return List.of(
        new BeforeAfter("Vendors referenced", before.vendors(), after.vendors()),
        new BeforeAfter("Arrangements referenced", before.arrangements(), after.arrangements()),
        new BeforeAfter("Fourth parties referenced", before.fourthParties(), after.fourthParties()),
        new BeforeAfter(
            "Eligible vendor relationships",
            before.eligibleRelationships(),
            after.eligibleRelationships()),
        new BeforeAfter(
            "Eligible arrangement associations",
            before.eligibleAssociations(),
            after.eligibleAssociations()),
        new BeforeAfter(
            "Active confirmed access grants",
            before.activeConfirmedGrants(),
            after.activeConfirmedGrants()),
        new BeforeAfter(
            "Systems with recorded vendor access",
            before.systemsWithRecordedAccess(),
            after.systemsWithRecordedAccess()));
  }

  // --- Small helpers --------------------------------------------------------------

  private static List<Effect> sorted(List<Effect> effects) {
    List<Effect> copy = new ArrayList<>(effects);
    copy.sort(EFFECT_ORDER);
    return List.copyOf(copy);
  }

  private static <T> List<T> sortedById(List<T> records, java.util.function.Function<T, UUID> id) {
    List<T> copy = new ArrayList<>(records);
    copy.sort(Comparator.comparing(record -> id.apply(record).toString()));
    return List.copyOf(copy);
  }

  private static <T> Map<UUID, T> index(List<T> records, java.util.function.Function<T, UUID> id) {
    Map<UUID, T> byId = new LinkedHashMap<>();
    for (T record : records) {
      byId.putIfAbsent(id.apply(record), record);
    }
    return byId;
  }

  private static <T> Set<UUID> ids(List<T> records, java.util.function.Function<T, UUID> id) {
    Set<UUID> ids = new HashSet<>();
    for (T record : records) {
      ids.add(id.apply(record));
    }
    return ids;
  }
}
