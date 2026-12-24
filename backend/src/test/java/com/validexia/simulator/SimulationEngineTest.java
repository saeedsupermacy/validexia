package com.validexia.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.fourthparties.application.FourthPartyData.ArrangementAssociation;
import com.validexia.fourthparties.application.FourthPartyData.Entity;
import com.validexia.fourthparties.application.FourthPartyData.VendorRelationship;
import com.validexia.simulator.application.SimulationData;
import com.validexia.simulator.application.SimulationData.BoundsExceededException;
import com.validexia.simulator.application.SimulationData.Effect;
import com.validexia.simulator.application.SimulationData.InvalidScenarioException;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioType;
import com.validexia.simulator.application.SimulationData.Snapshot;
import com.validexia.simulator.application.SimulationData.TargetIneligibleException;
import com.validexia.simulator.application.SimulationData.TargetNotFoundException;
import com.validexia.simulator.application.SimulationData.Targets;
import com.validexia.simulator.application.SimulationEngine;
import com.validexia.vendors.application.VendorData;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure-engine tests (M3.10): snapshot records are constructed directly, with no Spring, database or
 * clock. Covers the four scenarios' propagation, confirmed/active exclusions (unverified, terminal,
 * parent-ineligible, vendor-mismatch, legacy name-only), the grant pair that remains via another
 * grant, determinism under shuffled input, explicit bounds, and target validation.
 */
class SimulationEngineTest {

  private static final Instant NOW = Instant.parse("2026-12-23T00:00:00Z");
  private static final UUID ACTOR = id(900);

  private final SimulationEngine engine = new SimulationEngine();

  private static UUID id(int n) {
    return UUID.fromString(String.format("00000000-0000-4000-8000-%012d", n));
  }

  // --- Record factories ---------------------------------------------------------

  private static VendorData vendor(int n, String name, String status) {
    return new VendorData(
        id(n),
        name,
        null,
        null,
        null,
        "VND-" + n,
        null,
        null,
        null,
        null,
        "Tier 1",
        true,
        null,
        status,
        null,
        null,
        false,
        NOW,
        NOW);
  }

  private static ArrangementData arrangement(
      int n, int vendor, String service, String materiality, String status) {
    return new ArrangementData(
        id(n),
        id(vendor),
        service,
        null,
        null,
        materiality,
        null,
        null,
        status,
        null,
        null,
        NOW,
        NOW);
  }

  private static SystemData system(int n, String name) {
    return new SystemData(id(n), name, null, null, "Active", null, null, NOW, NOW);
  }

  private static GrantData grant(
      int n, int vendor, int system, String lifecycle, String verification) {
    return new GrantData(
        id(n),
        id(vendor),
        id(system),
        "Admin",
        "API",
        "Customer Entered",
        lifecycle,
        verification,
        ACTOR,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        NOW,
        NOW);
  }

  private static Entity entity(int n, String name, String status) {
    return new Entity(
        id(n),
        name,
        "CLOUD_INFRASTRUCTURE_PROVIDER",
        null,
        status,
        ACTOR,
        null,
        null,
        null,
        null,
        null,
        null,
        NOW,
        NOW);
  }

  private static VendorRelationship relationship(
      int n,
      int vendor,
      String vendorName,
      int fourthParty,
      String fourthPartyName,
      String status,
      String fourthPartyStatus) {
    return new VendorRelationship(
        id(n),
        id(vendor),
        vendorName,
        id(fourthParty),
        fourthPartyName,
        "INFRASTRUCTURE_PROVIDER",
        null,
        null,
        null,
        status,
        fourthPartyStatus,
        "VENDOR_PROVIDED",
        null,
        null,
        ACTOR,
        null,
        null,
        null,
        null,
        null,
        null,
        NOW,
        NOW);
  }

  private static ArrangementAssociation association(
      int n,
      int relationship,
      int arrangement,
      String service,
      int vendor,
      int fourthParty,
      String fourthPartyName,
      String status) {
    return new ArrangementAssociation(
        id(n),
        id(relationship),
        id(arrangement),
        service,
        "Material",
        id(vendor),
        id(fourthParty),
        fourthPartyName,
        "CONFIRMED",
        status,
        ACTOR,
        null,
        null,
        null,
        null,
        null,
        null,
        NOW,
        NOW);
  }

  /** Mutable snapshot builder so each test states only the records it cares about. */
  private static final class Fixture {
    final List<VendorData> vendors = new ArrayList<>();
    final List<VendorData.DependentSystemRecord> legacyNames = new ArrayList<>();
    final List<ArrangementData> arrangements = new ArrayList<>();
    final List<SystemData> systems = new ArrayList<>();
    final List<GrantData> grants = new ArrayList<>();
    final List<Entity> entities = new ArrayList<>();
    final List<VendorRelationship> relationships = new ArrayList<>();
    final List<ArrangementAssociation> associations = new ArrayList<>();

    Snapshot snapshot() {
      return new Snapshot(
          vendors,
          legacyNames,
          arrangements,
          systems,
          grants,
          entities,
          relationships,
          associations);
    }
  }

  /**
   * Two vendors confirmed to use one fourth party; vendor A has a Material arrangement with a
   * confirmed association and both vendors hold Active+Confirmed grants to one system.
   */
  private static Fixture twoVendorFixture() {
    Fixture f = new Fixture();
    f.vendors.add(vendor(1, "Vendor A", "Active"));
    f.vendors.add(vendor(2, "Vendor B", "Active"));
    f.entities.add(entity(10, "Hyperscale Cloud", "CONFIRMED"));
    f.relationships.add(
        relationship(20, 1, "Vendor A", 10, "Hyperscale Cloud", "CONFIRMED", "CONFIRMED"));
    f.relationships.add(
        relationship(21, 2, "Vendor B", 10, "Hyperscale Cloud", "CONFIRMED", "CONFIRMED"));
    f.arrangements.add(arrangement(30, 1, "Hosting", "Material", "Active"));
    f.associations.add(association(40, 20, 30, "Hosting", 1, 10, "Hyperscale Cloud", "CONFIRMED"));
    f.systems.add(system(50, "IAM"));
    f.grants.add(grant(60, 1, 50, "Active", "Confirmed"));
    f.grants.add(grant(61, 2, 50, "Active", "Confirmed"));
    return f;
  }

  private static Effect effect(List<Effect> effects, String recordType, int record) {
    return effects.stream()
        .filter(e -> e.recordType().equals(recordType) && e.recordId().equals(id(record)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + recordType + " effect for " + id(record)));
  }

  // --- Scenarios ------------------------------------------------------------------

  @Test
  void vendorUnavailablePropagatesThroughRecordedContextOnly() {
    Result result =
        engine.simulate(
            twoVendorFixture().snapshot(), ScenarioType.VENDOR_UNAVAILABLE, id(1), null, NOW);

    assertEquals("Vendor A", result.targetName());
    assertTrue(result.hypotheticalStatement().contains("nothing was changed"));
    assertEquals(2, result.startingCounts().vendors());
    assertEquals(1, result.startingCounts().arrangements());
    assertEquals(1, result.startingCounts().fourthParties());
    assertEquals(2, result.startingCounts().eligibleRelationships());
    assertEquals(1, result.startingCounts().eligibleAssociations());
    assertEquals(2, result.startingCounts().activeConfirmedGrants());
    assertEquals(1, result.startingCounts().systemsWithRecordedAccess());

    // Direct: the vendor, its eligible relationship, its Active arrangement, its grant.
    assertEquals("Hypothetically unavailable", effect(result.directEffects(), "VENDOR", 1).after());
    effect(result.directEffects(), "VENDOR_RELATIONSHIP", 20);
    effect(result.directEffects(), "ARRANGEMENT", 30);
    effect(result.directEffects(), "ACCESS_GRANT", 60);
    assertEquals(4, result.directEffects().size());

    // Downstream: association, system access context, fourth-party path.
    Effect association = effect(result.downstreamEffects(), "ARRANGEMENT_ASSOCIATION", 40);
    assertEquals(
        "vendor:"
            + id(1)
            + " -> relationship:"
            + id(20)
            + " -> association:"
            + id(40)
            + " -> arrangement:"
            + id(30),
        association.path());
    Effect system = effect(result.downstreamEffects(), "INTERNAL_SYSTEM", 50);
    assertTrue(system.explanation().contains("not shown as unavailable"));
    assertTrue(system.explanation().contains("other vendors"));
    Effect fourthParty = effect(result.downstreamEffects(), "FOURTH_PARTY", 10);
    assertTrue(fourthParty.after().contains("1 other confirmed vendor relationship(s) remain"));
    assertEquals(3, result.downstreamEffects().size());

    // Unchanged counts: vendor B's relationship and grant remain; the arrangement and the
    // association leave; the system keeps recorded access via vendor B.
    assertEquals(1, result.unchangedCounts().vendors());
    assertEquals(0, result.unchangedCounts().arrangements());
    assertEquals(1, result.unchangedCounts().fourthParties());
    assertEquals(1, result.unchangedCounts().eligibleRelationships());
    assertEquals(0, result.unchangedCounts().eligibleAssociations());
    assertEquals(1, result.unchangedCounts().activeConfirmedGrants());
    assertEquals(1, result.unchangedCounts().systemsWithRecordedAccess());
    assertEquals(7, result.beforeAfterCounts().size());
    assertTrue(result.materialityDistributionBefore().isEmpty());
    assertTrue(result.completeness().complete());
  }

  @Test
  void fourthPartyUnavailableLeavesVendorSystemContextUnchanged() {
    Result result =
        engine.simulate(
            twoVendorFixture().snapshot(),
            ScenarioType.FOURTH_PARTY_UNAVAILABLE,
            id(10),
            null,
            NOW);

    assertEquals("Hyperscale Cloud", result.targetName());
    effect(result.directEffects(), "FOURTH_PARTY", 10);
    effect(result.directEffects(), "VENDOR_RELATIONSHIP", 20);
    effect(result.directEffects(), "VENDOR_RELATIONSHIP", 21);
    assertEquals(3, result.directEffects().size());

    effect(result.downstreamEffects(), "ARRANGEMENT_ASSOCIATION", 40);
    Effect vendorA = effect(result.downstreamEffects(), "VENDOR", 1);
    assertTrue(vendorA.after().contains("No confirmed fourth-party relationship remains"));
    assertTrue(vendorA.explanation().contains("system access context are unchanged"));
    effect(result.downstreamEffects(), "VENDOR", 2);
    effect(result.downstreamEffects(), "ARRANGEMENT", 30);
    // No system effect is ever produced for a fourth party.
    assertTrue(
        result.downstreamEffects().stream()
            .noneMatch(e -> e.recordType().equals("INTERNAL_SYSTEM")));
    assertTrue(
        result.assumptions().stream()
            .anyMatch(a -> a.contains("No fourth-party-to-system relationship")));

    assertEquals(0, result.unchangedCounts().eligibleRelationships());
    assertEquals(0, result.unchangedCounts().eligibleAssociations());
    assertEquals(0, result.unchangedCounts().fourthParties());
    // Grants and systems are untouched; both vendors remain referenced via their grants.
    assertEquals(2, result.unchangedCounts().activeConfirmedGrants());
    assertEquals(1, result.unchangedCounts().systemsWithRecordedAccess());
    assertEquals(2, result.unchangedCounts().vendors());
  }

  @Test
  void grantRevokedRemovesPairContextButNotTheSystem() {
    Result result =
        engine.simulate(
            twoVendorFixture().snapshot(), ScenarioType.GRANT_REVOKED, id(60), null, NOW);

    Effect grant = effect(result.directEffects(), "ACCESS_GRANT", 60);
    assertEquals("Active / Confirmed", grant.before());
    assertEquals("Hypothetically revoked", grant.after());
    assertEquals("vendor:" + id(1) + " -> grant:" + id(60) + " -> system:" + id(50), grant.path());
    Effect system = effect(result.downstreamEffects(), "INTERNAL_SYSTEM", 50);
    assertEquals("That vendor's access context hypothetically removed", system.after());
    assertTrue(system.explanation().contains("not shown as unavailable"));
    assertEquals(1, result.unchangedCounts().activeConfirmedGrants());
    // Vendor B's grant keeps the system in the recorded-access count.
    assertEquals(1, result.unchangedCounts().systemsWithRecordedAccess());
  }

  @Test
  void grantRevokedPairRemainsViaOtherGrantFromSameVendor() {
    Fixture f = twoVendorFixture();
    f.grants.add(grant(62, 1, 50, "Active", "Confirmed"));
    Result result = engine.simulate(f.snapshot(), ScenarioType.GRANT_REVOKED, id(60), null, NOW);

    Effect system = effect(result.downstreamEffects(), "INTERNAL_SYSTEM", 50);
    assertTrue(system.after().contains("pair unchanged"));
    assertTrue(system.explanation().contains("same vendor to the same system remains"));
    assertEquals(2, result.unchangedCounts().activeConfirmedGrants());
    assertEquals(1, result.unchangedCounts().systemsWithRecordedAccess());
  }

  @Test
  void materialityChangedRestatesArrangementAssociationsAndDistribution() {
    Fixture f = twoVendorFixture();
    f.arrangements.add(arrangement(31, 2, "Payments", "Not Material", "Active"));
    Result result =
        engine.simulate(
            f.snapshot(), ScenarioType.MATERIALITY_CHANGED, id(30), "Not Material", NOW);

    Effect arrangement = effect(result.directEffects(), "ARRANGEMENT", 30);
    assertEquals("Material", arrangement.before());
    assertEquals("Not Material", arrangement.after());
    Effect association = effect(result.downstreamEffects(), "ARRANGEMENT_ASSOCIATION", 40);
    assertEquals("Arrangement materiality: Material", association.before());
    assertEquals("Arrangement materiality hypothetically: Not Material", association.after());
    assertEquals(
        "arrangement:"
            + id(30)
            + " -> association:"
            + id(40)
            + " -> relationship:"
            + id(20)
            + " -> fourth-party:"
            + id(10),
        association.path());

    // Distribution covers all tenant arrangements; both stored values always listed.
    assertEquals(2, result.materialityDistributionBefore().size());
    assertEquals("Material", result.materialityDistributionBefore().get(0).materiality());
    assertEquals(1, result.materialityDistributionBefore().get(0).arrangements());
    assertEquals(1, result.materialityDistributionBefore().get(1).arrangements());
    assertEquals(0, result.materialityDistributionAfter().get(0).arrangements());
    assertEquals(2, result.materialityDistributionAfter().get(1).arrangements());
    // Nothing leaves the starting state.
    assertEquals(result.startingCounts(), result.unchangedCounts());
    assertEquals("Not Material", result.newMateriality());
  }

  // --- Exclusions -------------------------------------------------------------------

  @Test
  void exclusionsCountedByReasonIncludingVendorMismatchAndLegacy() {
    Fixture f = twoVendorFixture();
    // Unverified relationship; confirmed under an ended entity; revoked relationship.
    f.entities.add(entity(11, "Unverified Party", "UNVERIFIED"));
    f.entities.add(entity(12, "Ended Party", "ENDED"));
    f.relationships.add(
        relationship(22, 1, "Vendor A", 11, "Unverified Party", "UNVERIFIED", "UNVERIFIED"));
    f.relationships.add(relationship(23, 1, "Vendor A", 12, "Ended Party", "CONFIRMED", "ENDED"));
    f.relationships.add(
        relationship(24, 2, "Vendor B", 10, "Hyperscale Cloud", "REVOKED", "CONFIRMED"));
    // Unverified association; ended association; confirmed association on the unverified
    // parent; confirmed association whose arrangement vendor (B) mismatches the relationship
    // vendor (A).
    f.arrangements.add(arrangement(32, 2, "Support desk", "Not Material", "Active"));
    f.associations.add(association(41, 20, 30, "Hosting", 1, 10, "Hyperscale Cloud", "UNVERIFIED"));
    f.associations.add(association(42, 20, 30, "Hosting", 1, 10, "Hyperscale Cloud", "ENDED"));
    f.associations.add(association(43, 22, 30, "Hosting", 1, 11, "Unverified Party", "CONFIRMED"));
    f.associations.add(
        association(44, 20, 32, "Support desk", 1, 10, "Hyperscale Cloud", "CONFIRMED"));
    // Grants outside Active+Confirmed.
    f.grants.add(grant(63, 1, 50, "Active", "Unverified"));
    f.grants.add(grant(64, 1, 50, "Revoked", "Confirmed"));
    // Legacy name-only records.
    f.legacyNames.add(new VendorData.DependentSystemRecord(id(1), "Hyperscale Cloud"));
    f.legacyNames.add(new VendorData.DependentSystemRecord(id(1), "Old CRM"));

    Result result =
        engine.simulate(f.snapshot(), ScenarioType.VENDOR_UNAVAILABLE, id(1), null, NOW);

    assertEquals(1, result.excluded().unverifiedRelationships());
    assertEquals(2, result.excluded().terminalRelationships());
    assertEquals(1, result.excluded().unverifiedAssociations());
    assertEquals(1, result.excluded().terminalAssociations());
    assertEquals(2, result.excluded().associationsExcludedForParent());
    assertEquals(2, result.excluded().grantsNotActiveOrUnconfirmed());
    assertEquals(2, result.excluded().legacyDependentSystemNames());
    assertTrue(result.excluded().notes().stream().anyMatch(n -> n.contains("never matched")));
    // Starting state still counts only the eligible baseline records.
    assertEquals(2, result.startingCounts().eligibleRelationships());
    assertEquals(1, result.startingCounts().eligibleAssociations());
    assertEquals(2, result.startingCounts().activeConfirmedGrants());
    // Exclusions make the preview explicitly incomplete, never partial-as-complete.
    assertFalse(result.completeness().complete());
    assertTrue(
        result.completeness().limitations().stream()
            .anyMatch(l -> l.contains("excluded from the starting state")));
  }

  // --- Determinism, bounds, validation ------------------------------------------------

  @Test
  void shuffledInputProducesIdenticalResult() {
    Fixture f = twoVendorFixture();
    f.entities.add(entity(11, "Mail Relay", "CONFIRMED"));
    f.relationships.add(
        relationship(22, 2, "Vendor B", 11, "Mail Relay", "CONFIRMED", "CONFIRMED"));
    f.arrangements.add(arrangement(31, 2, "Payments", "Not Material", "Active"));
    f.associations.add(association(41, 22, 31, "Payments", 2, 11, "Mail Relay", "CONFIRMED"));
    Snapshot ordered = f.snapshot();

    Fixture shuffled = new Fixture();
    shuffled.vendors.addAll(f.vendors);
    shuffled.arrangements.addAll(f.arrangements);
    shuffled.systems.addAll(f.systems);
    shuffled.grants.addAll(f.grants);
    shuffled.entities.addAll(f.entities);
    shuffled.relationships.addAll(f.relationships);
    shuffled.associations.addAll(f.associations);
    Random random = new Random(42);
    Collections.shuffle(shuffled.vendors, random);
    Collections.shuffle(shuffled.arrangements, random);
    Collections.shuffle(shuffled.grants, random);
    Collections.shuffle(shuffled.entities, random);
    Collections.shuffle(shuffled.relationships, random);
    Collections.shuffle(shuffled.associations, random);

    for (ScenarioType type : ScenarioType.values()) {
      UUID target =
          switch (type) {
            case VENDOR_UNAVAILABLE -> id(1);
            case FOURTH_PARTY_UNAVAILABLE -> id(10);
            case GRANT_REVOKED -> id(60);
            case MATERIALITY_CHANGED -> id(30);
          };
      String materiality = type.requiresMateriality() ? "Not Material" : null;
      assertEquals(
          engine.simulate(ordered, type, target, materiality, NOW),
          engine.simulate(shuffled.snapshot(), type, target, materiality, NOW),
          type.name());
    }
  }

  @Test
  void snapshotBoundRefusesWholePreview() {
    Fixture f = new Fixture();
    f.vendors.add(vendor(1, "Vendor A", "Active"));
    for (int i = 0; i < SimulationEngine.MAX_SNAPSHOT_RECORDS; i++) {
      f.legacyNames.add(new VendorData.DependentSystemRecord(id(1), "Legacy " + i));
    }
    assertThrows(
        BoundsExceededException.class,
        () -> engine.simulate(f.snapshot(), ScenarioType.VENDOR_UNAVAILABLE, id(1), null, NOW));
  }

  @Test
  void effectsBoundRefusesWholePreview() {
    Fixture f = new Fixture();
    f.vendors.add(vendor(1, "Vendor A", "Active"));
    for (int i = 0; i < SimulationEngine.MAX_EFFECTS; i++) {
      f.arrangements.add(arrangement(1000 + i, 1, "Service " + i, "Material", "Active"));
    }
    // Vendor effect + one direct effect per Active arrangement exceeds the effects bound.
    assertThrows(
        BoundsExceededException.class,
        () -> engine.simulate(f.snapshot(), ScenarioType.VENDOR_UNAVAILABLE, id(1), null, NOW));
  }

  @Test
  void targetValidationDistinguishesMissingFromIneligible() {
    Fixture f = twoVendorFixture();
    f.vendors.add(vendor(3, "Gone Vendor", "Terminated"));
    f.entities.add(entity(11, "Unverified Party", "UNVERIFIED"));
    f.entities.add(entity(12, "Ended Party", "ENDED"));
    f.grants.add(grant(63, 1, 50, "Active", "Unverified"));
    Snapshot snapshot = f.snapshot();

    assertThrows(
        TargetNotFoundException.class,
        () -> engine.simulate(snapshot, ScenarioType.VENDOR_UNAVAILABLE, id(999), null, NOW));
    assertThrows(
        TargetIneligibleException.class,
        () -> engine.simulate(snapshot, ScenarioType.VENDOR_UNAVAILABLE, id(3), null, NOW));
    assertThrows(
        TargetIneligibleException.class,
        () -> engine.simulate(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, id(11), null, NOW));
    assertThrows(
        TargetIneligibleException.class,
        () -> engine.simulate(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, id(12), null, NOW));
    assertThrows(
        TargetIneligibleException.class,
        () -> engine.simulate(snapshot, ScenarioType.GRANT_REVOKED, id(63), null, NOW));
    assertThrows(
        TargetNotFoundException.class,
        () ->
            engine.simulate(snapshot, ScenarioType.MATERIALITY_CHANGED, id(999), "Material", NOW));
  }

  @Test
  void materialityParameterRulesEnforced() {
    Snapshot snapshot = twoVendorFixture().snapshot();
    // Same as stored value.
    assertThrows(
        InvalidScenarioException.class,
        () -> engine.simulate(snapshot, ScenarioType.MATERIALITY_CHANGED, id(30), "Material", NOW));
    // Outside the stored vocabulary.
    assertThrows(
        InvalidScenarioException.class,
        () -> engine.simulate(snapshot, ScenarioType.MATERIALITY_CHANGED, id(30), "Critical", NOW));
    // Missing where required.
    assertThrows(
        InvalidScenarioException.class,
        () -> engine.simulate(snapshot, ScenarioType.MATERIALITY_CHANGED, id(30), null, NOW));
    // Present where not accepted.
    assertThrows(
        InvalidScenarioException.class,
        () -> engine.simulate(snapshot, ScenarioType.VENDOR_UNAVAILABLE, id(1), "Material", NOW));
  }

  @Test
  void targetsListEligibleOnlyWithExplicitTruncation() {
    Fixture f = twoVendorFixture();
    f.vendors.add(vendor(3, "Gone Vendor", "Terminated"));
    f.entities.add(entity(11, "Unverified Party", "UNVERIFIED"));
    f.grants.add(grant(63, 1, 50, "Suspended", "Confirmed"));

    Targets vendors = engine.targets(f.snapshot(), ScenarioType.VENDOR_UNAVAILABLE);
    assertEquals(2, vendors.totalTargets());
    assertFalse(vendors.truncated());
    assertEquals("Vendor A", vendors.targets().get(0).name());

    Targets fourthParties = engine.targets(f.snapshot(), ScenarioType.FOURTH_PARTY_UNAVAILABLE);
    assertEquals(1, fourthParties.totalTargets());
    assertEquals(id(10), fourthParties.targets().get(0).id());

    Targets grants = engine.targets(f.snapshot(), ScenarioType.GRANT_REVOKED);
    assertEquals(2, grants.totalTargets());
    assertEquals("Vendor A -> IAM", grants.targets().get(0).name());

    Targets arrangements = engine.targets(f.snapshot(), ScenarioType.MATERIALITY_CHANGED);
    assertEquals(1, arrangements.totalTargets());
    assertTrue(arrangements.targets().get(0).detail().contains("Materiality: Material"));

    Fixture many = new Fixture();
    for (int i = 0; i < SimulationEngine.MAX_TARGETS + 1; i++) {
      many.vendors.add(vendor(1000 + i, "Vendor " + i, "Active"));
    }
    Targets truncated = engine.targets(many.snapshot(), ScenarioType.VENDOR_UNAVAILABLE);
    assertEquals(SimulationEngine.MAX_TARGETS + 1L, truncated.totalTargets());
    assertEquals(SimulationEngine.MAX_TARGETS, truncated.targets().size());
    assertTrue(truncated.truncated());
  }

  @Test
  void emptyTenantMaterialityDistributionShowsZero() {
    Fixture f = new Fixture();
    f.vendors.add(vendor(1, "Vendor A", "Active"));
    f.arrangements.add(arrangement(30, 1, "Hosting", "Material", "Active"));
    Result result =
        engine.simulate(
            f.snapshot(), ScenarioType.MATERIALITY_CHANGED, id(30), "Not Material", NOW);
    assertEquals(1, result.materialityDistributionBefore().get(0).arrangements());
    assertEquals(0, result.materialityDistributionBefore().get(1).arrangements());
    assertEquals(0, result.materialityDistributionAfter().get(0).arrangements());
    assertEquals(1, result.materialityDistributionAfter().get(1).arrangements());
    assertTrue(result.downstreamEffects().isEmpty());
    assertEquals(0, result.startingCounts().eligibleRelationships());
  }

  @Test
  void noBannedLanguageInResultWording() {
    Result result =
        engine.simulate(
            twoVendorFixture().snapshot(), ScenarioType.VENDOR_UNAVAILABLE, id(1), null, NOW);
    String all =
        (result.hypotheticalStatement()
                + result.assumptions()
                + result.directEffects()
                + result.downstreamEffects()
                + result.excluded().notes()
                + result.completeness().limitations()
                + result.boundsNote())
            .toLowerCase();
    for (String banned :
        List.of(
            "probability",
            "likelihood",
            "predicted",
            "prediction",
            "financial loss",
            "interruption",
            "recovery",
            "expected loss",
            "downtime",
            "outage")) {
      assertFalse(all.contains(banned), banned);
    }
    assertEquals(SimulationData.MATERIALITY_OPTIONS, List.of("Material", "Not Material"));
  }
}
