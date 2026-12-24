package com.validexia.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.fourthparties.application.FourthPartyData.ArrangementAssociation;
import com.validexia.fourthparties.application.FourthPartyData.Entity;
import com.validexia.fourthparties.application.FourthPartyData.VendorRelationship;
import com.validexia.simulator.application.ComparisonData;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.ComparisonData.Impact;
import com.validexia.simulator.application.ComparisonData.QuantitativeDifference;
import com.validexia.simulator.application.ComparisonData.Refusal;
import com.validexia.simulator.application.ComparisonData.ScenarioOutcome;
import com.validexia.simulator.application.ComparisonData.ScenarioSpec;
import com.validexia.simulator.application.ScenarioComparison;
import com.validexia.simulator.application.SimulationData;
import com.validexia.simulator.application.SimulationData.Completeness;
import com.validexia.simulator.application.SimulationData.Counts;
import com.validexia.simulator.application.SimulationData.Effect;
import com.validexia.simulator.application.SimulationData.Excluded;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioType;
import com.validexia.simulator.application.SimulationData.Snapshot;
import com.validexia.simulator.application.SimulationEngine;
import com.validexia.vendors.application.VendorData;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure comparator tests (M3.17): outcomes come from the real M3.10 engine over one snapshot, so
 * shared/specific membership, quantitative comparability and missing-versus-zero semantics are
 * proven against actual engine output, not hand-shaped stand-ins (except the dedupe test, which
 * constructs a result directly to force a duplicated effect the engine itself never emits).
 */
class ScenarioComparisonTest {

  private static final Instant NOW = Instant.parse("2026-12-23T00:00:00Z");
  private static final UUID ACTOR = id(900);
  private static final UUID COMPARISON_ID = id(999);

  private final SimulationEngine engine = new SimulationEngine();
  private final ScenarioComparison comparison = new ScenarioComparison();

  private static UUID id(int n) {
    return UUID.fromString(String.format("00000000-0000-4000-8000-%012d", n));
  }

  // Two vendors deliberately share one name: matching must be by stable id, never by name.
  private static Snapshot snapshot(boolean withUnverified) {
    List<VendorRelationship> relationships =
        new java.util.ArrayList<>(
            List.of(relationship(20, 1, 10, "CONFIRMED"), relationship(21, 2, 10, "CONFIRMED")));
    if (withUnverified) {
      relationships.add(relationship(22, 1, 10, "UNVERIFIED"));
    }
    return new Snapshot(
        List.of(vendor(1, "Vendor A"), vendor(2, "Vendor A")),
        List.of(),
        List.of(arrangement(30, 1)),
        List.of(new SystemData(id(50), "IAM", null, null, "Active", null, null, NOW, NOW)),
        List.of(grant(60, 1, 50), grant(61, 2, 50)),
        List.of(entity(10)),
        relationships,
        List.of(association(40, 20, 30)));
  }

  private static VendorData vendor(int n, String name) {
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
        "Active",
        null,
        null,
        false,
        NOW,
        NOW);
  }

  private static ArrangementData arrangement(int n, int vendor) {
    return new ArrangementData(
        id(n),
        id(vendor),
        "Hosting",
        null,
        null,
        "Material",
        null,
        null,
        "Active",
        null,
        null,
        NOW,
        NOW);
  }

  private static GrantData grant(int n, int vendor, int system) {
    return new GrantData(
        id(n),
        id(vendor),
        id(system),
        "Admin",
        "API",
        "Customer Entered",
        "Active",
        "Confirmed",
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

  private static Entity entity(int n) {
    return new Entity(
        id(n),
        "Hyperscale Cloud",
        "CLOUD_INFRASTRUCTURE_PROVIDER",
        null,
        "CONFIRMED",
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
      int n, int vendor, int fourthParty, String status) {
    return new VendorRelationship(
        id(n),
        id(vendor),
        "Vendor A",
        id(fourthParty),
        "Hyperscale Cloud",
        "INFRASTRUCTURE_PROVIDER",
        null,
        null,
        null,
        status,
        "CONFIRMED",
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

  private static ArrangementAssociation association(int n, int relationship, int arrangement) {
    return new ArrangementAssociation(
        id(n),
        id(relationship),
        id(arrangement),
        "Hosting",
        "Material",
        id(1),
        id(10),
        "Hyperscale Cloud",
        "CONFIRMED",
        "CONFIRMED",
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

  private ScenarioOutcome outcome(Snapshot snapshot, ScenarioType type, int target) {
    return outcome(snapshot, type, target, null);
  }

  private ScenarioOutcome outcome(
      Snapshot snapshot, ScenarioType type, int target, String newMateriality) {
    ScenarioSpec spec = new ScenarioSpec(type, id(target), newMateriality);
    return new ScenarioOutcome(
        spec, engine.simulate(snapshot, type, id(target), newMateriality, NOW), null);
  }

  private Comparison compare(List<ScenarioOutcome> outcomes) {
    return comparison.compare(outcomes, COMPARISON_ID, NOW, 11);
  }

  private static boolean hasImpact(List<Impact> impacts, String category, int record) {
    return impacts.stream()
        .anyMatch(
            impact -> impact.category().equals(category) && impact.recordId().equals(id(record)));
  }

  private static QuantitativeDifference metric(Comparison result, String name) {
    return result.quantitativeDifferences().stream()
        .filter(difference -> difference.metric().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing metric " + name));
  }

  @Test
  void twoScenariosSharedAndSpecificByStableId() {
    Snapshot snapshot = snapshot(false);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, 10)));

    assertEquals(ComparisonData.NOTICE, result.notice());
    assertTrue(result.sourceConsistency().sharedSnapshot());
    assertEquals(2, result.scenarioResults().size());
    assertEquals("COMPLETED", result.scenarioResults().get(0).status());
    // Present in both: the relationship, its association, and the vendor / arrangement /
    // fourth-party context records.
    assertTrue(hasImpact(result.shared(), "VENDOR_RELATIONSHIP", 20));
    assertTrue(hasImpact(result.shared(), "ARRANGEMENT_ASSOCIATION", 40));
    assertTrue(hasImpact(result.shared(), "VENDOR", 1));
    assertTrue(hasImpact(result.shared(), "ARRANGEMENT", 30));
    assertTrue(hasImpact(result.shared(), "FOURTH_PARTY", 10));
    // Only in one: grant + system context (vendor scenario), second vendor path (fourth party).
    assertTrue(hasImpact(result.scenarioSpecific(), "ACCESS_GRANT", 60));
    assertTrue(hasImpact(result.scenarioSpecific(), "INTERNAL_SYSTEM", 50));
    assertTrue(hasImpact(result.scenarioSpecific(), "VENDOR_RELATIONSHIP", 21));
    assertTrue(hasImpact(result.scenarioSpecific(), "VENDOR", 2));
    assertFalse(hasImpact(result.shared(), "ACCESS_GRANT", 60));
    // Membership is explicit per scenario, with source paths.
    Impact grant =
        result.scenarioSpecific().stream()
            .filter(impact -> impact.category().equals("ACCESS_GRANT"))
            .findFirst()
            .orElseThrow();
    assertEquals(List.of("scenario-1"), grant.presentInScenarioIds());
    assertEquals("PRESENT", grant.membership().get(0).state());
    assertEquals("NOT_AFFECTED", grant.membership().get(1).state());
    assertTrue(grant.sourceRefs().get(0).contains("grant:" + id(60)));
    assertTrue(result.completeness().complete());
  }

  @Test
  void threeAndFourScenarioComparisons() {
    Snapshot snapshot = snapshot(false);
    Comparison three =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, 10),
                outcome(snapshot, ScenarioType.MATERIALITY_CHANGED, 30, "Not Material")));
    assertEquals(3, three.scenarioResults().size());
    assertTrue(hasImpact(three.shared(), "ARRANGEMENT_ASSOCIATION", 40));
    assertTrue(hasImpact(three.shared(), "ARRANGEMENT", 30));
    assertFalse(hasImpact(three.shared(), "VENDOR", 1));

    Comparison four =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, 10),
                outcome(snapshot, ScenarioType.GRANT_REVOKED, 60),
                outcome(snapshot, ScenarioType.MATERIALITY_CHANGED, 30, "Not Material")));
    assertEquals(4, four.scenarioResults().size());
    // No single impact is listed by all four scenarios.
    assertTrue(four.shared().isEmpty());
    assertFalse(four.scenarioSpecific().isEmpty());
    assertEquals(
        List.of("scenario-1", "scenario-2", "scenario-3", "scenario-4"),
        four.scenarioResults().stream().map(r -> r.scenarioId()).toList());
  }

  @Test
  void sameNameDifferentIdsAreNeverMatched() {
    Snapshot snapshot = snapshot(false);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 2)));
    // Both vendors are named "Vendor A" but are distinct stable ids: neither is shared.
    assertFalse(hasImpact(result.shared(), "VENDOR", 1));
    assertFalse(hasImpact(result.shared(), "VENDOR", 2));
    assertTrue(hasImpact(result.scenarioSpecific(), "VENDOR", 1));
    assertTrue(hasImpact(result.scenarioSpecific(), "VENDOR", 2));
    // The genuinely common records are shared by id.
    assertTrue(hasImpact(result.shared(), "FOURTH_PARTY", 10));
    assertTrue(hasImpact(result.shared(), "INTERNAL_SYSTEM", 50));
  }

  @Test
  void refusedScenarioIsNotZeroNotUnaffectedAndBlocksShared() {
    Snapshot snapshot = snapshot(false);
    ScenarioSpec refusedSpec =
        new ScenarioSpec(ScenarioType.FOURTH_PARTY_UNAVAILABLE, id(10), null);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                new ScenarioOutcome(
                    refusedSpec, null, new Refusal("TARGET_INELIGIBLE", "not CONFIRMED"))));

    assertTrue(result.shared().isEmpty());
    assertEquals("REFUSED", result.scenarioResults().get(1).status());
    assertEquals("TARGET_INELIGIBLE", result.scenarioResults().get(1).refusal().code());
    assertTrue(result.scenarioResults().get(1).affectedCountsByCategory().isEmpty());
    assertNull(result.scenarioResults().get(1).totalAffectedRecords());
    assertNull(result.scenarioResults().get(1).result());
    assertEquals(List.of("scenario-2"), result.completeness().refusedScenarioIds());
    assertFalse(result.completeness().complete());
    for (Impact impact : result.scenarioSpecific()) {
      assertEquals("NOT_EVALUATED", impact.membership().get(1).state());
    }
    QuantitativeDifference grants = metric(result, "Active confirmed access grants");
    assertEquals("VALUE", grants.values().get(0).state());
    assertEquals("NOT_EVALUATED", grants.values().get(1).state());
    assertNull(grants.values().get(1).value());
    assertTrue(
        result.limitations().stream().anyMatch(text -> text.contains("refused")),
        result.limitations().toString());
  }

  @Test
  void missingIsNotZeroAndIncompatibleMetricsAreIndividualOnly() {
    Snapshot snapshot = snapshot(false);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.GRANT_REVOKED, 60),
                outcome(snapshot, ScenarioType.MATERIALITY_CHANGED, 30, "Not Material")));

    // Each completed scenario lists every union category; untouched categories are explicit 0.
    var grantCounts = result.scenarioResults().get(0).affectedCountsByCategory();
    assertTrue(
        grantCounts.stream()
            .anyMatch(
                count -> count.category().equals("ARRANGEMENT") && count.distinctRecords() == 0));
    var materialityCounts = result.scenarioResults().get(1).affectedCountsByCategory();
    assertTrue(
        materialityCounts.stream()
            .anyMatch(
                count -> count.category().equals("ACCESS_GRANT") && count.distinctRecords() == 0));
    QuantitativeDifference affectedGrants = metric(result, "Affected ACCESS_GRANT records");
    assertTrue(affectedGrants.comparable());
    assertEquals(1L, affectedGrants.values().get(0).value());
    assertEquals("VALUE", affectedGrants.values().get(1).state());
    assertEquals(0L, affectedGrants.values().get(1).value());

    // Materiality distribution is produced only by the materiality scenario: individual values,
    // not comparable, and the grant scenario is NOT_EVALUATED rather than zero.
    QuantitativeDifference distribution =
        metric(result, "Arrangements with materiality Material (hypothetical)");
    assertFalse(distribution.comparable());
    assertEquals("NOT_EVALUATED", distribution.values().get(0).state());
    assertNull(distribution.values().get(0).value());
    assertEquals(0L, distribution.values().get(1).value());
    assertEquals(-1L, distribution.values().get(1).changeFromStarting());
  }

  @Test
  void quantitativeDifferencesCarryDefinitionUnitAndChange() {
    Snapshot snapshot = snapshot(false);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, 10)));
    QuantitativeDifference relationships = metric(result, "Eligible vendor relationships");
    assertTrue(relationships.comparable());
    assertEquals("records", relationships.unit());
    assertTrue(relationships.definition().contains("CONFIRMED"));
    // Starting 2 eligible relationships; vendor scenario leaves 1, fourth-party leaves 0.
    assertEquals(1L, relationships.values().get(0).value());
    assertEquals(-1L, relationships.values().get(0).changeFromStarting());
    assertEquals(0L, relationships.values().get(1).value());
    assertEquals(-2L, relationships.values().get(1).changeFromStarting());
  }

  @Test
  void incompleteScenariosAreExposed() {
    Snapshot snapshot = snapshot(true);
    Comparison result =
        compare(
            List.of(
                outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
                outcome(snapshot, ScenarioType.GRANT_REVOKED, 60)));
    assertFalse(result.completeness().complete());
    assertEquals(
        List.of("scenario-1", "scenario-2"), result.completeness().incompleteScenarioIds());
    assertEquals(1, result.scenarioResults().get(0).result().excluded().unverifiedRelationships());
  }

  @Test
  void comparisonIsDeterministic() {
    Snapshot snapshot = snapshot(false);
    List<ScenarioOutcome> outcomes =
        List.of(
            outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1),
            outcome(snapshot, ScenarioType.FOURTH_PARTY_UNAVAILABLE, 10),
            outcome(snapshot, ScenarioType.MATERIALITY_CHANGED, 30, "Not Material"));
    assertEquals(compare(outcomes), compare(outcomes));
  }

  @Test
  void duplicatedEffectsDedupeAndEntityAndRelationshipCountsStaySeparate() {
    Effect vendorEffect =
        new Effect(
            "VENDOR",
            id(1),
            "Vendor A",
            "Active",
            "Hypothetically unavailable",
            "x",
            "vendor:" + id(1));
    Effect relationshipEffect =
        new Effect(
            "VENDOR_RELATIONSHIP",
            id(1),
            "Vendor A / Cloud",
            "CONFIRMED",
            "Removed",
            "x",
            "relationship:" + id(1));
    Result duplicated =
        new Result(
            "VENDOR_UNAVAILABLE",
            id(1),
            "Vendor A",
            null,
            "hypothetical",
            NOW,
            List.of(),
            new Counts(1, 0, 1, 1, 0, 0, 0),
            List.of(vendorEffect, relationshipEffect),
            List.of(vendorEffect),
            new Counts(0, 0, 0, 0, 0, 0, 0),
            List.of(),
            List.of(),
            List.of(),
            new Excluded(0, 0, 0, 0, 0, 0, 0, List.of()),
            new Completeness(true, List.of()),
            "bounds");
    ScenarioSpec spec = new ScenarioSpec(ScenarioType.VENDOR_UNAVAILABLE, id(1), null);
    Comparison result =
        compare(
            List.of(
                new ScenarioOutcome(spec, duplicated, null),
                new ScenarioOutcome(spec, duplicated, null)));
    var counts = result.scenarioResults().get(0).affectedCountsByCategory();
    assertEquals(2, counts.size());
    assertTrue(counts.stream().allMatch(count -> count.distinctRecords() == 1));
    // Same UUID under two categories is two impacts, never merged.
    assertEquals(2, result.shared().size());
    assertEquals(2L, result.scenarioResults().get(0).totalAffectedRecords());
  }

  @Test
  void scenarioCountBoundsAreEnforced() {
    Snapshot snapshot = snapshot(false);
    ScenarioOutcome one = outcome(snapshot, ScenarioType.VENDOR_UNAVAILABLE, 1);
    assertThrows(IllegalArgumentException.class, () -> compare(List.of(one)));
    assertThrows(IllegalArgumentException.class, () -> compare(List.of(one, one, one, one, one)));
    assertEquals(2, ComparisonData.MIN_SCENARIOS);
    assertEquals(4, ComparisonData.MAX_SCENARIOS);
    assertTrue(SimulationData.MATERIALITY_OPTIONS.contains("Material"));
  }
}
