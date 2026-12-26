package com.validexia.vendors.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.vendors.application.VendorData;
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
 * The vendors module's only door to its tables. Every method calls a SECURITY DEFINER function from
 * migration V12; the application role holds no direct grants on the vendor tables. Each call runs
 * in its own transaction opened through the tenant-aware transaction manager, with the tenant
 * context set first — the same pattern {@code AgentsRepository} uses, so {@code app.tenant_id} is
 * the transaction's first statement and the functions' fail-closed tenant guard sees it.
 */
@Repository
public class VendorsRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public VendorsRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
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
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_vendor(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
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
                tieringComplete));
  }

  /** Updates every mutable field. The vendor {@code code} is immutable and not a parameter. */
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
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_vendor(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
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
                    tieringComplete)));
  }

  /** Lifecycle transition to Terminated. Returns false when no active vendor matched. */
  public boolean terminateVendor(UUID tenantId, UUID userId, UUID vendorId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.terminate_vendor(?, ?)", Boolean.class, tenantId, vendorId)));
  }

  public Optional<VendorData> getVendor(UUID tenantId, UUID userId, UUID vendorId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_vendor(?, ?)",
                    VendorsRepository::mapVendor,
                    tenantId,
                    vendorId)
                .stream()
                .findFirst());
  }

  public List<VendorData> listVendors(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendors(?)", VendorsRepository::mapVendor, tenantId));
  }

  /**
   * Replaces the vendor's dependent-system set atomically: clear and re-add run inside this
   * method's single transaction, so a partial replacement is never observable. Returns false when
   * the vendor does not belong to the tenant.
   */
  public boolean replaceDependentSystems(
      UUID tenantId, UUID userId, UUID vendorId, List<VendorData.DependentSystemInput> systems) {
    return inTenant(
        tenantId,
        userId,
        () -> {
          boolean cleared =
              Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "SELECT public.clear_vendor_dependent_systems(?, ?)",
                      Boolean.class,
                      tenantId,
                      vendorId));
          if (!cleared) {
            return false;
          }
          for (VendorData.DependentSystemInput system : systems) {
            Boolean added =
                jdbc.queryForObject(
                    "SELECT public.add_vendor_dependent_system(?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    vendorId,
                    system.name(),
                    system.dataHandled(),
                    system.residency());
            if (!Boolean.TRUE.equals(added)) {
              throw new IllegalStateException("Dependent system add refused after clear succeeded");
            }
          }
          return true;
        });
  }

  public List<VendorData.DependentSystem> listDependentSystems(
      UUID tenantId, UUID userId, UUID vendorId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_dependent_systems(?, ?)",
                (rs, row) ->
                    new VendorData.DependentSystem(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getString("data_handled"),
                        rs.getString("residency")),
                tenantId,
                vendorId));
  }

  /** Every dependent-system name record in the tenant in one call (V20 bulk read). */
  public List<VendorData.DependentSystemRecord> listAllDependentSystems(
      UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_all_vendor_dependent_systems(?)",
                (rs, row) ->
                    new VendorData.DependentSystemRecord(
                        rs.getObject("vendor_id", UUID.class), rs.getString("name")),
                tenantId));
  }

  /**
   * Records one append-only risk input assessment (M3.28, typed value M3.29). Returns the new row
   * id, or null when the vendor is not in the calling tenant (safe not-found). The database
   * independently enforces the dimension/value mapping and state/value rule.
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
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.record_vendor_risk_input(?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                dimension,
                assessmentState,
                dimensionValue,
                rationale,
                sourceDescription,
                userId));
  }

  /** Full append-only risk input history for a vendor, newest first. */
  public List<VendorData.RiskInputAssessment> listRiskInputs(
      UUID tenantId, UUID userId, UUID vendorId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_risk_inputs(?, ?)",
                (rs, row) ->
                    new VendorData.RiskInputAssessment(
                        rs.getObject("id", UUID.class),
                        rs.getString("dimension"),
                        rs.getString("assessment_state"),
                        rs.getString("dimension_value"),
                        rs.getString("rationale"),
                        rs.getString("source_description"),
                        rs.getObject("assessed_by_user_id", UUID.class),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class))),
                tenantId,
                vendorId));
  }

  /**
   * Resolves one evidence citation for verification (M3.30): stored quotation/hash and stored page
   * text/hash, tenant-scoped. Empty when the assessment is not in the tenant/vendor or the evidence
   * record is not in the tenant (safe not-found).
   */
  public Optional<VendorData.ResolvedRiskInputEvidence> resolveRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, UUID evidenceRecordId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.resolve_vendor_risk_input_evidence(?, ?, ?, ?)",
                    (rs, row) ->
                        new VendorData.ResolvedRiskInputEvidence(
                            rs.getObject("evidence_record_id", UUID.class),
                            rs.getObject("document_id", UUID.class),
                            rs.getObject("document_vendor_id", UUID.class),
                            rs.getString("document_processing_status"),
                            rs.getObject("page_id", UUID.class),
                            (Integer) rs.getObject("page_number"),
                            rs.getString("quote_text"),
                            rs.getString("quote_sha256"),
                            rs.getString("page_text"),
                            rs.getString("page_text_sha256")),
                    tenantId,
                    vendorId,
                    assessmentId,
                    evidenceRecordId)
                .stream()
                .findFirst());
  }

  /**
   * Links a verified citation to an assessment (M3.30). Returns the link id, or null for safe
   * not-found. The database re-enforces actor binding, active membership, Ready document, vendor
   * consistency, and one active link per pair.
   */
  public @Nullable UUID linkRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, UUID evidenceRecordId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.link_vendor_risk_input_evidence(?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                assessmentId,
                evidenceRecordId,
                userId));
  }

  /**
   * Soft-unlinks one evidence association (M3.30), preserving the row as history. Returns UNLINKED,
   * ALREADY_UNLINKED, or NOT_FOUND (safe not-found).
   */
  public String unlinkRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId, UUID linkId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.unlink_vendor_risk_input_evidence(?, ?, ?, ?, ?)",
                String.class,
                tenantId,
                vendorId,
                assessmentId,
                linkId,
                userId));
  }

  /** Full link history (active and unlinked) for one assessment, oldest first (M3.30). */
  public List<VendorData.RiskInputEvidenceLink> listRiskInputEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID assessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_risk_input_evidence(?, ?, ?)",
                (rs, row) ->
                    new VendorData.RiskInputEvidenceLink(
                        rs.getObject("id", UUID.class),
                        rs.getObject("risk_input_assessment_id", UUID.class),
                        rs.getObject("evidence_record_id", UUID.class),
                        rs.getObject("document_id", UUID.class),
                        (Integer) rs.getObject("page_number"),
                        rs.getString("quote_text"),
                        rs.getObject("linked_by_user_id", UUID.class),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                        rs.getObject("unlinked_by_user_id", UUID.class),
                        toNullableInstant(rs.getObject("unlinked_at", OffsetDateTime.class))),
                tenantId,
                vendorId,
                assessmentId));
  }

  /**
   * Registers one named control against a vendor (M3.32). Returns the control id, or null when the
   * vendor is not in the calling tenant (safe not-found). The creator is the verified principal;
   * the database binds the actor to the trusted context and requires active membership.
   */
  public @Nullable UUID registerVendorControl(
      UUID tenantId, UUID userId, UUID vendorId, String domain, String name, String description) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.register_vendor_control(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                domain,
                name,
                description,
                userId));
  }

  /** Controls for one vendor with latest-assessment summaries (M3.32); no vendor aggregate. */
  public List<VendorData.VendorControl> listVendorControls(
      UUID tenantId, UUID userId, UUID vendorId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_controls(?, ?)",
                (rs, row) ->
                    new VendorData.VendorControl(
                        rs.getObject("id", UUID.class),
                        rs.getObject("vendor_id", UUID.class),
                        rs.getString("domain"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getObject("created_by_user_id", UUID.class),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                        rs.getLong("assessment_count"),
                        rs.getObject("latest_assessment_id", UUID.class),
                        rs.getString("latest_implementation_status"),
                        rs.getString("latest_effectiveness_status"),
                        rs.getObject("latest_valid_from", LocalDate.class),
                        rs.getObject("latest_valid_until", LocalDate.class),
                        rs.getObject("latest_assessed_by_user_id", UUID.class),
                        toNullableInstant(rs.getObject("latest_assessed_at", OffsetDateTime.class)),
                        rs.getString("latest_verification_decision"),
                        rs.getString("latest_derived_state")),
                tenantId,
                vendorId));
  }

  /**
   * Records one append-only control assessment (M3.32). {@code supersedesAssessmentId} must name
   * the current chain head (null only for the first assessment); the database locks the control row
   * so concurrent successors cannot branch the chain. Returns the assessment id, or null for safe
   * not-found.
   */
  public @Nullable UUID recordVendorControlAssessment(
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
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.record_vendor_control_assessment(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                controlId,
                implementationStatus,
                implementationRationale,
                effectivenessStatus,
                effectivenessRationale,
                sourceDescription,
                validFrom,
                validUntil,
                supersedesAssessmentId,
                userId));
  }

  /** Full assessment history for one control, newest first, with derived states (M3.32). */
  public List<VendorData.VendorControlAssessment> listVendorControlAssessments(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_control_assessments(?, ?, ?)",
                (rs, row) ->
                    new VendorData.VendorControlAssessment(
                        rs.getObject("id", UUID.class),
                        rs.getObject("control_id", UUID.class),
                        rs.getString("implementation_status"),
                        rs.getString("implementation_rationale"),
                        rs.getString("effectiveness_status"),
                        rs.getString("effectiveness_rationale"),
                        rs.getString("source_description"),
                        rs.getObject("valid_from", LocalDate.class),
                        rs.getObject("valid_until", LocalDate.class),
                        rs.getObject("assessed_by_user_id", UUID.class),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                        rs.getObject("supersedes_assessment_id", UUID.class),
                        rs.getString("verification_decision"),
                        rs.getString("verification_rationale"),
                        rs.getObject("verified_by_user_id", UUID.class),
                        toNullableInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                        rs.getString("derived_state")),
                tenantId,
                vendorId,
                controlId));
  }

  /**
   * Records the one terminal verification decision (M3.32). The database enforces verifier !=
   * assessor and one decision per assessment. Returns the verification id, or null for safe
   * not-found.
   */
  public @Nullable UUID verifyVendorControlAssessment(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      String decision,
      String rationale) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.verify_vendor_control_assessment(?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                controlId,
                assessmentId,
                decision,
                rationale,
                userId));
  }

  /** Resolves one evidence citation for verification (M3.32, M3.30 pattern). */
  public Optional<VendorData.ResolvedRiskInputEvidence> resolveVendorControlEvidence(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      UUID evidenceRecordId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.resolve_vendor_control_evidence(?, ?, ?, ?, ?)",
                    (rs, row) ->
                        new VendorData.ResolvedRiskInputEvidence(
                            rs.getObject("evidence_record_id", UUID.class),
                            rs.getObject("document_id", UUID.class),
                            rs.getObject("document_vendor_id", UUID.class),
                            rs.getString("document_processing_status"),
                            rs.getObject("page_id", UUID.class),
                            (Integer) rs.getObject("page_number"),
                            rs.getString("quote_text"),
                            rs.getString("quote_sha256"),
                            rs.getString("page_text"),
                            rs.getString("page_text_sha256")),
                    tenantId,
                    vendorId,
                    controlId,
                    assessmentId,
                    evidenceRecordId)
                .stream()
                .findFirst());
  }

  /**
   * Links a verified citation while verification is pending (M3.32). Returns the link id, or null
   * for safe not-found.
   */
  public @Nullable UUID linkVendorControlEvidence(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      UUID controlId,
      UUID assessmentId,
      UUID evidenceRecordId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.link_vendor_control_evidence(?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                controlId,
                assessmentId,
                evidenceRecordId,
                userId));
  }

  /**
   * Soft-unlinks one evidence association while verification is pending (M3.32). Returns UNLINKED,
   * ALREADY_UNLINKED, or NOT_FOUND.
   */
  public String unlinkVendorControlEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId, UUID assessmentId, UUID linkId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.unlink_vendor_control_evidence(?, ?, ?, ?, ?, ?)",
                String.class,
                tenantId,
                vendorId,
                controlId,
                assessmentId,
                linkId,
                userId));
  }

  /** Full evidence link history (active and unlinked) for one assessment (M3.32). */
  public List<VendorData.VendorControlEvidenceLink> listVendorControlEvidence(
      UUID tenantId, UUID userId, UUID vendorId, UUID controlId, UUID assessmentId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_vendor_control_evidence(?, ?, ?, ?)",
                (rs, row) ->
                    new VendorData.VendorControlEvidenceLink(
                        rs.getObject("id", UUID.class),
                        rs.getObject("assessment_id", UUID.class),
                        rs.getObject("evidence_record_id", UUID.class),
                        rs.getObject("document_id", UUID.class),
                        (Integer) rs.getObject("page_number"),
                        rs.getString("quote_text"),
                        rs.getObject("linked_by_user_id", UUID.class),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                        rs.getObject("unlinked_by_user_id", UUID.class),
                        toNullableInstant(rs.getObject("unlinked_at", OffsetDateTime.class))),
                tenantId,
                vendorId,
                controlId,
                assessmentId));
  }

  private static VendorData mapVendor(ResultSet rs, int row) throws SQLException {
    return new VendorData(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("legal_name"),
        rs.getString("lei"),
        rs.getString("jurisdiction"),
        rs.getString("code"),
        rs.getString("category"),
        rs.getString("domain"),
        rs.getString("website"),
        rs.getString("description"),
        rs.getString("criticality"),
        rs.getBoolean("criticality_explicit"),
        rs.getObject("owner_user_id", UUID.class),
        rs.getString("status"),
        rs.getObject("contract_start", LocalDate.class),
        rs.getObject("contract_end", LocalDate.class),
        rs.getBoolean("tiering_complete"),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? Instant.EPOCH : value.toInstant();
  }

  private static @Nullable Instant toNullableInstant(@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
