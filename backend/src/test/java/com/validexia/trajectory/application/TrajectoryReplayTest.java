package com.validexia.trajectory.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.trajectory.application.TrajectoryReplay.Current;
import com.validexia.trajectory.application.TrajectoryReplay.Event;
import com.validexia.trajectory.application.TrajectoryReplay.Metrics;
import com.validexia.trajectory.application.TrajectoryReplay.Result;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure replay tests (M3.9): chain-order determinism, eligibility mirroring M3.7/M3.8 (parent
 * revocation cascades out of metrics, material change reverts to unverified, historical materiality
 * effective at the time), grant vendor-context, and malformed-event classification. No database.
 */
class TrajectoryReplayTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final UUID VENDOR = UUID.randomUUID();
  private static final UUID ENTITY = UUID.randomUUID();
  private static final UUID REL = UUID.randomUUID();
  private static final UUID ARRANGEMENT = UUID.randomUUID();
  private static final UUID ASSOC = UUID.randomUUID();
  private static final UUID SYSTEM = UUID.randomUUID();
  private static final UUID GRANT = UUID.randomUUID();

  private static Event event(long seq, String action, UUID entityId, Map<String, Object> details) {
    return new Event(
        seq, T0.plusSeconds(seq * 60), "actor", action, "x", entityId.toString(), details);
  }

  private static Current emptyCurrent() {
    return new Current(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
  }

  private static List<Event> confirmedChain() {
    return List.of(
        event(1, "FOURTH_PARTY_CREATED", ENTITY, Map.of("partyType", "OTHER")),
        event(
            2,
            "ARRANGEMENT_CREATED",
            ARRANGEMENT,
            Map.of("vendorId", VENDOR.toString(), "materiality", "Not Material")),
        event(
            3,
            "VENDOR_FOURTH_PARTY_CREATED",
            REL,
            Map.of("vendorId", VENDOR.toString(), "fourthPartyId", ENTITY.toString())),
        event(4, "VENDOR_FOURTH_PARTY_CONFIRMED", REL, Map.of("newStatus", "CONFIRMED")),
        event(
            5,
            "ARRANGEMENT_FOURTH_PARTY_CREATED",
            ASSOC,
            Map.of("vendorFourthPartyId", REL.toString(), "arrangementId", ARRANGEMENT.toString())),
        event(6, "ARRANGEMENT_FOURTH_PARTY_CONFIRMED", ASSOC, Map.of("newStatus", "CONFIRMED")));
  }

  @Test
  void eligibilityAndHistoricalMateriality() {
    List<Event> events = new java.util.ArrayList<>(confirmedChain());
    // Materiality flips after confirmation: distribution must use the value
    // effective at each point, not today's.
    events.add(
        event(
            7,
            "ARRANGEMENT_UPDATED",
            ARRANGEMENT,
            Map.of("vendorId", VENDOR.toString(), "materiality", "Material")));
    Result result = TrajectoryReplay.replay(events, emptyCurrent());
    assertTrue(result.malformed().isEmpty(), result.malformed().toString());
    Metrics beforeConfirm = result.metricsAfterEachEvent().get(2);
    assertEquals(0, beforeConfirm.confirmedVendorRelationships());
    Metrics confirmed = result.metricsAfterEachEvent().get(5);
    assertEquals(1, confirmed.confirmedVendorRelationships());
    assertEquals(1, confirmed.confirmedArrangementAssociations());
    assertEquals(Map.of("Not Material", 1L), confirmed.materialityDistribution());
    Metrics afterFlip = result.metricsAfterEachEvent().get(6);
    assertEquals(Map.of("Material", 1L), afterFlip.materialityDistribution());
    assertEquals(1L, afterFlip.distinctVendorsByFourthParty().get(ENTITY));
  }

  @Test
  void parentRevocationCascadesAndMaterialChangeReverts() {
    List<Event> events = new java.util.ArrayList<>(confirmedChain());
    events.add(
        event(
            7,
            "VENDOR_FOURTH_PARTY_REVERIFICATION_REQUIRED",
            REL,
            Map.of("previousStatus", "CONFIRMED", "newStatus", "UNVERIFIED")));
    events.add(event(8, "VENDOR_FOURTH_PARTY_CONFIRMED", REL, Map.of("newStatus", "CONFIRMED")));
    events.add(event(9, "VENDOR_FOURTH_PARTY_REVOKED", REL, Map.of("newStatus", "REVOKED")));
    Result result = TrajectoryReplay.replay(events, emptyCurrent());
    assertTrue(result.malformed().isEmpty(), result.malformed().toString());
    // Reverted: relationship and its association both leave the metrics.
    assertEquals(0, result.metricsAfterEachEvent().get(6).confirmedVendorRelationships());
    assertEquals(0, result.metricsAfterEachEvent().get(6).confirmedArrangementAssociations());
    // Re-confirmed: both return (association claim itself never changed).
    assertEquals(1, result.metricsAfterEachEvent().get(7).confirmedArrangementAssociations());
    // Revoked parent: association excluded even though its own status is CONFIRMED.
    assertEquals(0, result.metricsAfterEachEvent().get(8).confirmedArrangementAssociations());
    // Status intervals record the full lifecycle.
    var intervals = result.intervalsByRecord().get("vendor_relationship:" + REL);
    assertEquals(
        List.of("UNVERIFIED", "CONFIRMED", "UNVERIFIED", "CONFIRMED", "REVOKED"),
        intervals.stream().map(i -> i.status()).toList());
  }

  @Test
  void entityTerminalExcludesRelationshipsAndGrantContextIsVendorOnly() {
    List<Event> events = new java.util.ArrayList<>(confirmedChain());
    events.add(event(7, "INTERNAL_SYSTEM_CREATED", SYSTEM, Map.of()));
    events.add(
        event(
            8,
            "ACCESS_GRANT_CREATED",
            GRANT,
            Map.of("vendorId", VENDOR.toString(), "internalSystemId", SYSTEM.toString())));
    events.add(event(9, "ACCESS_GRANT_CONFIRMED", GRANT, Map.of("to", "Confirmed")));
    events.add(event(10, "ACCESS_GRANT_SUSPENDED", GRANT, Map.of("to", "Suspended")));
    events.add(event(11, "ACCESS_GRANT_REINSTATED", GRANT, Map.of("to", "Active")));
    events.add(event(12, "FOURTH_PARTY_ENDED", ENTITY, Map.of("newStatus", "ENDED")));
    Result result = TrajectoryReplay.replay(events, emptyCurrent());
    assertTrue(result.malformed().isEmpty(), result.malformed().toString());
    assertEquals(0, result.metricsAfterEachEvent().get(7).vendorAssociatedSystems());
    assertEquals(1, result.metricsAfterEachEvent().get(8).vendorAssociatedSystems());
    assertEquals(0, result.metricsAfterEachEvent().get(9).vendorAssociatedSystems());
    assertEquals(1, result.metricsAfterEachEvent().get(10).vendorAssociatedSystems());
    // Entity ended: relationship no longer eligible, so vendor context drops too.
    assertEquals(0, result.metricsAfterEachEvent().get(11).confirmedVendorRelationships());
    assertEquals(0, result.metricsAfterEachEvent().get(11).vendorAssociatedSystems());
  }

  @Test
  void malformedTransitionsAreClassifiedNotApplied() {
    List<Event> events =
        List.of(
            event(1, "VENDOR_FOURTH_PARTY_CONFIRMED", REL, Map.of("newStatus", "CONFIRMED")),
            event(2, "FOURTH_PARTY_CREATED", ENTITY, Map.of()),
            event(3, "FOURTH_PARTY_CREATED", ENTITY, Map.of()),
            event(4, "FOURTH_PARTY_CONFIRMED", ENTITY, Map.of()),
            event(5, "FOURTH_PARTY_CONFIRMED", ENTITY, Map.of()));
    Result result = TrajectoryReplay.replay(events, emptyCurrent());
    assertEquals(3, result.malformed().size(), result.malformed().toString());
    assertEquals("CONFIRMED", result.finalState().entities.get(ENTITY));
    // Replay is idempotent: same input, same output.
    Result again = TrajectoryReplay.replay(events, emptyCurrent());
    assertEquals(result.malformed(), again.malformed());
    assertEquals(
        result.metricsAfterEachEvent().get(4).confirmedFourthParties(),
        again.metricsAfterEachEvent().get(4).confirmedFourthParties());
  }

  @Test
  void classificationInventory() {
    assertEquals("RECONSTRUCTABLE", TrajectoryReplay.classification("FOURTH_PARTY_CREATED"));
    assertEquals("TIMELINE_ONLY", TrajectoryReplay.classification("INTERNAL_SYSTEM_UPDATED"));
    assertEquals("UNSUPPORTED", TrajectoryReplay.classification("AGENT_RUN_CREATED"));
  }
}
