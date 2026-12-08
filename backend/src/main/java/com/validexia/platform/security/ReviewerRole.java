package com.validexia.platform.security;

import com.validexia.platform.errors.ApiException;
import org.jspecify.annotations.Nullable;

/**
 * The reviewer role gate shared by the human decision surfaces (finding decisions, sensitive
 * agent-write approvals): only an owner or admin of the tenant may decide — the same role set the
 * M1 access module uses for grant confirm/reject. The role comes from {@link
 * RequestContext.Context#tenantRole()}, which the authentication filter populates from the verified
 * membership row; it is never caller-supplied. Fail-closed: an absent role is not a reviewer.
 */
public final class ReviewerRole {

  private ReviewerRole() {}

  public static boolean isReviewer(@Nullable String role) {
    return "owner".equals(role) || "admin".equals(role);
  }

  /** Throws 403 {@code REVIEWER_ROLE_REQUIRED} unless the role is owner or admin. */
  public static void require(@Nullable String role) {
    if (!isReviewer(role)) {
      throw ApiException.forbidden(
          "REVIEWER_ROLE_REQUIRED",
          "Deciding this requires an owner or admin role in this tenant.");
    }
  }
}
