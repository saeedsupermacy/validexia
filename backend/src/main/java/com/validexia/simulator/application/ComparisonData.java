package com.validexia.simulator.application;

import com.validexia.simulator.application.SimulationData.Completeness;
import com.validexia.simulator.application.SimulationData.Result;
import com.validexia.simulator.application.SimulationData.ScenarioType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Scenario comparison records (M3.17): a pure, read-only comparison of 2–4 single-change previews
 * produced by the existing M3.10 {@link SimulationEngine} over one shared tenant snapshot. Nothing
 * here is persisted: {@code comparisonId} is a non-persisted identifier for this response only, no
 * history is kept, and no domain record or audit event is written.
 *
 * <p>Semantics: impacts are matched across scenarios by stable identity only — the pair ({@code
 * category}, {@code recordId}) from the engine's effects — never by name similarity. Entity
 * categories (VENDOR, FOURTH_PARTY, ARRANGEMENT, INTERNAL_SYSTEM) and relationship categories
 * (VENDOR_RELATIONSHIP, ARRANGEMENT_ASSOCIATION, ACCESS_GRANT) are counted separately and never
 * merged. Missing is never zero: a completed scenario with no affected record in a category reports
 * an explicit {@code 0}; a record absent from a completed scenario's effects is {@code
 * NOT_AFFECTED} (not listed by that scenario — not proof of no dependency); a refused scenario is
 * {@code NOT_EVALUATED} and contributes no counts at all. Shared impacts require the same stable
 * identity in every scenario, so while any scenario is refused no impact can be called shared.
 */
public final class ComparisonData {

  private ComparisonData() {}

  /** Verbatim notice carried by every comparison response and shown in the workspace. */
  public static final String NOTICE =
      "Scenario comparisons are deterministic simulations based on currently stored Validexia"
          + " records and explicit user-selected assumptions. They do not predict likelihood,"
          + " establish financial loss or represent external monitoring.";

  public static final int MIN_SCENARIOS = 2;
  public static final int MAX_SCENARIOS = 4;

  /** One validated scenario selection: a supported type, a target id, and its only parameter. */
  public record ScenarioSpec(
      ScenarioType scenarioType, UUID targetId, @Nullable String newMateriality) {}

  /** Why the engine refused one scenario; the other scenarios still complete. */
  public record Refusal(String code, String message) {}

  /**
   * One scenario's outcome as handed to the pure comparator: either the engine {@link Result} or
   * the {@link Refusal} the engine raised, never both and never neither.
   */
  public record ScenarioOutcome(
      ScenarioSpec spec, @Nullable Result result, @Nullable Refusal refusal) {

    public ScenarioOutcome {
      if ((result == null) == (refusal == null)) {
        throw new IllegalArgumentException(
            "a scenario outcome carries exactly one of result or refusal");
      }
    }

    public boolean completed() {
      return result != null;
    }
  }

  /**
   * Affected-record count for one effect category in one scenario. {@code distinctRecords} counts
   * distinct stable record ids across direct and downstream effects (an id listed twice counts
   * once); the direct/downstream split counts distinct ids in each list. A completed scenario lists
   * every category seen in any completed scenario, with an explicit zero where it affected none —
   * zero is stated, never implied by absence.
   */
  public record CategoryCount(
      String category, long distinctRecords, long directRecords, long downstreamRecords) {}

  /** Per-scenario summary plus the full engine result (or refusal) for traceability. */
  public record ScenarioResult(
      String scenarioId,
      String name,
      String scenarioType,
      UUID targetId,
      @Nullable String targetName,
      @Nullable String newMateriality,
      String status,
      @Nullable Refusal refusal,
      List<CategoryCount> affectedCountsByCategory,
      @Nullable Long totalAffectedRecords,
      @Nullable Result result,
      @Nullable Completeness completeness,
      List<String> limitations,
      List<String> sourceRefs) {}

  /** One engine effect as it appears for one impact in one scenario. */
  public record EffectRef(
      boolean direct, String before, String after, String explanation, String path) {}

  /**
   * Whether one impact appears in one scenario: {@code PRESENT} (listed in its effects), {@code
   * NOT_AFFECTED} (scenario completed and did not list it) or {@code NOT_EVALUATED} (scenario was
   * refused, so nothing is claimed either way).
   */
  public record Membership(String scenarioId, String state, List<EffectRef> effects) {}

  /**
   * One affected record identified by stable ({@code category}, {@code recordId}), with its
   * membership in every compared scenario and the recorded source paths that produced it.
   */
  public record Impact(
      String category,
      UUID recordId,
      String label,
      List<String> presentInScenarioIds,
      List<Membership> membership,
      List<String> sourceRefs) {}

  /** One scenario's value for one metric; {@code value} is null unless state is {@code VALUE}. */
  public record ScenarioValue(
      String scenarioId, String state, @Nullable Long value, @Nullable Long changeFromStarting) {}

  /**
   * One quantitative metric across scenarios. {@code comparable} is true only when every completed
   * scenario produced the metric under the same definition over the same starting population (one
   * shared snapshot); otherwise the individual values are shown with {@code NOT_EVALUATED} where a
   * scenario does not produce the metric, and no difference is claimed. An explicit {@code 0} is a
   * value, distinct from {@code NOT_EVALUATED}.
   */
  public record QuantitativeDifference(
      String metric,
      String definition,
      String unit,
      boolean comparable,
      List<ScenarioValue> values,
      String note) {}

  /**
   * The actual consistency guarantee, stated honestly: all scenarios are computed sequentially by
   * the engine over one in-memory snapshot loaded once for this comparison. The snapshot itself is
   * assembled from sequential tenant-guarded bulk reads, not a single database transaction, so a
   * record changed by someone else mid-load could be reflected unevenly across source modules — but
   * every scenario in this response sees exactly the same loaded records.
   */
  public record SourceConsistency(
      boolean sharedSnapshot, long snapshotRecords, String description) {}

  /** Overall completeness: refusals and per-scenario incompleteness are exposed, never hidden. */
  public record ComparisonCompleteness(
      boolean complete,
      List<String> refusedScenarioIds,
      List<String> incompleteScenarioIds,
      List<String> limitations) {}

  /** The full comparison response. Nothing in it was persisted. */
  public record Comparison(
      UUID comparisonId,
      Instant generatedAt,
      String notice,
      List<ScenarioResult> scenarioResults,
      List<Impact> shared,
      List<Impact> scenarioSpecific,
      List<QuantitativeDifference> quantitativeDifferences,
      SourceConsistency sourceConsistency,
      ComparisonCompleteness completeness,
      List<String> limitations) {}
}
