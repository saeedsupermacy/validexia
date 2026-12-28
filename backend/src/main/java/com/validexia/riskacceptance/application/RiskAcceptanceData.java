package com.validexia.riskacceptance.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Risk acceptance lifecycle views (V40, M3.44). {@code status} is the stored state; {@code
 * effectiveStatus} derives ACTIVE/EXPIRED from an APPROVED record and its expiry date, and {@code
 * requiresDecision} is true exactly when an approved acceptance has expired and a fresh decision is
 * owed. Acceptance never changes the target plan/event/finding and alters no score.
 */
public final class RiskAcceptanceData {

  private RiskAcceptanceData() {}

  public record Acceptance(
      UUID id,
      UUID tenantId,
      String targetType,
      UUID targetId,
      String targetTitle,
      String targetStatus,
      String rationale,
      String compensatingControls,
      LocalDate expiresOn,
      String status,
      String effectiveStatus,
      boolean requiresDecision,
      UUID requestedByUserId,
      Instant requestedAt,
      @Nullable UUID decidedByUserId,
      @Nullable Instant decidedAt,
      @Nullable String decisionReason,
      @Nullable UUID revokedByUserId,
      @Nullable Instant revokedAt,
      @Nullable String revokeReason,
      @Nullable UUID supersedesId) {}
}
