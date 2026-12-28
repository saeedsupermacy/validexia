package com.validexia.evidenceprovenance.infrastructure;

import com.validexia.evidenceprovenance.application.EvidenceProvenanceData.Provenance;
import com.validexia.platform.tenancy.TenantContext;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The evidence-provenance module's only door to its table: SECURITY DEFINER functions from V41, no
 * direct table grants for the app role. Calls join the service transaction so a mutation and its
 * audit append commit together.
 */
@Repository
public class EvidenceProvenanceRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public EvidenceProvenanceRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<Provenance> list(
      UUID tenantId, UUID userId, @Nullable UUID documentId, @Nullable String validityStatus) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_evidence_provenance(?, ?, ?, ?)",
                EvidenceProvenanceRepository::map,
                tenantId,
                userId,
                documentId,
                validityStatus));
  }

  public Optional<Provenance> get(UUID tenantId, UUID userId, UUID provenanceId) {
    return list(tenantId, userId, null, null).stream()
        .filter(p -> p.id().equals(provenanceId))
        .findFirst();
  }

  public UUID record(
      UUID tenantId,
      UUID userId,
      UUID documentId,
      String issuerType,
      @Nullable String issuerName,
      @Nullable LocalDate issuedOn,
      @Nullable LocalDate validFrom,
      @Nullable LocalDate validUntil,
      String scopeLimitations,
      @Nullable String sourceReference) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.record_evidence_provenance(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                documentId,
                issuerType,
                issuerName,
                issuedOn == null ? null : Date.valueOf(issuedOn),
                validFrom == null ? null : Date.valueOf(validFrom),
                validUntil == null ? null : Date.valueOf(validUntil),
                scopeLimitations,
                sourceReference,
                userId));
  }

  public void review(UUID tenantId, UUID userId, UUID provenanceId, String note) {
    inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.review_evidence_provenance(?, ?, ?, ?)",
                Boolean.class,
                tenantId,
                provenanceId,
                note,
                userId));
  }

  private static Provenance map(ResultSet rs, int row) throws SQLException {
    return new Provenance(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("document_id", UUID.class),
        rs.getString("document_file_name"),
        rs.getString("issuer_type"),
        rs.getString("issuer_name"),
        rs.getObject("issued_on", LocalDate.class),
        rs.getObject("valid_from", LocalDate.class),
        rs.getObject("valid_until", LocalDate.class),
        rs.getString("validity_status"),
        rs.getString("scope_limitations"),
        rs.getString("source_reference"),
        rs.getString("record_status"),
        rs.getString("review_status"),
        rs.getObject("recorded_by_user_id", UUID.class),
        rs.getObject("recorded_at", OffsetDateTime.class).toInstant(),
        rs.getObject("reviewed_by_user_id", UUID.class),
        toInstant(rs.getObject("reviewed_at", OffsetDateTime.class)),
        rs.getString("review_note"),
        rs.getObject("supersedes_id", UUID.class));
  }

  private static @Nullable Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  private <T> T inTenant(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }
}
