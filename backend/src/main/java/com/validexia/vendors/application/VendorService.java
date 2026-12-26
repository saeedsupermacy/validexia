package com.validexia.vendors.application;

import com.validexia.audit.AuditService;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.vendors.infrastructure.VendorsRepository;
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
 * Application layer for the vendors slice: the API layer talks to this service, never to the
 * repository directly (architecture rule: controllers do not use data access). Today it is a thin
 * delegation over {@link VendorsRepository}; it is where vendor-domain rules that span calls (for
 * example, dependent-system replacement semantics) live as the slice grows.
 */
@Service
public class VendorService {

  private final VendorsRepository vendors;
  private final AuditService audit;
  private final TransactionTemplate transactions;

  public VendorService(
      VendorsRepository vendors,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.vendors = vendors;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public UUID createVendor(
      UUID tenantId,
      UUID userId,
      String name,
      @Nullable String legalName,
      @Nullable String lei,
      @Nullable String jurisdiction,
      String code,
      @Nullable String category,
      @Nullable String domain,
      @Nullable String website,
      @Nullable String description,
      @Nullable String criticality,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate contractStart,
      @Nullable LocalDate contractEnd,
      boolean tieringComplete) {
    return vendors.createVendor(
        tenantId,
        userId,
        name,
        legalName,
        lei,
        jurisdiction,
        code,
        category,
        domain,
        website,
        description,
        criticality,
        ownerUserId,
        contractStart,
        contractEnd,
        tieringComplete);
  }

  public boolean updateVendor(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      String name,
      @Nullable String legalName,
      @Nullable String lei,
      @Nullable String jurisdiction,
      @Nullable String category,
      @Nullable String domain,
      @Nullable String website,
      @Nullable String description,
      @Nullable String criticality,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate contractStart,
      @Nullable LocalDate contractEnd,
      boolean tieringComplete) {
    return vendors.updateVendor(
        tenantId,
        userId,
        vendorId,
        name,
        legalName,
        lei,
        jurisdiction,
        category,
        domain,
        website,
        description,
        criticality,
        ownerUserId,
        contractStart,
        contractEnd,
        tieringComplete);
  }

  public boolean terminateVendor(UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.terminateVendor(tenantId, userId, vendorId);
  }

  public Optional<VendorData> getVendor(UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.getVendor(tenantId, userId, vendorId);
  }

  public List<VendorData> listVendors(UUID tenantId, UUID userId) {
    return vendors.listVendors(tenantId, userId);
  }

  public boolean replaceDependentSystems(
      UUID tenantId, UUID userId, UUID vendorId, List<VendorData.DependentSystemInput> systems) {
    return vendors.replaceDependentSystems(tenantId, userId, vendorId, systems);
  }

  public List<VendorData.DependentSystem> listDependentSystems(
      UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.listDependentSystems(tenantId, userId, vendorId);
  }

  /**
   * Records one inherent-risk input assessment (M3.28, typed value M3.29) and its audit event in
   * one transaction. Returns the assessment id, or null when the vendor is not in the tenant. The
   * assessor is the verified principal (userId); no client-supplied actor is ever accepted. The
   * audit detail carries the typed value verbatim — no score or interpretation.
   */
  public @Nullable UUID recordRiskInput(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      String dimension,
      String assessmentState,
      @Nullable String dimensionValue,
      String rationale,
      @Nullable String sourceDescription) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          UUID id =
              vendors.recordRiskInput(
                  tenantId,
                  userId,
                  vendorId,
                  dimension,
                  assessmentState,
                  dimensionValue,
                  rationale,
                  sourceDescription);
          if (id != null) {
            audit.appendForTenant(
                tenantId,
                userId,
                "VENDOR_RISK_INPUT_RECORDED",
                "vendor",
                vendorId.toString(),
                "{\"dimension\":\""
                    + dimension
                    + "\",\"assessmentState\":\""
                    + assessmentState
                    + "\",\"dimensionValue\":"
                    + (dimensionValue == null ? "null" : "\"" + dimensionValue + "\"")
                    + ",\"assessmentId\":\""
                    + id
                    + "\"}");
          }
          return id;
        });
  }

  /** Full append-only risk input history for a vendor, newest first. */
  public List<VendorData.RiskInputAssessment> listRiskInputs(
      UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.listRiskInputs(tenantId, userId, vendorId);
  }

  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  public List<VendorData.DependentSystemRecord> listAllDependentSystems(
      UUID tenantId, UUID userId) {
    return vendors.listAllDependentSystems(tenantId, userId);
  }
}
