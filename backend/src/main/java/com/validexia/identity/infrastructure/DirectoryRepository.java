package com.validexia.identity.infrastructure;

import java.sql.PreparedStatement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.stereotype.Repository;

/**
 * The application's only door to the identity directory. Every method calls a SECURITY DEFINER
 * function from migrations V1/V3; the application role holds no direct grants on the underlying
 * tables (M02-1 v2.6 §1/§5). Lookups are keyed by the verified token subject, never by
 * client-supplied identifiers.
 */
@Repository
public class DirectoryRepository {

  public record DirectoryUser(
      UUID userId,
      String status,
      boolean banned,
      boolean locked,
      boolean deprovisioned,
      @Nullable Instant tokensValidAfter) {}

  public record MembershipView(
      UUID tenantId,
      String tenantName,
      String role,
      String status,
      String tenantStatus,
      boolean deletionPending) {}

  /** Result of the V37 bootstrap function; {@code created} false means idempotent replay. */
  public record BootstrapView(
      UUID tenantId, String tenantName, String tenantStatus, String role, boolean created) {}

  private final JdbcTemplate jdbc;

  public DirectoryRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<DirectoryUser> findUser(String subject) {
    List<DirectoryUser> rows =
        jdbc.query(
            "SELECT user_id, status, banned, locked, deprovisioned, tokens_valid_after"
                + " FROM public.find_user_by_subject(?)",
            (rs, rowNum) ->
                new DirectoryUser(
                    rs.getObject("user_id", UUID.class),
                    rs.getString("status"),
                    rs.getBoolean("banned"),
                    rs.getBoolean("locked"),
                    rs.getBoolean("deprovisioned"),
                    Optional.ofNullable(rs.getObject("tokens_valid_after", OffsetDateTime.class))
                        .map(OffsetDateTime::toInstant)
                        .orElse(null)),
            subject);
    return rows.stream().findFirst();
  }

  public List<MembershipView> listMemberships(String subject) {
    return jdbc.query(
        "SELECT tenant_id, tenant_name, role, membership_status, tenant_status, deletion_pending"
            + " FROM public.list_memberships(?)",
        (rs, rowNum) ->
            new MembershipView(
                rs.getObject("tenant_id", UUID.class),
                rs.getString("tenant_name"),
                rs.getString("role"),
                rs.getString("membership_status"),
                rs.getString("tenant_status"),
                rs.getBoolean("deletion_pending")),
        subject);
  }

  /**
   * Atomically creates the subject's one bootstrap tenant + owner membership (V37), or returns the
   * existing bootstrap tenant on replay. The tenant id is caller-generated so the service can
   * establish tenant transaction context before the transaction begins (audit atomicity).
   */
  public BootstrapView bootstrapTenant(String subject, String name, UUID tenantId) {
    List<BootstrapView> rows =
        jdbc.query(
            "SELECT tenant_id, tenant_name, tenant_status, membership_role, created"
                + " FROM public.bootstrap_tenant(?, ?, ?)",
            (rs, rowNum) ->
                new BootstrapView(
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("tenant_name"),
                    rs.getString("tenant_status"),
                    rs.getString("membership_role"),
                    rs.getBoolean("created")),
            subject,
            name,
            tenantId);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("bootstrap_tenant returned no row"));
  }

  /**
   * One tenant member invitation row (V38). {@code state} is derived in the database so a pending
   * row past expiry reads EXPIRED. {@code supersededExpiredId} / {@code transitionedTo} tell the
   * service which audit event(s) the transition requires; they are not API fields.
   */
  public record InvitationView(
      UUID invitationId,
      UUID tenantId,
      String inviteeSubject,
      String role,
      String state,
      Instant createdAt,
      Instant expiresAt,
      @Nullable UUID supersededExpiredId,
      @Nullable String transitionedTo) {}

  /** Result of the V38 accept function; {@code newlyCreated} false means membership pre-existed. */
  public record AcceptView(
      UUID invitationId, UUID tenantId, String membershipRole, boolean newlyCreated) {}

  private static InvitationView mapInvitation(java.sql.ResultSet rs, boolean withSuperseded)
      throws java.sql.SQLException {
    return new InvitationView(
        rs.getObject("invitation_id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("invitee_subject"),
        rs.getString("invitation_role"),
        rs.getString("invitation_state"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
        withSuperseded ? rs.getObject("superseded_expired_id", UUID.class) : null,
        null);
  }

  /** Creates a member invitation; the database enforces active-owner and lifecycle rules. */
  public InvitationView createInvitation(
      String actorSubject, UUID tenantId, String inviteeSubject) {
    List<InvitationView> rows =
        jdbc.query(
            "SELECT invitation_id, tenant_id, invitee_subject, invitation_role, invitation_state,"
                + " created_at, expires_at, superseded_expired_id"
                + " FROM public.create_tenant_member_invitation(?, ?, ?)",
            (rs, rowNum) -> mapInvitation(rs, true),
            actorSubject,
            tenantId,
            inviteeSubject);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("create invitation returned no row"));
  }

  /** Lists a tenant's invitations; owner-only is enforced in the database function. */
  public List<InvitationView> listInvitations(String actorSubject, UUID tenantId) {
    return jdbc.query(
        "SELECT invitation_id, tenant_id, invitee_subject, invitation_role, invitation_state,"
            + " created_at, expires_at FROM public.list_tenant_member_invitations(?, ?)",
        (rs, rowNum) -> mapInvitation(rs, false),
        actorSubject,
        tenantId);
  }

  /** Revokes (or expires, if past expiry) a pending invitation; owner-only in the database. */
  public InvitationView revokeInvitation(String actorSubject, UUID tenantId, UUID invitationId) {
    List<InvitationView> rows =
        jdbc.query(
            "SELECT invitation_id, tenant_id, invitee_subject, invitation_role, invitation_state,"
                + " created_at, expires_at, transitioned_to"
                + " FROM public.revoke_tenant_member_invitation(?, ?, ?)",
            (rs, rowNum) -> {
              InvitationView base = mapInvitation(rs, false);
              return new InvitationView(
                  base.invitationId(),
                  base.tenantId(),
                  base.inviteeSubject(),
                  base.role(),
                  base.state(),
                  base.createdAt(),
                  base.expiresAt(),
                  null,
                  rs.getString("transitioned_to"));
            },
            actorSubject,
            tenantId,
            invitationId);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("revoke invitation returned no row"));
  }

  /**
   * Resolves an invitation's tenant for the exact invited subject only (empty for anyone else), so
   * the service can establish tenant context before the accept transaction.
   */
  public Optional<UUID> resolveInvitationTenant(String subject, UUID invitationId) {
    List<UUID> rows =
        jdbc.query(
            "SELECT public.resolve_tenant_member_invitation(?, ?) AS tenant_id",
            (rs, rowNum) -> rs.getObject("tenant_id", UUID.class),
            subject,
            invitationId);
    return rows.stream().filter(java.util.Objects::nonNull).findFirst();
  }

  /** Accepts an invitation as the exact authenticated subject; database-enforced lifecycle. */
  public AcceptView acceptInvitation(String subject, UUID invitationId) {
    List<AcceptView> rows =
        jdbc.query(
            "SELECT invitation_id, tenant_id, membership_role, newly_created"
                + " FROM public.accept_tenant_member_invitation(?, ?)",
            (rs, rowNum) ->
                new AcceptView(
                    rs.getObject("invitation_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("membership_role"),
                    rs.getBoolean("newly_created")),
            subject,
            invitationId);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("accept invitation returned no row"));
  }

  /**
   * One tenant membership row for owner administration (V39). Minimal directory exposure: ids,
   * subject, role, status, joined time — never email or profile data.
   */
  public record MemberView(
      UUID membershipId,
      UUID userId,
      String subject,
      String role,
      String status,
      Instant joinedAt,
      boolean self,
      boolean bootstrapOwner) {}

  /** Result of a V39 role/status mutation; {@code changed} false means idempotent no-op. */
  public record MemberChangeView(
      UUID membershipId,
      UUID userId,
      String subject,
      String previousRole,
      String role,
      String previousStatus,
      String status,
      boolean changed) {}

  /** Result of a V39 removal: previous state plus pending invitations revoked with it. */
  public record MemberRemovalView(
      UUID membershipId,
      UUID userId,
      String subject,
      String previousRole,
      String previousStatus,
      int revokedPendingInvitations) {}

  /** Lists a tenant's members; active-owner-only is enforced in the database function. */
  public List<MemberView> listMembers(String actorSubject, UUID tenantId) {
    return jdbc.query(
        "SELECT membership_id, user_id, subject, membership_role, membership_status, joined_at,"
            + " is_self, is_bootstrap_owner FROM public.list_tenant_members(?, ?)",
        (rs, rowNum) ->
            new MemberView(
                rs.getObject("membership_id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getString("subject"),
                rs.getString("membership_role"),
                rs.getString("membership_status"),
                rs.getObject("joined_at", OffsetDateTime.class).toInstant(),
                rs.getBoolean("is_self"),
                rs.getBoolean("is_bootstrap_owner")),
        actorSubject,
        tenantId);
  }

  /** Changes a member's role; self/last-owner safeguards are enforced in the database. */
  public MemberChangeView changeMemberRole(
      String actorSubject, UUID tenantId, UUID membershipId, String newRole) {
    List<MemberChangeView> rows =
        jdbc.query(
            "SELECT membership_id, user_id, subject, previous_role, membership_role,"
                + " membership_status, changed"
                + " FROM public.change_tenant_member_role(?, ?, ?, ?)",
            (rs, rowNum) ->
                new MemberChangeView(
                    rs.getObject("membership_id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    rs.getString("subject"),
                    rs.getString("previous_role"),
                    rs.getString("membership_role"),
                    rs.getString("membership_status"),
                    rs.getString("membership_status"),
                    rs.getBoolean("changed")),
            actorSubject,
            tenantId,
            membershipId,
            newRole);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("change member role returned no row"));
  }

  /** Suspends or reactivates a member; safeguards are enforced in the database. */
  public MemberChangeView setMemberStatus(
      String actorSubject, UUID tenantId, UUID membershipId, String newStatus) {
    List<MemberChangeView> rows =
        jdbc.query(
            "SELECT membership_id, user_id, subject, membership_role, previous_status,"
                + " membership_status, changed"
                + " FROM public.set_tenant_member_status(?, ?, ?, ?)",
            (rs, rowNum) ->
                new MemberChangeView(
                    rs.getObject("membership_id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    rs.getString("subject"),
                    rs.getString("membership_role"),
                    rs.getString("membership_role"),
                    rs.getString("previous_status"),
                    rs.getString("membership_status"),
                    rs.getBoolean("changed")),
            actorSubject,
            tenantId,
            membershipId,
            newStatus);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("set member status returned no row"));
  }

  /** Removes a membership; pending invitations for the subject are revoked with it (V39). */
  public MemberRemovalView removeMember(String actorSubject, UUID tenantId, UUID membershipId) {
    List<MemberRemovalView> rows =
        jdbc.query(
            "SELECT membership_id, user_id, subject, previous_role, previous_status,"
                + " revoked_pending_invitations FROM public.remove_tenant_member(?, ?, ?)",
            (rs, rowNum) ->
                new MemberRemovalView(
                    rs.getObject("membership_id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    rs.getString("subject"),
                    rs.getString("previous_role"),
                    rs.getString("previous_status"),
                    rs.getInt("revoked_pending_invitations")),
            actorSubject,
            tenantId,
            membershipId);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("remove member returned no row"));
  }

  /** Idempotent lazy provisioning. Never modifies status or flags. */
  public UUID provisionUser(String subject, @Nullable String email, @Nullable String displayName) {
    return jdbc.queryForObject(
        "SELECT public.provision_user(?, ?, ?)", UUID.class, subject, email, displayName);
  }

  public void syncUserProfile(
      String subject, @Nullable String email, @Nullable String displayName, Instant eventTs) {
    callVoid(
        "SELECT public.sync_user_profile(?, ?, ?, ?)",
        ps -> {
          ps.setString(1, subject);
          setNullableString(ps, 2, email);
          setNullableString(ps, 3, displayName);
          ps.setObject(4, toOffset(eventTs));
        });
  }

  /** Unified lifecycle applier. A null component means "this event says nothing about it". */
  public void applyLifecycle(
      String subject,
      @Nullable String status,
      @Nullable Boolean banned,
      @Nullable Boolean locked,
      @Nullable Boolean deprovisioned,
      Instant eventTs) {
    callVoid(
        "SELECT public.apply_user_lifecycle(?, ?, ?, ?, ?, ?)",
        ps -> {
          ps.setString(1, subject);
          setNullableString(ps, 2, status);
          setNullableBoolean(ps, 3, banned);
          setNullableBoolean(ps, 4, locked);
          setNullableBoolean(ps, 5, deprovisioned);
          ps.setObject(6, toOffset(eventTs));
        });
  }

  /** Snapshot applier for the JIT resync: same flag rules, never touches status. */
  public void applyLifecycleSnapshot(
      String subject, boolean banned, boolean locked, boolean deprovisioned, Instant updatedAt) {
    callVoid(
        "SELECT public.apply_user_lifecycle_snapshot(?, ?, ?, ?, ?)",
        ps -> {
          ps.setString(1, subject);
          ps.setBoolean(2, banned);
          ps.setBoolean(3, locked);
          ps.setBoolean(4, deprovisioned);
          ps.setObject(5, toOffset(updatedAt));
        });
  }

  public void mergeUsers(String survivingSubject, String deletedSubject, Instant eventTs) {
    callVoid(
        "SELECT public.merge_users(?, ?, ?)",
        ps -> {
          ps.setString(1, survivingSubject);
          ps.setString(2, deletedSubject);
          ps.setObject(3, toOffset(eventTs));
        });
  }

  /** Atomic 60-second resync claim (one conditional UPDATE in the database). */
  public boolean claimResync(String subject) {
    Boolean claimed = jdbc.queryForObject("SELECT public.claim_resync(?)", Boolean.class, subject);
    return Boolean.TRUE.equals(claimed);
  }

  public void recordSessionRevocation(String sid, String subject, Instant expiresAt) {
    callVoid(
        "SELECT public.record_session_revocation(?, ?, ?)",
        ps -> {
          ps.setString(1, sid);
          ps.setString(2, subject);
          ps.setObject(3, toOffset(expiresAt));
        });
  }

  public boolean isSessionRevoked(String sid) {
    Boolean revoked =
        jdbc.queryForObject("SELECT public.check_session_revoked(?)", Boolean.class, sid);
    return Boolean.TRUE.equals(revoked);
  }

  public enum WebhookRecordResult {
    FIRST,
    DUPLICATE,
    CONFLICT
  }

  /**
   * Insert-first webhook idempotency (M3.55): FIRST only for the first delivery; DUPLICATE for a
   * byte-identical redelivery; CONFLICT when the event id was reused with a different type or
   * payload digest.
   */
  public WebhookRecordResult recordWebhookEvent(
      String svixId, String eventType, String payloadSha256, Instant svixTimestamp) {
    String result =
        jdbc.queryForObject(
            "SELECT public.record_webhook_event(?, ?, ?, ?)",
            String.class,
            svixId,
            eventType,
            payloadSha256,
            toOffset(svixTimestamp));
    return switch (result == null ? "" : result) {
      case "first" -> WebhookRecordResult.FIRST;
      case "duplicate" -> WebhookRecordResult.DUPLICATE;
      case "conflict" -> WebhookRecordResult.CONFLICT;
      default -> throw new IllegalStateException("unknown webhook record result");
    };
  }

  /** Bounded retention purge (expired revocations; webhook events older than 30 days). */
  public void purgeExpiredSecurityRows() {
    callVoid("SELECT public.purge_expired_security_rows()", ps -> {});
  }

  public void markWebhookEvent(String svixId, String outcome) {
    callVoid(
        "SELECT public.mark_webhook_event(?, ?)",
        ps -> {
          ps.setString(1, svixId);
          ps.setString(2, outcome);
        });
  }

  private interface Binder {
    void bind(PreparedStatement ps) throws java.sql.SQLException;
  }

  private void callVoid(String sql, Binder binder) {
    jdbc.execute(
        connection -> {
          PreparedStatement ps = connection.prepareStatement(sql);
          binder.bind(ps);
          return ps;
        },
        (PreparedStatementCallback<Void>)
            ps -> {
              ps.execute();
              return null;
            });
  }

  private static OffsetDateTime toOffset(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static void setNullableString(PreparedStatement ps, int index, @Nullable String value)
      throws java.sql.SQLException {
    if (value == null) {
      ps.setNull(index, Types.VARCHAR);
    } else {
      ps.setString(index, value);
    }
  }

  private static void setNullableBoolean(PreparedStatement ps, int index, @Nullable Boolean value)
      throws java.sql.SQLException {
    if (value == null) {
      ps.setNull(index, Types.BOOLEAN);
    } else {
      ps.setBoolean(index, value);
    }
  }

  /** One tenant deletion request row (V45); cancelledAt null while pending. */
  public record DeletionView(
      UUID requestId,
      UUID tenantId,
      String status,
      Instant requestedAt,
      Instant purgeAfter,
      @Nullable Instant cancelledAt) {}

  private static DeletionView mapDeletion(java.sql.ResultSet rs) throws java.sql.SQLException {
    OffsetDateTime cancelled = rs.getObject("cancelled_at", OffsetDateTime.class);
    return new DeletionView(
        rs.getObject("request_id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("status"),
        rs.getObject("requested_at", OffsetDateTime.class).toInstant(),
        rs.getObject("purge_after", OffsetDateTime.class).toInstant(),
        cancelled == null ? null : cancelled.toInstant());
  }

  /** Requests tenant deletion; owner/exact-name/grace rules enforced in the database. */
  public DeletionView requestTenantDeletion(
      String actorSubject, UUID tenantId, String confirmationName, String reason) {
    List<DeletionView> rows =
        jdbc.query(
            "SELECT request_id, tenant_id, status, requested_at, purge_after,"
                + " NULL::timestamptz AS cancelled_at"
                + " FROM public.request_tenant_deletion(?, ?, ?, ?)",
            (rs, rowNum) -> mapDeletion(rs),
            actorSubject,
            tenantId,
            confirmationName,
            reason);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("request deletion returned no row"));
  }

  /** Latest deletion request for the tenant, owner-only in the database; empty if none. */
  public Optional<DeletionView> getTenantDeletion(String actorSubject, UUID tenantId) {
    List<DeletionView> rows =
        jdbc.query(
            "SELECT request_id, tenant_id, status, requested_at, purge_after, cancelled_at"
                + " FROM public.get_tenant_deletion(?, ?)",
            (rs, rowNum) -> mapDeletion(rs),
            actorSubject,
            tenantId);
    return rows.stream().findFirst();
  }

  /** Cancels a pending deletion during grace; owner-only in the database. */
  public DeletionView cancelTenantDeletion(String actorSubject, UUID tenantId) {
    List<DeletionView> rows =
        jdbc.query(
            "SELECT request_id, tenant_id, status, requested_at, purge_after, cancelled_at"
                + " FROM public.cancel_tenant_deletion(?, ?)",
            (rs, rowNum) -> mapDeletion(rs),
            actorSubject,
            tenantId);
    return rows.stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("cancel deletion returned no row"));
  }

  /** One due tenant plus its document storage objects (JSON array) for the purge job. */
  public record DueDeletionView(UUID tenantId, String documentsJson) {}

  /** Tenants past grace, bounded; predicate hard-coded in the database function. */
  public List<DueDeletionView> listDueTenantDeletions(int limit) {
    return jdbc.query(
        "SELECT tenant_id, documents::text AS documents"
            + " FROM public.list_due_tenant_deletions(?)",
        (rs, rowNum) ->
            new DueDeletionView(rs.getObject("tenant_id", UUID.class), rs.getString("documents")),
        limit);
  }

  /** Hard-deletes one due tenant; returns per-table counts JSON. Idempotent replay. */
  public String purgeTenantData(UUID tenantId) {
    String counts =
        jdbc.queryForObject("SELECT public.purge_tenant_data(?)::text", String.class, tenantId);
    return counts == null ? "{}" : counts;
  }
}
