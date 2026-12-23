package com.validexia.trajectory.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.trajectory.application.TrajectoryData.EntityHistory;
import com.validexia.trajectory.application.TrajectoryData.Events;
import com.validexia.trajectory.application.TrajectoryData.Overview;
import com.validexia.trajectory.application.TrajectoryData.Series;
import com.validexia.trajectory.application.TrajectoryService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Risk Trajectory Intelligence endpoints (M3.9): historical, read-only replay of the tenant's audit
 * chain. Scoped to the caller's per-request tenant; no tenant input is accepted and an id from
 * another tenant is simply not found. No mutation endpoints, no raw audit payloads, no score or
 * forecast. Dates accept ISO instants or {@code yyyy-MM-dd} (UTC; a date-only {@code to} covers
 * that whole day).
 */
@RestController
@RequestMapping("/api/v1/risk-trajectory")
public class TrajectoryController {

  private static final int MAX_LIMIT = 500;
  private static final long MAX_RANGE_DAYS = 3653; // ~10 years

  private final TrajectoryService trajectory;

  public TrajectoryController(TrajectoryService trajectory) {
    this.trajectory = trajectory;
  }

  @GetMapping("/overview")
  public Overview overview() {
    RequestContext.Context context = RequestContext.require();
    return trajectory.overview(requireTenant(context), context.userId());
  }

  @GetMapping("/events")
  public Events events(
      @RequestParam(required = false) @Nullable String from,
      @RequestParam(required = false) @Nullable String to,
      @RequestParam(required = false) @Nullable String category,
      @RequestParam(required = false) @Nullable String entityType,
      @RequestParam(required = false) @Nullable UUID entityId,
      @RequestParam(defaultValue = "50") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (category != null && !TrajectoryService.CATEGORIES.contains(category)) {
      throw ApiException.validation("category is not a known trajectory category");
    }
    if (entityType != null && !TrajectoryService.ENTITY_TYPES.contains(entityType)) {
      throw ApiException.validation("entityType is not a known trajectory entity type");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw ApiException.validation("limit must be between 1 and " + MAX_LIMIT);
    }
    if (offset < 0) {
      throw ApiException.validation("offset must not be negative");
    }
    Instant fromInstant = parseFrom(from);
    Instant toExclusive = parseToExclusive(to);
    requireRange(fromInstant, toExclusive);
    return trajectory.events(
        tenantId,
        context.userId(),
        fromInstant,
        toExclusive,
        category,
        entityType,
        entityId,
        limit,
        offset);
  }

  @GetMapping("/series")
  public Series series(
      @RequestParam String metric,
      @RequestParam(required = false) @Nullable String from,
      @RequestParam(required = false) @Nullable String to) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (!TrajectoryService.METRICS.contains(metric)) {
      throw ApiException.validation("metric is not a known trajectory metric");
    }
    Instant fromInstant = parseFrom(from);
    Instant toExclusive = parseToExclusive(to);
    requireRange(fromInstant, toExclusive);
    // Series "to" is inclusive of the requested instant/day end.
    Instant toInclusive = toExclusive == null ? null : toExclusive.minusNanos(1);
    return trajectory.series(tenantId, context.userId(), metric, fromInstant, toInclusive);
  }

  @GetMapping("/entities/{entityType}/{entityId}")
  public EntityHistory entityHistory(@PathVariable String entityType, @PathVariable UUID entityId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (!TrajectoryService.ENTITY_TYPES.contains(entityType)) {
      throw ApiException.validation("entityType is not a known trajectory entity type");
    }
    return trajectory.entityHistory(tenantId, context.userId(), entityType, entityId);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for trajectory endpoints");
    }
    return context.tenantId();
  }

  private static @Nullable Instant parseFrom(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException ignored) {
      // fall through to date-only
    }
    try {
      return LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (DateTimeParseException e) {
      throw ApiException.validation("from must be an ISO instant or yyyy-MM-dd date");
    }
  }

  private static @Nullable Instant parseToExclusive(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value).plusNanos(1);
    } catch (DateTimeParseException ignored) {
      // fall through to date-only
    }
    try {
      return LocalDate.parse(value).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (DateTimeParseException e) {
      throw ApiException.validation("to must be an ISO instant or yyyy-MM-dd date");
    }
  }

  private static void requireRange(@Nullable Instant from, @Nullable Instant toExclusive) {
    if (from != null && toExclusive != null) {
      if (!toExclusive.isAfter(from)) {
        throw ApiException.validation("to must be after from");
      }
      long days = java.time.Duration.between(from, toExclusive).toDays();
      if (days > MAX_RANGE_DAYS) {
        throw ApiException.validation("date range must not exceed 10 years");
      }
    }
  }
}
