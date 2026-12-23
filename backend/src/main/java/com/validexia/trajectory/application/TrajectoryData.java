package com.validexia.trajectory.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Risk Trajectory Intelligence (M3.9) response shapes: historical, read-only projections replayed
 * from the tenant's hash-chained audit events. Every historical response carries {@link Coverage};
 * when coverage is incomplete, aggregate comparisons (series points, net change) are withheld and
 * only the timeline is shown. Counts are deterministic record counts — no score, no prediction, no
 * improvement/deterioration language.
 */
public final class TrajectoryData {

  private TrajectoryData() {}

  /** Chain integrity as reported by the existing audit verification function. */
  public record Integrity(boolean verified, @Nullable Long firstBadSeq) {}

  /**
   * Whether the audit history supports aggregate historical claims. {@code complete} is true only
   * when the chain verifies, replay was not truncated, no event was malformed, and replaying every
   * relevant event reproduces the current records exactly. {@code reasons} holds stable codes (see
   * TrajectoryService); {@code conflicts} surfaces timestamp/audit disagreements without hiding
   * them.
   */
  public record Coverage(
      boolean complete,
      @Nullable Instant earliestEventAt,
      @Nullable Instant latestEventAt,
      long relevantEventCount,
      boolean truncated,
      Integrity integrity,
      List<String> reasons,
      List<String> conflicts) {}

  /** Current confirmed counts, reconciled with the M3.8 concentration overview. */
  public record CurrentCounts(
      long confirmedFourthParties,
      long confirmedVendorRelationships,
      long confirmedArrangementAssociations,
      long distinctConfirmedVendors,
      long arrangementsWithConfirmedAssociation,
      Map<String, Long> materialityDistribution,
      long vendorAssociatedSystems) {}

  /**
   * Start/end/net for one metric over the full reconstructable history (complete coverage only).
   */
  public record NetChange(String metric, long startValue, long endValue, long netChange) {}

  public record Overview(
      Coverage coverage,
      CurrentCounts current,
      Map<String, Long> changeCountsByCategory,
      List<NetChange> netChanges,
      List<String> notes) {}

  /**
   * One sanitized timeline entry. {@code fields} is an allowlisted subset of the audit details
   * (statuses and record ids only) — raw audit payloads, verification notes, reasons and names are
   * never exposed.
   */
  public record TimelineEvent(
      long seq,
      Instant at,
      String action,
      String category,
      String classification,
      String entityType,
      @Nullable String entityId,
      @Nullable String actorId,
      Map<String, String> fields) {}

  public record Events(
      Coverage coverage, List<TimelineEvent> events, long total, int limit, int offset) {}

  /** One series point: metric value effective from {@code at} until the next point. */
  public record SeriesPoint(Instant at, long value, @Nullable Map<String, Long> distribution) {}

  public record Series(
      Coverage coverage,
      String metric,
      @Nullable Instant from,
      @Nullable Instant to,
      boolean bucketedDaily,
      List<SeriesPoint> points,
      @Nullable Long startValue,
      @Nullable Long endValue,
      @Nullable Long netChange,
      String explanation) {}

  /** A status interval for one record, derived from replay (end null = still in this status). */
  public record StatusInterval(String status, Instant from, @Nullable Instant to) {}

  public record EntityHistory(
      Coverage coverage,
      String entityType,
      UUID entityId,
      @Nullable String currentStatus,
      List<StatusInterval> statusIntervals,
      List<TimelineEvent> events,
      boolean eventsTruncated,
      @Nullable List<SeriesPoint> distinctVendorSeries,
      List<String> notes) {}
}
