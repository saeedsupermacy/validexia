-- V25: Remediation plans, actions, and human decisions (M3.13).
--
-- SCOPE. An APPROVED assessment finding (V15) may carry ONE active remediation
-- plan. A plan never changes the finding's decision or severity: finding
-- approval, remediation work, and the closure decision are three separate
-- human acts. Actions reaching COMPLETED never auto-close a plan; closure,
-- risk acceptance, rejection of a submission, and reopening are explicit
-- decisions by an independent owner/admin reviewer, recorded append-only in
-- remediation_decisions with reason, decider, timestamp, the submission
-- version decided on, and the previous decision for a reopen.
--
-- LIFECYCLE. Plan: OPEN / IN_PROGRESS / SUBMITTED_FOR_REVIEW / REOPENED /
-- CLOSED / RISK_ACCEPTED. CLOSED and RISK_ACCEPTED are terminal for the
-- cycle; REOPEN starts a new cycle on the same plan and preserves every
-- prior decision. One active (non-terminal) plan per finding is enforced by
-- a partial unique index, not only by an application precheck, so concurrent
-- creates cannot both win. Closed/risk-accepted history stays readable and a
-- new plan may be created for the finding afterwards.
-- Actions: NOT_STARTED / IN_PROGRESS / COMPLETED / BLOCKED. Actions are never
-- deleted (no delete function exists); history is preserved.
--
-- SELF-DECISION. The persisted submitter, the current plan owner, and any
-- action owner may not decide (close / accept risk / reject) that submission.
-- Reassignment never erases the recorded submitter. The decider is always the
-- authenticated actor bound to app.user_id; no client-supplied decider exists
-- in any function signature.
--
-- MATERIAL CHANGE. Editing plan fields/owner/due date/status, or creating /
-- editing an action, while SUBMITTED_FOR_REVIEW withdraws the submission
-- (back to IN_PROGRESS, submitter cleared, version bumped) so a reviewer can
-- never decide on stale content; resubmission is required. Linking or
-- unlinking evidence against a submitted plan does the same (see the
-- replaced V24 functions at the end of this migration).
--
-- EVIDENCE. Reuses M3.12 document_evidence_links with one new target type,
-- REMEDIATION_PLAN. Evidence is supporting material, never proof of
-- resolution; linking never changes plan status by itself (beyond the
-- submission-withdrawal rule above) and unlinking preserves the document.
--
-- TENANCY (M3.11 guarantees). Per-module NOLOGIN owner role, FORCE RLS with
-- the tenant policy on every table, SECURITY DEFINER functions with pinned
-- search_path and the fail-closed tenant guard, actor binding to
-- app.user_id plus active-membership checks on every mutation, and no direct
-- table grants to validexia_app. Audit rows are appended by the application
-- in the same transaction, as in V16/V21/V24.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, then the
-- tables, then the owner role, and restoring the V24 evidence functions and
-- target-type check. Lossless only while no remediation data exists.

DO $$
BEGIN
    CREATE ROLE validexia_remediation_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

-- Composite-FK target for remediation_plans.finding_id. V15 gave findings no
-- (tenant_id, id) unique key; adding one is additive and changes no semantics.
ALTER TABLE public.assessment_findings
    ADD CONSTRAINT assessment_findings_tenant_id_key UNIQUE (tenant_id, id);

-- Tables ------------------------------------------------------------------------

CREATE TABLE public.remediation_plans (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    finding_id uuid NOT NULL,
    title text NOT NULL CHECK (pg_catalog.btrim(title) <> '' AND pg_catalog.length(title) <= 300),
    description text CHECK (description IS NULL OR pg_catalog.length(description) <= 5000),
    status text NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'IN_PROGRESS', 'SUBMITTED_FOR_REVIEW', 'REOPENED',
                          'CLOSED', 'RISK_ACCEPTED')),
    owner_user_id uuid NOT NULL REFERENCES public.users(id),
    due_date date CHECK (due_date IS NULL
                         OR (due_date >= DATE '2000-01-01' AND due_date <= DATE '2100-12-31')),
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    -- Optimistic concurrency: every material mutation bumps version, and every
    -- mutating function requires the caller's expected version.
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    -- Submission identity is persisted, never client-supplied. submission_version
    -- counts submissions over the plan's life; decisions record the one they judged.
    submission_version int NOT NULL DEFAULT 0 CHECK (submission_version >= 0),
    submitted_by_user_id uuid REFERENCES public.users(id),
    submitted_at timestamptz,
    cycle int NOT NULL DEFAULT 1 CHECK (cycle >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, finding_id)
        REFERENCES public.assessment_findings (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_remediation_plans_submission_metadata
        CHECK ((submitted_at IS NULL) = (submitted_by_user_id IS NULL)),
    CONSTRAINT chk_remediation_plans_submitted_state
        CHECK (status <> 'SUBMITTED_FOR_REVIEW' OR submitted_by_user_id IS NOT NULL)
);

-- One ACTIVE plan per finding, enforced by the database. Terminal plans
-- (CLOSED / RISK_ACCEPTED) fall out of the index, so history stays readable
-- and a fresh plan may follow.
CREATE UNIQUE INDEX remediation_plans_one_active_per_finding
    ON public.remediation_plans (tenant_id, finding_id)
    WHERE status NOT IN ('CLOSED', 'RISK_ACCEPTED');
CREATE INDEX remediation_plans_tenant_status_idx
    ON public.remediation_plans (tenant_id, status, created_at DESC);
CREATE INDEX remediation_plans_tenant_owner_idx
    ON public.remediation_plans (tenant_id, owner_user_id);

CREATE TABLE public.remediation_actions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    plan_id uuid NOT NULL,
    title text NOT NULL CHECK (pg_catalog.btrim(title) <> '' AND pg_catalog.length(title) <= 300),
    description text CHECK (description IS NULL OR pg_catalog.length(description) <= 5000),
    status text NOT NULL DEFAULT 'NOT_STARTED'
        CHECK (status IN ('NOT_STARTED', 'IN_PROGRESS', 'COMPLETED', 'BLOCKED')),
    owner_user_id uuid REFERENCES public.users(id),
    due_date date CHECK (due_date IS NULL
                         OR (due_date >= DATE '2000-01-01' AND due_date <= DATE '2100-12-31')),
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id)
        REFERENCES public.remediation_plans (tenant_id, id) ON DELETE RESTRICT
);
CREATE INDEX remediation_actions_plan_idx
    ON public.remediation_actions (tenant_id, plan_id, created_at);

-- Append-only: no update or delete function exists for this table.
CREATE TABLE public.remediation_decisions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    plan_id uuid NOT NULL,
    decision_type text NOT NULL
        CHECK (decision_type IN ('CLOSE_COMPLETED', 'ACCEPT_RISK', 'REJECT_SUBMISSION', 'REOPEN')),
    reason text NOT NULL
        CHECK (pg_catalog.btrim(reason) <> '' AND pg_catalog.length(reason) <= 2000),
    decided_by_user_id uuid NOT NULL REFERENCES public.users(id),
    decided_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    submission_version int NOT NULL CHECK (submission_version >= 0),
    previous_decision_id uuid,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id)
        REFERENCES public.remediation_plans (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, previous_decision_id)
        REFERENCES public.remediation_decisions (tenant_id, id) ON DELETE RESTRICT,
    -- A reopen always names the terminal decision it supersedes; other
    -- decisions never carry a previous-decision reference.
    CONSTRAINT chk_remediation_decisions_previous
        CHECK ((decision_type = 'REOPEN') = (previous_decision_id IS NOT NULL))
);
CREATE INDEX remediation_decisions_plan_idx
    ON public.remediation_decisions (tenant_id, plan_id, decided_at, id);
CREATE INDEX remediation_decisions_tenant_idx
    ON public.remediation_decisions (tenant_id, decided_at DESC, id);

ALTER TABLE public.remediation_plans     OWNER TO validexia_remediation_owner;
ALTER TABLE public.remediation_actions   OWNER TO validexia_remediation_owner;
ALTER TABLE public.remediation_decisions OWNER TO validexia_remediation_owner;

-- Cross-module reads for the owner role only (never validexia_app):
--   memberships            : actor / owner eligibility and reviewer role checks.
--   assessment_findings    : eligibility (Approved only) and finding display fields.
--   assessments            : assessment/vendor context for a finding.
--   document_evidence_links: evidence counts on plan reads.
--   users                  : FK integrity checks.
GRANT SELECT ON public.memberships TO validexia_remediation_owner;
GRANT SELECT ON public.assessment_findings TO validexia_remediation_owner;
GRANT SELECT ON public.assessments TO validexia_remediation_owner;
GRANT SELECT ON public.document_evidence_links TO validexia_remediation_owner;
GRANT SELECT ON public.users TO validexia_remediation_owner;

ALTER TABLE public.remediation_plans     ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.remediation_plans     FORCE ROW LEVEL SECURITY;
ALTER TABLE public.remediation_actions   ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.remediation_actions   FORCE ROW LEVEL SECURITY;
ALTER TABLE public.remediation_decisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.remediation_decisions FORCE ROW LEVEL SECURITY;

CREATE POLICY remediation_plans_owner_tenant ON public.remediation_plans
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY remediation_actions_owner_tenant ON public.remediation_actions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY remediation_decisions_owner_tenant ON public.remediation_decisions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- ---------------------------------------------------------------------------
-- Plan reads. One row shape for list and detail: plan fields plus finding /
-- assessment context, derived overdue, action summary, and evidence count.
-- Overdue is derived (due date before today, plan not terminal); a missing
-- due date is "not scheduled", never overdue. No SLA is inferred.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.list_remediation_plans(
    p_tenant_id uuid, p_status text, p_owner_user_id uuid, p_severity text,
    p_due_before date, p_overdue boolean)
RETURNS TABLE (
    id uuid, tenant_id uuid, finding_id uuid, assessment_id uuid, vendor_id uuid,
    finding_title text, finding_status text, severity text,
    title text, description text, status text, owner_user_id uuid,
    due_date date, overdue boolean, created_by_user_id uuid, version int,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    cycle int, action_total bigint, action_completed bigint, action_blocked bigint,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN
        ('OPEN', 'IN_PROGRESS', 'SUBMITTED_FOR_REVIEW', 'REOPENED', 'CLOSED', 'RISK_ACCEPTED') THEN
        RAISE EXCEPTION 'unknown remediation status' USING ERRCODE = '22023';
    END IF;
    IF p_severity IS NOT NULL AND p_severity NOT IN ('Critical', 'High', 'Medium', 'Low') THEN
        RAISE EXCEPTION 'unknown severity' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.finding_id, f.assessment_id, a.vendor_id,
           f.title, f.status, f.severity,
           p.title, p.description, p.status, p.owner_user_id,
           p.due_date,
           (p.due_date IS NOT NULL AND p.due_date < CURRENT_DATE
            AND p.status NOT IN ('CLOSED', 'RISK_ACCEPTED')),
           p.created_by_user_id, p.version,
           p.submission_version, p.submitted_by_user_id, p.submitted_at,
           p.cycle,
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id),
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id
              AND ra.status = 'COMPLETED'),
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id
              AND ra.status = 'BLOCKED'),
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p.tenant_id AND e.target_type = 'REMEDIATION_PLAN'
              AND e.target_id = p.id AND e.unlinked_at IS NULL),
           p.created_at, p.updated_at
    FROM public.remediation_plans p
    JOIN public.assessment_findings f
      ON f.tenant_id = p.tenant_id AND f.id = p.finding_id
    JOIN public.assessments a
      ON a.tenant_id = f.tenant_id AND a.id = f.assessment_id
    WHERE p.tenant_id = p_tenant_id
      AND (p_status IS NULL OR p.status = p_status)
      AND (p_owner_user_id IS NULL OR p.owner_user_id = p_owner_user_id)
      AND (p_severity IS NULL OR f.severity = p_severity)
      AND (p_due_before IS NULL OR (p.due_date IS NOT NULL AND p.due_date <= p_due_before))
      AND (p_overdue IS NULL
           OR (p.due_date IS NOT NULL AND p.due_date < CURRENT_DATE
               AND p.status NOT IN ('CLOSED', 'RISK_ACCEPTED')) = p_overdue)
    ORDER BY p.created_at DESC, p.id;
END $$;
REVOKE ALL ON FUNCTION public.list_remediation_plans(uuid, text, uuid, text, date, boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_remediation_plans(uuid, text, uuid, text, date, boolean) TO validexia_app;
ALTER FUNCTION public.list_remediation_plans(uuid, text, uuid, text, date, boolean) OWNER TO validexia_remediation_owner;

CREATE FUNCTION public.get_remediation_plan(p_tenant_id uuid, p_plan_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, finding_id uuid, assessment_id uuid, vendor_id uuid,
    finding_title text, finding_status text, severity text,
    title text, description text, status text, owner_user_id uuid,
    due_date date, overdue boolean, created_by_user_id uuid, version int,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    cycle int, action_total bigint, action_completed bigint, action_blocked bigint,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.finding_id, f.assessment_id, a.vendor_id,
           f.title, f.status, f.severity,
           p.title, p.description, p.status, p.owner_user_id,
           p.due_date,
           (p.due_date IS NOT NULL AND p.due_date < CURRENT_DATE
            AND p.status NOT IN ('CLOSED', 'RISK_ACCEPTED')),
           p.created_by_user_id, p.version,
           p.submission_version, p.submitted_by_user_id, p.submitted_at,
           p.cycle,
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id),
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id
              AND ra.status = 'COMPLETED'),
           (SELECT pg_catalog.count(*) FROM public.remediation_actions ra
            WHERE ra.tenant_id = p.tenant_id AND ra.plan_id = p.id
              AND ra.status = 'BLOCKED'),
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p.tenant_id AND e.target_type = 'REMEDIATION_PLAN'
              AND e.target_id = p.id AND e.unlinked_at IS NULL),
           p.created_at, p.updated_at
    FROM public.remediation_plans p
    JOIN public.assessment_findings f
      ON f.tenant_id = p.tenant_id AND f.id = p.finding_id
    JOIN public.assessments a
      ON a.tenant_id = f.tenant_id AND a.id = f.assessment_id
    WHERE p.tenant_id = p_tenant_id AND p.id = p_plan_id;
END $$;
REVOKE ALL ON FUNCTION public.get_remediation_plan(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_remediation_plan(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_remediation_plan(uuid, uuid) OWNER TO validexia_remediation_owner;

-- Approved findings that may receive a plan, with whether one is already
-- active. Pending/rejected/draft findings never appear here.
CREATE FUNCTION public.list_eligible_remediation_findings(p_tenant_id uuid)
RETURNS TABLE (
    finding_id uuid, assessment_id uuid, vendor_id uuid, title text,
    severity text, finding_type text, status text, decided_at timestamptz,
    has_active_plan boolean, active_plan_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT f.id, f.assessment_id, a.vendor_id, f.title, f.severity,
           f.finding_type, f.status, f.decided_at,
           (p.id IS NOT NULL), p.id
    FROM public.assessment_findings f
    JOIN public.assessments a
      ON a.tenant_id = f.tenant_id AND a.id = f.assessment_id
    LEFT JOIN public.remediation_plans p
      ON p.tenant_id = f.tenant_id AND p.finding_id = f.id
     AND p.status NOT IN ('CLOSED', 'RISK_ACCEPTED')
    WHERE f.tenant_id = p_tenant_id AND f.status = 'Approved'
    ORDER BY f.created_at DESC, f.id;
END $$;
REVOKE ALL ON FUNCTION public.list_eligible_remediation_findings(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_eligible_remediation_findings(uuid) TO validexia_app;
ALTER FUNCTION public.list_eligible_remediation_findings(uuid) OWNER TO validexia_remediation_owner;

-- ---------------------------------------------------------------------------
-- Plan create / update.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.create_remediation_plan(
    p_tenant_id uuid, p_finding_id uuid, p_title text, p_description text,
    p_owner_user_id uuid, p_due_date date, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_finding_status text;
    v_id uuid;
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
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    SELECT f.status INTO v_finding_status
    FROM public.assessment_findings f
    WHERE f.id = p_finding_id AND f.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'finding not found in tenant';
    END IF;
    IF v_finding_status <> 'Approved' THEN
        RAISE EXCEPTION 'only an approved finding can have a remediation plan'
            USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
          AND m.status = 'active') THEN
        RAISE EXCEPTION 'plan owner is not an active member of the tenant'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM public.remediation_plans p
               WHERE p.tenant_id = p_tenant_id AND p.finding_id = p_finding_id
                 AND p.status NOT IN ('CLOSED', 'RISK_ACCEPTED')) THEN
        RAISE EXCEPTION 'an active remediation plan already exists for this finding';
    END IF;
    -- The partial unique index is the real guard under concurrency; the
    -- precheck above only produces the friendlier message in the common case.
    INSERT INTO public.remediation_plans (
        tenant_id, finding_id, title, description, owner_user_id, due_date,
        created_by_user_id)
    VALUES (
        p_tenant_id, p_finding_id, pg_catalog.btrim(p_title), p_description,
        p_owner_user_id, p_due_date, p_actor_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_remediation_plan(uuid, uuid, text, text, uuid, date, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_remediation_plan(uuid, uuid, text, text, uuid, date, uuid) TO validexia_app;
ALTER FUNCTION public.create_remediation_plan(uuid, uuid, text, text, uuid, date, uuid) OWNER TO validexia_remediation_owner;

-- Full-replace patch of the editable plan fields. Status may only move
-- OPEN -> IN_PROGRESS or REOPENED -> IN_PROGRESS here; submission and every
-- decision go through their own functions. Owner reassignment is manager
-- (owner/admin) only and requires a reason, as does a due-date change.
-- Returns false when nothing actually changed (no version bump, no audit).
CREATE FUNCTION public.update_remediation_plan(
    p_tenant_id uuid, p_plan_id uuid, p_expected_version int, p_title text,
    p_description text, p_owner_user_id uuid, p_due_date date, p_status text,
    p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.remediation_plans%ROWTYPE;
    v_manager boolean;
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
    v_manager := v_role IN ('owner', 'admin');
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.remediation_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation plan not found in tenant';
    END IF;
    IF v_plan.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the plan changed since it was read';
    END IF;
    IF v_plan.status IN ('CLOSED', 'RISK_ACCEPTED') THEN
        RAISE EXCEPTION 'a closed or risk-accepted plan cannot be edited; reopen it first'
            USING ERRCODE = '22023';
    END IF;
    IF NOT v_manager AND p_actor_id <> v_plan.owner_user_id
       AND p_actor_id <> v_plan.created_by_user_id THEN
        RAISE EXCEPTION 'only the plan owner, its creator, or a manager can edit this plan';
    END IF;
    IF p_status IS NULL OR p_status NOT IN ('OPEN', 'IN_PROGRESS', 'REOPENED') THEN
        RAISE EXCEPTION 'plan status can only be set to OPEN, IN_PROGRESS, or REOPENED here'
            USING ERRCODE = '22023';
    END IF;
    IF p_status <> v_plan.status
       AND NOT (v_plan.status IN ('OPEN', 'REOPENED', 'SUBMITTED_FOR_REVIEW')
                AND p_status = 'IN_PROGRESS') THEN
        RAISE EXCEPTION 'invalid plan status transition' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id IS NULL THEN
        RAISE EXCEPTION 'plan owner is required' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id <> v_plan.owner_user_id THEN
        IF NOT v_manager THEN
            RAISE EXCEPTION 'only a manager (owner or admin) can reassign the plan owner';
        END IF;
        IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
            RAISE EXCEPTION 'a reason is required to reassign the plan owner'
                USING ERRCODE = '22023';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM public.memberships m
                       WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
                         AND m.status = 'active') THEN
            RAISE EXCEPTION 'plan owner is not an active member of the tenant'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF p_due_date IS DISTINCT FROM v_plan.due_date
       AND (p_reason IS NULL OR pg_catalog.btrim(p_reason) = '') THEN
        RAISE EXCEPTION 'a reason is required to change the due date' USING ERRCODE = '22023';
    END IF;
    IF pg_catalog.btrim(p_title) = v_plan.title
       AND p_description IS NOT DISTINCT FROM v_plan.description
       AND p_owner_user_id = v_plan.owner_user_id
       AND p_due_date IS NOT DISTINCT FROM v_plan.due_date
       AND p_status = v_plan.status THEN
        RETURN false;
    END IF;
    UPDATE public.remediation_plans
    SET title = pg_catalog.btrim(p_title),
        description = p_description,
        owner_user_id = p_owner_user_id,
        due_date = p_due_date,
        -- A material change withdraws any live submission.
        status = CASE WHEN v_plan.status = 'SUBMITTED_FOR_REVIEW'
                      THEN 'IN_PROGRESS' ELSE p_status END,
        submitted_by_user_id = CASE WHEN v_plan.status = 'SUBMITTED_FOR_REVIEW'
                                    THEN NULL ELSE submitted_by_user_id END,
        submitted_at = CASE WHEN v_plan.status = 'SUBMITTED_FOR_REVIEW'
                            THEN NULL ELSE submitted_at END,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_remediation_plan(uuid, uuid, int, text, text, uuid, date, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_remediation_plan(uuid, uuid, int, text, text, uuid, date, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_remediation_plan(uuid, uuid, int, text, text, uuid, date, text, text, uuid) OWNER TO validexia_remediation_owner;

-- ---------------------------------------------------------------------------
-- Actions.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.list_remediation_actions(p_tenant_id uuid, p_plan_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, title text, description text,
    status text, owner_user_id uuid, due_date date, overdue boolean,
    created_by_user_id uuid, version int, created_at timestamptz,
    updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT ra.id, ra.tenant_id, ra.plan_id, ra.title, ra.description,
           ra.status, ra.owner_user_id, ra.due_date,
           (ra.due_date IS NOT NULL AND ra.due_date < CURRENT_DATE
            AND ra.status <> 'COMPLETED'),
           ra.created_by_user_id, ra.version, ra.created_at, ra.updated_at
    FROM public.remediation_actions ra
    WHERE ra.tenant_id = p_tenant_id AND ra.plan_id = p_plan_id
    ORDER BY ra.created_at, ra.id;
END $$;
REVOKE ALL ON FUNCTION public.list_remediation_actions(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_remediation_actions(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_remediation_actions(uuid, uuid) OWNER TO validexia_remediation_owner;

CREATE FUNCTION public.create_remediation_action(
    p_tenant_id uuid, p_plan_id uuid, p_title text, p_description text,
    p_owner_user_id uuid, p_due_date date, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.remediation_plans%ROWTYPE;
    v_id uuid;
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
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.remediation_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation plan not found in tenant';
    END IF;
    IF v_plan.status IN ('CLOSED', 'RISK_ACCEPTED') THEN
        RAISE EXCEPTION 'a closed or risk-accepted plan cannot gain actions; reopen it first'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_plan.owner_user_id
       AND p_actor_id <> v_plan.created_by_user_id THEN
        RAISE EXCEPTION 'only the plan owner, its creator, or a manager can add actions';
    END IF;
    IF p_owner_user_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
          AND m.status = 'active') THEN
        RAISE EXCEPTION 'action owner is not an active member of the tenant'
            USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.remediation_actions (
        tenant_id, plan_id, title, description, owner_user_id, due_date,
        created_by_user_id)
    VALUES (
        p_tenant_id, p_plan_id, pg_catalog.btrim(p_title), p_description,
        p_owner_user_id, p_due_date, p_actor_id)
    RETURNING id INTO v_id;
    -- Material change: withdraw any live submission, bump the plan version.
    IF v_plan.status = 'SUBMITTED_FOR_REVIEW' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_plan_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    ELSE
        UPDATE public.remediation_plans
        SET version = version + 1, updated_at = pg_catalog.now()
        WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    END IF;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_remediation_action(uuid, uuid, text, text, uuid, date, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_remediation_action(uuid, uuid, text, text, uuid, date, uuid) TO validexia_app;
ALTER FUNCTION public.create_remediation_action(uuid, uuid, text, text, uuid, date, uuid) OWNER TO validexia_remediation_owner;

-- Full-replace patch of one action. The action owner, plan owner, creator,
-- or a manager may edit progress fields; reassigning the action owner is
-- manager-only with a reason, as is a due-date change. Returns false when
-- nothing changed.
CREATE FUNCTION public.update_remediation_action(
    p_tenant_id uuid, p_plan_id uuid, p_action_id uuid, p_expected_version int,
    p_title text, p_description text, p_owner_user_id uuid, p_due_date date,
    p_status text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_manager boolean;
    v_plan public.remediation_plans%ROWTYPE;
    v_action public.remediation_actions%ROWTYPE;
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
    v_manager := v_role IN ('owner', 'admin');
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    IF p_status IS NULL OR p_status NOT IN
        ('NOT_STARTED', 'IN_PROGRESS', 'COMPLETED', 'BLOCKED') THEN
        RAISE EXCEPTION 'unknown action status' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.remediation_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation plan not found in tenant';
    END IF;
    IF v_plan.status IN ('CLOSED', 'RISK_ACCEPTED') THEN
        RAISE EXCEPTION 'a closed or risk-accepted plan cannot be edited; reopen it first'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_action
    FROM public.remediation_actions ra
    WHERE ra.id = p_action_id AND ra.tenant_id = p_tenant_id AND ra.plan_id = p_plan_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation action not found in tenant';
    END IF;
    IF v_action.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the action changed since it was read';
    END IF;
    IF NOT v_manager AND p_actor_id IS DISTINCT FROM v_action.owner_user_id
       AND p_actor_id <> v_plan.owner_user_id
       AND p_actor_id <> v_plan.created_by_user_id THEN
        RAISE EXCEPTION 'only the action owner, plan owner, creator, or a manager can edit this action';
    END IF;
    IF p_owner_user_id IS DISTINCT FROM v_action.owner_user_id THEN
        IF NOT v_manager THEN
            RAISE EXCEPTION 'only a manager (owner or admin) can reassign the action owner';
        END IF;
        IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
            RAISE EXCEPTION 'a reason is required to reassign the action owner'
                USING ERRCODE = '22023';
        END IF;
        IF p_owner_user_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM public.memberships m
            WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
              AND m.status = 'active') THEN
            RAISE EXCEPTION 'action owner is not an active member of the tenant'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF p_due_date IS DISTINCT FROM v_action.due_date
       AND (p_reason IS NULL OR pg_catalog.btrim(p_reason) = '') THEN
        RAISE EXCEPTION 'a reason is required to change the due date' USING ERRCODE = '22023';
    END IF;
    IF pg_catalog.btrim(p_title) = v_action.title
       AND p_description IS NOT DISTINCT FROM v_action.description
       AND p_owner_user_id IS NOT DISTINCT FROM v_action.owner_user_id
       AND p_due_date IS NOT DISTINCT FROM v_action.due_date
       AND p_status = v_action.status THEN
        RETURN false;
    END IF;
    UPDATE public.remediation_actions
    SET title = pg_catalog.btrim(p_title),
        description = p_description,
        owner_user_id = p_owner_user_id,
        due_date = p_due_date,
        status = p_status,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_action_id AND tenant_id = p_tenant_id;
    IF v_plan.status = 'SUBMITTED_FOR_REVIEW' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_plan_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    ELSE
        UPDATE public.remediation_plans
        SET version = version + 1, updated_at = pg_catalog.now()
        WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_remediation_action(uuid, uuid, uuid, int, text, text, uuid, date, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_remediation_action(uuid, uuid, uuid, int, text, text, uuid, date, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_remediation_action(uuid, uuid, uuid, int, text, text, uuid, date, text, text, uuid) OWNER TO validexia_remediation_owner;

-- ---------------------------------------------------------------------------
-- Submission and decisions.
-- ---------------------------------------------------------------------------

-- Submits the plan for independent review. Requires an active plan with at
-- least one action and a still-active plan owner; the submitter is the plan
-- owner or a manager. No evidence is mandated (none is required by policy);
-- the reviewer sees linked evidence or its absence. Records the submission
-- version and submitter identity. Returns the new submission version.
CREATE FUNCTION public.submit_remediation_plan(
    p_tenant_id uuid, p_plan_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.remediation_plans%ROWTYPE;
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
    SELECT * INTO v_plan
    FROM public.remediation_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation plan not found in tenant';
    END IF;
    IF v_plan.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the plan changed since it was read';
    END IF;
    IF v_plan.status NOT IN ('OPEN', 'IN_PROGRESS', 'REOPENED') THEN
        RAISE EXCEPTION 'only an open, in-progress, or reopened plan can be submitted'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_plan.owner_user_id THEN
        RAISE EXCEPTION 'only the plan owner or a manager can submit this plan';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_plan.owner_user_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'the plan owner is no longer an active member; reassign the plan first'
            USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.remediation_actions ra
                   WHERE ra.tenant_id = p_tenant_id AND ra.plan_id = p_plan_id) THEN
        RAISE EXCEPTION 'a plan needs at least one action before it can be submitted'
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.remediation_plans
    SET status = 'SUBMITTED_FOR_REVIEW',
        submission_version = submission_version + 1,
        submitted_by_user_id = p_actor_id,
        submitted_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_plan_id AND tenant_id = p_tenant_id
    RETURNING submission_version INTO v_plan.submission_version;
    RETURN v_plan.submission_version;
END $$;
REVOKE ALL ON FUNCTION public.submit_remediation_plan(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.submit_remediation_plan(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.submit_remediation_plan(uuid, uuid, int, uuid) OWNER TO validexia_remediation_owner;

-- Records one human decision and the resulting status change atomically:
-- the decision row insert and the plan update commit or roll back together,
-- under the plan row lock with an optimistic-version check, so a duplicate
-- decision cannot land. Deciders are owner/admin only (the existing reviewer
-- gate; no new role exists). CLOSE_COMPLETED / ACCEPT_RISK /
-- REJECT_SUBMISSION require a live submission and an independent decider
-- (not the submitter, plan owner, or any action owner). ACCEPT_RISK records
-- that residual risk remains; the finding and its severity are untouched.
-- REJECT_SUBMISSION returns the plan to IN_PROGRESS. REOPEN applies to a
-- terminal plan, names the previous decision, and starts a new cycle.
CREATE FUNCTION public.decide_remediation_plan(
    p_tenant_id uuid, p_plan_id uuid, p_expected_version int,
    p_decision_type text, p_reason text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.remediation_plans%ROWTYPE;
    v_previous uuid;
    v_decision_id uuid;
    v_new_status text;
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
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'deciding requires an owner or admin role in this tenant';
    END IF;
    IF p_decision_type IS NULL OR p_decision_type NOT IN
        ('CLOSE_COMPLETED', 'ACCEPT_RISK', 'REJECT_SUBMISSION', 'REOPEN') THEN
        RAISE EXCEPTION 'unknown decision type' USING ERRCODE = '22023';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required for every decision' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.remediation_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'remediation plan not found in tenant';
    END IF;
    IF v_plan.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the plan changed since it was read';
    END IF;
    IF p_decision_type = 'REOPEN' THEN
        IF v_plan.status NOT IN ('CLOSED', 'RISK_ACCEPTED') THEN
            RAISE EXCEPTION 'only a closed or risk-accepted plan can be reopened'
                USING ERRCODE = '22023';
        END IF;
        SELECT d.id INTO v_previous
        FROM public.remediation_decisions d
        WHERE d.tenant_id = p_tenant_id AND d.plan_id = p_plan_id
        ORDER BY d.decided_at DESC, d.id DESC
        LIMIT 1;
        IF v_previous IS NULL THEN
            RAISE EXCEPTION 'a terminal plan without a decision cannot be reopened'
                USING ERRCODE = '22023';
        END IF;
        v_new_status := 'REOPENED';
    ELSE
        IF v_plan.status <> 'SUBMITTED_FOR_REVIEW' THEN
            RAISE EXCEPTION 'there is no live submission to decide on' USING ERRCODE = '22023';
        END IF;
        IF p_actor_id = v_plan.submitted_by_user_id
           OR p_actor_id = v_plan.owner_user_id
           OR EXISTS (SELECT 1 FROM public.remediation_actions ra
                      WHERE ra.tenant_id = p_tenant_id AND ra.plan_id = p_plan_id
                        AND ra.owner_user_id = p_actor_id) THEN
            RAISE EXCEPTION 'self-decision is not allowed: the submitter, plan owner, and action owners cannot decide this submission';
        END IF;
        v_previous := NULL;
        v_new_status := CASE p_decision_type
            WHEN 'CLOSE_COMPLETED' THEN 'CLOSED'
            WHEN 'ACCEPT_RISK' THEN 'RISK_ACCEPTED'
            ELSE 'IN_PROGRESS'
        END;
    END IF;
    INSERT INTO public.remediation_decisions (
        tenant_id, plan_id, decision_type, reason, decided_by_user_id,
        submission_version, previous_decision_id)
    VALUES (
        p_tenant_id, p_plan_id, p_decision_type, pg_catalog.btrim(p_reason),
        p_actor_id, v_plan.submission_version, v_previous)
    RETURNING id INTO v_decision_id;
    UPDATE public.remediation_plans
    SET status = v_new_status,
        submitted_by_user_id = CASE WHEN p_decision_type = 'REJECT_SUBMISSION'
                                    THEN NULL ELSE submitted_by_user_id END,
        submitted_at = CASE WHEN p_decision_type = 'REJECT_SUBMISSION'
                            THEN NULL ELSE submitted_at END,
        cycle = CASE WHEN p_decision_type = 'REOPEN' THEN cycle + 1 ELSE cycle END,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    RETURN v_decision_id;
END $$;
REVOKE ALL ON FUNCTION public.decide_remediation_plan(uuid, uuid, int, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.decide_remediation_plan(uuid, uuid, int, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.decide_remediation_plan(uuid, uuid, int, text, text, uuid) OWNER TO validexia_remediation_owner;

-- Decision history, stable order (decided_at, id). p_plan_id NULL reads the
-- tenant-wide history for the Decisions workspace; limit/offset are clamped.
CREATE FUNCTION public.list_remediation_decisions(
    p_tenant_id uuid, p_plan_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, plan_title text, plan_status text,
    finding_id uuid, finding_title text, severity text, decision_type text,
    reason text, decided_by_user_id uuid, decided_at timestamptz,
    submission_version int, previous_decision_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT d.id, d.tenant_id, d.plan_id, p.title, p.status,
           p.finding_id, f.title, f.severity, d.decision_type,
           d.reason, d.decided_by_user_id, d.decided_at,
           d.submission_version, d.previous_decision_id
    FROM public.remediation_decisions d
    JOIN public.remediation_plans p
      ON p.tenant_id = d.tenant_id AND p.id = d.plan_id
    JOIN public.assessment_findings f
      ON f.tenant_id = p.tenant_id AND f.id = p.finding_id
    WHERE d.tenant_id = p_tenant_id
      AND (p_plan_id IS NULL OR d.plan_id = p_plan_id)
    ORDER BY d.decided_at, d.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_remediation_decisions(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_remediation_decisions(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_remediation_decisions(uuid, uuid, int, int) OWNER TO validexia_remediation_owner;

-- ---------------------------------------------------------------------------
-- Evidence target extension (M3.12): REMEDIATION_PLAN joins the target types.
-- The three V24 functions are replaced with identical bodies plus the new
-- branch; vendor consistency resolves through plan -> finding -> assessment.
-- Linking/unlinking evidence on a SUBMITTED plan withdraws the submission
-- (material change), which needs a narrow column grant to the documents
-- owner; the plan's FORCE RLS policy still binds it to the tenant context.
-- ---------------------------------------------------------------------------

ALTER TABLE public.document_evidence_links
    DROP CONSTRAINT IF EXISTS document_evidence_links_target_type_check;
ALTER TABLE public.document_evidence_links
    ADD CONSTRAINT document_evidence_links_target_type_check
    CHECK (target_type IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                           'REMEDIATION_PLAN'));

GRANT SELECT ON public.remediation_plans TO validexia_documents_owner;
GRANT SELECT ON public.assessment_findings TO validexia_documents_owner;
GRANT UPDATE (status, submitted_by_user_id, submitted_at, version, updated_at)
    ON public.remediation_plans TO validexia_documents_owner;

CREATE OR REPLACE FUNCTION public.link_document_evidence(
    p_tenant_id uuid, p_document_id uuid, p_target_type text, p_target_id uuid,
    p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_doc_status text;
    v_doc_vendor uuid;
    v_target_vendor uuid;
    v_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    v_actor := pg_catalog.current_setting('app.user_id', true)::uuid;
    IF p_actor_id IS DISTINCT FROM v_actor THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_actor AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_target_type IS NULL
       OR p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                                'REMEDIATION_PLAN') THEN
        RAISE EXCEPTION 'unknown evidence target type' USING ERRCODE = '22023';
    END IF;
    SELECT d.processing_status, d.vendor_id INTO v_doc_status, v_doc_vendor
    FROM public.documents d
    WHERE d.id = p_document_id AND d.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'document not found in tenant';
    END IF;
    IF v_doc_status <> 'Ready' THEN
        RAISE EXCEPTION 'document is not Ready';
    END IF;
    IF p_target_type = 'VENDOR' THEN
        SELECT v.id INTO v_target_vendor
        FROM public.vendors v
        WHERE v.id = p_target_id AND v.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'vendor not found in tenant';
        END IF;
    ELSIF p_target_type = 'ARRANGEMENT' THEN
        SELECT a.vendor_id INTO v_target_vendor
        FROM public.third_party_arrangements a
        WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'arrangement not found in tenant';
        END IF;
    ELSIF p_target_type = 'ASSESSMENT' THEN
        SELECT a.vendor_id INTO v_target_vendor
        FROM public.assessments a
        WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'assessment not found in tenant';
        END IF;
    ELSIF p_target_type = 'REMEDIATION_PLAN' THEN
        SELECT a.vendor_id INTO v_target_vendor
        FROM public.remediation_plans p
        JOIN public.assessment_findings f
          ON f.tenant_id = p.tenant_id AND f.id = p.finding_id
        JOIN public.assessments a
          ON a.tenant_id = f.tenant_id AND a.id = f.assessment_id
        WHERE p.id = p_target_id AND p.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'remediation plan not found in tenant';
        END IF;
    ELSE
        IF NOT EXISTS (SELECT 1 FROM public.fourth_parties f
                       WHERE f.id = p_target_id AND f.tenant_id = p_tenant_id) THEN
            RAISE EXCEPTION 'fourth party not found in tenant';
        END IF;
        v_target_vendor := NULL;
    END IF;
    IF v_doc_vendor IS NOT NULL AND v_target_vendor IS NOT NULL
       AND v_doc_vendor IS DISTINCT FROM v_target_vendor THEN
        RAISE EXCEPTION 'document belongs to a different vendor';
    END IF;
    IF EXISTS (SELECT 1 FROM public.document_evidence_links e
               WHERE e.tenant_id = p_tenant_id AND e.document_id = p_document_id
                 AND e.target_type = p_target_type AND e.target_id = p_target_id
                 AND e.unlinked_at IS NULL) THEN
        RAISE EXCEPTION 'evidence is already linked to this record';
    END IF;
    INSERT INTO public.document_evidence_links (
        tenant_id, document_id, target_type, target_id, linked_by_user_id)
    VALUES (p_tenant_id, p_document_id, p_target_type, p_target_id, v_actor)
    RETURNING id INTO v_id;
    -- Material change to a submitted plan: withdraw the submission so the
    -- reviewer never decides on a different evidence set than was submitted.
    IF p_target_type = 'REMEDIATION_PLAN' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_target_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    END IF;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) OWNER TO validexia_documents_owner;

CREATE OR REPLACE FUNCTION public.unlink_document_evidence(
    p_tenant_id uuid, p_link_id uuid, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_unlinked_at timestamptz;
    v_target_type text;
    v_target_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    v_actor := pg_catalog.current_setting('app.user_id', true)::uuid;
    IF p_actor_id IS DISTINCT FROM v_actor THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_actor AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    SELECT e.unlinked_at, e.target_type, e.target_id
    INTO v_unlinked_at, v_target_type, v_target_id
    FROM public.document_evidence_links e
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'evidence link not found in tenant';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN false;
    END IF;
    UPDATE public.document_evidence_links e
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id;
    IF v_target_type = 'REMEDIATION_PLAN' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = v_target_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) OWNER TO validexia_documents_owner;

CREATE OR REPLACE FUNCTION public.list_documents_page(
    p_tenant_id uuid, p_vendor_id uuid, p_file_name text, p_file_type text,
    p_uploaded_by_user_id uuid, p_created_from timestamptz, p_created_to timestamptz,
    p_target_type text, p_target_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, vendor_id uuid, file_name text, file_type text,
    file_size bigint, sha256 text, storage_key text, processing_status text,
    page_count int, uploaded_by_user_id uuid, created_at timestamptz,
    updated_at timestamptz, total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_target_type IS NOT NULL
       AND p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                                 'REMEDIATION_PLAN') THEN
        RAISE EXCEPTION 'unknown evidence target type' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT d.id, d.tenant_id, d.vendor_id, d.file_name, d.file_type, d.file_size,
           d.sha256, d.storage_key, d.processing_status, d.page_count,
           d.uploaded_by_user_id, d.created_at, d.updated_at,
           pg_catalog.count(*) OVER ()
    FROM public.documents d
    WHERE d.tenant_id = p_tenant_id
      AND (p_vendor_id IS NULL OR d.vendor_id = p_vendor_id)
      AND (p_file_name IS NULL
           OR pg_catalog.strpos(pg_catalog.lower(d.file_name),
                                pg_catalog.lower(p_file_name)) > 0)
      AND (p_file_type IS NULL OR d.file_type = p_file_type)
      AND (p_uploaded_by_user_id IS NULL OR d.uploaded_by_user_id = p_uploaded_by_user_id)
      AND (p_created_from IS NULL OR d.created_at >= p_created_from)
      AND (p_created_to IS NULL OR d.created_at <= p_created_to)
      AND (p_target_type IS NULL OR p_target_id IS NULL
           OR EXISTS (SELECT 1 FROM public.document_evidence_links e
                      WHERE e.tenant_id = p_tenant_id AND e.document_id = d.id
                        AND e.target_type = p_target_type AND e.target_id = p_target_id
                        AND e.unlinked_at IS NULL)
           OR (p_target_type = 'VENDOR' AND d.vendor_id = p_target_id))
    ORDER BY d.created_at DESC, d.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 25), 1), 100)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_documents_page(uuid, uuid, text, text, uuid, timestamptz, timestamptz, text, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_documents_page(uuid, uuid, text, text, uuid, timestamptz, timestamptz, text, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_documents_page(uuid, uuid, text, text, uuid, timestamptz, timestamptz, text, uuid, int, int) OWNER TO validexia_documents_owner;
