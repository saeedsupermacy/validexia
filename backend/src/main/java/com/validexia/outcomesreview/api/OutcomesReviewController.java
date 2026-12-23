package com.validexia.outcomesreview.api;

import com.validexia.outcomesreview.application.OutcomesReviewData;
import com.validexia.outcomesreview.application.OutcomesReviewService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Execution outcomes and effectiveness review endpoints (M3.20). Read-only: every endpoint is a GET
 * over a derived projection of existing records, scoped to the caller's per-request tenant ({@code
 * X-Tenant-Id}, verified by the authentication filter); cross-tenant ids return the same 404 as
 * missing ones. There is no execute, authorize, change, close, accept, decide, upload, or unlink
 * operation here — those stay in their existing workflows, which the review only navigates to.
 *
 * <p>Execution outcome, operational outcome, effectiveness evidence, and causal attribution are
 * reported separately and never interchanged: a completed action is not a resolved finding, a
 * closed review is not decreased risk, and attached evidence is not proof an outcome occurred.
 */
@RestController
@RequestMapping("/api/v1/outcome-reviews")
public class OutcomesReviewController {

  private final OutcomesReviewService reviews;

  public OutcomesReviewController(OutcomesReviewService reviews) {
    this.reviews = reviews;
  }

  /**
   * The review Capability Matrix, including honest unsupported areas that are never manufactured.
   */
  @GetMapping("/capabilities")
  public List<OutcomesReviewData.Capability> capabilities() {
    RequestContext.Context context = RequestContext.require();
    requireTenant(context);
    return reviews.capabilities();
  }

  /**
   * Overview for one package: decision context with the exact approved version, execution summary,
   * outstanding items, effectiveness and causal attribution, coverage, and limitations.
   */
  @GetMapping("/packages/{packageId}/overview")
  public OutcomesReviewData.Overview overview(@PathVariable UUID packageId) {
    RequestContext.Context context = RequestContext.require();
    return reviews.overview(requireTenant(context), context.userId(), packageId);
  }

  /**
   * Full review for one package: decision context, execution summary, per-instruction
   * reconciliation, remediation and monitoring follow-through in actual states, evidence metadata,
   * outstanding items, effectiveness, coverage, and limitations. Bounded sections report their
   * incompleteness explicitly in coverage.
   */
  @GetMapping("/packages/{packageId}")
  public OutcomesReviewData.Review review(@PathVariable UUID packageId) {
    RequestContext.Context context = RequestContext.require();
    return reviews.review(requireTenant(context), context.userId(), packageId);
  }

  /** Bounded page of instruction reconciliation for one package. */
  @GetMapping("/packages/{packageId}/instructions")
  public OutcomesReviewData.InstructionPage instructions(
      @PathVariable UUID packageId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return reviews.instructions(
        requireTenant(context), context.userId(), packageId, boundedLimit, boundedOffset);
  }

  /** Bounded page of append-only execution history for one plan of the package. */
  @GetMapping("/packages/{packageId}/history")
  public OutcomesReviewData.HistoryPage history(
      @PathVariable UUID packageId,
      @RequestParam(value = "planId") UUID planId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    int boundedLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 500);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    return reviews.history(
        requireTenant(context), context.userId(), packageId, planId, boundedLimit, boundedOffset);
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for outcome review endpoints");
    }
    return context.tenantId();
  }
}
