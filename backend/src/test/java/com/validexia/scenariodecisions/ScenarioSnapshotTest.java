package com.validexia.scenariodecisions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.platform.errors.ApiException;
import com.validexia.scenariodecisions.application.ScenarioSnapshot;
import com.validexia.simulator.application.ComparisonData;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.ComparisonData.ComparisonCompleteness;
import com.validexia.simulator.application.ComparisonData.EffectRef;
import com.validexia.simulator.application.ComparisonData.Impact;
import com.validexia.simulator.application.ComparisonData.Membership;
import com.validexia.simulator.application.ComparisonData.Refusal;
import com.validexia.simulator.application.ComparisonData.ScenarioResult;
import com.validexia.simulator.application.ComparisonData.SourceConsistency;
import com.validexia.simulator.application.SimulationData.Completeness;
import com.validexia.simulator.application.SimulationData.Counts;
import com.validexia.simulator.application.SimulationData.Effect;
import com.validexia.simulator.application.SimulationData.Excluded;
import com.validexia.simulator.application.SimulationData.Result;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Pure snapshot builder/validator tests (M3.18): a valid recomputed comparison becomes a bounded,
 * historical, labelled snapshot; refused scenarios are preserved as refused; truncation is
 * explicit; unsupported, malformed, or claim-carrying snapshots are rejected.
 */
class ScenarioSnapshotTest {

  private final ScenarioSnapshot snapshots = new ScenarioSnapshot();
  private final UUID vendorId = UUID.randomUUID();
  private final UUID entityId = UUID.randomUUID();

  private Result result(String type, UUID targetId, String targetName) {
    return new Result(
        type,
        targetId,
        targetName,
        null,
        "Hypothetical only: nothing was changed.",
        Instant.parse("2026-12-23T10:00:00Z"),
        List.of("Confirmed records only."),
        new Counts(1, 1, 1, 1, 1, 1, 1),
        List.of(
            new Effect(
                "VENDOR_RELATIONSHIP",
                UUID.randomUUID(),
                "Vendor A -> Cloud",
                "CONFIRMED",
                "Would leave",
                "Relationship depends on the target.",
                "vendor:" + vendorId + " -> relationship:x")),
        List.of(),
        new Counts(0, 1, 1, 0, 0, 1, 1),
        List.of(),
        List.of(),
        List.of(),
        new Excluded(0, 0, 0, 0, 0, 0, 0, List.of()),
        new Completeness(true, List.of()),
        "Bounds note.");
  }

  private ScenarioResult completed(String id, String type, UUID targetId, String name) {
    return new ScenarioResult(
        id,
        name,
        type,
        targetId,
        name,
        null,
        "COMPLETED",
        null,
        List.of(),
        1L,
        result(type, targetId, name),
        new Completeness(true, List.of()),
        List.of(),
        List.of("vendor:" + vendorId));
  }

  private ScenarioResult refused(String id) {
    return new ScenarioResult(
        id,
        "Grant revoked: missing",
        "GRANT_REVOKED",
        UUID.randomUUID(),
        null,
        null,
        "REFUSED",
        new Refusal("TARGET_NOT_FOUND", "grant not found in tenant"),
        List.of(),
        null,
        null,
        null,
        List.of("Not evaluated."),
        List.of());
  }

  private Comparison comparison(List<ScenarioResult> scenarios, List<Impact> specific) {
    boolean anyRefused = scenarios.stream().anyMatch(s -> "REFUSED".equals(s.status()));
    return new Comparison(
        UUID.randomUUID(),
        Instant.parse("2026-12-23T10:00:00Z"),
        ComparisonData.NOTICE,
        scenarios,
        List.of(),
        specific,
        List.of(),
        new SourceConsistency(true, 7, "One shared snapshot."),
        new ComparisonCompleteness(
            !anyRefused,
            anyRefused ? List.of("scenario-2") : List.of(),
            List.of(),
            anyRefused ? List.of("A scenario was refused.") : List.of()),
        List.of("Simulations are not production changes."));
  }

  @Test
  void buildsHistoricalBoundedSnapshotFromRecomputedComparison() {
    ObjectNode snapshot =
        snapshots.build(
            comparison(
                List.of(
                    completed("scenario-1", "VENDOR_UNAVAILABLE", vendorId, "Vendor A"),
                    completed("scenario-2", "FOURTH_PARTY_UNAVAILABLE", entityId, "Cloud")),
                List.of()));
    assertEquals(1, snapshot.path("schemaVersion").asInt());
    assertTrue(snapshot.path("historical").asBoolean());
    assertEquals(ComparisonData.NOTICE, snapshot.path("notice").asText());
    assertEquals(2, snapshot.path("scenarios").size());
    assertEquals("Vendor A", snapshot.path("scenarios").get(0).path("targetName").asText());
    assertEquals(
        1,
        snapshot.path("scenarios").get(0).path("resultSummary").path("directEffectCount").asInt());
    assertEquals(0, snapshot.path("truncation").path("sharedImpactsOmitted").asInt());
    snapshots.validate(snapshot);
  }

  @Test
  void refusedScenarioIsPreservedAsRefusedNeverZero() {
    ObjectNode snapshot =
        snapshots.build(
            comparison(
                List.of(
                    completed("scenario-1", "VENDOR_UNAVAILABLE", vendorId, "Vendor A"),
                    refused("scenario-2")),
                List.of()));
    var scenario = snapshot.path("scenarios").get(1);
    assertEquals("REFUSED", scenario.path("status").asText());
    assertEquals("TARGET_NOT_FOUND", scenario.path("refusal").path("code").asText());
    assertTrue(scenario.path("totalAffectedRecords").isNull());
    assertTrue(scenario.path("resultSummary").isNull());
    assertEquals(
        "scenario-2", snapshot.path("completeness").path("refusedScenarioIds").get(0).asText());
  }

  @Test
  void truncationIsExplicitWhenImpactsExceedTheCap() {
    List<Impact> impacts = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      impacts.add(
          new Impact(
              "VENDOR",
              UUID.randomUUID(),
              "Vendor " + i,
              List.of("scenario-1"),
              List.of(
                  new Membership(
                      "scenario-1",
                      "PRESENT",
                      List.of(new EffectRef(true, "Active", "Unavailable", "x", "vendor:x"))),
                  new Membership("scenario-2", "NOT_AFFECTED", List.of())),
              List.of("vendor:x")));
    }
    ObjectNode snapshot =
        snapshots.build(
            comparison(
                List.of(
                    completed("scenario-1", "VENDOR_UNAVAILABLE", vendorId, "Vendor A"),
                    completed("scenario-2", "FOURTH_PARTY_UNAVAILABLE", entityId, "Cloud")),
                impacts));
    assertEquals(250, snapshot.path("scenarioSpecific").size());
    assertEquals(50, snapshot.path("truncation").path("scenarioSpecificImpactsOmitted").asInt());
    assertTrue(
        snapshot.path("limitations").toString().contains("omitted from this stored snapshot"));
  }

  @Test
  void validateRejectsUnsupportedMalformedAndClaimCarryingSnapshots() {
    ObjectNode snapshot =
        snapshots.build(
            comparison(
                List.of(
                    completed("scenario-1", "VENDOR_UNAVAILABLE", vendorId, "Vendor A"),
                    completed("scenario-2", "FOURTH_PARTY_UNAVAILABLE", entityId, "Cloud")),
                List.of()));

    ObjectNode unsupported = snapshot.deepCopy();
    unsupported.put("schemaVersion", 99);
    ApiException error = assertThrows(ApiException.class, () -> snapshots.validate(unsupported));
    assertTrue(error.getMessage().contains("unsupported"));

    ObjectNode notHistorical = snapshot.deepCopy();
    notHistorical.put("historical", false);
    assertThrows(ApiException.class, () -> snapshots.validate(notHistorical));

    ObjectNode claim = snapshot.deepCopy();
    claim.put("probability", 0.5);
    error = assertThrows(ApiException.class, () -> snapshots.validate(claim));
    assertTrue(error.getMessage().contains("probability"));

    ObjectNode nestedClaim = snapshot.deepCopy();
    ((ObjectNode) nestedClaim.path("completeness")).put("financialLoss", 1000);
    assertThrows(ApiException.class, () -> snapshots.validate(nestedClaim));

    ObjectNode refusedWithoutReason =
        snapshots.build(
            comparison(
                List.of(
                    completed("scenario-1", "VENDOR_UNAVAILABLE", vendorId, "Vendor A"),
                    refused("scenario-2")),
                List.of()));
    ((ObjectNode) refusedWithoutReason.path("scenarios").get(1)).putNull("refusal");
    assertThrows(ApiException.class, () -> snapshots.validate(refusedWithoutReason));

    ObjectNode oneScenario = snapshot.deepCopy();
    ((ArrayNode) oneScenario.path("scenarios")).remove(1);
    assertThrows(ApiException.class, () -> snapshots.validate(oneScenario));
  }
}
