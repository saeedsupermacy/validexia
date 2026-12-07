package com.validexia.arrangements.application;

import com.validexia.arrangements.infrastructure.ArrangementsRepository;
import com.validexia.audit.AuditService;
import com.validexia.platform.tenancy.TenantContext;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application layer for the arrangements register: the API layer talks to this service, never to
 * the repository directly (architecture rule: controllers do not use data access). Successful
 * creates and updates are written to the tenant's hash-chained audit log, following the assessments
 * module's pattern, so the register's history is auditable — who recorded or changed an
 * arrangement, and the materiality determination it carries.
 *
 * <p><b>Atomicity.</b> Each mutation and its audit append run inside ONE transaction opened here,
 * through the tenant-aware transaction manager. The repository call and the {@link
 * AuditService#appendForTenant} append both use REQUIRED propagation, so they JOIN this transaction
 * (the pattern the audit service's own contract describes, M1 freeze §9): if the append fails, the
 * arrangement write rolls back with it — the register never holds a mutation its audit chain does
 * not record. The tenant context is set BEFORE the transaction begins, so {@code
 * set_config('app.tenant_id', ...)} is the transaction's first statement, as the repository and
 * audit paths both require.
 */
@Service
public class ArrangementService {

  private final ArrangementsRepository arrangements;
  private final AuditService audit;
  private final TransactionTemplate transactions;

  public ArrangementService(
      ArrangementsRepository arrangements,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.arrangements = arrangements;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public UUID createArrangement(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      @Nullable String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              arrangements.createArrangement(
                  tenantId,
                  userId,
                  vendorId,
                  serviceName,
                  businessFunction,
                  description,
                  materiality,
                  materialityBasis,
                  ownerUserId,
                  status,
                  startDate,
                  endDate);
          audit.appendForTenant(
              tenantId,
              userId,
              "ARRANGEMENT_CREATED",
              "arrangement",
              id.toString(),
              "{\"vendorId\":\"" + vendorId + "\",\"materiality\":\"" + materiality + "\"}");
          return id;
        });
  }

  public boolean updateArrangement(
      UUID tenantId,
      UUID userId,
      UUID arrangementId,
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean updated =
              arrangements.updateArrangement(
                  tenantId,
                  userId,
                  arrangementId,
                  vendorId,
                  serviceName,
                  businessFunction,
                  description,
                  materiality,
                  materialityBasis,
                  ownerUserId,
                  status,
                  startDate,
                  endDate);
          if (updated) {
            audit.appendForTenant(
                tenantId,
                userId,
                "ARRANGEMENT_UPDATED",
                "arrangement",
                arrangementId.toString(),
                "{\"vendorId\":\"" + vendorId + "\",\"materiality\":\"" + materiality + "\"}");
          }
          return updated;
        });
  }

  public Optional<ArrangementData> getArrangement(UUID tenantId, UUID userId, UUID arrangementId) {
    return arrangements.getArrangement(tenantId, userId, arrangementId);
  }

  public List<ArrangementData> listArrangements(UUID tenantId, UUID userId) {
    return arrangements.listArrangements(tenantId, userId);
  }

  /**
   * Opens the shared transaction for one mutation + audit append. The tenant context is published
   * before the transaction begins (so the tenant-aware manager's {@code set_config} carries this
   * tenant and user) and cleared afterwards; the repository and audit templates join by REQUIRED
   * propagation rather than opening transactions of their own.
   */
  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }
}
