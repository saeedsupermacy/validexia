-- V40: Risk acceptance lifecycle (M3.44).
--
-- Existing ACCEPT_RISK decisions (V25 remediation, V26 risk events) are
-- terminal and carry no expiry: an accepted risk could stay "accepted"
-- forever with nobody forced to look again. This slice adds an explicit,
-- time-bounded acceptance record for a remediation plan or a risk event:
-- any active member requests acceptance with rationale, compensating
-- controls, and a mandatory expiry (future, at most 12 months out); an
-- independent owner/admin (never the requester, plan owner, action owner,
-- event reporter, or event owner) approves or rejects it. Approval makes it
-- ACTIVE until its expiry date, after which it is derived EXPIRED and
-- surfaces as requiring a fresh decision -- never silently still valid.
-- Renewal is a new request that supersedes the prior approved record on
-- approval; revocation is a manager act with a reason. History is immutable:
-- core fields never change, rows are never deleted, and only
-- PENDING -> APPROVED/REJECTED and APPROVED -> REVOKED/SUPERSEDED
-- transitions exist. One ACTIVE acceptance per target is enforced under a
-- per-target advisory lock. Acceptance never closes or otherwise changes the
-- finding, plan, or event, and alters no score (there are no scores).
--
-- TENANCY: per-module NOLOGIN owner, FORCE RLS tenant policy, SECURITY
-- DEFINER functions with pinned search_path, fail-closed tenant + actor
-- guards, PUBLIC revoked, app EXECUTE only, no direct table grants. Audit
-- rows are appended by the application in the same transaction.
--
-- ROLLBACK: forward-only. Undoing after merge means a new migration dropping
-- functions, trigger, table, then owner role. Lossless only with no data.

DO $$
BEGIN
    CREATE ROLE validexia_risk_acceptance_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

CREATE TABLE public.risk_acceptances (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    target_type text NOT NULL CHECK (target_type IN ('REMEDIATION_PLAN', 'RISK_EVENT')),
    remediation_plan_id uuid,
    risk_event_id uuid,
    rationale text NOT NULL
        CHECK (pg_catalog.btrim(rationale) <> '' AND pg_catalog.length(rationale) <= 2000),
    compensating_controls text NOT NULL
        CHECK (pg_catalog.btrim(compensating_controls) <> ''
               AND pg_catalog.length(compensating_controls) <= 2000),
    expires_on date NOT NULL,
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'REVOKED', 'SUPERSEDED')),
    requested_by_user_id uuid NOT NULL REFERENCES public.users(id),
    requested_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    decided_by_user_id uuid REFERENCES public.users(id),
    decided_at timestamptz,
    decision_reason text CHECK (decision_reason IS NULL
        OR (pg_catalog.btrim(decision_reason) <> ''
            AND pg_catalog.length(decision_reason) <= 2000)),
    revoked_by_user_id uuid REFERENCES public.users(id),
    revoked_at timestamptz,
    revoke_reason text CHECK (revoke_reason IS NULL
        OR (pg_catalog.btrim(revoke_reason) <> ''
            AND pg_catalog.length(revoke_reason) <= 2000)),
    supersedes_id uuid,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, remediation_plan_id)
        REFERENCES public.remediation_plans (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, risk_event_id)
        REFERENCES public.risk_events (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, supersedes_id)
        REFERENCES public.risk_acceptances (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_risk_acceptances_target CHECK (
        (target_type = 'REMEDIATION_PLAN' AND remediation_plan_id IS NOT NULL
            AND risk_event_id IS NULL)
        OR (target_type = 'RISK_EVENT' AND risk_event_id IS NOT NULL
            AND remediation_plan_id IS NULL)),
    CONSTRAINT chk_risk_acceptances_decision CHECK (
        (status = 'PENDING' AND decided_by_user_id IS NULL AND decided_at IS NULL
            AND decision_reason IS NULL)
        OR (status <> 'PENDING' AND decided_by_user_id IS NOT NULL
            AND decided_at IS NOT NULL AND decision_reason IS NOT NULL)),
    CONSTRAINT chk_risk_acceptances_revoke CHECK (
        (status = 'REVOKED' AND revoked_by_user_id IS NOT NULL AND revoked_at IS NOT NULL
            AND revoke_reason IS NOT NULL)
        OR (status <> 'REVOKED' AND revoked_by_user_id IS NULL AND revoked_at IS NULL
            AND revoke_reason IS NULL)),
    CONSTRAINT chk_risk_acceptances_no_self_supersede CHECK (supersedes_id IS DISTINCT FROM id)
);
CREATE INDEX risk_acceptances_tenant_status_idx
    ON public.risk_acceptances (tenant_id, status, expires_on);
CREATE INDEX risk_acceptances_plan_idx
    ON public.risk_acceptances (tenant_id, remediation_plan_id, requested_at DESC)
    WHERE remediation_plan_id IS NOT NULL;
CREATE INDEX risk_acceptances_event_idx
    ON public.risk_acceptances (tenant_id, risk_event_id, requested_at DESC)
    WHERE risk_event_id IS NOT NULL;

ALTER TABLE public.risk_acceptances OWNER TO validexia_risk_acceptance_owner;
GRANT SELECT ON public.memberships TO validexia_risk_acceptance_owner;
GRANT SELECT ON public.users TO validexia_risk_acceptance_owner;
GRANT SELECT ON public.remediation_plans TO validexia_risk_acceptance_owner;
GRANT SELECT ON public.remediation_actions TO validexia_risk_acceptance_owner;
GRANT SELECT ON public.risk_events TO validexia_risk_acceptance_owner;

ALTER TABLE public.risk_acceptances ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.risk_acceptances FORCE ROW LEVEL SECURITY;
CREATE POLICY risk_acceptances_owner_tenant ON public.risk_acceptances
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Immutable history guard: core fields never change, deletes refused, only
-- the documented transitions. Compares OLD/NEW only; accesses no tables.
CREATE FUNCTION public.risk_acceptances_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'risk acceptance history is immutable' USING ERRCODE = '42501';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.target_type IS DISTINCT FROM OLD.target_type
       OR NEW.remediation_plan_id IS DISTINCT FROM OLD.remediation_plan_id
       OR NEW.risk_event_id IS DISTINCT FROM OLD.risk_event_id
       OR NEW.rationale IS DISTINCT FROM OLD.rationale
       OR NEW.compensating_controls IS DISTINCT FROM OLD.compensating_controls
       OR NEW.expires_on IS DISTINCT FROM OLD.expires_on
       OR NEW.requested_by_user_id IS DISTINCT FROM OLD.requested_by_user_id
       OR NEW.requested_at IS DISTINCT FROM OLD.requested_at
       OR NEW.supersedes_id IS DISTINCT FROM OLD.supersedes_id THEN
        RAISE EXCEPTION 'risk acceptance core fields are immutable' USING ERRCODE = '42501';
    END IF;
    IF OLD.status = 'PENDING' AND NEW.status IN ('APPROVED', 'REJECTED') THEN
        RETURN NEW;
    END IF;
    IF OLD.status = 'APPROVED' AND NEW.status IN ('REVOKED', 'SUPERSEDED')
       AND NEW.decided_by_user_id IS NOT DISTINCT FROM OLD.decided_by_user_id
       AND NEW.decided_at IS NOT DISTINCT FROM OLD.decided_at
       AND NEW.decision_reason IS NOT DISTINCT FROM OLD.decision_reason THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid risk acceptance transition' USING ERRCODE = '42501';
END $$;
REVOKE ALL ON FUNCTION public.risk_acceptances_guard() FROM PUBLIC;
ALTER FUNCTION public.risk_acceptances_guard() OWNER TO validexia_risk_acceptance_owner;
CREATE TRIGGER risk_acceptances_guard_trigger
    BEFORE UPDATE OR DELETE ON public.risk_acceptances
    FOR EACH ROW EXECUTE FUNCTION public.risk_acceptances_guard();

-- Shared row shape: stored status plus derived effective status. APPROVED
-- and not past expiry is ACTIVE; APPROVED past expiry is EXPIRED and
-- requires_decision. Everything else reports its stored status.
CREATE FUNCTION public.list_risk_acceptances(
    p_tenant_id uuid, p_actor_id uuid, p_target_type text, p_target_id uuid,
    p_effective_status text)
RETURNS TABLE (
    id uuid, tenant_id uuid, target_type text, target_id uuid, target_title text,
    target_status text, rationale text, compensating_controls text,
    expires_on date, status text, effective_status text, requires_decision boolean,
    requested_by_user_id uuid, requested_at timestamptz,
    decided_by_user_id uuid, decided_at timestamptz, decision_reason text,
    revoked_by_user_id uuid, revoked_at timestamptz, revoke_reason text,
    supersedes_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF p_target_type IS NOT NULL AND p_target_type NOT IN ('REMEDIATION_PLAN', 'RISK_EVENT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    IF p_effective_status IS NOT NULL AND p_effective_status NOT IN
        ('PENDING', 'ACTIVE', 'EXPIRED', 'REJECTED', 'REVOKED', 'SUPERSEDED') THEN
        RAISE EXCEPTION 'unknown effective status' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT ra.id, ra.tenant_id, ra.target_type,
           COALESCE(ra.remediation_plan_id, ra.risk_event_id),
           COALESCE(p.title, e.title), COALESCE(p.status, e.status),
           ra.rationale, ra.compensating_controls, ra.expires_on, ra.status,
           CASE WHEN ra.status = 'APPROVED' AND ra.expires_on >= CURRENT_DATE THEN 'ACTIVE'
                WHEN ra.status = 'APPROVED' THEN 'EXPIRED'
                ELSE ra.status END,
           (ra.status = 'APPROVED' AND ra.expires_on < CURRENT_DATE),
           ra.requested_by_user_id, ra.requested_at,
           ra.decided_by_user_id, ra.decided_at, ra.decision_reason,
           ra.revoked_by_user_id, ra.revoked_at, ra.revoke_reason,
           ra.supersedes_id
    FROM public.risk_acceptances ra
    LEFT JOIN public.remediation_plans p
      ON p.tenant_id = ra.tenant_id AND p.id = ra.remediation_plan_id
    LEFT JOIN public.risk_events e
      ON e.tenant_id = ra.tenant_id AND e.id = ra.risk_event_id
    WHERE ra.tenant_id = p_tenant_id
      AND (p_target_type IS NULL OR ra.target_type = p_target_type)
      AND (p_target_id IS NULL
           OR COALESCE(ra.remediation_plan_id, ra.risk_event_id) = p_target_id)
      AND (p_effective_status IS NULL
           OR (CASE WHEN ra.status = 'APPROVED' AND ra.expires_on >= CURRENT_DATE THEN 'ACTIVE'
                    WHEN ra.status = 'APPROVED' THEN 'EXPIRED'
                    ELSE ra.status END) = p_effective_status)
    ORDER BY ra.requested_at DESC, ra.id;
END $$;
REVOKE ALL ON FUNCTION public.list_risk_acceptances(uuid, uuid, text, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_risk_acceptances(uuid, uuid, text, uuid, text) TO validexia_app;
ALTER FUNCTION public.list_risk_acceptances(uuid, uuid, text, uuid, text) OWNER TO validexia_risk_acceptance_owner;

CREATE FUNCTION public.create_risk_acceptance_request(
    p_tenant_id uuid, p_target_type text, p_target_id uuid, p_rationale text,
    p_compensating_controls text, p_expires_on date, p_supersedes_id uuid,
    p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_target_status text;
    v_active_id uuid;
    v_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF p_target_type IS NULL OR p_target_type NOT IN ('REMEDIATION_PLAN', 'RISK_EVENT')
       OR p_target_id IS NULL THEN
        RAISE EXCEPTION 'target type and id are required' USING ERRCODE = '22023';
    END IF;
    IF p_rationale IS NULL OR pg_catalog.btrim(p_rationale) = '' THEN
        RAISE EXCEPTION 'rationale is required' USING ERRCODE = '22023';
    END IF;
    IF p_compensating_controls IS NULL OR pg_catalog.btrim(p_compensating_controls) = '' THEN
        RAISE EXCEPTION 'compensating controls are required' USING ERRCODE = '22023';
    END IF;
    IF p_expires_on IS NULL OR p_expires_on <= CURRENT_DATE THEN
        RAISE EXCEPTION 'expiry must be a future date' USING ERRCODE = '22023';
    END IF;
    IF p_expires_on > CURRENT_DATE + INTERVAL '12 months' THEN
        RAISE EXCEPTION 'expiry must be at most 12 months out' USING ERRCODE = '22023';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtext(p_tenant_id::text || ':' || p_target_type || ':' || p_target_id::text));
    IF p_target_type = 'REMEDIATION_PLAN' THEN
        SELECT p.status INTO v_target_status FROM public.remediation_plans p
        WHERE p.id = p_target_id AND p.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'target not found in tenant' USING ERRCODE = 'P0002';
        END IF;
        IF v_target_status = 'CLOSED' THEN
            RAISE EXCEPTION 'a closed plan needs no risk acceptance' USING ERRCODE = '22023';
        END IF;
    ELSE
        SELECT e.status INTO v_target_status FROM public.risk_events e
        WHERE e.id = p_target_id AND e.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'target not found in tenant' USING ERRCODE = 'P0002';
        END IF;
        IF v_target_status IN ('RESOLVED', 'FALSE_POSITIVE') THEN
            RAISE EXCEPTION 'a resolved or false-positive event needs no risk acceptance'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM public.risk_acceptances ra
               WHERE ra.tenant_id = p_tenant_id AND ra.target_type = p_target_type
                 AND COALESCE(ra.remediation_plan_id, ra.risk_event_id) = p_target_id
                 AND ra.status = 'PENDING') THEN
        RAISE EXCEPTION 'a pending risk acceptance request already exists for this target'
            USING ERRCODE = '23505';
    END IF;
    SELECT ra.id INTO v_active_id FROM public.risk_acceptances ra
    WHERE ra.tenant_id = p_tenant_id AND ra.target_type = p_target_type
      AND COALESCE(ra.remediation_plan_id, ra.risk_event_id) = p_target_id
      AND ra.status = 'APPROVED' AND ra.expires_on >= CURRENT_DATE;
    IF v_active_id IS NOT NULL AND p_supersedes_id IS DISTINCT FROM v_active_id THEN
        RAISE EXCEPTION 'an active risk acceptance already exists; renewal must supersede it'
            USING ERRCODE = '23505';
    END IF;
    IF p_supersedes_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.risk_acceptances ra
        WHERE ra.id = p_supersedes_id AND ra.tenant_id = p_tenant_id
          AND ra.target_type = p_target_type
          AND COALESCE(ra.remediation_plan_id, ra.risk_event_id) = p_target_id
          AND ra.status = 'APPROVED') THEN
        RAISE EXCEPTION 'superseded acceptance must be an approved record for this target'
            USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.risk_acceptances (
        tenant_id, target_type, remediation_plan_id, risk_event_id, rationale,
        compensating_controls, expires_on, requested_by_user_id, supersedes_id)
    VALUES (
        p_tenant_id, p_target_type,
        CASE WHEN p_target_type = 'REMEDIATION_PLAN' THEN p_target_id END,
        CASE WHEN p_target_type = 'RISK_EVENT' THEN p_target_id END,
        pg_catalog.btrim(p_rationale), pg_catalog.btrim(p_compensating_controls),
        p_expires_on, p_actor_id, p_supersedes_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_risk_acceptance_request(uuid, text, uuid, text, text, date, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_risk_acceptance_request(uuid, text, uuid, text, text, date, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.create_risk_acceptance_request(uuid, text, uuid, text, text, date, uuid, uuid) OWNER TO validexia_risk_acceptance_owner;

-- Approve or reject a pending request. Manager (owner/admin) only, never the
-- requester and never a party to the target (plan owner / action owner /
-- event reporter / event owner). Approval supersedes any prior approved
-- record for the target (the named renewal target or an expired one) in the
-- same transaction; returns the superseded id or NULL.
CREATE FUNCTION public.decide_risk_acceptance(
    p_tenant_id uuid, p_acceptance_id uuid, p_approve boolean, p_reason text,
    p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_ra public.risk_acceptances%ROWTYPE;
    v_target_id uuid;
    v_superseded uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'deciding a risk acceptance requires an owner or admin role'
            USING ERRCODE = '42501';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required for every decision' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_ra FROM public.risk_acceptances ra
    WHERE ra.id = p_acceptance_id AND ra.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk acceptance not found in tenant' USING ERRCODE = 'P0002';
    END IF;
    v_target_id := COALESCE(v_ra.remediation_plan_id, v_ra.risk_event_id);
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtext(p_tenant_id::text || ':' || v_ra.target_type || ':' || v_target_id::text));
    SELECT * INTO v_ra FROM public.risk_acceptances ra
    WHERE ra.id = p_acceptance_id AND ra.tenant_id = p_tenant_id
    FOR UPDATE;
    IF v_ra.status <> 'PENDING' THEN
        RAISE EXCEPTION 'only a pending risk acceptance can be decided' USING ERRCODE = '23505';
    END IF;
    IF p_actor_id = v_ra.requested_by_user_id THEN
        RAISE EXCEPTION 'self-decision is not allowed: the requester cannot decide this acceptance'
            USING ERRCODE = '42501';
    END IF;
    IF v_ra.target_type = 'REMEDIATION_PLAN' AND (
        EXISTS (SELECT 1 FROM public.remediation_plans p
                WHERE p.id = v_target_id AND p.tenant_id = p_tenant_id
                  AND p.owner_user_id = p_actor_id)
        OR EXISTS (SELECT 1 FROM public.remediation_actions ra2
                   WHERE ra2.tenant_id = p_tenant_id AND ra2.plan_id = v_target_id
                     AND ra2.owner_user_id = p_actor_id)) THEN
        RAISE EXCEPTION 'self-decision is not allowed: plan and action owners cannot decide this acceptance'
            USING ERRCODE = '42501';
    END IF;
    IF v_ra.target_type = 'RISK_EVENT' AND EXISTS (
        SELECT 1 FROM public.risk_events e
        WHERE e.id = v_target_id AND e.tenant_id = p_tenant_id
          AND (e.reporter_user_id = p_actor_id OR e.owner_user_id = p_actor_id)) THEN
        RAISE EXCEPTION 'self-decision is not allowed: the event reporter and owner cannot decide this acceptance'
            USING ERRCODE = '42501';
    END IF;
    IF p_approve AND v_ra.expires_on <= CURRENT_DATE THEN
        RAISE EXCEPTION 'the requested expiry has passed; a fresh request is required'
            USING ERRCODE = '22023';
    END IF;
    IF p_approve THEN
        SELECT ra.id INTO v_superseded FROM public.risk_acceptances ra
        WHERE ra.tenant_id = p_tenant_id AND ra.target_type = v_ra.target_type
          AND COALESCE(ra.remediation_plan_id, ra.risk_event_id) = v_target_id
          AND ra.status = 'APPROVED' AND ra.id <> p_acceptance_id
        FOR UPDATE;
        IF v_superseded IS NOT NULL THEN
            UPDATE public.risk_acceptances SET status = 'SUPERSEDED'
            WHERE id = v_superseded AND tenant_id = p_tenant_id;
        END IF;
    END IF;
    UPDATE public.risk_acceptances
    SET status = CASE WHEN p_approve THEN 'APPROVED' ELSE 'REJECTED' END,
        decided_by_user_id = p_actor_id,
        decided_at = pg_catalog.now(),
        decision_reason = pg_catalog.btrim(p_reason)
    WHERE id = p_acceptance_id AND tenant_id = p_tenant_id;
    RETURN v_superseded;
END $$;
REVOKE ALL ON FUNCTION public.decide_risk_acceptance(uuid, uuid, boolean, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.decide_risk_acceptance(uuid, uuid, boolean, text, uuid) TO validexia_app;
ALTER FUNCTION public.decide_risk_acceptance(uuid, uuid, boolean, text, uuid) OWNER TO validexia_risk_acceptance_owner;

CREATE FUNCTION public.revoke_risk_acceptance(
    p_tenant_id uuid, p_acceptance_id uuid, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_ra public.risk_acceptances%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'revoking a risk acceptance requires an owner or admin role'
            USING ERRCODE = '42501';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required to revoke' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_ra FROM public.risk_acceptances ra
    WHERE ra.id = p_acceptance_id AND ra.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk acceptance not found in tenant' USING ERRCODE = 'P0002';
    END IF;
    IF p_actor_id = v_ra.requested_by_user_id THEN
        RAISE EXCEPTION 'self-decision is not allowed: the requester cannot revoke this acceptance'
            USING ERRCODE = '42501';
    END IF;
    IF v_ra.status <> 'APPROVED' OR v_ra.expires_on < CURRENT_DATE THEN
        RAISE EXCEPTION 'only an active risk acceptance can be revoked' USING ERRCODE = '23505';
    END IF;
    UPDATE public.risk_acceptances
    SET status = 'REVOKED',
        revoked_by_user_id = p_actor_id,
        revoked_at = pg_catalog.now(),
        revoke_reason = pg_catalog.btrim(p_reason)
    WHERE id = p_acceptance_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.revoke_risk_acceptance(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.revoke_risk_acceptance(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.revoke_risk_acceptance(uuid, uuid, text, uuid) OWNER TO validexia_risk_acceptance_owner;
