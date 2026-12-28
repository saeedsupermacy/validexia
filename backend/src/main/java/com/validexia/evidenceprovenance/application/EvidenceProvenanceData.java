package com.validexia.evidenceprovenance.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Evidence issuer/validity provenance views (V41, M3.45). One append-only record per document;
 * evidence citations drawn from a document inherit its provenance. {@code validityStatus} is
 * derived from the recorded dates only. {@code reviewStatus} REVIEWED means an independent manager
 * checked the recorded metadata — never that the issuer or document is authentic, sufficient, or
 * that any linked claim is confirmed. There is no confidence score.
 */
public final class EvidenceProvenanceData {

  private EvidenceProvenanceData() {}

  public record Provenance(
      UUID id,
      UUID tenantId,
      UUID documentId,
      String documentFileName,
      String issuerType,
      @Nullable String issuerName,
      @Nullable LocalDate issuedOn,
      @Nullable LocalDate validFrom,
      @Nullable LocalDate validUntil,
      String validityStatus,
      String scopeLimitations,
      @Nullable String sourceReference,
      String recordStatus,
      String reviewStatus,
      UUID recordedByUserId,
      Instant recordedAt,
      @Nullable UUID reviewedByUserId,
      @Nullable Instant reviewedAt,
      @Nullable String reviewNote,
      @Nullable UUID supersedesId) {}
}
