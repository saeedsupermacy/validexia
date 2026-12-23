package com.validexia.simulator.application;

import com.validexia.simulator.application.ComparisonData.CategoryCount;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.ComparisonData.ComparisonCompleteness;
import com.validexia.simulator.application.ComparisonData.EffectRef;
import com.validexia.simulator.application.ComparisonData.Impact;
import com.validexia.simulator.application.ComparisonData.Membership;
import com.validexia.simulator.application.ComparisonData.QuantitativeDifference;
import com.validexia.simulator.application.ComparisonData.ScenarioOutcome;
import com.validexia.simulator.application.ComparisonData.ScenarioResult;
import com.validexia.simulator.application.ComparisonData.ScenarioValue;
import com.validexia.simulator.application.ComparisonData.SourceConsistency;
import com.validexia.simulator.application.SimulationData.BeforeAfter;
import com.validexia.simulator.application.SimulationData.Effect;
import com.validexia.simulator.application.SimulationData.MaterialityCount;
import com.validexia.simulator.application.SimulationData.Result;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The pure scenario comparator (M3.17): engine outcomes in, comparison out. It runs no scenario
 * logic of its own — every count, effect and path comes verbatim from {@link SimulationEngine}
 * results over one shared snapshot — and it has no Spring, database, clock or writes. Output is
 * deterministic for the same outcomes, comparison id and timestamp.
 *
 * <p>Impacts are matched by stable ({@code recordType}, {@code recordId}) identity only. Shared
 * means present in every scenario; while any scenario is refused, shared cannot be established and
 * is reported empty with the reason, rather than relabelling "present in every completed scenario"
 * as shared. Quantitative metrics are marked comparable only when every completed scenario produced
 * them under the same definition over the same starting population.
 */
public final class ScenarioComparison {

  private record ImpactKey(String category, UUID recordId) {}

  private static final Comparator<Impact> IMPACT_ORDER =
      Comparator.comparing(Impact::category).thenComparing(impact -> impact.recordId().toString());

  /** Definitions for the engine's before/after count labels (same population every scenario). */
  private static final Map<String, String> BEFORE_AFTER_DEFINITIONS =
      Map.of(
          "Vendors referenced",
              "Distinct vendor ids referenced by eligible relationships, eligible associations or"
                  + " Active+Confirmed grants in the hypothetical state",
          "Arrangements referenced",
              "Distinct arrangement ids referenced by eligible associations in the hypothetical"
                  + " state",
          "Fourth parties referenced",
              "Distinct fourth-party ids referenced by eligible relationships in the hypothetical"
                  + " state",
          "Eligible vendor relationships",
              "CONFIRMED vendor relationships whose fourth party is not REVOKED/ENDED, remaining"
                  + " in the hypothetical state",
          "Eligible arrangement associations",
              "CONFIRMED arrangement associations with an eligible parent relationship and matching"
                  + " arrangement vendor, remaining in the hypothetical state",
          "Active confirmed access grants",
              "Access grants that are lifecycle Active and verification Confirmed, remaining in"
                  + " the hypothetical state",
          "Systems with recorded vendor access",
              "Distinct internal-system ids referenced by Active+Confirmed grants in the"
                  + " hypothetical state");

  public Comparison compare(
      List<ScenarioOutcome> outcomes,
      UUID comparisonId,
      Instant generatedAt,
      long snapshotRecords) {
    if (outcomes.size() < ComparisonData.MIN_SCENARIOS
        || outcomes.size() > ComparisonData.MAX_SCENARIOS) {
      throw new IllegalArgumentException(
          "a comparison needs "
              + ComparisonData.MIN_SCENARIOS
              + " to "
              + ComparisonData.MAX_SCENARIOS
              + " scenarios, got "
              + outcomes.size());
    }
    List<String> scenarioIds = new ArrayList<>();
    for (int i = 0; i < outcomes.size(); i++) {
      scenarioIds.add("scenario-" + (i + 1));
    }
    boolean anyRefused = outcomes.stream().anyMatch(outcome -> !outcome.completed());

    // Per-scenario affected ids by category, deduplicated by stable id.
    List<Map<String, Set<UUID>>> affectedByCategory = new ArrayList<>();
    List<Map<String, Set<UUID>>> directByCategory = new ArrayList<>();
    List<Map<String, Set<UUID>>> downstreamByCategory = new ArrayList<>();
    Set<String> allCategories = new TreeSet<>();
    for (ScenarioOutcome outcome : outcomes) {
      Map<String, Set<UUID>> affected = new TreeMap<>();
      Map<String, Set<UUID>> direct = new TreeMap<>();
      Map<String, Set<UUID>> downstream = new TreeMap<>();
      if (outcome.completed()) {
        collect(requireResult(outcome).directEffects(), affected, direct, allCategories);
        collect(requireResult(outcome).downstreamEffects(), affected, downstream, allCategories);
      }
      affectedByCategory.add(affected);
      directByCategory.add(direct);
      downstreamByCategory.add(downstream);
    }

    List<ScenarioResult> scenarioResults = new ArrayList<>();
    for (int i = 0; i < outcomes.size(); i++) {
      scenarioResults.add(
          scenarioResult(
              scenarioIds.get(i),
              outcomes.get(i),
              allCategories,
              affectedByCategory.get(i),
              directByCategory.get(i),
              downstreamByCategory.get(i)));
    }

    List<Impact> impacts = impacts(outcomes, scenarioIds);
    List<Impact> shared = new ArrayList<>();
    List<Impact> scenarioSpecific = new ArrayList<>();
    for (Impact impact : impacts) {
      boolean inEveryScenario =
          !anyRefused && impact.presentInScenarioIds().size() == outcomes.size();
      (inEveryScenario ? shared : scenarioSpecific).add(impact);
    }

    List<String> limitations = new ArrayList<>();
    limitations.add(
        "Each scenario is an independent single-change hypothetical over the same loaded records;"
            + " scenarios are not combined, sequenced or applied to one another.");
    limitations.add(
        "An impact listed as not affected in a scenario was not listed by that scenario's engine"
            + " result over confirmed/active records; it is not proof that no dependency exists.");
    if (anyRefused) {
      limitations.add(
          "At least one scenario was refused, so no impact can be established as shared by every"
              + " scenario; shared impacts are reported empty and refused scenarios are shown as"
              + " not evaluated rather than as zero or unaffected.");
    }
    limitations.add(
        "Counts describe recorded confirmed/active records only; unverified, terminal and"
            + " legacy name-only records are excluded per scenario and exposed in each scenario's"
            + " completeness and excluded counts.");

    List<String> refusedIds = new ArrayList<>();
    List<String> incompleteIds = new ArrayList<>();
    for (int i = 0; i < outcomes.size(); i++) {
      ScenarioOutcome outcome = outcomes.get(i);
      if (!outcome.completed()) {
        refusedIds.add(scenarioIds.get(i));
      } else if (!requireResult(outcome).completeness().complete()) {
        incompleteIds.add(scenarioIds.get(i));
      }
    }
    boolean complete = refusedIds.isEmpty() && incompleteIds.isEmpty();
    List<String> completenessLimitations = new ArrayList<>();
    if (!refusedIds.isEmpty()) {
      completenessLimitations.add(
          "Refused scenario(s) "
              + refusedIds
              + " were not evaluated; their absence from shared"
              + " and quantitative results is a refusal, not a zero.");
    }
    if (!incompleteIds.isEmpty()) {
      completenessLimitations.add(
          "Scenario(s) "
              + incompleteIds
              + " are incomplete: records excluded from the"
              + " confirmed/active starting state may understate recorded relationships (see each"
              + " scenario's excluded counts).");
    }
    if (complete) {
      completenessLimitations.add(
          "Every scenario completed over a starting state with no excluded records.");
    }

    return new Comparison(
        comparisonId,
        generatedAt,
        ComparisonData.NOTICE,
        List.copyOf(scenarioResults),
        List.copyOf(shared),
        List.copyOf(scenarioSpecific),
        quantitativeDifferences(outcomes, scenarioIds, allCategories, affectedByCategory),
        new SourceConsistency(
            true,
            snapshotRecords,
            "All scenarios were computed sequentially by the simulation engine over one in-memory"
                + " snapshot of "
                + snapshotRecords
                + " tenant records, loaded once for this comparison, so every scenario saw exactly"
                + " the same loaded records. The snapshot is assembled from sequential"
                + " tenant-guarded bulk reads rather than a single database transaction, so a"
                + " record changed by someone else while it loaded could be reflected unevenly"
                + " across source modules; it is not a reconstruction of any earlier state."),
        new ComparisonCompleteness(
            complete,
            List.copyOf(refusedIds),
            List.copyOf(incompleteIds),
            List.copyOf(completenessLimitations)),
        List.copyOf(limitations));
  }

  private static void collect(
      List<Effect> effects,
      Map<String, Set<UUID>> affected,
      Map<String, Set<UUID>> split,
      Set<String> allCategories) {
    for (Effect effect : effects) {
      allCategories.add(effect.recordType());
      affected
          .computeIfAbsent(effect.recordType(), key -> new LinkedHashSet<>())
          .add(effect.recordId());
      split
          .computeIfAbsent(effect.recordType(), key -> new LinkedHashSet<>())
          .add(effect.recordId());
    }
  }

  private static ScenarioResult scenarioResult(
      String scenarioId,
      ScenarioOutcome outcome,
      Set<String> allCategories,
      Map<String, Set<UUID>> affected,
      Map<String, Set<UUID>> direct,
      Map<String, Set<UUID>> downstream) {
    String type = outcome.spec().scenarioType().name();
    String label = outcome.spec().scenarioType().label();
    if (!outcome.completed()) {
      return new ScenarioResult(
          scenarioId,
          label + " (" + outcome.spec().targetId() + ")",
          type,
          outcome.spec().targetId(),
          null,
          outcome.spec().newMateriality(),
          "REFUSED",
          outcome.refusal(),
          List.of(),
          null,
          null,
          null,
          List.of(
              "This scenario was refused and not evaluated; it contributes no counts, and its"
                  + " absence elsewhere in the comparison is not a zero."),
          List.of());
    }
    Result result = requireResult(outcome);
    List<CategoryCount> counts = new ArrayList<>();
    long total = 0;
    for (String category : allCategories) {
      long distinct = size(affected.get(category));
      total += distinct;
      counts.add(
          new CategoryCount(
              category, distinct, size(direct.get(category)), size(downstream.get(category))));
    }
    Set<String> sourceRefs = new LinkedHashSet<>();
    result.directEffects().forEach(effect -> sourceRefs.add(effect.path()));
    result.downstreamEffects().forEach(effect -> sourceRefs.add(effect.path()));
    return new ScenarioResult(
        scenarioId,
        label + ": " + result.targetName(),
        type,
        outcome.spec().targetId(),
        result.targetName(),
        outcome.spec().newMateriality(),
        "COMPLETED",
        null,
        List.copyOf(counts),
        total,
        result,
        result.completeness(),
        result.completeness().limitations(),
        List.copyOf(sourceRefs));
  }

  /** The engine result of a completed outcome; refusal outcomes never reach the callers. */
  private static Result requireResult(ScenarioOutcome outcome) {
    return Objects.requireNonNull(outcome.result(), "completed outcome without a result");
  }

  private static long size(@Nullable Set<UUID> ids) {
    return ids == null ? 0 : ids.size();
  }

  /** Union of impacts across completed scenarios, matched by stable (category, recordId). */
  private static List<Impact> impacts(List<ScenarioOutcome> outcomes, List<String> scenarioIds) {
    Map<ImpactKey, String> labels = new LinkedHashMap<>();
    Map<ImpactKey, List<List<EffectRef>>> effectsByScenario = new LinkedHashMap<>();
    Map<ImpactKey, Set<String>> sourceRefs = new LinkedHashMap<>();
    for (int i = 0; i < outcomes.size(); i++) {
      ScenarioOutcome outcome = outcomes.get(i);
      if (!outcome.completed()) {
        continue;
      }
      addEffects(
          requireResult(outcome).directEffects(),
          true,
          i,
          outcomes.size(),
          labels,
          effectsByScenario,
          sourceRefs);
      addEffects(
          requireResult(outcome).downstreamEffects(),
          false,
          i,
          outcomes.size(),
          labels,
          effectsByScenario,
          sourceRefs);
    }
    List<Impact> impacts = new ArrayList<>();
    for (Map.Entry<ImpactKey, List<List<EffectRef>>> entry : effectsByScenario.entrySet()) {
      List<Membership> membership = new ArrayList<>();
      List<String> presentIn = new ArrayList<>();
      for (int i = 0; i < outcomes.size(); i++) {
        List<EffectRef> effects = entry.getValue().get(i);
        if (!outcomes.get(i).completed()) {
          membership.add(new Membership(scenarioIds.get(i), "NOT_EVALUATED", List.of()));
        } else if (effects.isEmpty()) {
          membership.add(new Membership(scenarioIds.get(i), "NOT_AFFECTED", List.of()));
        } else {
          membership.add(new Membership(scenarioIds.get(i), "PRESENT", List.copyOf(effects)));
          presentIn.add(scenarioIds.get(i));
        }
      }
      impacts.add(
          new Impact(
              entry.getKey().category(),
              entry.getKey().recordId(),
              Objects.requireNonNull(labels.get(entry.getKey())),
              List.copyOf(presentIn),
              List.copyOf(membership),
              List.copyOf(sourceRefs.get(entry.getKey()))));
    }
    impacts.sort(IMPACT_ORDER);
    return impacts;
  }

  private static void addEffects(
      List<Effect> effects,
      boolean direct,
      int scenarioIndex,
      int scenarioCount,
      Map<ImpactKey, String> labels,
      Map<ImpactKey, List<List<EffectRef>>> effectsByScenario,
      Map<ImpactKey, Set<String>> sourceRefs) {
    for (Effect effect : effects) {
      ImpactKey key = new ImpactKey(effect.recordType(), effect.recordId());
      labels.putIfAbsent(key, effect.recordName());
      List<List<EffectRef>> perScenario =
          effectsByScenario.computeIfAbsent(
              key,
              ignored -> {
                List<List<EffectRef>> lists = new ArrayList<>();
                for (int i = 0; i < scenarioCount; i++) {
                  lists.add(new ArrayList<>());
                }
                return lists;
              });
      perScenario
          .get(scenarioIndex)
          .add(
              new EffectRef(
                  direct, effect.before(), effect.after(), effect.explanation(), effect.path()));
      sourceRefs.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(effect.path());
    }
  }

  private static List<QuantitativeDifference> quantitativeDifferences(
      List<ScenarioOutcome> outcomes,
      List<String> scenarioIds,
      Set<String> allCategories,
      List<Map<String, Set<UUID>>> affectedByCategory) {
    List<QuantitativeDifference> differences = new ArrayList<>();

    // Engine before/after counts: identical labels, definitions and starting population (one
    // shared snapshot) in every completed scenario, so the hypothetical values are comparable.
    List<String> labels = new ArrayList<>();
    for (ScenarioOutcome outcome : outcomes) {
      if (outcome.completed()) {
        requireResult(outcome)
            .beforeAfterCounts()
            .forEach(
                count -> {
                  if (!labels.contains(count.label())) {
                    labels.add(count.label());
                  }
                });
      }
    }
    for (String label : labels) {
      List<ScenarioValue> values = new ArrayList<>();
      boolean comparable = true;
      for (int i = 0; i < outcomes.size(); i++) {
        ScenarioOutcome outcome = outcomes.get(i);
        BeforeAfter count = null;
        if (outcome.completed()) {
          for (BeforeAfter candidate : requireResult(outcome).beforeAfterCounts()) {
            if (candidate.label().equals(label)) {
              count = candidate;
            }
          }
        }
        if (count == null) {
          if (outcome.completed()) {
            comparable = false;
          }
          values.add(new ScenarioValue(scenarioIds.get(i), "NOT_EVALUATED", null, null));
        } else {
          values.add(
              new ScenarioValue(
                  scenarioIds.get(i), "VALUE", count.after(), count.after() - count.before()));
        }
      }
      differences.add(
          new QuantitativeDifference(
              label,
              BEFORE_AFTER_DEFINITIONS.getOrDefault(
                  label, "Engine before/after count with this label over the shared snapshot"),
              "records",
              comparable,
              List.copyOf(values),
              comparable
                  ? "Same definition and starting population in every completed scenario (one"
                      + " shared snapshot); value is the hypothetical count, change is against the"
                      + " shared starting count."
                  : "Not produced by every completed scenario, so only individual values are"
                      + " shown and no difference is claimed."));
    }

    // Affected-record counts by category: same definition (distinct stable ids listed in the
    // scenario's effects) in every completed scenario; explicit zero when none.
    for (String category : allCategories) {
      List<ScenarioValue> values = new ArrayList<>();
      for (int i = 0; i < outcomes.size(); i++) {
        if (!outcomes.get(i).completed()) {
          values.add(new ScenarioValue(scenarioIds.get(i), "NOT_EVALUATED", null, null));
        } else {
          values.add(
              new ScenarioValue(
                  scenarioIds.get(i),
                  "VALUE",
                  size(affectedByCategory.get(i).get(category)),
                  null));
        }
      }
      differences.add(
          new QuantitativeDifference(
              "Affected " + category + " records",
              "Distinct "
                  + category
                  + " record ids listed in the scenario's direct or downstream"
                  + " effects; entity and relationship categories are counted separately",
              "records",
              true,
              List.copyOf(values),
              "Same definition in every completed scenario; 0 means the completed scenario listed"
                  + " no affected record in this category."));
    }

    // Materiality distribution: only MATERIALITY_CHANGED produces it. Other scenario types do
    // not evaluate it, so in a mixed comparison these are individual values only.
    Set<String> materialities = new TreeSet<>();
    for (ScenarioOutcome outcome : outcomes) {
      if (outcome.completed()) {
        requireResult(outcome)
            .materialityDistributionAfter()
            .forEach(entry -> materialities.add(entry.materiality()));
      }
    }
    for (String materiality : materialities) {
      List<ScenarioValue> values = new ArrayList<>();
      boolean comparable = true;
      for (int i = 0; i < outcomes.size(); i++) {
        ScenarioOutcome outcome = outcomes.get(i);
        MaterialityCount after = null;
        MaterialityCount before = null;
        if (outcome.completed()) {
          for (MaterialityCount entry : requireResult(outcome).materialityDistributionAfter()) {
            if (entry.materiality().equals(materiality)) {
              after = entry;
            }
          }
          for (MaterialityCount entry : requireResult(outcome).materialityDistributionBefore()) {
            if (entry.materiality().equals(materiality)) {
              before = entry;
            }
          }
        }
        if (after == null) {
          if (outcome.completed()) {
            comparable = false;
          }
          values.add(new ScenarioValue(scenarioIds.get(i), "NOT_EVALUATED", null, null));
        } else {
          values.add(
              new ScenarioValue(
                  scenarioIds.get(i),
                  "VALUE",
                  after.arrangements(),
                  before == null ? null : after.arrangements() - before.arrangements()));
        }
      }
      differences.add(
          new QuantitativeDifference(
              "Arrangements with materiality " + materiality + " (hypothetical)",
              "Arrangements counted under the stored materiality value "
                  + materiality
                  + " after the hypothetical change, over all of the tenant's arrangements",
              "arrangements",
              comparable,
              List.copyOf(values),
              comparable
                  ? "Every completed scenario produced this distribution under the same definition."
                  : "Only materiality-change scenarios produce this distribution; other scenarios"
                      + " do not evaluate it, so individual values only are shown and no"
                      + " difference is claimed."));
    }
    return List.copyOf(differences);
  }
}
