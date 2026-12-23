-- V29: Decision execution and follow-through (M3.19).
--
-- SCOPE AND BOUNDARY. M3.18 package approval confirms independent review of a
-- proposal; it is NOT an execution command. This migration adds the narrow,
-- explicit follow-through layer: from an APPROVED package (identifiable
-- approved submission version, independent manager approval) a human drafts
-- an execution plan of individually proposed instructions, a manager who did
-- not author an instruction separately authorizes it, and only then may a
-- human execute it through the existing M3.13 remediation / M3.14 monitoring
-- workflows. Nothing executes automatically on approval, authorization, or
-- any schedule; there is no workflow engine, queue, bus, background job,
-- notification, AI step, or external call.
--
-- CAPABILITY ALLOWLIST (verified against V25/V26 operations and their
-- authorization rules; anything else is rejected, never simulated):
--   REMEDIATION_PLAN_CREATE      -> create_remediation_plan (approved finding
--                                   only, one active plan per finding)
--   REMEDIATION_ACTION_CREATE    -> create_remediation_action
--   REMEDIATION_OWNER_ASSIGN     -> update_remediation_plan owner change
--                                   (manager-only, reason required)
--   MONITORING_OWNER_ASSIGN      -> update_monitoring_record owner change
--                                   (manager-only, reason required)
--   MONITORING_CADENCE_CHANGE    -> update_monitoring_record cadence change
--                                   (reason required)
--   MONITORING_FOLLOW_UP_REVIEW  -> create_monitoring_review
-- Risk acceptance is NOT an execution action: it stays with the M3.13
-- remediation decision workflow and is never duplicated here. Grant
-- revocation and vendor status changes are excluded (no verified safe
-- operation is wired to this layer) and are rejected as unsupported.
--
-- MODEL. scenario_execution_plans binds one tenant package to the exact
-- approved submission version and approval decision it follows through.
-- scenario_execution_instructions carries one proposed action: allowlisted
-- action type, typed target, bounded allowlisted parameters (no secrets, no
-- arbitrary payloads), a tenant-scoped idempotency key, and the
-- creator/authorizer/executor provenance. Parameters are immutable once an
-- instruction leaves PROPOSED (trigger-enforced); changing them means
-- cancelling and proposing a new instruction. scenario_execution_history is
-- append-only (trigger-enforced) and records every transition with its
-- actor, so authorization and execution stay visibly distinct acts.
--
-- LIFECYCLES. Plan: DRAFT / READY / PARTIALLY_EXECUTED / COMPLETED /
-- CANCELLED / BLOCKED, derived by the application from instruction states
-- after every transition and persisted through one function. CANCELLED is
-- terminal (trigger-enforced); COMPLETED means every instruction succeeded
-- or was explicitly cancelled, and proposing a further instruction reopens
-- the plan through the same derivation (follow-through continues).
-- Instruction: PROPOSED ->
-- AUTHORIZED -> EXECUTING -> SUCCEEDED / FAILED / BLOCKED; FAILED and
-- BLOCKED may be explicitly retried (back through EXECUTING) or cancelled;
-- PROPOSED / AUTHORIZED may be cancelled; SUCCEEDED is terminal and can
-- never be cancelled, deleted, or silently re-executed. There is no generic
-- status patch: every transition is its own function.
--
-- IDEMPOTENCY AND CLAIM. (tenant_id, idempotency_key) is unique; replaying
-- an instruction creation with the same key and identical content returns
-- the existing instruction, and reusing the key for different content is
-- rejected. Execution claims the instruction row FOR UPDATE inside the
-- execution transaction, so a concurrent or double execution serializes on
-- the lock and then observes the committed outcome: retrying after success
-- returns the original result and creates no second domain record. The
-- domain operation, its audit append, the instruction outcome, and the
-- history append commit in that same transaction (the application runs the
-- domain operation under a savepoint so a domain failure can be recorded as
-- FAILED/BLOCKED without losing the outcome record). Compensation/undo of a
-- succeeded instruction is not supported and is never simulated.
--
-- TENANCY (M3.11 guarantees). Per-module NOLOGIN owner role, FORCE RLS with
-- the tenant policy on every table, SECURITY DEFINER functions with pinned
-- search_path and the inlined fail-closed tenant/actor guards, composite
-- tenant foreign keys, and no direct table grants to validexia_app. The
-- owner role may read memberships and the M3.18 package/decision tables
-- (eligibility revalidation only); it never writes them, so package
-- snapshots and decisions are unchanged by execution. Target existence and
-- state are validated by the application through the owning modules and
-- again inside the V25/V26 domain functions at execution time.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, then the
-- tables and owner role. Lossless only while no execution data exists; the
-- domain records created by executed instructions are ordinary M3.13/M3.14
-- records and are not removed by any rollback.

DO $$
BEGIN
    CREATE ROLE validexia_scenario_execution_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

-- Tables ------------------------------------------------------------------------

CREATE TABLE public.scenario_execution_plans (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    package_id uuid NOT NULL,
    -- The exact approved submission version and approval decision this plan
    -- follows through; a revised package version needs its own approval and
    -- its own plan.
    approved_submission_version int NOT NULL CHECK (approved_submission_version >= 1),
    approval_decision_id uuid NOT NULL,
    status text NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'READY', 'PARTIALLY_EXECUTED', 'COMPLETED',
                          'CANCELLED', 'BLOCKED')),
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    cancelled_by_user_id uuid REFERENCES public.users(id),
    cancelled_at timestamptz,
    cancel_reason text
        CHECK (cancel_reason IS NULL OR pg_catalog.length(cancel_reason) <= 2000),
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, package_id)
        REFERENCES public.scenario_decision_packages (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, approval_decision_id)
        REFERENCES public.scenario_decision_package_decisions (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_scenario_execution_plans_cancellation_metadata
        CHECK ((cancelled_at IS NULL) = (cancelled_by_user_id IS NULL))
);
CREATE INDEX scenario_execution_plans_tenant_package_idx
    ON public.scenario_execution_plans (tenant_id, package_id, created_at DESC);
CREATE INDEX scenario_execution_plans_tenant_status_idx
    ON public.scenario_execution_plans (tenant_id, status, created_at DESC);

CREATE TABLE public.scenario_execution_instructions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    plan_id uuid NOT NULL,
    action_type text NOT NULL
        CHECK (action_type IN ('REMEDIATION_PLAN_CREATE', 'REMEDIATION_ACTION_CREATE',
                               'REMEDIATION_OWNER_ASSIGN', 'MONITORING_OWNER_ASSIGN',
                               'MONITORING_CADENCE_CHANGE',
                               'MONITORING_FOLLOW_UP_REVIEW')),
    target_type text NOT NULL
        CHECK (target_type IN ('ASSESSMENT_FINDING', 'REMEDIATION_PLAN',
                               'MONITORING_RECORD')),
    target_id uuid NOT NULL,
    -- Bounded, allowlisted parameters only (validated by the application per
    -- action type; shape and size re-checked here). No secrets, no arbitrary
    -- executable payloads. Immutable once the instruction leaves PROPOSED.
    parameters jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (pg_catalog.jsonb_typeof(parameters) = 'object'
               AND pg_catalog.pg_column_size(parameters) <= 8192),
    status text NOT NULL DEFAULT 'PROPOSED'
        CHECK (status IN ('PROPOSED', 'AUTHORIZED', 'EXECUTING', 'SUCCEEDED',
                          'FAILED', 'BLOCKED', 'CANCELLED')),
    -- Tenant-scoped idempotency: one key, one instruction, ever.
    idempotency_key text NOT NULL
        CHECK (pg_catalog.btrim(idempotency_key) <> ''
               AND pg_catalog.length(idempotency_key) <= 200),
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    authorized_by_user_id uuid REFERENCES public.users(id),
    authorized_at timestamptz,
    executed_by_user_id uuid REFERENCES public.users(id),
    executed_at timestamptz,
    attempt_count int NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    failure_code text CHECK (failure_code IS NULL OR pg_catalog.length(failure_code) <= 100),
    failure_description text
        CHECK (failure_description IS NULL OR pg_catalog.length(failure_description) <= 2000),
    -- Provenance of the domain record the execution produced or changed.
    result_type text CHECK (result_type IS NULL OR pg_catalog.length(result_type) <= 100),
    result_id uuid,
    result_summary jsonb
        CHECK (result_summary IS NULL
               OR (pg_catalog.jsonb_typeof(result_summary) = 'object'
                   AND pg_catalog.pg_column_size(result_summary) <= 8192)),
    cancelled_by_user_id uuid REFERENCES public.users(id),
    cancelled_at timestamptz,
    cancel_reason text
        CHECK (cancel_reason IS NULL OR pg_catalog.length(cancel_reason) <= 2000),
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, plan_id)
        REFERENCES public.scenario_execution_plans (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_scenario_execution_instructions_action_target
        CHECK ((action_type = 'REMEDIATION_PLAN_CREATE'
                    AND target_type = 'ASSESSMENT_FINDING')
               OR (action_type IN ('REMEDIATION_ACTION_CREATE',
                                   'REMEDIATION_OWNER_ASSIGN')
                    AND target_type = 'REMEDIATION_PLAN')
               OR (action_type IN ('MONITORING_OWNER_ASSIGN',
                                   'MONITORING_CADENCE_CHANGE',
                                   'MONITORING_FOLLOW_UP_REVIEW')
                    AND target_type = 'MONITORING_RECORD')),
    CONSTRAINT chk_scenario_execution_instructions_authorization_metadata
        CHECK ((authorized_at IS NULL) = (authorized_by_user_id IS NULL)),
    CONSTRAINT chk_scenario_execution_instructions_execution_metadata
        CHECK ((executed_at IS NULL) = (executed_by_user_id IS NULL)),
    CONSTRAINT chk_scenario_execution_instructions_cancellation_metadata
        CHECK ((cancelled_at IS NULL) = (cancelled_by_user_id IS NULL)),
    CONSTRAINT chk_scenario_execution_instructions_authorized_state
        CHECK (status IN ('PROPOSED', 'CANCELLED') OR authorized_by_user_id IS NOT NULL),
    CONSTRAINT chk_scenario_execution_instructions_succeeded_result
        CHECK (status <> 'SUCCEEDED' OR (result_type IS NOT NULL AND result_id IS NOT NULL))
);
CREATE INDEX scenario_execution_instructions_plan_idx
    ON public.scenario_execution_instructions (tenant_id, plan_id, created_at, id);
CREATE INDEX scenario_execution_instructions_tenant_status_idx
    ON public.scenario_execution_instructions (tenant_id, status, created_at DESC);

-- Append-only transition history: proposed / authorized / execution started /
-- succeeded / failed / blocked / cancelled, each with its own actor, so
-- authorization is never conflated with execution.
CREATE TABLE public.scenario_execution_history (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    -- Monotonic insertion order: events appended in one transaction share a
    -- timestamp, so history reads order by seq, never by clock alone.
    seq bigint GENERATED ALWAYS AS IDENTITY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    plan_id uuid NOT NULL,
    instruction_id uuid,
    event_type text NOT NULL
        CHECK (event_type IN ('PLAN_CREATED', 'PLAN_STATUS_CHANGED', 'PLAN_CANCELLED',
                              'INSTRUCTION_PROPOSED', 'INSTRUCTION_UPDATED',
                              'INSTRUCTION_AUTHORIZED', 'INSTRUCTION_CANCELLED',
                              'EXECUTION_STARTED', 'EXECUTION_SUCCEEDED',
                              'EXECUTION_FAILED', 'EXECUTION_BLOCKED')),
    actor_user_id uuid NOT NULL REFERENCES public.users(id),
    details jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (pg_catalog.jsonb_typeof(details) = 'object'
               AND pg_catalog.pg_column_size(details) <= 8192),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id)
        REFERENCES public.scenario_execution_plans (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, instruction_id)
        REFERENCES public.scenario_execution_instructions (tenant_id, id)
        ON DELETE RESTRICT
);
CREATE INDEX scenario_execution_history_plan_idx
    ON public.scenario_execution_history (tenant_id, plan_id, seq);

ALTER TABLE public.scenario_execution_plans        OWNER TO validexia_scenario_execution_owner;
ALTER TABLE public.scenario_execution_instructions OWNER TO validexia_scenario_execution_owner;
ALTER TABLE public.scenario_execution_history      OWNER TO validexia_scenario_execution_owner;

-- Cross-module reads for the owner role only (never validexia_app):
--   memberships                              : actor eligibility and role checks.
--   scenario_decision_packages / _decisions  : approval eligibility
--                                              revalidation (read-only; the
--                                              package snapshot and decisions
--                                              are never written here).
GRANT SELECT ON public.memberships TO validexia_scenario_execution_owner;
GRANT SELECT ON public.scenario_decision_packages TO validexia_scenario_execution_owner;
GRANT SELECT ON public.scenario_decision_package_decisions
    TO validexia_scenario_execution_owner;

ALTER TABLE public.scenario_execution_plans        ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_execution_plans        FORCE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_execution_instructions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_execution_instructions FORCE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_execution_history      ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_execution_history      FORCE ROW LEVEL SECURITY;

CREATE POLICY scenario_execution_plans_owner_tenant ON public.scenario_execution_plans
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY scenario_execution_instructions_owner_tenant
    ON public.scenario_execution_instructions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY scenario_execution_history_owner_tenant ON public.scenario_execution_history
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Lifecycle and immutability guards, enforced in the database so no caller
-- (application bug included) can rewrite provenance: plan identity and its
-- approved-version binding never change, a cancelled plan is sticky,
-- instruction identity/parameters freeze once authorized, and instruction
-- status moves only along the documented lifecycle.
CREATE FUNCTION public.scenario_execution_plans_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.package_id IS DISTINCT FROM OLD.package_id
       OR NEW.approved_submission_version IS DISTINCT FROM OLD.approved_submission_version
       OR NEW.approval_decision_id IS DISTINCT FROM OLD.approval_decision_id
       OR NEW.created_by_user_id IS DISTINCT FROM OLD.created_by_user_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'execution plan provenance is immutable';
    END IF;
    IF OLD.status = 'CANCELLED'
       AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'a % execution plan is terminal', OLD.status
            USING ERRCODE = '22023';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.scenario_execution_plans_guard() FROM PUBLIC;
ALTER FUNCTION public.scenario_execution_plans_guard()
    OWNER TO validexia_scenario_execution_owner;
CREATE TRIGGER scenario_execution_plans_guard
    BEFORE UPDATE ON public.scenario_execution_plans
    FOR EACH ROW EXECUTE FUNCTION public.scenario_execution_plans_guard();

CREATE FUNCTION public.scenario_execution_instructions_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.plan_id IS DISTINCT FROM OLD.plan_id
       OR NEW.action_type IS DISTINCT FROM OLD.action_type
       OR NEW.target_type IS DISTINCT FROM OLD.target_type
       OR NEW.target_id IS DISTINCT FROM OLD.target_id
       OR NEW.idempotency_key IS DISTINCT FROM OLD.idempotency_key
       OR NEW.created_by_user_id IS DISTINCT FROM OLD.created_by_user_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'execution instruction identity is immutable';
    END IF;
    -- Parameters freeze the moment the instruction leaves PROPOSED: changing
    -- an authorized instruction means cancelling it and proposing a new one.
    IF OLD.status <> 'PROPOSED'
       AND NEW.parameters IS DISTINCT FROM OLD.parameters THEN
        RAISE EXCEPTION 'instruction parameters are immutable after authorization; cancel and propose a new instruction'
            USING ERRCODE = '22023';
    END IF;
    IF OLD.authorized_by_user_id IS NOT NULL
       AND (NEW.authorized_by_user_id IS DISTINCT FROM OLD.authorized_by_user_id
            OR NEW.authorized_at IS DISTINCT FROM OLD.authorized_at) THEN
        RAISE EXCEPTION 'instruction authorization provenance is immutable';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'PROPOSED' AND NEW.status IN ('AUTHORIZED', 'CANCELLED'))
             OR (OLD.status = 'AUTHORIZED' AND NEW.status IN ('EXECUTING', 'CANCELLED'))
             OR (OLD.status = 'EXECUTING'
                 AND NEW.status IN ('SUCCEEDED', 'FAILED', 'BLOCKED'))
             OR (OLD.status IN ('FAILED', 'BLOCKED')
                 AND NEW.status IN ('EXECUTING', 'CANCELLED'))) THEN
        RAISE EXCEPTION 'invalid execution instruction status transition % -> %',
            OLD.status, NEW.status USING ERRCODE = '22023';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.scenario_execution_instructions_guard() FROM PUBLIC;
ALTER FUNCTION public.scenario_execution_instructions_guard()
    OWNER TO validexia_scenario_execution_owner;
CREATE TRIGGER scenario_execution_instructions_guard
    BEFORE UPDATE ON public.scenario_execution_instructions
    FOR EACH ROW EXECUTE FUNCTION public.scenario_execution_instructions_guard();

-- Execution history is append-only.
CREATE FUNCTION public.scenario_execution_history_append_only_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'scenario execution history is append-only';
END $$;
REVOKE ALL ON FUNCTION public.scenario_execution_history_append_only_guard() FROM PUBLIC;
ALTER FUNCTION public.scenario_execution_history_append_only_guard()
    OWNER TO validexia_scenario_execution_owner;
CREATE TRIGGER scenario_execution_history_append_only
    BEFORE UPDATE OR DELETE ON public.scenario_execution_history
    FOR EACH ROW EXECUTE FUNCTION public.scenario_execution_history_append_only_guard();

-- ---------------------------------------------------------------------------
-- Reads. Plan rows carry instruction counts by state so list and detail
-- views never guess progress; instruction and history reads are bounded.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.list_scenario_execution_plans(
    p_tenant_id uuid, p_package_id uuid, p_status text, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, status text, created_by_user_id uuid,
    cancelled_by_user_id uuid, cancelled_at timestamptz, cancel_reason text,
    instruction_total bigint, instruction_proposed bigint,
    instruction_authorized bigint, instruction_succeeded bigint,
    instruction_failed bigint, instruction_blocked bigint,
    instruction_cancelled bigint,
    version int, created_at timestamptz, updated_at timestamptz,
    total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN
        ('DRAFT', 'READY', 'PARTIALLY_EXECUTED', 'COMPLETED', 'CANCELLED', 'BLOCKED') THEN
        RAISE EXCEPTION 'unknown execution plan status' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.package_id, pkg.title, pkg.status,
           p.approved_submission_version, p.approval_decision_id, p.status,
           p.created_by_user_id, p.cancelled_by_user_id, p.cancelled_at,
           p.cancel_reason,
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'PROPOSED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'AUTHORIZED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'SUCCEEDED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'FAILED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'BLOCKED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'CANCELLED'),
           p.version, p.created_at, p.updated_at,
           pg_catalog.count(*) OVER ()
    FROM public.scenario_execution_plans p
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = p.tenant_id AND pkg.id = p.package_id
    WHERE p.tenant_id = p_tenant_id
      AND (p_package_id IS NULL OR p.package_id = p_package_id)
      AND (p_status IS NULL OR p.status = p_status)
    ORDER BY p.created_at DESC, p.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 50), 1), 100)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_execution_plans(uuid, uuid, text, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_execution_plans(uuid, uuid, text, int, int) TO validexia_app;
ALTER FUNCTION public.list_scenario_execution_plans(uuid, uuid, text, int, int) OWNER TO validexia_scenario_execution_owner;

CREATE FUNCTION public.get_scenario_execution_plan(p_tenant_id uuid, p_plan_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, status text, created_by_user_id uuid,
    cancelled_by_user_id uuid, cancelled_at timestamptz, cancel_reason text,
    instruction_total bigint, instruction_proposed bigint,
    instruction_authorized bigint, instruction_succeeded bigint,
    instruction_failed bigint, instruction_blocked bigint,
    instruction_cancelled bigint,
    version int, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.package_id, pkg.title, pkg.status,
           p.approved_submission_version, p.approval_decision_id, p.status,
           p.created_by_user_id, p.cancelled_by_user_id, p.cancelled_at,
           p.cancel_reason,
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'PROPOSED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'AUTHORIZED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'SUCCEEDED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'FAILED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'BLOCKED'),
           (SELECT pg_catalog.count(*) FROM public.scenario_execution_instructions i
            WHERE i.tenant_id = p.tenant_id AND i.plan_id = p.id
              AND i.status = 'CANCELLED'),
           p.version, p.created_at, p.updated_at
    FROM public.scenario_execution_plans p
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = p.tenant_id AND pkg.id = p.package_id
    WHERE p.tenant_id = p_tenant_id AND p.id = p_plan_id;
END $$;
REVOKE ALL ON FUNCTION public.get_scenario_execution_plan(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_scenario_execution_plan(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_scenario_execution_plan(uuid, uuid) OWNER TO validexia_scenario_execution_owner;

CREATE FUNCTION public.list_scenario_execution_instructions(
    p_tenant_id uuid, p_plan_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, action_type text, target_type text,
    target_id uuid, parameters jsonb, status text, idempotency_key text,
    created_by_user_id uuid, authorized_by_user_id uuid, authorized_at timestamptz,
    executed_by_user_id uuid, executed_at timestamptz, attempt_count int,
    failure_code text, failure_description text, result_type text,
    result_id uuid, result_summary jsonb, cancelled_by_user_id uuid,
    cancelled_at timestamptz, cancel_reason text, version int,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT i.id, i.tenant_id, i.plan_id, i.action_type, i.target_type,
           i.target_id, i.parameters, i.status, i.idempotency_key,
           i.created_by_user_id, i.authorized_by_user_id, i.authorized_at,
           i.executed_by_user_id, i.executed_at, i.attempt_count,
           i.failure_code, i.failure_description, i.result_type, i.result_id,
           i.result_summary, i.cancelled_by_user_id, i.cancelled_at,
           i.cancel_reason, i.version, i.created_at, i.updated_at
    FROM public.scenario_execution_instructions i
    WHERE i.tenant_id = p_tenant_id AND i.plan_id = p_plan_id
    ORDER BY i.created_at, i.id
    LIMIT 500;
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_execution_instructions(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_execution_instructions(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_scenario_execution_instructions(uuid, uuid) OWNER TO validexia_scenario_execution_owner;

CREATE FUNCTION public.get_scenario_execution_instruction(
    p_tenant_id uuid, p_instruction_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, action_type text, target_type text,
    target_id uuid, parameters jsonb, status text, idempotency_key text,
    created_by_user_id uuid, authorized_by_user_id uuid, authorized_at timestamptz,
    executed_by_user_id uuid, executed_at timestamptz, attempt_count int,
    failure_code text, failure_description text, result_type text,
    result_id uuid, result_summary jsonb, cancelled_by_user_id uuid,
    cancelled_at timestamptz, cancel_reason text, version int,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT i.id, i.tenant_id, i.plan_id, i.action_type, i.target_type,
           i.target_id, i.parameters, i.status, i.idempotency_key,
           i.created_by_user_id, i.authorized_by_user_id, i.authorized_at,
           i.executed_by_user_id, i.executed_at, i.attempt_count,
           i.failure_code, i.failure_description, i.result_type, i.result_id,
           i.result_summary, i.cancelled_by_user_id, i.cancelled_at,
           i.cancel_reason, i.version, i.created_at, i.updated_at
    FROM public.scenario_execution_instructions i
    WHERE i.tenant_id = p_tenant_id AND i.id = p_instruction_id;
END $$;
REVOKE ALL ON FUNCTION public.get_scenario_execution_instruction(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_scenario_execution_instruction(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_scenario_execution_instruction(uuid, uuid) OWNER TO validexia_scenario_execution_owner;

CREATE FUNCTION public.list_scenario_execution_history(
    p_tenant_id uuid, p_plan_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, instruction_id uuid,
    event_type text, actor_user_id uuid, details jsonb, created_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT h.id, h.tenant_id, h.plan_id, h.instruction_id, h.event_type,
           h.actor_user_id, h.details, h.created_at
    FROM public.scenario_execution_history h
    WHERE h.tenant_id = p_tenant_id AND h.plan_id = p_plan_id
    ORDER BY h.seq
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 200), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_execution_history(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_execution_history(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_scenario_execution_history(uuid, uuid, int, int) OWNER TO validexia_scenario_execution_owner;

-- ---------------------------------------------------------------------------
-- Mutations. Every function inlines the fail-closed tenant/actor guards and
-- the active-membership check (M3.11 pinned surface), derives the actor from
-- app.user_id, and appends its history row in the same transaction. The
-- application appends the matching audit event in that transaction too.
-- ---------------------------------------------------------------------------

-- Creates a DRAFT execution plan from an APPROVED package. Eligibility is
-- fully revalidated here: the package must be APPROVED (draft, submitted,
-- rejected, withdrawn, and changes-requested packages cannot execute), the
-- approved submission version must be identifiable, and an independent
-- manager approval decision for that exact version must exist (decider is
-- neither the submitter nor the package owner). Creating a plan executes
-- nothing.
CREATE FUNCTION public.create_scenario_execution_plan(
    p_tenant_id uuid, p_package_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_decision_id uuid;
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
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.status <> 'APPROVED' THEN
        RAISE EXCEPTION 'execution plan requires an approved package; this package is %',
            v_package.status USING ERRCODE = '22023';
    END IF;
    SELECT d.id INTO v_decision_id
    FROM public.scenario_decision_package_decisions d
    WHERE d.tenant_id = p_tenant_id AND d.package_id = p_package_id
      AND d.decision_type = 'APPROVE_PREPARATION'
      AND d.submission_version = v_package.submission_version
      AND d.decided_by_user_id <> v_package.submitted_by_user_id
      AND d.decided_by_user_id <> v_package.owner_user_id
    ORDER BY d.decided_at DESC, d.id DESC
    LIMIT 1;
    IF v_decision_id IS NULL THEN
        RAISE EXCEPTION 'no independent manager approval exists for the approved package version'
            USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.scenario_execution_plans (
        tenant_id, package_id, approved_submission_version, approval_decision_id,
        created_by_user_id)
    VALUES (p_tenant_id, p_package_id, v_package.submission_version,
            v_decision_id, p_actor_id)
    RETURNING id INTO v_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_id, NULL, 'PLAN_CREATED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'packageId', p_package_id,
                'approvedSubmissionVersion', v_package.submission_version,
                'approvalDecisionId', v_decision_id));
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_scenario_execution_plan(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_scenario_execution_plan(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.create_scenario_execution_plan(uuid, uuid, uuid) OWNER TO validexia_scenario_execution_owner;

-- Proposes one instruction on a non-cancelled plan (a completed plan
-- reopens through status derivation). Only the plan creator or
-- a manager may draft instructions. The idempotency key is tenant-scoped:
-- replaying the identical instruction returns the existing row (safe
-- double-submit), reusing the key for different content is rejected.
-- Proposing executes nothing.
CREATE FUNCTION public.add_scenario_execution_instruction(
    p_tenant_id uuid, p_plan_id uuid, p_action_type text, p_target_type text,
    p_target_id uuid, p_parameters jsonb, p_idempotency_key text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_existing public.scenario_execution_instructions%ROWTYPE;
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
    IF p_action_type IS NULL OR p_action_type NOT IN
        ('REMEDIATION_PLAN_CREATE', 'REMEDIATION_ACTION_CREATE',
         'REMEDIATION_OWNER_ASSIGN', 'MONITORING_OWNER_ASSIGN',
         'MONITORING_CADENCE_CHANGE', 'MONITORING_FOLLOW_UP_REVIEW') THEN
        RAISE EXCEPTION 'unsupported execution action' USING ERRCODE = '22023';
    END IF;
    IF p_parameters IS NULL OR pg_catalog.jsonb_typeof(p_parameters) <> 'object'
       OR pg_catalog.pg_column_size(p_parameters) > 8192 THEN
        RAISE EXCEPTION 'instruction parameters must be a bounded object'
            USING ERRCODE = '22023';
    END IF;
    IF p_idempotency_key IS NULL OR pg_catalog.btrim(p_idempotency_key) = ''
       OR pg_catalog.length(p_idempotency_key) > 200 THEN
        RAISE EXCEPTION 'idempotency key is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_plan.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'a % execution plan cannot gain instructions', v_plan.status
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_plan.created_by_user_id THEN
        RAISE EXCEPTION 'only the execution plan creator or a manager can propose instructions';
    END IF;
    INSERT INTO public.scenario_execution_instructions (
        tenant_id, plan_id, action_type, target_type, target_id, parameters,
        idempotency_key, created_by_user_id)
    VALUES (p_tenant_id, p_plan_id, p_action_type, p_target_type, p_target_id,
            p_parameters, pg_catalog.btrim(p_idempotency_key), p_actor_id)
    ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
    RETURNING id INTO v_id;
    IF v_id IS NULL THEN
        SELECT * INTO v_existing
        FROM public.scenario_execution_instructions i
        WHERE i.tenant_id = p_tenant_id
          AND i.idempotency_key = pg_catalog.btrim(p_idempotency_key);
        IF v_existing.plan_id = p_plan_id
           AND v_existing.action_type = p_action_type
           AND v_existing.target_type = p_target_type
           AND v_existing.target_id = p_target_id
           AND v_existing.parameters = p_parameters THEN
            RETURN v_existing.id;
        END IF;
        RAISE EXCEPTION 'idempotency key already used for a different instruction'
            USING ERRCODE = '23505';
    END IF;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, p_plan_id, v_id, 'INSTRUCTION_PROPOSED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', p_action_type,
                'targetType', p_target_type,
                'targetId', p_target_id,
                'idempotencyKey', pg_catalog.btrim(p_idempotency_key)));
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.add_scenario_execution_instruction(uuid, uuid, text, text, uuid, jsonb, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.add_scenario_execution_instruction(uuid, uuid, text, text, uuid, jsonb, text, uuid) TO validexia_app;
ALTER FUNCTION public.add_scenario_execution_instruction(uuid, uuid, text, text, uuid, jsonb, text, uuid) OWNER TO validexia_scenario_execution_owner;

-- Updates the parameters of a still-PROPOSED instruction (plan creator or
-- manager). Action, target, and idempotency key never change; after
-- authorization the parameters are frozen (trigger) and this function
-- refuses. Returns false when nothing changed.
CREATE FUNCTION public.update_scenario_execution_instruction_draft(
    p_tenant_id uuid, p_instruction_id uuid, p_parameters jsonb, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_instruction public.scenario_execution_instructions%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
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
    IF p_parameters IS NULL OR pg_catalog.jsonb_typeof(p_parameters) <> 'object'
       OR pg_catalog.pg_column_size(p_parameters) > 8192 THEN
        RAISE EXCEPTION 'instruction parameters must be a bounded object'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_instruction
    FROM public.scenario_execution_instructions i
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution instruction not found in tenant';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = v_instruction.plan_id AND p.tenant_id = p_tenant_id;
    IF v_role NOT IN ('owner', 'admin')
       AND p_actor_id <> v_plan.created_by_user_id
       AND p_actor_id <> v_instruction.created_by_user_id THEN
        RAISE EXCEPTION 'only the execution plan creator, the instruction creator, or a manager can edit a draft instruction';
    END IF;
    IF v_instruction.status <> 'PROPOSED' THEN
        RAISE EXCEPTION 'only a proposed instruction can be edited; authorized parameters are immutable, cancel and propose a new instruction'
            USING ERRCODE = '22023';
    END IF;
    IF v_instruction.parameters = p_parameters THEN
        RETURN false;
    END IF;
    UPDATE public.scenario_execution_instructions
    SET parameters = p_parameters, version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_instruction_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_instruction.plan_id, p_instruction_id,
            'INSTRUCTION_UPDATED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', v_instruction.action_type,
                'targetType', v_instruction.target_type,
                'targetId', v_instruction.target_id));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_scenario_execution_instruction_draft(uuid, uuid, jsonb, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_scenario_execution_instruction_draft(uuid, uuid, jsonb, uuid) TO validexia_app;
ALTER FUNCTION public.update_scenario_execution_instruction_draft(uuid, uuid, jsonb, uuid) OWNER TO validexia_scenario_execution_owner;

-- Authorizes one PROPOSED instruction. This is a separate act from package
-- approval and from execution: manager-only (owner/admin), never the
-- instruction's author, and the package approval is revalidated (still
-- APPROVED, same approved version, independent approval decision present).
-- Authorizing executes nothing and changes no domain record.
CREATE FUNCTION public.authorize_scenario_execution_instruction(
    p_tenant_id uuid, p_instruction_id uuid, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_instruction public.scenario_execution_instructions%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_package public.scenario_decision_packages%ROWTYPE;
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
        RAISE EXCEPTION 'only a manager (owner or admin) can authorize an execution instruction';
    END IF;
    SELECT * INTO v_instruction
    FROM public.scenario_execution_instructions i
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution instruction not found in tenant';
    END IF;
    IF v_instruction.status <> 'PROPOSED' THEN
        RAISE EXCEPTION 'only a proposed instruction can be authorized; this instruction is %',
            v_instruction.status USING ERRCODE = '22023';
    END IF;
    IF p_actor_id = v_instruction.created_by_user_id THEN
        RAISE EXCEPTION 'self-authorization is not allowed: the instruction author cannot authorize it';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = v_instruction.plan_id AND p.tenant_id = p_tenant_id;
    IF v_plan.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'a % execution plan cannot authorize instructions', v_plan.status
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = v_plan.package_id AND p.tenant_id = p_tenant_id;
    IF v_package.status <> 'APPROVED'
       OR v_package.submission_version <> v_plan.approved_submission_version
       OR NOT EXISTS (
           SELECT 1 FROM public.scenario_decision_package_decisions d
           WHERE d.tenant_id = p_tenant_id AND d.id = v_plan.approval_decision_id
             AND d.package_id = v_plan.package_id
             AND d.decision_type = 'APPROVE_PREPARATION'
             AND d.submission_version = v_plan.approved_submission_version
             AND d.decided_by_user_id <> v_package.submitted_by_user_id
             AND d.decided_by_user_id <> v_package.owner_user_id) THEN
        RAISE EXCEPTION 'package approval is no longer valid for this execution plan'
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_instructions
    SET status = 'AUTHORIZED', authorized_by_user_id = p_actor_id,
        authorized_at = pg_catalog.now(), version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_instruction_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_instruction.plan_id, p_instruction_id,
            'INSTRUCTION_AUTHORIZED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', v_instruction.action_type,
                'targetType', v_instruction.target_type,
                'targetId', v_instruction.target_id,
                'packageId', v_plan.package_id,
                'approvedSubmissionVersion', v_plan.approved_submission_version,
                'approvalDecisionId', v_plan.approval_decision_id,
                'instructionCreatedByUserId', v_instruction.created_by_user_id));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.authorize_scenario_execution_instruction(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.authorize_scenario_execution_instruction(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.authorize_scenario_execution_instruction(uuid, uuid, uuid) OWNER TO validexia_scenario_execution_owner;

-- Cancels one pending instruction (PROPOSED / AUTHORIZED / FAILED /
-- BLOCKED). A SUCCEEDED instruction can never be cancelled: its domain
-- effect and history stand. Plan creator or manager, reason required.
CREATE FUNCTION public.cancel_scenario_execution_instruction(
    p_tenant_id uuid, p_instruction_id uuid, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_instruction public.scenario_execution_instructions%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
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
        RAISE EXCEPTION 'a reason is required to cancel an instruction'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_instruction
    FROM public.scenario_execution_instructions i
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution instruction not found in tenant';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = v_instruction.plan_id AND p.tenant_id = p_tenant_id;
    IF v_role NOT IN ('owner', 'admin')
       AND p_actor_id <> v_plan.created_by_user_id
       AND p_actor_id <> v_instruction.created_by_user_id THEN
        RAISE EXCEPTION 'only the execution plan creator, the instruction creator, or a manager can cancel an instruction';
    END IF;
    IF v_instruction.status NOT IN ('PROPOSED', 'AUTHORIZED', 'FAILED', 'BLOCKED') THEN
        RAISE EXCEPTION 'a % instruction cannot be cancelled', v_instruction.status
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_instructions
    SET status = 'CANCELLED', cancelled_by_user_id = p_actor_id,
        cancelled_at = pg_catalog.now(), cancel_reason = pg_catalog.btrim(p_reason),
        version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_instruction_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_instruction.plan_id, p_instruction_id,
            'INSTRUCTION_CANCELLED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', v_instruction.action_type,
                'previousStatus', v_instruction.status,
                'reason', pg_catalog.btrim(p_reason)));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.cancel_scenario_execution_instruction(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.cancel_scenario_execution_instruction(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.cancel_scenario_execution_instruction(uuid, uuid, text, uuid) OWNER TO validexia_scenario_execution_owner;

-- Cancels a plan and every pending instruction on it. Succeeded
-- instructions and their history are untouched. Plan creator or manager,
-- reason required. Completed or cancelled plans cannot be cancelled.
CREATE FUNCTION public.cancel_scenario_execution_plan(
    p_tenant_id uuid, p_plan_id uuid, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_pending int;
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
        RAISE EXCEPTION 'a reason is required to cancel an execution plan'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_plan.created_by_user_id THEN
        RAISE EXCEPTION 'only the execution plan creator or a manager can cancel the plan';
    END IF;
    IF v_plan.status IN ('COMPLETED', 'CANCELLED') THEN
        RAISE EXCEPTION 'a % execution plan cannot be cancelled', v_plan.status
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_instructions
    SET status = 'CANCELLED', cancelled_by_user_id = p_actor_id,
        cancelled_at = pg_catalog.now(), cancel_reason = pg_catalog.btrim(p_reason),
        version = version + 1, updated_at = pg_catalog.now()
    WHERE tenant_id = p_tenant_id AND plan_id = p_plan_id
      AND status IN ('PROPOSED', 'AUTHORIZED', 'FAILED', 'BLOCKED');
    GET DIAGNOSTICS v_pending = ROW_COUNT;
    UPDATE public.scenario_execution_plans
    SET status = 'CANCELLED', cancelled_by_user_id = p_actor_id,
        cancelled_at = pg_catalog.now(), cancel_reason = pg_catalog.btrim(p_reason),
        version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, p_plan_id, NULL, 'PLAN_CANCELLED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'previousStatus', v_plan.status,
                'cancelledInstructionCount', v_pending,
                'reason', pg_catalog.btrim(p_reason)));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.cancel_scenario_execution_plan(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.cancel_scenario_execution_plan(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.cancel_scenario_execution_plan(uuid, uuid, text, uuid) OWNER TO validexia_scenario_execution_owner;

-- Claims one instruction for execution inside the caller's transaction.
-- The row lock serializes concurrent and double executions: the second
-- caller waits, then observes the committed outcome. A SUCCEEDED
-- instruction is returned unchanged (idempotent replay of the original
-- result, no second domain record). AUTHORIZED / FAILED / BLOCKED move to
-- EXECUTING with the executor and attempt recorded; PROPOSED (never
-- authorized) and CANCELLED instructions refuse. Package approval validity
-- is revalidated and returned so the application can block with a reason
-- instead of executing on a stale approval.
CREATE FUNCTION public.claim_scenario_execution_instruction(
    p_tenant_id uuid, p_instruction_id uuid, p_actor_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, plan_id uuid, action_type text, target_type text,
    target_id uuid, parameters jsonb, status text, previous_status text,
    idempotency_key text, created_by_user_id uuid, authorized_by_user_id uuid,
    authorized_at timestamptz, executed_by_user_id uuid, executed_at timestamptz,
    attempt_count int, failure_code text, failure_description text,
    result_type text, result_id uuid, result_summary jsonb,
    cancelled_by_user_id uuid, cancelled_at timestamptz, cancel_reason text,
    version int, created_at timestamptz, updated_at timestamptz,
    package_id uuid, approved_submission_version int,
    approval_decision_id uuid, approval_valid boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_instruction public.scenario_execution_instructions%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_previous text;
    v_approval_valid boolean;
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
    SELECT * INTO v_instruction
    FROM public.scenario_execution_instructions i
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution instruction not found in tenant';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = v_instruction.plan_id AND p.tenant_id = p_tenant_id;
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = v_plan.package_id AND p.tenant_id = p_tenant_id;
    v_approval_valid := v_package.status = 'APPROVED'
        AND v_package.submission_version = v_plan.approved_submission_version
        AND EXISTS (
            SELECT 1 FROM public.scenario_decision_package_decisions d
            WHERE d.tenant_id = p_tenant_id AND d.id = v_plan.approval_decision_id
              AND d.package_id = v_plan.package_id
              AND d.decision_type = 'APPROVE_PREPARATION'
              AND d.submission_version = v_plan.approved_submission_version
              AND d.decided_by_user_id <> v_package.submitted_by_user_id
              AND d.decided_by_user_id <> v_package.owner_user_id);
    v_previous := v_instruction.status;
    IF v_previous = 'SUCCEEDED' THEN
        -- Idempotent replay: return the original outcome untouched.
        RETURN QUERY SELECT v_instruction.id, v_instruction.tenant_id,
            v_instruction.plan_id, v_instruction.action_type,
            v_instruction.target_type, v_instruction.target_id,
            v_instruction.parameters, v_instruction.status, v_previous,
            v_instruction.idempotency_key, v_instruction.created_by_user_id,
            v_instruction.authorized_by_user_id, v_instruction.authorized_at,
            v_instruction.executed_by_user_id, v_instruction.executed_at,
            v_instruction.attempt_count, v_instruction.failure_code,
            v_instruction.failure_description, v_instruction.result_type,
            v_instruction.result_id, v_instruction.result_summary,
            v_instruction.cancelled_by_user_id, v_instruction.cancelled_at,
            v_instruction.cancel_reason, v_instruction.version,
            v_instruction.created_at, v_instruction.updated_at,
            v_plan.package_id, v_plan.approved_submission_version,
            v_plan.approval_decision_id, v_approval_valid;
        RETURN;
    END IF;
    IF v_previous NOT IN ('AUTHORIZED', 'FAILED', 'BLOCKED') THEN
        RAISE EXCEPTION 'a % instruction cannot be executed; explicit authorization is required first',
            v_previous USING ERRCODE = '22023';
    END IF;
    IF v_plan.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'a % execution plan cannot execute instructions', v_plan.status
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_instructions i
    SET status = 'EXECUTING', executed_by_user_id = p_actor_id,
        executed_at = pg_catalog.now(), attempt_count = i.attempt_count + 1,
        version = i.version + 1, updated_at = pg_catalog.now()
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    RETURNING i.* INTO v_instruction;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_instruction.plan_id, p_instruction_id,
            'EXECUTION_STARTED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', v_instruction.action_type,
                'targetType', v_instruction.target_type,
                'targetId', v_instruction.target_id,
                'attempt', v_instruction.attempt_count,
                'previousStatus', v_previous,
                'authorizedByUserId', v_instruction.authorized_by_user_id,
                'packageId', v_plan.package_id,
                'approvedSubmissionVersion', v_plan.approved_submission_version,
                'approvalDecisionId', v_plan.approval_decision_id));
    RETURN QUERY SELECT v_instruction.id, v_instruction.tenant_id,
        v_instruction.plan_id, v_instruction.action_type,
        v_instruction.target_type, v_instruction.target_id,
        v_instruction.parameters, v_instruction.status, v_previous,
        v_instruction.idempotency_key, v_instruction.created_by_user_id,
        v_instruction.authorized_by_user_id, v_instruction.authorized_at,
        v_instruction.executed_by_user_id, v_instruction.executed_at,
        v_instruction.attempt_count, v_instruction.failure_code,
        v_instruction.failure_description, v_instruction.result_type,
        v_instruction.result_id, v_instruction.result_summary,
        v_instruction.cancelled_by_user_id, v_instruction.cancelled_at,
        v_instruction.cancel_reason, v_instruction.version,
        v_instruction.created_at, v_instruction.updated_at,
        v_plan.package_id, v_plan.approved_submission_version,
        v_plan.approval_decision_id, v_approval_valid;
END $$;
REVOKE ALL ON FUNCTION public.claim_scenario_execution_instruction(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.claim_scenario_execution_instruction(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.claim_scenario_execution_instruction(uuid, uuid, uuid) OWNER TO validexia_scenario_execution_owner;

-- Records the outcome of a claimed execution in the same transaction as
-- the domain operation: SUCCEEDED with the result reference, or FAILED /
-- BLOCKED with a failure code and explanation. A failed or blocked
-- instruction is never silently marked succeeded; retry is a new explicit
-- claim. Compensation of a succeeded instruction is not supported.
CREATE FUNCTION public.complete_scenario_execution_instruction(
    p_tenant_id uuid, p_instruction_id uuid, p_outcome text,
    p_failure_code text, p_failure_description text, p_result_type text,
    p_result_id uuid, p_result_summary jsonb, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_instruction public.scenario_execution_instructions%ROWTYPE;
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
    IF p_outcome IS NULL OR p_outcome NOT IN ('SUCCEEDED', 'FAILED', 'BLOCKED') THEN
        RAISE EXCEPTION 'unknown execution outcome' USING ERRCODE = '22023';
    END IF;
    IF p_outcome = 'SUCCEEDED' AND (p_result_type IS NULL OR p_result_id IS NULL) THEN
        RAISE EXCEPTION 'a succeeded instruction requires a result reference'
            USING ERRCODE = '22023';
    END IF;
    IF p_outcome IN ('FAILED', 'BLOCKED')
       AND (p_failure_code IS NULL OR pg_catalog.btrim(p_failure_code) = '') THEN
        RAISE EXCEPTION 'a failed or blocked instruction requires a failure code'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_instruction
    FROM public.scenario_execution_instructions i
    WHERE i.id = p_instruction_id AND i.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution instruction not found in tenant';
    END IF;
    IF v_instruction.status <> 'EXECUTING' THEN
        RAISE EXCEPTION 'only an executing instruction can record an outcome; this instruction is %',
            v_instruction.status USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_instructions
    SET status = p_outcome,
        failure_code = CASE WHEN p_outcome = 'SUCCEEDED' THEN NULL
                            ELSE p_failure_code END,
        failure_description = CASE WHEN p_outcome = 'SUCCEEDED' THEN NULL
                                   ELSE p_failure_description END,
        result_type = CASE WHEN p_outcome = 'SUCCEEDED' THEN p_result_type
                           ELSE result_type END,
        result_id = CASE WHEN p_outcome = 'SUCCEEDED' THEN p_result_id
                         ELSE result_id END,
        result_summary = CASE WHEN p_outcome = 'SUCCEEDED' THEN p_result_summary
                              ELSE result_summary END,
        version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_instruction_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, v_instruction.plan_id, p_instruction_id,
            CASE p_outcome
                WHEN 'SUCCEEDED' THEN 'EXECUTION_SUCCEEDED'
                WHEN 'FAILED' THEN 'EXECUTION_FAILED'
                ELSE 'EXECUTION_BLOCKED'
            END,
            p_actor_id,
            pg_catalog.jsonb_build_object(
                'actionType', v_instruction.action_type,
                'targetType', v_instruction.target_type,
                'targetId', v_instruction.target_id,
                'attempt', v_instruction.attempt_count,
                'authorizedByUserId', v_instruction.authorized_by_user_id,
                'failureCode', p_failure_code,
                'failureDescription', p_failure_description,
                'resultType', p_result_type,
                'resultId', p_result_id));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.complete_scenario_execution_instruction(uuid, uuid, text, text, text, text, uuid, jsonb, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.complete_scenario_execution_instruction(uuid, uuid, text, text, text, text, uuid, jsonb, uuid) TO validexia_app;
ALTER FUNCTION public.complete_scenario_execution_instruction(uuid, uuid, text, text, text, text, uuid, jsonb, uuid) OWNER TO validexia_scenario_execution_owner;

-- Persists the application-derived plan status after an instruction
-- transition. Terminal states are sticky (guard trigger); a change appends
-- history, a no-op returns false. This is not a generic status patch: the
-- only caller is the derivation after a real transition, and CANCELLED is
-- reachable here only when every instruction was explicitly cancelled.
CREATE FUNCTION public.set_scenario_execution_plan_status(
    p_tenant_id uuid, p_plan_id uuid, p_status text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_plan public.scenario_execution_plans%ROWTYPE;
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
    IF p_status IS NULL OR p_status NOT IN
        ('DRAFT', 'READY', 'PARTIALLY_EXECUTED', 'COMPLETED', 'CANCELLED', 'BLOCKED') THEN
        RAISE EXCEPTION 'unknown execution plan status' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans p
    WHERE p.id = p_plan_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_plan.status = p_status THEN
        RETURN false;
    END IF;
    IF v_plan.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'a % execution plan is terminal', v_plan.status
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.scenario_execution_plans
    SET status = p_status, version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_plan_id AND tenant_id = p_tenant_id;
    INSERT INTO public.scenario_execution_history (
        tenant_id, plan_id, instruction_id, event_type, actor_user_id, details)
    VALUES (p_tenant_id, p_plan_id, NULL, 'PLAN_STATUS_CHANGED', p_actor_id,
            pg_catalog.jsonb_build_object(
                'previousStatus', v_plan.status, 'newStatus', p_status));
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.set_scenario_execution_plan_status(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.set_scenario_execution_plan_status(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.set_scenario_execution_plan_status(uuid, uuid, text, uuid) OWNER TO validexia_scenario_execution_owner;
