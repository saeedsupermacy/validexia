-- V39: membership administration (M3.43).
--
-- M3.42 let an owner bring in an ordinary member; until now nothing could
-- change a role, suspend/reactivate, or remove a membership except manual
-- SQL. This migration adds owner-only administration functions over the
-- existing memberships table (roles owner/admin/member, statuses
-- active/invited/suspended from V1). No schema change: removal deletes
-- the membership row (the directory user record is never deleted), and
-- history lives in the append-only audit log appended by the service in
-- the same transaction.
--
-- Authorization semantics (existing product rules, not invented here):
-- only an ACTIVE OWNER administers memberships, mirroring M3.42
-- invitations. 'admin' is a reviewer role elsewhere; it has no
-- membership-administration semantics, so admins get the same
-- indistinguishable not-found as members, suspended actors, and foreign
-- tenants. Safeguards are enforced in these functions, not only Java:
--   * an actor can never demote, suspend, or remove THEMSELVES (blocked
--     entirely, even with another active owner — no self-lockout path);
--   * the last active owner can never be demoted, suspended, or removed;
--   * mutations serialize on a per-tenant advisory lock and re-verify
--     the actor inside it, so two owners acting on each other
--     concurrently cannot both win and leave zero active owners;
--   * tenant context must equal the target tenant (fail closed).
-- Ownership transfer is not a separate operation: promoting a member to
-- owner is a role change; there is no demote-self-after-transfer flow.
--
-- Invitations: removing a member revokes any pending invitation for
-- their subject in the same transaction (returned as a count for audit),
-- so a removed member cannot re-enter through a stale invitation; they
-- may be invited afresh. A pending invitation for a suspended member
-- stays pending but acceptance remains blocked (V38) until reactivation.
-- 'invited' memberships cannot be suspended/reactivated here — the
-- invitation lifecycle owns that state; they can be removed.
--
-- Ownership follows the directory module: validexia_directory_owner,
-- PUBLIC revoked, EXECUTE only for validexia_app, no direct application
-- table privileges, no new owner role. Memberships remains a non-tenant
-- directory table reached only through definer functions.
--
-- ROLLBACK: forward-only like every migration. Undoing after merge means
-- a new forward migration dropping these functions.

-- ---------------------------------------------------------------------------
-- List: active owner only. Minimal directory exposure: ids, subject,
-- role, status, joined time. No email or profile data.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.list_tenant_members(
    p_actor_subject text, p_tenant_id uuid)
RETURNS TABLE (membership_id uuid, user_id uuid, subject text,
               membership_role text, membership_status text,
               joined_at timestamptz, is_self boolean,
               is_bootstrap_owner boolean)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.users u
        JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
        JOIN public.tenants t ON t.id = p_tenant_id
        WHERE u.external_subject = p_actor_subject
          AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
          AND m.role = 'owner' AND m.status = 'active'
          AND t.status = 'active') THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    RETURN QUERY
        SELECT m.id, m.user_id, u.external_subject, m.role, m.status,
               m.created_at,
               u.external_subject = p_actor_subject,
               t.bootstrap_owner_user_id = m.user_id
        FROM public.memberships m
        JOIN public.users u ON u.id = m.user_id
        JOIN public.tenants t ON t.id = m.tenant_id
        WHERE m.tenant_id = p_tenant_id
        ORDER BY CASE m.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END,
                 m.created_at, m.id
        LIMIT 500;
END $$;
REVOKE ALL ON FUNCTION public.list_tenant_members(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_tenant_members(text, uuid) TO validexia_app;
ALTER FUNCTION public.list_tenant_members(text, uuid)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Role change: active owner only, never self, never the last active
-- owner. Same-role is an idempotent no-op (changed = false, no audit).
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.change_tenant_member_role(
    p_actor_subject text, p_tenant_id uuid, p_membership_id uuid, p_new_role text)
RETURNS TABLE (membership_id uuid, user_id uuid, subject text,
               previous_role text, membership_role text,
               membership_status text, changed boolean)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor_id uuid;
    v_target public.memberships%ROWTYPE;
    v_subject text;
    v_active_owners integer;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF p_new_role IS NULL OR p_new_role NOT IN ('owner', 'admin', 'member') THEN
        RAISE EXCEPTION 'role is invalid' USING ERRCODE = '22023';
    END IF;
    -- Serialize membership administration per tenant so concurrent
    -- last-owner races resolve one at a time with the actor re-verified
    -- inside the lock.
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended('membership-admin:' || p_tenant_id::text, 0));

    SELECT u.id INTO v_actor_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    JOIN public.tenants t ON t.id = p_tenant_id
    WHERE u.external_subject = p_actor_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active'
      AND t.status = 'active';
    IF v_actor_id IS NULL THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;

    SELECT m.* INTO v_target
    FROM public.memberships m
    WHERE m.id = p_membership_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    IF v_target.user_id = v_actor_id THEN
        RAISE EXCEPTION 'you cannot change your own role' USING ERRCODE = '23505';
    END IF;
    SELECT u.external_subject INTO v_subject
    FROM public.users u WHERE u.id = v_target.user_id;

    IF v_target.role = p_new_role THEN
        RETURN QUERY SELECT v_target.id, v_target.user_id, v_subject,
            v_target.role, v_target.role, v_target.status, false;
        RETURN;
    END IF;

    IF v_target.role = 'owner' AND v_target.status = 'active' AND p_new_role <> 'owner' THEN
        SELECT pg_catalog.count(*) INTO v_active_owners
        FROM public.memberships m
        WHERE m.tenant_id = p_tenant_id AND m.role = 'owner' AND m.status = 'active';
        IF v_active_owners <= 1 THEN
            RAISE EXCEPTION 'the last active owner cannot be demoted'
                USING ERRCODE = '23505';
        END IF;
    END IF;

    UPDATE public.memberships SET role = p_new_role WHERE id = v_target.id;
    RETURN QUERY SELECT v_target.id, v_target.user_id, v_subject,
        v_target.role, p_new_role, v_target.status, true;
END $$;
REVOKE ALL ON FUNCTION public.change_tenant_member_role(text, uuid, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.change_tenant_member_role(text, uuid, uuid, text)
    TO validexia_app;
ALTER FUNCTION public.change_tenant_member_role(text, uuid, uuid, text)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Suspend / reactivate: active <-> suspended only. Same-state is an
-- idempotent no-op. 'invited' is owned by the invitation lifecycle.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.set_tenant_member_status(
    p_actor_subject text, p_tenant_id uuid, p_membership_id uuid, p_new_status text)
RETURNS TABLE (membership_id uuid, user_id uuid, subject text,
               membership_role text, previous_status text,
               membership_status text, changed boolean)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor_id uuid;
    v_target public.memberships%ROWTYPE;
    v_subject text;
    v_active_owners integer;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF p_new_status IS NULL OR p_new_status NOT IN ('active', 'suspended') THEN
        RAISE EXCEPTION 'status is invalid' USING ERRCODE = '22023';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended('membership-admin:' || p_tenant_id::text, 0));

    SELECT u.id INTO v_actor_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    JOIN public.tenants t ON t.id = p_tenant_id
    WHERE u.external_subject = p_actor_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active'
      AND t.status = 'active';
    IF v_actor_id IS NULL THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;

    SELECT m.* INTO v_target
    FROM public.memberships m
    WHERE m.id = p_membership_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    IF v_target.user_id = v_actor_id THEN
        RAISE EXCEPTION 'you cannot change your own membership status'
            USING ERRCODE = '23505';
    END IF;
    SELECT u.external_subject INTO v_subject
    FROM public.users u WHERE u.id = v_target.user_id;

    IF v_target.status = p_new_status THEN
        RETURN QUERY SELECT v_target.id, v_target.user_id, v_subject,
            v_target.role, v_target.status, v_target.status, false;
        RETURN;
    END IF;
    IF v_target.status = 'invited' THEN
        RAISE EXCEPTION 'invited memberships are managed by the invitation lifecycle'
            USING ERRCODE = '23505';
    END IF;

    IF p_new_status = 'suspended'
       AND v_target.role = 'owner' AND v_target.status = 'active' THEN
        SELECT pg_catalog.count(*) INTO v_active_owners
        FROM public.memberships m
        WHERE m.tenant_id = p_tenant_id AND m.role = 'owner' AND m.status = 'active';
        IF v_active_owners <= 1 THEN
            RAISE EXCEPTION 'the last active owner cannot be suspended'
                USING ERRCODE = '23505';
        END IF;
    END IF;

    UPDATE public.memberships SET status = p_new_status WHERE id = v_target.id;
    RETURN QUERY SELECT v_target.id, v_target.user_id, v_subject,
        v_target.role, v_target.status, p_new_status, true;
END $$;
REVOKE ALL ON FUNCTION public.set_tenant_member_status(text, uuid, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.set_tenant_member_status(text, uuid, uuid, text)
    TO validexia_app;
ALTER FUNCTION public.set_tenant_member_status(text, uuid, uuid, text)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Remove: deletes the membership row only (never the directory user),
-- revokes pending invitations for the subject in the same transaction,
-- and returns the previous state for the audit event. Access ends
-- immediately: session/header checks re-verify membership per request.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.remove_tenant_member(
    p_actor_subject text, p_tenant_id uuid, p_membership_id uuid)
RETURNS TABLE (membership_id uuid, user_id uuid, subject text,
               previous_role text, previous_status text,
               revoked_pending_invitations integer)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor_id uuid;
    v_target public.memberships%ROWTYPE;
    v_subject text;
    v_active_owners integer;
    v_revoked integer;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended('membership-admin:' || p_tenant_id::text, 0));

    SELECT u.id INTO v_actor_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    JOIN public.tenants t ON t.id = p_tenant_id
    WHERE u.external_subject = p_actor_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active'
      AND t.status = 'active';
    IF v_actor_id IS NULL THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;

    SELECT m.* INTO v_target
    FROM public.memberships m
    WHERE m.id = p_membership_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    IF v_target.user_id = v_actor_id THEN
        RAISE EXCEPTION 'you cannot remove your own membership'
            USING ERRCODE = '23505';
    END IF;
    SELECT u.external_subject INTO v_subject
    FROM public.users u WHERE u.id = v_target.user_id;

    IF v_target.role = 'owner' AND v_target.status = 'active' THEN
        SELECT pg_catalog.count(*) INTO v_active_owners
        FROM public.memberships m
        WHERE m.tenant_id = p_tenant_id AND m.role = 'owner' AND m.status = 'active';
        IF v_active_owners <= 1 THEN
            RAISE EXCEPTION 'the last active owner cannot be removed'
                USING ERRCODE = '23505';
        END IF;
    END IF;

    DELETE FROM public.memberships WHERE id = v_target.id;

    UPDATE public.tenant_member_invitations
    SET status = 'REVOKED', revoked_at = pg_catalog.now(),
        revoked_by_user_id = v_actor_id
    WHERE tenant_id = p_tenant_id AND invitee_subject = v_subject
      AND status = 'PENDING';
    GET DIAGNOSTICS v_revoked = ROW_COUNT;

    RETURN QUERY SELECT v_target.id, v_target.user_id, v_subject,
        v_target.role, v_target.status, v_revoked;
END $$;
REVOKE ALL ON FUNCTION public.remove_tenant_member(text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.remove_tenant_member(text, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.remove_tenant_member(text, uuid, uuid)
    OWNER TO validexia_directory_owner;
