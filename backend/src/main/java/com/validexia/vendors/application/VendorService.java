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

  /**
   * Registers one named control against a vendor (M3.32) with its audit event in one transaction.
   * Returns the control, or null when the vendor is not in the tenant. Registration records that
   * the control was identified — not that it is implemented or effective.
   */
  public VendorData.@Nullable VendorControl registerVendorControl(
      UUID tenantId, UUID userId, UUID vendorId, String domain, String name, String description) {
    UUID id;
    try {
      id =
          inTransaction(
              tenantId,
              userId,
              () -> {
                UUID controlId =
                    vendors.registerVendorControl(
                        tenantId, userId, vendorId, domain, name, description);
                if (controlId != null) {
                  audit.appendForTenant(
                      tenantId,
                      userId,
                      "VENDOR_CONTROL_REGISTERED",
                      "vendor",
                      vendorId.toString(),
                      "{\"controlId\":\"" + controlId + "\",\"domain\":\"" + domain + "\"}");
                }
                return controlId;
              });
    } catch (DataAccessException e) {
      throw translateControlFailure(e);
    }
    if (id == null) {
      return null;
    }
    return requireControl(tenantId, userId, vendorId, id);
  }

  /** Controls for one vendor with latest-assessment summaries (M3.32); no vendor aggregate. */
  public List<VendorData.VendorControl> listVendorControls(
      UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.listVendorControls(tenantId, userId, vendorId);
  }

  /** One control in the tenant/vendor, or safe 404 (M3.32). */
  public VendorData.VendorControl requireControl(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId) {
    return vendors.listVendorControls(tenantId, userId, vendorId).stream()
        .filter(control -> control.id().equals(controlId))
        .findFirst()
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "vendor_control_not_found",
                    "No control " + controlId + " for vendor " + vendorId));
  }

  /**
   * Records one append-only control assessment (M3.32) and its audit event in one transaction. The
   * new assessment starts PENDING_VERIFICATION; implementation and effectiveness remain separate
   * explicit judgments and no score is derived.
   */
  public VendorData.VendorControlAssessment recordVendorControlAssessment(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      String implementationStatus,
      String implementationRationale,
      String effectivenessStatus,
      String effectivenessRationale,
      @Nullable String sourceDescription,
      LocalDate validFrom,
      LocalDate validUntil,
      @Nullable UUID supersedesAssessmentId) {
    UUID id;
    try {
      id =
          inTransaction(
              tenantId,
              userId,
              () -> {
                UUID assessmentId =
                    vendors.recordVendorControlAssessment(
                        tenantId,
                        userId,
                        vendorId,
                        controlId,
                        implementationStatus,
                        implementationRationale,
                        effectivenessStatus,
                        effectivenessRationale,
                        sourceDescription,
                        validFrom,
                        validUntil,
                        supersedesAssessmentId);
                if (assessmentId == null) {
                  throw controlNotFound(vendorId, controlId);
                }
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "VENDOR_CONTROL_ASSESSMENT_RECORDED",
                    "vendor",
                    vendorId.toString(),
                    "{\"controlId\":\""
                        + controlId
                        + "\",\"assessmentId\":\""
                        + assessmentId
                        + "\",\"implementationStatus\":\""
                        + implementationStatus
                        + "\",\"effectivenessStatus\":\""
                        + effectivenessStatus
                        + "\",\"validFrom\":\""
                        + validFrom
                        + "\",\"validUntil\":\""
                        + validUntil
                        + "\",\"supersedesAssessmentId\":"
                        + (supersedesAssessmentId == null
                            ? "null"
                            : "\"" + supersedesAssessmentId + "\"")
                        + "}");
                return assessmentId;
              });
    } catch (DataAccessException e) {
      throw translateControlFailure(e);
    }
    return requireAssessment(tenantId, userId, vendorId, controlId, id);
  }

  /** Full assessment history for one control, newest first (M3.32). Safe 404 outside tenant. */
  public List<VendorData.VendorControlAssessment> listVendorControlAssessments(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId) {
    requireControl(tenantId, userId, vendorId, controlId);
    return vendors.listVendorControlAssessments(tenantId, userId, vendorId, controlId);
  }

  private VendorData.VendorControlAssessment requireAssessment(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId, UUID assessmentId) {
    return vendors.listVendorControlAssessments(tenantId, userId, vendorId, controlId).stream()
        .filter(assessment -> assessment.id().equals(assessmentId))
        .findFirst()
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "vendor_control_assessment_not_found",
                    "No assessment " + assessmentId + " for control " + controlId));
  }

  /**
   * Records the one terminal verification decision (M3.32) and its audit event in one transaction.
   * The verifier is the verified principal and must differ from the assessor — enforced in the
   * database function, not only here. VERIFIED means a second member reviewed the assessment and
   * its basis; it is not a technical test or certification.
   */
  public VendorData.VendorControlAssessment verifyVendorControlAssessment(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      String decision,
      String rationale) {
    try {
      inTransaction(
          tenantId,
          userId,
          () -> {
            UUID verificationId =
                vendors.verifyVendorControlAssessment(
                    tenantId, userId, vendorId, controlId, assessmentId, decision, rationale);
            if (verificationId == null) {
              throw new ApiException(
                  HttpStatus.NOT_FOUND,
                  "vendor_control_assessment_not_found",
                  "No assessment " + assessmentId + " for control " + controlId);
            }
            audit.appendForTenant(
                tenantId,
                userId,
                "VERIFIED".equals(decision)
                    ? "VENDOR_CONTROL_ASSESSMENT_VERIFIED"
                    : "VENDOR_CONTROL_ASSESSMENT_REJECTED",
                "vendor",
                vendorId.toString(),
                "{\"controlId\":\""
                    + controlId
                    + "\",\"assessmentId\":\""
                    + assessmentId
                    + "\",\"verificationId\":\""
                    + verificationId
                    + "\",\"decision\":\""
                    + decision
                    + "\"}");
            return null;
          });
    } catch (DataAccessException e) {
      throw translateControlFailure(e);
    }
    return requireAssessment(tenantId, userId, vendorId, controlId, assessmentId);
  }

  /**
   * Binds one existing, citation-verified evidence record to a control assessment (M3.32), only
   * while verification is pending. Same gate as M3.30: resolve from stored records, re-verify with
   * {@link CitationVerifier}, link, and audit in one transaction. Linking changes neither status
   * nor rationale and establishes no confidence or effectiveness.
   */
  public VendorData.VendorControlEvidenceLink linkVendorControlEvidence(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      UUID evidenceRecordId) {
    UUID linkId;
    try {
      linkId =
          inTransaction(
              tenantId,
              userId,
              () -> {
                VendorData.ResolvedRiskInputEvidence resolved =
                    vendors
                        .resolveVendorControlEvidence(
                            tenantId, userId, vendorId, controlId, assessmentId, evidenceRecordId)
                        .orElseThrow(
                            () ->
                                new ApiException(
                                    HttpStatus.NOT_FOUND,
                                    "vendor_control_evidence_not_found",
                                    "No assessment "
                                        + assessmentId
                                        + " with evidence "
                                        + evidenceRecordId
                                        + " for control "
                                        + controlId));
                verifyCitation(resolved, vendorId);
                UUID id =
                    vendors.linkVendorControlEvidence(
                        tenantId, userId, vendorId, controlId, assessmentId, evidenceRecordId);
                if (id == null) {
                  throw new ApiException(
                      HttpStatus.NOT_FOUND,
                      "vendor_control_evidence_not_found",
                      "No assessment " + assessmentId + " for control " + controlId);
                }
                audit.appendForTenant(
                    tenantId,
                    userId,
                    "VENDOR_CONTROL_EVIDENCE_LINKED",
                    "vendor",
                    vendorId.toString(),
                    "{\"linkId\":\""
                        + id
                        + "\",\"controlId\":\""
                        + controlId
                        + "\",\"assessmentId\":\""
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
      throw translateControlFailure(e);
    }
    return vendors
        .listVendorControlEvidence(tenantId, userId, vendorId, controlId, assessmentId)
        .stream()
        .filter(link -> link.id().equals(linkId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence link vanished after creation"));
  }

  /**
   * Soft-unlinks one evidence association while verification is pending (M3.32); the row is
   * preserved as history and a repeat unlink is rejected.
   */
  public VendorData.VendorControlEvidenceLink unlinkVendorControlEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId, UUID assessmentId, UUID linkId) {
    try {
      inTransaction(
          tenantId,
          userId,
          () -> {
            VendorData.VendorControlEvidenceLink existing =
                vendors
                    .listVendorControlEvidence(tenantId, userId, vendorId, controlId, assessmentId)
                    .stream()
                    .filter(link -> link.id().equals(linkId))
                    .findFirst()
                    .orElseThrow(
                        () ->
                            new ApiException(
                                HttpStatus.NOT_FOUND,
                                "vendor_control_evidence_link_not_found",
                                "No evidence link " + linkId));
            String outcome =
                vendors.unlinkVendorControlEvidence(
                    tenantId, userId, vendorId, controlId, assessmentId, linkId);
            if ("NOT_FOUND".equals(outcome)) {
              throw new ApiException(
                  HttpStatus.NOT_FOUND,
                  "vendor_control_evidence_link_not_found",
                  "No evidence link " + linkId);
            }
            if ("ALREADY_UNLINKED".equals(outcome)) {
              throw ApiException.validation("evidence link " + linkId + " is already unlinked");
            }
            audit.appendForTenant(
                tenantId,
                userId,
                "VENDOR_CONTROL_EVIDENCE_UNLINKED",
                "vendor",
                vendorId.toString(),
                "{\"linkId\":\""
                    + linkId
                    + "\",\"controlId\":\""
                    + controlId
                    + "\",\"assessmentId\":\""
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
      throw translateControlFailure(e);
    }
    return vendors
        .listVendorControlEvidence(tenantId, userId, vendorId, controlId, assessmentId)
        .stream()
        .filter(link -> link.id().equals(linkId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence link vanished after unlink"));
  }

  /**
   * Evidence links for one control assessment (M3.32): active only unless {@code includeUnlinked}
   * asks for the preserved history. Safe 404 outside the tenant/vendor/control.
   */
  public List<VendorData.VendorControlEvidenceLink> listVendorControlEvidence(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      boolean includeUnlinked) {
    requireAssessment(tenantId, userId, vendorId, controlId, assessmentId);
    return vendors
        .listVendorControlEvidence(tenantId, userId, vendorId, controlId, assessmentId)
        .stream()
        .filter(link -> includeUnlinked || link.unlinkedAt() == null)
        .toList();
  }

  private static ApiException controlNotFound(UUID vendorId, UUID controlId) {
    return new ApiException(
        HttpStatus.NOT_FOUND,
        "vendor_control_not_found",
        "No control " + controlId + " for vendor " + vendorId);
  }

  /**
   * Maps control-assurance database failures onto accurate API errors: duplicate active evidence
   * link, already-decided assessment, stale supersession head, and evidence changes after a
   * decision are conflicts; self-verification is validation; actor/membership failures are
   * forbidden; platform evidence-rule failures are validation. Never a bare 500 for input.
   */
  private static ApiException translateControlFailure(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        if ("vendor_control_evidence_links_active_link_key".equals(serverError.getConstraint())) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "EVIDENCE_ALREADY_LINKED",
              "evidence is already linked to this assessment");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already linked")) {
          return new ApiException(HttpStatus.CONFLICT, "EVIDENCE_ALREADY_LINKED", message);
        }
        if (message.contains("already decided")) {
          return new ApiException(HttpStatus.CONFLICT, "ASSESSMENT_ALREADY_DECIDED", message);
        }
        if (message.contains("supersedes must name the current head")) {
          return new ApiException(HttpStatus.CONFLICT, "SUPERSESSION_CONFLICT", message);
        }
        if (message.contains("evidence can only change while verification is pending")) {
          return new ApiException(HttpStatus.CONFLICT, "ASSESSMENT_ALREADY_DECIDED", message);
        }
        if (message.contains("verifier must differ from assessor")) {
          return ApiException.validation(message);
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

  public List<VendorData.DependentSystemRecord> listAllDependentSystems(
      UUID tenantId, UUID userId) {
    return vendors.listAllDependentSystems(tenantId, userId);
  }
}
