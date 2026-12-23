-- V28: Scenario decision packages — evidence and decision preparation (M3.18).
--
-- SCOPE AND BOUNDARY. A package documents human preparation around one M3.17
-- scenario comparison: a bounded, server-recomputed, historical snapshot of
-- the comparison, the preparer's own rationale and proposed disposition,
-- optional M3.12 evidence links, and an independent manager review. A
-- simulation is not a finding, event, remediation, accepted risk, or fact,
-- and approving a package (APPROVE_PREPARATION) authorizes NO execution:
-- nothing in this migration creates or changes a remediation plan, risk
-- acceptance, vendor, grant, monitoring record, risk event, or finding, and
-- no job or external call exists. Proposed dispositions are proposals only;
-- CONSIDER_RISK_ACCEPTANCE never records an ACCEPT_RISK outcome (that
-- meaning stays with M3.13 remediation decisions).
--
-- SNAPSHOT. The application recomputes the comparison server-side through
-- the M3.17/M3.10 engine from validated scenario definitions at creation
-- time; the browser payload is never trusted as the snapshot. The stored
-- JSON snapshot is labelled historical, bounded in size, and immutable from
-- creation (trigger-enforced below): it is never silently recalculated, and
-- later source-record changes or deletions do not rewrite it. No invented
-- cryptography is added; integrity rests on tenant isolation, the absence
-- of any snapshot-write path, and the immutability trigger.
--
-- LIFECYCLE. DRAFT -> SUBMITTED / WITHDRAWN; SUBMITTED -> CHANGES_REQUESTED
-- / APPROVED / REJECTED / WITHDRAWN; CHANGES_REQUESTED -> DRAFT (revise) /
-- WITHDRAWN. There is no IMPLEMENTED status and no generic status patch:
-- every transition is its own function with server-side validation and an
-- optimistic-version check. Submission freezes the content (trigger: content
-- columns only change while DRAFT) and appends an immutable submission
-- version row carrying the rationale fields and the evidence set as
-- submitted, so resubmission after changes-requested preserves every earlier
-- version. Decisions are append-only, manager-only (owner/admin), with a
-- mandatory rationale; the submitter and the package owner can never decide
-- their own package, and when a reviewer is assigned only that reviewer
-- decides. The decider is always the authenticated actor bound to
-- app.user_id; no client-supplied creator/submitter/decider exists.
--
-- EVIDENCE. Reuses M3.12 document_evidence_links with one new target type,
-- SCENARIO_DECISION_PACKAGE (replaced functions at the end). Evidence links
-- or unlinks only while the package is DRAFT, so the submitted evidence set
-- is exactly what the reviewer sees; linking never verifies, confirms, or
-- changes anything. A package has no single vendor, so the document vendor
-- consistency check does not apply (tenant and Ready checks still do).
--
-- TENANCY (M3.11 guarantees). Per-module NOLOGIN owner role, FORCE RLS with
-- the tenant policy on every table, SECURITY DEFINER functions with pinned
-- search_path and the fail-closed tenant guard, actor binding to app.user_id
-- plus active-membership checks on every mutation, and no direct table
-- grants to validexia_app. Audit rows are appended by the application in
-- the same transaction, as in V16/V21/V24/V25/V26.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, then the
-- tables and owner role, and restoring the V26 evidence functions and
-- target-type check. Lossless only while no package data exists.

DO $$
BEGIN
    CREATE ROLE validexia_scenario_decision_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

-- Tables ------------------------------------------------------------------------

CREATE TABLE public.scenario_decision_packages (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    title text NOT NULL CHECK (pg_catalog.btrim(title) <> '' AND pg_catalog.length(title) <= 300),
    description text CHECK (description IS NULL OR pg_catalog.length(description) <= 5000),
    status text NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED', 'APPROVED',
                          'REJECTED', 'WITHDRAWN')),
    -- Bounded, validated, server-recomputed historical comparison snapshot.
    -- Schema version 1 is the only version this slice writes or accepts.
    comparison_snapshot jsonb NOT NULL
        CHECK (pg_catalog.jsonb_typeof(comparison_snapshot) = 'object'
               AND comparison_snapshot ->> 'schemaVersion' = '1'
               AND comparison_snapshot ->> 'kind' = 'SCENARIO_COMPARISON_SNAPSHOT'
               AND pg_catalog.jsonb_typeof(comparison_snapshot -> 'scenarios') = 'array'
               AND pg_catalog.jsonb_array_length(comparison_snapshot -> 'scenarios')
                   BETWEEN 2 AND 4
               AND pg_catalog.pg_column_size(comparison_snapshot) <= 524288),
    comparison_generated_at timestamptz NOT NULL,
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    owner_user_id uuid NOT NULL REFERENCES public.users(id),
    reviewer_user_id uuid REFERENCES public.users(id),
    -- A proposal for what to consider next, never an outcome. There is
    -- deliberately no ACCEPT_RISK value here.
    proposed_disposition text
        CHECK (proposed_disposition IS NULL OR proposed_disposition IN
               ('MONITOR', 'INVESTIGATE', 'PREPARE_REMEDIATION',
                'CONSIDER_RISK_ACCEPTANCE', 'NO_ACTION_PROPOSED', 'OTHER')),
    -- Human rationale, written by the preparer; required before submission.
    summary text CHECK (summary IS NULL OR pg_catalog.length(summary) <= 5000),
    observations text CHECK (observations IS NULL OR pg_catalog.length(observations) <= 10000),
    limitations_acknowledged boolean NOT NULL DEFAULT false,
    next_steps text CHECK (next_steps IS NULL OR pg_catalog.length(next_steps) <= 5000),
    rationale text CHECK (rationale IS NULL OR pg_catalog.length(rationale) <= 10000),
    -- Optimistic concurrency: every material mutation bumps version, and every
    -- mutating function requires the caller's expected version.
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    -- Submission identity is persisted, never client-supplied.
    submission_version int NOT NULL DEFAULT 0 CHECK (submission_version >= 0),
    submitted_by_user_id uuid REFERENCES public.users(id),
    submitted_at timestamptz,
    withdrawn_by_user_id uuid REFERENCES public.users(id),
    withdrawn_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    CONSTRAINT chk_scenario_decision_packages_submission_metadata
        CHECK ((submitted_at IS NULL) = (submitted_by_user_id IS NULL)),
    CONSTRAINT chk_scenario_decision_packages_withdrawal_metadata
        CHECK ((withdrawn_at IS NULL) = (withdrawn_by_user_id IS NULL)),
    CONSTRAINT chk_scenario_decision_packages_withdrawn_state
        CHECK ((status = 'WITHDRAWN') = (withdrawn_by_user_id IS NOT NULL)),
    CONSTRAINT chk_scenario_decision_packages_reviewer_not_owner
        CHECK (reviewer_user_id IS NULL OR reviewer_user_id <> owner_user_id)
);
CREATE INDEX scenario_decision_packages_tenant_status_idx
    ON public.scenario_decision_packages (tenant_id, status, created_at DESC);
CREATE INDEX scenario_decision_packages_tenant_owner_idx
    ON public.scenario_decision_packages (tenant_id, owner_user_id);

-- One immutable row per submission: the frozen content the reviewer judged,
-- including the evidence set as submitted. Append-only (trigger below); a
-- resubmission adds a new row and never rewrites an earlier one. The
-- comparison snapshot itself is not duplicated here: it is immutable on the
-- package from creation, so every version judged the same snapshot.
CREATE TABLE public.scenario_decision_package_versions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    package_id uuid NOT NULL,
    submission_version int NOT NULL CHECK (submission_version >= 1),
    title text NOT NULL,
    description text,
    owner_user_id uuid NOT NULL REFERENCES public.users(id),
    reviewer_user_id uuid REFERENCES public.users(id),
    proposed_disposition text NOT NULL,
    summary text NOT NULL,
    observations text NOT NULL,
    limitations_acknowledged boolean NOT NULL CHECK (limitations_acknowledged),
    next_steps text NOT NULL,
    rationale text NOT NULL,
    -- Active evidence links at submission: [{linkId, documentId, fileName}].
    evidence_refs jsonb NOT NULL DEFAULT '[]'::jsonb
        CHECK (pg_catalog.jsonb_typeof(evidence_refs) = 'array'
               AND pg_catalog.jsonb_array_length(evidence_refs) <= 50),
    submitted_by_user_id uuid NOT NULL REFERENCES public.users(id),
    submitted_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, package_id, submission_version),
    FOREIGN KEY (tenant_id, package_id)
        REFERENCES public.scenario_decision_packages (tenant_id, id) ON DELETE RESTRICT
);
CREATE INDEX scenario_decision_package_versions_package_idx
    ON public.scenario_decision_package_versions (tenant_id, package_id, submission_version);

-- Append-only independent-review decisions. APPROVE_PREPARATION approves the
-- preparation package only; it is not execution authorization for anything.
CREATE TABLE public.scenario_decision_package_decisions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    package_id uuid NOT NULL,
    decision_type text NOT NULL
        CHECK (decision_type IN ('APPROVE_PREPARATION', 'REJECT_PREPARATION',
                                 'REQUEST_CHANGES')),
    reason text NOT NULL
        CHECK (pg_catalog.btrim(reason) <> '' AND pg_catalog.length(reason) <= 2000),
    decided_by_user_id uuid NOT NULL REFERENCES public.users(id),
    decided_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    submission_version int NOT NULL CHECK (submission_version >= 1),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, package_id)
        REFERENCES public.scenario_decision_packages (tenant_id, id) ON DELETE RESTRICT
);
CREATE INDEX scenario_decision_package_decisions_package_idx
    ON public.scenario_decision_package_decisions (tenant_id, package_id, decided_at, id);

ALTER TABLE public.scenario_decision_packages          OWNER TO validexia_scenario_decision_owner;
ALTER TABLE public.scenario_decision_package_versions  OWNER TO validexia_scenario_decision_owner;
ALTER TABLE public.scenario_decision_package_decisions OWNER TO validexia_scenario_decision_owner;

-- Cross-module reads for the owner role only (never validexia_app):
--   memberships             : actor / owner / reviewer eligibility and role checks.
--   document_evidence_links : evidence counts, submitted evidence set, evidence list.
--   documents               : evidence metadata (name/type/size/status only is exposed).
GRANT SELECT ON public.memberships TO validexia_scenario_decision_owner;
GRANT SELECT ON public.document_evidence_links TO validexia_scenario_decision_owner;
GRANT SELECT ON public.documents TO validexia_scenario_decision_owner;
-- The documents owner verifies the package target (existence, tenant, DRAFT
-- status) inside link/unlink under the package row lock, so a link cannot
-- race a submission; it never writes package rows. The narrow column grant
-- exists only because SELECT ... FOR UPDATE requires UPDATE privilege (the
-- V26 risk_events precedent); the FORCE RLS policy still binds it to the
-- tenant context.
GRANT SELECT ON public.scenario_decision_packages TO validexia_documents_owner;
GRANT UPDATE (version, updated_at) ON public.scenario_decision_packages
    TO validexia_documents_owner;

ALTER TABLE public.scenario_decision_packages          ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_decision_packages          FORCE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_decision_package_versions  ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_decision_package_versions  FORCE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_decision_package_decisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.scenario_decision_package_decisions FORCE ROW LEVEL SECURITY;

CREATE POLICY scenario_decision_packages_owner_tenant ON public.scenario_decision_packages
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY scenario_decision_package_versions_owner_tenant
    ON public.scenario_decision_package_versions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY scenario_decision_package_decisions_owner_tenant
    ON public.scenario_decision_package_decisions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Immutability and lifecycle guards, enforced in the database so no caller
-- (application bug included) can rewrite history: the snapshot and its
-- provenance never change after creation; content columns change only while
-- DRAFT; status moves only along the documented lifecycle.
CREATE FUNCTION public.scenario_decision_packages_immutable_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.comparison_snapshot IS DISTINCT FROM OLD.comparison_snapshot
       OR NEW.comparison_generated_at IS DISTINCT FROM OLD.comparison_generated_at
       OR NEW.created_by_user_id IS DISTINCT FROM OLD.created_by_user_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'the comparison snapshot and package provenance are immutable';
    END IF;
    IF OLD.status <> 'DRAFT'
       AND (NEW.title IS DISTINCT FROM OLD.title
            OR NEW.description IS DISTINCT FROM OLD.description
            OR NEW.owner_user_id IS DISTINCT FROM OLD.owner_user_id
            OR NEW.reviewer_user_id IS DISTINCT FROM OLD.reviewer_user_id
            OR NEW.proposed_disposition IS DISTINCT FROM OLD.proposed_disposition
            OR NEW.summary IS DISTINCT FROM OLD.summary
            OR NEW.observations IS DISTINCT FROM OLD.observations
            OR NEW.limitations_acknowledged IS DISTINCT FROM OLD.limitations_acknowledged
            OR NEW.next_steps IS DISTINCT FROM OLD.next_steps
            OR NEW.rationale IS DISTINCT FROM OLD.rationale) THEN
        RAISE EXCEPTION 'package content is frozen outside DRAFT; request changes or withdraw instead';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'DRAFT' AND NEW.status IN ('SUBMITTED', 'WITHDRAWN'))
             OR (OLD.status = 'SUBMITTED'
                 AND NEW.status IN ('CHANGES_REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN'))
             OR (OLD.status = 'CHANGES_REQUESTED' AND NEW.status IN ('DRAFT', 'WITHDRAWN'))) THEN
        RAISE EXCEPTION 'invalid scenario decision package status transition % -> %',
            OLD.status, NEW.status USING ERRCODE = '22023';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.scenario_decision_packages_immutable_guard() FROM PUBLIC;
ALTER FUNCTION public.scenario_decision_packages_immutable_guard()
    OWNER TO validexia_scenario_decision_owner;
CREATE TRIGGER scenario_decision_packages_immutable_guard
    BEFORE UPDATE ON public.scenario_decision_packages
    FOR EACH ROW EXECUTE FUNCTION public.scenario_decision_packages_immutable_guard();

-- Submission versions and decisions are append-only history.
CREATE FUNCTION public.scenario_decision_history_append_only_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'scenario decision history is append-only';
END $$;
REVOKE ALL ON FUNCTION public.scenario_decision_history_append_only_guard() FROM PUBLIC;
ALTER FUNCTION public.scenario_decision_history_append_only_guard()
    OWNER TO validexia_scenario_decision_owner;
CREATE TRIGGER scenario_decision_package_versions_append_only
    BEFORE UPDATE OR DELETE ON public.scenario_decision_package_versions
    FOR EACH ROW EXECUTE FUNCTION public.scenario_decision_history_append_only_guard();
CREATE TRIGGER scenario_decision_package_decisions_append_only
    BEFORE UPDATE OR DELETE ON public.scenario_decision_package_decisions
    FOR EACH ROW EXECUTE FUNCTION public.scenario_decision_history_append_only_guard();

-- ---------------------------------------------------------------------------
-- Reads. The list is a bounded portfolio summary (no snapshot, no rationale
-- bodies); the detail read returns the full package including the snapshot.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.list_scenario_decision_packages(
    p_tenant_id uuid, p_status text, p_owner_user_id uuid,
    p_created_from timestamptz, p_created_to timestamptz, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, title text, status text, proposed_disposition text,
    created_by_user_id uuid, owner_user_id uuid, reviewer_user_id uuid,
    comparison_generated_at timestamptz, scenario_count int,
    comparison_complete boolean, evidence_count bigint,
    version int, submission_version int, submitted_by_user_id uuid,
    submitted_at timestamptz, created_at timestamptz, updated_at timestamptz,
    total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN
        ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN') THEN
        RAISE EXCEPTION 'unknown package status' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.title, p.status, p.proposed_disposition,
           p.created_by_user_id, p.owner_user_id, p.reviewer_user_id,
           p.comparison_generated_at,
           pg_catalog.jsonb_array_length(p.comparison_snapshot -> 'scenarios'),
           COALESCE((p.comparison_snapshot -> 'completeness' ->> 'complete')::boolean, false),
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p.tenant_id
              AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
              AND e.target_id = p.id AND e.unlinked_at IS NULL),
           p.version, p.submission_version, p.submitted_by_user_id,
           p.submitted_at, p.created_at, p.updated_at,
           pg_catalog.count(*) OVER ()
    FROM public.scenario_decision_packages p
    WHERE p.tenant_id = p_tenant_id
      AND (p_status IS NULL OR p.status = p_status)
      AND (p_owner_user_id IS NULL OR p.owner_user_id = p_owner_user_id)
      AND (p_created_from IS NULL OR p.created_at >= p_created_from)
      AND (p_created_to IS NULL OR p.created_at <= p_created_to)
    ORDER BY p.created_at DESC, p.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 50), 1), 100)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_decision_packages(uuid, text, uuid, timestamptz, timestamptz, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_decision_packages(uuid, text, uuid, timestamptz, timestamptz, int, int) TO validexia_app;
ALTER FUNCTION public.list_scenario_decision_packages(uuid, text, uuid, timestamptz, timestamptz, int, int) OWNER TO validexia_scenario_decision_owner;

CREATE FUNCTION public.get_scenario_decision_package(p_tenant_id uuid, p_package_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, title text, description text, status text,
    comparison_snapshot jsonb, comparison_generated_at timestamptz,
    created_by_user_id uuid, owner_user_id uuid, reviewer_user_id uuid,
    proposed_disposition text, summary text, observations text,
    limitations_acknowledged boolean, next_steps text, rationale text,
    version int, submission_version int, submitted_by_user_id uuid,
    submitted_at timestamptz, withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT p.id, p.tenant_id, p.title, p.description, p.status,
           p.comparison_snapshot, p.comparison_generated_at,
           p.created_by_user_id, p.owner_user_id, p.reviewer_user_id,
           p.proposed_disposition, p.summary, p.observations,
           p.limitations_acknowledged, p.next_steps, p.rationale,
           p.version, p.submission_version, p.submitted_by_user_id,
           p.submitted_at, p.withdrawn_by_user_id, p.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p.tenant_id
              AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
              AND e.target_id = p.id AND e.unlinked_at IS NULL),
           p.created_at, p.updated_at
    FROM public.scenario_decision_packages p
    WHERE p.tenant_id = p_tenant_id AND p.id = p_package_id;
END $$;
REVOKE ALL ON FUNCTION public.get_scenario_decision_package(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_scenario_decision_package(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_scenario_decision_package(uuid, uuid) OWNER TO validexia_scenario_decision_owner;

-- Creates a DRAFT package around a snapshot the application recomputed
-- server-side. The snapshot shape is re-validated here (object, schema
-- version 1, 2-4 scenarios, size bound) so a direct function call cannot
-- store an unsupported or unbounded snapshot. Creator is the actor.
CREATE FUNCTION public.create_scenario_decision_package(
    p_tenant_id uuid, p_title text, p_description text,
    p_comparison_snapshot jsonb, p_comparison_generated_at timestamptz,
    p_owner_user_id uuid, p_reviewer_user_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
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
    IF p_comparison_snapshot IS NULL
       OR pg_catalog.jsonb_typeof(p_comparison_snapshot) <> 'object'
       OR p_comparison_snapshot ->> 'schemaVersion' IS DISTINCT FROM '1'
       OR p_comparison_snapshot ->> 'kind' IS DISTINCT FROM 'SCENARIO_COMPARISON_SNAPSHOT'
       OR pg_catalog.jsonb_typeof(p_comparison_snapshot -> 'scenarios') IS DISTINCT FROM 'array'
       OR pg_catalog.jsonb_array_length(p_comparison_snapshot -> 'scenarios') NOT BETWEEN 2 AND 4
       OR pg_catalog.pg_column_size(p_comparison_snapshot) > 524288 THEN
        RAISE EXCEPTION 'comparison snapshot is missing, unsupported, or over the size bound'
            USING ERRCODE = '22023';
    END IF;
    IF p_comparison_generated_at IS NULL THEN
        RAISE EXCEPTION 'comparison generated-at timestamp is required' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
          AND m.status = 'active') THEN
        RAISE EXCEPTION 'package owner is not an active member of the tenant'
            USING ERRCODE = '22023';
    END IF;
    IF p_reviewer_user_id IS NOT NULL THEN
        IF p_reviewer_user_id = p_owner_user_id THEN
            RAISE EXCEPTION 'the reviewer cannot be the package owner' USING ERRCODE = '22023';
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.memberships m
            WHERE m.user_id = p_reviewer_user_id AND m.tenant_id = p_tenant_id
              AND m.status = 'active' AND m.role IN ('owner', 'admin')) THEN
            RAISE EXCEPTION 'the reviewer must be an active owner or admin in this tenant'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    INSERT INTO public.scenario_decision_packages (
        tenant_id, title, description, comparison_snapshot,
        comparison_generated_at, created_by_user_id, owner_user_id,
        reviewer_user_id)
    VALUES (
        p_tenant_id, pg_catalog.btrim(p_title), p_description,
        p_comparison_snapshot, p_comparison_generated_at, p_actor_id,
        p_owner_user_id, p_reviewer_user_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_scenario_decision_package(uuid, text, text, jsonb, timestamptz, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_scenario_decision_package(uuid, text, text, jsonb, timestamptz, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.create_scenario_decision_package(uuid, text, text, jsonb, timestamptz, uuid, uuid, uuid) OWNER TO validexia_scenario_decision_owner;

-- Full-replace patch of the editable draft fields. DRAFT only: a submitted,
-- approved, rejected, withdrawn, or changes-requested package cannot be
-- edited here (revise first). The snapshot is not a parameter and can never
-- be written through this path. Returns false when nothing actually changed
-- (no version bump, no audit).
CREATE FUNCTION public.update_scenario_decision_package_draft(
    p_tenant_id uuid, p_package_id uuid, p_expected_version int, p_title text,
    p_description text, p_owner_user_id uuid, p_reviewer_user_id uuid,
    p_proposed_disposition text, p_summary text, p_observations text,
    p_limitations_acknowledged boolean, p_next_steps text, p_rationale text,
    p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_package public.scenario_decision_packages%ROWTYPE;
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
    IF p_proposed_disposition IS NOT NULL AND p_proposed_disposition NOT IN
        ('MONITOR', 'INVESTIGATE', 'PREPARE_REMEDIATION', 'CONSIDER_RISK_ACCEPTANCE',
         'NO_ACTION_PROPOSED', 'OTHER') THEN
        RAISE EXCEPTION 'unknown proposed disposition' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the package changed since it was read';
    END IF;
    IF v_package.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'only a draft package can be edited; submitted content is frozen'
            USING ERRCODE = '22023';
    END IF;
    IF NOT v_manager AND p_actor_id <> v_package.owner_user_id
       AND p_actor_id <> v_package.created_by_user_id THEN
        RAISE EXCEPTION 'only the package owner, its creator, or a manager can edit this draft';
    END IF;
    IF p_owner_user_id IS NULL THEN
        RAISE EXCEPTION 'package owner is required' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id <> v_package.owner_user_id
       OR p_reviewer_user_id IS DISTINCT FROM v_package.reviewer_user_id THEN
        IF NOT v_manager AND p_actor_id <> v_package.created_by_user_id THEN
            RAISE EXCEPTION 'only the package creator or a manager can assign the owner or reviewer';
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.memberships m
            WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
              AND m.status = 'active') THEN
            RAISE EXCEPTION 'package owner is not an active member of the tenant'
                USING ERRCODE = '22023';
        END IF;
        IF p_reviewer_user_id IS NOT NULL THEN
            IF p_reviewer_user_id = p_owner_user_id THEN
                RAISE EXCEPTION 'the reviewer cannot be the package owner'
                    USING ERRCODE = '22023';
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM public.memberships m
                WHERE m.user_id = p_reviewer_user_id AND m.tenant_id = p_tenant_id
                  AND m.status = 'active' AND m.role IN ('owner', 'admin')) THEN
                RAISE EXCEPTION 'the reviewer must be an active owner or admin in this tenant'
                    USING ERRCODE = '22023';
            END IF;
        END IF;
    END IF;
    IF pg_catalog.btrim(p_title) = v_package.title
       AND p_description IS NOT DISTINCT FROM v_package.description
       AND p_owner_user_id = v_package.owner_user_id
       AND p_reviewer_user_id IS NOT DISTINCT FROM v_package.reviewer_user_id
       AND p_proposed_disposition IS NOT DISTINCT FROM v_package.proposed_disposition
       AND p_summary IS NOT DISTINCT FROM v_package.summary
       AND p_observations IS NOT DISTINCT FROM v_package.observations
       AND COALESCE(p_limitations_acknowledged, false) = v_package.limitations_acknowledged
       AND p_next_steps IS NOT DISTINCT FROM v_package.next_steps
       AND p_rationale IS NOT DISTINCT FROM v_package.rationale THEN
        RETURN false;
    END IF;
    UPDATE public.scenario_decision_packages
    SET title = pg_catalog.btrim(p_title),
        description = p_description,
        owner_user_id = p_owner_user_id,
        reviewer_user_id = p_reviewer_user_id,
        proposed_disposition = p_proposed_disposition,
        summary = p_summary,
        observations = p_observations,
        limitations_acknowledged = COALESCE(p_limitations_acknowledged, false),
        next_steps = p_next_steps,
        rationale = p_rationale,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_package_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_scenario_decision_package_draft(uuid, uuid, int, text, text, uuid, uuid, text, text, text, boolean, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_scenario_decision_package_draft(uuid, uuid, int, text, text, uuid, uuid, text, text, text, boolean, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_scenario_decision_package_draft(uuid, uuid, int, text, text, uuid, uuid, text, text, text, boolean, text, text, uuid) OWNER TO validexia_scenario_decision_owner;

-- Submits a draft for independent review. Validates the frozen snapshot, the
-- human rationale, the proposed disposition, the limitations
-- acknowledgement, owner/reviewer eligibility (reviewer is an active
-- manager, never the owner or the submitter), and that every active evidence
-- link still points at a Ready document in this tenant. The submission
-- version row and the status change commit atomically under the row lock.
CREATE FUNCTION public.submit_scenario_decision_package(
    p_tenant_id uuid, p_package_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_evidence_refs jsonb;
    v_new_submission_version int;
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
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the package changed since it was read';
    END IF;
    IF v_package.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'only a draft package can be submitted' USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_package.owner_user_id
       AND p_actor_id <> v_package.created_by_user_id THEN
        RAISE EXCEPTION 'only the package owner, its creator, or a manager can submit this package';
    END IF;
    IF v_package.comparison_snapshot ->> 'schemaVersion' IS DISTINCT FROM '1'
       OR pg_catalog.jsonb_array_length(v_package.comparison_snapshot -> 'scenarios')
           NOT BETWEEN 2 AND 4 THEN
        RAISE EXCEPTION 'the comparison snapshot is missing or unsupported'
            USING ERRCODE = '22023';
    END IF;
    IF v_package.proposed_disposition IS NULL THEN
        RAISE EXCEPTION 'a proposed disposition is required before submission'
            USING ERRCODE = '22023';
    END IF;
    IF v_package.summary IS NULL OR pg_catalog.btrim(v_package.summary) = ''
       OR v_package.observations IS NULL OR pg_catalog.btrim(v_package.observations) = ''
       OR v_package.next_steps IS NULL OR pg_catalog.btrim(v_package.next_steps) = ''
       OR v_package.rationale IS NULL OR pg_catalog.btrim(v_package.rationale) = '' THEN
        RAISE EXCEPTION 'summary, observations, next steps, and rationale are required before submission'
            USING ERRCODE = '22023';
    END IF;
    IF NOT v_package.limitations_acknowledged THEN
        RAISE EXCEPTION 'the simulation limitations must be acknowledged before submission'
            USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_package.owner_user_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'the package owner is no longer an active member; reassign the package first'
            USING ERRCODE = '22023';
    END IF;
    IF v_package.reviewer_user_id IS NOT NULL THEN
        IF v_package.reviewer_user_id = v_package.owner_user_id
           OR v_package.reviewer_user_id = p_actor_id THEN
            RAISE EXCEPTION 'the reviewer cannot be the package owner or the submitter'
                USING ERRCODE = '22023';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM public.memberships m
                       WHERE m.user_id = v_package.reviewer_user_id
                         AND m.tenant_id = p_tenant_id AND m.status = 'active'
                         AND m.role IN ('owner', 'admin')) THEN
            RAISE EXCEPTION 'the reviewer is no longer an active owner or admin in this tenant'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM public.document_evidence_links e
               LEFT JOIN public.documents d
                 ON d.tenant_id = e.tenant_id AND d.id = e.document_id
               WHERE e.tenant_id = p_tenant_id
                 AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
                 AND e.target_id = p_package_id AND e.unlinked_at IS NULL
                 AND (d.id IS NULL OR d.processing_status <> 'Ready')) THEN
        RAISE EXCEPTION 'linked evidence must be a Ready document in this tenant'
            USING ERRCODE = '22023';
    END IF;
    SELECT COALESCE(
               pg_catalog.jsonb_agg(
                   pg_catalog.jsonb_build_object(
                       'linkId', e.id, 'documentId', e.document_id,
                       'fileName', d.file_name)
                   ORDER BY e.created_at, e.id),
               '[]'::jsonb)
    INTO v_evidence_refs
    FROM public.document_evidence_links e
    JOIN public.documents d ON d.tenant_id = e.tenant_id AND d.id = e.document_id
    WHERE e.tenant_id = p_tenant_id
      AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
      AND e.target_id = p_package_id AND e.unlinked_at IS NULL;
    v_new_submission_version := v_package.submission_version + 1;
    INSERT INTO public.scenario_decision_package_versions (
        tenant_id, package_id, submission_version, title, description,
        owner_user_id, reviewer_user_id, proposed_disposition, summary,
        observations, limitations_acknowledged, next_steps, rationale,
        evidence_refs, submitted_by_user_id)
    VALUES (
        p_tenant_id, p_package_id, v_new_submission_version, v_package.title,
        v_package.description, v_package.owner_user_id,
        v_package.reviewer_user_id, v_package.proposed_disposition,
        v_package.summary, v_package.observations,
        v_package.limitations_acknowledged, v_package.next_steps,
        v_package.rationale, v_evidence_refs, p_actor_id);
    UPDATE public.scenario_decision_packages
    SET status = 'SUBMITTED',
        submission_version = v_new_submission_version,
        submitted_by_user_id = p_actor_id,
        submitted_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_package_id AND tenant_id = p_tenant_id;
    RETURN v_new_submission_version;
END $$;
REVOKE ALL ON FUNCTION public.submit_scenario_decision_package(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.submit_scenario_decision_package(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.submit_scenario_decision_package(uuid, uuid, int, uuid) OWNER TO validexia_scenario_decision_owner;

-- Withdraws a draft, submitted, or changes-requested package. Withdrawal is
-- terminal for this package; its snapshot, versions, decisions, and evidence
-- links stay readable as history.
CREATE FUNCTION public.withdraw_scenario_decision_package(
    p_tenant_id uuid, p_package_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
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
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the package changed since it was read';
    END IF;
    IF v_package.status NOT IN ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED') THEN
        RAISE EXCEPTION 'only a draft, submitted, or changes-requested package can be withdrawn'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_package.owner_user_id
       AND p_actor_id <> v_package.created_by_user_id THEN
        RAISE EXCEPTION 'only the package owner, its creator, or a manager can withdraw this package';
    END IF;
    UPDATE public.scenario_decision_packages
    SET status = 'WITHDRAWN',
        withdrawn_by_user_id = p_actor_id,
        withdrawn_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_package_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.withdraw_scenario_decision_package(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.withdraw_scenario_decision_package(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.withdraw_scenario_decision_package(uuid, uuid, int, uuid) OWNER TO validexia_scenario_decision_owner;

-- Returns a changes-requested package to DRAFT so the preparer can revise
-- and resubmit. Earlier submission versions and decisions are preserved.
CREATE FUNCTION public.revise_scenario_decision_package(
    p_tenant_id uuid, p_package_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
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
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the package changed since it was read';
    END IF;
    IF v_package.status <> 'CHANGES_REQUESTED' THEN
        RAISE EXCEPTION 'only a changes-requested package can return to draft'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_package.owner_user_id
       AND p_actor_id <> v_package.created_by_user_id THEN
        RAISE EXCEPTION 'only the package owner, its creator, or a manager can revise this package';
    END IF;
    UPDATE public.scenario_decision_packages
    SET status = 'DRAFT',
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_package_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.revise_scenario_decision_package(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.revise_scenario_decision_package(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.revise_scenario_decision_package(uuid, uuid, int, uuid) OWNER TO validexia_scenario_decision_owner;

-- Records one independent-review decision and the resulting status change
-- atomically. Deciders are owner/admin only, never the submitter or the
-- package owner, and when a reviewer is assigned only that reviewer decides.
-- APPROVE_PREPARATION approves the preparation only: it creates and changes
-- nothing outside this package.
CREATE FUNCTION public.decide_scenario_decision_package(
    p_tenant_id uuid, p_package_id uuid, p_expected_version int,
    p_decision_type text, p_reason text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_package public.scenario_decision_packages%ROWTYPE;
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
        ('APPROVE_PREPARATION', 'REJECT_PREPARATION', 'REQUEST_CHANGES') THEN
        RAISE EXCEPTION 'unknown decision type' USING ERRCODE = '22023';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required for every decision' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the package changed since it was read';
    END IF;
    IF v_package.status <> 'SUBMITTED' THEN
        RAISE EXCEPTION 'there is no live submission to decide on' USING ERRCODE = '22023';
    END IF;
    IF p_actor_id = v_package.submitted_by_user_id
       OR p_actor_id = v_package.owner_user_id THEN
        RAISE EXCEPTION 'self-decision is not allowed: the submitter and package owner cannot decide this package';
    END IF;
    IF v_package.reviewer_user_id IS NOT NULL
       AND p_actor_id <> v_package.reviewer_user_id THEN
        RAISE EXCEPTION 'only the assigned reviewer can decide this package';
    END IF;
    v_new_status := CASE p_decision_type
        WHEN 'APPROVE_PREPARATION' THEN 'APPROVED'
        WHEN 'REJECT_PREPARATION' THEN 'REJECTED'
        ELSE 'CHANGES_REQUESTED'
    END;
    INSERT INTO public.scenario_decision_package_decisions (
        tenant_id, package_id, decision_type, reason, decided_by_user_id,
        submission_version)
    VALUES (
        p_tenant_id, p_package_id, p_decision_type, pg_catalog.btrim(p_reason),
        p_actor_id, v_package.submission_version)
    RETURNING id INTO v_decision_id;
    UPDATE public.scenario_decision_packages
    SET status = v_new_status,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_package_id AND tenant_id = p_tenant_id;
    RETURN v_decision_id;
END $$;
REVOKE ALL ON FUNCTION public.decide_scenario_decision_package(uuid, uuid, int, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.decide_scenario_decision_package(uuid, uuid, int, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.decide_scenario_decision_package(uuid, uuid, int, text, text, uuid) OWNER TO validexia_scenario_decision_owner;

-- Decision history, stable order (decided_at, id). p_package_id NULL reads
-- the tenant-wide history; limit/offset are clamped.
CREATE FUNCTION public.list_scenario_decision_package_decisions(
    p_tenant_id uuid, p_package_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, decision_type text, reason text,
    decided_by_user_id uuid, decided_at timestamptz, submission_version int)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT d.id, d.tenant_id, d.package_id, p.title, p.status,
           d.decision_type, d.reason, d.decided_by_user_id, d.decided_at,
           d.submission_version
    FROM public.scenario_decision_package_decisions d
    JOIN public.scenario_decision_packages p
      ON p.tenant_id = d.tenant_id AND p.id = d.package_id
    WHERE d.tenant_id = p_tenant_id
      AND (p_package_id IS NULL OR d.package_id = p_package_id)
    ORDER BY d.decided_at, d.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_decision_package_decisions(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_decision_package_decisions(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_scenario_decision_package_decisions(uuid, uuid, int, int) OWNER TO validexia_scenario_decision_owner;

-- Submission versions for one package, oldest first. The snapshot is not
-- repeated: it is immutable on the package, so every version judged the same
-- historical comparison.
CREATE FUNCTION public.list_scenario_decision_package_versions(
    p_tenant_id uuid, p_package_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, submission_version int,
    title text, description text, owner_user_id uuid, reviewer_user_id uuid,
    proposed_disposition text, summary text, observations text,
    limitations_acknowledged boolean, next_steps text, rationale text,
    evidence_refs jsonb, submitted_by_user_id uuid, submitted_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT v.id, v.tenant_id, v.package_id, v.submission_version, v.title,
           v.description, v.owner_user_id, v.reviewer_user_id,
           v.proposed_disposition, v.summary, v.observations,
           v.limitations_acknowledged, v.next_steps, v.rationale,
           v.evidence_refs, v.submitted_by_user_id, v.submitted_at
    FROM public.scenario_decision_package_versions v
    WHERE v.tenant_id = p_tenant_id AND v.package_id = p_package_id
    ORDER BY v.submission_version;
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_decision_package_versions(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_decision_package_versions(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_scenario_decision_package_versions(uuid, uuid) OWNER TO validexia_scenario_decision_owner;

-- Evidence links for one package with document metadata only: no storage
-- key, no URL, no content. Active and unlinked history are both returned so
-- provenance is visible; the submitted set is frozen separately in the
-- submission version row.
CREATE FUNCTION public.list_scenario_decision_package_evidence(
    p_tenant_id uuid, p_package_id uuid)
RETURNS TABLE (
    link_id uuid, document_id uuid, file_name text, file_type text,
    file_size bigint, processing_status text, uploaded_by_user_id uuid,
    document_created_at timestamptz, linked_by_user_id uuid,
    linked_at timestamptz, unlinked_by_user_id uuid, unlinked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.document_id, d.file_name, d.file_type, d.file_size,
           d.processing_status, d.uploaded_by_user_id, d.created_at,
           e.linked_by_user_id, e.created_at, e.unlinked_by_user_id,
           e.unlinked_at
    FROM public.document_evidence_links e
    JOIN public.documents d ON d.tenant_id = e.tenant_id AND d.id = e.document_id
    WHERE e.tenant_id = p_tenant_id
      AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
      AND e.target_id = p_package_id
    ORDER BY e.created_at, e.id;
END $$;
REVOKE ALL ON FUNCTION public.list_scenario_decision_package_evidence(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_scenario_decision_package_evidence(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_scenario_decision_package_evidence(uuid, uuid) OWNER TO validexia_scenario_decision_owner;

-- ---------------------------------------------------------------------------
-- Evidence target extension (M3.12): SCENARIO_DECISION_PACKAGE joins the
-- target types. The three V26 functions are replaced with identical bodies
-- plus the new branch. Unlike remediation plans and risk events, evidence
-- changes on a package do not withdraw a submission: linking and unlinking
-- are refused unless the package is DRAFT, so the evidence set a reviewer
-- judges is exactly the set that was submitted. At most 50 active evidence
-- links per package.
-- ---------------------------------------------------------------------------

ALTER TABLE public.document_evidence_links
    DROP CONSTRAINT IF EXISTS document_evidence_links_target_type_check;
ALTER TABLE public.document_evidence_links
    ADD CONSTRAINT document_evidence_links_target_type_check
    CHECK (target_type IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                           'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD',
                           'SCENARIO_DECISION_PACKAGE'));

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
    v_package_status text;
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
                                'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD',
                                'SCENARIO_DECISION_PACKAGE') THEN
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
    ELSIF p_target_type = 'RISK_EVENT' THEN
        SELECT e.vendor_id INTO v_target_vendor
        FROM public.risk_events e
        WHERE e.id = p_target_id AND e.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'risk event not found in tenant';
        END IF;
    ELSIF p_target_type = 'MONITORING_RECORD' THEN
        SELECT m.vendor_id INTO v_target_vendor
        FROM public.monitoring_records m
        WHERE m.id = p_target_id AND m.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'monitoring record not found in tenant';
        END IF;
    ELSIF p_target_type = 'SCENARIO_DECISION_PACKAGE' THEN
        SELECT p.status INTO v_package_status
        FROM public.scenario_decision_packages p
        WHERE p.id = p_target_id AND p.tenant_id = p_tenant_id
        FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'scenario decision package not found in tenant';
        END IF;
        IF v_package_status <> 'DRAFT' THEN
            RAISE EXCEPTION 'evidence can only be linked while the package is a draft'
                USING ERRCODE = '22023';
        END IF;
        IF (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p_tenant_id
              AND e.target_type = 'SCENARIO_DECISION_PACKAGE'
              AND e.target_id = p_target_id AND e.unlinked_at IS NULL) >= 50 THEN
            RAISE EXCEPTION 'a package can carry at most 50 active evidence links'
                USING ERRCODE = '22023';
        END IF;
        -- A package spans scenarios, not one vendor: no vendor consistency
        -- check applies (tenant and Ready checks above still do).
        v_target_vendor := NULL;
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
    IF p_target_type = 'RISK_EVENT' THEN
        -- Material change to an event with a pending submission: clear it so
        -- the decider never judges a different evidence set than submitted.
        UPDATE public.risk_events
        SET submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_target_id AND tenant_id = p_tenant_id
          AND submitted_by_user_id IS NOT NULL;
    END IF;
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
    v_package_status text;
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
    IF v_target_type = 'SCENARIO_DECISION_PACKAGE' THEN
        SELECT p.status INTO v_package_status
        FROM public.scenario_decision_packages p
        WHERE p.id = v_target_id AND p.tenant_id = p_tenant_id
        FOR UPDATE;
        IF v_package_status IS DISTINCT FROM 'DRAFT' THEN
            RAISE EXCEPTION 'evidence can only be unlinked while the package is a draft'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    UPDATE public.document_evidence_links e
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id;
    IF v_target_type = 'RISK_EVENT' THEN
        UPDATE public.risk_events
        SET submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = v_target_id AND tenant_id = p_tenant_id
          AND submitted_by_user_id IS NOT NULL;
    END IF;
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
                                 'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD',
                                 'SCENARIO_DECISION_PACKAGE') THEN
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
