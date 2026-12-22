package com.validexia.dependencies.application;

import com.validexia.access.application.AccessData.ActiveEvidenceLink;
import com.validexia.access.application.AccessData.GrantData;
import com.validexia.access.application.AccessData.SystemData;
import com.validexia.access.application.AccessService;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.dependencies.application.DependencyData.Counts;
import com.validexia.dependencies.application.DependencyData.Detail;
import com.validexia.dependencies.application.DependencyData.EntitySummary;
import com.validexia.dependencies.application.DependencyData.Filters;
import com.validexia.dependencies.application.DependencyData.Overview;
import com.validexia.dependencies.application.DependencyData.Relationship;
import com.validexia.platform.errors.ApiException;
import com.validexia.vendors.application.VendorData;
import com.validexia.vendors.application.VendorService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Vendor Dependency Intelligence (M3.6): a read-only projection connecting the tenant's recorded
 * arrangements, vendors, access grants and internal systems. It composes the existing modules'
 * tenant-guarded list reads — six bounded queries per request, no per-record lookups — and holds no
 * state of its own: no new table, no parallel source of truth, no mutation endpoint.
 *
 * <p>Only persisted relationships are shown. An arrangement links to its vendor (V18 composite FK);
 * an access grant links a vendor to an internal system (V16 composite FKs). There is NO persisted
 * arrangement-to-system relationship, so arrangement detail lists the vendor's access relationships
 * separately, labelled as the vendor's, with the gap stated. Missing data is reported as missing
 * ("no recorded grant"), never as proof that no dependency exists. No risk score, criticality guess
 * or trajectory is computed; vendor criticality tiers and arrangement materiality are displayed
 * with their recorded meaning only.
 */
@Service
public class DependencyService {

  private final VendorService vendors;
  private final ArrangementService arrangements;
  private final AccessService access;

  public DependencyService(
      VendorService vendors, ArrangementService arrangements, AccessService access) {
    this.vendors = vendors;
    this.arrangements = arrangements;
    this.access = access;
  }

  /** One consistent read of the four source modules plus active evidence links. */
  private record Snapshot(
      List<VendorData> vendors,
      List<ArrangementData> arrangements,
      List<SystemData> systems,
      List<GrantData> grants,
      Map<UUID, List<UUID>> evidenceByGrant,
      Map<UUID, List<String>> dependentSystemNamesByVendor) {}

  private Snapshot snapshot(UUID tenantId, UUID userId) {
    List<VendorData> vendorList = vendors.listVendors(tenantId, userId);
    List<ArrangementData> arrangementList = arrangements.listArrangements(tenantId, userId);
    List<SystemData> systemList = access.listSystemRecords(tenantId, userId);
    List<GrantData> grantList = access.listGrants(tenantId, userId, null, null, null, null);
    Map<UUID, List<UUID>> evidence = new HashMap<>();
    for (ActiveEvidenceLink link : access.listActiveEvidenceLinks(tenantId, userId)) {
      evidence.computeIfAbsent(link.grantId(), key -> new ArrayList<>()).add(link.documentId());
    }
    Map<UUID, List<String>> dependentSystems = new HashMap<>();
    for (VendorData.DependentSystemRecord record :
        vendors.listAllDependentSystems(tenantId, userId)) {
      dependentSystems
          .computeIfAbsent(record.vendorId(), key -> new ArrayList<>())
          .add(record.name());
    }
    return new Snapshot(
        vendorList, arrangementList, systemList, grantList, evidence, dependentSystems);
  }

  public Overview overview(UUID tenantId, UUID userId, Filters filters) {
    Snapshot snapshot = snapshot(tenantId, userId);
    List<Relationship> all = relationships(snapshot);
    List<Relationship> filtered =
        all.stream().filter(relationship -> matches(relationship, filters)).toList();
    int from = Math.min(filters.offset(), filtered.size());
    int to = Math.min(from + filters.limit(), filtered.size());
    return new Overview(
        counts(snapshot),
        filtered.subList(from, to),
        filtered.size(),
        filters.limit(),
        filters.offset(),
        portfolioGaps(snapshot));
  }

  public Detail vendorDetail(UUID tenantId, UUID userId, UUID vendorId) {
    Snapshot snapshot = snapshot(tenantId, userId);
    VendorData vendor =
        snapshot.vendors().stream()
            .filter(candidate -> candidate.id().equals(vendorId))
            .findFirst()
            .orElseThrow(() -> notFound("vendor", vendorId));
    List<Relationship> relationships =
        relationships(snapshot).stream()
            .filter(
                relationship ->
                    (DependencyData.ARRANGEMENT_VENDOR.equals(relationship.type())
                            && relationship.targetId().equals(vendorId))
                        || (DependencyData.VENDOR_SYSTEM_ACCESS.equals(relationship.type())
                            && relationship.sourceId().equals(vendorId)))
            .toList();
    List<EntitySummary> related = new ArrayList<>();
    snapshot.arrangements().stream()
        .filter(arrangement -> arrangement.vendorId().equals(vendorId))
        .forEach(arrangement -> related.add(arrangementSummary(arrangement)));
    Set<UUID> systemIds =
        snapshot.grants().stream()
            .filter(grant -> grant.vendorId().equals(vendorId))
            .map(GrantData::internalSystemId)
            .collect(Collectors.toSet());
    snapshot.systems().stream()
        .filter(system -> systemIds.contains(system.id()))
        .forEach(system -> related.add(systemSummary(system)));
    List<String> gaps = new ArrayList<>();
    if (snapshot.grants().stream().noneMatch(grant -> grant.vendorId().equals(vendorId))) {
      gaps.add(
          "No access grant is recorded for this vendor. That means no recorded grant — it is not"
              + " proof the vendor has no system access.");
    }
    if (snapshot.arrangements().stream()
        .noneMatch(arrangement -> arrangement.vendorId().equals(vendorId))) {
      gaps.add("No arrangement is recorded for this vendor in the arrangements register.");
    }
    List<String> dependentNames =
        snapshot.dependentSystemNamesByVendor().getOrDefault(vendorId, List.of());
    if (!dependentNames.isEmpty()) {
      gaps.add(
          "This vendor also has "
              + dependentNames.size()
              + " recorded dependent-system name(s) ("
              + String.join(", ", dependentNames)
              + "). Those records are names only, not linked to internal-system records, so"
              + " they are not shown as relationships here and must not be matched by name.");
    }
    return new Detail(vendorSummary(vendor), relationships, related, List.of(), gaps);
  }

  public Detail arrangementDetail(UUID tenantId, UUID userId, UUID arrangementId) {
    Snapshot snapshot = snapshot(tenantId, userId);
    ArrangementData arrangement =
        snapshot.arrangements().stream()
            .filter(candidate -> candidate.id().equals(arrangementId))
            .findFirst()
            .orElseThrow(() -> notFound("arrangement", arrangementId));
    List<Relationship> all = relationships(snapshot);
    List<Relationship> relationships =
        all.stream()
            .filter(
                relationship ->
                    DependencyData.ARRANGEMENT_VENDOR.equals(relationship.type())
                        && relationship.sourceId().equals(arrangementId))
            .toList();
    // The vendor's access relationships are context, never the arrangement's systems: no
    // persisted arrangement-to-system relationship exists to claim otherwise.
    List<Relationship> vendorAccess =
        all.stream()
            .filter(
                relationship ->
                    DependencyData.VENDOR_SYSTEM_ACCESS.equals(relationship.type())
                        && relationship.sourceId().equals(arrangement.vendorId()))
            .toList();
    List<EntitySummary> related =
        snapshot.vendors().stream()
            .filter(vendor -> vendor.id().equals(arrangement.vendorId()))
            .map(DependencyService::vendorSummary)
            .toList();
    List<String> gaps =
        List.of(
            "No direct arrangement-to-system relationship is recorded in Validexia. The access"
                + " relationships below belong to the vendor as a whole and must not be read as"
                + " the systems this arrangement uses.");
    return new Detail(arrangementSummary(arrangement), relationships, related, vendorAccess, gaps);
  }

  public Detail systemDetail(UUID tenantId, UUID userId, UUID systemId) {
    Snapshot snapshot = snapshot(tenantId, userId);
    SystemData system =
        snapshot.systems().stream()
            .filter(candidate -> candidate.id().equals(systemId))
            .findFirst()
            .orElseThrow(() -> notFound("internal system", systemId));
    List<Relationship> relationships =
        relationships(snapshot).stream()
            .filter(
                relationship ->
                    DependencyData.VENDOR_SYSTEM_ACCESS.equals(relationship.type())
                        && relationship.targetId().equals(systemId))
            .toList();
    Set<UUID> vendorIds =
        snapshot.grants().stream()
            .filter(grant -> grant.internalSystemId().equals(systemId))
            .map(GrantData::vendorId)
            .collect(Collectors.toSet());
    List<EntitySummary> related = new ArrayList<>();
    snapshot.vendors().stream()
        .filter(vendor -> vendorIds.contains(vendor.id()))
        .forEach(vendor -> related.add(vendorSummary(vendor)));
    snapshot.arrangements().stream()
        .filter(arrangement -> vendorIds.contains(arrangement.vendorId()))
        .forEach(arrangement -> related.add(arrangementSummary(arrangement)));
    List<String> gaps = new ArrayList<>();
    if (relationships.isEmpty()) {
      gaps.add(
          "No access grant is recorded for this system. That means no recorded vendor access —"
              + " it is not proof no vendor can reach it.");
    }
    gaps.add(
        "Arrangements listed here belong to vendors with recorded access to this system; no"
            + " arrangement is directly linked to a system in the recorded data.");
    return new Detail(systemSummary(system), relationships, related, List.of(), gaps);
  }

  // --- Projection -----------------------------------------------------------

  private static List<Relationship> relationships(Snapshot snapshot) {
    Map<UUID, String> vendorNames =
        snapshot.vendors().stream().collect(Collectors.toMap(VendorData::id, VendorData::name));
    Map<UUID, String> systemNames =
        snapshot.systems().stream().collect(Collectors.toMap(SystemData::id, SystemData::name));
    List<Relationship> relationships = new ArrayList<>();
    for (ArrangementData arrangement : snapshot.arrangements()) {
      relationships.add(
          new Relationship(
              arrangement.id(),
              DependencyData.ARRANGEMENT_VENDOR,
              "arrangement",
              arrangement.id(),
              arrangement.serviceName(),
              "vendor",
              arrangement.vendorId(),
              vendorNames.getOrDefault(arrangement.vendorId(), shortId(arrangement.vendorId())),
              arrangement.status(),
              null,
              null,
              null,
              null,
              arrangement.materiality(),
              List.of(),
              "Arrangements register record (vendor foreign key)",
              arrangement.createdAt(),
              arrangement.updatedAt()));
    }
    for (GrantData grant : snapshot.grants()) {
      relationships.add(
          new Relationship(
              grant.id(),
              DependencyData.VENDOR_SYSTEM_ACCESS,
              "vendor",
              grant.vendorId(),
              vendorNames.getOrDefault(grant.vendorId(), shortId(grant.vendorId())),
              "internal_system",
              grant.internalSystemId(),
              systemNames.getOrDefault(grant.internalSystemId(), shortId(grant.internalSystemId())),
              grant.lifecycleStatus(),
              grant.verificationStatus(),
              grant.privilegeLevel(),
              grant.accessMethod(),
              grant.sourceKind(),
              null,
              snapshot.evidenceByGrant().getOrDefault(grant.id(), List.of()),
              "Access grant record ("
                  + grant.sourceKind()
                  + "; verification "
                  + grant.verificationStatus()
                  + ")",
              grant.createdAt(),
              grant.updatedAt()));
    }
    relationships.sort(
        Comparator.comparing(Relationship::type)
            .thenComparing(Relationship::sourceName)
            .thenComparing(Relationship::targetName)
            .thenComparing(relationship -> relationship.id().toString()));
    return relationships;
  }

  private static boolean matches(Relationship relationship, Filters filters) {
    boolean access = DependencyData.VENDOR_SYSTEM_ACCESS.equals(relationship.type());
    if (filters.vendorId() != null) {
      UUID relationshipVendor = access ? relationship.sourceId() : relationship.targetId();
      if (!filters.vendorId().equals(relationshipVendor)) {
        return false;
      }
    }
    if (filters.arrangementId() != null
        && (access || !filters.arrangementId().equals(relationship.sourceId()))) {
      return false;
    }
    if (filters.systemId() != null
        && (!access || !filters.systemId().equals(relationship.targetId()))) {
      return false;
    }
    if (filters.status() != null
        && !filters.status().equals(relationship.status())
        && !filters.status().equals(relationship.verificationStatus())) {
      return false;
    }
    if (filters.privilegeLevel() != null
        && !filters.privilegeLevel().equals(relationship.privilegeLevel())) {
      return false;
    }
    return filters.accessMethod() == null
        || filters.accessMethod().equals(relationship.accessMethod());
  }

  private static Counts counts(Snapshot snapshot) {
    Set<UUID> vendorsWithGrants = new HashSet<>();
    Set<UUID> systemsWithGrants = new HashSet<>();
    Map<UUID, Set<UUID>> systemsByVendor = new HashMap<>();
    for (GrantData grant : snapshot.grants()) {
      vendorsWithGrants.add(grant.vendorId());
      systemsWithGrants.add(grant.internalSystemId());
      systemsByVendor
          .computeIfAbsent(grant.vendorId(), key -> new HashSet<>())
          .add(grant.internalSystemId());
    }
    return new Counts(
        snapshot.arrangements().size(),
        snapshot.arrangements().stream()
            .filter(arrangement -> "Material".equals(arrangement.materiality()))
            .count(),
        snapshot.vendors().size(),
        snapshot.systems().size(),
        snapshot.grants().size(),
        countGrants(snapshot, "Active", null),
        countGrants(snapshot, "Suspended", null),
        countGrants(snapshot, "Revoked", null),
        countGrants(snapshot, null, "Unverified"),
        countGrants(snapshot, null, "Confirmed"),
        countGrants(snapshot, null, "Rejected"),
        snapshot.grants().stream()
            .filter(
                grant -> snapshot.evidenceByGrant().getOrDefault(grant.id(), List.of()).isEmpty())
            .count(),
        snapshot.vendors().stream()
            .filter(vendor -> !vendorsWithGrants.contains(vendor.id()))
            .count(),
        snapshot.systems().stream()
            .filter(system -> !systemsWithGrants.contains(system.id()))
            .count(),
        systemsByVendor.values().stream().filter(systems -> systems.size() > 1).count());
  }

  private static long countGrants(
      Snapshot snapshot,
      @org.jspecify.annotations.Nullable String lifecycleStatus,
      @org.jspecify.annotations.Nullable String verificationStatus) {
    return snapshot.grants().stream()
        .filter(
            grant ->
                (lifecycleStatus == null || lifecycleStatus.equals(grant.lifecycleStatus()))
                    && (verificationStatus == null
                        || verificationStatus.equals(grant.verificationStatus())))
        .count();
  }

  private static List<String> portfolioGaps(Snapshot snapshot) {
    List<String> gaps = new ArrayList<>();
    gaps.add(
        "Arrangements are not directly linked to internal systems in the recorded data;"
            + " arrangement-to-system impact cannot be read from this view yet.");
    gaps.add(
        "Access grants carry no expiry date in the recorded model, so expired access cannot be"
            + " distinguished here; lifecycle and verification status are shown instead.");
    Counts counts = counts(snapshot);
    if (counts.vendorsWithNoRecordedGrant() > 0) {
      gaps.add(
          counts.vendorsWithNoRecordedGrant()
              + " vendor(s) have no recorded access grant — no recorded grant is not proof of no"
              + " system access.");
    }
    long dependentSystemRecords =
        snapshot.dependentSystemNamesByVendor().values().stream().mapToLong(List::size).sum();
    if (dependentSystemRecords > 0) {
      gaps.add(
          dependentSystemRecords
              + " vendor dependent-system name record(s) exist but are not linked to"
              + " internal-system records, so they are not shown as relationships here.");
    }
    if (counts.grantsWithoutEvidence() > 0) {
      gaps.add(
          counts.grantsWithoutEvidence()
              + " recorded access relationship(s) have no linked evidence document.");
    }
    return gaps;
  }

  // --- Summaries --------------------------------------------------------------

  private static EntitySummary vendorSummary(VendorData vendor) {
    return new EntitySummary(
        "vendor",
        vendor.id(),
        vendor.name(),
        vendor.status(),
        "Criticality " + vendor.criticality() + " (recorded vendor tier)",
        vendor.createdAt(),
        vendor.updatedAt());
  }

  private static EntitySummary arrangementSummary(ArrangementData arrangement) {
    return new EntitySummary(
        "arrangement",
        arrangement.id(),
        arrangement.serviceName(),
        arrangement.status(),
        "Materiality " + arrangement.materiality() + " (firm's recorded determination)",
        arrangement.createdAt(),
        arrangement.updatedAt());
  }

  private static EntitySummary systemSummary(SystemData system) {
    return new EntitySummary(
        "internal_system",
        system.id(),
        system.name(),
        system.status(),
        system.description(),
        system.createdAt(),
        system.updatedAt());
  }

  private static String shortId(UUID id) {
    return id.toString().substring(0, 8) + "…";
  }

  private static ApiException notFound(String kind, UUID id) {
    return new ApiException(
        HttpStatus.NOT_FOUND, "dependency_entity_not_found", "No " + kind + " " + id);
  }
}
