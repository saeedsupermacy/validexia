package com.validexia.trajectory.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessService;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.audit.AuditService;
import com.validexia.fourthparties.application.ConcentrationData;
import com.validexia.fourthparties.application.ConcentrationService;
import com.validexia.fourthparties.application.FourthPartyData;
import com.validexia.fourthparties.application.FourthPartyService;
import com.validexia.platform.errors.ApiException;
import com.validexia.trajectory.application.TrajectoryData.Coverage;
import com.validexia.trajectory.application.TrajectoryData.CurrentCounts;
import com.validexia.trajectory.application.TrajectoryData.EntityHistory;
import com.validexia.trajectory.application.TrajectoryData.Events;
import com.validexia.trajectory.application.TrajectoryData.Integrity;
import com.validexia.trajectory.application.TrajectoryData.NetChange;
import com.validexia.trajectory.application.TrajectoryData.Overview;
import com.validexia.trajectory.application.TrajectoryData.Series;
import com.validexia.trajectory.application.TrajectoryData.SeriesPoint;
import com.validexia.trajectory.application.TrajectoryData.TimelineEvent;
import com.validexia.trajectory.infrastructure.TrajectoryRepository;
import com.validexia.trajectory.infrastructure.TrajectoryRepository.AuditRow;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Risk Trajectory Intelligence (M3.9): historical, read-only. The tenant's hash-chained audit
 * events are the primary historical source; current module projections are used only to reconcile
 * replay and resolve immutable foreign-key identity (promotion events carry no vendor id). No
 * synthetic history, no backdating, no current-as-past: when replay cannot reproduce the current
 * records exactly, coverage is incomplete, aggregates are withheld, and only the timeline shows.
 * Metrics are deterministic confirmed-record counts mirroring M3.8 eligibility — no score, no
 * prediction, no improvement/deterioration language. Nothing is written; no audit events are
 * appended for reads (existing read convention).
 */
@Service
public class TrajectoryService {

  static final int MAX_REPLAY_EVENTS = 20_000;
  static final int MAX_ENTITY_EVENTS = 1_000;
  static final int MAX_SERIES_POINTS = 1_000;

  public static final Set<String> METRICS =
      Set.of(
          "confirmed_fourth_parties",
          "confirmed_vendor_relationships",
          "confirmed_arrangement_associations",
          "materiality_distribution",
          "vendor_associated_systems");

  public static final Set<String> CATEGORIES =
      Set.of(
          "FOURTH_PARTY",
          "VENDOR_RELATIONSHIP",
          "ARRANGEMENT_ASSOCIATION",
          "PROMOTION",
          "ARRANGEMENT",
          "ACCESS_GRANT",
          "EVIDENCE",
          "INTERNAL_SYSTEM");

  public static final Set<String> ENTITY_TYPES =
      Set.of(
          "fourth_party",
          "vendor_relationship",
          "arrangement_association",
          "arrangement",
          "access_grant");

  /** Detail keys that may leave the server: statuses and record ids only. */
  private static final List<String> FIELD_ALLOWLIST =
      List.of(
          "previousStatus",
          "newStatus",
          "status",
          "to",
          "from",
          "partyType",
          "relationshipType",
          "sourceKind",
          "materiality",
          "vendorId",
          "fourthPartyId",
          "vendorFourthPartyId",
          "arrangementId",
          "arrangementFourthPartyId",
          "grantId",
          "documentId",
          "internalSystemId",
          "privilegeLevel",
          "accessMethod",
          "existingFourthParty",
          "revertedRelationships");

  private static final ObjectMapper JSON = new ObjectMapper();

  private final TrajectoryRepository repository;
  private final AuditService audit;
  private final FourthPartyService fourthParties;
  private final ConcentrationService concentration;
  private final ArrangementService arrangements;
  private final AccessService access;

  public TrajectoryService(
      TrajectoryRepository repository,
      AuditService audit,
      FourthPartyService fourthParties,
      ConcentrationService concentration,
      ArrangementService arrangements,
      AccessService access) {
    this.repository = repository;
    this.audit = audit;
    this.fourthParties = fourthParties;
    this.concentration = concentration;
    this.arrangements = arrangements;
    this.access = access;
  }

  /** One consistent load: relevant events, replay, coverage, current snapshot. */
  private record Loaded(
      List<TrajectoryReplay.Event> events,
      TrajectoryReplay.Result replay,
      Coverage coverage,
      TrajectoryReplay.Current current) {}

  private Loaded load(UUID tenantId, UUID userId) {
    List<String> actions = List.copyOf(TrajectoryReplay.CATEGORY_BY_ACTION.keySet());
    List<AuditRow> rows =
        repository.relevantEvents(tenantId, userId, actions, MAX_REPLAY_EVENTS + 1);
    boolean truncated = rows.size() > MAX_REPLAY_EVENTS;
    if (truncated) {
      rows = rows.subList(0, MAX_REPLAY_EVENTS);
    }
    List<TrajectoryReplay.Event> events = rows.stream().map(TrajectoryService::toEvent).toList();
    TrajectoryReplay.Current current = currentSnapshot(tenantId, userId);
    TrajectoryReplay.Result replay = TrajectoryReplay.replay(events, current);
    AuditService.ChainVerification chain = audit.verifyChain(tenantId.toString());
    Coverage coverage = coverage(events, replay, current, truncated, chain);
    return new Loaded(events, replay, coverage, current);
  }

  private TrajectoryReplay.Current currentSnapshot(UUID tenantId, UUID userId) {
    Map<UUID, String> entityStatus = new HashMap<>();
    for (FourthPartyData.Entity entity : fourthParties.listAllFourthParties(tenantId, userId)) {
      entityStatus.put(entity.id(), entity.status());
    }
    Map<UUID, TrajectoryReplay.RelIdentity> relationships = new HashMap<>();
    for (FourthPartyData.VendorRelationship rel :
        fourthParties.listAllVendorRelationships(tenantId, userId)) {
      relationships.put(
          rel.id(),
          new TrajectoryReplay.RelIdentity(rel.vendorId(), rel.fourthPartyId(), rel.status()));
    }
    Map<UUID, TrajectoryReplay.AssocIdentity> associations = new HashMap<>();
    for (FourthPartyData.ArrangementAssociation assoc :
        fourthParties.listAllArrangementAssociations(tenantId, userId)) {
      associations.put(
          assoc.id(),
          new TrajectoryReplay.AssocIdentity(
              assoc.vendorFourthPartyId(), assoc.arrangementId(), assoc.status()));
    }
    Map<UUID, TrajectoryReplay.ArrangementState> arrangementStates = new HashMap<>();
    for (ArrangementData arrangement : arrangements.listArrangements(tenantId, userId)) {
      arrangementStates.put(
          arrangement.id(),
          new TrajectoryReplay.ArrangementState(arrangement.vendorId(), arrangement.materiality()));
    }
    Map<UUID, TrajectoryReplay.GrantState> grants = new HashMap<>();
    for (GrantData grant : access.listGrants(tenantId, userId, null, null, null, null)) {
      grants.put(
          grant.id(),
          new TrajectoryReplay.GrantState(
              grant.vendorId(),
              grant.internalSystemId(),
              grant.lifecycleStatus(),
              grant.verificationStatus()));
    }
    Map<UUID, String> systemStatus = new HashMap<>();
    access
        .listSystemRecords(tenantId, userId)
        .forEach(system -> systemStatus.put(system.id(), system.status()));
    Map<UUID, Long> evidence = new HashMap<>();
    for (FourthPartyData.ActiveEvidenceLink link :
        fourthParties.listAllActiveEvidenceLinks(tenantId, userId)) {
      evidence.merge(link.parentId(), 1L, Long::sum);
    }
    for (var link : access.listActiveEvidenceLinks(tenantId, userId)) {
      evidence.merge(link.grantId(), 1L, Long::sum);
    }
    return new TrajectoryReplay.Current(
        entityStatus,
        relationships,
        associations,
        arrangementStates,
        grants,
        systemStatus,
        evidence);
  }

  /**
   * Coverage is complete only when the chain verifies, replay was not truncated, nothing was
   * malformed, and replaying every relevant event reproduces the current records exactly. Any gap
   * (records predating audit coverage, missing creation events, status drift) is named, never
   * papered over.
   */
  private Coverage coverage(
      List<TrajectoryReplay.Event> events,
      TrajectoryReplay.Result replay,
      TrajectoryReplay.Current current,
      boolean truncated,
      AuditService.ChainVerification chain) {
    List<String> reasons = new ArrayList<>();
    if (!chain.ok()) {
      reasons.add("CHAIN_INTEGRITY_FAILED:firstBadSeq=" + chain.firstBadSeq());
    }
    if (truncated) {
      reasons.add("EVENT_CAP_EXCEEDED:more than " + MAX_REPLAY_EVENTS + " relevant events");
    }
    reasons.addAll(replay.malformed());
    TrajectoryReplay.State state = replay.finalState();
    reconcile(reasons, "fourth_party", state.entities, current.entityStatus());
    Map<UUID, String> relStatus = new HashMap<>();
    state.relationships.forEach((id, rel) -> relStatus.put(id, rel.status));
    Map<UUID, String> currentRelStatus = new HashMap<>();
    current.relationships().forEach((id, rel) -> currentRelStatus.put(id, rel.status()));
    reconcile(reasons, "vendor_relationship", relStatus, currentRelStatus);
    Map<UUID, String> assocStatus = new HashMap<>();
    state.associations.forEach((id, assoc) -> assocStatus.put(id, assoc.status));
    Map<UUID, String> currentAssocStatus = new HashMap<>();
    current.associations().forEach((id, assoc) -> currentAssocStatus.put(id, assoc.status()));
    reconcile(reasons, "arrangement_association", assocStatus, currentAssocStatus);
    for (Map.Entry<UUID, TrajectoryReplay.ArrangementState> entry :
        current.arrangements().entrySet()) {
      TrajectoryReplay.ArrangementState replayed = state.arrangements.get(entry.getKey());
      if (replayed == null) {
        reasons.add("MISSING_CREATION_EVENT:arrangement:" + entry.getKey());
      } else if (!replayed.equals(entry.getValue())) {
        reasons.add("STATE_DRIFT:arrangement:" + entry.getKey());
      }
    }
    for (UUID id : state.arrangements.keySet()) {
      if (!current.arrangements().containsKey(id)) {
        reasons.add("REPLAYED_RECORD_NOT_CURRENT:arrangement:" + id);
      }
    }
    for (Map.Entry<UUID, TrajectoryReplay.GrantState> entry : current.grants().entrySet()) {
      TrajectoryReplay.Grant replayed = state.grants.get(entry.getKey());
      if (replayed == null) {
        reasons.add("MISSING_CREATION_EVENT:access_grant:" + entry.getKey());
      } else if (!replayed.lifecycle.equals(entry.getValue().lifecycleStatus())
          || !replayed.verification.equals(entry.getValue().verificationStatus())
          || !replayed.vendorId.equals(entry.getValue().vendorId())
          || !replayed.systemId.equals(entry.getValue().systemId())) {
        reasons.add("STATE_DRIFT:access_grant:" + entry.getKey());
      }
    }
    for (UUID id : state.grants.keySet()) {
      if (!current.grants().containsKey(id)) {
        reasons.add("REPLAYED_RECORD_NOT_CURRENT:access_grant:" + id);
      }
    }
    reconcile(reasons, "internal_system", state.systems, current.systemStatus());
    Set<UUID> evidenceParents = new java.util.HashSet<>(current.activeEvidenceByParent().keySet());
    evidenceParents.addAll(state.evidenceLinks.keySet());
    for (UUID parent : evidenceParents) {
      long replayed = state.evidenceLinks.getOrDefault(parent, Set.of()).size();
      long stored = current.activeEvidenceByParent().getOrDefault(parent, 0L);
      if (replayed != stored) {
        reasons.add("STATE_DRIFT:evidence_links:" + parent);
      }
    }
    Instant earliest = events.isEmpty() ? null : events.get(0).at();
    Instant latest = events.isEmpty() ? null : events.get(events.size() - 1).at();
    return new Coverage(
        reasons.isEmpty(),
        earliest,
        latest,
        events.size(),
        truncated,
        new Integrity(chain.ok(), chain.firstBadSeq()),
        List.copyOf(reasons),
        replay.conflicts());
  }

  private static void reconcile(
      List<String> reasons, String kind, Map<UUID, String> replayed, Map<UUID, String> current) {
    for (Map.Entry<UUID, String> entry : current.entrySet()) {
      String replayedStatus = replayed.get(entry.getKey());
      if (replayedStatus == null) {
        reasons.add("MISSING_CREATION_EVENT:" + kind + ":" + entry.getKey());
      } else if (!replayedStatus.equals(entry.getValue())) {
        reasons.add(
            "STATE_DRIFT:"
                + kind
                + ":"
                + entry.getKey()
                + ":replayed="
                + replayedStatus
                + ",current="
                + entry.getValue());
      }
    }
    for (UUID id : replayed.keySet()) {
      if (!current.containsKey(id)) {
        reasons.add("REPLAYED_RECORD_NOT_CURRENT:" + kind + ":" + id);
      }
    }
  }

  // --- Endpoints -------------------------------------------------------------------

  public Overview overview(UUID tenantId, UUID userId) {
    Loaded loaded = load(tenantId, userId);
    ConcentrationData.Overview m38 = concentration.overview(tenantId, userId);
    TrajectoryReplay.Metrics now =
        loaded.replay().metricsAfterEachEvent().isEmpty()
            ? TrajectoryReplay.ZERO
            : loaded
                .replay()
                .metricsAfterEachEvent()
                .get(loaded.replay().metricsAfterEachEvent().size() - 1);
    Map<String, Long> materiality = new TreeMap<>();
    m38.materialityDistribution()
        .forEach(count -> materiality.put(count.materiality(), count.arrangements()));
    CurrentCounts current =
        new CurrentCounts(
            m38.fourthPartiesConfirmed(),
            m38.eligibleRelationships(),
            m38.eligibleAssociations(),
            m38.distinctConfirmedVendors(),
            m38.distinctConfirmedArrangements(),
            materiality,
            now.vendorAssociatedSystems());
    Map<String, Long> changeCounts = new TreeMap<>();
    for (TrajectoryReplay.Event event : loaded.events()) {
      changeCounts.merge(TrajectoryReplay.CATEGORY_BY_ACTION.get(event.action()), 1L, Long::sum);
    }
    List<NetChange> netChanges = new ArrayList<>();
    if (loaded.coverage().complete()) {
      for (String metric :
          List.of(
              "confirmed_fourth_parties",
              "confirmed_vendor_relationships",
              "confirmed_arrangement_associations",
              "vendor_associated_systems")) {
        long end = metricValue(now, metric);
        netChanges.add(new NetChange(metric, 0, end, end));
      }
    }
    List<String> notes = new ArrayList<>();
    notes.add(
        "Historical counts replay confirmed records from audit events only. Proposals"
            + " (unverified records) are timeline changes, not confirmed exposure; a materiality"
            + " change is a recorded determination change, not a risk increase or decrease.");
    notes.add(
        "Vendor-associated systems describe confirmed vendors' recorded access-grant context,"
            + " never fourth-party system access.");
    if (!loaded.coverage().complete()) {
      notes.add(
          "History is incomplete (see coverage reasons): aggregate comparisons and trend series"
              + " are withheld; the event timeline remains available.");
    }
    return new Overview(loaded.coverage(), current, changeCounts, netChanges, notes);
  }

  public Events events(
      UUID tenantId,
      UUID userId,
      @Nullable Instant from,
      @Nullable Instant toExclusive,
      @Nullable String category,
      @Nullable String entityType,
      @Nullable UUID entityId,
      int limit,
      int offset) {
    Loaded loaded = load(tenantId, userId);
    List<String> actions =
        TrajectoryReplay.CATEGORY_BY_ACTION.entrySet().stream()
            .filter(entry -> category == null || category.equals(entry.getValue()))
            .map(Map.Entry::getKey)
            .toList();
    var page =
        repository.timeline(
            tenantId,
            userId,
            actions,
            from,
            toExclusive,
            entityType,
            entityId == null ? null : entityId.toString(),
            limit,
            offset);
    return new Events(
        loaded.coverage(),
        page.rows().stream().map(TrajectoryService::toTimelineEvent).toList(),
        page.total(),
        limit,
        offset);
  }

  public Series series(
      UUID tenantId, UUID userId, String metric, @Nullable Instant from, @Nullable Instant to) {
    Loaded loaded = load(tenantId, userId);
    String explanation =
        "Counts of confirmed records replayed from audit events in chain order. A point is the"
            + " value effective from that event until the next change. This is recorded history,"
            + " not a forecast or risk score.";
    if (!loaded.coverage().complete()) {
      return new Series(
          loaded.coverage(),
          metric,
          from,
          to,
          false,
          List.of(),
          null,
          null,
          null,
          explanation + " Withheld: history is incomplete (see coverage reasons).");
    }
    List<TrajectoryReplay.Event> events = loaded.events();
    List<TrajectoryReplay.Metrics> metrics = loaded.replay().metricsAfterEachEvent();
    Instant effectiveFrom =
        from != null ? from : events.isEmpty() ? Instant.now() : events.get(0).at();
    Instant effectiveTo = to != null ? to : Instant.now();
    // Value at range start: state after the last event strictly before from (zero before history).
    TrajectoryReplay.Metrics startMetrics = TrajectoryReplay.ZERO;
    for (int i = 0; i < events.size(); i++) {
      if (events.get(i).at().isBefore(effectiveFrom)) {
        startMetrics = metrics.get(i);
      } else {
        break;
      }
    }
    List<SeriesPoint> points = new ArrayList<>();
    points.add(point(effectiveFrom, startMetrics, metric));
    TrajectoryReplay.Metrics last = startMetrics;
    for (int i = 0; i < events.size(); i++) {
      Instant at = events.get(i).at();
      if (at.isBefore(effectiveFrom) || at.isAfter(effectiveTo)) {
        continue;
      }
      TrajectoryReplay.Metrics value = metrics.get(i);
      if (!sameMetric(last, value, metric)) {
        points.add(point(at, value, metric));
        last = value;
      }
    }
    if (points.get(points.size() - 1).at().isBefore(effectiveTo)) {
      points.add(point(effectiveTo, last, metric));
    }
    boolean bucketed = false;
    if (points.size() > MAX_SERIES_POINTS) {
      points = bucketDaily(points);
      bucketed = true;
    }
    long startValue = metricValue(startMetrics, metric);
    long endValue = metricValue(last, metric);
    boolean distribution = "materiality_distribution".equals(metric);
    return new Series(
        loaded.coverage(),
        metric,
        effectiveFrom,
        effectiveTo,
        bucketed,
        points,
        distribution ? null : startValue,
        distribution ? null : endValue,
        distribution ? null : endValue - startValue,
        explanation);
  }

  public EntityHistory entityHistory(UUID tenantId, UUID userId, String entityType, UUID entityId) {
    Loaded loaded = load(tenantId, userId);
    String currentStatus = currentStatus(loaded.current(), entityType, entityId);
    List<String> actions = List.copyOf(TrajectoryReplay.CATEGORY_BY_ACTION.keySet());
    List<AuditRow> rows =
        repository.entityEvents(tenantId, userId, actions, entityId, MAX_ENTITY_EVENTS + 1);
    boolean truncated = rows.size() > MAX_ENTITY_EVENTS;
    if (truncated) {
      rows = rows.subList(0, MAX_ENTITY_EVENTS);
    }
    if (currentStatus == null && rows.isEmpty()) {
      throw new ApiException(
          HttpStatus.NOT_FOUND, entityType + "_not_found", "No record " + entityId);
    }
    List<TrajectoryData.StatusInterval> intervals =
        loaded.replay().intervalsByRecord().getOrDefault(entityType + ":" + entityId, List.of());
    List<SeriesPoint> vendorSeries = null;
    List<String> notes = new ArrayList<>();
    if ("fourth_party".equals(entityType)) {
      if (loaded.coverage().complete()) {
        vendorSeries = distinctVendorSeries(loaded, entityId);
      } else {
        notes.add(
            "Distinct-vendor concentration history withheld: coverage is incomplete. The event"
                + " timeline below is the recorded history.");
      }
    }
    if (currentStatus == null) {
      notes.add(
          "This record is not in the current records; history is shown from audit events"
              + " only.");
    }
    return new EntityHistory(
        loaded.coverage(),
        entityType,
        entityId,
        currentStatus,
        intervals,
        rows.stream().map(TrajectoryService::toTimelineEvent).toList(),
        truncated,
        vendorSeries,
        notes);
  }

  private List<SeriesPoint> distinctVendorSeries(Loaded loaded, UUID fourthPartyId) {
    List<SeriesPoint> points = new ArrayList<>();
    long last = 0;
    List<TrajectoryReplay.Event> events = loaded.events();
    List<TrajectoryReplay.Metrics> metrics = loaded.replay().metricsAfterEachEvent();
    for (int i = 0; i < events.size(); i++) {
      long value = metrics.get(i).distinctVendorsByFourthParty().getOrDefault(fourthPartyId, 0L);
      if (value != last || points.isEmpty()) {
        points.add(new SeriesPoint(events.get(i).at(), value, null));
        last = value;
      }
    }
    return points.size() > MAX_SERIES_POINTS ? bucketDaily(points) : points;
  }

  private static @Nullable String currentStatus(
      TrajectoryReplay.Current current, String entityType, UUID entityId) {
    return switch (entityType) {
      case "fourth_party" -> current.entityStatus().get(entityId);
      case "vendor_relationship" -> {
        var rel = current.relationships().get(entityId);
        yield rel == null ? null : rel.status();
      }
      case "arrangement_association" -> {
        var assoc = current.associations().get(entityId);
        yield assoc == null ? null : assoc.status();
      }
      case "arrangement" -> {
        var arrangement = current.arrangements().get(entityId);
        yield arrangement == null ? null : arrangement.materiality();
      }
      case "access_grant" -> {
        var grant = current.grants().get(entityId);
        yield grant == null ? null : grant.lifecycleStatus() + "/" + grant.verificationStatus();
      }
      default -> null;
    };
  }

  // --- Helpers -----------------------------------------------------------------------

  private static TrajectoryReplay.Event toEvent(AuditRow row) {
    Map<String, Object> details;
    try {
      details = JSON.readValue(row.detailsJson(), new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      details = Map.of("__malformed__", true);
    }
    return new TrajectoryReplay.Event(
        row.seq(),
        row.at(),
        row.actorId(),
        row.action(),
        row.entityType(),
        row.entityId(),
        details);
  }

  static TimelineEvent toTimelineEvent(AuditRow row) {
    Map<String, Object> details;
    try {
      details = JSON.readValue(row.detailsJson(), new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      details = Map.of();
    }
    Map<String, String> fields = new LinkedHashMap<>();
    for (String key : FIELD_ALLOWLIST) {
      Object value = details.get(key);
      if (value != null) {
        fields.put(key, value.toString());
      }
    }
    return new TimelineEvent(
        row.seq(),
        row.at(),
        row.action(),
        TrajectoryReplay.CATEGORY_BY_ACTION.getOrDefault(row.action(), "UNSUPPORTED"),
        TrajectoryReplay.classification(row.action()),
        row.entityType(),
        row.entityId(),
        row.actorId(),
        fields);
  }

  private static SeriesPoint point(Instant at, TrajectoryReplay.Metrics metrics, String metric) {
    if ("materiality_distribution".equals(metric)) {
      long total =
          metrics.materialityDistribution().values().stream().mapToLong(Long::longValue).sum();
      return new SeriesPoint(at, total, new TreeMap<>(metrics.materialityDistribution()));
    }
    return new SeriesPoint(at, metricValue(metrics, metric), null);
  }

  private static long metricValue(TrajectoryReplay.Metrics metrics, String metric) {
    return switch (metric) {
      case "confirmed_fourth_parties" -> metrics.confirmedFourthParties();
      case "confirmed_vendor_relationships" -> metrics.confirmedVendorRelationships();
      case "confirmed_arrangement_associations" -> metrics.confirmedArrangementAssociations();
      case "vendor_associated_systems" -> metrics.vendorAssociatedSystems();
      case "materiality_distribution" ->
          metrics.materialityDistribution().values().stream().mapToLong(Long::longValue).sum();
      default -> 0;
    };
  }

  private static boolean sameMetric(
      TrajectoryReplay.Metrics a, TrajectoryReplay.Metrics b, String metric) {
    if ("materiality_distribution".equals(metric)) {
      return a.materialityDistribution().equals(b.materialityDistribution());
    }
    return metricValue(a, metric) == metricValue(b, metric);
  }

  /** Deterministic daily last-value bucketing for very dense series; flagged in the response. */
  private static List<SeriesPoint> bucketDaily(List<SeriesPoint> points) {
    Map<java.time.LocalDate, SeriesPoint> byDay = new LinkedHashMap<>();
    for (SeriesPoint point : points) {
      byDay.put(point.at().atZone(ZoneOffset.UTC).toLocalDate(), point);
    }
    List<SeriesPoint> bucketed = new ArrayList<>(byDay.values());
    bucketed.sort(Comparator.comparing(SeriesPoint::at));
    return bucketed;
  }
}
