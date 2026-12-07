package com.validexia.arrangements.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A third-party arrangement as the register stores it (migration V18): one arrangement a firm has
 * with one vendor for one service or business function, together with the firm's own materiality
 * determination for it. Materiality is the firm's case-by-case assessment in the FCA PS26/2 /
 * FG26/4 sense — recorded here, never computed by the platform — and is deliberately distinct from
 * the vendor's criticality tier, which describes the vendor relationship rather than this
 * arrangement.
 */
public record ArrangementData(
    UUID id,
    UUID vendorId,
    String serviceName,
    @Nullable String businessFunction,
    @Nullable String description,
    String materiality,
    @Nullable String materialityBasis,
    @Nullable UUID ownerUserId,
    String status,
    @Nullable LocalDate startDate,
    @Nullable LocalDate endDate,
    Instant createdAt,
    Instant updatedAt) {}
