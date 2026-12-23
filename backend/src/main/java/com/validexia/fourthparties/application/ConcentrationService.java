package com.validexia.fourthparties.application;

import com.validexia.access.application.AccessData.ActiveEvidenceLink;
import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.access.application.AccessService;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.fourthparties.application.ConcentrationData.ConfirmedArrangement;
import com.validexia.fourthparties.application.ConcentrationData.Entries;
import com.validexia.fourthparties.application.ConcentrationData.Entry;
import com.validexia.fourthparties.application.ConcentrationData.Filters;
import com.validexia.fourthparties.application.ConcentrationData.Impact;
import com.validexia.fourthparties.application.ConcentrationData.MaterialityCount;
import com.validexia.fourthparties.application.ConcentrationData.MissingInfo;
import com.validexia.fourthparties.application.ConcentrationData.Overview;
import com.validexia.fourthparties.application.ConcentrationData.Share;
import com.validexia.fourthparties.application.ConcentrationData.VendorAssociatedSystem;
import com.validexia.fourthparties.application.ConcentrationData.VendorContext;
import com.validexia.fourthparties.application.FourthPartyData.ArrangementAssociation;
import com.validexia.fourthparties.application.FourthPartyData.Entity;
import com.validexia.fourthparties.application.FourthPartyData.VendorRelationship;
import com.validexia.platform.errors.ApiException;
import com.validexia.vendors.application.VendorData;
import com.validexia.vendors.application.VendorService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Fourth-Party Dependency Impact &amp; Concentration Intelligence (M3.8): a read-only projection
 * answering "which fourth parties sit behind the most confirmed vendor relationships and confirmed
 * arrangement associations, and what is recorded around them?" It composes the existing modules'
 * tenant-guarded bulk reads — a fixed set of bounded queries per request, no per-record lookups —
 * and holds no state of its own: no new table, no parallel source of truth, no mutation endpoint,
 * no audit writes.
 *
 * <p><b>Eligibility (confirmed only).</b> Fourth-party claims carry one status axis (UNVERIFIED /
 * CONFIRMED / REVOKED / ENDED, V21); CONFIRMED is the only live confirmed state and REVOKED/ENDED
 * are terminal. A vendor relationship is eligible when it is CONFIRMED and its fourth-party entity
 * is not terminal (ending an entity does not cascade to its relationships in V21, so a CONFIRMED
 * relationship under a revoked/ended entity is excluded here and counted as incomplete). The entity
 * claim itself need not be CONFIRMED: the three claims confirm independently (M3.7), and a
 * confirmed relationship under an unverified entity is counted with the entity status shown. An
 * arrangement association is eligible when it is CONFIRMED, its vendor relationship is eligible,
 * and the arrangement's vendor matches the relationship's vendor (enforced at creation and on
 * arrangement update in V21; re-checked here so a stranded record can never enter a metric).
 * Arrangement and vendor lifecycle (Active/Ended, Active/Terminated) do not remove a confirmed
 * claim from the metrics; the stored status is shown wherever the record appears. System context
 * comes only from access grants that are lifecycle Active AND verification Confirmed (V16 axes).
 *
 * <p><b>Calculations.</b> All counts are distinct ids: duplicate relationship rows for the same
 * vendor and fourth party count once toward the vendor count (the eligible row count is reported
 * alongside), and an arrangement associated through several relationships or fourth parties counts
 * once per fourth party and once in the portfolio denominator. Materiality distribution groups
 * distinct eligible arrangements by the materiality value as stored (Material / Not Material; a
 * missing value would be Unknown — the column is NOT NULL today, so Unknown is defensive only). No
 * weights, sums or new categories. Ranking is deterministic — confirmed vendor count descending,
 * confirmed arrangement count descending, fourth-party id ascending — and is labelled "most
 * connected", never highest risk. The only share is an entry's distinct confirmed arrangements over
 * the distinct arrangements with at least one eligible association tenant-wide; numerator and
 * denominator are always returned and no percentage is produced when the denominator is zero.
 * Shares across entries can sum above 100% because one arrangement can be associated with several
 * fourth parties.
 *
 * <p><b>Honesty rules.</b> Unverified/revoked/ended records are excluded from every metric and
 * reported separately as incomplete counts. Entities are never matched by name; legacy
 * dependent-system names stay name-only context. Vendor-associated systems describe the vendor's
 * recorded access and are never presented as fourth-party system access; there is no recorded
 * arrangement-to-system or fourth-party-to-system relationship to claim otherwise. Missing
 * information is reported as missing, never as absence.
 */
@Service
public class ConcentrationService {

  static final String SORT_MOST_CONNECTED = "most_connected";
  static final String SORT_ARRANGEMENTS = "arrangements_desc";
  static final String SORT_NAME = "name_asc";

  private static final String SYSTEM_CONTEXT_EXPLANATION =
      "Vendor-associated system context: these are internal systems the confirmed vendor(s) have"
          + " confirmed, active access grants to. This describes the vendor's recorded access"
          + " only. It is not evidence that the fourth party accesses or can access these"
          + " systems — no fourth-party-to-system relationship is recorded, and arrangements are"
          + " not directly linked to systems either.";

  private final FourthPartyService fourthParties;
  private final VendorService vendors;
  private final ArrangementService arrangements;
  private final AccessService access;

  public ConcentrationService(
      FourthPartyService fourthParties,
      VendorService vendors,
      ArrangementService arrangements,
      AccessService access) {
    this.fourthParties = fourthParties;
    this.vendors = vendors;
    this.arrangements = arrangements;
    this.access = access;
  }

  /** One consistent read of the source modules. */
  private record Snapshot(
      List<Entity> entities,
      List<VendorRelationship> relationships,
      List<ArrangementAssociation> associations,
      Map<UUID, List<UUID>> relationshipEvidence,
      Map<UUID, List<UUID>> associationEvidence,
      Map<UUID, VendorData> vendorsById,
      Map<UUID, ArrangementData> arrangementsById,
      List<SystemData> systems,
      List<GrantData> grants,
      Map<UUID, List<UUID>> grantEvidence,
      Map<UUID, List<String>> dependentSystemNamesByVendor) {}

  private Snapshot snapshot(UUID tenantId, UUID userId) {
    Map<UUID, List<UUID>> relationshipEvidence = new HashMap<>();
    Map<UUID, List<UUID>> associationEvidence = new HashMap<>();
    for (FourthPartyData.ActiveEvidenceLink link :
        fourthParties.listAllActiveEvidenceLinks(tenantId, userId)) {
      Map<UUID, List<UUID>> target =
          "ARRANGEMENT_ASSOCIATION".equals(link.kind())
              ? associationEvidence
              : relationshipEvidence;
      target.computeIfAbsent(link.parentId(), key -> new ArrayList<>()).add(link.documentId());
    }
    Map<UUID, List<UUID>> grantEvidence = new HashMap<>();
    for (ActiveEvidenceLink link : access.listActiveEvidenceLinks(tenantId, userId)) {
      grantEvidence
          .computeIfAbsent(link.grantId(), key -> new ArrayList<>())
          .add(link.documentId());
    }
    Map<UUID, List<String>> dependentSystems = new HashMap<>();
    for (VendorData.DependentSystemRecord record :
        vendors.listAllDependentSystems(tenantId, userId)) {
      dependentSystems
          .computeIfAbsent(record.vendorId(), key -> new ArrayList<>())
          .add(record.name());
    }
    return new Snapshot(
        fourthParties.listAllFourthParties(tenantId, userId),
        fourthParties.listAllVendorRelationships(tenantId, userId),
        fourthParties.listAllArrangementAssociations(tenantId, userId),
        relationshipEvidence,
        associationEvidence,
        vendors.listVendors(tenantId, userId).stream()
            .collect(Collectors.toMap(VendorData::id, vendor -> vendor)),
        arrangements.listArrangements(tenantId, userId).stream()
            .collect(Collectors.toMap(ArrangementData::id, arrangement -> arrangement)),
        access.listSystemRecords(tenantId, userId),
        access.listGrants(tenantId, userId, null, null, null, null),
        grantEvidence,
        dependentSystems);
  }

  // --- Eligibility ------------------------------------------------------------

  private static boolean isTerminal(String status) {
    return "REVOKED".equals(status) || "ENDED".equals(status);
  }

  private static boolean relationshipEligible(VendorRelationship relationship) {
    return "CONFIRMED".equals(relationship.status())
        && !isTerminal(relationship.fourthPartyStatus());
  }

  private boolean associationEligible(
      Snapshot snapshot,
      ArrangementAssociation association,
      Map<UUID, VendorRelationship> relationshipsById) {
    if (!"CONFIRMED".equals(association.status())) {
      return false;
    }
    VendorRelationship relationship = relationshipsById.get(association.vendorFourthPartyId());
    if (relationship == null || !relationshipEligible(relationship)) {
      return false;
    }
    ArrangementData arrangement = snapshot.arrangementsById().get(association.arrangementId());
    return arrangement != null && arrangement.vendorId().equals(relationship.vendorId());
  }

  /** Eligible relationships/associations grouped per fourth party, plus portfolio sets. */
  private record Analysis(
      Map<UUID, List<VendorRelationship>> eligibleRelationshipsByEntity,
      Map<UUID, List<ArrangementAssociation>> eligibleAssociationsByEntity,
      Map<UUID, VendorRelationship> relationshipsById,
      Map<UUID, Long> totalRelationshipsByEntity,
      Map<UUID, Long> totalAssociationsByEntity,
      Set<UUID> denominatorArrangements) {}

  private Analysis analyze(Snapshot snapshot) {
    Map<UUID, VendorRelationship> relationshipsById =
        snapshot.relationships().stream()
            .collect(Collectors.toMap(VendorRelationship::id, relationship -> relationship));
    Map<UUID, List<VendorRelationship>> eligibleRelationships = new HashMap<>();
    for (VendorRelationship relationship : snapshot.relationships()) {
      if (relationshipEligible(relationship)) {
        eligibleRelationships
            .computeIfAbsent(relationship.fourthPartyId(), key -> new ArrayList<>())
            .add(relationship);
      }
    }
    Map<UUID, List<ArrangementAssociation>> eligibleAssociations = new HashMap<>();
    Set<UUID> denominator = new HashSet<>();
    for (ArrangementAssociation association : snapshot.associations()) {
      if (associationEligible(snapshot, association, relationshipsById)) {
        eligibleAssociations
            .computeIfAbsent(association.fourthPartyId(), key -> new ArrayList<>())
            .add(association);
        denominator.add(association.arrangementId());
      }
    }
    Map<UUID, Long> totalRelationships = new HashMap<>();
    for (VendorRelationship relationship : snapshot.relationships()) {
      totalRelationships.merge(relationship.fourthPartyId(), 1L, Long::sum);
    }
    Map<UUID, Long> totalAssociations = new HashMap<>();
    for (ArrangementAssociation association : snapshot.associations()) {
      totalAssociations.merge(association.fourthPartyId(), 1L, Long::sum);
    }
    return new Analysis(
        eligibleRelationships,
        eligibleAssociations,
        relationshipsById,
        totalRelationships,
        totalAssociations,
        denominator);
  }

  // --- Endpoints ----------------------------------------------------------------

  public Overview overview(UUID tenantId, UUID userId) {
    Snapshot snapshot = snapshot(tenantId, userId);
    Analysis analysis = analyze(snapshot);
    long eligibleRelationships =
        analysis.eligibleRelationshipsByEntity().values().stream().mapToLong(List::size).sum();
    long eligibleAssociations =
        analysis.eligibleAssociationsByEntity().values().stream().mapToLong(List::size).sum();
    Set<UUID> distinctVendors = new HashSet<>();
    analysis
        .eligibleRelationshipsByEntity()
        .values()
        .forEach(
            relationships ->
                relationships.forEach(
                    relationship -> distinctVendors.add(relationship.vendorId())));
    return new Overview(
        snapshot.entities().size(),
        countEntities(snapshot, "UNVERIFIED"),
        countEntities(snapshot, "CONFIRMED"),
        countEntities(snapshot, "REVOKED"),
        countEntities(snapshot, "ENDED"),
        analysis.eligibleRelationshipsByEntity().size(),
        eligibleRelationships,
        snapshot.relationships().size() - eligibleRelationships,
        eligibleAssociations,
        snapshot.associations().size() - eligibleAssociations,
        distinctVendors.size(),
        analysis.denominatorArrangements().size(),
        materialityDistribution(snapshot, analysis.denominatorArrangements()),
        snapshot.dependentSystemNamesByVendor().values().stream().mapToLong(List::size).sum(),
        portfolioGaps(snapshot, analysis));
  }

  public Entries entries(UUID tenantId, UUID userId, Filters filters) {
    Snapshot snapshot = snapshot(tenantId, userId);
    Analysis analysis = analyze(snapshot);
    List<Entry> all = new ArrayList<>();
    for (Entity entity : snapshot.entities()) {
      // Terminal entities are history, not concentration: excluded from the
      // explorer, counted in the overview, still readable via impact.
      if (isTerminal(entity.status())) {
        continue;
      }
      if (filters.partyType() != null && !filters.partyType().equals(entity.partyType())) {
        continue;
      }
      Entry entry = entry(snapshot, analysis, entity);
      if (filters.materiality() != null
          && entry.materialityDistribution().stream()
              .noneMatch(count -> filters.materiality().equals(count.materiality()))) {
        continue;
      }
      all.add(entry);
    }
    all.sort(comparator(filters.sort()));
    int from = Math.min(filters.offset(), all.size());
    int to = Math.min(from + filters.limit(), all.size());
    return new Entries(
        all.subList(from, to),
        all.size(),
        filters.limit(),
        filters.offset(),
        analysis.denominatorArrangements().size(),
        portfolioGaps(snapshot, analysis));
  }

  public Impact impact(UUID tenantId, UUID userId, UUID fourthPartyId) {
    Snapshot snapshot = snapshot(tenantId, userId);
    Entity entity =
        snapshot.entities().stream()
            .filter(candidate -> candidate.id().equals(fourthPartyId))
            .findFirst()
            .orElseThrow(
                () ->
                    new ApiException(
                        HttpStatus.NOT_FOUND,
                        "fourth_party_not_found",
                        "No fourth party " + fourthPartyId));
    Analysis analysis = analyze(snapshot);
    Entry entry = entry(snapshot, analysis, entity);
    List<ConfirmedArrangement> confirmedArrangements =
        confirmedArrangements(snapshot, analysis, entity);
    List<VendorAssociatedSystem> systems = vendorAssociatedSystems(snapshot, entry);
    MissingInfo missing = missingInfo(snapshot, analysis, entity, entry);
    return new Impact(
        entry,
        entity.description(),
        confirmedArrangements,
        systems,
        systems.stream().map(VendorAssociatedSystem::systemId).distinct().count(),
        SYSTEM_CONTEXT_EXPLANATION,
        explanation(entity, entry, systems),
        missing);
  }

  // --- Entry construction ---------------------------------------------------------

  private Entry entry(Snapshot snapshot, Analysis analysis, Entity entity) {
    List<VendorRelationship> eligibleRelationships =
        analysis.eligibleRelationshipsByEntity().getOrDefault(entity.id(), List.of());
    List<ArrangementAssociation> eligibleAssociations =
        analysis.eligibleAssociationsByEntity().getOrDefault(entity.id(), List.of());
    long totalRelationships = analysis.totalRelationshipsByEntity().getOrDefault(entity.id(), 0L);
    long totalAssociations = analysis.totalAssociationsByEntity().getOrDefault(entity.id(), 0L);
    Set<UUID> arrangementIds =
        eligibleAssociations.stream()
            .map(ArrangementAssociation::arrangementId)
            .collect(Collectors.toSet());
    long evidenceLinks =
        eligibleRelationships.stream()
                .mapToLong(
                    relationship ->
                        snapshot
                            .relationshipEvidence()
                            .getOrDefault(relationship.id(), List.of())
                            .size())
                .sum()
            + eligibleAssociations.stream()
                .mapToLong(
                    association ->
                        snapshot
                            .associationEvidence()
                            .getOrDefault(association.id(), List.of())
                            .size())
                .sum();
    long withoutEvidence =
        eligibleRelationships.stream()
                .filter(
                    relationship ->
                        snapshot
                            .relationshipEvidence()
                            .getOrDefault(relationship.id(), List.of())
                            .isEmpty())
                .count()
            + eligibleAssociations.stream()
                .filter(
                    association ->
                        snapshot
                            .associationEvidence()
                            .getOrDefault(association.id(), List.of())
                            .isEmpty())
                .count();
    long excludedRelationships = totalRelationships - eligibleRelationships.size();
    long excludedAssociations = totalAssociations - eligibleAssociations.size();
    List<VendorContext> confirmedVendors = vendorContexts(snapshot, eligibleRelationships);
    long denominator = analysis.denominatorArrangements().size();
    return new Entry(
        entity.id(),
        entity.name(),
        entity.partyType(),
        entity.status(),
        confirmedVendors.size(),
        confirmedVendors,
        eligibleRelationships.size(),
        excludedRelationships,
        arrangementIds.size(),
        eligibleAssociations.size(),
        excludedAssociations,
        excludedRelationships + excludedAssociations,
        materialityDistribution(snapshot, arrangementIds),
        new Share(
            arrangementIds.size(),
            denominator,
            denominator == 0
                ? null
                : Math.round(arrangementIds.size() * 1000.0 / denominator) / 10.0),
        evidenceLinks > 0,
        evidenceLinks,
        withoutEvidence);
  }

  private List<VendorContext> vendorContexts(
      Snapshot snapshot, List<VendorRelationship> eligibleRelationships) {
    Map<UUID, List<VendorRelationship>> byVendor = new LinkedHashMap<>();
    for (VendorRelationship relationship : eligibleRelationships) {
      byVendor.computeIfAbsent(relationship.vendorId(), key -> new ArrayList<>()).add(relationship);
    }
    List<VendorContext> contexts = new ArrayList<>();
    for (Map.Entry<UUID, List<VendorRelationship>> vendorEntry : byVendor.entrySet()) {
      VendorData vendor = snapshot.vendorsById().get(vendorEntry.getKey());
      List<VendorRelationship> relationships = vendorEntry.getValue();
      contexts.add(
          new VendorContext(
              vendorEntry.getKey(),
              vendor == null ? relationships.get(0).vendorName() : vendor.name(),
              vendor == null ? "Unknown" : vendor.status(),
              relationships.stream().map(VendorRelationship::id).sorted().toList(),
              relationships.stream()
                  .map(VendorRelationship::relationshipType)
                  .distinct()
                  .sorted()
                  .toList(),
              relationships.stream()
                  .map(VendorRelationship::sourceKind)
                  .distinct()
                  .sorted()
                  .toList()));
    }
    contexts.sort(
        Comparator.comparing(VendorContext::vendorName)
            .thenComparing(context -> context.vendorId().toString()));
    return contexts;
  }

  private List<MaterialityCount> materialityDistribution(
      Snapshot snapshot, Set<UUID> arrangementIds) {
    Map<String, Long> counts = new TreeMap<>();
    for (UUID arrangementId : arrangementIds) {
      ArrangementData arrangement = snapshot.arrangementsById().get(arrangementId);
      String materiality =
          arrangement == null
                  || arrangement.materiality() == null
                  || arrangement.materiality().isBlank()
              ? ConcentrationData.MATERIALITY_UNKNOWN
              : arrangement.materiality();
      counts.merge(materiality, 1L, Long::sum);
    }
    return counts.entrySet().stream()
        .map(count -> new MaterialityCount(count.getKey(), count.getValue()))
        .toList();
  }

  private static Comparator<Entry> comparator(String sort) {
    Comparator<Entry> byId = Comparator.comparing(entry -> entry.fourthPartyId().toString());
    return switch (sort) {
      case SORT_ARRANGEMENTS ->
          Comparator.comparingLong(Entry::confirmedArrangementCount)
              .reversed()
              .thenComparing(Comparator.comparingLong(Entry::confirmedVendorCount).reversed())
              .thenComparing(byId);
      case SORT_NAME ->
          Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER).thenComparing(byId);
      default ->
          Comparator.comparingLong(Entry::confirmedVendorCount)
              .reversed()
              .thenComparing(Comparator.comparingLong(Entry::confirmedArrangementCount).reversed())
              .thenComparing(byId);
    };
  }

  // --- Impact detail ----------------------------------------------------------------

  private List<ConfirmedArrangement> confirmedArrangements(
      Snapshot snapshot, Analysis analysis, Entity entity) {
    List<ConfirmedArrangement> confirmed = new ArrayList<>();
    for (ArrangementAssociation association :
        analysis.eligibleAssociationsByEntity().getOrDefault(entity.id(), List.of())) {
      ArrangementData arrangement = snapshot.arrangementsById().get(association.arrangementId());
      VendorRelationship relationship =
          analysis.relationshipsById().get(association.vendorFourthPartyId());
      if (arrangement == null || relationship == null) {
        continue;
      }
      confirmed.add(
          new ConfirmedArrangement(
              arrangement.id(),
              arrangement.serviceName(),
              arrangement.businessFunction(),
              arrangement.materiality() == null || arrangement.materiality().isBlank()
                  ? ConcentrationData.MATERIALITY_UNKNOWN
                  : arrangement.materiality(),
              arrangement.materialityBasis(),
              arrangement.status(),
              relationship.vendorId(),
              relationship.vendorName(),
              association.id(),
              relationship.id(),
              association.verifiedByUserId(),
              association.verifiedAt(),
              association.verificationNote(),
              relationship.verifiedByUserId(),
              relationship.verifiedAt(),
              relationship.verificationNote(),
              snapshot.associationEvidence().getOrDefault(association.id(), List.of())));
    }
    confirmed.sort(
        Comparator.comparing(ConfirmedArrangement::serviceName)
            .thenComparing(item -> item.arrangementId().toString())
            .thenComparing(item -> item.associationId().toString()));
    return confirmed;
  }

  private List<VendorAssociatedSystem> vendorAssociatedSystems(Snapshot snapshot, Entry entry) {
    Set<UUID> vendorIds =
        entry.confirmedVendors().stream().map(VendorContext::vendorId).collect(Collectors.toSet());
    Map<UUID, SystemData> systemsById =
        snapshot.systems().stream().collect(Collectors.toMap(SystemData::id, system -> system));
    List<VendorAssociatedSystem> context = new ArrayList<>();
    for (GrantData grant : snapshot.grants()) {
      if (!vendorIds.contains(grant.vendorId())
          || !"Active".equals(grant.lifecycleStatus())
          || !"Confirmed".equals(grant.verificationStatus())) {
        continue;
      }
      SystemData system = systemsById.get(grant.internalSystemId());
      VendorData vendor = snapshot.vendorsById().get(grant.vendorId());
      context.add(
          new VendorAssociatedSystem(
              grant.internalSystemId(),
              system == null ? shortId(grant.internalSystemId()) : system.name(),
              system == null ? null : system.description(),
              system == null ? "Unknown" : system.status(),
              grant.vendorId(),
              vendor == null ? shortId(grant.vendorId()) : vendor.name(),
              grant.id(),
              grant.privilegeLevel(),
              grant.accessMethod(),
              grant.sourceKind(),
              grant.lifecycleStatus(),
              grant.verificationStatus(),
              snapshot.grantEvidence().getOrDefault(grant.id(), List.of()),
              "Access grant record ("
                  + grant.sourceKind()
                  + "; verification "
                  + grant.verificationStatus()
                  + ") — vendor access, not fourth-party access"));
    }
    context.sort(
        Comparator.comparing(VendorAssociatedSystem::vendorName)
            .thenComparing(VendorAssociatedSystem::systemName)
            .thenComparing(item -> item.grantId().toString()));
    return context;
  }

  private MissingInfo missingInfo(
      Snapshot snapshot, Analysis analysis, Entity entity, Entry entry) {
    List<VendorRelationship> relationships =
        snapshot.relationships().stream()
            .filter(relationship -> relationship.fourthPartyId().equals(entity.id()))
            .toList();
    List<ArrangementAssociation> associations =
        snapshot.associations().stream()
            .filter(association -> association.fourthPartyId().equals(entity.id()))
            .toList();
    long unverifiedRelationships =
        relationships.stream().filter(r -> "UNVERIFIED".equals(r.status())).count();
    long terminalRelationships = relationships.stream().filter(r -> isTerminal(r.status())).count();
    long unconfirmedAssociations =
        associations.stream().filter(a -> !"CONFIRMED".equals(a.status())).count();
    long excludedForRelationship =
        associations.stream()
            .filter(a -> "CONFIRMED".equals(a.status()))
            .filter(a -> !associationEligible(snapshot, a, analysis.relationshipsById()))
            .count();
    long missingMateriality =
        entry.materialityDistribution().stream()
            .filter(count -> ConcentrationData.MATERIALITY_UNKNOWN.equals(count.materiality()))
            .mapToLong(MaterialityCount::arrangements)
            .sum();
    Set<UUID> vendorsWithConfirmedGrants =
        snapshot.grants().stream()
            .filter(
                grant ->
                    "Active".equals(grant.lifecycleStatus())
                        && "Confirmed".equals(grant.verificationStatus()))
            .map(GrantData::vendorId)
            .collect(Collectors.toSet());
    long vendorsWithoutGrants =
        entry.confirmedVendors().stream()
            .filter(vendor -> !vendorsWithConfirmedGrants.contains(vendor.vendorId()))
            .count();
    long dependentNames =
        entry.confirmedVendors().stream()
            .mapToLong(
                vendor ->
                    snapshot
                        .dependentSystemNamesByVendor()
                        .getOrDefault(vendor.vendorId(), List.of())
                        .size())
            .sum();

    List<String> notes = new ArrayList<>();
    if (isTerminal(entity.status())) {
      notes.add(
          "This fourth party is "
              + entity.status().toLowerCase(Locale.ROOT)
              + "; its records are history and contribute nothing to concentration metrics.");
    } else if ("UNVERIFIED".equals(entity.status())) {
      notes.add(
          "The fourth-party entity claim itself is unverified. Confirmed vendor relationships"
              + " still count (the claims confirm independently), but the organization's identity"
              + " has not been confirmed.");
    }
    if (unverifiedRelationships > 0) {
      notes.add(
          unverifiedRelationships
              + " vendor relationship(s) are unverified and excluded from every count above."
              + " Unverified means not yet confirmed — not proof the relationship does not"
              + " exist.");
    }
    if (terminalRelationships > 0) {
      notes.add(
          terminalRelationships
              + " vendor relationship(s) are revoked/ended and excluded as history.");
    }
    if (unconfirmedAssociations > 0) {
      notes.add(
          unconfirmedAssociations
              + " arrangement association(s) are not confirmed and excluded. A confirmed vendor"
              + " relationship never creates an arrangement association on its own.");
    }
    if (excludedForRelationship > 0) {
      notes.add(
          excludedForRelationship
              + " confirmed association(s) are excluded because the underlying vendor relationship"
              + " is not confirmed/active or the arrangement's vendor does not match it.");
    }
    if (entry.confirmedVendorCount() > 0 && entry.confirmedArrangementCount() == 0) {
      notes.add(
          "No confirmed arrangement association is recorded. That is missing information, not"
              + " proof that no arrangement depends on this fourth party.");
    }
    if (missingMateriality > 0) {
      notes.add(
          missingMateriality
              + " confirmed arrangement(s) have no stored materiality determination and are shown"
              + " as Unknown.");
    }
    if (vendorsWithoutGrants > 0) {
      notes.add(
          vendorsWithoutGrants
              + " confirmed vendor(s) have no confirmed, active access grant recorded, so no"
              + " vendor-associated system context can be shown for them. No recorded grant is"
              + " not proof of no system access.");
    }
    if (entry.eligibleRecordsWithoutEvidence() > 0) {
      notes.add(
          entry.eligibleRecordsWithoutEvidence()
              + " confirmed record(s) have no linked evidence document; confirmation rests on the"
              + " recorded verification basis alone.");
    }
    if (dependentNames > 0) {
      notes.add(
          dependentNames
              + " dependent-system name(s) are recorded on the confirmed vendor(s). Those are"
              + " unverified names only — never matched to this fourth party or to internal"
              + " systems by name.");
    }
    return new MissingInfo(
        unverifiedRelationships,
        terminalRelationships,
        unconfirmedAssociations,
        excludedForRelationship,
        missingMateriality,
        vendorsWithoutGrants,
        entry.eligibleRecordsWithoutEvidence(),
        dependentNames,
        notes);
  }

  /** Deterministic, record-derived explanation. No AI, no prediction, no score. */
  private String explanation(Entity entity, Entry entry, List<VendorAssociatedSystem> systems) {
    StringBuilder text = new StringBuilder();
    text.append(entity.name())
        .append(" is a recorded ")
        .append(entity.partyType().toLowerCase(Locale.ROOT).replace('_', ' '))
        .append(" (entity status ")
        .append(entity.status().toLowerCase(Locale.ROOT))
        .append("). ");
    if (entry.confirmedVendorCount() == 0) {
      text.append(
          "No confirmed vendor relationship is recorded, so it contributes nothing to"
              + " concentration metrics yet; any unverified claims are listed as missing"
              + " information below. ");
    } else {
      text.append("Confirmed vendor relationships connect it to ")
          .append(entry.confirmedVendorCount())
          .append(" distinct vendor(s): ")
          .append(
              entry.confirmedVendors().stream()
                  .map(VendorContext::vendorName)
                  .collect(Collectors.joining(", ")))
          .append(". ");
    }
    if (entry.confirmedArrangementCount() == 0) {
      text.append("No confirmed arrangement association is recorded. ");
    } else {
      text.append("Confirmed associations link it to ")
          .append(entry.confirmedArrangementCount())
          .append(" distinct arrangement(s)");
      if (entry.arrangementShare().sharePercent() != null) {
        text.append(", which is ")
            .append(entry.arrangementShare().numerator())
            .append(" of the ")
            .append(entry.arrangementShare().denominator())
            .append(" arrangement(s) with at least one confirmed fourth-party association (")
            .append(entry.arrangementShare().sharePercent())
            .append("%)");
      }
      text.append(". Materiality as stored: ")
          .append(
              entry.materialityDistribution().stream()
                  .map(count -> count.arrangements() + " " + count.materiality())
                  .collect(Collectors.joining(", ")))
          .append(". ");
    }
    long distinctSystems =
        systems.stream().map(VendorAssociatedSystem::systemId).distinct().count();
    if (distinctSystems > 0) {
      text.append("The confirmed vendor(s) hold confirmed, active access grants to ")
          .append(distinctSystems)
          .append(
              " internal system(s); that is vendor-associated context, not fourth-party"
                  + " access. ");
    }
    if (entry.incompleteCount() > 0) {
      text.append(entry.incompleteCount())
          .append(
              " record(s) are excluded from these counts as unverified, revoked or ended;"
                  + " they are itemised as missing information. ");
    }
    text.append(
        "Counts reflect confirmed records only and describe recorded connectedness — they are not"
            + " a risk score and do not predict disruption or loss.");
    return text.toString();
  }

  // --- Shared -----------------------------------------------------------------------

  private static long countEntities(Snapshot snapshot, String status) {
    return snapshot.entities().stream().filter(entity -> status.equals(entity.status())).count();
  }

  private List<String> portfolioGaps(Snapshot snapshot, Analysis analysis) {
    List<String> gaps = new ArrayList<>();
    gaps.add(
        "Metrics count confirmed records only. Unverified, revoked and ended claims are excluded"
            + " and reported as incomplete counts — missing confirmation is not proof a dependency"
            + " does not exist.");
    gaps.add(
        "Ranking is most connected by recorded counts, not highest risk. No composite score,"
            + " failure probability or financial impact is computed.");
    long dependentNames =
        snapshot.dependentSystemNamesByVendor().values().stream().mapToLong(List::size).sum();
    if (dependentNames > 0) {
      gaps.add(
          dependentNames
              + " vendor dependent-system name record(s) exist but are unverified names, never"
              + " matched to fourth parties or internal systems by name.");
    }
    if (analysis.denominatorArrangements().isEmpty()) {
      gaps.add(
          "No arrangement has a confirmed fourth-party association yet, so arrangement shares"
              + " have no denominator and none are shown.");
    }
    return gaps;
  }

  private static String shortId(UUID id) {
    return id.toString().substring(0, 8) + "…";
  }
}
