package com.validexia.outcomeassessment.application;

import com.validexia.audit.AuditService;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Assessment;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.AssessmentVersion;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.DecisionPage;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Detail;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Evidence;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.EvidenceComparison;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.FollowUpEligibility;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.LineagePage;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.ListQuery;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.Page;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData.ParentContext;
import com.validexia.outcomeassessment.infrastructure.OutcomeAssessmentRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Application layer for outcome evidence capture and independent effectiveness review (V30, M3.21).
 * The API layer talks to this service, never to the repository directly.
 *
 * <p>Role matrix (no new global roles; the existing reviewer gate governs decisions):
 *
 * <ul>
 *   <li>Any active member: read assessments, versions, decisions, and evidence; create a draft
 *       assessment for an approved package version + execution plan with an explicit scope.
 *   <li>Assessor only: edit the draft, submit (freezing the exact version), revise after changes
 *       requested or a stale submission, withdraw.
 *   <li>Manager only (owner/admin), and never the submitter/assessor: approve, reject, or request
 *       changes on the exact submitted version (self-decision is blocked here and in the database).
 *       Rejection and changes require a reason.
 * </ul>
 *
 * <p>M3.23 follow-up reassessment reuses this exact lifecycle: a follow-up is a new assessment
 * linked to the parent's exact decided submission version with a controlled trigger, a bounded
 * reason, and identified source records; package/plan/scope are inherited, evidence is deliberately
 * re-selected (never auto-copied), the structured comparison is required before submission, and
 * independent review (never the submitter) decides it like any assessment. The parent's content,
 * versions, decisions, evidence, and approval are never rewritten, and a pending follow-up never
 * displaces the latest approved conclusion.
 *
 * <p>Conclusion-evidence minimums are enforced here and again in the database at submission:
 * unsupported conclusions are refused with a specific reason, never silently downgraded, and
 * instruction success alone is never a positive conclusion. Causal attribution is always {@code
 * NOT_ESTABLISHED}. Every consequential mutation and its audit append commit in one transaction; a
 * stale decision attempt is preserved in the audit trail. Cross-tenant ids are indistinguishable
 * from missing ones (404). Submitting or approving changes no operational record.
 */
@Service
public class OutcomeAssessmentService {

  static final Set<String> STATUSES =
      Set.of("DRAFT", "SUBMITTED", "CHANGES_REQUESTED", "APPROVED", "REJECTED", "WITHDRAWN");
  static final Set<String> SCOPE_TYPES =
      Set.of("INSTRUCTION", "INSTRUCTION_GROUP", "REMEDIATION_OUTCOME", "MONITORING_OUTCOME");
  static final Set<String> OBSERVED_CLASSIFICATIONS =
      Set.of(
          "POSITIVE_CHANGE_OBSERVED",
          "NO_CHANGE_OBSERVED",
          "NEGATIVE_CHANGE_OBSERVED",
          "OUTCOME_UNCLEAR",
          "NOT_OBSERVED");
  static final Set<String> CONCLUSIONS =
      Set.of("EFFECTIVE", "PARTIALLY_EFFECTIVE", "NOT_EFFECTIVE", "INCONCLUSIVE", "NOT_ASSESSED");
  static final Set<String> DECISION_TYPES = Set.of("APPROVED", "REJECTED", "CHANGES_REQUESTED");
  static final Set<String> LIMITATIONS =
      Set.of(
          "MISSING_BASELINE",
          "MISSING_CURRENT",
          "INCOMPLETE_HISTORY",
          "UNVERIFIED_DOCUMENT",
          "CONFLICTING_EVIDENCE",
          "EXTERNAL_FACTORS",
          "INSUFFICIENT_TIME",
          "UNCLEAR_RELATIONSHIP",
          "INSUFFICIENT_EVIDENCE");
  static final Set<String> SOURCE_TYPES =
      Set.of(
          "DOCUMENT",
          "REMEDIATION_PLAN",
          "MONITORING_RECORD",
          "INSTRUCTION",
          "RISK_EVENT",
          "MANUAL_OBSERVATION",
          "NONE");
  private static final Set<String> CONTENT_KEYS =
      Set.of(
          "observedClassification",
          "observedExplanation",
          "baseline",
          "current",
          "comparisonSupported",
          "evidenceNotes",
          "limitations",
          "limitationNote",
          "conclusion",
          "conclusionExplanation",
          "remainingGap",
          "comparison",
          "causalAttribution");
  private static final Set<String> SOURCE_KEYS =
      Set.of("available", "description", "sourceType", "sourceId", "sourceLabel", "observedDate");
  private static final Set<String> TYPED_SOURCE_TYPES =
      Set.of("DOCUMENT", "REMEDIATION_PLAN", "MONITORING_RECORD", "INSTRUCTION", "RISK_EVENT");
  static final Set<String> FOLLOW_UP_TRIGGERS =
      Set.of(
          "NEW_EVIDENCE",
          "CHANGED_OPERATIONAL_CONDITION",
          "NEW_MONITORING_OBSERVATION",
          "REMEDIATION_STATUS_CHANGE",
          "PREVIOUSLY_UNAVAILABLE_SOURCE",
          "CONTRADICTORY_EVIDENCE",
          "CORRECTION_TO_PRIOR_ASSESSMENT",
          "OTHER_DOCUMENTED_REASON");
  private static final Set<String> TRIGGERS_REQUIRING_SOURCES =
      Set.of(
          "NEW_EVIDENCE",
          "NEW_MONITORING_OBSERVATION",
          "PREVIOUSLY_UNAVAILABLE_SOURCE",
          "CONTRADICTORY_EVIDENCE");
  private static final Set<String> FOLLOW_UP_SOURCE_TYPES =
      Set.of(
          "DOCUMENT",
          "REMEDIATION_PLAN",
          "MONITORING_RECORD",
          "INSTRUCTION",
          "RISK_EVENT",
          "MANUAL_OBSERVATION");
  private static final Set<String> COMPARISON_KEYS =
      Set.of("newInformation", "changed", "unchanged", "unknown", "justification");

  private final OutcomeAssessmentRepository assessments;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ObjectMapper json = new ObjectMapper();

  public OutcomeAssessmentService(
      OutcomeAssessmentRepository assessments,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.assessments = assessments;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public Page list(UUID tenantId, UUID userId, ListQuery query) {
    if (query.status() != null && !STATUSES.contains(query.status())) {
      throw ApiException.validation("status must be one of " + STATUSES);
    }
    List<OutcomeAssessmentRepository.AssessmentRow> rows =
        call(() -> assessments.listAssessments(tenantId, userId, query));
    long total = rows.isEmpty() ? 0 : rows.get(0).totalCount();
    return new Page(
        rows.stream().map(OutcomeAssessmentRepository.AssessmentRow::assessment).toList(),
        total,
        query.limit(),
        query.offset());
  }

  public Detail detail(UUID tenantId, UUID userId, UUID assessmentId) {
    Assessment assessment = requireAssessment(tenantId, userId, assessmentId);
    List<Evidence> evidence = call(() -> assessments.listEvidence(tenantId, userId, assessmentId));
    ParentContext parent = null;
    EvidenceComparison evidenceComparison = null;
    UUID parentAssessmentId = assessment.parentAssessmentId();
    if (parentAssessmentId != null) {
      Assessment parentAssessment = requireAssessment(tenantId, userId, parentAssessmentId);
      AssessmentVersion pinnedVersion =
          call(() -> assessments.listVersions(tenantId, userId, parentAssessmentId)).stream()
              .filter(
                  version ->
                      assessment.parentSubmissionVersion() != null
                          && version.submissionVersion() == assessment.parentSubmissionVersion())
              .findFirst()
              .orElse(null);
      OutcomeAssessmentData.Decision pinnedDecision =
          call(() -> assessments.listDecisions(tenantId, userId, parentAssessmentId, 500, 0))
              .stream()
              .map(OutcomeAssessmentRepository.DecisionRow::decision)
              .filter(
                  decision ->
                      assessment.parentSubmissionVersion() != null
                          && decision.submissionVersion() == assessment.parentSubmissionVersion())
              .findFirst()
              .orElse(null);
      parent = new ParentContext(parentAssessment, pinnedVersion, pinnedDecision);
      List<UUID> parentEvidence =
          pinnedVersion == null
              ? List.of()
              : streamEvidenceDocumentIds(pinnedVersion.evidenceRefs());
      List<UUID> currentEvidence = evidence.stream().map(Evidence::documentId).distinct().toList();
      evidenceComparison =
          new EvidenceComparison(
              parentEvidence,
              currentEvidence,
              currentEvidence.stream().filter(parentEvidence::contains).toList(),
              currentEvidence.stream().filter(id -> !parentEvidence.contains(id)).toList(),
              parentEvidence.stream().filter(id -> !currentEvidence.contains(id)).toList());
    }
    return new Detail(
        assessment,
        call(() -> assessments.listVersions(tenantId, userId, assessmentId)),
        call(() -> assessments.listDecisions(tenantId, userId, assessmentId, 500, 0)).stream()
            .map(OutcomeAssessmentRepository.DecisionRow::decision)
            .sorted(
                java.util.Comparator.comparingInt(
                    OutcomeAssessmentData.Decision::submissionVersion))
            .toList(),
        evidence,
        parent,
        evidenceComparison);
  }

  private static List<UUID> streamEvidenceDocumentIds(JsonNode evidenceRefs) {
    List<UUID> ids = new java.util.ArrayList<>();
    if (evidenceRefs != null && evidenceRefs.isArray()) {
      for (JsonNode ref : evidenceRefs) {
        String documentId = textOrNull(ref.get("documentId"));
        if (documentId != null) {
          UUID id = UUID.fromString(documentId);
          if (!ids.contains(id)) {
            ids.add(id);
          }
        }
      }
    }
    return List.copyOf(ids);
  }

  /** Whether a follow-up may start from this assessment, with specific explanations. */
  public FollowUpEligibility followUpEligibility(UUID tenantId, UUID userId, UUID assessmentId) {
    requireAssessment(tenantId, userId, assessmentId);
    return call(() -> assessments.followUpEligibility(tenantId, userId, assessmentId));
  }

  /**
   * The whole parent/child lineage tree containing this assessment, chronological and read-only,
   * with latest-submitted kept strictly distinct from latest-approved: a pending (submitted,
   * undecided) follow-up never becomes the latest approved conclusion and never invalidates the
   * earlier approval; drafts and withdrawn assessments are never approved conclusions.
   */
  public LineagePage lineage(UUID tenantId, UUID userId, UUID assessmentId, int limit, int offset) {
    requireAssessment(tenantId, userId, assessmentId);
    List<OutcomeAssessmentRepository.AssessmentRow> rows =
        call(() -> assessments.listLineage(tenantId, userId, assessmentId, limit, offset));
    List<Assessment> items =
        rows.stream().map(OutcomeAssessmentRepository.AssessmentRow::assessment).toList();
    long total = rows.isEmpty() ? 0 : rows.get(0).totalCount();
    List<Assessment> submitted =
        items.stream()
            .filter(item -> item.submittedAt() != null && !"WITHDRAWN".equals(item.status()))
            .toList();
    UUID latestSubmitted =
        submitted.stream()
            .max(java.util.Comparator.comparing(Assessment::submittedAt))
            .map(Assessment::id)
            .orElse(null);
    List<Assessment> approved =
        items.stream()
            .filter(item -> "APPROVED".equals(item.status()) && item.latestDecidedAt() != null)
            .sorted(java.util.Comparator.comparing(Assessment::latestDecidedAt))
            .toList();
    UUID latestApproved = approved.isEmpty() ? null : approved.get(approved.size() - 1).id();
    UUID previousApproved = approved.size() < 2 ? null : approved.get(approved.size() - 2).id();
    List<UUID> pending =
        items.stream()
            .filter(item -> "SUBMITTED".equals(item.status()))
            .map(Assessment::id)
            .toList();
    return new LineagePage(
        items, total, limit, offset, latestSubmitted, latestApproved, previousApproved, pending);
  }

  /**
   * Starts a follow-up draft from an eligible parent. Explicit initiation only: the trigger,
   * reason, and source records are the initiator's recorded justification, the parent context is
   * inherited exactly, no evidence is copied, and the parent record is untouched. Eligibility,
   * lineage acyclicity, and source existence are revalidated in the database.
   */
  public Detail createFollowUp(
      UUID tenantId,
      UUID userId,
      UUID parentAssessmentId,
      @Nullable String followUpTrigger,
      @Nullable String followUpReason,
      @Nullable JsonNode followUpSourceRefs,
      @Nullable JsonNode content) {
    if (parentAssessmentId == null) {
      throw ApiException.validation("parentAssessmentId is required");
    }
    if (followUpTrigger == null || !FOLLOW_UP_TRIGGERS.contains(followUpTrigger)) {
      throw ApiException.validation("followUpTrigger must be one of " + FOLLOW_UP_TRIGGERS);
    }
    if (followUpReason == null || followUpReason.isBlank()) {
      throw ApiException.validation(
          "a follow-up reason is required: state why this conclusion is being revisited");
    }
    if (followUpReason.trim().length() > 2000) {
      throw ApiException.validation("followUpReason must be at most 2000 characters");
    }
    JsonNode normalizedSourceRefs =
        normalizeFollowUpSourceRefs(followUpTrigger, followUpSourceRefs);
    JsonNode normalizedContent = normalizeContent(content, false, true);
    UUID assessmentId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  assessments.createFollowUp(
                      tenantId,
                      userId,
                      parentAssessmentId,
                      followUpTrigger,
                      followUpReason.trim(),
                      normalizedSourceRefs,
                      normalizedContent);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("parentAssessmentId", parentAssessmentId.toString());
              details.put("followUpTrigger", followUpTrigger);
              details.put("followUpReason", followUpReason.trim());
              details.put("causalAttribution", "NOT_ESTABLISHED");
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "OUTCOME_ASSESSMENT_FOLLOW_UP_CREATED",
                  "outcome_assessment",
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return detail(tenantId, userId, assessmentId);
  }

  private JsonNode normalizeFollowUpSourceRefs(
      String followUpTrigger, @Nullable JsonNode sourceRefs) {
    if (sourceRefs == null || sourceRefs.isNull()) {
      if (TRIGGERS_REQUIRING_SOURCES.contains(followUpTrigger)) {
        throw ApiException.validation(
            "this follow-up trigger must identify at least one source record");
      }
      return json.createArrayNode();
    }
    if (!sourceRefs.isArray() || sourceRefs.size() > 20) {
      throw ApiException.validation(
          "followUpSourceRefs must name at most 20 explicit source records");
    }
    if (TRIGGERS_REQUIRING_SOURCES.contains(followUpTrigger) && sourceRefs.isEmpty()) {
      throw ApiException.validation(
          "this follow-up trigger must identify at least one source record");
    }
    Set<String> seen = new HashSet<>();
    for (JsonNode ref : sourceRefs) {
      if (!ref.isObject()) {
        throw ApiException.validation(
            "each follow-up source reference must be a structured object");
      }
      for (String key : ref.propertyNames()) {
        if (!Set.of("type", "id", "label").contains(key)) {
          throw ApiException.validation("unknown follow-up source reference field: " + key);
        }
      }
      String type = textOrNull(ref.get("type"));
      if (type == null || !FOLLOW_UP_SOURCE_TYPES.contains(type)) {
        throw ApiException.validation(
            "follow-up source type must be one of " + FOLLOW_UP_SOURCE_TYPES);
      }
      boundedText(ref.get("label"), "follow-up source label", 500);
      if ("MANUAL_OBSERVATION".equals(type)) {
        if (textOrNull(ref.get("label")) == null) {
          throw ApiException.validation(
              "a manual-observation source reference needs a recorded label");
        }
      } else {
        String id = textOrNull(ref.get("id"));
        if (id == null) {
          throw ApiException.validation(
              "each follow-up source reference must name the explicit source record id");
        }
        try {
          UUID.fromString(id);
        } catch (IllegalArgumentException e) {
          throw ApiException.validation("follow-up source id must be an explicit record id");
        }
        if (!seen.add(type + ":" + id)) {
          throw ApiException.validation("follow-up source references must not repeat a record");
        }
      }
    }
    return sourceRefs.deepCopy();
  }

  /** Tenant-wide decision history for the Decisions workspace (read-only). */
  public DecisionPage decisionHistory(UUID tenantId, UUID userId, int limit, int offset) {
    List<OutcomeAssessmentRepository.DecisionRow> rows =
        call(() -> assessments.listDecisions(tenantId, userId, null, limit, offset));
    long total = rows.isEmpty() ? 0 : rows.get(0).totalCount();
    return new DecisionPage(
        rows.stream().map(OutcomeAssessmentRepository.DecisionRow::decision).toList(),
        total,
        limit,
        offset);
  }

  public Detail create(
      UUID tenantId,
      UUID userId,
      UUID packageId,
      UUID executionPlanId,
      String scopeType,
      JsonNode scopeRefs,
      @Nullable JsonNode content,
      @Nullable UUID supersedesAssessmentId) {
    if (packageId == null) {
      throw ApiException.validation("packageId is required");
    }
    if (executionPlanId == null) {
      throw ApiException.validation("executionPlanId is required");
    }
    requireScopeType(scopeType);
    JsonNode normalizedContent = normalizeContent(content, false, false);
    UUID assessmentId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  assessments.createAssessment(
                      tenantId,
                      userId,
                      packageId,
                      executionPlanId,
                      scopeType,
                      scopeRefs,
                      normalizedContent,
                      supersedesAssessmentId);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("packageId", packageId.toString());
              details.put("executionPlanId", executionPlanId.toString());
              details.put("scopeType", scopeType);
              details.put(
                  "supersedesAssessmentId",
                  supersedesAssessmentId == null ? null : supersedesAssessmentId.toString());
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "OUTCOME_ASSESSMENT_CREATED",
                  "outcome_assessment",
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return detail(tenantId, userId, assessmentId);
  }

  public Detail updateDraft(
      UUID tenantId,
      UUID userId,
      UUID assessmentId,
      int expectedVersion,
      String scopeType,
      JsonNode scopeRefs,
      @Nullable JsonNode content) {
    requireScopeType(scopeType);
    Assessment existing = requireAssessment(tenantId, userId, assessmentId);
    boolean followUp = existing.parentAssessmentId() != null;
    if (followUp
        && (!existing.scopeType().equals(scopeType) || !existing.scopeRefs().equals(scopeRefs))) {
      throw ApiException.validation(
          "a follow-up preserves the parent scope exactly; start a new assessment for a"
              + " different scope");
    }
    JsonNode normalizedContent = normalizeContent(content, false, followUp);
    inTransaction(
        tenantId,
        userId,
        () -> {
          assessments.updateDraft(
              tenantId,
              userId,
              assessmentId,
              expectedVersion,
              scopeType,
              scopeRefs,
              normalizedContent);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("scopeType", scopeType);
          audit.appendForTenant(
              tenantId,
              userId,
              "OUTCOME_ASSESSMENT_UPDATED",
              "outcome_assessment",
              assessmentId.toString(),
              detailsJson(details));
          return null;
        });
    return detail(tenantId, userId, assessmentId);
  }

  /**
   * Submits the draft. The full structured content and the conclusion-evidence minimums are
   * validated against the current evidence set first; the database revalidates eligibility, scope,
   * evidence availability, and the same minimums, then freezes the exact version atomically.
   */
  public Detail submit(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    Detail before = detail(tenantId, userId, assessmentId);
    normalizeContent(
        before.assessment().content(), true, before.assessment().parentAssessmentId() != null);
    requireEvidenceNotesMatchLinks(before);
    inTransaction(
        tenantId,
        userId,
        () -> {
          int submissionVersion =
              assessments.submit(tenantId, userId, assessmentId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("submissionVersion", submissionVersion);
          details.put("conclusion", before.assessment().conclusion());
          details.put("observedClassification", before.assessment().observedClassification());
          details.put("causalAttribution", "NOT_ESTABLISHED");
          audit.appendForTenant(
              tenantId,
              userId,
              "OUTCOME_ASSESSMENT_SUBMITTED",
              "outcome_assessment",
              assessmentId.toString(),
              detailsJson(details));
          return null;
        });
    return detail(tenantId, userId, assessmentId);
  }

  public Detail revise(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    inTransaction(
        tenantId,
        userId,
        () -> {
          assessments.revise(tenantId, userId, assessmentId, expectedVersion);
          audit.appendForTenant(
              tenantId,
              userId,
              "OUTCOME_ASSESSMENT_REVISED",
              "outcome_assessment",
              assessmentId.toString(),
              detailsJson(Map.of("reason", "corrected version required")));
          return null;
        });
    return detail(tenantId, userId, assessmentId);
  }

  public Detail withdraw(UUID tenantId, UUID userId, UUID assessmentId, int expectedVersion) {
    inTransaction(
        tenantId,
        userId,
        () -> {
          assessments.withdraw(tenantId, userId, assessmentId, expectedVersion);
          audit.appendForTenant(
              tenantId,
              userId,
              "OUTCOME_ASSESSMENT_WITHDRAWN",
              "outcome_assessment",
              assessmentId.toString(),
              detailsJson(Map.of()));
          return null;
        });
    return detail(tenantId, userId, assessmentId);
  }

  /**
   * Records the independent review decision. Review-time revalidation runs twice: the frozen
   * content's conclusion-evidence minimums are re-checked against the current evidence set here,
   * and the database recomputes the source fingerprint under the row lock. A stale attempt is
   * preserved in the audit trail and refused; nothing is silently approved on outdated sources.
   */
  public Detail decide(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID assessmentId,
      int submissionVersion,
      String decisionType,
      @Nullable String reason) {
    ReviewerRole.require(tenantRole);
    if (decisionType == null || !DECISION_TYPES.contains(decisionType)) {
      throw ApiException.validation("decisionType must be one of " + DECISION_TYPES);
    }
    if (!"APPROVED".equals(decisionType) && (reason == null || reason.isBlank())) {
      throw ApiException.validation("a reason is required to reject or request changes");
    }
    if (reason != null && reason.trim().length() > 2000) {
      throw ApiException.validation("reason must be at most 2000 characters");
    }
    Detail before = detail(tenantId, userId, assessmentId);
    if (userId.equals(before.assessment().submittedByUserId())
        || userId.equals(before.assessment().assessorUserId())) {
      throw ApiException.forbidden(
          "SELF_DECISION_NOT_ALLOWED",
          "self-decision is not allowed: the reviewer must not be the submitter");
    }
    AssessmentVersion frozen =
        before.versions().stream()
            .filter(version -> version.submissionVersion() == submissionVersion)
            .findFirst()
            .orElse(null);
    if (frozen != null && "SUBMITTED".equals(before.assessment().status())) {
      // Conclusion-evidence revalidation against the current evidence set.
      normalizeContent(frozen.content(), true, before.assessment().parentAssessmentId() != null);
      requireEvidenceNotesMatchLinks(before);
    }
    try {
      inTransaction(
          tenantId,
          userId,
          () -> {
            UUID decisionId =
                assessments.decide(
                    tenantId,
                    userId,
                    assessmentId,
                    submissionVersion,
                    decisionType,
                    reason == null ? null : reason.trim());
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("decisionId", decisionId.toString());
            details.put("decisionType", decisionType);
            details.put("submissionVersion", submissionVersion);
            details.put("conclusion", before.assessment().conclusion());
            details.put("reason", reason == null ? null : reason.trim());
            details.put("causalAttribution", "NOT_ESTABLISHED");
            audit.appendForTenant(
                tenantId,
                userId,
                "OUTCOME_ASSESSMENT_DECIDED",
                "outcome_assessment",
                assessmentId.toString(),
                detailsJson(details));
            return null;
          });
    } catch (ApiException e) {
      if ("STALE_ASSESSMENT".equals(e.code())) {
        // Preserve the refused attempt; the submitted version stands unchanged.
        inTransaction(
            tenantId,
            userId,
            () -> {
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("decisionType", decisionType);
              details.put("submissionVersion", submissionVersion);
              details.put("staleReason", e.getMessage());
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "OUTCOME_ASSESSMENT_DECISION_STALE_ATTEMPT",
                  "outcome_assessment",
                  assessmentId.toString(),
                  detailsJson(details));
              return null;
            });
      }
      throw e;
    }
    return detail(tenantId, userId, assessmentId);
  }

  // -- Structured content validation -------------------------------------------

  /**
   * Validates and normalizes the structured content. Drafts may be incomplete (structure, enums,
   * and bounds are always enforced; unknown keys — including any score-like field — are refused),
   * while submission additionally enforces completeness and the conclusion-evidence minimums.
   * Causal attribution other than NOT_ESTABLISHED is refused; the stored content never carries it
   * (the column does).
   */
  JsonNode normalizeContent(@Nullable JsonNode content, boolean forSubmit, boolean followUp) {
    if (content == null || content.isNull()) {
      if (forSubmit) {
        throw ApiException.validation("assessment content is required before submission");
      }
      return json.createObjectNode();
    }
    if (!content.isObject()) {
      throw ApiException.validation("assessment content must be a structured object");
    }
    ObjectNode normalized = ((ObjectNode) content).deepCopy();
    for (String key : normalized.propertyNames()) {
      if (!CONTENT_KEYS.contains(key)) {
        throw ApiException.validation("unknown assessment content field: " + key);
      }
    }
    JsonNode causal = normalized.get("causalAttribution");
    if (causal != null && !causal.isNull() && !"NOT_ESTABLISHED".equals(causal.asText())) {
      throw ApiException.validation(
          "causal attribution is always NOT_ESTABLISHED and cannot be set");
    }
    normalized.remove("causalAttribution");

    String observed = textOrNull(normalized.get("observedClassification"));
    if (observed != null && !OBSERVED_CLASSIFICATIONS.contains(observed)) {
      throw ApiException.validation(
          "observedClassification must be one of " + OBSERVED_CLASSIFICATIONS);
    }
    String conclusion = textOrNull(normalized.get("conclusion"));
    if (conclusion != null && !CONCLUSIONS.contains(conclusion)) {
      throw ApiException.validation("conclusion must be one of " + CONCLUSIONS);
    }
    boundedText(normalized.get("observedExplanation"), "observedExplanation", 5000);
    boundedText(normalized.get("conclusionExplanation"), "conclusionExplanation", 5000);
    boundedText(normalized.get("remainingGap"), "remainingGap", 2000);
    boundedText(normalized.get("limitationNote"), "limitationNote", 2000);

    SourceState baseline = validateSource(normalized.get("baseline"), "baseline");
    SourceState current = validateSource(normalized.get("current"), "current");
    JsonNode comparison = normalized.get("comparisonSupported");
    if (comparison != null && !comparison.isNull() && !comparison.isBoolean()) {
      throw ApiException.validation("comparisonSupported must be a boolean");
    }
    boolean comparisonSupported = comparison != null && comparison.asBoolean(false);
    if (comparisonSupported && !(baseline.available() && current.available())) {
      throw ApiException.validation(
          "a supported comparison requires an available baseline and an available current source");
    }

    Set<String> limitations = validateLimitations(normalized.get("limitations"));
    int evidenceNoteCount = validateEvidenceNotes(normalized.get("evidenceNotes"));
    validateComparison(normalized.get("comparison"), forSubmit, followUp);

    if (forSubmit) {
      requireSubmittable(
          observed,
          conclusion,
          normalized,
          baseline,
          current,
          comparisonSupported,
          limitations,
          evidenceNoteCount);
    }
    return normalized;
  }

  /**
   * The structured follow-up comparison: new information vs what changed, is unchanged, or remains
   * unknown, and why that justifies revisiting the conclusion. Human-written only — nothing is
   * auto-generated and a newer assessment is never automatically better. Required in full before a
   * follow-up submits; refused on a non-follow-up assessment.
   */
  private void validateComparison(
      @Nullable JsonNode comparison, boolean forSubmit, boolean followUp) {
    if (comparison == null || comparison.isNull()) {
      if (forSubmit && followUp) {
        throw ApiException.validation(
            "a follow-up submission requires the structured comparison: new information, what"
                + " changed / is unchanged / remains unknown, and why that justifies"
                + " reassessment");
      }
      return;
    }
    if (!followUp) {
      throw ApiException.validation(
          "the structured comparison belongs to a follow-up reassessment; start a follow-up"
              + " from the earlier assessment instead");
    }
    if (!comparison.isObject()) {
      throw ApiException.validation("comparison must be a structured object");
    }
    for (String key : comparison.propertyNames()) {
      if (!COMPARISON_KEYS.contains(key)) {
        throw ApiException.validation("unknown comparison field: " + key);
      }
    }
    for (String key : COMPARISON_KEYS) {
      boundedText(comparison.get(key), "comparison." + key, 2000);
    }
    if (forSubmit) {
      if (textOrNull(comparison.get("newInformation")) == null) {
        throw ApiException.validation(
            "the comparison must record the new information behind this follow-up");
      }
      if (textOrNull(comparison.get("justification")) == null) {
        throw ApiException.validation(
            "the comparison must record why the new information justifies reassessment");
      }
      if (textOrNull(comparison.get("changed")) == null
          && textOrNull(comparison.get("unchanged")) == null
          && textOrNull(comparison.get("unknown")) == null) {
        throw ApiException.validation(
            "the comparison must record what changed, what is unchanged, or what remains"
                + " unknown");
      }
    }
  }

  private record SourceState(boolean available, boolean present) {}

  private SourceState validateSource(@Nullable JsonNode source, String field) {
    if (source == null || source.isNull()) {
      return new SourceState(false, false);
    }
    if (!source.isObject()) {
      throw ApiException.validation(field + " must be a structured source object");
    }
    for (String key : source.propertyNames()) {
      if (!SOURCE_KEYS.contains(key)) {
        throw ApiException.validation("unknown " + field + " field: " + key);
      }
    }
    JsonNode availableNode = source.get("available");
    if (availableNode != null && !availableNode.isNull() && !availableNode.isBoolean()) {
      throw ApiException.validation(field + ".available must be a boolean");
    }
    boolean available = availableNode != null && availableNode.asBoolean(false);
    boundedText(source.get("description"), field + ".description", 2000);
    boundedText(source.get("sourceLabel"), field + ".sourceLabel", 500);
    String sourceType = textOrNull(source.get("sourceType"));
    if (sourceType != null && !SOURCE_TYPES.contains(sourceType)) {
      throw ApiException.validation(field + ".sourceType must be one of " + SOURCE_TYPES);
    }
    String sourceId = textOrNull(source.get("sourceId"));
    if (sourceId != null) {
      try {
        UUID.fromString(sourceId);
      } catch (IllegalArgumentException e) {
        throw ApiException.validation(field + ".sourceId must be an explicit record id");
      }
    }
    String observedDate = textOrNull(source.get("observedDate"));
    if (observedDate != null) {
      try {
        LocalDate date = LocalDate.parse(observedDate);
        if (date.isAfter(LocalDate.now())) {
          throw ApiException.validation(field + ".observedDate cannot be in the future");
        }
      } catch (DateTimeParseException e) {
        throw ApiException.validation(field + ".observedDate must be an ISO date");
      }
    }
    if (available) {
      if (textOrNull(source.get("description")) == null) {
        throw ApiException.validation(
            field + ".description is required when the source is available");
      }
      if (sourceType == null || "NONE".equals(sourceType)) {
        throw ApiException.validation(
            field + ".sourceType is required when the source is available");
      }
      if (TYPED_SOURCE_TYPES.contains(sourceType) && sourceId == null) {
        throw ApiException.validation(
            field + ".sourceId must name the explicit source record for " + sourceType);
      }
      if (observedDate == null) {
        throw ApiException.validation(
            field + ".observedDate is required when the source is available");
      }
    } else if (observedDate != null) {
      throw ApiException.validation(
          field
              + ".observedDate must be empty when the source is unavailable; dates are never invented");
    }
    return new SourceState(available, true);
  }

  private Set<String> validateLimitations(@Nullable JsonNode limitations) {
    Set<String> values = new HashSet<>();
    if (limitations == null || limitations.isNull()) {
      return values;
    }
    if (!limitations.isArray()) {
      throw ApiException.validation("limitations must be a list");
    }
    if (limitations.size() > LIMITATIONS.size()) {
      throw ApiException.validation("limitations must use the controlled vocabulary");
    }
    for (JsonNode item : limitations) {
      String value = item.isTextual() ? item.asText() : null;
      if (value == null || !LIMITATIONS.contains(value)) {
        throw ApiException.validation("limitations must be chosen from " + LIMITATIONS);
      }
      if (!values.add(value)) {
        throw ApiException.validation("limitations must not repeat " + value);
      }
    }
    return values;
  }

  private int validateEvidenceNotes(@Nullable JsonNode notes) {
    if (notes == null || notes.isNull()) {
      return 0;
    }
    if (!notes.isArray()) {
      throw ApiException.validation("evidenceNotes must be a list");
    }
    if (notes.size() > 50) {
      throw ApiException.validation("at most 50 evidence documents can be cited");
    }
    Set<String> seen = new HashSet<>();
    for (JsonNode note : notes) {
      if (!note.isObject()) {
        throw ApiException.validation("each evidence note must be a structured object");
      }
      for (String key : note.propertyNames()) {
        if (!Set.of("documentId", "source", "why").contains(key)) {
          throw ApiException.validation("unknown evidence note field: " + key);
        }
      }
      String documentId = textOrNull(note.get("documentId"));
      if (documentId == null) {
        throw ApiException.validation("each evidence note must name an existing documentId");
      }
      try {
        UUID.fromString(documentId);
      } catch (IllegalArgumentException e) {
        throw ApiException.validation("evidence documentId must be an explicit document id");
      }
      if (!seen.add(documentId)) {
        throw ApiException.validation("evidence notes must not repeat a document");
      }
      if (textOrNull(note.get("source")) == null) {
        throw ApiException.validation("each evidence note needs a recorded source");
      }
      if (textOrNull(note.get("why")) == null) {
        throw ApiException.validation("each evidence note needs a recorded reason (why)");
      }
      boundedText(note.get("source"), "evidence source", 500);
      boundedText(note.get("why"), "evidence why", 2000);
    }
    return notes.size();
  }

  /**
   * The conclusion-evidence minimums. Unsupported conclusions are refused with the specific missing
   * support — never silently downgraded; the assessor may choose INCONCLUSIVE or NOT_ASSESSED
   * instead.
   */
  private void requireSubmittable(
      @Nullable String observed,
      @Nullable String conclusion,
      ObjectNode content,
      SourceState baseline,
      SourceState current,
      boolean comparisonSupported,
      Set<String> limitations,
      int evidenceNoteCount) {
    if (observed == null) {
      throw ApiException.validation(
          "an observed outcome classification is required before submission");
    }
    if (textOrNull(content.get("observedExplanation")) == null) {
      throw ApiException.validation(
          "an observed outcome explanation is required before submission");
    }
    if (conclusion == null) {
      throw ApiException.validation(
          "a proposed effectiveness conclusion is required before submission");
    }
    if (textOrNull(content.get("conclusionExplanation")) == null) {
      throw ApiException.validation("a conclusion explanation is required before submission");
    }
    if (!baseline.present() || !current.present()) {
      throw ApiException.validation(
          "baseline and current sources must be recorded explicitly, including when unavailable");
    }
    if (!baseline.available() && !limitations.contains("MISSING_BASELINE")) {
      throw ApiException.validation(
          "an unavailable baseline must be recorded as the MISSING_BASELINE limitation");
    }
    if (!current.available() && !limitations.contains("MISSING_CURRENT")) {
      throw ApiException.validation(
          "an unavailable current source must be recorded as the MISSING_CURRENT limitation");
    }
    switch (conclusion) {
      case "EFFECTIVE", "PARTIALLY_EFFECTIVE" -> {
        if (!"POSITIVE_CHANGE_OBSERVED".equals(observed)) {
          throw ApiException.validation(
              "a positive conclusion requires a documented positive change observation; choose"
                  + " INCONCLUSIVE or NOT_ASSESSED if the change is not documented");
        }
        if (!baseline.available() || !current.available() || !comparisonSupported) {
          throw ApiException.validation(
              "a positive conclusion requires an available baseline, an available current source,"
                  + " and a supported comparison");
        }
        if (evidenceNoteCount < 1) {
          throw ApiException.validation(
              "a positive conclusion requires at least one available evidence document;"
                  + " instruction success alone is never effectiveness");
        }
        for (String blocking :
            List.of(
                "MISSING_BASELINE",
                "MISSING_CURRENT",
                "CONFLICTING_EVIDENCE",
                "INSUFFICIENT_EVIDENCE",
                "INSUFFICIENT_TIME")) {
          if (limitations.contains(blocking)) {
            throw ApiException.validation(
                "a positive conclusion cannot carry the " + blocking + " limitation");
          }
        }
        if ("PARTIALLY_EFFECTIVE".equals(conclusion)
            && textOrNull(content.get("remainingGap")) == null) {
          throw ApiException.validation(
              "PARTIALLY_EFFECTIVE requires the remaining gap to be recorded");
        }
      }
      case "NOT_EFFECTIVE" -> {
        if (!Set.of("NO_CHANGE_OBSERVED", "NEGATIVE_CHANGE_OBSERVED").contains(observed)) {
          throw ApiException.validation(
              "NOT_EFFECTIVE requires a no-change or negative-change observation");
        }
        if (!current.available() || evidenceNoteCount < 1) {
          throw ApiException.validation(
              "NOT_EFFECTIVE requires an available current source and at least one available"
                  + " evidence document");
        }
      }
      case "INCONCLUSIVE" -> {
        boolean grounded =
            Set.of("OUTCOME_UNCLEAR", "NOT_OBSERVED").contains(observed)
                || limitations.stream()
                    .anyMatch(
                        Set.of(
                                "INSUFFICIENT_EVIDENCE",
                                "CONFLICTING_EVIDENCE",
                                "MISSING_BASELINE",
                                "MISSING_CURRENT",
                                "INCOMPLETE_HISTORY",
                                "INSUFFICIENT_TIME")
                            ::contains);
        if (!grounded) {
          throw ApiException.validation(
              "INCONCLUSIVE requires an unclear/not-observed outcome or a recorded"
                  + " insufficiency limitation");
        }
      }
      case "NOT_ASSESSED" -> {
        if (!Set.of("NOT_OBSERVED", "OUTCOME_UNCLEAR").contains(observed)) {
          throw ApiException.validation(
              "NOT_ASSESSED requires the outcome to be recorded as not observed or unclear");
        }
      }
      default -> throw ApiException.validation("conclusion must be one of " + CONCLUSIONS);
    }
  }

  /** Evidence notes and active M3.12 links must name exactly the same available documents. */
  private void requireEvidenceNotesMatchLinks(Detail detail) {
    Set<UUID> noted = new HashSet<>();
    JsonNode notes = detail.assessment().content().get("evidenceNotes");
    if (notes != null && notes.isArray()) {
      for (JsonNode note : notes) {
        String documentId = textOrNull(note.get("documentId"));
        if (documentId != null) {
          noted.add(UUID.fromString(documentId));
        }
      }
    }
    Set<UUID> linked = new HashSet<>();
    for (Evidence evidence : detail.evidence()) {
      if (!evidence.available()) {
        throw ApiException.validation(
            "linked evidence " + evidence.fileName() + " is not available (document is not Ready)");
      }
      linked.add(evidence.documentId());
    }
    if (!noted.equals(linked)) {
      throw ApiException.validation(
          "evidence notes and actively linked evidence documents must match exactly; link the"
              + " cited documents or remove the notes");
    }
  }

  private static void requireScopeType(@Nullable String scopeType) {
    if (scopeType == null || !SCOPE_TYPES.contains(scopeType)) {
      throw ApiException.validation("scopeType must be one of " + SCOPE_TYPES);
    }
  }

  private static @Nullable String textOrNull(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isTextual()) {
      throw ApiException.validation("expected a text value");
    }
    String value = node.asText().trim();
    return value.isEmpty() ? null : value;
  }

  private static void boundedText(@Nullable JsonNode node, String field, int maxLength) {
    String value = textOrNull(node);
    if (value != null && value.length() > maxLength) {
      throw ApiException.validation(field + " must be at most " + maxLength + " characters");
    }
  }

  private Assessment requireAssessment(UUID tenantId, UUID userId, UUID assessmentId) {
    return call(() -> assessments.getAssessment(tenantId, userId, assessmentId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "OUTCOME_ASSESSMENT_NOT_FOUND",
                    "No outcome assessment " + assessmentId));
  }

  private String detailsJson(Map<String, Object> details) {
    return json.writeValueAsString(details);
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
      return transactions.execute(tx -> work.get());
    } catch (DataAccessException e) {
      throw translate(e);
    } finally {
      TenantContext.clear();
    }
  }

  /** Maps V30 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        if ("outcome_assessment_decisions_tenant_id_assessment_id_submission__key"
                .equals(constraint)
            || "outcome_assessment_decisions_assessment_id_submission_version_key"
                .equals(constraint)) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "DECISION_ALREADY_RECORDED",
              "a decision already exists for this submitted version");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("stale assessment")) {
          return new ApiException(HttpStatus.CONFLICT, "STALE_ASSESSMENT", message);
        }
        if (message.contains("stale version")) {
          return new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", message);
        }
        if (message.contains("not found in tenant")) {
          return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
        }
        if (message.contains("self-decision")) {
          return ApiException.forbidden("SELF_DECISION_NOT_ALLOWED", message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("tenant context mismatch")
            || message.contains("not an active member")
            || message.contains("only a manager")
            || message.contains("only the assessor")) {
          return ApiException.forbidden("FORBIDDEN", message);
        }
        if (!message.isBlank()) {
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
}
