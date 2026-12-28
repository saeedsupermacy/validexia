package com.validexia.riskacceptance.application;

import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.riskacceptance.application.RiskAcceptanceData.Acceptance;
import com.validexia.riskacceptance.infrastructure.RiskAcceptanceRepository;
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
 * Risk acceptance lifecycle (V40, M3.44): any active member requests a time-bounded acceptance
 * (rationale + compensating controls + expiry at most 12 months out) for a remediation plan or risk
 * event; an independent owner/admin approves or rejects; renewal supersedes; a manager may revoke
 * with a reason. All authority, self-decision, one-active, and transition rules are enforced again
 * in the database. Every mutation and its audit event commit in one transaction. Acceptance never
 * closes or changes the target and alters no score.
 */
@Service
public class RiskAcceptanceService {

  private static final Set<String> TARGET_TYPES = Set.of("REMEDIATION_PLAN", "RISK_EVENT");
  private static final Set<String> EFFECTIVE_STATUSES =
      Set.of("PENDING", "ACTIVE", "EXPIRED", "REJECTED", "REVOKED", "SUPERSEDED");

  private final RiskAcceptanceRepository acceptances;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json;

  public RiskAcceptanceService(
      RiskAcceptanceRepository acceptances,
      AuditService audit,
      PlatformTransactionManager transactionManager,
      ObjectMapper json) {
    this.acceptances = acceptances;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.json = json;
  }

  public List<Acceptance> list(
      UUID tenantId,
      UUID userId,
      @Nullable String targetType,
      @Nullable UUID targetId,
      @Nullable String effectiveStatus) {
    if (targetType != null && !TARGET_TYPES.contains(targetType)) {
      throw ApiException.validation("targetType must be REMEDIATION_PLAN or RISK_EVENT");
    }
    if (effectiveStatus != null && !EFFECTIVE_STATUSES.contains(effectiveStatus)) {
      throw ApiException.validation("status must be one of " + EFFECTIVE_STATUSES);
    }
    return call(() -> acceptances.list(tenantId, userId, targetType, targetId, effectiveStatus));
  }

  public Acceptance createRequest(
      UUID tenantId,
      UUID userId,
      @Nullable String targetType,
      @Nullable UUID targetId,
      @Nullable String rationale,
      @Nullable String compensatingControls,
      @Nullable LocalDate expiresOn,
      @Nullable UUID supersedesId) {
    if (targetType == null || !TARGET_TYPES.contains(targetType)) {
      throw ApiException.validation("targetType must be REMEDIATION_PLAN or RISK_EVENT");
    }
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    String cleanRationale = requireText(rationale, "rationale");
    String cleanControls = requireText(compensatingControls, "compensatingControls");
    if (expiresOn == null) {
      throw ApiException.validation("expiresOn is required");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              acceptances.createRequest(
                  tenantId,
                  userId,
                  targetType,
                  targetId,
                  cleanRationale,
                  cleanControls,
                  expiresOn,
                  supersedesId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("targetType", targetType);
          details.put("targetId", targetId.toString());
          details.put("expiresOn", expiresOn.toString());
          details.put("supersedesId", supersedesId == null ? null : supersedesId.toString());
          audit.appendForTenant(
              tenantId,
              userId,
              "RISK_ACCEPTANCE_REQUESTED",
              "risk_acceptance",
              id.toString(),
              writeJson(details));
          return require(tenantId, userId, id);
        });
  }

  public Acceptance decide(
      UUID tenantId, UUID userId, UUID acceptanceId, boolean approve, @Nullable String reason) {
    String cleanReason = requireText(reason, "reason");
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID superseded =
              acceptances.decide(tenantId, userId, acceptanceId, approve, cleanReason);
          Acceptance after = require(tenantId, userId, acceptanceId);
          Map<String, Object> details = baseDetails(after);
          details.put("reason", cleanReason);
          details.put("supersededId", superseded == null ? null : superseded.toString());
          audit.appendForTenant(
              tenantId,
              userId,
              approve ? "RISK_ACCEPTANCE_APPROVED" : "RISK_ACCEPTANCE_REJECTED",
              "risk_acceptance",
              acceptanceId.toString(),
              writeJson(details));
          if (superseded != null) {
            Map<String, Object> supersededDetails = baseDetails(after);
            supersededDetails.put("supersededById", acceptanceId.toString());
            audit.appendForTenant(
                tenantId,
                userId,
                "RISK_ACCEPTANCE_SUPERSEDED",
                "risk_acceptance",
                superseded.toString(),
                writeJson(supersededDetails));
          }
          return after;
        });
  }

  public Acceptance revoke(UUID tenantId, UUID userId, UUID acceptanceId, @Nullable String reason) {
    String cleanReason = requireText(reason, "reason");
    return inTransaction(
        tenantId,
        userId,
        () -> {
          acceptances.revoke(tenantId, userId, acceptanceId, cleanReason);
          Acceptance after = require(tenantId, userId, acceptanceId);
          Map<String, Object> details = baseDetails(after);
          details.put("reason", cleanReason);
          audit.appendForTenant(
              tenantId,
              userId,
              "RISK_ACCEPTANCE_REVOKED",
              "risk_acceptance",
              acceptanceId.toString(),
              writeJson(details));
          return after;
        });
  }

  private Map<String, Object> baseDetails(Acceptance acceptance) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("targetType", acceptance.targetType());
    details.put("targetId", acceptance.targetId().toString());
    details.put("expiresOn", acceptance.expiresOn().toString());
    details.put("effectiveStatus", acceptance.effectiveStatus());
    return details;
  }

  private Acceptance require(UUID tenantId, UUID userId, UUID acceptanceId) {
    return call(() -> acceptances.get(tenantId, userId, acceptanceId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "RISK_ACCEPTANCE_NOT_FOUND",
                    "risk acceptance not found"));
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
        throw new IllegalStateException("risk acceptance transaction returned no result");
      }
      return result;
    } finally {
      TenantContext.clear();
    }
  }

  /** Maps V40 failures: foreign/missing 404, authority 403, lifecycle conflicts 409. */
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
        return ApiException.forbidden("RISK_ACCEPTANCE_FORBIDDEN", message);
      }
      if ("23505".equals(state)) {
        return new ApiException(HttpStatus.CONFLICT, "RISK_ACCEPTANCE_CONFLICT", message);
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
