package com.validexia.vendors.api;

import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.vendors.application.VendorData;
import com.validexia.vendors.application.VendorService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Vendor endpoints — the first domain slice of the platform data layer (migration V12). Everything
 * is scoped to the caller's per-request tenant (the {@code X-Tenant-Id} header, verified by the
 * authentication filter); there is no cross-tenant view and no delete: termination is a lifecycle
 * status, so vendor history survives for audit and dependency records.
 */
@RestController
@RequestMapping("/api/v1/vendors")
public class VendorController {

  private static final Set<String> CRITICALITIES = Set.of("Tier 1", "Tier 2", "Tier 3");

  /** Inherent-risk input dimensions (M3.28). */
  private static final List<String> RISK_INPUT_DIMENSIONS =
      List.of("DATA_ACCESSED", "BUSINESS_IMPACT", "SUBSTITUTABILITY");

  private static final Set<String> RISK_INPUT_STATES = Set.of("ASSESSED", "UNKNOWN");

  /**
   * Founder-approved qualitative values per dimension (M3.29). Qualitative only — no numeric
   * mapping or weight exists. The database enforces the same mapping independently.
   */
  private static final Map<String, Set<String>> RISK_INPUT_VALUES =
      Map.of(
          "DATA_ACCESSED", Set.of("NONE", "INTERNAL", "CONFIDENTIAL", "REGULATED"),
          "BUSINESS_IMPACT", Set.of("LOW", "MODERATE", "HIGH", "SEVERE"),
          "SUBSTITUTABILITY",
              Set.of(
                  "READILY_SUBSTITUTABLE",
                  "SUBSTITUTABLE_WITH_EFFORT",
                  "DIFFICULT",
                  "NO_ALTERNATIVE"));

  public record VendorCreateRequest(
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
      boolean tieringComplete) {}

  /**
   * Full-replace update body. Unlike create — where the database defaults a missing criticality to
   * Tier 3 — {@code criticality} is required here: a replace that omits it is a client error, not a
   * silent reset.
   */
  public record VendorUpdateRequest(
      String name,
      @Nullable String legalName,
      @Nullable String lei,
      @Nullable String jurisdiction,
      @Nullable String category,
      @Nullable String domain,
      @Nullable String website,
      @Nullable String description,
      String criticality,
      @Nullable UUID ownerUserId,
      @Nullable LocalDate contractStart,
      @Nullable LocalDate contractEnd,
      boolean tieringComplete) {}

  public record VendorView(
      UUID id,
      String name,
      @Nullable String legalName,
      @Nullable String lei,
      @Nullable String jurisdiction,
      String code,
      @Nullable String category,
      @Nullable String domain,
      @Nullable String website,
      @Nullable String description,
      String criticality,
      boolean criticalityExplicit,
      @Nullable UUID ownerUserId,
      String status,
      @Nullable LocalDate contractStart,
      @Nullable LocalDate contractEnd,
      boolean tieringComplete) {}

  public record DependentSystemRequest(
      String name, @Nullable String dataHandled, @Nullable String residency) {}

  /**
   * Record one inherent-risk input assessment. The assessor is the verified principal; any
   * actor/tenant fields a client sends are not part of this contract and are ignored.
   */
  public record RiskInputRequest(
      String dimension,
      String assessmentState,
      @Nullable String value,
      String rationale,
      @Nullable String sourceDescription) {}

  /**
   * One dimension's current state; NOT_ASSESSED means no record exists (never a default).
   * assessmentId identifies the latest assessment record (null when NOT_ASSESSED) so evidence can
   * be bound to that exact record (M3.30). value is the typed qualitative value or null;
   * valueStatus is RECORDED, UNKNOWN, VALUE_NOT_RECORDED (historical M3.28 ASSESSED row without a
   * typed value) or NOT_ASSESSED.
   */
  public record RiskInputDimensionView(
      String dimension,
      @Nullable UUID assessmentId,
      String state,
      @Nullable String value,
      String valueStatus,
      @Nullable String rationale,
      @Nullable String sourceDescription,
      @Nullable UUID assessedByUserId,
      @Nullable Instant assessedAt,
      int historyCount) {}

  /**
   * Typed input completeness only — NOT_ASSESSED / INCOMPLETE / COMPLETE describe whether the three
   * dimensions have explicit typed records. COMPLETE does not mean low risk, verified, or score
   * calculable. This is not a score, band, or confidence.
   */
  public record RiskInputsView(
      UUID vendorId, String inputStatus, List<RiskInputDimensionView> dimensions) {}

  public record DependentSystemView(
      UUID id, String name, @Nullable String dataHandled, @Nullable String residency) {}

  /**
   * Bind one existing evidence citation to a risk input assessment (M3.30). The caller names only
   * the evidence record; the server resolves the document, page, and quotation from stored records
   * and re-verifies the quotation before linking. Any quotation/page/actor/tenant fields a client
   * sends are not part of this contract and are ignored.
   */
  public record RiskInputEvidenceLinkRequest(@Nullable UUID evidenceRecordId) {}

  /**
   * One evidence association for a risk input assessment (M3.30). state is ACTIVE or UNLINKED
   * (preserved history). Metadata only — never storage keys, paths, or document bytes. A link does
   * not establish correctness, sufficiency, currency, or confidence.
   */
  public record RiskInputEvidenceLinkView(
      UUID id,
      UUID riskInputAssessmentId,
      UUID evidenceRecordId,
      UUID documentId,
      @Nullable Integer pageNumber,
      String quoteText,
      UUID linkedByUserId,
      Instant linkedAt,
      String state,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  /** Founder-approved fixed control domains (M3.32, Option A). One primary domain per control. */
  private static final Set<String> CONTROL_DOMAINS =
      Set.of(
          "GOVERNANCE_SECURITY_MANAGEMENT",
          "IDENTITY_ACCESS_MANAGEMENT",
          "DATA_PROTECTION_PRIVACY",
          "VULNERABILITY_SECURITY_OPERATIONS",
          "INCIDENT_RESPONSE_BREACH_MANAGEMENT",
          "BUSINESS_CONTINUITY_DISASTER_RECOVERY",
          "SUBCONTRACTOR_FOURTH_PARTY_MANAGEMENT",
          "COMPLIANCE_INDEPENDENT_ASSURANCE");

  private static final Set<String> IMPLEMENTATION_STATUSES =
      Set.of(
          "NOT_ASSESSED",
          "NOT_IMPLEMENTED",
          "PARTIALLY_IMPLEMENTED",
          "IMPLEMENTED",
          "NOT_APPLICABLE");

  private static final Set<String> EFFECTIVENESS_STATUSES =
      Set.of("NOT_ASSESSED", "INEFFECTIVE", "PARTIALLY_EFFECTIVE", "EFFECTIVE", "NOT_APPLICABLE");

  /**
   * Register one named control against a vendor (M3.32). The creator is the verified principal; any
   * actor/tenant fields a client sends are not part of this contract and are ignored.
   */
  public record VendorControlRequest(
      String domain, String controlName, String controlDescription) {}

  /** Latest (chain-head) assessment summary for a control (M3.32); no vendor aggregate. */
  public record VendorControlLatestAssessmentView(
      UUID assessmentId,
      String implementationStatus,
      String effectivenessStatus,
      LocalDate validFrom,
      LocalDate validUntil,
      UUID assessedByUserId,
      Instant assessedAt,
      @Nullable String verificationDecision,
      String derivedState) {}

  /**
   * One registered control (M3.32). latestAssessment is null when nothing was recorded — never a
   * claim the vendor has no controls. derivedState CURRENT does not mean effective; implementation
   * and effectiveness stay separate statuses. No score or aggregate exists.
   */
  public record VendorControlView(
      UUID id,
      UUID vendorId,
      String domain,
      String controlName,
      String controlDescription,
      UUID createdByUserId,
      Instant createdAt,
      long assessmentCount,
      @Nullable VendorControlLatestAssessmentView latestAssessment) {}

  /**
   * Record one control assessment (M3.32). Both statuses are explicit with separate rationales;
   * validity is at most 12 months with no automatic renewal; supersedesAssessmentId must name the
   * current head (null only for the first assessment).
   */
  public record VendorControlAssessmentRequest(
      String implementationStatus,
      String implementationRationale,
      String effectivenessStatus,
      String effectivenessRationale,
      @Nullable String sourceDescription,
      @Nullable LocalDate validFrom,
      @Nullable LocalDate validUntil,
      @Nullable UUID supersedesAssessmentId) {}

  /** The one terminal verification decision (M3.32); verifier must differ from assessor. */
  public record VendorControlVerificationRequest(String decision, String rationale) {}

  /**
   * One control assessment (M3.32). verificationDecision is null while PENDING_VERIFICATION.
   * VERIFIED means a second member reviewed the assessment and its basis — not a technical test,
   * certification, or proof the control works.
   */
  public record VendorControlAssessmentView(
      UUID id,
      UUID controlId,
      String implementationStatus,
      String implementationRationale,
      String effectivenessStatus,
      String effectivenessRationale,
      @Nullable String sourceDescription,
      LocalDate validFrom,
      LocalDate validUntil,
      UUID assessedByUserId,
      Instant assessedAt,
      @Nullable UUID supersedesAssessmentId,
      @Nullable String verificationDecision,
      @Nullable String verificationRationale,
      @Nullable UUID verifiedByUserId,
      @Nullable Instant verifiedAt,
      String derivedState) {}

  /** One control with its full assessment history, newest first (M3.32). */
  public record VendorControlDetailView(
      VendorControlView control, List<VendorControlAssessmentView> assessments) {}

  /** Bind one existing evidence citation to a control assessment (M3.32), pending-only. */
  public record VendorControlEvidenceLinkRequest(@Nullable UUID evidenceRecordId) {}

  /** One evidence association for a control assessment (M3.32). Metadata only. */
  public record VendorControlEvidenceLinkView(
      UUID id,
      UUID controlAssessmentId,
      UUID evidenceRecordId,
      UUID documentId,
      @Nullable Integer pageNumber,
      String quoteText,
      UUID linkedByUserId,
      Instant linkedAt,
      String state,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  private final VendorService vendors;

  public VendorController(VendorService vendors) {
    this.vendors = vendors;
  }

  @PostMapping
  public VendorView createVendor(@RequestBody VendorCreateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateFields(
        request.name(),
        request.criticality(),
        request.lei(),
        request.contractStart(),
        request.contractEnd(),
        false);
    if (request.code() == null || request.code().isBlank()) {
      throw ApiException.validation("code is required");
    }
    UUID id;
    try {
      id =
          vendors.createVendor(
              tenantId,
              context.userId(),
              request.name(),
              request.legalName(),
              request.lei(),
              request.jurisdiction(),
              request.code(),
              request.category(),
              request.domain(),
              request.website(),
              request.description(),
              request.criticality(),
              request.ownerUserId(),
              request.contractStart(),
              request.contractEnd(),
              request.tieringComplete());
    } catch (DataIntegrityViolationException e) {
      throw integrityViolation(e);
    }
    return toView(requireVendor(tenantId, context.userId(), id));
  }

  @GetMapping
  public List<VendorView> listVendors() {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return vendors.listVendors(tenantId, context.userId()).stream()
        .map(VendorController::toView)
        .toList();
  }

  @GetMapping("/{vendorId}")
  public VendorView getVendor(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return toView(requireVendor(tenantId, context.userId(), vendorId));
  }

  @PutMapping("/{vendorId}")
  public VendorView updateVendor(
      @PathVariable UUID vendorId, @RequestBody VendorUpdateRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    validateFields(
        request.name(),
        request.criticality(),
        request.lei(),
        request.contractStart(),
        request.contractEnd(),
        true);
    boolean updated;
    try {
      updated =
          vendors.updateVendor(
              tenantId,
              context.userId(),
              vendorId,
              request.name(),
              request.legalName(),
              request.lei(),
              request.jurisdiction(),
              request.category(),
              request.domain(),
              request.website(),
              request.description(),
              request.criticality(),
              request.ownerUserId(),
              request.contractStart(),
              request.contractEnd(),
              request.tieringComplete());
    } catch (DataIntegrityViolationException e) {
      throw integrityViolation(e);
    }
    if (!updated) {
      throw notFound(vendorId);
    }
    return toView(requireVendor(tenantId, context.userId(), vendorId));
  }

  @PostMapping("/{vendorId}/terminate")
  public VendorView terminateVendor(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    vendors.terminateVendor(tenantId, context.userId(), vendorId);
    // Termination is idempotent: terminating an already-terminated vendor is not an error — the
    // vendor exists and is in the desired end state, so its view is returned. requireVendor
    // throws 404 only when the vendor does not exist in this tenant at all.
    return toView(requireVendor(tenantId, context.userId(), vendorId));
  }

  @GetMapping("/{vendorId}/dependent-systems")
  public List<DependentSystemView> listDependentSystems(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return vendors.listDependentSystems(tenantId, context.userId(), vendorId).stream()
        .map(
            system ->
                new DependentSystemView(
                    system.id(), system.name(), system.dataHandled(), system.residency()))
        .toList();
  }

  @PutMapping("/{vendorId}/dependent-systems")
  public List<DependentSystemView> replaceDependentSystems(
      @PathVariable UUID vendorId, @RequestBody List<DependentSystemRequest> request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    for (DependentSystemRequest system : request) {
      if (system.name() == null || system.name().isBlank()) {
        throw ApiException.validation("every dependent system needs a name");
      }
    }
    boolean replaced =
        vendors.replaceDependentSystems(
            tenantId,
            context.userId(),
            vendorId,
            request.stream()
                .map(
                    system ->
                        new VendorData.DependentSystemInput(
                            system.name(), system.dataHandled(), system.residency()))
                .toList());
    if (!replaced) {
      throw notFound(vendorId);
    }
    return listDependentSystems(vendorId);
  }

  @GetMapping("/{vendorId}/risk-inputs")
  public RiskInputsView getRiskInputs(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return riskInputsView(vendorId, vendors.listRiskInputs(tenantId, context.userId(), vendorId));
  }

  @PostMapping("/{vendorId}/risk-inputs")
  public RiskInputsView recordRiskInput(
      @PathVariable UUID vendorId, @RequestBody RiskInputRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.dimension() == null || !RISK_INPUT_DIMENSIONS.contains(request.dimension())) {
      throw ApiException.validation(
          "dimension must be one of DATA_ACCESSED, BUSINESS_IMPACT, SUBSTITUTABILITY");
    }
    if (request.assessmentState() == null
        || !RISK_INPUT_STATES.contains(request.assessmentState())) {
      throw ApiException.validation("assessmentState must be ASSESSED or UNKNOWN");
    }
    if (request.assessmentState().equals("ASSESSED")) {
      if (request.value() == null
          || !RISK_INPUT_VALUES.get(request.dimension()).contains(request.value())) {
        throw ApiException.validation(
            "value is required for ASSESSED and must be valid for "
                + request.dimension()
                + ": "
                + String.join(", ", RISK_INPUT_VALUES.get(request.dimension())));
      }
    } else if (request.value() != null) {
      throw ApiException.validation("value must be null when assessmentState is UNKNOWN");
    }
    if (request.rationale() == null
        || request.rationale().isBlank()
        || request.rationale().trim().length() > 4000) {
      throw ApiException.validation("rationale is required (max 4000 characters)");
    }
    if (request.sourceDescription() != null
        && (request.sourceDescription().isBlank()
            || request.sourceDescription().trim().length() > 1000)) {
      throw ApiException.validation("sourceDescription must be 1-1000 characters when present");
    }
    UUID id;
    try {
      id =
          vendors.recordRiskInput(
              tenantId,
              context.userId(),
              vendorId,
              request.dimension(),
              request.assessmentState(),
              request.value(),
              request.rationale(),
              request.sourceDescription());
    } catch (DataIntegrityViolationException e) {
      throw ApiException.validation("the request violates a data constraint");
    }
    if (id == null) {
      throw notFound(vendorId);
    }
    return riskInputsView(vendorId, vendors.listRiskInputs(tenantId, context.userId(), vendorId));
  }

  /**
   * Active evidence links for one risk input assessment (M3.30); {@code includeUnlinked=true}
   * returns the preserved link history as well. Safe 404 outside the caller's tenant.
   */
  @GetMapping("/{vendorId}/risk-inputs/{assessmentId}/evidence")
  public List<RiskInputEvidenceLinkView> listRiskInputEvidence(
      @PathVariable UUID vendorId,
      @PathVariable UUID assessmentId,
      @RequestParam(defaultValue = "false") boolean includeUnlinked) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return vendors
        .listRiskInputEvidence(tenantId, context.userId(), vendorId, assessmentId, includeUnlinked)
        .stream()
        .map(VendorController::toEvidenceLinkView)
        .toList();
  }

  /**
   * Links one existing, citation-verified evidence record to a risk input assessment (M3.30).
   * Linking records the association only; it never changes the assessment, its typed value, or
   * input completeness, and establishes no confidence.
   */
  @PostMapping("/{vendorId}/risk-inputs/{assessmentId}/evidence")
  public RiskInputEvidenceLinkView linkRiskInputEvidence(
      @PathVariable UUID vendorId,
      @PathVariable UUID assessmentId,
      @RequestBody RiskInputEvidenceLinkRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.evidenceRecordId() == null) {
      throw ApiException.validation("evidenceRecordId is required");
    }
    requireVendor(tenantId, context.userId(), vendorId);
    return toEvidenceLinkView(
        vendors.linkRiskInputEvidence(
            tenantId, context.userId(), vendorId, assessmentId, request.evidenceRecordId()));
  }

  /**
   * Soft-unlinks one evidence association (M3.30); the link row is preserved as history and the
   * evidence record/document are untouched. A repeat unlink is rejected.
   */
  @DeleteMapping("/{vendorId}/risk-inputs/{assessmentId}/evidence/{linkId}")
  public RiskInputEvidenceLinkView unlinkRiskInputEvidence(
      @PathVariable UUID vendorId, @PathVariable UUID assessmentId, @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return toEvidenceLinkView(
        vendors.unlinkRiskInputEvidence(
            tenantId, context.userId(), vendorId, assessmentId, linkId));
  }

  /**
   * Registers one named control against a vendor (M3.32). Registration records that the control was
   * identified in one fixed domain — not that it is implemented or effective.
   */
  @PostMapping("/{vendorId}/controls")
  public VendorControlView registerVendorControl(
      @PathVariable UUID vendorId, @RequestBody VendorControlRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.domain() == null || !CONTROL_DOMAINS.contains(request.domain())) {
      throw ApiException.validation("domain must be one of " + String.join(", ", CONTROL_DOMAINS));
    }
    requireBounded(request.controlName(), "controlName", 200);
    requireBounded(request.controlDescription(), "controlDescription", 4000);
    requireVendor(tenantId, context.userId(), vendorId);
    VendorData.VendorControl control =
        vendors.registerVendorControl(
            tenantId,
            context.userId(),
            vendorId,
            request.domain(),
            request.controlName(),
            request.controlDescription());
    if (control == null) {
      throw notFound(vendorId);
    }
    return toControlView(control);
  }

  /** Controls for one vendor with latest-assessment summaries (M3.32); no vendor aggregate. */
  @GetMapping("/{vendorId}/controls")
  public List<VendorControlView> listVendorControls(@PathVariable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return vendors.listVendorControls(tenantId, context.userId(), vendorId).stream()
        .map(VendorController::toControlView)
        .toList();
  }

  /** One control with its full assessment history, newest first (M3.32). */
  @GetMapping("/{vendorId}/controls/{controlId}")
  public VendorControlDetailView getVendorControl(
      @PathVariable UUID vendorId, @PathVariable UUID controlId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    VendorData.VendorControl control =
        vendors.requireControl(tenantId, context.userId(), vendorId, controlId);
    return new VendorControlDetailView(
        toControlView(control),
        vendors
            .listVendorControlAssessments(tenantId, context.userId(), vendorId, controlId)
            .stream()
            .map(VendorController::toAssessmentView)
            .toList());
  }

  /**
   * Records one append-only control assessment (M3.32), starting PENDING_VERIFICATION.
   * Implementation and effectiveness are separate explicit judgments; neither is derived from the
   * other and no score exists.
   */
  @PostMapping("/{vendorId}/controls/{controlId}/assessments")
  public VendorControlAssessmentView recordVendorControlAssessment(
      @PathVariable UUID vendorId,
      @PathVariable UUID controlId,
      @RequestBody VendorControlAssessmentRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.implementationStatus() == null
        || !IMPLEMENTATION_STATUSES.contains(request.implementationStatus())) {
      throw ApiException.validation(
          "implementationStatus must be one of " + String.join(", ", IMPLEMENTATION_STATUSES));
    }
    if (request.effectivenessStatus() == null
        || !EFFECTIVENESS_STATUSES.contains(request.effectivenessStatus())) {
      throw ApiException.validation(
          "effectivenessStatus must be one of " + String.join(", ", EFFECTIVENESS_STATUSES));
    }
    requireBounded(request.implementationRationale(), "implementationRationale", 4000);
    requireBounded(request.effectivenessRationale(), "effectivenessRationale", 4000);
    if (request.sourceDescription() != null
        && (request.sourceDescription().isBlank()
            || request.sourceDescription().trim().length() > 1000)) {
      throw ApiException.validation("sourceDescription must be 1-1000 characters when present");
    }
    if (request.validFrom() == null || request.validUntil() == null) {
      throw ApiException.validation("validFrom and validUntil are required");
    }
    if (request.validUntil().isBefore(request.validFrom())) {
      throw ApiException.validation("validUntil must not be before validFrom");
    }
    if (request.validUntil().isAfter(request.validFrom().plusMonths(12))) {
      throw ApiException.validation("validity must not exceed 12 months");
    }
    boolean implementationNotApplicable = request.implementationStatus().equals("NOT_APPLICABLE");
    boolean effectivenessNotApplicable = request.effectivenessStatus().equals("NOT_APPLICABLE");
    if (implementationNotApplicable != effectivenessNotApplicable) {
      throw ApiException.validation(
          "NOT_APPLICABLE must apply to both implementation and effectiveness, or neither");
    }
    if ((request.effectivenessStatus().equals("EFFECTIVE")
            || request.effectivenessStatus().equals("PARTIALLY_EFFECTIVE"))
        && !(request.implementationStatus().equals("PARTIALLY_IMPLEMENTED")
            || request.implementationStatus().equals("IMPLEMENTED"))) {
      throw ApiException.validation(
          "an EFFECTIVE or PARTIALLY_EFFECTIVE claim requires the control to be at least"
              + " partially implemented");
    }
    requireVendor(tenantId, context.userId(), vendorId);
    return toAssessmentView(
        vendors.recordVendorControlAssessment(
            tenantId,
            context.userId(),
            vendorId,
            controlId,
            request.implementationStatus(),
            request.implementationRationale(),
            request.effectivenessStatus(),
            request.effectivenessRationale(),
            request.sourceDescription(),
            request.validFrom(),
            request.validUntil(),
            request.supersedesAssessmentId()));
  }

  /** Full assessment history for one control, newest first (M3.32). */
  @GetMapping("/{vendorId}/controls/{controlId}/assessments")
  public List<VendorControlAssessmentView> listVendorControlAssessments(
      @PathVariable UUID vendorId, @PathVariable UUID controlId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return vendors
        .listVendorControlAssessments(tenantId, context.userId(), vendorId, controlId)
        .stream()
        .map(VendorController::toAssessmentView)
        .toList();
  }

  /**
   * Records the one terminal verification decision (M3.32). The verifier must be a different member
   * than the assessor; a rejected assessment is corrected by a new superseding assessment, never
   * edited or re-verified.
   */
  @PostMapping("/{vendorId}/controls/{controlId}/assessments/{assessmentId}/verification")
  public VendorControlAssessmentView verifyVendorControlAssessment(
      @PathVariable UUID vendorId,
      @PathVariable UUID controlId,
      @PathVariable UUID assessmentId,
      @RequestBody VendorControlVerificationRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (!"VERIFIED".equals(request.decision()) && !"REJECTED".equals(request.decision())) {
      throw ApiException.validation("decision must be VERIFIED or REJECTED");
    }
    requireBounded(request.rationale(), "rationale", 4000);
    requireVendor(tenantId, context.userId(), vendorId);
    return toAssessmentView(
        vendors.verifyVendorControlAssessment(
            tenantId,
            context.userId(),
            vendorId,
            controlId,
            assessmentId,
            request.decision(),
            request.rationale()));
  }

  /**
   * Active evidence links for one control assessment (M3.32); {@code includeUnlinked=true} returns
   * the preserved history as well.
   */
  @GetMapping("/{vendorId}/controls/{controlId}/assessments/{assessmentId}/evidence")
  public List<VendorControlEvidenceLinkView> listVendorControlEvidence(
      @PathVariable UUID vendorId,
      @PathVariable UUID controlId,
      @PathVariable UUID assessmentId,
      @RequestParam(defaultValue = "false") boolean includeUnlinked) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return vendors
        .listVendorControlEvidence(
            tenantId, context.userId(), vendorId, controlId, assessmentId, includeUnlinked)
        .stream()
        .map(VendorController::toControlEvidenceLinkView)
        .toList();
  }

  /**
   * Links one existing, citation-verified evidence record to a control assessment (M3.32), only
   * while verification is pending. Linking changes neither status nor rationale.
   */
  @PostMapping("/{vendorId}/controls/{controlId}/assessments/{assessmentId}/evidence")
  public VendorControlEvidenceLinkView linkVendorControlEvidence(
      @PathVariable UUID vendorId,
      @PathVariable UUID controlId,
      @PathVariable UUID assessmentId,
      @RequestBody VendorControlEvidenceLinkRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (request.evidenceRecordId() == null) {
      throw ApiException.validation("evidenceRecordId is required");
    }
    requireVendor(tenantId, context.userId(), vendorId);
    return toControlEvidenceLinkView(
        vendors.linkVendorControlEvidence(
            tenantId,
            context.userId(),
            vendorId,
            controlId,
            assessmentId,
            request.evidenceRecordId()));
  }

  /**
   * Soft-unlinks one evidence association while verification is pending (M3.32); the row is
   * preserved as history and a repeat unlink is rejected.
   */
  @DeleteMapping("/{vendorId}/controls/{controlId}/assessments/{assessmentId}/evidence/{linkId}")
  public VendorControlEvidenceLinkView unlinkVendorControlEvidence(
      @PathVariable UUID vendorId,
      @PathVariable UUID controlId,
      @PathVariable UUID assessmentId,
      @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    requireVendor(tenantId, context.userId(), vendorId);
    return toControlEvidenceLinkView(
        vendors.unlinkVendorControlEvidence(
            tenantId, context.userId(), vendorId, controlId, assessmentId, linkId));
  }

  private static void requireBounded(@Nullable String value, String field, int max) {
    if (value == null || value.isBlank() || value.trim().length() > max) {
      throw ApiException.validation(field + " is required (max " + max + " characters)");
    }
  }

  private static VendorControlView toControlView(VendorData.VendorControl control) {
    VendorControlLatestAssessmentView latest =
        control.latestAssessmentId() == null
            ? null
            : new VendorControlLatestAssessmentView(
                control.latestAssessmentId(),
                control.latestImplementationStatus(),
                control.latestEffectivenessStatus(),
                control.latestValidFrom(),
                control.latestValidUntil(),
                control.latestAssessedByUserId(),
                control.latestAssessedAt(),
                control.latestVerificationDecision(),
                control.latestDerivedState());
    return new VendorControlView(
        control.id(),
        control.vendorId(),
        control.domain(),
        control.name(),
        control.description(),
        control.createdByUserId(),
        control.createdAt(),
        control.assessmentCount(),
        latest);
  }

  private static VendorControlAssessmentView toAssessmentView(
      VendorData.VendorControlAssessment assessment) {
    return new VendorControlAssessmentView(
        assessment.id(),
        assessment.controlId(),
        assessment.implementationStatus(),
        assessment.implementationRationale(),
        assessment.effectivenessStatus(),
        assessment.effectivenessRationale(),
        assessment.sourceDescription(),
        assessment.validFrom(),
        assessment.validUntil(),
        assessment.assessedByUserId(),
        assessment.createdAt(),
        assessment.supersedesAssessmentId(),
        assessment.verificationDecision(),
        assessment.verificationRationale(),
        assessment.verifiedByUserId(),
        assessment.verifiedAt(),
        assessment.derivedState());
  }

  private static VendorControlEvidenceLinkView toControlEvidenceLinkView(
      VendorData.VendorControlEvidenceLink link) {
    return new VendorControlEvidenceLinkView(
        link.id(),
        link.assessmentId(),
        link.evidenceRecordId(),
        link.documentId(),
        link.pageNumber(),
        link.quoteText(),
        link.linkedByUserId(),
        link.createdAt(),
        link.unlinkedAt() == null ? "ACTIVE" : "UNLINKED",
        link.unlinkedByUserId(),
        link.unlinkedAt());
  }

  private static RiskInputEvidenceLinkView toEvidenceLinkView(
      VendorData.RiskInputEvidenceLink link) {
    return new RiskInputEvidenceLinkView(
        link.id(),
        link.riskInputAssessmentId(),
        link.evidenceRecordId(),
        link.documentId(),
        link.pageNumber(),
        link.quoteText(),
        link.linkedByUserId(),
        link.createdAt(),
        link.unlinkedAt() == null ? "ACTIVE" : "UNLINKED",
        link.unlinkedByUserId(),
        link.unlinkedAt());
  }

  private static RiskInputsView riskInputsView(
      UUID vendorId, List<VendorData.RiskInputAssessment> history) {
    List<RiskInputDimensionView> dimensions =
        RISK_INPUT_DIMENSIONS.stream()
            .map(
                dimension -> {
                  List<VendorData.RiskInputAssessment> rows =
                      history.stream().filter(r -> r.dimension().equals(dimension)).toList();
                  if (rows.isEmpty()) {
                    return new RiskInputDimensionView(
                        dimension,
                        null,
                        "NOT_ASSESSED",
                        null,
                        "NOT_ASSESSED",
                        null,
                        null,
                        null,
                        null,
                        0);
                  }
                  VendorData.RiskInputAssessment latest = rows.get(0);
                  String valueStatus =
                      latest.dimensionValue() != null
                          ? "RECORDED"
                          : latest.assessmentState().equals("UNKNOWN")
                              ? "UNKNOWN"
                              : "VALUE_NOT_RECORDED";
                  return new RiskInputDimensionView(
                      dimension,
                      latest.id(),
                      latest.assessmentState(),
                      latest.dimensionValue(),
                      valueStatus,
                      latest.rationale(),
                      latest.sourceDescription(),
                      latest.assessedByUserId(),
                      latest.createdAt(),
                      rows.size());
                })
            .toList();
    String status;
    if (history.isEmpty()) {
      status = "NOT_ASSESSED";
    } else if (dimensions.stream().allMatch(d -> d.valueStatus().equals("RECORDED"))) {
      status = "COMPLETE";
    } else {
      status = "INCOMPLETE";
    }
    return new RiskInputsView(vendorId, status, dimensions);
  }

  /**
   * Field validation shared by create and update, so routine client mistakes are 400s with an
   * accurate message instead of database errors. {@code criticalityRequired} is true for the
   * full-replace update (no default applies there) and false for create (the database defaults a
   * missing criticality to Tier 3).
   */
  private static void validateFields(
      @Nullable String name,
      @Nullable String criticality,
      @Nullable String lei,
      @Nullable LocalDate contractStart,
      @Nullable LocalDate contractEnd,
      boolean criticalityRequired) {
    if (name == null || name.isBlank()) {
      throw ApiException.validation("name is required");
    }
    if (criticality == null) {
      if (criticalityRequired) {
        throw ApiException.validation("criticality is required");
      }
    } else if (!CRITICALITIES.contains(criticality)) {
      throw ApiException.validation("criticality must be one of Tier 1, Tier 2, Tier 3");
    }
    if (lei != null && lei.length() != 20) {
      throw ApiException.validation("lei must be exactly 20 characters");
    }
    if (contractStart != null && contractEnd != null && contractEnd.isBefore(contractStart)) {
      throw ApiException.validation("contractEnd must not be before contractStart");
    }
  }

  /**
   * Maps a database integrity failure onto an accurate 400. The PostgreSQL server error in the
   * cause chain names the violated constraint, and each known constraint gets its own message — a
   * client is never told "duplicate code" for an unrelated problem. The owner-membership failure
   * raised by the V12 functions carries no constraint name, so it is recognised by its message
   * text. Anything unrecognised still maps to a generic (but accurate) constraint message: client
   * data must never surface as a 500.
   */
  private static ApiException integrityViolation(DataIntegrityViolationException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        String message =
            switch (constraint == null ? "" : constraint) {
              case "vendors_tenant_id_code_key" ->
                  "a vendor with this code already exists in the tenant";
              case "vendors_criticality_check" ->
                  "criticality must be one of Tier 1, Tier 2, Tier 3";
              case "vendors_lei_check" -> "lei must be exactly 20 characters";
              case "vendors_check" -> "contractEnd must not be before contractStart";
              case "vendors_owner_user_id_fkey" ->
                  "ownerUserId does not reference an existing user";
              default -> null;
            };
        if (message != null) {
          return ApiException.validation(message);
        }
        String serverMessage = serverError.getMessage();
        if (serverMessage != null
            && serverMessage.contains("owner is not a member of the tenant")) {
          return ApiException.validation("owner is not a member of the tenant");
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

  private VendorData requireVendor(UUID tenantId, UUID userId, UUID vendorId) {
    return vendors.getVendor(tenantId, userId, vendorId).orElseThrow(() -> notFound(vendorId));
  }

  private static ApiException notFound(UUID vendorId) {
    return new ApiException(HttpStatus.NOT_FOUND, "vendor_not_found", "No vendor " + vendorId);
  }

  private static VendorView toView(VendorData vendor) {
    return new VendorView(
        vendor.id(),
        vendor.name(),
        vendor.legalName(),
        vendor.lei(),
        vendor.jurisdiction(),
        vendor.code(),
        vendor.category(),
        vendor.domain(),
        vendor.website(),
        vendor.description(),
        vendor.criticality(),
        vendor.criticalityExplicit(),
        vendor.ownerUserId(),
        vendor.status(),
        vendor.contractStart(),
        vendor.contractEnd(),
        vendor.tieringComplete());
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for vendor endpoints");
    }
    return context.tenantId();
  }
}
