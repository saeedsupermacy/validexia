package com.validexia.evidenceprovenance.application;

import com.validexia.audit.AuditService;
import com.validexia.evidenceprovenance.application.EvidenceProvenanceData.Provenance;
import com.validexia.evidenceprovenance.infrastructure.EvidenceProvenanceRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.tenancy.TenantContext;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Evidence issuer/validity provenance (V41, M3.45): any active member records issuer (or explicit
 * UNKNOWN), dates, scope/limitations, and source reference for a document; recording supersedes the
 * prior current record; an independent owner/admin may review the metadata. Review never claims
 * authenticity, genuineness, sufficiency, or confirmation of any linked claim, and no confidence
 * score exists. All rules are enforced again in the database; every mutation and its audit event
 * commit in one transaction. The document and its evidence citations are never changed.
 */
@Service
public class EvidenceProvenanceService {

  private static final Set<String> ISSUER_TYPES =
      Set.of("INTERNAL", "VENDOR", "THIRD_PARTY_AUDITOR", "REGULATOR", "OTHER", "UNKNOWN");
  private static final Set<String> VALIDITY_STATUSES =
      Set.of("CURRENT", "EXPIRED", "NOT_YET_VALID", "UNKNOWN_VALIDITY");

  private final EvidenceProvenanceRepository provenance;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json;

  public EvidenceProvenanceService(
      EvidenceProvenanceRepository provenance,
      AuditService audit,
      PlatformTransactionManager transactionManager,
      ObjectMapper json) {
    this.provenance = provenance;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.json = json;
  }

  public List<Provenance> list(
      UUID tenantId, UUID userId, @Nullable UUID documentId, @Nullable String validityStatus) {
    if (validityStatus != null && !VALIDITY_STATUSES.contains(validityStatus)) {
      throw ApiException.validation("validityStatus must be one of " + VALIDITY_STATUSES);
    }
    return call(() -> provenance.list(tenantId, userId, documentId, validityStatus));
  }

  public Provenance record(
      UUID tenantId,
      UUID userId,
      UUID documentId,
      @Nullable String issuerType,
      @Nullable String issuerName,
      @Nullable LocalDate issuedOn,
      @Nullable LocalDate validFrom,
      @Nullable LocalDate validUntil,
      @Nullable String scopeLimitations,
      @Nullable String sourceReference) {
    if (issuerType == null || !ISSUER_TYPES.contains(issuerType)) {
      throw ApiException.validation("issuerType must be one of " + ISSUER_TYPES);
    }
    String cleanName = blankToNull(issuerName);
    if ("UNKNOWN".equals(issuerType) && cleanName != null) {
      throw ApiException.validation("issuerName must be empty when issuerType is UNKNOWN");
    }
    if (!"UNKNOWN".equals(issuerType) && cleanName == null) {
      throw ApiException.validation("issuerName is required unless issuerType is UNKNOWN");
    }
    if (cleanName != null && cleanName.length() > 300) {
      throw ApiException.validation("issuerName must be at most 300 characters");
    }
    String cleanScope = requireText(scopeLimitations, "scopeLimitations");
    String cleanSource = blankToNull(sourceReference);
    if (cleanSource != null && cleanSource.length() > 500) {
      throw ApiException.validation("sourceReference must be at most 500 characters");
    }
    if (validFrom != null && validUntil != null && validFrom.isAfter(validUntil)) {
      throw ApiException.validation("validFrom must not be after validUntil");
    }
    if (issuedOn != null && validUntil != null && issuedOn.isAfter(validUntil)) {
      throw ApiException.validation("issuedOn must not be after validUntil");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              provenance.record(
                  tenantId,
                  userId,
                  documentId,
                  issuerType,
                  cleanName,
                  issuedOn,
                  validFrom,
                  validUntil,
                  cleanScope,
                  cleanSource);
          Provenance after = require(tenantId, userId, id);
          audit.appendForTenant(
              tenantId,
              userId,
              "EVIDENCE_PROVENANCE_RECORDED",
              "evidence_provenance",
              id.toString(),
              writeJson(baseDetails(after)));
          if (after.supersedesId() != null) {
            Map<String, Object> details = baseDetails(after);
            details.put("supersededById", id.toString());
            audit.appendForTenant(
                tenantId,
                userId,
                "EVIDENCE_PROVENANCE_SUPERSEDED",
                "evidence_provenance",
                after.supersedesId().toString(),
                writeJson(details));
          }
          return after;
        });
  }

  public Provenance review(UUID tenantId, UUID userId, UUID provenanceId, @Nullable String note) {
    String cleanNote = requireText(note, "note");
    return inTransaction(
        tenantId,
        userId,
        () -> {
          provenance.review(tenantId, userId, provenanceId, cleanNote);
          Provenance after = require(tenantId, userId, provenanceId);
          Map<String, Object> details = baseDetails(after);
          details.put("note", cleanNote);
          audit.appendForTenant(
              tenantId,
              userId,
              "EVIDENCE_PROVENANCE_REVIEWED",
              "evidence_provenance",
              provenanceId.toString(),
              writeJson(details));
          return after;
        });
  }

  private Map<String, Object> baseDetails(Provenance record) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("documentId", record.documentId().toString());
    details.put("issuerType", record.issuerType());
    details.put("validityStatus", record.validityStatus());
    details.put("validUntil", record.validUntil() == null ? null : record.validUntil().toString());
    details.put(
        "supersedesId", record.supersedesId() == null ? null : record.supersedesId().toString());
    return details;
  }

  private Provenance require(UUID tenantId, UUID userId, UUID provenanceId) {
    return call(() -> provenance.get(tenantId, userId, provenanceId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "EVIDENCE_PROVENANCE_NOT_FOUND",
                    "evidence provenance not found"));
  }

  private static String requireText(@Nullable String value, String field) {
    if (value == null || value.isBlank()) {
      throw ApiException.validation(field + " is required");
    }
    if (value.trim().length() > 2000) {
      throw ApiException.validation(field + " must be at most 2000 characters");
    }
    return value.trim();
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private <T> T call(Supplier<T> work) {
    try {
      return work.get();
    } catch (DataAccessException e) {
      throw translate(e);
    }
  }

  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      T result = transactions.execute(tx -> call(work));
      if (result == null) {
        throw new IllegalStateException("evidence provenance transaction returned no result");
      }
      return result;
    } finally {
      TenantContext.clear();
    }
  }

  /** Maps V41 failures: foreign/missing 404, authority 403, lifecycle conflicts 409. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      String state = serverError == null ? "" : String.valueOf(serverError.getSQLState());
      String message =
          serverError == null || serverError.getMessage() == null ? "" : serverError.getMessage();
      if ("P0002".equals(state)) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "not found in this tenant");
      }
      if ("42501".equals(state)) {
        return ApiException.forbidden("EVIDENCE_PROVENANCE_FORBIDDEN", message);
      }
      if ("23505".equals(state)) {
        return new ApiException(HttpStatus.CONFLICT, "EVIDENCE_PROVENANCE_CONFLICT", message);
      }
      if ("22023".equals(state)) {
        return ApiException.validation(message);
      }
    }
    return ApiException.validation("the request violates a data constraint");
  }

  private static @Nullable PSQLException findPostgresError(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof PSQLException pg) {
        return pg;
      }
      current = current.getCause();
    }
    return null;
  }

  private String writeJson(Map<String, Object> details) {
    try {
      return json.writeValueAsString(details);
    } catch (JacksonException e) {
      throw new IllegalStateException("audit details are not serializable", e);
    }
  }
}
