package com.validexia.scenariodecisions.application;

import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Decision;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Detail;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.ListQuery;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Package;
import com.validexia.scenariodecisions.application.ScenarioDecisionData.Page;
import com.validexia.scenariodecisions.infrastructure.ScenarioDecisionRepository;
import com.validexia.scenariodecisions.infrastructure.ScenarioDecisionRepository.SummaryRow;
import com.validexia.simulator.application.ComparisonData.Comparison;
import com.validexia.simulator.application.SimulationService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Application layer for scenario decision packages (V28, M3.18). The API layer talks to this
 * service, never to the repository directly.
 *
 * <p>Boundary: a package is documented preparation plus evidence plus independent review around a
 * historical simulation snapshot. Creating, submitting, or approving a package creates and changes
 * nothing else — no remediation, risk acceptance, vendor or grant change, monitoring record, risk
 * event, finding, job, or external call. Proposed dispositions are proposals only.
 *
 * <p>Snapshot integrity: creation accepts only validated scenario definitions (type, target id,
 * materiality parameter) and recomputes the comparison server-side through the M3.17/M3.10 engine;
 * any browser-supplied comparison payload is outside the request contract and cannot become the
 * stored snapshot. The snapshot is bounded, labelled historical, and immutable from creation.
 *
 * <p>Role matrix (no new global roles; the existing reviewer gate governs decisions):
 *
 * <ul>
 *   <li>Any active member: read packages/evidence/decisions/versions; create a package from a
 *       validated comparison, assigning an eligible same-tenant owner and optional manager
 *       reviewer.
 *   <li>Package owner / creator / manager (owner or admin): edit the draft, link/unlink evidence
 *       while DRAFT (enforced in the database for every caller), submit, withdraw, revise after
 *       changes were requested. Owner/reviewer assignment changes are creator-or-manager only.
 *   <li>Manager only, never the submitter or package owner, and only the assigned reviewer when one
 *       is assigned: approve preparation, reject preparation, or request changes, always with a
 *       rationale. Self-decision is blocked here and in the database.
 * </ul>
 *
 * <p>Every consequential mutation and its audit append commit in one transaction, reusing the
 * existing audit hash chain. Audit details carry provenance (comparison, submitter, evidence,
 * reviewer, decision, rationale) and never present the snapshot as verified fact. Cross-tenant ids
 * are indistinguishable from missing ones (404).
 */
@Service
public class ScenarioDecisionService {

  private static final Set<String> STATUSES =
      Set.of("DRAFT", "SUBMITTED", "CHANGES_REQUESTED", "APPROVED", "REJECTED", "WITHDRAWN");
  private static final Set<String> DISPOSITIONS =
      Set.of(
          "MONITOR",
          "INVESTIGATE",
          "PREPARE_REMEDIATION",
          "CONSIDER_RISK_ACCEPTANCE",
          "NO_ACTION_PROPOSED",
          "OTHER");
  private static final Set<String> DECISION_TYPES =
      Set.of("APPROVE_PREPARATION", "REJECT_PREPARATION", "REQUEST_CHANGES");
  private static final String ENTITY_TYPE = "scenario_decision_package";

  private final ScenarioDecisionRepository packages;
  private final SimulationService simulator;
  private final AuditService audit;
  private final TransactionTemplate transactions;
  private final ScenarioSnapshot snapshots = new ScenarioSnapshot();
  private final ObjectMapper json = new ObjectMapper();

  public ScenarioDecisionService(
      ScenarioDecisionRepository packages,
      SimulationService simulator,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.packages = packages;
    this.simulator = simulator;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public Page listPackages(UUID tenantId, UUID userId, ListQuery query) {
    if (query.status() != null && !STATUSES.contains(query.status())) {
      throw ApiException.validation("status must be one of " + STATUSES);
    }
    List<SummaryRow> rows = call(() -> packages.listPackages(tenantId, userId, query));
    long total;
    if (!rows.isEmpty()) {
      total = rows.get(0).totalCount();
    } else if (query.offset() > 0) {
      List<SummaryRow> first =
          call(
              () ->
                  packages.listPackages(
                      tenantId,
                      userId,
                      new ListQuery(
                          query.status(),
                          query.ownerUserId(),
                          query.createdFrom(),
                          query.createdTo(),
                          1,
                          0)));
      total = first.isEmpty() ? 0 : first.get(0).totalCount();
    } else {
      total = 0;
    }
    return new Page(
        rows.stream().map(SummaryRow::summary).toList(), total, query.limit(), query.offset());
  }

  public Detail detail(UUID tenantId, UUID userId, UUID packageId) {
    Package decisionPackage = requirePackage(tenantId, userId, packageId);
    return new Detail(
        decisionPackage,
        call(() -> packages.listEvidence(tenantId, userId, packageId)),
        call(() -> packages.listDecisions(tenantId, userId, packageId, 500, 0)),
        call(() -> packages.listVersions(tenantId, userId, packageId)));
  }

  /** Tenant-wide decision history for the Decisions workspace (read-only). */
  public List<Decision> decisionHistory(UUID tenantId, UUID userId, int limit, int offset) {
    return call(() -> packages.listDecisions(tenantId, userId, null, limit, offset));
  }

  /**
   * Creates a DRAFT package. The comparison is recomputed here, server-side, from the validated
   * scenario definitions; the stored snapshot is built from that recomputation only. A scenario the
   * engine refuses is preserved as refused inside the snapshot.
   */
  public Detail createPackage(
      UUID tenantId,
      UUID userId,
      String title,
      @Nullable String description,
      @Nullable List<SimulationService.@Nullable ScenarioSelection> scenarios,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId) {
    requireTitle(title);
    requireLength("description", description, 5000);
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    Comparison comparison = simulator.compare(tenantId, userId, scenarios);
    ObjectNode snapshot = snapshots.build(comparison);
    String snapshotJson = json.writeValueAsString(snapshot);
    UUID packageId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id =
                  packages.createPackage(
                      tenantId,
                      userId,
                      title.trim(),
                      description,
                      snapshotJson,
                      comparison.generatedAt(),
                      ownerUserId,
                      reviewerUserId);
              Map<String, Object> details = new LinkedHashMap<>();
              details.put("title", title.trim());
              details.put("ownerUserId", ownerUserId.toString());
              details.put(
                  "reviewerUserId", reviewerUserId == null ? null : reviewerUserId.toString());
              details.put("comparisonId", comparison.comparisonId().toString());
              details.put("comparisonGeneratedAt", comparison.generatedAt().toString());
              details.put("scenarioCount", comparison.scenarioResults().size());
              details.put("refusedScenarioIds", comparison.completeness().refusedScenarioIds());
              details.put("comparisonComplete", comparison.completeness().complete());
              details.put("snapshotHistorical", true);
              details.put("snapshotIsVerifiedFact", false);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "SCENARIO_DECISION_PACKAGE_CREATED",
                  ENTITY_TYPE,
                  id.toString(),
                  detailsJson(details));
              return id;
            });
    return detail(tenantId, userId, packageId);
  }

  /**
   * Full-replace draft patch (optimistic concurrency). There is no status or snapshot field: the
   * lifecycle moves only through submit/withdraw/revise/decide, and the snapshot never changes.
   */
  public Detail updateDraft(
      UUID tenantId,
      UUID userId,
      UUID packageId,
      int expectedVersion,
      String title,
      @Nullable String description,
      UUID ownerUserId,
      @Nullable UUID reviewerUserId,
      @Nullable String proposedDisposition,
      @Nullable String summary,
      @Nullable String observations,
      boolean limitationsAcknowledged,
      @Nullable String nextSteps,
      @Nullable String rationale) {
    requireTitle(title);
    requireLength("description", description, 5000);
    requireLength("summary", summary, 5000);
    requireLength("observations", observations, 10000);
    requireLength("nextSteps", nextSteps, 5000);
    requireLength("rationale", rationale, 10000);
    if (ownerUserId == null) {
      throw ApiException.validation("ownerUserId is required");
    }
    if (proposedDisposition != null && !DISPOSITIONS.contains(proposedDisposition)) {
      throw ApiException.validation("proposedDisposition must be one of " + DISPOSITIONS);
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Package before = requirePackage(tenantId, userId, packageId);
          boolean changed =
              packages.updateDraft(
                  tenantId,
                  userId,
                  packageId,
                  expectedVersion,
                  title.trim(),
                  description,
                  ownerUserId,
                  reviewerUserId,
                  proposedDisposition,
                  summary,
                  observations,
                  limitationsAcknowledged,
                  nextSteps,
                  rationale);
          if (changed) {
            Package after = requirePackage(tenantId, userId, packageId);
            if (!before.ownerUserId().equals(after.ownerUserId())
                || !Objects.equals(before.reviewerUserId(), after.reviewerUserId())) {
              Map<String, Object> assignment = new LinkedHashMap<>();
              assignment.put("previousOwnerUserId", before.ownerUserId().toString());
              assignment.put("newOwnerUserId", after.ownerUserId().toString());
              assignment.put(
                  "previousReviewerUserId",
                  before.reviewerUserId() == null ? null : before.reviewerUserId().toString());
              assignment.put(
                  "newReviewerUserId",
                  after.reviewerUserId() == null ? null : after.reviewerUserId().toString());
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "SCENARIO_DECISION_PACKAGE_OWNER_REVIEWER_ASSIGNED",
                  ENTITY_TYPE,
                  packageId.toString(),
                  detailsJson(assignment));
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("previousTitle", before.title());
            details.put("newTitle", after.title());
            details.put("proposedDisposition", after.proposedDisposition());
            details.put("limitationsAcknowledged", after.limitationsAcknowledged());
            details.put(
                "descriptionChanged", !Objects.equals(before.description(), after.description()));
            details.put("summaryChanged", !Objects.equals(before.summary(), after.summary()));
            details.put(
                "observationsChanged",
                !Objects.equals(before.observations(), after.observations()));
            details.put("nextStepsChanged", !Objects.equals(before.nextSteps(), after.nextSteps()));
            details.put("rationaleChanged", !Objects.equals(before.rationale(), after.rationale()));
            audit.appendForTenant(
                tenantId,
                userId,
                "SCENARIO_DECISION_PACKAGE_DRAFT_UPDATED",
                ENTITY_TYPE,
                packageId.toString(),
                detailsJson(details));
          }
          return detail(tenantId, userId, packageId);
        });
  }

  /** Links a Ready same-tenant document as evidence. Draft only; never a verification claim. */
  public Detail linkEvidence(UUID tenantId, UUID userId, UUID packageId, UUID documentId) {
    if (documentId == null) {
      throw ApiException.validation("documentId is required");
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          requirePackage(tenantId, userId, packageId);
          UUID linkId = packages.linkEvidence(tenantId, userId, packageId, documentId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("linkId", linkId.toString());
          details.put("documentId", documentId.toString());
          details.put("targetType", "SCENARIO_DECISION_PACKAGE");
          details.put("evidenceIsVerification", false);
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_DECISION_PACKAGE_EVIDENCE_LINKED",
              ENTITY_TYPE,
              packageId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, packageId);
        });
  }

  /** Unlinks one evidence link (draft only). The document and history are preserved. */
  public Detail unlinkEvidence(UUID tenantId, UUID userId, UUID packageId, UUID linkId) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          requirePackage(tenantId, userId, packageId);
          boolean belongs =
              packages.listEvidence(tenantId, userId, packageId).stream()
                  .anyMatch(evidence -> evidence.linkId().equals(linkId));
          if (!belongs) {
            throw new ApiException(
                HttpStatus.NOT_FOUND, "EVIDENCE_LINK_NOT_FOUND", "No evidence link " + linkId);
          }
          boolean unlinked = packages.unlinkEvidence(tenantId, userId, linkId);
          if (unlinked) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("linkId", linkId.toString());
            audit.appendForTenant(
                tenantId,
                userId,
                "SCENARIO_DECISION_PACKAGE_EVIDENCE_UNLINKED",
                ENTITY_TYPE,
                packageId.toString(),
                detailsJson(details));
          }
          return detail(tenantId, userId, packageId);
        });
  }

  /**
   * Submits for independent review: the stored snapshot is re-validated, then the database freezes
   * the content and evidence set into a submission version. Submitter and timestamp are
   * server-derived.
   */
  public Detail submit(UUID tenantId, UUID userId, UUID packageId, int expectedVersion) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Package before = requirePackage(tenantId, userId, packageId);
          snapshots.validate(before.comparisonSnapshot());
          int submissionVersion =
              packages.submitPackage(tenantId, userId, packageId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("submissionVersion", submissionVersion);
          details.put("proposedDisposition", before.proposedDisposition());
          details.put("evidenceCount", before.evidenceCount());
          details.put(
              "reviewerUserId",
              before.reviewerUserId() == null ? null : before.reviewerUserId().toString());
          details.put("comparisonGeneratedAt", before.comparisonGeneratedAt().toString());
          details.put("snapshotHistorical", true);
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_DECISION_PACKAGE_SUBMITTED",
              ENTITY_TYPE,
              packageId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, packageId);
        });
  }

  public Detail withdraw(
      UUID tenantId, UUID userId, UUID packageId, int expectedVersion, @Nullable String reason) {
    requireLength("reason", reason, 2000);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Package before = requirePackage(tenantId, userId, packageId);
          packages.withdrawPackage(tenantId, userId, packageId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", before.status());
          details.put("submissionVersion", before.submissionVersion());
          details.put("reason", reason);
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_DECISION_PACKAGE_WITHDRAWN",
              ENTITY_TYPE,
              packageId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, packageId);
        });
  }

  /** Returns a changes-requested package to DRAFT for revision and resubmission. */
  public Detail revise(UUID tenantId, UUID userId, UUID packageId, int expectedVersion) {
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Package before = requirePackage(tenantId, userId, packageId);
          packages.revisePackage(tenantId, userId, packageId, expectedVersion);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("previousStatus", before.status());
          details.put("submissionVersion", before.submissionVersion());
          audit.appendForTenant(
              tenantId,
              userId,
              "SCENARIO_DECISION_PACKAGE_RETURNED_TO_DRAFT",
              ENTITY_TYPE,
              packageId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, packageId);
        });
  }

  /**
   * Records one independent-review decision. The decider is always the authenticated actor; any
   * client-supplied decider field is not part of the request contract. Decision row, status change,
   * and audit append commit atomically. Approving preparation authorizes no execution.
   */
  public Detail decide(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      UUID packageId,
      int expectedVersion,
      String decisionType,
      String reason) {
    ReviewerRole.require(tenantRole);
    if (decisionType == null || !DECISION_TYPES.contains(decisionType)) {
      throw ApiException.validation("decisionType must be one of " + DECISION_TYPES);
    }
    if (reason == null || reason.isBlank()) {
      throw ApiException.validation("a reason is required for every decision");
    }
    requireLength("reason", reason, 2000);
    return inTransaction(
        tenantId,
        userId,
        () -> {
          Package before = requirePackage(tenantId, userId, packageId);
          UUID decisionId =
              packages.decidePackage(
                  tenantId, userId, packageId, expectedVersion, decisionType, reason.trim());
          Package after = requirePackage(tenantId, userId, packageId);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("decisionId", decisionId.toString());
          details.put("decisionType", decisionType);
          details.put("reason", reason.trim());
          details.put("submissionVersion", before.submissionVersion());
          details.put("previousStatus", before.status());
          details.put("newStatus", after.status());
          details.put("proposedDisposition", before.proposedDisposition());
          details.put("approvalIsExecutionAuthorization", false);
          audit.appendForTenant(
              tenantId,
              userId,
              decisionAuditAction(decisionType),
              ENTITY_TYPE,
              packageId.toString(),
              detailsJson(details));
          return detail(tenantId, userId, packageId);
        });
  }

  private static String decisionAuditAction(String decisionType) {
    return switch (decisionType) {
      case "APPROVE_PREPARATION" -> "SCENARIO_DECISION_PACKAGE_APPROVED";
      case "REJECT_PREPARATION" -> "SCENARIO_DECISION_PACKAGE_REJECTED";
      default -> "SCENARIO_DECISION_PACKAGE_CHANGES_REQUESTED";
    };
  }

  private Package requirePackage(UUID tenantId, UUID userId, UUID packageId) {
    return call(() -> packages.getPackage(tenantId, userId, packageId))
        .orElseThrow(
            () ->
                new ApiException(
                    HttpStatus.NOT_FOUND,
                    "SCENARIO_DECISION_PACKAGE_NOT_FOUND",
                    "No scenario decision package " + packageId));
  }

  private static void requireTitle(@Nullable String title) {
    if (title == null || title.isBlank()) {
      throw ApiException.validation("title is required");
    }
    if (title.trim().length() > 300) {
      throw ApiException.validation("title must be at most 300 characters");
    }
  }

  private static void requireLength(String field, @Nullable String value, int max) {
    if (value != null && value.length() > max) {
      throw ApiException.validation(field + " must be at most " + max + " characters");
    }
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

  /** Maps V28 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        if ("document_evidence_links_active_link_key".equals(constraint)) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "EVIDENCE_ALREADY_LINKED",
              "evidence is already linked to this record");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already linked")) {
          return new ApiException(HttpStatus.CONFLICT, "EVIDENCE_ALREADY_LINKED", message);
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
            || message.contains("actor is not an active member")
            || message.contains("only the package owner")
            || message.contains("only the package creator")
            || message.contains("only the assigned reviewer")
            || message.contains("deciding requires")) {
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
