package com.validexia.arrangements.application;

import com.validexia.arrangements.infrastructure.ArrangementsRepository;
import com.validexia.audit.AuditService;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Application layer for the arrangements register: the API layer talks to this service, never to
 * the repository directly (architecture rule: controllers do not use data access). Successful
 * creates and updates are written to the tenant's hash-chained audit log, following the assessments
 * module's pattern, so the register's history is auditable — who recorded or changed an
 * arrangement, and the materiality determination it carries.
 */
@Service
public class ArrangementService {

  private final ArrangementsRepository arrangements;
  private final AuditService audit;

  public ArrangementService(ArrangementsRepository arrangements, AuditService audit) {
    this.arrangements = arrangements;
    this.audit = audit;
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
  }

  public Optional<ArrangementData> getArrangement(UUID tenantId, UUID userId, UUID arrangementId) {
    return arrangements.getArrangement(tenantId, userId, arrangementId);
  }

  public List<ArrangementData> listArrangements(UUID tenantId, UUID userId) {
    return arrangements.listArrangements(tenantId, userId);
  }
}
