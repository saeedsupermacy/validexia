-- V38: tenant member invitation foundation (M3.42).
--
-- Until now a tenant could only gain its bootstrap owner (V37) or members
-- seeded by manual SQL, so the M3.32 assessor != verifier rule had no
-- product path to a second member. This migration adds subject-bound
-- invitations: an active tenant owner records an invitation for an exact
-- Clerk subject, and only an independently authenticated principal whose
-- verified token subject matches may accept it, becoming an ordinary
-- 'member'. There is no email delivery, no bearer token, and no public
-- link: the invitation id alone grants nothing.
--
-- Identity/provisioning: creating an invitation stores only the subject
-- string the owner supplied; it creates NO directory record and proves
-- nothing about that subject. The invitee's directory row is created by
-- the existing lazy provisioning in ClerkAuthenticationFilter when (and
-- only when) they authenticate with a verified Clerk token, exactly as
-- for bootstrap. Acceptance re-checks eligibility in the database.
--
-- Lifecycle: PENDING -> ACCEPTED | REVOKED | EXPIRED. Expiry is a fixed
-- 7 days from creation, visible in the API, never silently extended.
-- EXPIRED is derived at read time for a pending row past its expiry and
-- stored when a replacement invitation supersedes it or a revoke lands
-- after expiry. One pending invitation per tenant+subject (partial
-- unique index); expired/revoked invitations are replaceable. Terminal
-- rows are immutable (guard trigger); history is never deleted.
--
-- Authorization is enforced in these SECURITY DEFINER functions, not
-- only in Java: create/list/revoke require the transaction tenant
-- context to equal the target tenant AND the actor subject to hold an
-- active 'owner' membership there; accept requires the resolved tenant
-- context and an exact subject match. The resolve function is the one
-- subject-keyed, context-free read (like bootstrap_tenant): it returns
-- the tenant id only to the exact invited subject so the service can
-- establish tenant context before the accept+audit transaction.
-- Ownership follows the directory module: validexia_directory_owner,
-- FORCE RLS, PUBLIC revoked, EXECUTE only for validexia_app, no direct
-- application table privileges, no new owner role.
--
-- ROLLBACK: forward-only like every migration. Undoing after merge
-- means a new forward migration dropping the functions, trigger, and
-- table; that destroys invitation history by definition.

CREATE TABLE public.tenant_member_invitations (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants (id) ON DELETE RESTRICT,
    invitee_subject text NOT NULL
        CHECK (pg_catalog.char_length(invitee_subject) BETWEEN 1 AND 255
               AND invitee_subject !~ '[[:space:][:cntrl:]]'),
    invited_by_user_id uuid NOT NULL REFERENCES public.users (id) ON DELETE RESTRICT,
    role text NOT NULL DEFAULT 'member' CHECK (role = 'member'),
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'ACCEPTED', 'REVOKED', 'EXPIRED')),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    expires_at timestamptz NOT NULL,
    accepted_at timestamptz,
    accepted_user_id uuid REFERENCES public.users (id) ON DELETE RESTRICT,
    revoked_at timestamptz,
    revoked_by_user_id uuid REFERENCES public.users (id) ON DELETE RESTRICT,
    CHECK (expires_at > created_at),
    CHECK ((status = 'ACCEPTED') = (accepted_at IS NOT NULL AND accepted_user_id IS NOT NULL)),
    CHECK ((status = 'REVOKED') = (revoked_at IS NOT NULL AND revoked_by_user_id IS NOT NULL)),
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX tenant_member_invitations_one_pending
    ON public.tenant_member_invitations (tenant_id, invitee_subject)
    WHERE status = 'PENDING';
CREATE INDEX tenant_member_invitations_tenant_idx
    ON public.tenant_member_invitations (tenant_id, created_at DESC);
CREATE INDEX tenant_member_invitations_subject_idx
    ON public.tenant_member_invitations (invitee_subject, status);

ALTER TABLE public.tenant_member_invitations OWNER TO validexia_directory_owner;
ALTER TABLE public.tenant_member_invitations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_member_invitations FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_member_invitations_app_tenant
    ON public.tenant_member_invitations
    FOR ALL TO validexia_app
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
-- The directory owner reaches rows only through the definer functions
-- below (the audit_owner_all precedent): FORCE RLS would otherwise hide
-- the row from the context-free resolve function, which must find the
-- invitation's tenant before any tenant context can exist. The app role
-- holds no direct table privileges, and every function enforces its own
-- actor/subject/tenant-context checks.
CREATE POLICY tenant_member_invitations_owner_all
    ON public.tenant_member_invitations
    FOR ALL TO validexia_directory_owner
    USING (true) WITH CHECK (true);

-- Terminal rows are immutable and identity fields never change; the only
-- permitted mutation is PENDING -> ACCEPTED/REVOKED/EXPIRED with its
-- transition fields. Deletes are always refused.
CREATE FUNCTION public.tenant_member_invitation_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'tenant member invitations are never deleted';
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'terminal tenant member invitations are immutable';
    END IF;
    IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id
       OR NEW.invitee_subject <> OLD.invitee_subject
       OR NEW.invited_by_user_id <> OLD.invited_by_user_id
       OR NEW.role <> OLD.role
       OR NEW.created_at <> OLD.created_at OR NEW.expires_at <> OLD.expires_at THEN
        RAISE EXCEPTION 'tenant member invitation identity fields are immutable';
    END IF;
    IF NEW.status NOT IN ('ACCEPTED', 'REVOKED', 'EXPIRED') THEN
        RAISE EXCEPTION 'invalid tenant member invitation transition';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.tenant_member_invitation_guard() FROM PUBLIC;
ALTER FUNCTION public.tenant_member_invitation_guard()
    OWNER TO validexia_directory_owner;
CREATE TRIGGER tenant_member_invitations_guard
    BEFORE UPDATE OR DELETE ON public.tenant_member_invitations
    FOR EACH ROW EXECUTE FUNCTION public.tenant_member_invitation_guard();

-- ---------------------------------------------------------------------------
-- Create: active owner only, tenant context must equal the target tenant.
-- Returns the new invitation plus the id of an expired pending invitation
-- it superseded (so the service can audit that EXPIRED transition in the
-- same transaction), or NULL.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.create_tenant_member_invitation(
    p_actor_subject text, p_tenant_id uuid, p_invitee_subject text)
RETURNS TABLE (invitation_id uuid, tenant_id uuid, invitee_subject text,
               invitation_role text, invitation_state text,
               created_at timestamptz, expires_at timestamptz,
               superseded_expired_id uuid)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor_id uuid;
    v_subject text := pg_catalog.btrim(p_invitee_subject);
    v_existing public.tenant_member_invitations%ROWTYPE;
    v_superseded uuid;
    v_row public.tenant_member_invitations%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF v_subject IS NULL OR pg_catalog.length(v_subject) < 1
       OR pg_catalog.length(v_subject) > 255
       OR v_subject ~ '[[:space:][:cntrl:]]' THEN
        RAISE EXCEPTION 'invitee subject is invalid' USING ERRCODE = '22023';
    END IF;
    IF v_subject = p_actor_subject THEN
        RAISE EXCEPTION 'owner cannot invite themselves' USING ERRCODE = '22023';
    END IF;

    SELECT u.id INTO v_actor_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    JOIN public.tenants t ON t.id = p_tenant_id
    WHERE u.external_subject = p_actor_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active'
      AND t.status = 'active';
    IF v_actor_id IS NULL THEN
        -- Safe not-found: foreign tenant, non-owner, suspended and
        -- nonexistent tenant are indistinguishable to the caller.
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;

    -- Serialize concurrent creates for the same tenant+subject so the
    -- pending check and the expired-supersede below cannot race; the
    -- partial unique index remains the hard backstop.
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(p_tenant_id::text || ':' || v_subject, 0));

    IF EXISTS (
        SELECT 1 FROM public.memberships m
        JOIN public.users u ON u.id = m.user_id
        WHERE m.tenant_id = p_tenant_id AND u.external_subject = v_subject) THEN
        RAISE EXCEPTION 'invitee already has a membership in this tenant'
            USING ERRCODE = '23505';
    END IF;

    SELECT i.* INTO v_existing
    FROM public.tenant_member_invitations i
    WHERE i.tenant_id = p_tenant_id AND i.invitee_subject = v_subject
      AND i.status = 'PENDING'
    FOR UPDATE;
    IF FOUND THEN
        IF v_existing.expires_at > pg_catalog.now() THEN
            RAISE EXCEPTION 'invitation already pending for this subject'
                USING ERRCODE = '23505';
        END IF;
        UPDATE public.tenant_member_invitations
        SET status = 'EXPIRED' WHERE id = v_existing.id;
        v_superseded := v_existing.id;
    END IF;

    INSERT INTO public.tenant_member_invitations
        (tenant_id, invitee_subject, invited_by_user_id, role, status, expires_at)
    VALUES (p_tenant_id, v_subject, v_actor_id, 'member', 'PENDING',
            pg_catalog.now() + interval '7 days')
    RETURNING * INTO v_row;

    RETURN QUERY SELECT v_row.id, v_row.tenant_id, v_row.invitee_subject,
        v_row.role, 'PENDING'::text, v_row.created_at, v_row.expires_at,
        v_superseded;
END $$;
REVOKE ALL ON FUNCTION public.create_tenant_member_invitation(text, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_tenant_member_invitation(text, uuid, text)
    TO validexia_app;
ALTER FUNCTION public.create_tenant_member_invitation(text, uuid, text)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- List: active owner only. State is derived so a pending row past expiry
-- reads EXPIRED even before a replacement stores the transition.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.list_tenant_member_invitations(
    p_actor_subject text, p_tenant_id uuid)
RETURNS TABLE (invitation_id uuid, tenant_id uuid, invitee_subject text,
               invitation_role text, invitation_state text,
               created_at timestamptz, expires_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.users u
        JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
        WHERE u.external_subject = p_actor_subject
          AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
          AND m.role = 'owner' AND m.status = 'active') THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    RETURN QUERY
        SELECT i.id, i.tenant_id, i.invitee_subject, i.role,
               CASE WHEN i.status = 'PENDING' AND i.expires_at <= pg_catalog.now()
                    THEN 'EXPIRED' ELSE i.status END,
               i.created_at, i.expires_at
        FROM public.tenant_member_invitations i
        WHERE i.tenant_id = p_tenant_id
        ORDER BY i.created_at DESC, i.id
        LIMIT 500;
END $$;
REVOKE ALL ON FUNCTION public.list_tenant_member_invitations(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_tenant_member_invitations(text, uuid)
    TO validexia_app;
ALTER FUNCTION public.list_tenant_member_invitations(text, uuid)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Revoke: active owner only. Revoking an already-expired pending
-- invitation stores the EXPIRED transition and returns it; terminal
-- invitations conflict. transitioned_to names the audit event to append.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.revoke_tenant_member_invitation(
    p_actor_subject text, p_tenant_id uuid, p_invitation_id uuid)
RETURNS TABLE (invitation_id uuid, tenant_id uuid, invitee_subject text,
               invitation_role text, invitation_state text,
               created_at timestamptz, expires_at timestamptz,
               transitioned_to text)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor_id uuid;
    v_row public.tenant_member_invitations%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    SELECT u.id INTO v_actor_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    WHERE u.external_subject = p_actor_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active';
    IF v_actor_id IS NULL THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;

    SELECT i.* INTO v_row
    FROM public.tenant_member_invitations i
    WHERE i.id = p_invitation_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    IF v_row.status <> 'PENDING' THEN
        RAISE EXCEPTION 'invitation is not pending' USING ERRCODE = '23505';
    END IF;

    IF v_row.expires_at <= pg_catalog.now() THEN
        UPDATE public.tenant_member_invitations
        SET status = 'EXPIRED' WHERE id = v_row.id
        RETURNING * INTO v_row;
        RETURN QUERY SELECT v_row.id, v_row.tenant_id, v_row.invitee_subject,
            v_row.role, 'EXPIRED'::text, v_row.created_at, v_row.expires_at,
            'EXPIRED'::text;
        RETURN;
    END IF;

    UPDATE public.tenant_member_invitations
    SET status = 'REVOKED', revoked_at = pg_catalog.now(),
        revoked_by_user_id = v_actor_id
    WHERE id = v_row.id
    RETURNING * INTO v_row;
    RETURN QUERY SELECT v_row.id, v_row.tenant_id, v_row.invitee_subject,
        v_row.role, 'REVOKED'::text, v_row.created_at, v_row.expires_at,
        'REVOKED'::text;
END $$;
REVOKE ALL ON FUNCTION public.revoke_tenant_member_invitation(text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.revoke_tenant_member_invitation(text, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.revoke_tenant_member_invitation(text, uuid, uuid)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Resolve: subject-keyed, context-free (allowlisted like bootstrap_tenant).
-- Returns the tenant only when the invitation's subject exactly equals
-- the authenticated subject, so the service can establish tenant context
-- before the accept+audit transaction. Reveals nothing to anyone else.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.resolve_tenant_member_invitation(
    p_subject text, p_invitation_id uuid)
RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
    SELECT i.tenant_id FROM public.tenant_member_invitations i
    WHERE i.id = p_invitation_id AND i.invitee_subject = p_subject
$$;
REVOKE ALL ON FUNCTION public.resolve_tenant_member_invitation(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_tenant_member_invitation(text, uuid)
    TO validexia_app;
ALTER FUNCTION public.resolve_tenant_member_invitation(text, uuid)
    OWNER TO validexia_directory_owner;

-- ---------------------------------------------------------------------------
-- Accept: exact authenticated subject only, tenant context must equal the
-- invitation's tenant (established by the service after resolve). Row
-- lock serializes concurrent accepts: exactly one transition wins, the
-- rest conflict. An already-active membership is left completely
-- unchanged (no role/status change, no escalation or downgrade) and the
-- invitation closes as ACCEPTED with newly_created = false. An existing
-- invited/suspended membership blocks acceptance without reactivating
-- anything; member administration (M3.43) owns that state.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.accept_tenant_member_invitation(
    p_subject text, p_invitation_id uuid)
RETURNS TABLE (invitation_id uuid, tenant_id uuid, membership_role text,
               newly_created boolean)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_row public.tenant_member_invitations%ROWTYPE;
    v_user_id uuid;
    v_existing_role text;
    v_existing_status text;
    v_has_existing boolean;
BEGIN
    SELECT i.* INTO v_row
    FROM public.tenant_member_invitations i
    WHERE i.id = p_invitation_id
    FOR UPDATE;
    IF NOT FOUND OR v_row.invitee_subject <> p_subject THEN
        RAISE EXCEPTION 'not found' USING ERRCODE = 'P0002';
    END IF;
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM v_row.tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF v_row.status <> 'PENDING' THEN
        RAISE EXCEPTION 'invitation is not pending' USING ERRCODE = '23505';
    END IF;
    IF v_row.expires_at <= pg_catalog.now() THEN
        RAISE EXCEPTION 'invitation expired' USING ERRCODE = '23505';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.tenants t
                   WHERE t.id = v_row.tenant_id AND t.status = 'active') THEN
        RAISE EXCEPTION 'tenant is not active' USING ERRCODE = '23505';
    END IF;

    SELECT u.id INTO v_user_id
    FROM public.users u
    WHERE u.external_subject = p_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND NOT u.locked
    FOR UPDATE;
    IF v_user_id IS NULL THEN
        RAISE EXCEPTION 'account is not eligible' USING ERRCODE = '42501';
    END IF;

    SELECT m.role, m.status INTO v_existing_role, v_existing_status
    FROM public.memberships m
    WHERE m.user_id = v_user_id AND m.tenant_id = v_row.tenant_id
    FOR UPDATE;
    v_has_existing := FOUND;
    IF v_has_existing AND v_existing_status <> 'active' THEN
        RAISE EXCEPTION 'existing membership prevents acceptance'
            USING ERRCODE = '23505';
    END IF;

    UPDATE public.tenant_member_invitations
    SET status = 'ACCEPTED', accepted_at = pg_catalog.now(),
        accepted_user_id = v_user_id
    WHERE id = v_row.id;

    IF v_has_existing THEN
        RETURN QUERY SELECT v_row.id, v_row.tenant_id, v_existing_role, false;
        RETURN;
    END IF;

    INSERT INTO public.memberships (user_id, tenant_id, role, status)
    VALUES (v_user_id, v_row.tenant_id, 'member', 'active');
    RETURN QUERY SELECT v_row.id, v_row.tenant_id, 'member'::text, true;
END $$;
REVOKE ALL ON FUNCTION public.accept_tenant_member_invitation(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.accept_tenant_member_invitation(text, uuid)
    TO validexia_app;
ALTER FUNCTION public.accept_tenant_member_invitation(text, uuid)
    OWNER TO validexia_directory_owner;
