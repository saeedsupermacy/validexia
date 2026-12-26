package com.validexia.vendors.application;

import com.validexia.assessments.application.CitationVerifier;
import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.vendors.infrastructure.VendorsRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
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

  /**
   * Binds one existing evidence citation to one risk input assessment (M3.30). The citation is
   * resolved from stored records and re-verified with the existing deterministic {@link
   * CitationVerifier} against the stored page text — the caller supplies only the evidence record
   * id, never a quotation, page text, or verification result. Resolve, verify, link, and audit
   * append run in one transaction; an unverifiable citation is rejected and nothing is written. A
   * verified quotation proves only that it matches the stored page text — not that the document is
   * authentic, current, authoritative, or sufficient, and the link changes neither the assessment
   * nor input completeness.
   */
  public VendorData.RiskInputEvidenceLink linkRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, UUID evidenceRecordId) {
    UUID linkId;
    try {
      linkId =
          inTransaction(
              tenantId,
              userId,
              () -> {
                VendorData.ResolvedRiskInputEvidence resolved =
                    vendors
                        .resolveRiskInputEvidence(
                            tenantId, userId, vendorId, assessmentId, evidenceRecordId)
                        .orElseThrow(
                            () ->
                                new ApiException(
                                    HttpStatus.NOT_FOUND,
                                    "risk_input_evidence_not_found",
                                    "No risk input assessment "
                                        + assessmentId
                                        + " with evidence "
                                        + evidenceRecordId
                                        + " for vendor "
                                        + vendorId));
                verifyCitation(resolved, vendorId);
                UUID id =
                    vendors.linkRiskInputEvidence(
                        tenantId, userId, vendorId, assessmentId, evidenceRecordId);
                if (id == null) {
                  throw new ApiException(
                      HttpStatus.NOT_FOUND,
                      "risk_input_evidence_not_found",
                      "No risk input assessment " + assessmentId + " for vendor " + vendorId);
                }
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "VENDOR_RISK_INPUT_EVIDENCE_LINKED",
                    "vendor",
                    vendorId.toString(),
                    "{\"linkId\":\""
                        + id
                        + "\",\"riskInputAssessmentId\":\""
                        + assessmentId
                        + "\",\"evidenceRecordId\":\""
                        + evidenceRecordId
                        + "\",\"documentId\":\""
                        + resolved.documentId()
                        + "\",\"pageNumber\":"
                        + resolved.pageNumber()
                        + "}");
                return id;
              });
    } catch (DataAccessException e) {
      throw translateEvidenceFailure(e);
    }
    return vendors.listRiskInputEvidence(tenantId, userId, vendorId, assessmentId).stream()
        .filter(link -> link.id().equals(linkId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence link vanished after creation"));
  }

  /**
   * Soft-unlinks one evidence association (M3.30): the row is preserved as history, the evidence
   * record and document are untouched, and a repeat unlink is rejected. Returns the preserved link
   * row with its unlink actor/timestamp.
   */
  public VendorData.RiskInputEvidenceLink unlinkRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, UUID linkId) {
    try {
      inTransaction(
          tenantId,
          userId,
          () -> {
            VendorData.RiskInputEvidenceLink existing =
                vendors.listRiskInputEvidence(tenantId, userId, vendorId, assessmentId).stream()
                    .filter(link -> link.id().equals(linkId))
                    .findFirst()
                    .orElseThrow(
                        () ->
                            new ApiException(
                                HttpStatus.NOT_FOUND,
                                "risk_input_evidence_link_not_found",
                                "No evidence link " + linkId));
            String outcome =
                vendors.unlinkRiskInputEvidence(tenantId, userId, vendorId, assessmentId, linkId);
            if ("NOT_FOUND".equals(outcome)) {
              throw new ApiException(
                  HttpStatus.NOT_FOUND,
                  "risk_input_evidence_link_not_found",
                  "No evidence link " + linkId);
            }
            if ("ALREADY_UNLINKED".equals(outcome)) {
              throw ApiException.validation("evidence link " + linkId + " is already unlinked");
            }
            audit.appendForTenant(
                tenantId,
                userId,
                "VENDOR_RISK_INPUT_EVIDENCE_UNLINKED",
                "vendor",
                vendorId.toString(),
                "{\"linkId\":\""
                    + linkId
                    + "\",\"riskInputAssessmentId\":\""
                    + assessmentId
                    + "\",\"evidenceRecordId\":\""
                    + existing.evidenceRecordId()
                    + "\",\"documentId\":\""
                    + existing.documentId()
                    + "\",\"pageNumber\":"
                    + existing.pageNumber()
                    + "}");
            return null;
          });
    } catch (DataAccessException e) {
      throw translateEvidenceFailure(e);
    }
    return vendors.listRiskInputEvidence(tenantId, userId, vendorId, assessmentId).stream()
        .filter(link -> link.id().equals(linkId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence link vanished after unlink"));
  }

  /**
   * Evidence links for one assessment (M3.30): active only unless {@code includeUnlinked} asks for
   * the preserved history. Safe 404 when the assessment is not in the tenant/vendor.
   */
  public List<VendorData.RiskInputEvidenceLink> listRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, boolean includeUnlinked) {
    requireRiskInputAssessment(tenantId, userId, vendorId, assessmentId);
    return vendors.listRiskInputEvidence(tenantId, userId, vendorId, assessmentId).stream()
        .filter(link -> includeUnlinked || link.unlinkedAt() == null)
        .toList();
  }

  private void requireRiskInputAssessment(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId) {
    boolean exists =
        vendors.listRiskInputs(tenantId, userId, vendorId).stream()
            .anyMatch(row -> row.id().equals(assessmentId));
    if (!exists) {
      throw new ApiException(
          HttpStatus.NOT_FOUND,
          "risk_input_assessment_not_found",
          "No risk input assessment " + assessmentId + " for vendor " + vendorId);
    }
  }

  /**
   * Maps link/unlink database failures onto accurate API errors (same convention as the documents
   * evidence links): duplicate active link is a conflict, actor/membership failures are forbidden,
   * platform evidence-rule failures are validation. Never a bare 500 for input.
   */
  private static ApiException translateEvidenceFailure(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        if ("vendor_risk_input_evidence_links_active_link_key"
            .equals(serverError.getConstraint())) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "EVIDENCE_ALREADY_LINKED",
              "evidence is already linked to this assessment");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already linked")) {
          return new ApiException(HttpStatus.CONFLICT, "EVIDENCE_ALREADY_LINKED", message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("not an active member")) {
          return ApiException.forbidden("FORBIDDEN", message);
        }
        if (message.contains("document is not Ready") || message.contains("different vendor")) {
          return ApiException.validation(message);
        }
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

  /**
   * The M3.30 verification gate. Every failure is a validation rejection — failed verification is
   * never downgraded into accepted evidence, and no verification result is invented for documents
   * without extractable page text.
   */
  private static void verifyCitation(VendorData.ResolvedRiskInputEvidence resolved, UUID vendorId) {
    if (!"Ready".equals(resolved.documentProcessingStatus())) {
      throw ApiException.validation(
          "evidence document "
              + resolved.documentId()
              + " is not Ready; its text was never"
              + " extracted");
    }
    if (resolved.documentVendorId() != null && !resolved.documentVendorId().equals(vendorId)) {
      throw ApiException.validation("evidence document belongs to a different vendor");
    }
    if (resolved.pageNumber() == null || resolved.pageNumber() <= 0) {
      throw ApiException.validation("evidence citation has no page reference to verify against");
    }
    if (resolved.pageText() == null || resolved.pageTextSha256() == null) {
      throw ApiException.validation(
          "cited page " + resolved.pageNumber() + " has no stored page text to verify against");
    }
    CitationVerifier.Result result =
        CitationVerifier.verify(
            new CitationVerifier.Citation(resolved.pageNumber(), resolved.quoteText()),
            List.of(
                new CitationVerifier.StoredPage(
                    resolved.pageNumber(), resolved.pageText(), resolved.pageTextSha256())));
    if (!result.verified()) {
      throw ApiException.validation("evidence citation could not be verified: " + result.failure());
    }
    if (result.computedQuoteSha256() == null
        || !result.computedQuoteSha256().equalsIgnoreCase(resolved.quoteSha256())) {
      throw ApiException.validation(
          "stored evidence quotation hash does not match the stored quotation");
    }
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
