package com.validexia.simulator.application;

import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.fourthparties.application.FourthPartyData;
import com.validexia.vendors.application.VendorData;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Risk Flight Simulator records (M3.10): a read-only, in-memory hypothetical preview over the
 * tenant's confirmed/active records. A preview never creates, updates, revokes or deletes a record,
 * writes no audit event and saves no scenario. Results are counts, distributions and per-record
 * before/after states with traceable ids and paths only.
 *
 * <p>The starting state reuses the M3.8 concentration eligibility semantics exactly: a vendor
 * relationship is eligible when it is CONFIRMED and its fourth-party entity is not terminal
 * (REVOKED/ENDED); an arrangement association is eligible when it is CONFIRMED, its parent vendor
 * relationship is eligible, and the arrangement's vendor matches the relationship's vendor; an
 * access grant is in the starting state when its lifecycle is Active and its verification is
 * Confirmed. Materiality is the stored vocabulary ({@code Material} / {@code Not Material}), shown
 * as recorded and never computed. Legacy dependent-system names are name-only records: they are
 * counted as excluded and never matched to a fourth party or a system. No fourth-party-to-system
 * relationship is recorded anywhere in the platform, so none is simulated.
 */
public final class SimulationData {

  private SimulationData() {}

  /** Stored materiality vocabulary (V18 check constraint); the only values a scenario may use. */
  public static final List<String> MATERIALITY_OPTIONS = List.of("Material", "Not Material");

  /** The four single-change hypothetical scenarios. */
  public enum ScenarioType {
    VENDOR_UNAVAILABLE(
        "Vendor unavailable",
        "Hypothetically treat one Active vendor as unavailable and show which confirmed"
            + " relationships, arrangement associations and recorded access context would leave"
            + " the confirmed/active starting state.",
        "VENDOR",
        false),
    FOURTH_PARTY_UNAVAILABLE(
        "Fourth party unavailable",
        "Hypothetically treat one CONFIRMED fourth party as unavailable and show which confirmed"
            + " vendor relationships and arrangement associations would leave the"
            + " confirmed/active starting state. Vendor system access context is unchanged: no"
            + " fourth-party-to-system relationship is recorded.",
        "FOURTH_PARTY",
        false),
    GRANT_REVOKED(
        "Access grant revoked",
        "Hypothetically revoke one Active, Confirmed access grant and show the recorded"
            + " vendor-to-system access context that would be removed. The system itself is not"
            + " shown as unavailable.",
        "ACCESS_GRANT",
        false),
    MATERIALITY_CHANGED(
        "Arrangement materiality changed",
        "Hypothetically change one arrangement's stored materiality determination to the other"
            + " stored value and show the confirmed associations whose arrangement context would"
            + " carry the new value, with before/after materiality counts.",
        "ARRANGEMENT",
        true);

    private final String label;
    private final String description;
    private final String targetType;
    private final boolean requiresMateriality;

    ScenarioType(String label, String description, String targetType, boolean requiresMateriality) {
      this.label = label;
      this.description = description;
      this.targetType = targetType;
      this.requiresMateriality = requiresMateriality;
    }

    public String label() {
      return label;
    }

    public String description() {
      return description;
    }

    public String targetType() {
      return targetType;
    }

    public boolean requiresMateriality() {
      return requiresMateriality;
    }
  }

  /** One scenario type as offered to the caller. */
  public record ScenarioTypeInfo(
      String type,
      String label,
      String description,
      String targetType,
      boolean requiresMateriality,
      List<String> materialityOptions) {}

  /** One eligible target record for a scenario. */
  public record Target(UUID id, String name, String detail) {}

  /**
   * Eligible targets for a scenario, bounded: at most the service cap is returned, {@code
   * totalTargets} always carries the full eligible count and {@code truncated} says explicitly when
   * the list was cut — truncation is never silent.
   */
  public record Targets(
      String scenarioType, List<Target> targets, long totalTargets, boolean truncated) {}

  /**
   * One consistent read of the source modules, assembled by the service from the existing
   * tenant-guarded bulk reads and handed to the pure engine. The engine's only input besides the
   * scenario parameters and the caller's timestamp.
   */
  public record Snapshot(
      List<VendorData> vendors,
      List<VendorData.DependentSystemRecord> dependentSystemNames,
      List<ArrangementData> arrangements,
      List<SystemData> systems,
      List<GrantData> grants,
      List<FourthPartyData.Entity> fourthParties,
      List<FourthPartyData.VendorRelationship> relationships,
      List<FourthPartyData.ArrangementAssociation> associations) {

    /** Total source records; the input bound is checked against this count. */
    public long totalRecords() {
      return (long) vendors.size()
          + dependentSystemNames.size()
          + arrangements.size()
          + systems.size()
          + grants.size()
          + fourthParties.size()
          + relationships.size()
          + associations.size();
    }
  }

  /**
   * Starting-state counts. Vendor/arrangement/fourth-party/system counts are distinct ids
   * referenced by the eligible relationships, eligible associations and Active+Confirmed grants;
   * the relationship/association/grant counts are eligible row counts.
   */
  public record Counts(
      long vendors,
      long arrangements,
      long fourthParties,
      long eligibleRelationships,
      long eligibleAssociations,
      long activeConfirmedGrants,
      long systemsWithRecordedAccess) {}

  /**
   * One record's hypothetical before/after state. {@code path} is the traceable chain of record ids
   * from the scenario target to this record, e.g. {@code vendor:{id} -> relationship:{id} ->
   * association:{id} -> arrangement:{id}}.
   */
  public record Effect(
      String recordType,
      UUID recordId,
      String recordName,
      String before,
      String after,
      String explanation,
      String path) {}

  /** One labelled before/after count pair. */
  public record BeforeAfter(String label, long before, long after) {}

  /** Arrangements grouped by stored materiality value; both stored values always listed. */
  public record MaterialityCount(String materiality, long arrangements) {}

  /**
   * Records kept out of the starting state, by reason. The relationship and association buckets
   * partition the ineligible rows: every ineligible relationship is counted exactly once as
   * unverified or terminal (its own status REVOKED/ENDED, or CONFIRMED under a terminal entity),
   * and every ineligible association exactly once as unverified, terminal, or excluded for its
   * parent (parent relationship ineligible or missing, arrangement missing, or arrangement vendor
   * not matching the relationship vendor).
   */
  public record Excluded(
      long unverifiedRelationships,
      long terminalRelationships,
      long unverifiedAssociations,
      long terminalAssociations,
      long associationsExcludedForParent,
      long grantsNotActiveOrUnconfirmed,
      long legacyDependentSystemNames,
      List<String> notes) {

    public long total() {
      return unverifiedRelationships
          + terminalRelationships
          + unverifiedAssociations
          + terminalAssociations
          + associationsExcludedForParent
          + grantsNotActiveOrUnconfirmed
          + legacyDependentSystemNames;
    }
  }

  /**
   * Whether the preview covers the tenant's full recorded picture. {@code complete} is true only
   * when nothing was excluded from the starting state; any excluded record makes the preview
   * explicitly incomplete rather than partial-as-complete, with the reasons in {@code limitations}.
   * A preview that would exceed a bound is an error, never a partial result.
   */
  public record Completeness(boolean complete, List<String> limitations) {}

  /** The full hypothetical preview result. Nothing in it was persisted. */
  public record Result(
      String scenarioType,
      UUID targetId,
      String targetName,
      @Nullable String newMateriality,
      String hypotheticalStatement,
      Instant generatedAt,
      List<String> assumptions,
      Counts startingCounts,
      List<Effect> directEffects,
      List<Effect> downstreamEffects,
      Counts unchangedCounts,
      List<BeforeAfter> beforeAfterCounts,
      List<MaterialityCount> materialityDistributionBefore,
      List<MaterialityCount> materialityDistributionAfter,
      Excluded excluded,
      Completeness completeness,
      String boundsNote) {}

  /** The target id is not a record in this tenant (cross-tenant ids land here too). */
  public static final class TargetNotFoundException extends RuntimeException {
    public TargetNotFoundException(String message) {
      super(message);
    }
  }

  /** The target exists in this tenant but is not in a confirmed/active state a scenario can use. */
  public static final class TargetIneligibleException extends RuntimeException {
    public TargetIneligibleException(String message) {
      super(message);
    }
  }

  /** The scenario parameters themselves are invalid (for example an unusable materiality). */
  public static final class InvalidScenarioException extends RuntimeException {
    public InvalidScenarioException(String message) {
      super(message);
    }
  }

  /** A bound would be exceeded; the preview is refused whole instead of truncated. */
  public static final class BoundsExceededException extends RuntimeException {
    public BoundsExceededException(String message) {
      super(message);
    }
  }
}
