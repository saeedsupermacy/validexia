package com.validexia.scenariodecisions.application;

import com.validexia.platform.errors.ApiException;
import com.validexia.simulator.application.ComparisonData;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.ComparisonData.Impact;
import com.validexia.simulator.application.ComparisonData.ScenarioResult;
import com.validexia.simulator.application.SimulationData.Result;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds and validates the bounded historical comparison snapshot stored on a scenario decision
 * package (M3.18).
 *
 * <p>The snapshot is built only from a {@link Comparison} the server just recomputed through the
 * M3.17/M3.10 engine from validated scenario definitions — browser-supplied comparison payloads are
 * never accepted, so a client cannot fabricate outcomes, counts, or source references. It is
 * labelled historical with its generation time, carries the comparison notice verbatim, and is
 * never recalculated afterwards: later source changes do not rewrite it, and a source record that
 * no longer exists is still understandable from the stored labels and stable ids.
 *
 * <p>Bounds are explicit and truncation is never silent: impact lists, effects per membership, and
 * source references are capped, omitted counts are recorded in {@code truncation} and in the
 * limitations, and the serialized snapshot must fit {@link #MAX_SNAPSHOT_BYTES} (the database
 * enforces the same bound). Refused scenarios are preserved as refused with their reason, never as
 * zero or unaffected.
 */
public final class ScenarioSnapshot {

  public static final int SCHEMA_VERSION = 1;
  public static final String KIND = "SCENARIO_COMPARISON_SNAPSHOT";
  public static final int MAX_SNAPSHOT_BYTES = 524_288;

  private static final Set<String> SCENARIO_TYPES =
      Set.of(
          "VENDOR_UNAVAILABLE", "FOURTH_PARTY_UNAVAILABLE", "GRANT_REVOKED", "MATERIALITY_CHANGED");

  /** Claim keys a simulation snapshot must never carry, at any depth. */
  private static final Set<String> FORBIDDEN_KEYS =
      Set.of(
          "probability",
          "likelihood",
          "financialLoss",
          "expectedLoss",
          "lossEstimate",
          "score",
          "ranking",
          "prediction",
          "predictedImpact");

  private record Caps(int impactsPerList, int effectsPerMembership, int sourceRefsPerImpact) {}

  private static final List<Caps> CAP_LADDER =
      List.of(new Caps(250, 10, 20), new Caps(100, 3, 5), new Caps(25, 1, 2));

  private final ObjectMapper json = new ObjectMapper();

  /** Builds the snapshot for a freshly recomputed comparison and validates the result. */
  public ObjectNode build(Comparison comparison) {
    for (Caps caps : CAP_LADDER) {
      ObjectNode snapshot = buildWithCaps(comparison, caps);
      if (json.writeValueAsString(snapshot).getBytes(StandardCharsets.UTF_8).length
          <= MAX_SNAPSHOT_BYTES) {
        validate(snapshot);
        return snapshot;
      }
    }
    throw ApiException.validation(
        "this comparison is too large to capture as a bounded decision-package snapshot;"
            + " compare fewer or narrower scenarios");
  }

  private ObjectNode buildWithCaps(Comparison comparison, Caps caps) {
    ObjectNode root = json.createObjectNode();
    root.put("schemaVersion", SCHEMA_VERSION);
    root.put("kind", KIND);
    root.put("historical", true);
    root.put(
        "historicalNote",
        "Historical snapshot captured when this package was created. It is not live data, is"
            + " never recalculated, and does not change when source records change.");
    root.put("notice", comparison.notice());
    root.put("comparisonId", comparison.comparisonId().toString());
    root.put("generatedAt", comparison.generatedAt().toString());

    ArrayNode scenarios = root.putArray("scenarios");
    Set<String> allSourceRefs = new LinkedHashSet<>();
    for (ScenarioResult result : comparison.scenarioResults()) {
      scenarios.add(scenarioNode(result, caps));
      result.sourceRefs().stream().limit(caps.sourceRefsPerImpact()).forEach(allSourceRefs::add);
    }

    int sharedOmitted = Math.max(0, comparison.shared().size() - caps.impactsPerList());
    int specificOmitted = Math.max(0, comparison.scenarioSpecific().size() - caps.impactsPerList());
    root.set("shared", impactsNode(comparison.shared(), caps, allSourceRefs));
    root.set("scenarioSpecific", impactsNode(comparison.scenarioSpecific(), caps, allSourceRefs));
    root.set("quantitativeDifferences", json.valueToTree(comparison.quantitativeDifferences()));
    root.set("sourceConsistency", json.valueToTree(comparison.sourceConsistency()));
    root.set("completeness", json.valueToTree(comparison.completeness()));

    ArrayNode limitations = root.putArray("limitations");
    comparison.limitations().forEach(limitations::add);
    if (sharedOmitted > 0 || specificOmitted > 0) {
      limitations.add(
          "Snapshot bound: "
              + sharedOmitted
              + " shared and "
              + specificOmitted
              + " scenario-specific impacts were omitted from this stored snapshot;"
              + " per-scenario affected counts above remain complete.");
    }

    ArrayNode sourceRefs = root.putArray("sourceRefs");
    allSourceRefs.stream().limit(200).forEach(sourceRefs::add);

    ObjectNode truncation = root.putObject("truncation");
    truncation.put("sharedImpactsTotal", comparison.shared().size());
    truncation.put("sharedImpactsOmitted", sharedOmitted);
    truncation.put("scenarioSpecificImpactsTotal", comparison.scenarioSpecific().size());
    truncation.put("scenarioSpecificImpactsOmitted", specificOmitted);
    truncation.put("effectsPerMembershipCap", caps.effectsPerMembership());
    truncation.put("sourceRefsPerImpactCap", caps.sourceRefsPerImpact());
    return root;
  }

  private ObjectNode scenarioNode(ScenarioResult result, Caps caps) {
    ObjectNode node = json.createObjectNode();
    node.put("scenarioId", result.scenarioId());
    node.put("name", result.name());
    node.put("scenarioType", result.scenarioType());
    node.put("targetId", result.targetId().toString());
    if (result.targetName() == null) {
      node.putNull("targetName");
    } else {
      node.put("targetName", result.targetName());
    }
    if (result.newMateriality() == null) {
      node.putNull("newMateriality");
    } else {
      node.put("newMateriality", result.newMateriality());
    }
    node.put("status", result.status());
    node.set(
        "refusal", result.refusal() == null ? json.nullNode() : json.valueToTree(result.refusal()));
    node.set("affectedCountsByCategory", json.valueToTree(result.affectedCountsByCategory()));
    if (result.totalAffectedRecords() == null) {
      node.putNull("totalAffectedRecords");
    } else {
      node.put("totalAffectedRecords", result.totalAffectedRecords());
    }
    node.set(
        "completeness",
        result.completeness() == null ? json.nullNode() : json.valueToTree(result.completeness()));
    ArrayNode limitations = node.putArray("limitations");
    result.limitations().forEach(limitations::add);
    ArrayNode sourceRefs = node.putArray("sourceRefs");
    result.sourceRefs().stream().limit(caps.sourceRefsPerImpact()).forEach(sourceRefs::add);
    node.set("resultSummary", resultSummaryNode(result.result()));
    return node;
  }

  /**
   * The engine outcome without duplicating every effect: effects themselves are carried by the
   * shared/scenario-specific impact memberships, so the summary keeps counts, assumptions,
   * distributions, exclusions, and bounds.
   */
  private JsonNode resultSummaryNode(@Nullable Result result) {
    if (result == null) {
      return json.nullNode();
    }
    ObjectNode node = json.createObjectNode();
    node.put("hypotheticalStatement", result.hypotheticalStatement());
    ArrayNode assumptions = node.putArray("assumptions");
    result.assumptions().forEach(assumptions::add);
    node.set("startingCounts", json.valueToTree(result.startingCounts()));
    node.set("unchangedCounts", json.valueToTree(result.unchangedCounts()));
    node.set("beforeAfterCounts", json.valueToTree(result.beforeAfterCounts()));
    node.set(
        "materialityDistributionBefore", json.valueToTree(result.materialityDistributionBefore()));
    node.set(
        "materialityDistributionAfter", json.valueToTree(result.materialityDistributionAfter()));
    node.set("excluded", json.valueToTree(result.excluded()));
    node.put("directEffectCount", result.directEffects().size());
    node.put("downstreamEffectCount", result.downstreamEffects().size());
    node.put("boundsNote", result.boundsNote());
    return node;
  }

  private ArrayNode impactsNode(List<Impact> impacts, Caps caps, Set<String> allSourceRefs) {
    ArrayNode array = json.createArrayNode();
    for (Impact impact : impacts.stream().limit(caps.impactsPerList()).toList()) {
      ObjectNode node = json.createObjectNode();
      node.put("category", impact.category());
      node.put("recordId", impact.recordId().toString());
      node.put("label", impact.label());
      ArrayNode presentIn = node.putArray("presentInScenarioIds");
      impact.presentInScenarioIds().forEach(presentIn::add);
      ArrayNode membership = node.putArray("membership");
      for (ComparisonData.Membership entry : impact.membership()) {
        ObjectNode membershipNode = json.createObjectNode();
        membershipNode.put("scenarioId", entry.scenarioId());
        membershipNode.put("state", entry.state());
        membershipNode.set(
            "effects",
            json.valueToTree(entry.effects().stream().limit(caps.effectsPerMembership()).toList()));
        membershipNode.put(
            "effectsOmitted", Math.max(0, entry.effects().size() - caps.effectsPerMembership()));
        membership.add(membershipNode);
      }
      ArrayNode sourceRefs = node.putArray("sourceRefs");
      impact.sourceRefs().stream().limit(caps.sourceRefsPerImpact()).forEach(sourceRefs::add);
      impact.sourceRefs().stream().limit(caps.sourceRefsPerImpact()).forEach(allSourceRefs::add);
      array.add(node);
    }
    return array;
  }

  /**
   * Validates a stored snapshot before submission (and the freshly built one at creation).
   * Unsupported schema versions and malformed or claim-carrying snapshots are rejected whole.
   */
  public void validate(JsonNode snapshot) {
    if (snapshot == null || !snapshot.isObject()) {
      throw ApiException.validation("comparison snapshot is missing or malformed");
    }
    if (snapshot.path("schemaVersion").asInt(-1) != SCHEMA_VERSION) {
      throw ApiException.validation(
          "unsupported comparison snapshot schema version: "
              + snapshot.path("schemaVersion").asText("missing"));
    }
    if (!KIND.equals(snapshot.path("kind").asText())) {
      throw ApiException.validation("comparison snapshot kind is not recognized");
    }
    if (!snapshot.path("historical").asBoolean(false)) {
      throw ApiException.validation("comparison snapshot is not labelled historical");
    }
    if (snapshot.path("notice").asText("").isBlank()) {
      throw ApiException.validation("comparison snapshot is missing its notice");
    }
    try {
      Instant.parse(snapshot.path("generatedAt").asText(""));
    } catch (DateTimeParseException e) {
      throw ApiException.validation("comparison snapshot generatedAt is missing or invalid");
    }
    JsonNode scenarios = snapshot.path("scenarios");
    if (!scenarios.isArray()
        || scenarios.size() < ComparisonData.MIN_SCENARIOS
        || scenarios.size() > ComparisonData.MAX_SCENARIOS) {
      throw ApiException.validation("comparison snapshot must carry 2 to 4 scenarios");
    }
    for (JsonNode scenario : scenarios) {
      validateScenario(scenario);
    }
    if (!snapshot.path("shared").isArray() || !snapshot.path("scenarioSpecific").isArray()) {
      throw ApiException.validation("comparison snapshot is missing shared/specific impacts");
    }
    if (!snapshot.path("sourceConsistency").isObject()
        || !snapshot.path("completeness").isObject()
        || !snapshot.path("limitations").isArray()) {
      throw ApiException.validation(
          "comparison snapshot is missing consistency, completeness, or limitations");
    }
    rejectForbiddenKeys(snapshot);
    if (json.writeValueAsString(snapshot).getBytes(StandardCharsets.UTF_8).length
        > MAX_SNAPSHOT_BYTES) {
      throw ApiException.validation("comparison snapshot exceeds the size bound");
    }
  }

  private void validateScenario(JsonNode scenario) {
    if (!scenario.isObject() || !SCENARIO_TYPES.contains(scenario.path("scenarioType").asText())) {
      throw ApiException.validation("comparison snapshot carries an unsupported scenario type");
    }
    try {
      UUID.fromString(scenario.path("targetId").asText(""));
    } catch (IllegalArgumentException e) {
      throw ApiException.validation("comparison snapshot scenario target is not a valid id");
    }
    String status = scenario.path("status").asText("");
    boolean refused = "REFUSED".equals(status);
    if (!refused && !"COMPLETED".equals(status)) {
      throw ApiException.validation("comparison snapshot scenario has an unknown status");
    }
    boolean hasRefusal = scenario.path("refusal").isObject();
    if (refused != hasRefusal) {
      throw ApiException.validation(
          "comparison snapshot refused scenario must carry its refusal, and only refused"
              + " scenarios may");
    }
    if (refused && scenario.path("refusal").path("message").asText("").isBlank()) {
      throw ApiException.validation("comparison snapshot refusal is missing its reason");
    }
  }

  private void rejectForbiddenKeys(JsonNode node) {
    if (node.isObject()) {
      for (String field : node.propertyNames()) {
        if (FORBIDDEN_KEYS.contains(field)) {
          throw ApiException.validation(
              "comparison snapshot must not carry a '" + field + "' claim");
        }
        rejectForbiddenKeys(node.get(field));
      }
    } else if (node.isArray()) {
      node.forEach(this::rejectForbiddenKeys);
    }
  }
}
