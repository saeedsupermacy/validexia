package com.validexia.tenantdeletion.application;

import com.validexia.audit.AuditService;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.identity.infrastructure.DirectoryRepository.DeletionView;
import com.validexia.identity.infrastructure.DirectoryRepository.DueDeletionView;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.platform.tenancy.TenantContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tenant deletion lifecycle (V45, M3.56): owner-only request with exact-name confirmation and a
 * 30-day grace period (tenant suspended; filter blocks all surfaces except owner export/cancel),
 * owner cancellation during grace, and a scheduled purge that deletes storage objects through the
 * adapter before hard-deleting tenant rows, leaving a minimal non-personal tombstone. Directory
 * users / Clerk identities are never deleted here. Every lifecycle transition and its audit event
 * commit in one transaction.
 */
@Service
public class TenantDeletionService {

  private static final Logger log = LoggerFactory.getLogger(TenantDeletionService.class);

  /** Bounded tenants purged per job invocation. */
  static final int PURGE_BATCH = 10;

  public record Deletion(
      UUID requestId,
      UUID tenantId,
      String status,
      Instant requestedAt,
      Instant purgeAfter,
      @Nullable Instant cancelledAt) {}

  private final DirectoryRepository directory;
  private final DocumentStoragePort storage;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json;

  public TenantDeletionService(
      DirectoryRepository directory,
      DocumentStoragePort storage,
      AuditService audit,
      PlatformTransactionManager transactionManager,
      ObjectMapper json) {
    this.directory = directory;
    this.storage = storage;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
    this.json = json;
  }

  public Deletion request(
      RequestContext.Context context,
      UUID tenantId,
      @Nullable String confirmationName,
      @Nullable String reason) {
    return inTenant(
        tenantId,
        context,
        () -> {
          DeletionView view =
              translate(
                  () ->
                      directory.requestTenantDeletion(
                          context.subject(),
                          tenantId,
                          confirmationName == null ? "" : confirmationName,
                          reason == null ? "" : reason));
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("purgeAfter", view.purgeAfter().toString());
          details.put("graceDays", 30);
          audit.appendForTenant(
              tenantId,
              context.userId(),
              "TENANT_DELETION_REQUESTED",
              "TENANT",
              tenantId.toString(),
              writeJson(details));
          return toDeletion(view);
        });
  }

  public Optional<Deletion> status(RequestContext.Context context, UUID tenantId) {
    return inTenant(
        tenantId,
        context,
        () ->
            translate(() -> directory.getTenantDeletion(context.subject(), tenantId))
                .map(TenantDeletionService::toDeletion));
  }

  public Deletion cancel(RequestContext.Context context, UUID tenantId) {
    return inTenant(
        tenantId,
        context,
        () -> {
          DeletionView view =
              translate(() -> directory.cancelTenantDeletion(context.subject(), tenantId));
          audit.appendForTenant(
              tenantId,
              context.userId(),
              "TENANT_DELETION_CANCELLED",
              "TENANT",
              tenantId.toString(),
              "{}");
          return toDeletion(view);
        });
  }

  /**
   * Purges every due tenant (bounded batch). Storage objects are deleted first through the adapter;
   * any failure leaves that tenant fully intact for the next cycle (deletion is idempotent on both
   * adapters). Database purge is one transaction per tenant and idempotent on replay. Returns the
   * number of tenants purged.
   */
  public int purgeDueTenants() {
    int purged = 0;
    for (DueDeletionView due : directory.listDueTenantDeletions(PURGE_BATCH)) {
      if (!deleteStorageObjects(due)) {
        log.warn("Tenant {} purge deferred: storage object deletion incomplete", due.tenantId());
        continue;
      }
      TenantContext.set(due.tenantId().toString(), "system");
      try {
        String counts = transactions.execute(tx -> directory.purgeTenantData(due.tenantId()));
        purged++;
        log.info("Tenant {} purged after deletion grace: {}", due.tenantId(), counts);
      } catch (RuntimeException e) {
        log.warn("Tenant {} purge failed, will retry: {}", due.tenantId(), e.getMessage());
      } finally {
        TenantContext.clear();
      }
    }
    return purged;
  }

  private boolean deleteStorageObjects(DueDeletionView due) {
    JsonNode documents;
    try {
      documents = json.readTree(due.documentsJson());
    } catch (JacksonException e) {
      return false;
    }
    for (JsonNode document : documents) {
      UUID documentId = UUID.fromString(document.get("documentId").asText());
      String storageKey = document.get("storageKey").asText();
      if (!storage.delete(due.tenantId(), documentId, storageKey)) {
        return false;
      }
    }
    return true;
  }

  private <T> T inTenant(
      UUID tenantId, RequestContext.Context context, java.util.function.Supplier<T> work) {
    TenantContext.set(tenantId.toString(), context.userId().toString());
    try {
      T result = transactions.execute(tx -> work.get());
      if (result == null) {
        throw new IllegalStateException("tenant deletion transaction returned no result");
      }
      return result;
    } finally {
      TenantContext.clear();
    }
  }

  private String writeJson(Map<String, Object> details) {
    try {
      return json.writeValueAsString(details);
    } catch (JacksonException e) {
      throw new IllegalStateException("audit details are not serializable", e);
    }
  }

  private static Deletion toDeletion(DeletionView view) {
    return new Deletion(
        view.requestId(),
        view.tenantId(),
        view.status(),
        view.requestedAt(),
        view.purgeAfter(),
        view.cancelledAt());
  }

  private interface DbCall<T> {
    T run();
  }

  /** Foreign/member/admin cases are an indistinguishable 404; lifecycle refusals conflict. */
  private static <T> T translate(DbCall<T> call) {
    try {
      return call.run();
    } catch (DataAccessException failure) {
      PSQLException pg = findPostgresError(failure);
      if (pg != null) {
        ServerErrorMessage serverError = pg.getServerErrorMessage();
        String state = serverError == null ? "" : String.valueOf(serverError.getSQLState());
        String message =
            serverError == null || serverError.getMessage() == null ? "" : serverError.getMessage();
        if ("P0002".equals(state)) {
          throw new ApiException(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "tenant not found");
        }
        if ("23505".equals(state)) {
          throw new ApiException(HttpStatus.CONFLICT, "DELETION_CONFLICT", message);
        }
        if ("22023".equals(state)) {
          throw ApiException.validation(message);
        }
      }
      throw failure;
    }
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
}
