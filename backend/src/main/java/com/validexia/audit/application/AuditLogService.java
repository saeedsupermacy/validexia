package com.validexia.audit.application;

import com.validexia.audit.AuditService;
import com.validexia.audit.application.AuditLogData.EventDetail;
import com.validexia.audit.application.AuditLogData.EventPage;
import com.validexia.audit.application.AuditLogData.Filters;
import com.validexia.audit.application.AuditLogData.Verification;
import com.validexia.audit.infrastructure.AuditLogRepository;
import com.validexia.platform.errors.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Application layer for the Audit Log workspace (M3.16): read-only integration over the persisted
 * hash-chained audit events. Listing and detail read through the application role's existing
 * tenant-scoped {@code SELECT}; verification reuses {@link AuditService#verifyChain(String)}, whose
 * database function fails closed unless the transaction tenant context matches the chain being
 * verified (V23), so one tenant can never probe another tenant's chain. Nothing here writes,
 * repairs, or rehashes audit history, and no event is synthesized or reconstructed.
 */
@Service
public class AuditLogService {

  static final int DEFAULT_LIMIT = 25;
  static final int MAX_LIMIT = 100;
  static final int MAX_OFFSET = 1_000_000;

  /** Persisted action / entity / actor vocabularies are uppercase snake-case tokens. */
  private static final Pattern TOKEN = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

  /** Free-form identifiers (actor / entity ids) are bounded and control-character free. */
  private static final int MAX_ID_LENGTH = 128;

  /**
   * Detail payloads are written by Validexia itself, but credential-shaped keys are still redacted
   * before display so a future details writer cannot leak secrets through the inspector.
   */
  private static final Set<String> SENSITIVE_KEYS =
      Set.of(
          "password",
          "passwd",
          "secret",
          "token",
          "accesstoken",
          "refreshtoken",
          "apikey",
          "authorization",
          "credential",
          "credentials",
          "privatekey",
          "otp",
          "pin");

  private final AuditLogRepository events;
  private final AuditService audit;
  private final Clock clock;

  @Autowired
  public AuditLogService(AuditLogRepository events, AuditService audit) {
    this(events, audit, Clock.systemUTC());
  }

  AuditLogService(AuditLogRepository events, AuditService audit, Clock clock) {
    this.events = events;
    this.audit = audit;
    this.clock = clock;
  }

  public EventPage list(
      UUID tenantId,
      UUID userId,
      Filters filters,
      @Nullable Integer limit,
      @Nullable Integer offset) {
    Filters validated = validate(filters);
    int boundedLimit = validateLimit(limit);
    int boundedOffset = validateOffset(offset);
    long total = events.count(tenantId, userId, validated);
    return new EventPage(
        AuditLogData.NOTICE,
        events.list(tenantId, userId, validated, boundedLimit, boundedOffset),
        total,
        boundedLimit,
        boundedOffset);
  }

  public EventDetail detail(UUID tenantId, UUID userId, UUID eventId) {
    EventDetail detail =
        events
            .detail(tenantId, userId, eventId)
            .orElseThrow(
                () ->
                    new ApiException(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Audit event not found: " + eventId));
    return new EventDetail(
        detail.id(),
        detail.seq(),
        detail.createdAt(),
        detail.actorType(),
        detail.actorId(),
        detail.action(),
        detail.entityType(),
        detail.entityId(),
        redact(detail.details()),
        detail.prevHash(),
        detail.eventHash());
  }

  /**
   * Verify the caller's own tenant chain. The tenant comes from the authenticated context only;
   * there is no parameter by which another tenant's chain could be named. A failure is reported as
   * {@code FAILED} with the first broken sequence, an empty chain as {@code INCOMPLETE} (nothing
   * recorded, nothing verified), and an unexpected error as {@code UNAVAILABLE} — never
   * reinterpreted as success.
   */
  public Verification verify(UUID tenantId, UUID userId) {
    Instant now = clock.instant();
    AuditLogRepository.ChainShape shape;
    AuditService.ChainVerification result;
    try {
      shape = events.chainShape(tenantId, userId);
      result = audit.verifyChain(tenantId.toString());
    } catch (RuntimeException e) {
      return new Verification(
          "UNAVAILABLE",
          now,
          0,
          null,
          null,
          null,
          null,
          "Chain verification could not be completed. No integrity conclusion is available.");
    }
    if (shape.totalEvents() == 0) {
      return new Verification(
          "INCOMPLETE",
          now,
          0,
          0L,
          null,
          null,
          null,
          "No audit events are recorded for this tenant, so there is no chain to verify.");
    }
    if (!result.ok()) {
      return new Verification(
          "FAILED",
          now,
          shape.totalEvents(),
          null,
          shape.firstSeq(),
          shape.lastSeq(),
          result.firstBadSeq(),
          "Chain verification failed at sequence "
              + result.firstBadSeq()
              + ": the stored event does not match its recorded hash or predecessor.");
    }
    return new Verification(
        "VERIFIED",
        now,
        shape.totalEvents(),
        shape.totalEvents(),
        shape.firstSeq(),
        shape.lastSeq(),
        null,
        "Every recorded event in this tenant's chain was recomputed and matches its stored hash"
            + " and predecessor. This proves recorded events were not altered; it does not prove"
            + " every change was captured.");
  }

  // -- validation -------------------------------------------------------------

  /** Invalid filters are rejected, never silently ignored or widened. */
  static Filters validate(Filters filters) {
    if (filters.from() != null && filters.to() != null && !filters.from().isBefore(filters.to())) {
      throw ApiException.validation("from must be before to (half-open UTC range)");
    }
    return new Filters(
        filters.from(),
        filters.to(),
        validateId("actorId", filters.actorId()),
        validateToken("actorType", filters.actorType()),
        validateToken("action", filters.action()),
        validateToken("entityType", filters.entityType()),
        validateId("entityId", filters.entityId()));
  }

  private static @Nullable String validateToken(String name, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String trimmed = value.trim();
    if (!TOKEN.matcher(trimmed).matches()) {
      throw ApiException.validation(name + " must be an uppercase token such as REPORT_EXPORTED");
    }
    return trimmed;
  }

  private static @Nullable String validateId(String name, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String trimmed = value.trim();
    if (trimmed.length() > MAX_ID_LENGTH || trimmed.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
      throw ApiException.validation(name + " must be at most " + MAX_ID_LENGTH + " characters");
    }
    return trimmed;
  }

  static int validateLimit(@Nullable Integer limit) {
    if (limit == null) {
      return DEFAULT_LIMIT;
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw ApiException.validation("limit must be between 1 and " + MAX_LIMIT);
    }
    return limit;
  }

  static int validateOffset(@Nullable Integer offset) {
    if (offset == null) {
      return 0;
    }
    if (offset < 0 || offset > MAX_OFFSET) {
      throw ApiException.validation("offset must be between 0 and " + MAX_OFFSET);
    }
    return offset;
  }

  // -- detail redaction ---------------------------------------------------------

  @SuppressWarnings("unchecked")
  static Map<String, Object> redact(Map<String, Object> details) {
    Map<String, Object> safe = new LinkedHashMap<>();
    details.forEach(
        (key, value) -> {
          String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
          if (SENSITIVE_KEYS.contains(normalized)) {
            safe.put(key, "[redacted]");
          } else if (value instanceof Map<?, ?> nested) {
            safe.put(key, redact((Map<String, Object>) nested));
          } else if (value instanceof List<?> list) {
            safe.put(
                key,
                list.stream()
                    .map(
                        item ->
                            item instanceof Map<?, ?> nested
                                ? redact((Map<String, Object>) nested)
                                : item)
                    .toList());
          } else {
            safe.put(key, value);
          }
        });
    return safe;
  }
}
