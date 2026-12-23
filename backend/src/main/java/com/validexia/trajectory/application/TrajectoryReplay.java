package com.validexia.trajectory.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic replay of the tenant's relevant audit events into historical dependency state
 * (M3.9). Events are applied strictly in hash-chain sequence order (never timestamp alone), so
 * same-timestamp events order deterministically and replaying the same chain always yields the same
 * states. Nothing is inferred: a transition the events do not support is recorded as malformed,
 * which makes coverage incomplete and withholds aggregates — the timeline still shows.
 *
 * <p>Eligibility mirrors M3.7/M3.8 exactly: a vendor relationship counts when CONFIRMED and its
 * fourth-party entity is not terminal; an arrangement association counts when CONFIRMED, its vendor
 * relationship is eligible, and the arrangement's vendor <em>at that time</em> matches the
 * relationship's vendor; vendor-associated system context comes only from grants that are lifecycle
 * Active AND verification Confirmed, for vendors holding an eligible relationship — vendor context,
 * never fourth-party access. Arrangement materiality is the value effective at that time from
 * ARRANGEMENT_CREATED/UPDATED after-images.
 */
final class TrajectoryReplay {

  private TrajectoryReplay() {}

  /** One relevant audit event, details already parsed. */
  record Event(
      long seq,
      Instant at,
      @Nullable String actorId,
      String action,
      String entityType,
      @Nullable String entityId,
      Map<String, Object> details) {}

  /** Current-state identity/status snapshot used to reconcile replay and resolve immutable FKs. */
  record Current(
      Map<UUID, String> entityStatus,
      Map<UUID, RelIdentity> relationships,
      Map<UUID, AssocIdentity> associations,
      Map<UUID, ArrangementState> arrangements,
      Map<UUID, GrantState> grants,
      Map<UUID, String> systemStatus,
      Map<UUID, Long> activeEvidenceByParent) {}

  record RelIdentity(UUID vendorId, UUID fourthPartyId, String status) {}

  record AssocIdentity(UUID vendorFourthPartyId, UUID arrangementId, String status) {}

  record ArrangementState(UUID vendorId, String materiality) {}

  record GrantState(
      UUID vendorId, UUID systemId, String lifecycleStatus, String verificationStatus) {}

  // --- Mutable replay state ---------------------------------------------------

  static final class State {
    final Map<UUID, String> entities = new HashMap<>();
    final Map<UUID, Rel> relationships = new HashMap<>();
    final Map<UUID, Assoc> associations = new HashMap<>();
    final Map<UUID, ArrangementState> arrangements = new HashMap<>();
    final Map<UUID, Grant> grants = new HashMap<>();
    final Map<UUID, String> systems = new HashMap<>();
    final Map<UUID, Set<UUID>> evidenceLinks = new HashMap<>();
  }

  static final class Rel {
    final UUID vendorId;
    final UUID fourthPartyId;
    String status;

    Rel(UUID vendorId, UUID fourthPartyId, String status) {
      this.vendorId = vendorId;
      this.fourthPartyId = fourthPartyId;
      this.status = status;
    }
  }

  static final class Assoc {
    final UUID vendorFourthPartyId;
    final UUID arrangementId;
    String status;

    Assoc(UUID vendorFourthPartyId, UUID arrangementId, String status) {
      this.vendorFourthPartyId = vendorFourthPartyId;
      this.arrangementId = arrangementId;
      this.status = status;
    }
  }

  static final class Grant {
    final UUID vendorId;
    final UUID systemId;
    String lifecycle;
    String verification;

    Grant(UUID vendorId, UUID systemId, String lifecycle, String verification) {
      this.vendorId = vendorId;
      this.systemId = systemId;
      this.lifecycle = lifecycle;
      this.verification = verification;
    }
  }

  /** Metric values at one replay position. */
  record Metrics(
      long confirmedFourthParties,
      long confirmedVendorRelationships,
      long confirmedArrangementAssociations,
      Map<String, Long> materialityDistribution,
      long vendorAssociatedSystems,
      Map<UUID, Long> distinctVendorsByFourthParty) {}

  record Result(
      State finalState,
      List<Metrics> metricsAfterEachEvent,
      List<String> malformed,
      List<String> conflicts,
      Map<String, List<TrajectoryData.StatusInterval>> intervalsByRecord) {}

  // --- Event inventory --------------------------------------------------------

  /** Category per relevant action; also the allowlist of actions replay/timeline ever read. */
  static final Map<String, String> CATEGORY_BY_ACTION = buildCategories();

  private static Map<String, String> buildCategories() {
    Map<String, String> map = new LinkedHashMap<>();
    for (String action :
        List.of(
            "FOURTH_PARTY_CREATED",
            "FOURTH_PARTY_UPDATED",
            "FOURTH_PARTY_CONFIRMED",
            "FOURTH_PARTY_REVOKED",
            "FOURTH_PARTY_ENDED")) {
      map.put(action, "FOURTH_PARTY");
    }
    for (String action :
        List.of(
            "VENDOR_FOURTH_PARTY_CREATED",
            "VENDOR_FOURTH_PARTY_UPDATED",
            "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED",
            "VENDOR_FOURTH_PARTY_CONFIRMED",
            "VENDOR_FOURTH_PARTY_REVOKED",
            "VENDOR_FOURTH_PARTY_ENDED")) {
      map.put(action, "VENDOR_RELATIONSHIP");
    }
    for (String action :
        List.of(
            "ARRANGEMENT_FOURTH_PARTY_CREATED",
            "ARRANGEMENT_FOURTH_PARTY_CONFIRMED",
            "ARRANGEMENT_FOURTH_PARTY_REVOKED",
            "ARRANGEMENT_FOURTH_PARTY_ENDED")) {
      map.put(action, "ARRANGEMENT_ASSOCIATION");
    }
    map.put("DEPENDENT_SYSTEM_PROMOTED", "PROMOTION");
    map.put("ARRANGEMENT_CREATED", "ARRANGEMENT");
    map.put("ARRANGEMENT_UPDATED", "ARRANGEMENT");
    for (String action :
        List.of(
            "ACCESS_GRANT_CREATED",
            "ACCESS_GRANT_DISCOVERED",
            "ACCESS_GRANT_CONFIRMED",
            "ACCESS_GRANT_REJECTED",
            "ACCESS_GRANT_SUSPENDED",
            "ACCESS_GRANT_REINSTATED",
            "ACCESS_GRANT_REVOKED")) {
      map.put(action, "ACCESS_GRANT");
    }
    for (String action :
        List.of(
            "VENDOR_FOURTH_PARTY_EVIDENCE_LINKED",
            "VENDOR_FOURTH_PARTY_EVIDENCE_UNLINKED",
            "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_LINKED",
            "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_UNLINKED",
            "ACCESS_GRANT_EVIDENCE_LINKED",
            "ACCESS_GRANT_EVIDENCE_UNLINKED")) {
      map.put(action, "EVIDENCE");
    }
    for (String action :
        List.of(
            "INTERNAL_SYSTEM_CREATED",
            "INTERNAL_SYSTEM_UPDATED",
            "INTERNAL_SYSTEM_RETIRED",
            "INTERNAL_SYSTEM_RESTORED")) {
      map.put(action, "INTERNAL_SYSTEM");
    }
    return Map.copyOf(map);
  }

  /**
   * RECONSTRUCTABLE = replay can apply the state effect from the event alone (plus immutable FK
   * identity for promotions). TIMELINE_ONLY = shown, no state effect claimed. See the PR inventory.
   */
  static String classification(String action) {
    return switch (action) {
      case "INTERNAL_SYSTEM_UPDATED", "VENDOR_FOURTH_PARTY_UPDATED" -> "TIMELINE_ONLY";
      default -> CATEGORY_BY_ACTION.containsKey(action) ? "RECONSTRUCTABLE" : "UNSUPPORTED";
    };
  }

  // --- Replay -------------------------------------------------------------------

  static Result replay(List<Event> events, Current current) {
    State state = new State();
    List<Metrics> metrics = new ArrayList<>(events.size());
    List<String> malformed = new ArrayList<>();
    List<String> conflicts = new ArrayList<>();
    Map<String, List<TrajectoryData.StatusInterval>> intervals = new HashMap<>();
    Map<String, Instant> openSince = new HashMap<>();
    Map<String, String> openStatus = new HashMap<>();
    Instant previousAt = null;
    for (Event event : events) {
      if (previousAt != null && event.at().isBefore(previousAt)) {
        conflicts.add(
            "TIMESTAMP_REGRESSION at seq "
                + event.seq()
                + ": event time precedes the previous"
                + " chain event; sequence order was used");
      }
      previousAt = event.at();
      apply(event, state, current, malformed, intervals, openSince, openStatus);
      metrics.add(metrics(state));
    }
    for (Map.Entry<String, String> open : openStatus.entrySet()) {
      intervals
          .computeIfAbsent(open.getKey(), key -> new ArrayList<>())
          .add(
              new TrajectoryData.StatusInterval(
                  open.getValue(),
                  java.util.Objects.requireNonNull(openSince.get(open.getKey())),
                  null));
    }
    intervals.values().forEach(list -> list.sort((a, b) -> a.from().compareTo(b.from())));
    return new Result(state, metrics, malformed, conflicts, intervals);
  }

  private static void transition(
      Map<String, List<TrajectoryData.StatusInterval>> intervals,
      Map<String, Instant> openSince,
      Map<String, String> openStatus,
      String recordKey,
      String newStatus,
      Instant at) {
    String previous = openStatus.put(recordKey, newStatus);
    if (previous != null && !previous.equals(newStatus)) {
      intervals
          .computeIfAbsent(recordKey, key -> new ArrayList<>())
          .add(
              new TrajectoryData.StatusInterval(
                  previous, java.util.Objects.requireNonNull(openSince.get(recordKey)), at));
      openSince.put(recordKey, at);
    } else if (previous == null) {
      openSince.put(recordKey, at);
    }
  }

  private static @Nullable UUID uuid(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    try {
      return UUID.fromString(value.toString());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static @Nullable String text(Map<String, Object> details, String key) {
    Object value = details.get(key);
    return value == null ? null : value.toString();
  }

  private static void apply(
      Event event,
      State state,
      Current current,
      List<String> malformed,
      Map<String, List<TrajectoryData.StatusInterval>> intervals,
      Map<String, Instant> openSince,
      Map<String, String> openStatus) {
    UUID id = uuid(event.entityId());
    Map<String, Object> d = event.details();
    switch (event.action()) {
      case "FOURTH_PARTY_CREATED" -> {
        if (id == null || state.entities.putIfAbsent(id, "UNVERIFIED") != null) {
          malformed.add(bad(event, "duplicate or unidentified fourth-party creation"));
        } else {
          transition(
              intervals, openSince, openStatus, "fourth_party:" + id, "UNVERIFIED", event.at());
        }
      }
      case "FOURTH_PARTY_UPDATED" -> {
        // Material identity change reverts a CONFIRMED entity; the audit snapshot
        // (previousVerifiedAt) is present exactly in that case. Name itself is not
        // recorded, so this is timeline-only apart from that status effect.
        if (id != null
            && "CONFIRMED".equals(state.entities.get(id))
            && d.get("previousVerifiedAt") != null) {
          state.entities.put(id, "UNVERIFIED");
          transition(
              intervals, openSince, openStatus, "fourth_party:" + id, "UNVERIFIED", event.at());
        }
      }
      case "FOURTH_PARTY_CONFIRMED", "FOURTH_PARTY_REVOKED", "FOURTH_PARTY_ENDED" -> {
        String target = event.action().substring("FOURTH_PARTY_".length());
        if (!claimTransition(state.entities, id, target)) {
          malformed.add(bad(event, "fourth-party transition from unsupported state"));
        } else {
          transition(intervals, openSince, openStatus, "fourth_party:" + id, target, event.at());
        }
      }
      case "VENDOR_FOURTH_PARTY_CREATED" -> {
        UUID vendorId = uuid(d.get("vendorId"));
        UUID fourthPartyId = uuid(d.get("fourthPartyId"));
        if (id == null
            || vendorId == null
            || fourthPartyId == null
            || state.relationships.putIfAbsent(id, new Rel(vendorId, fourthPartyId, "UNVERIFIED"))
                != null) {
          malformed.add(bad(event, "duplicate or incomplete vendor-relationship creation"));
        } else {
          transition(
              intervals,
              openSince,
              openStatus,
              "vendor_relationship:" + id,
              "UNVERIFIED",
              event.at());
        }
      }
      case "DEPENDENT_SYSTEM_PROMOTED" -> {
        // Promotion creates the relationship (and the entity, unless an existing one was
        // selected). The event carries no vendor id; vendor/fourth-party FKs are immutable,
        // so identity is resolved from the current row — never from names.
        UUID fourthPartyId = uuid(d.get("fourthPartyId"));
        RelIdentity identity = id == null ? null : current.relationships().get(id);
        if (id == null
            || fourthPartyId == null
            || identity == null
            || !identity.fourthPartyId().equals(fourthPartyId)) {
          malformed.add(bad(event, "promotion cannot be resolved to a current relationship"));
          break;
        }
        if (!Boolean.TRUE.equals(d.get("existingFourthParty"))
            && state.entities.putIfAbsent(fourthPartyId, "UNVERIFIED") == null) {
          transition(
              intervals,
              openSince,
              openStatus,
              "fourth_party:" + fourthPartyId,
              "UNVERIFIED",
              event.at());
        }
        if (state.relationships.putIfAbsent(
                id, new Rel(identity.vendorId(), fourthPartyId, "UNVERIFIED"))
            != null) {
          malformed.add(bad(event, "duplicate promoted relationship"));
        } else {
          transition(
              intervals,
              openSince,
              openStatus,
              "vendor_relationship:" + id,
              "UNVERIFIED",
              event.at());
        }
      }
      case "VENDOR_FOURTH_PARTY_UPDATED" -> {
        // Descriptive fields only; any status effect arrives as REVERIFICATION_REQUIRED.
      }
      case "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED" -> {
        Rel rel = id == null ? null : state.relationships.get(id);
        if (rel == null || !"CONFIRMED".equals(rel.status)) {
          malformed.add(bad(event, "reverification of a relationship not confirmed in replay"));
        } else {
          rel.status = "UNVERIFIED";
          transition(
              intervals,
              openSince,
              openStatus,
              "vendor_relationship:" + id,
              "UNVERIFIED",
              event.at());
        }
      }
      case "VENDOR_FOURTH_PARTY_CONFIRMED",
          "VENDOR_FOURTH_PARTY_REVOKED",
          "VENDOR_FOURTH_PARTY_ENDED" -> {
        String target = event.action().substring("VENDOR_FOURTH_PARTY_".length());
        Rel rel = id == null ? null : state.relationships.get(id);
        if (rel == null || !claimTransition(rel.status, target)) {
          malformed.add(bad(event, "vendor-relationship transition from unsupported state"));
        } else {
          rel.status = target;
          transition(
              intervals, openSince, openStatus, "vendor_relationship:" + id, target, event.at());
        }
      }
      case "ARRANGEMENT_FOURTH_PARTY_CREATED" -> {
        UUID relId = uuid(d.get("vendorFourthPartyId"));
        UUID arrangementId = uuid(d.get("arrangementId"));
        if (id == null
            || relId == null
            || arrangementId == null
            || state.associations.putIfAbsent(id, new Assoc(relId, arrangementId, "UNVERIFIED"))
                != null) {
          malformed.add(bad(event, "duplicate or incomplete association creation"));
        } else {
          transition(
              intervals,
              openSince,
              openStatus,
              "arrangement_association:" + id,
              "UNVERIFIED",
              event.at());
        }
      }
      case "ARRANGEMENT_FOURTH_PARTY_CONFIRMED",
          "ARRANGEMENT_FOURTH_PARTY_REVOKED",
          "ARRANGEMENT_FOURTH_PARTY_ENDED" -> {
        String target = event.action().substring("ARRANGEMENT_FOURTH_PARTY_".length());
        Assoc assoc = id == null ? null : state.associations.get(id);
        if (assoc == null || !claimTransition(assoc.status, target)) {
          malformed.add(bad(event, "association transition from unsupported state"));
        } else {
          assoc.status = target;
          transition(
              intervals,
              openSince,
              openStatus,
              "arrangement_association:" + id,
              target,
              event.at());
        }
      }
      case "ARRANGEMENT_CREATED", "ARRANGEMENT_UPDATED" -> {
        UUID vendorId = uuid(d.get("vendorId"));
        String materiality = text(d, "materiality");
        if (id == null || vendorId == null || materiality == null) {
          malformed.add(bad(event, "arrangement event without vendor/materiality after-image"));
        } else if ("ARRANGEMENT_CREATED".equals(event.action())
            && state.arrangements.containsKey(id)) {
          malformed.add(bad(event, "duplicate arrangement creation"));
        } else {
          state.arrangements.put(id, new ArrangementState(vendorId, materiality));
        }
      }
      case "ACCESS_GRANT_CREATED", "ACCESS_GRANT_DISCOVERED" -> {
        UUID vendorId = uuid(d.get("vendorId"));
        UUID systemId = uuid(d.get("internalSystemId"));
        boolean discovered = "ACCESS_GRANT_DISCOVERED".equals(event.action());
        if (id == null
            || vendorId == null
            || systemId == null
            || state.grants.putIfAbsent(
                    id,
                    new Grant(vendorId, systemId, discovered ? "Revoked" : "Active", "Unverified"))
                != null) {
          malformed.add(bad(event, "duplicate or incomplete access-grant creation"));
        } else {
          transition(
              intervals,
              openSince,
              openStatus,
              "access_grant:" + id,
              discovered ? "Revoked/Unverified" : "Active/Unverified",
              event.at());
        }
      }
      case "ACCESS_GRANT_CONFIRMED", "ACCESS_GRANT_REJECTED" -> {
        Grant grant = id == null ? null : state.grants.get(id);
        String target = "ACCESS_GRANT_CONFIRMED".equals(event.action()) ? "Confirmed" : "Rejected";
        if (grant == null || !"Unverified".equals(grant.verification)) {
          malformed.add(bad(event, "grant verification transition from unsupported state"));
        } else {
          grant.verification = target;
          transition(
              intervals,
              openSince,
              openStatus,
              "access_grant:" + id,
              grant.lifecycle + "/" + target,
              event.at());
        }
      }
      case "ACCESS_GRANT_SUSPENDED", "ACCESS_GRANT_REINSTATED", "ACCESS_GRANT_REVOKED" -> {
        Grant grant = id == null ? null : state.grants.get(id);
        String target =
            switch (event.action()) {
              case "ACCESS_GRANT_SUSPENDED" -> "Suspended";
              case "ACCESS_GRANT_REINSTATED" -> "Active";
              default -> "Revoked";
            };
        boolean allowed =
            grant != null
                && switch (target) {
                  case "Suspended" -> "Active".equals(grant.lifecycle);
                  case "Active" -> "Suspended".equals(grant.lifecycle);
                  default -> !"Revoked".equals(grant.lifecycle);
                };
        if (!allowed || grant == null) {
          malformed.add(bad(event, "grant lifecycle transition from unsupported state"));
        } else {
          grant.lifecycle = target;
          transition(
              intervals,
              openSince,
              openStatus,
              "access_grant:" + id,
              target + "/" + grant.verification,
              event.at());
        }
      }
      case "VENDOR_FOURTH_PARTY_EVIDENCE_LINKED",
          "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_LINKED",
          "ACCESS_GRANT_EVIDENCE_LINKED" -> {
        UUID parent =
            uuid(
                d.get(
                    d.containsKey("vendorFourthPartyId")
                        ? "vendorFourthPartyId"
                        : d.containsKey("arrangementFourthPartyId")
                            ? "arrangementFourthPartyId"
                            : "grantId"));
        if (id == null
            || parent == null
            || !state.evidenceLinks.computeIfAbsent(parent, key -> new HashSet<>()).add(id)) {
          malformed.add(bad(event, "duplicate or incomplete evidence link"));
        }
      }
      case "VENDOR_FOURTH_PARTY_EVIDENCE_UNLINKED",
          "ARRANGEMENT_FOURTH_PARTY_EVIDENCE_UNLINKED",
          "ACCESS_GRANT_EVIDENCE_UNLINKED" -> {
        UUID parent =
            uuid(
                d.get(
                    d.containsKey("vendorFourthPartyId")
                        ? "vendorFourthPartyId"
                        : d.containsKey("arrangementFourthPartyId")
                            ? "arrangementFourthPartyId"
                            : "grantId"));
        Set<UUID> links = parent == null ? null : state.evidenceLinks.get(parent);
        if (id == null || links == null || !links.remove(id)) {
          malformed.add(bad(event, "evidence unlink without a replayed active link"));
        }
      }
      case "INTERNAL_SYSTEM_CREATED" -> {
        if (id == null || state.systems.putIfAbsent(id, "Active") != null) {
          malformed.add(bad(event, "duplicate or unidentified internal-system creation"));
        }
      }
      case "INTERNAL_SYSTEM_RETIRED", "INTERNAL_SYSTEM_RESTORED" -> {
        String target = "INTERNAL_SYSTEM_RETIRED".equals(event.action()) ? "Retired" : "Active";
        if (id == null || !state.systems.containsKey(id)) {
          malformed.add(bad(event, "internal-system transition for unknown system"));
        } else {
          state.systems.put(id, target);
        }
      }
      case "INTERNAL_SYSTEM_UPDATED" -> {
        // Name/description/owner changes: timeline-only, no dependency effect claimed.
      }
      default -> malformed.add(bad(event, "unsupported action in replay set"));
    }
  }

  private static String bad(Event event, String why) {
    return "MALFORMED_EVENT seq " + event.seq() + " " + event.action() + ": " + why;
  }

  /** Claim lifecycle: UNVERIFIED -> CONFIRMED/REVOKED/ENDED; CONFIRMED -> REVOKED/ENDED. */
  private static boolean claimTransition(@Nullable String from, String target) {
    if (from == null) {
      return false;
    }
    return switch (target) {
      case "CONFIRMED" -> "UNVERIFIED".equals(from);
      case "REVOKED", "ENDED" -> "UNVERIFIED".equals(from) || "CONFIRMED".equals(from);
      default -> false;
    };
  }

  private static boolean claimTransition(
      Map<UUID, String> statuses, @Nullable UUID id, String target) {
    if (id == null || !claimTransition(statuses.get(id), target)) {
      return false;
    }
    statuses.put(id, target);
    return true;
  }

  // --- Metrics --------------------------------------------------------------------

  static boolean isTerminal(@Nullable String status) {
    return "REVOKED".equals(status) || "ENDED".equals(status);
  }

  static boolean relationshipEligible(State state, Rel rel) {
    return "CONFIRMED".equals(rel.status) && !isTerminal(state.entities.get(rel.fourthPartyId));
  }

  static Metrics metrics(State state) {
    long confirmedEntities = state.entities.values().stream().filter("CONFIRMED"::equals).count();
    Map<UUID, Rel> eligibleRels = new HashMap<>();
    Map<UUID, Set<UUID>> vendorsByEntity = new HashMap<>();
    Set<UUID> eligibleVendors = new HashSet<>();
    for (Map.Entry<UUID, Rel> entry : state.relationships.entrySet()) {
      if (relationshipEligible(state, entry.getValue())) {
        eligibleRels.put(entry.getKey(), entry.getValue());
        vendorsByEntity
            .computeIfAbsent(entry.getValue().fourthPartyId, key -> new HashSet<>())
            .add(entry.getValue().vendorId);
        eligibleVendors.add(entry.getValue().vendorId);
      }
    }
    long eligibleAssociations = 0;
    Set<UUID> distinctArrangements = new HashSet<>();
    for (Assoc assoc : state.associations.values()) {
      Rel rel = eligibleRels.get(assoc.vendorFourthPartyId);
      ArrangementState arrangement = state.arrangements.get(assoc.arrangementId);
      if ("CONFIRMED".equals(assoc.status)
          && rel != null
          && arrangement != null
          && arrangement.vendorId().equals(rel.vendorId)) {
        eligibleAssociations++;
        distinctArrangements.add(assoc.arrangementId);
      }
    }
    Map<String, Long> materiality = new TreeMap<>();
    for (UUID arrangementId : distinctArrangements) {
      ArrangementState arrangement = state.arrangements.get(arrangementId);
      String value =
          arrangement == null
                  || arrangement.materiality() == null
                  || arrangement.materiality().isBlank()
              ? "Unknown"
              : arrangement.materiality();
      materiality.merge(value, 1L, Long::sum);
    }
    Set<UUID> systems = new HashSet<>();
    for (Grant grant : state.grants.values()) {
      if (eligibleVendors.contains(grant.vendorId)
          && "Active".equals(grant.lifecycle)
          && "Confirmed".equals(grant.verification)) {
        systems.add(grant.systemId);
      }
    }
    Map<UUID, Long> distinctVendors = new HashMap<>();
    vendorsByEntity.forEach(
        (entity, vendors) -> distinctVendors.put(entity, (long) vendors.size()));
    return new Metrics(
        confirmedEntities,
        eligibleRels.size(),
        eligibleAssociations,
        materiality,
        systems.size(),
        distinctVendors);
  }

  static final Metrics ZERO = new Metrics(0, 0, 0, Map.of(), 0, Map.of());
}
