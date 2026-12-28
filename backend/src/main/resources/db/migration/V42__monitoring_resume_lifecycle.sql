-- V42: Monitoring resume lifecycle (M3.46).
--
-- M3.14 pause was one-way: a paused record could only be closed and replaced,
-- losing continuity. This slice adds a safe PAUSED -> ACTIVE resume with a
-- mandatory reason, immutable paused-period history, and a next review date
-- recomputed as resume date + cadence (no backdated overdue burst: time spent
-- paused never makes a record instantly overdue, and overdue stays derived
-- exactly as in V26 -- ACTIVE and next_review_at before today).
--
-- AUTHORITY mirrors pause/close/review: the monitoring owner or a manager
-- (tenant owner/admin), enforced in the database. Resume rechecks state that
-- may have changed while paused: tenant still active, monitoring owner still
-- an active member (reassign first otherwise), target not in a terminal state
-- (vendor Terminated / fourth party REVOKED or ENDED / arrangement Ended /
-- system Retired / access grant Revoked; a Suspended grant may resume --
-- monitoring a suspended grant is legitimate), and no other ACTIVE record for
-- the same target (the V26 partial unique indexes remain the concurrency
-- guard; the explicit check gives the friendly conflict). CLOSED is terminal
-- and can never resume. Row lock + expected version serialize concurrent
-- pause/resume/close to exactly one transition.
--
-- HISTORY. monitoring_pause_periods is append-only history: pause opens a
-- period, resume or close ends it exactly once (guard trigger: core fields
-- immutable, ended rows immutable, deletes refused). Records paused before
-- V42 have no period; resuming/closing one writes a legacy_pause period with
-- unknown pause fields rather than inventing them. Events while paused are
-- unchanged from M3.14: system generation requires ACTIVE, manual entry rules
-- are untouched. Audit appends stay application-side in the same transaction.
--
-- TENANCY: existing validexia_monitoring_owner, FORCE RLS tenant policy,
-- SECURITY DEFINER pinned search_path, inlined fail-closed tenant/actor
-- guards, composite tenant FK, no direct app grants.
--
-- ROLLBACK: forward-only. Undoing after merge means a new migration dropping
-- resume/list functions and the periods table and restoring V26 pause/close.

CREATE TABLE public.monitoring_pause_periods (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    monitoring_id uuid NOT NULL,
    legacy_pause boolean NOT NULL DEFAULT false,
    paused_at timestamptz,
    paused_by_user_id uuid REFERENCES public.users(id),
    pause_reason text
        CHECK (pause_reason IS NULL OR (pg_catalog.btrim(pause_reason) <> ''
                                        AND pg_catalog.length(pause_reason) <= 2000)),
    resumed_at timestamptz,
    resumed_by_user_id uuid REFERENCES public.users(id),
    resume_reason text
        CHECK (resume_reason IS NULL OR (pg_catalog.btrim(resume_reason) <> ''
                                         AND pg_catalog.length(resume_reason) <= 2000)),
    closed_at timestamptz,
    closed_by_user_id uuid REFERENCES public.users(id),
    close_reason text
        CHECK (close_reason IS NULL OR (pg_catalog.btrim(close_reason) <> ''
                                        AND pg_catalog.length(close_reason) <= 2000)),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, monitoring_id)
        REFERENCES public.monitoring_records (tenant_id, id) ON DELETE RESTRICT,
    -- A legacy period (paused before V42) honestly records unknown pause
    -- fields; a recorded pause always carries all three.
    CONSTRAINT chk_monitoring_pause_periods_pause_fields
        CHECK ((legacy_pause AND paused_at IS NULL AND paused_by_user_id IS NULL
                AND pause_reason IS NULL)
            OR (NOT legacy_pause AND paused_at IS NOT NULL
                AND paused_by_user_id IS NOT NULL AND pause_reason IS NOT NULL)),
    CONSTRAINT chk_monitoring_pause_periods_resume_fields
        CHECK ((resumed_at IS NULL) = (resumed_by_user_id IS NULL)
               AND (resumed_at IS NULL) = (resume_reason IS NULL)),
    CONSTRAINT chk_monitoring_pause_periods_close_fields
        CHECK ((closed_at IS NULL) = (closed_by_user_id IS NULL)
               AND (closed_at IS NULL) = (close_reason IS NULL)),
    CONSTRAINT chk_monitoring_pause_periods_one_end
        CHECK (resumed_at IS NULL OR closed_at IS NULL),
    CONSTRAINT chk_monitoring_pause_periods_order
        CHECK ((paused_at IS NULL OR resumed_at IS NULL OR resumed_at >= paused_at)
               AND (paused_at IS NULL OR closed_at IS NULL OR closed_at >= paused_at))
);

-- At most one open (not yet resumed/closed) period per record.
CREATE UNIQUE INDEX monitoring_pause_periods_one_open
    ON public.monitoring_pause_periods (tenant_id, monitoring_id)
    WHERE resumed_at IS NULL AND closed_at IS NULL;
CREATE INDEX monitoring_pause_periods_record_idx
    ON public.monitoring_pause_periods (tenant_id, monitoring_id, created_at, id);

ALTER TABLE public.monitoring_pause_periods OWNER TO validexia_monitoring_owner;
ALTER TABLE public.monitoring_pause_periods ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.monitoring_pause_periods FORCE ROW LEVEL SECURITY;
CREATE POLICY monitoring_pause_periods_owner_tenant ON public.monitoring_pause_periods
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Resume rechecks tenant state; owner-role SELECT only, never validexia_app.
GRANT SELECT ON public.tenants TO validexia_monitoring_owner;

-- Immutable history guard: a period may transition open -> ended exactly
-- once; nothing else may change and deletes are refused.
CREATE FUNCTION public.monitoring_pause_periods_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'monitoring pause history is immutable';
    END IF;
    IF OLD.resumed_at IS NOT NULL OR OLD.closed_at IS NOT NULL THEN
        RAISE EXCEPTION 'monitoring pause history is immutable';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.monitoring_id IS DISTINCT FROM OLD.monitoring_id
       OR NEW.legacy_pause IS DISTINCT FROM OLD.legacy_pause
       OR NEW.paused_at IS DISTINCT FROM OLD.paused_at
       OR NEW.paused_by_user_id IS DISTINCT FROM OLD.paused_by_user_id
       OR NEW.pause_reason IS DISTINCT FROM OLD.pause_reason
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'monitoring pause history is immutable';
    END IF;
    IF NEW.resumed_at IS NULL AND NEW.closed_at IS NULL THEN
        RAISE EXCEPTION 'monitoring pause history is immutable';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.monitoring_pause_periods_guard() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.monitoring_pause_periods_guard() FROM validexia_app;
ALTER FUNCTION public.monitoring_pause_periods_guard() OWNER TO validexia_monitoring_owner;
CREATE TRIGGER monitoring_pause_periods_guard
    BEFORE UPDATE OR DELETE ON public.monitoring_pause_periods
    FOR EACH ROW EXECUTE FUNCTION public.monitoring_pause_periods_guard();

-- Pause now also opens a history period, atomically with the status change.
CREATE OR REPLACE FUNCTION public.pause_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status NOT IN ('ACTIVE') THEN
        RAISE EXCEPTION 'this monitoring record cannot be paused from its current status'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can do this';
    END IF;
    UPDATE public.monitoring_records
    SET status = 'PAUSED', version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    INSERT INTO public.monitoring_pause_periods (
        tenant_id, monitoring_id, paused_at, paused_by_user_id, pause_reason)
    VALUES (p_tenant_id, p_monitoring_id, pg_catalog.now(), p_actor_id, p_reason);
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) TO validexia_app;
ALTER FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) OWNER TO validexia_monitoring_owner;

-- Resume: PAUSED -> ACTIVE only, reason mandatory, state rechecked, next
-- review recomputed from the resume date (never backdated).
CREATE FUNCTION public.resume_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
    v_target_id uuid;
    v_target_terminal boolean;
    v_period_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status <> 'PAUSED' THEN
        RAISE EXCEPTION 'this monitoring record cannot be resumed from its current status'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can do this';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.tenants t
                   WHERE t.id = p_tenant_id AND t.status = 'active') THEN
        RAISE EXCEPTION 'the tenant is not active' USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_record.owner_user_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'the monitoring owner is not an active member of the tenant; reassign first'
            USING ERRCODE = '22023';
    END IF;
    v_target_id := COALESCE(v_record.vendor_id, v_record.fourth_party_id,
                            v_record.arrangement_id, v_record.internal_system_id,
                            v_record.access_grant_id);
    v_target_terminal :=
        CASE v_record.target_type
            WHEN 'VENDOR' THEN EXISTS (
                SELECT 1 FROM public.vendors v
                WHERE v.tenant_id = p_tenant_id AND v.id = v_target_id
                  AND v.status = 'Terminated')
            WHEN 'FOURTH_PARTY' THEN EXISTS (
                SELECT 1 FROM public.fourth_parties f
                WHERE f.tenant_id = p_tenant_id AND f.id = v_target_id
                  AND f.status IN ('REVOKED', 'ENDED'))
            WHEN 'ARRANGEMENT' THEN EXISTS (
                SELECT 1 FROM public.third_party_arrangements a
                WHERE a.tenant_id = p_tenant_id AND a.id = v_target_id
                  AND a.status = 'Ended')
            WHEN 'INTERNAL_SYSTEM' THEN EXISTS (
                SELECT 1 FROM public.internal_systems s
                WHERE s.tenant_id = p_tenant_id AND s.id = v_target_id
                  AND s.status = 'Retired')
            ELSE EXISTS (
                SELECT 1 FROM public.access_grants g
                WHERE g.tenant_id = p_tenant_id AND g.id = v_target_id
                  AND g.lifecycle_status = 'Revoked')
        END;
    IF v_target_terminal THEN
        RAISE EXCEPTION 'the monitored target is in a terminal state and cannot resume monitoring'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM public.monitoring_records m
               WHERE m.tenant_id = p_tenant_id AND m.status = 'ACTIVE'
                 AND m.id <> p_monitoring_id AND m.target_type = v_record.target_type
                 AND COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                              m.internal_system_id, m.access_grant_id) = v_target_id) THEN
        RAISE EXCEPTION 'an active monitoring record already exists for this target';
    END IF;
    UPDATE public.monitoring_records
    SET status = 'ACTIVE',
        next_review_at = (CURRENT_DATE + (CASE v_record.cadence
            WHEN 'WEEKLY' THEN interval '7 days'
            WHEN 'MONTHLY' THEN interval '1 month'
            WHEN 'QUARTERLY' THEN interval '3 months'
            WHEN 'SEMIANNUALLY' THEN interval '6 months'
            ELSE interval '1 year' END))::date,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    SELECT p.id INTO v_period_id
    FROM public.monitoring_pause_periods p
    WHERE p.tenant_id = p_tenant_id AND p.monitoring_id = p_monitoring_id
      AND p.resumed_at IS NULL AND p.closed_at IS NULL
    FOR UPDATE;
    IF FOUND THEN
        UPDATE public.monitoring_pause_periods
        SET resumed_at = pg_catalog.now(), resumed_by_user_id = p_actor_id,
            resume_reason = p_reason
        WHERE id = v_period_id;
    ELSE
        -- Paused before V42: record the resume honestly, pause fields unknown.
        INSERT INTO public.monitoring_pause_periods (
            tenant_id, monitoring_id, legacy_pause,
            resumed_at, resumed_by_user_id, resume_reason)
        VALUES (p_tenant_id, p_monitoring_id, true,
                pg_catalog.now(), p_actor_id, p_reason);
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.resume_monitoring_record(uuid, uuid, int, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resume_monitoring_record(uuid, uuid, int, text, uuid) TO validexia_app;
ALTER FUNCTION public.resume_monitoring_record(uuid, uuid, int, text, uuid) OWNER TO validexia_monitoring_owner;

-- Close now also ends any open pause period (or records a legacy one).
CREATE OR REPLACE FUNCTION public.close_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
    v_period_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status NOT IN ('ACTIVE', 'PAUSED') THEN
        RAISE EXCEPTION 'this monitoring record cannot be closed from its current status'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can do this';
    END IF;
    UPDATE public.monitoring_records
    SET status = 'CLOSED', version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    IF v_record.status = 'PAUSED' THEN
        SELECT p.id INTO v_period_id
        FROM public.monitoring_pause_periods p
        WHERE p.tenant_id = p_tenant_id AND p.monitoring_id = p_monitoring_id
          AND p.resumed_at IS NULL AND p.closed_at IS NULL
        FOR UPDATE;
        IF FOUND THEN
            UPDATE public.monitoring_pause_periods
            SET closed_at = pg_catalog.now(), closed_by_user_id = p_actor_id,
                close_reason = p_reason
            WHERE id = v_period_id;
        ELSE
            INSERT INTO public.monitoring_pause_periods (
                tenant_id, monitoring_id, legacy_pause,
                closed_at, closed_by_user_id, close_reason)
            VALUES (p_tenant_id, p_monitoring_id, true,
                    pg_catalog.now(), p_actor_id, p_reason);
        END IF;
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) TO validexia_app;
ALTER FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) OWNER TO validexia_monitoring_owner;

CREATE FUNCTION public.list_monitoring_pause_periods(p_tenant_id uuid, p_monitoring_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, monitoring_id uuid, legacy_pause boolean,
    paused_at timestamptz, paused_by_user_id uuid, pause_reason text,
    resumed_at timestamptz, resumed_by_user_id uuid, resume_reason text,
    closed_at timestamptz, closed_by_user_id uuid, close_reason text,
    created_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.monitoring_id, p.legacy_pause,
           p.paused_at, p.paused_by_user_id, p.pause_reason,
           p.resumed_at, p.resumed_by_user_id, p.resume_reason,
           p.closed_at, p.closed_by_user_id, p.close_reason, p.created_at
    FROM public.monitoring_pause_periods p
    WHERE p.tenant_id = p_tenant_id AND p.monitoring_id = p_monitoring_id
    ORDER BY p.created_at, p.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_monitoring_pause_periods(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_monitoring_pause_periods(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_monitoring_pause_periods(uuid, uuid, int, int) OWNER TO validexia_monitoring_owner;
