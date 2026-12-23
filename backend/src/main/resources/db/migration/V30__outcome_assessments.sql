-- V30: Outcome evidence capture and independent effectiveness review (M3.21).
--
-- SCOPE AND BOUNDARY. M3.20 derives what execution did and what the domain
-- records now say; it deliberately cannot say whether the decision was
-- effective. This migration adds the missing human layer: an assessor
-- records a structured observation (what they observed, against which
-- baseline and current sources, supported by which existing M3.12 evidence
-- documents, with which limitations) and proposes an effectiveness
-- conclusion; an independent manager who is not the submitter approves,
-- rejects, or requests changes on the exact submitted version. Execution
-- outcome, operational outcome, documented change, reviewed assessment, and
-- causal attribution stay strictly separate: causal_attribution is always
-- NOT_ESTABLISHED in M3.21 (check-constrained), there are no scores,
-- percentages, probabilities, or AI steps, and submitting or approving an
-- assessment changes NO operational record (execution, remediation,
-- monitoring, finding, or risk rows are only ever read here).
--
-- CAPABILITY MATRIX (what existed vs what this adds).
--   M3.18 packages/versions/decisions: exact approved submission version and
--     independent approval decision are identifiable -- reused as the
--     eligibility anchor, never rewritten.
--   M3.19 execution plans/instructions/history: plan binds the approved
--     version; instructions carry typed targets/results -- reused as the
--     explicit scope references (ids only, never text matching).
--   M3.20 derived outcomes review: read-only reconciliation -- unchanged;
--     it now also displays these assessments in a separate section.
--   M3.12 document evidence links: documents link to typed targets --
--     extended by exactly one target type, OUTCOME_ASSESSMENT, linkable only
--     while the assessment is a draft (the V28 package precedent), so the
--     evidence set a reviewer judges is the set that was submitted. No
--     document is copied or re-uploaded; presence is never proof.
--   Audit (existing AuditService) + append-only decisions: history without
--     a second chain.
--   Gap closed here: no record could hold a human before/after observation
--     with limitations and an independently reviewed effectiveness
--     conclusion. Minimal append-only persistence: outcome_assessments
--     (working draft + lifecycle), outcome_assessment_versions (frozen
--     submitted content, append-only), outcome_assessment_decisions
--     (append-only, one decision per submitted version).
--
-- ELIGIBILITY (revalidated at create, submit, and decision): package
-- APPROVED with an identifiable approved submission version and independent
-- approval decision; execution plan belongs to that package and binds that
-- exact approved version; scope is explicit typed ids (one instruction, an
-- instruction group, one remediation outcome explicitly linked to the plan
-- by instruction target/result, or one monitoring outcome likewise) in the
-- same tenant. A failed/blocked/cancelled/unexecuted instruction can be
-- assessed (failure assessment) but can never support a positive
-- conclusion. Unavailable provenance refuses with a specific reason.
--
-- CONCLUSION-EVIDENCE MINIMUMS (enforced in the application and again in
-- submit_outcome_assessment; unsupported conclusions are refused, never
-- silently downgraded): EFFECTIVE / PARTIALLY_EFFECTIVE require a positive
-- observed change, an available baseline and current source, a supported
-- comparison, and at least one active evidence link with a recorded source
-- and reason; NOT_EFFECTIVE requires a no-change/negative observation, an
-- available current source, and evidence; INCONCLUSIVE / NOT_ASSESSED carry
-- no evidence minimum. Instruction success alone is never a positive
-- conclusion.
--
-- REVIEW-TIME REVALIDATION. Submission freezes a source fingerprint
-- (package/plan state, scoped record states, active evidence links with
-- document checksums and availability, baseline/current source states).
-- A decision recomputes it under the assessment row lock: any material
-- change refuses the decision as stale, the submitted version and the
-- attempt (audit) are preserved, and a corrected version is required --
-- the assessor may revise a stale submission back to draft, or the
-- reviewer requests changes. No silent outdated approval is possible.
--
-- LIFECYCLE. DRAFT -> SUBMITTED / WITHDRAWN; SUBMITTED -> APPROVED /
-- REJECTED / CHANGES_REQUESTED / WITHDRAWN (and DRAFT only via the stale
-- revise path); CHANGES_REQUESTED -> DRAFT (revise) / WITHDRAWN. There is
-- no generic status patch; submitted content is frozen in the versions
-- table; approved/rejected/withdrawn are terminal; correcting an approved
-- assessment means a new assessment referencing the earlier one
-- (supersedes_assessment_id).
--
-- TENANCY (M3.11 guarantees). Per-module NOLOGIN owner role, FORCE RLS with
-- the tenant policy on every table, SECURITY DEFINER functions with pinned
-- search_path and inlined fail-closed tenant/actor guards, composite tenant
-- foreign keys, and no direct table grants to validexia_app. The owner role
-- reads memberships and the M3.18/M3.19/M3.13/M3.14/M3.12 source tables for
-- eligibility and revalidation only; it never writes them.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, the
-- OUTCOME_ASSESSMENT evidence target extension, then the tables and owner
-- role. Lossless only while no assessment data exists.

DO $$
BEGIN
    CREATE ROLE validexia_outcome_assessment_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

-- Tables ------------------------------------------------------------------------

CREATE TABLE public.outcome_assessments (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    package_id uuid NOT NULL,
    -- The exact approved submission version and approval decision assessed;
    -- a revised package version needs its own approval, plan, and assessment.
    approved_submission_version int NOT NULL CHECK (approved_submission_version >= 1),
    approval_decision_id uuid NOT NULL,
    execution_plan_id uuid NOT NULL,
    -- Explicit scope: typed ids only, validated against the plan's
    -- instruction target/result references. Immutable after submission
    -- (guard trigger); no fuzzy or text matching anywhere.
    scope_type text NOT NULL
        CHECK (scope_type IN ('INSTRUCTION', 'INSTRUCTION_GROUP',
                              'REMEDIATION_OUTCOME', 'MONITORING_OUTCOME')),
    scope_refs jsonb NOT NULL
        CHECK (pg_catalog.jsonb_typeof(scope_refs) = 'array'
               AND pg_catalog.jsonb_array_length(scope_refs) BETWEEN 1 AND 50
               AND pg_catalog.pg_column_size(scope_refs) <= 16384),
    status text NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED',
                          'APPROVED', 'REJECTED', 'WITHDRAWN')),
    assessor_user_id uuid NOT NULL REFERENCES public.users(id),
    -- Correction of a terminal assessment: a new assessment referencing the
    -- earlier one; the earlier record is never rewritten.
    supersedes_assessment_id uuid,
    -- Structured working content (observed classification + explanation,
    -- baseline/current sources, evidence notes, limitations, proposed
    -- conclusion + explanation). Bounded; validated by the application and
    -- re-checked at submission. Frozen copies live in the versions table.
    content jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (pg_catalog.jsonb_typeof(content) = 'object'
               AND pg_catalog.pg_column_size(content) <= 65536),
    observed_classification text
        CHECK (observed_classification IS NULL OR observed_classification IN
               ('POSITIVE_CHANGE_OBSERVED', 'NO_CHANGE_OBSERVED',
                'NEGATIVE_CHANGE_OBSERVED', 'OUTCOME_UNCLEAR', 'NOT_OBSERVED')),
    conclusion text
        CHECK (conclusion IS NULL OR conclusion IN
               ('EFFECTIVE', 'PARTIALLY_EFFECTIVE', 'NOT_EFFECTIVE',
                'INCONCLUSIVE', 'NOT_ASSESSED')),
    -- Causal attribution is never established in M3.21.
    causal_attribution text NOT NULL DEFAULT 'NOT_ESTABLISHED'
        CHECK (causal_attribution = 'NOT_ESTABLISHED'),
    submission_version int NOT NULL DEFAULT 0 CHECK (submission_version >= 0),
    submitted_by_user_id uuid REFERENCES public.users(id),
    submitted_at timestamptz,
    withdrawn_by_user_id uuid REFERENCES public.users(id),
    withdrawn_at timestamptz,
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, package_id)
        REFERENCES public.scenario_decision_packages (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, approval_decision_id)
        REFERENCES public.scenario_decision_package_decisions (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, execution_plan_id)
        REFERENCES public.scenario_execution_plans (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, supersedes_assessment_id)
        REFERENCES public.outcome_assessments (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_outcome_assessments_submission_metadata
        CHECK ((submitted_at IS NULL) = (submitted_by_user_id IS NULL)),
    CONSTRAINT chk_outcome_assessments_withdrawal_metadata
        CHECK ((withdrawn_at IS NULL) = (withdrawn_by_user_id IS NULL)),
    CONSTRAINT chk_outcome_assessments_withdrawn_state
        CHECK ((status = 'WITHDRAWN') = (withdrawn_by_user_id IS NOT NULL)),
    CONSTRAINT chk_outcome_assessments_submitted_state
        CHECK (status NOT IN ('SUBMITTED', 'APPROVED', 'REJECTED', 'CHANGES_REQUESTED')
               OR submitted_by_user_id IS NOT NULL)
);
CREATE INDEX outcome_assessments_tenant_package_idx
    ON public.outcome_assessments (tenant_id, package_id, created_at DESC);
CREATE INDEX outcome_assessments_tenant_plan_idx
    ON public.outcome_assessments (tenant_id, execution_plan_id, created_at DESC);
CREATE INDEX outcome_assessments_tenant_status_idx
    ON public.outcome_assessments (tenant_id, status, created_at DESC);

-- One immutable row per submission: the exact scope, content, evidence set,
-- and source fingerprint the reviewer judges. Append-only (trigger below);
-- a corrected submission adds a new row and never rewrites an earlier one.
CREATE TABLE public.outcome_assessment_versions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    assessment_id uuid NOT NULL,
    submission_version int NOT NULL CHECK (submission_version >= 1),
    scope_type text NOT NULL
        CHECK (scope_type IN ('INSTRUCTION', 'INSTRUCTION_GROUP',
                              'REMEDIATION_OUTCOME', 'MONITORING_OUTCOME')),
    scope_refs jsonb NOT NULL
        CHECK (pg_catalog.jsonb_typeof(scope_refs) = 'array'
               AND pg_catalog.pg_column_size(scope_refs) <= 16384),
    content jsonb NOT NULL
        CHECK (pg_catalog.jsonb_typeof(content) = 'object'
               AND pg_catalog.pg_column_size(content) <= 65536),
    observed_classification text NOT NULL
        CHECK (observed_classification IN
               ('POSITIVE_CHANGE_OBSERVED', 'NO_CHANGE_OBSERVED',
                'NEGATIVE_CHANGE_OBSERVED', 'OUTCOME_UNCLEAR', 'NOT_OBSERVED')),
    conclusion text NOT NULL
        CHECK (conclusion IN ('EFFECTIVE', 'PARTIALLY_EFFECTIVE', 'NOT_EFFECTIVE',
                              'INCONCLUSIVE', 'NOT_ASSESSED')),
    causal_attribution text NOT NULL DEFAULT 'NOT_ESTABLISHED'
        CHECK (causal_attribution = 'NOT_ESTABLISHED'),
    -- Active M3.12 evidence at submission:
    -- [{linkId, documentId, fileName, sha256, source, why}].
    evidence_refs jsonb NOT NULL DEFAULT '[]'::jsonb
        CHECK (pg_catalog.jsonb_typeof(evidence_refs) = 'array'
               AND pg_catalog.jsonb_array_length(evidence_refs) <= 50),
    -- Source state frozen at submission; a decision recomputes and compares.
    source_fingerprint jsonb NOT NULL
        CHECK (pg_catalog.jsonb_typeof(source_fingerprint) = 'object'
               AND pg_catalog.pg_column_size(source_fingerprint) <= 65536),
    submitted_by_user_id uuid NOT NULL REFERENCES public.users(id),
    submitted_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, assessment_id, submission_version),
    FOREIGN KEY (tenant_id, assessment_id)
        REFERENCES public.outcome_assessments (tenant_id, id) ON DELETE RESTRICT
);
CREATE INDEX outcome_assessment_versions_assessment_idx
    ON public.outcome_assessment_versions (tenant_id, assessment_id, submission_version);

-- Append-only independent-review decisions on the exact submitted version.
-- One decision per submitted version, ever: the unique constraint is the
-- concurrent-duplicate backstop behind the row lock in the decide function.
CREATE TABLE public.outcome_assessment_decisions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    assessment_id uuid NOT NULL,
    submission_version int NOT NULL CHECK (submission_version >= 1),
    decision_type text NOT NULL
        CHECK (decision_type IN ('APPROVED', 'REJECTED', 'CHANGES_REQUESTED')),
    reason text
        CHECK (reason IS NULL OR (pg_catalog.btrim(reason) <> ''
               AND pg_catalog.length(reason) <= 2000)),
    decided_by_user_id uuid NOT NULL REFERENCES public.users(id),
    decided_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, assessment_id, submission_version),
    FOREIGN KEY (tenant_id, assessment_id)
        REFERENCES public.outcome_assessments (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_outcome_assessment_decisions_reason
        CHECK (decision_type = 'APPROVED' OR reason IS NOT NULL)
);
CREATE INDEX outcome_assessment_decisions_assessment_idx
    ON public.outcome_assessment_decisions (tenant_id, assessment_id, decided_at, id);
CREATE INDEX outcome_assessment_decisions_tenant_idx
    ON public.outcome_assessment_decisions (tenant_id, decided_at DESC, id);

ALTER TABLE public.outcome_assessments           OWNER TO validexia_outcome_assessment_owner;
ALTER TABLE public.outcome_assessment_versions   OWNER TO validexia_outcome_assessment_owner;
ALTER TABLE public.outcome_assessment_decisions  OWNER TO validexia_outcome_assessment_owner;

-- Cross-module reads for the owner role only (never validexia_app):
-- eligibility and review-time revalidation read source state; nothing here
-- ever writes an operational record.
GRANT SELECT ON public.memberships TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.users TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.scenario_decision_packages TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.scenario_decision_package_decisions
    TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.scenario_execution_plans TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.scenario_execution_instructions TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.remediation_plans TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.monitoring_records TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.documents TO validexia_outcome_assessment_owner;
GRANT SELECT ON public.document_evidence_links TO validexia_outcome_assessment_owner;
-- The documents owner verifies the assessment target (existence, tenant,
-- DRAFT status) inside link/unlink under the assessment row lock, so a link
-- cannot race a submission; it never writes assessment content. The narrow
-- column grant exists only because SELECT ... FOR UPDATE requires UPDATE
-- privilege (the V28 package precedent); the FORCE RLS policy still binds
-- it to the tenant context.
GRANT SELECT ON public.outcome_assessments TO validexia_documents_owner;
GRANT UPDATE (version, updated_at) ON public.outcome_assessments
    TO validexia_documents_owner;

ALTER TABLE public.outcome_assessments          ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outcome_assessments          FORCE ROW LEVEL SECURITY;
ALTER TABLE public.outcome_assessment_versions  ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outcome_assessment_versions  FORCE ROW LEVEL SECURITY;
ALTER TABLE public.outcome_assessment_decisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outcome_assessment_decisions FORCE ROW LEVEL SECURITY;

CREATE POLICY outcome_assessments_owner_tenant ON public.outcome_assessments
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY outcome_assessment_versions_owner_tenant
    ON public.outcome_assessment_versions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY outcome_assessment_decisions_owner_tenant
    ON public.outcome_assessment_decisions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Lifecycle and immutability guards, enforced in the database so no caller
-- (application bug included) can rewrite provenance: identity and the
-- approved-version/plan binding never change, scope and content freeze the
-- moment the assessment leaves DRAFT, status moves only along the documented
-- lifecycle, and terminal states are sticky.
CREATE FUNCTION public.outcome_assessments_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.package_id IS DISTINCT FROM OLD.package_id
       OR NEW.approved_submission_version IS DISTINCT FROM OLD.approved_submission_version
       OR NEW.approval_decision_id IS DISTINCT FROM OLD.approval_decision_id
       OR NEW.execution_plan_id IS DISTINCT FROM OLD.execution_plan_id
       OR NEW.assessor_user_id IS DISTINCT FROM OLD.assessor_user_id
       OR NEW.supersedes_assessment_id IS DISTINCT FROM OLD.supersedes_assessment_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'outcome assessment provenance is immutable';
    END IF;
    IF OLD.status <> 'DRAFT'
       AND (NEW.scope_type IS DISTINCT FROM OLD.scope_type
            OR NEW.scope_refs IS DISTINCT FROM OLD.scope_refs
            OR NEW.content IS DISTINCT FROM OLD.content
            OR NEW.observed_classification IS DISTINCT FROM OLD.observed_classification
            OR NEW.conclusion IS DISTINCT FROM OLD.conclusion) THEN
        RAISE EXCEPTION 'submitted outcome assessment content is immutable; revise to a new version'
            USING ERRCODE = '22023';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'DRAFT' AND NEW.status IN ('SUBMITTED', 'WITHDRAWN'))
             OR (OLD.status = 'SUBMITTED'
                 AND NEW.status IN ('APPROVED', 'REJECTED', 'CHANGES_REQUESTED',
                                    'WITHDRAWN', 'DRAFT'))
             OR (OLD.status = 'CHANGES_REQUESTED'
                 AND NEW.status IN ('DRAFT', 'WITHDRAWN'))) THEN
        RAISE EXCEPTION 'invalid outcome assessment status transition % -> %',
            OLD.status, NEW.status USING ERRCODE = '22023';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.outcome_assessments_guard() FROM PUBLIC;
ALTER FUNCTION public.outcome_assessments_guard()
    OWNER TO validexia_outcome_assessment_owner;
CREATE TRIGGER outcome_assessments_guard
    BEFORE UPDATE ON public.outcome_assessments
    FOR EACH ROW EXECUTE FUNCTION public.outcome_assessments_guard();

-- Submitted versions and decisions are append-only.
CREATE FUNCTION public.outcome_assessment_history_append_only_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'outcome assessment history is append-only';
END $$;
REVOKE ALL ON FUNCTION public.outcome_assessment_history_append_only_guard() FROM PUBLIC;
ALTER FUNCTION public.outcome_assessment_history_append_only_guard()
    OWNER TO validexia_outcome_assessment_owner;
CREATE TRIGGER outcome_assessment_versions_append_only
    BEFORE UPDATE OR DELETE ON public.outcome_assessment_versions
    FOR EACH ROW EXECUTE FUNCTION public.outcome_assessment_history_append_only_guard();
CREATE TRIGGER outcome_assessment_decisions_append_only
    BEFORE UPDATE OR DELETE ON public.outcome_assessment_decisions
    FOR EACH ROW EXECUTE FUNCTION public.outcome_assessment_history_append_only_guard();

-- ---------------------------------------------------------------------------
-- Reads. Assessment rows carry the proposed conclusion and, once decided,
-- the latest decision, so list/queue views never guess review state.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.list_outcome_assessments(
    p_tenant_id uuid, p_package_id uuid, p_execution_plan_id uuid,
    p_status text, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, execution_plan_id uuid, scope_type text,
    scope_refs jsonb, status text, assessor_user_id uuid,
    supersedes_assessment_id uuid, content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, latest_decision_type text,
    latest_decided_by_user_id uuid, latest_decided_at timestamptz,
    latest_decision_reason text,
    version int, created_at timestamptz, updated_at timestamptz,
    total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN
        ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN') THEN
        RAISE EXCEPTION 'unknown outcome assessment status' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT a.id, a.tenant_id, a.package_id, pkg.title, pkg.status,
           a.approved_submission_version, a.approval_decision_id,
           a.execution_plan_id, a.scope_type, a.scope_refs, a.status,
           a.assessor_user_id, a.supersedes_assessment_id, a.content,
           a.observed_classification, a.conclusion, a.causal_attribution,
           a.submission_version, a.submitted_by_user_id, a.submitted_at,
           a.withdrawn_by_user_id, a.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           d.decision_type, d.decided_by_user_id, d.decided_at, d.reason,
           a.version, a.created_at, a.updated_at,
           pg_catalog.count(*) OVER ()
    FROM public.outcome_assessments a
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = a.tenant_id AND pkg.id = a.package_id
    LEFT JOIN LATERAL (
        SELECT dec.decision_type, dec.decided_by_user_id, dec.decided_at, dec.reason
        FROM public.outcome_assessment_decisions dec
        WHERE dec.tenant_id = a.tenant_id AND dec.assessment_id = a.id
        ORDER BY dec.submission_version DESC
        LIMIT 1) d ON true
    WHERE a.tenant_id = p_tenant_id
      AND (p_package_id IS NULL OR a.package_id = p_package_id)
      AND (p_execution_plan_id IS NULL OR a.execution_plan_id = p_execution_plan_id)
      AND (p_status IS NULL OR a.status = p_status)
    ORDER BY a.created_at DESC, a.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 50), 1), 100)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_outcome_assessments(uuid, uuid, uuid, text, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_outcome_assessments(uuid, uuid, uuid, text, int, int) TO validexia_app;
ALTER FUNCTION public.list_outcome_assessments(uuid, uuid, uuid, text, int, int) OWNER TO validexia_outcome_assessment_owner;

CREATE FUNCTION public.get_outcome_assessment(p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, execution_plan_id uuid, scope_type text,
    scope_refs jsonb, status text, assessor_user_id uuid,
    supersedes_assessment_id uuid, content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, latest_decision_type text,
    latest_decided_by_user_id uuid, latest_decided_at timestamptz,
    latest_decision_reason text,
    version int, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.tenant_id, a.package_id, pkg.title, pkg.status,
           a.approved_submission_version, a.approval_decision_id,
           a.execution_plan_id, a.scope_type, a.scope_refs, a.status,
           a.assessor_user_id, a.supersedes_assessment_id, a.content,
           a.observed_classification, a.conclusion, a.causal_attribution,
           a.submission_version, a.submitted_by_user_id, a.submitted_at,
           a.withdrawn_by_user_id, a.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           d.decision_type, d.decided_by_user_id, d.decided_at, d.reason,
           a.version, a.created_at, a.updated_at
    FROM public.outcome_assessments a
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = a.tenant_id AND pkg.id = a.package_id
    LEFT JOIN LATERAL (
        SELECT dec.decision_type, dec.decided_by_user_id, dec.decided_at, dec.reason
        FROM public.outcome_assessment_decisions dec
        WHERE dec.tenant_id = a.tenant_id AND dec.assessment_id = a.id
        ORDER BY dec.submission_version DESC
        LIMIT 1) d ON true
    WHERE a.tenant_id = p_tenant_id AND a.id = p_assessment_id;
END $$;
REVOKE ALL ON FUNCTION public.get_outcome_assessment(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_outcome_assessment(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_outcome_assessment(uuid, uuid) OWNER TO validexia_outcome_assessment_owner;

CREATE FUNCTION public.list_outcome_assessment_versions(
    p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, assessment_id uuid, submission_version int,
    scope_type text, scope_refs jsonb, content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    evidence_refs jsonb, submitted_by_user_id uuid, submitted_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT v.id, v.tenant_id, v.assessment_id, v.submission_version,
           v.scope_type, v.scope_refs, v.content, v.observed_classification,
           v.conclusion, v.causal_attribution, v.evidence_refs,
           v.submitted_by_user_id, v.submitted_at
    FROM public.outcome_assessment_versions v
    WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id
    ORDER BY v.submission_version
    LIMIT 500;
END $$;
REVOKE ALL ON FUNCTION public.list_outcome_assessment_versions(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_outcome_assessment_versions(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_outcome_assessment_versions(uuid, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Decisions for one assessment, or the tenant-wide decision history when
-- p_assessment_id is null (Decisions workspace).
CREATE FUNCTION public.list_outcome_assessment_decisions(
    p_tenant_id uuid, p_assessment_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, assessment_id uuid, submission_version int,
    decision_type text, reason text, decided_by_user_id uuid,
    decided_at timestamptz, total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT d.id, d.tenant_id, d.assessment_id, d.submission_version,
           d.decision_type, d.reason, d.decided_by_user_id, d.decided_at,
           pg_catalog.count(*) OVER ()
    FROM public.outcome_assessment_decisions d
    WHERE d.tenant_id = p_tenant_id
      AND (p_assessment_id IS NULL OR d.assessment_id = p_assessment_id)
    ORDER BY d.decided_at DESC, d.id DESC
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 50), 1), 200)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_outcome_assessment_decisions(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_outcome_assessment_decisions(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_outcome_assessment_decisions(uuid, uuid, int, int) OWNER TO validexia_outcome_assessment_owner;

-- Active M3.12 evidence links for one assessment with document metadata.
-- Metadata only: no copies, no storage keys, no content. A link is
-- supporting material, never proof an outcome occurred.
CREATE FUNCTION public.list_outcome_assessment_evidence(
    p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    link_id uuid, document_id uuid, file_name text, file_type text,
    file_size bigint, sha256 text, processing_status text,
    linked_by_user_id uuid, linked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.document_id, doc.file_name, doc.file_type, doc.file_size,
           doc.sha256, doc.processing_status, e.linked_by_user_id, e.created_at
    FROM public.document_evidence_links e
    JOIN public.documents doc
      ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
    WHERE e.tenant_id = p_tenant_id
      AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = p_assessment_id
      AND e.unlinked_at IS NULL
    ORDER BY e.created_at, e.id
    LIMIT 50;
END $$;
REVOKE ALL ON FUNCTION public.list_outcome_assessment_evidence(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_outcome_assessment_evidence(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_outcome_assessment_evidence(uuid, uuid) OWNER TO validexia_outcome_assessment_owner;

-- ---------------------------------------------------------------------------
-- Mutations. Every function inlines the fail-closed tenant/actor guards and
-- the active-membership check (M3.11 pinned surface), derives the actor from
-- app.user_id, and runs in the caller's transaction; the application appends
-- the matching audit event in that same transaction. No function here writes
-- any operational record.
-- ---------------------------------------------------------------------------

-- Creates a DRAFT assessment. Eligibility and explicit scope are fully
-- validated here; creating a draft assesses nothing and changes nothing.
CREATE FUNCTION public.create_outcome_assessment(
    p_tenant_id uuid, p_package_id uuid, p_execution_plan_id uuid,
    p_scope_type text, p_scope_refs jsonb, p_content jsonb,
    p_supersedes_assessment_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_decision_id uuid;
    v_superseded public.outcome_assessments%ROWTYPE;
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
    -- Eligibility: exact approved package version + execution plan bound to
    -- it, revalidated from source rows every time.
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = p_package_id AND p.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.status <> 'APPROVED' THEN
        RAISE EXCEPTION 'outcome assessment requires an approved package; this package is %',
            v_package.status USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans pl
    WHERE pl.id = p_execution_plan_id AND pl.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_plan.package_id IS DISTINCT FROM p_package_id THEN
        RAISE EXCEPTION 'execution plan does not belong to this package'
            USING ERRCODE = '22023';
    END IF;
    IF v_plan.approved_submission_version IS DISTINCT FROM v_package.submission_version THEN
        RAISE EXCEPTION 'execution plan is bound to approved version % but the package approved version is %; provenance for this version is unavailable',
            v_plan.approved_submission_version, v_package.submission_version
            USING ERRCODE = '22023';
    END IF;
    SELECT d.id INTO v_decision_id
    FROM public.scenario_decision_package_decisions d
    WHERE d.tenant_id = p_tenant_id AND d.package_id = p_package_id
      AND d.id = v_plan.approval_decision_id
      AND d.decision_type = 'APPROVE_PREPARATION'
      AND d.submission_version = v_package.submission_version
      AND d.decided_by_user_id <> v_package.submitted_by_user_id
      AND d.decided_by_user_id <> v_package.owner_user_id;
    IF v_decision_id IS NULL THEN
        RAISE EXCEPTION 'no independent manager approval exists for the approved package version; provenance is unavailable'
            USING ERRCODE = '22023';
    END IF;
    -- Explicit scope validation: typed ids only, same tenant, linked to the
    -- execution plan by instruction identity or instruction target/result.
    IF p_scope_type IS NULL OR p_scope_type NOT IN
        ('INSTRUCTION', 'INSTRUCTION_GROUP', 'REMEDIATION_OUTCOME', 'MONITORING_OUTCOME') THEN
        RAISE EXCEPTION 'unknown outcome assessment scope type' USING ERRCODE = '22023';
    END IF;
    IF p_scope_refs IS NULL OR pg_catalog.jsonb_typeof(p_scope_refs) <> 'array'
       OR pg_catalog.jsonb_array_length(p_scope_refs) NOT BETWEEN 1 AND 50 THEN
        RAISE EXCEPTION 'scope must name between 1 and 50 explicit records'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE pg_catalog.jsonb_typeof(r) <> 'object'
                  OR r ->> 'type' IS NULL
                  OR r ->> 'type' NOT IN ('INSTRUCTION', 'REMEDIATION_PLAN', 'MONITORING_RECORD')
                  OR r ->> 'id' IS NULL
                  OR NOT pg_catalog.pg_input_is_valid(r ->> 'id', 'uuid')) THEN
        RAISE EXCEPTION 'every scope reference must be a typed explicit id'
            USING ERRCODE = '22023';
    END IF;
    IF (SELECT pg_catalog.count(*) FROM pg_catalog.jsonb_array_elements(p_scope_refs) r)
       <> (SELECT pg_catalog.count(DISTINCT (r ->> 'type') || ':' || (r ->> 'id'))
           FROM pg_catalog.jsonb_array_elements(p_scope_refs) r) THEN
        RAISE EXCEPTION 'scope references must not repeat a record' USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'INSTRUCTION'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'INSTRUCTION') THEN
        RAISE EXCEPTION 'INSTRUCTION scope must name exactly one instruction'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'INSTRUCTION_GROUP'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) >= 2
                AND NOT EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
                                WHERE r ->> 'type' <> 'INSTRUCTION')) THEN
        RAISE EXCEPTION 'INSTRUCTION_GROUP scope must name at least two instructions'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'REMEDIATION_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'REMEDIATION_PLAN') THEN
        RAISE EXCEPTION 'REMEDIATION_OUTCOME scope must name exactly one remediation plan'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'MONITORING_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'MONITORING_RECORD') THEN
        RAISE EXCEPTION 'MONITORING_OUTCOME scope must name exactly one monitoring record'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'INSTRUCTION'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = p_execution_plan_id
                                   AND i.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped instruction not found in this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.remediation_plans rp
                                 WHERE rp.tenant_id = p_tenant_id
                                   AND rp.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped remediation plan not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = p_execution_plan_id
                                   AND ((i.target_type = 'REMEDIATION_PLAN'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'REMEDIATION_PLAN'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped remediation plan is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.monitoring_records mr
                                 WHERE mr.tenant_id = p_tenant_id
                                   AND mr.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped monitoring record not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = p_execution_plan_id
                                   AND ((i.target_type = 'MONITORING_RECORD'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'MONITORING_RECORD'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped monitoring record is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF p_content IS NULL OR pg_catalog.jsonb_typeof(p_content) <> 'object' THEN
        RAISE EXCEPTION 'assessment content must be a structured object' USING ERRCODE = '22023';
    END IF;
    IF p_supersedes_assessment_id IS NOT NULL THEN
        SELECT * INTO v_superseded
        FROM public.outcome_assessments a
        WHERE a.id = p_supersedes_assessment_id AND a.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'superseded outcome assessment not found in tenant';
        END IF;
        IF v_superseded.package_id IS DISTINCT FROM p_package_id
           OR v_superseded.execution_plan_id IS DISTINCT FROM p_execution_plan_id THEN
            RAISE EXCEPTION 'a correcting assessment must reference an earlier assessment of the same package and execution plan'
                USING ERRCODE = '22023';
        END IF;
        IF v_superseded.status NOT IN ('APPROVED', 'REJECTED', 'WITHDRAWN') THEN
            RAISE EXCEPTION 'only a terminal assessment can be superseded; this assessment is %',
                v_superseded.status USING ERRCODE = '22023';
        END IF;
    END IF;
    INSERT INTO public.outcome_assessments (
        tenant_id, package_id, approved_submission_version, approval_decision_id,
        execution_plan_id, scope_type, scope_refs, assessor_user_id,
        supersedes_assessment_id, content, observed_classification, conclusion)
    VALUES (p_tenant_id, p_package_id, v_package.submission_version, v_decision_id,
            p_execution_plan_id, p_scope_type, p_scope_refs, p_actor_id,
            p_supersedes_assessment_id, p_content,
            p_content ->> 'observedClassification', p_content ->> 'conclusion')
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_outcome_assessment(uuid, uuid, uuid, text, jsonb, jsonb, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_outcome_assessment(uuid, uuid, uuid, text, jsonb, jsonb, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.create_outcome_assessment(uuid, uuid, uuid, text, jsonb, jsonb, uuid, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Updates a DRAFT assessment (assessor only, optimistic version). Submitted
-- content can never be edited here; correction is a new submitted version.
CREATE FUNCTION public.update_outcome_assessment_draft(
    p_tenant_id uuid, p_assessment_id uuid, p_expected_version int,
    p_scope_type text, p_scope_refs jsonb, p_content jsonb, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_assessment public.outcome_assessments%ROWTYPE;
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
    SELECT * INTO v_assessment
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'outcome assessment not found in tenant';
    END IF;
    IF v_assessment.assessor_user_id IS DISTINCT FROM p_actor_id THEN
        RAISE EXCEPTION 'only the assessor may edit this outcome assessment';
    END IF;
    IF v_assessment.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'only a draft outcome assessment can be edited; this assessment is %',
            v_assessment.status USING ERRCODE = '22023';
    END IF;
    IF v_assessment.version IS DISTINCT FROM p_expected_version THEN
        RAISE EXCEPTION 'stale version: the outcome assessment changed since it was read'
            USING ERRCODE = '22023';
    END IF;
    -- Explicit scope validation: typed ids only, same tenant, linked to the
    -- execution plan by instruction identity or instruction target/result.
    IF p_scope_type IS NULL OR p_scope_type NOT IN
        ('INSTRUCTION', 'INSTRUCTION_GROUP', 'REMEDIATION_OUTCOME', 'MONITORING_OUTCOME') THEN
        RAISE EXCEPTION 'unknown outcome assessment scope type' USING ERRCODE = '22023';
    END IF;
    IF p_scope_refs IS NULL OR pg_catalog.jsonb_typeof(p_scope_refs) <> 'array'
       OR pg_catalog.jsonb_array_length(p_scope_refs) NOT BETWEEN 1 AND 50 THEN
        RAISE EXCEPTION 'scope must name between 1 and 50 explicit records'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE pg_catalog.jsonb_typeof(r) <> 'object'
                  OR r ->> 'type' IS NULL
                  OR r ->> 'type' NOT IN ('INSTRUCTION', 'REMEDIATION_PLAN', 'MONITORING_RECORD')
                  OR r ->> 'id' IS NULL
                  OR NOT pg_catalog.pg_input_is_valid(r ->> 'id', 'uuid')) THEN
        RAISE EXCEPTION 'every scope reference must be a typed explicit id'
            USING ERRCODE = '22023';
    END IF;
    IF (SELECT pg_catalog.count(*) FROM pg_catalog.jsonb_array_elements(p_scope_refs) r)
       <> (SELECT pg_catalog.count(DISTINCT (r ->> 'type') || ':' || (r ->> 'id'))
           FROM pg_catalog.jsonb_array_elements(p_scope_refs) r) THEN
        RAISE EXCEPTION 'scope references must not repeat a record' USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'INSTRUCTION'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'INSTRUCTION') THEN
        RAISE EXCEPTION 'INSTRUCTION scope must name exactly one instruction'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'INSTRUCTION_GROUP'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) >= 2
                AND NOT EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
                                WHERE r ->> 'type' <> 'INSTRUCTION')) THEN
        RAISE EXCEPTION 'INSTRUCTION_GROUP scope must name at least two instructions'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'REMEDIATION_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'REMEDIATION_PLAN') THEN
        RAISE EXCEPTION 'REMEDIATION_OUTCOME scope must name exactly one remediation plan'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_type = 'MONITORING_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(p_scope_refs) = 1
                AND p_scope_refs -> 0 ->> 'type' = 'MONITORING_RECORD') THEN
        RAISE EXCEPTION 'MONITORING_OUTCOME scope must name exactly one monitoring record'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'INSTRUCTION'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND i.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped instruction not found in this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.remediation_plans rp
                                 WHERE rp.tenant_id = p_tenant_id
                                   AND rp.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped remediation plan not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND ((i.target_type = 'REMEDIATION_PLAN'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'REMEDIATION_PLAN'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped remediation plan is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.monitoring_records mr
                                 WHERE mr.tenant_id = p_tenant_id
                                   AND mr.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped monitoring record not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND ((i.target_type = 'MONITORING_RECORD'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'MONITORING_RECORD'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped monitoring record is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF p_content IS NULL OR pg_catalog.jsonb_typeof(p_content) <> 'object' THEN
        RAISE EXCEPTION 'assessment content must be a structured object' USING ERRCODE = '22023';
    END IF;
    UPDATE public.outcome_assessments
    SET scope_type = p_scope_type,
        scope_refs = p_scope_refs,
        content = p_content,
        observed_classification = p_content ->> 'observedClassification',
        conclusion = p_content ->> 'conclusion',
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_outcome_assessment_draft(uuid, uuid, int, text, jsonb, jsonb, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_outcome_assessment_draft(uuid, uuid, int, text, jsonb, jsonb, uuid) TO validexia_app;
ALTER FUNCTION public.update_outcome_assessment_draft(uuid, uuid, int, text, jsonb, jsonb, uuid) OWNER TO validexia_outcome_assessment_owner;


-- Submits a draft: eligibility, scope, structured content, conclusion-
-- evidence minimums, and evidence availability are revalidated, the exact
-- content/scope/evidence set and source fingerprint are frozen into an
-- append-only version row, and the assessment becomes SUBMITTED -- all in
-- the caller's transaction. Unsupported conclusions are refused, never
-- silently downgraded. Submitting changes no operational record.
CREATE FUNCTION public.submit_outcome_assessment(
    p_tenant_id uuid, p_assessment_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_assessment public.outcome_assessments%ROWTYPE;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_decision_id uuid;
    v_evidence_refs jsonb;
    v_evidence_count int;
    v_fingerprint jsonb;
    v_submission_version int;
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
    SELECT * INTO v_assessment
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'outcome assessment not found in tenant';
    END IF;
    IF v_assessment.assessor_user_id IS DISTINCT FROM p_actor_id THEN
        RAISE EXCEPTION 'only the assessor may submit this outcome assessment';
    END IF;
    IF v_assessment.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'only a draft outcome assessment can be submitted; this assessment is %',
            v_assessment.status USING ERRCODE = '22023';
    END IF;
    IF v_assessment.version IS DISTINCT FROM p_expected_version THEN
        RAISE EXCEPTION 'stale version: the outcome assessment changed since it was read'
            USING ERRCODE = '22023';
    END IF;
    -- Eligibility: exact approved package version + execution plan bound to
    -- it, revalidated from source rows every time.
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = v_assessment.package_id AND p.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.status <> 'APPROVED' THEN
        RAISE EXCEPTION 'outcome assessment requires an approved package; this package is %',
            v_package.status USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans pl
    WHERE pl.id = v_assessment.execution_plan_id AND pl.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_plan.package_id IS DISTINCT FROM v_assessment.package_id THEN
        RAISE EXCEPTION 'execution plan does not belong to this package'
            USING ERRCODE = '22023';
    END IF;
    IF v_plan.approved_submission_version IS DISTINCT FROM v_package.submission_version THEN
        RAISE EXCEPTION 'execution plan is bound to approved version % but the package approved version is %; provenance for this version is unavailable',
            v_plan.approved_submission_version, v_package.submission_version
            USING ERRCODE = '22023';
    END IF;
    SELECT d.id INTO v_decision_id
    FROM public.scenario_decision_package_decisions d
    WHERE d.tenant_id = p_tenant_id AND d.package_id = v_assessment.package_id
      AND d.id = v_plan.approval_decision_id
      AND d.decision_type = 'APPROVE_PREPARATION'
      AND d.submission_version = v_package.submission_version
      AND d.decided_by_user_id <> v_package.submitted_by_user_id
      AND d.decided_by_user_id <> v_package.owner_user_id;
    IF v_decision_id IS NULL THEN
        RAISE EXCEPTION 'no independent manager approval exists for the approved package version; provenance is unavailable'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.approved_submission_version IS DISTINCT FROM v_package.submission_version
       OR v_assessment.approval_decision_id IS DISTINCT FROM v_decision_id THEN
        RAISE EXCEPTION 'the approved package version changed since this assessment was drafted; provenance is unavailable for the drafted version'
            USING ERRCODE = '22023';
    END IF;
    -- Explicit scope validation: typed ids only, same tenant, linked to the
    -- execution plan by instruction identity or instruction target/result.
    IF v_assessment.scope_type IS NULL OR v_assessment.scope_type NOT IN
        ('INSTRUCTION', 'INSTRUCTION_GROUP', 'REMEDIATION_OUTCOME', 'MONITORING_OUTCOME') THEN
        RAISE EXCEPTION 'unknown outcome assessment scope type' USING ERRCODE = '22023';
    END IF;
    IF v_assessment.scope_refs IS NULL OR pg_catalog.jsonb_typeof(v_assessment.scope_refs) <> 'array'
       OR pg_catalog.jsonb_array_length(v_assessment.scope_refs) NOT BETWEEN 1 AND 50 THEN
        RAISE EXCEPTION 'scope must name between 1 and 50 explicit records'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE pg_catalog.jsonb_typeof(r) <> 'object'
                  OR r ->> 'type' IS NULL
                  OR r ->> 'type' NOT IN ('INSTRUCTION', 'REMEDIATION_PLAN', 'MONITORING_RECORD')
                  OR r ->> 'id' IS NULL
                  OR NOT pg_catalog.pg_input_is_valid(r ->> 'id', 'uuid')) THEN
        RAISE EXCEPTION 'every scope reference must be a typed explicit id'
            USING ERRCODE = '22023';
    END IF;
    IF (SELECT pg_catalog.count(*) FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r)
       <> (SELECT pg_catalog.count(DISTINCT (r ->> 'type') || ':' || (r ->> 'id'))
           FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r) THEN
        RAISE EXCEPTION 'scope references must not repeat a record' USING ERRCODE = '22023';
    END IF;
    IF v_assessment.scope_type = 'INSTRUCTION'
       AND NOT (pg_catalog.jsonb_array_length(v_assessment.scope_refs) = 1
                AND v_assessment.scope_refs -> 0 ->> 'type' = 'INSTRUCTION') THEN
        RAISE EXCEPTION 'INSTRUCTION scope must name exactly one instruction'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.scope_type = 'INSTRUCTION_GROUP'
       AND NOT (pg_catalog.jsonb_array_length(v_assessment.scope_refs) >= 2
                AND NOT EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
                                WHERE r ->> 'type' <> 'INSTRUCTION')) THEN
        RAISE EXCEPTION 'INSTRUCTION_GROUP scope must name at least two instructions'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.scope_type = 'REMEDIATION_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(v_assessment.scope_refs) = 1
                AND v_assessment.scope_refs -> 0 ->> 'type' = 'REMEDIATION_PLAN') THEN
        RAISE EXCEPTION 'REMEDIATION_OUTCOME scope must name exactly one remediation plan'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.scope_type = 'MONITORING_OUTCOME'
       AND NOT (pg_catalog.jsonb_array_length(v_assessment.scope_refs) = 1
                AND v_assessment.scope_refs -> 0 ->> 'type' = 'MONITORING_RECORD') THEN
        RAISE EXCEPTION 'MONITORING_OUTCOME scope must name exactly one monitoring record'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE r ->> 'type' = 'INSTRUCTION'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND i.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped instruction not found in this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.remediation_plans rp
                                 WHERE rp.tenant_id = p_tenant_id
                                   AND rp.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped remediation plan not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE r ->> 'type' = 'REMEDIATION_PLAN'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND ((i.target_type = 'REMEDIATION_PLAN'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'REMEDIATION_PLAN'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped remediation plan is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.monitoring_records mr
                                 WHERE mr.tenant_id = p_tenant_id
                                   AND mr.id = (r ->> 'id')::uuid)) THEN
        RAISE EXCEPTION 'scoped monitoring record not found in tenant' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
               WHERE r ->> 'type' = 'MONITORING_RECORD'
                 AND NOT EXISTS (SELECT 1 FROM public.scenario_execution_instructions i
                                 WHERE i.tenant_id = p_tenant_id
                                   AND i.plan_id = v_assessment.execution_plan_id
                                   AND ((i.target_type = 'MONITORING_RECORD'
                                         AND i.target_id = (r ->> 'id')::uuid)
                                        OR (i.result_type = 'MONITORING_RECORD'
                                            AND i.result_id = (r ->> 'id')::uuid)))) THEN
        RAISE EXCEPTION 'scoped monitoring record is not explicitly linked to this execution plan'
            USING ERRCODE = '22023';
    END IF;
    -- Structured content minimums (the application validates the full shape;
    -- these are the database backstops for the conclusion-evidence rules).
    IF v_assessment.observed_classification IS NULL THEN
        RAISE EXCEPTION 'an observed outcome classification is required before submission'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.conclusion IS NULL THEN
        RAISE EXCEPTION 'a proposed effectiveness conclusion is required before submission'
            USING ERRCODE = '22023';
    END IF;
    IF pg_catalog.btrim(COALESCE(v_assessment.content ->> 'observedExplanation', '')) = ''
       OR pg_catalog.btrim(COALESCE(v_assessment.content ->> 'conclusionExplanation', '')) = '' THEN
        RAISE EXCEPTION 'observed and conclusion explanations are required before submission'
            USING ERRCODE = '22023';
    END IF;
    SELECT pg_catalog.count(*) INTO v_evidence_count
    FROM public.document_evidence_links e
    JOIN public.documents doc
      ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
    WHERE e.tenant_id = p_tenant_id
      AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = p_assessment_id
      AND e.unlinked_at IS NULL AND doc.processing_status = 'Ready';
    IF EXISTS (SELECT 1 FROM public.document_evidence_links e
               JOIN public.documents doc
                 ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
               WHERE e.tenant_id = p_tenant_id
                 AND e.target_type = 'OUTCOME_ASSESSMENT'
                 AND e.target_id = p_assessment_id
                 AND e.unlinked_at IS NULL AND doc.processing_status <> 'Ready') THEN
        RAISE EXCEPTION 'linked evidence is not available (document is not Ready); unlink it or wait for processing'
            USING ERRCODE = '22023';
    END IF;
    -- Every active evidence link must carry a recorded source and reason in
    -- the content, and every evidence note must name an active link.
    IF EXISTS (SELECT 1 FROM public.document_evidence_links e
               WHERE e.tenant_id = p_tenant_id
                 AND e.target_type = 'OUTCOME_ASSESSMENT'
                 AND e.target_id = p_assessment_id AND e.unlinked_at IS NULL
                 AND NOT EXISTS (
                     SELECT 1 FROM pg_catalog.jsonb_array_elements(
                         COALESCE(v_assessment.content -> 'evidenceNotes', '[]'::jsonb)) n
                     WHERE n ->> 'documentId' = e.document_id::text
                       AND pg_catalog.btrim(COALESCE(n ->> 'source', '')) <> ''
                       AND pg_catalog.btrim(COALESCE(n ->> 'why', '')) <> '')) THEN
        RAISE EXCEPTION 'every linked evidence document needs a recorded source and reason'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(
                   COALESCE(v_assessment.content -> 'evidenceNotes', '[]'::jsonb)) n
               WHERE NOT EXISTS (
                   SELECT 1 FROM public.document_evidence_links e
                   WHERE e.tenant_id = p_tenant_id
                     AND e.target_type = 'OUTCOME_ASSESSMENT'
                     AND e.target_id = p_assessment_id AND e.unlinked_at IS NULL
                     AND e.document_id::text = n ->> 'documentId')) THEN
        RAISE EXCEPTION 'an evidence note names a document that is not actively linked'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.conclusion IN ('EFFECTIVE', 'PARTIALLY_EFFECTIVE') THEN
        IF v_assessment.observed_classification <> 'POSITIVE_CHANGE_OBSERVED' THEN
            RAISE EXCEPTION 'a positive conclusion requires a documented positive change observation'
                USING ERRCODE = '22023';
        END IF;
        IF COALESCE((v_assessment.content -> 'baseline' ->> 'available')::boolean, false) IS NOT TRUE
           OR COALESCE((v_assessment.content -> 'current' ->> 'available')::boolean, false) IS NOT TRUE
           OR COALESCE((v_assessment.content ->> 'comparisonSupported')::boolean, false) IS NOT TRUE THEN
            RAISE EXCEPTION 'a positive conclusion requires an available baseline, an available current source, and a supported comparison'
                USING ERRCODE = '22023';
        END IF;
        IF v_evidence_count < 1 THEN
            RAISE EXCEPTION 'a positive conclusion requires at least one available evidence document; instruction success alone is never effectiveness'
                USING ERRCODE = '22023';
        END IF;
        -- A failed, blocked, cancelled, or unexecuted scoped instruction can
        -- be assessed, but never as a successful outcome.
        IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r
                   JOIN public.scenario_execution_instructions i
                     ON i.tenant_id = p_tenant_id AND i.id = (r ->> 'id')::uuid
                   WHERE r ->> 'type' = 'INSTRUCTION' AND i.status <> 'SUCCEEDED') THEN
            RAISE EXCEPTION 'a failed or unexecuted instruction can never support a positive conclusion'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF v_assessment.conclusion = 'NOT_EFFECTIVE' THEN
        IF v_assessment.observed_classification NOT IN
            ('NO_CHANGE_OBSERVED', 'NEGATIVE_CHANGE_OBSERVED') THEN
            RAISE EXCEPTION 'NOT_EFFECTIVE requires a no-change or negative-change observation'
                USING ERRCODE = '22023';
        END IF;
        IF COALESCE((v_assessment.content -> 'current' ->> 'available')::boolean, false) IS NOT TRUE
           OR v_evidence_count < 1 THEN
            RAISE EXCEPTION 'NOT_EFFECTIVE requires an available current source and at least one available evidence document'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    SELECT COALESCE(pg_catalog.jsonb_agg(
               pg_catalog.jsonb_build_object(
                   'linkId', e.id, 'documentId', e.document_id,
                   'fileName', doc.file_name, 'sha256', doc.sha256,
                   'source', n.note ->> 'source', 'why', n.note ->> 'why')
               ORDER BY e.created_at, e.id), '[]'::jsonb)
    INTO v_evidence_refs
    FROM public.document_evidence_links e
    JOIN public.documents doc
      ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
    LEFT JOIN LATERAL (
        SELECT note FROM pg_catalog.jsonb_array_elements(
            COALESCE(v_assessment.content -> 'evidenceNotes', '[]'::jsonb)) note
        WHERE note ->> 'documentId' = e.document_id::text
        LIMIT 1) n ON true
    WHERE e.tenant_id = p_tenant_id
      AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = p_assessment_id
      AND e.unlinked_at IS NULL;
    SELECT pg_catalog.jsonb_build_object(
        'package', (SELECT pg_catalog.jsonb_build_object(
                        'status', p.status,
                        'submissionVersion', p.submission_version)
                    FROM public.scenario_decision_packages p
                    WHERE p.tenant_id = p_tenant_id AND p.id = v_assessment.package_id),
        'plan', (SELECT pg_catalog.jsonb_build_object(
                     'status', pl.status, 'version', pl.version)
                 FROM public.scenario_execution_plans pl
                 WHERE pl.tenant_id = p_tenant_id AND pl.id = v_assessment.execution_plan_id),
        'scope', (SELECT COALESCE(pg_catalog.jsonb_agg(s.state ORDER BY s.sort_key), '[]'::jsonb)
                  FROM (SELECT (r ->> 'type') || ':' || (r ->> 'id') AS sort_key,
                               CASE r ->> 'type'
                                   WHEN 'INSTRUCTION' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'INSTRUCTION', 'id', i.id,
                                            'status', i.status, 'version', i.version,
                                            'attemptCount', i.attempt_count,
                                            'resultType', i.result_type,
                                            'resultId', i.result_id)
                                        FROM public.scenario_execution_instructions i
                                        WHERE i.tenant_id = p_tenant_id
                                          AND i.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'INSTRUCTION', 'id', r ->> 'id',
                                           'missing', true))
                                   WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'REMEDIATION_PLAN', 'id', rp.id,
                                            'status', rp.status, 'version', rp.version,
                                            'cycle', rp.cycle,
                                            'submissionVersion', rp.submission_version)
                                        FROM public.remediation_plans rp
                                        WHERE rp.tenant_id = p_tenant_id
                                          AND rp.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'REMEDIATION_PLAN', 'id', r ->> 'id',
                                           'missing', true))
                                   ELSE COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'MONITORING_RECORD', 'id', mr.id,
                                            'status', mr.status, 'version', mr.version,
                                            'lastReviewedAt', mr.last_reviewed_at,
                                            'nextReviewAt', mr.next_review_at)
                                        FROM public.monitoring_records mr
                                        WHERE mr.tenant_id = p_tenant_id
                                          AND mr.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'MONITORING_RECORD', 'id', r ->> 'id',
                                           'missing', true))
                               END AS state
                        FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r) s),
        'evidence', (SELECT COALESCE(pg_catalog.jsonb_agg(
                         pg_catalog.jsonb_build_object(
                             'linkId', e.id, 'documentId', e.document_id,
                             'sha256', doc.sha256,
                             'processingStatus', doc.processing_status)
                         ORDER BY e.id), '[]'::jsonb)
                     FROM public.document_evidence_links e
                     JOIN public.documents doc
                       ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
                     WHERE e.tenant_id = p_tenant_id
                       AND e.target_type = 'OUTCOME_ASSESSMENT'
                       AND e.target_id = v_assessment.id
                       AND e.unlinked_at IS NULL),
        'sources', pg_catalog.jsonb_build_object(
            'baseline', CASE v_assessment.content -> 'baseline' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'baseline' ->> 'sourceType', 'NONE'))
                END,
            'current', CASE v_assessment.content -> 'current' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'current' ->> 'sourceType', 'NONE'))
                END))
    INTO v_fingerprint;
    v_submission_version := v_assessment.submission_version + 1;
    INSERT INTO public.outcome_assessment_versions (
        tenant_id, assessment_id, submission_version, scope_type, scope_refs,
        content, observed_classification, conclusion, evidence_refs,
        source_fingerprint, submitted_by_user_id)
    VALUES (p_tenant_id, p_assessment_id, v_submission_version,
            v_assessment.scope_type, v_assessment.scope_refs, v_assessment.content,
            v_assessment.observed_classification, v_assessment.conclusion,
            v_evidence_refs, v_fingerprint, p_actor_id);
    UPDATE public.outcome_assessments
    SET status = 'SUBMITTED',
        submission_version = v_submission_version,
        submitted_by_user_id = p_actor_id,
        submitted_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN v_submission_version;
END $$;
REVOKE ALL ON FUNCTION public.submit_outcome_assessment(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.submit_outcome_assessment(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.submit_outcome_assessment(uuid, uuid, int, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Revises an assessment back to DRAFT for a corrected version: after a
-- CHANGES_REQUESTED decision, or when a SUBMITTED assessment's sources have
-- materially changed since submission (stale). The submitted version row is
-- preserved exactly; resubmission freezes a new version.
CREATE FUNCTION public.revise_outcome_assessment(
    p_tenant_id uuid, p_assessment_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_assessment public.outcome_assessments%ROWTYPE;
    v_frozen_fingerprint jsonb;
    v_fingerprint jsonb;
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
    SELECT * INTO v_assessment
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'outcome assessment not found in tenant';
    END IF;
    IF v_assessment.assessor_user_id IS DISTINCT FROM p_actor_id THEN
        RAISE EXCEPTION 'only the assessor may revise this outcome assessment';
    END IF;
    IF v_assessment.version IS DISTINCT FROM p_expected_version THEN
        RAISE EXCEPTION 'stale version: the outcome assessment changed since it was read'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.status = 'SUBMITTED' THEN
        SELECT v.source_fingerprint INTO v_frozen_fingerprint
        FROM public.outcome_assessment_versions v
        WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id
          AND v.submission_version = v_assessment.submission_version;
    SELECT pg_catalog.jsonb_build_object(
        'package', (SELECT pg_catalog.jsonb_build_object(
                        'status', p.status,
                        'submissionVersion', p.submission_version)
                    FROM public.scenario_decision_packages p
                    WHERE p.tenant_id = p_tenant_id AND p.id = v_assessment.package_id),
        'plan', (SELECT pg_catalog.jsonb_build_object(
                     'status', pl.status, 'version', pl.version)
                 FROM public.scenario_execution_plans pl
                 WHERE pl.tenant_id = p_tenant_id AND pl.id = v_assessment.execution_plan_id),
        'scope', (SELECT COALESCE(pg_catalog.jsonb_agg(s.state ORDER BY s.sort_key), '[]'::jsonb)
                  FROM (SELECT (r ->> 'type') || ':' || (r ->> 'id') AS sort_key,
                               CASE r ->> 'type'
                                   WHEN 'INSTRUCTION' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'INSTRUCTION', 'id', i.id,
                                            'status', i.status, 'version', i.version,
                                            'attemptCount', i.attempt_count,
                                            'resultType', i.result_type,
                                            'resultId', i.result_id)
                                        FROM public.scenario_execution_instructions i
                                        WHERE i.tenant_id = p_tenant_id
                                          AND i.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'INSTRUCTION', 'id', r ->> 'id',
                                           'missing', true))
                                   WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'REMEDIATION_PLAN', 'id', rp.id,
                                            'status', rp.status, 'version', rp.version,
                                            'cycle', rp.cycle,
                                            'submissionVersion', rp.submission_version)
                                        FROM public.remediation_plans rp
                                        WHERE rp.tenant_id = p_tenant_id
                                          AND rp.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'REMEDIATION_PLAN', 'id', r ->> 'id',
                                           'missing', true))
                                   ELSE COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'MONITORING_RECORD', 'id', mr.id,
                                            'status', mr.status, 'version', mr.version,
                                            'lastReviewedAt', mr.last_reviewed_at,
                                            'nextReviewAt', mr.next_review_at)
                                        FROM public.monitoring_records mr
                                        WHERE mr.tenant_id = p_tenant_id
                                          AND mr.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'MONITORING_RECORD', 'id', r ->> 'id',
                                           'missing', true))
                               END AS state
                        FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r) s),
        'evidence', (SELECT COALESCE(pg_catalog.jsonb_agg(
                         pg_catalog.jsonb_build_object(
                             'linkId', e.id, 'documentId', e.document_id,
                             'sha256', doc.sha256,
                             'processingStatus', doc.processing_status)
                         ORDER BY e.id), '[]'::jsonb)
                     FROM public.document_evidence_links e
                     JOIN public.documents doc
                       ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
                     WHERE e.tenant_id = p_tenant_id
                       AND e.target_type = 'OUTCOME_ASSESSMENT'
                       AND e.target_id = v_assessment.id
                       AND e.unlinked_at IS NULL),
        'sources', pg_catalog.jsonb_build_object(
            'baseline', CASE v_assessment.content -> 'baseline' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'baseline' ->> 'sourceType', 'NONE'))
                END,
            'current', CASE v_assessment.content -> 'current' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'current' ->> 'sourceType', 'NONE'))
                END))
    INTO v_fingerprint;
        IF v_fingerprint IS NOT DISTINCT FROM v_frozen_fingerprint THEN
            RAISE EXCEPTION 'a submitted assessment whose sources are unchanged cannot be revised; withdraw it or wait for the reviewer decision'
                USING ERRCODE = '22023';
        END IF;
    ELSIF v_assessment.status <> 'CHANGES_REQUESTED' THEN
        RAISE EXCEPTION 'only a changes-requested or stale submitted assessment can be revised; this assessment is %',
            v_assessment.status USING ERRCODE = '22023';
    END IF;
    UPDATE public.outcome_assessments
    SET status = 'DRAFT',
        submitted_by_user_id = NULL,
        submitted_at = NULL,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.revise_outcome_assessment(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.revise_outcome_assessment(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.revise_outcome_assessment(uuid, uuid, int, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Withdraws a draft, submitted, or changes-requested assessment (assessor
-- only). Submitted versions and decisions are preserved.
CREATE FUNCTION public.withdraw_outcome_assessment(
    p_tenant_id uuid, p_assessment_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_assessment public.outcome_assessments%ROWTYPE;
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
    SELECT * INTO v_assessment
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'outcome assessment not found in tenant';
    END IF;
    IF v_assessment.assessor_user_id IS DISTINCT FROM p_actor_id THEN
        RAISE EXCEPTION 'only the assessor may withdraw this outcome assessment';
    END IF;
    IF v_assessment.version IS DISTINCT FROM p_expected_version THEN
        RAISE EXCEPTION 'stale version: the outcome assessment changed since it was read'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.status NOT IN ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED') THEN
        RAISE EXCEPTION 'a % outcome assessment cannot be withdrawn', v_assessment.status
            USING ERRCODE = '22023';
    END IF;
    UPDATE public.outcome_assessments
    SET status = 'WITHDRAWN',
        withdrawn_by_user_id = p_actor_id,
        withdrawn_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.withdraw_outcome_assessment(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.withdraw_outcome_assessment(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.withdraw_outcome_assessment(uuid, uuid, int, uuid) OWNER TO validexia_outcome_assessment_owner;


-- Records the independent review decision on the exact submitted version.
-- Manager only (owner/admin), never the submitter or assessor (self-decision
-- is blocked here and in the application), reason required for rejection and
-- changes. Review-time revalidation recomputes the source fingerprint under
-- the assessment row lock: a material source change refuses the decision as
-- stale (the submitted version stands; a corrected version is required) --
-- there is no silent outdated approval. The row lock serializes concurrent
-- decisions and the unique (assessment, submission_version) constraint is
-- the duplicate backstop. Deciding changes no operational record: approval
-- records a human effectiveness conclusion, nothing else.
CREATE FUNCTION public.decide_outcome_assessment(
    p_tenant_id uuid, p_assessment_id uuid, p_submission_version int,
    p_decision_type text, p_reason text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_assessment public.outcome_assessments%ROWTYPE;
    v_version public.outcome_assessment_versions%ROWTYPE;
    v_package public.scenario_decision_packages%ROWTYPE;
    v_plan public.scenario_execution_plans%ROWTYPE;
    v_decision_id uuid;
    v_fingerprint jsonb;
    v_changed_keys text;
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
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'only a manager (owner or admin) may decide an outcome assessment';
    END IF;
    IF p_decision_type IS NULL
       OR p_decision_type NOT IN ('APPROVED', 'REJECTED', 'CHANGES_REQUESTED') THEN
        RAISE EXCEPTION 'unknown outcome assessment decision type' USING ERRCODE = '22023';
    END IF;
    IF p_decision_type IN ('REJECTED', 'CHANGES_REQUESTED')
       AND pg_catalog.btrim(COALESCE(p_reason, '')) = '' THEN
        RAISE EXCEPTION 'a reason is required to reject or request changes'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_assessment
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'outcome assessment not found in tenant';
    END IF;
    IF v_assessment.status <> 'SUBMITTED' THEN
        RAISE EXCEPTION 'only a submitted outcome assessment can be decided; this assessment is %',
            v_assessment.status USING ERRCODE = '22023';
    END IF;
    IF v_assessment.submission_version IS DISTINCT FROM p_submission_version THEN
        RAISE EXCEPTION 'stale version: submission % is not the current submitted version %',
            p_submission_version, v_assessment.submission_version USING ERRCODE = '22023';
    END IF;
    IF p_actor_id = v_assessment.submitted_by_user_id
       OR p_actor_id = v_assessment.assessor_user_id THEN
        RAISE EXCEPTION 'self-decision is not allowed: the reviewer must not be the submitter';
    END IF;
    SELECT * INTO v_version
    FROM public.outcome_assessment_versions v
    WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id
      AND v.submission_version = p_submission_version;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'submitted outcome assessment version not found in tenant';
    END IF;
    IF v_version.submitted_by_user_id = p_actor_id THEN
        RAISE EXCEPTION 'self-decision is not allowed: the reviewer must not be the submitter';
    END IF;
    -- Eligibility: exact approved package version + execution plan bound to
    -- it, revalidated from source rows every time.
    SELECT * INTO v_package
    FROM public.scenario_decision_packages p
    WHERE p.id = v_assessment.package_id AND p.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scenario decision package not found in tenant';
    END IF;
    IF v_package.status <> 'APPROVED' THEN
        RAISE EXCEPTION 'outcome assessment requires an approved package; this package is %',
            v_package.status USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_plan
    FROM public.scenario_execution_plans pl
    WHERE pl.id = v_assessment.execution_plan_id AND pl.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution plan not found in tenant';
    END IF;
    IF v_plan.package_id IS DISTINCT FROM v_assessment.package_id THEN
        RAISE EXCEPTION 'execution plan does not belong to this package'
            USING ERRCODE = '22023';
    END IF;
    IF v_plan.approved_submission_version IS DISTINCT FROM v_package.submission_version THEN
        RAISE EXCEPTION 'execution plan is bound to approved version % but the package approved version is %; provenance for this version is unavailable',
            v_plan.approved_submission_version, v_package.submission_version
            USING ERRCODE = '22023';
    END IF;
    SELECT d.id INTO v_decision_id
    FROM public.scenario_decision_package_decisions d
    WHERE d.tenant_id = p_tenant_id AND d.package_id = v_assessment.package_id
      AND d.id = v_plan.approval_decision_id
      AND d.decision_type = 'APPROVE_PREPARATION'
      AND d.submission_version = v_package.submission_version
      AND d.decided_by_user_id <> v_package.submitted_by_user_id
      AND d.decided_by_user_id <> v_package.owner_user_id;
    IF v_decision_id IS NULL THEN
        RAISE EXCEPTION 'no independent manager approval exists for the approved package version; provenance is unavailable'
            USING ERRCODE = '22023';
    END IF;
    IF v_assessment.approved_submission_version IS DISTINCT FROM v_package.submission_version
       OR v_assessment.approval_decision_id IS DISTINCT FROM v_decision_id THEN
        RAISE EXCEPTION 'stale assessment: the approved package version changed since submission; a corrected version is required'
            USING ERRCODE = '22023';
    END IF;
    SELECT pg_catalog.jsonb_build_object(
        'package', (SELECT pg_catalog.jsonb_build_object(
                        'status', p.status,
                        'submissionVersion', p.submission_version)
                    FROM public.scenario_decision_packages p
                    WHERE p.tenant_id = p_tenant_id AND p.id = v_assessment.package_id),
        'plan', (SELECT pg_catalog.jsonb_build_object(
                     'status', pl.status, 'version', pl.version)
                 FROM public.scenario_execution_plans pl
                 WHERE pl.tenant_id = p_tenant_id AND pl.id = v_assessment.execution_plan_id),
        'scope', (SELECT COALESCE(pg_catalog.jsonb_agg(s.state ORDER BY s.sort_key), '[]'::jsonb)
                  FROM (SELECT (r ->> 'type') || ':' || (r ->> 'id') AS sort_key,
                               CASE r ->> 'type'
                                   WHEN 'INSTRUCTION' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'INSTRUCTION', 'id', i.id,
                                            'status', i.status, 'version', i.version,
                                            'attemptCount', i.attempt_count,
                                            'resultType', i.result_type,
                                            'resultId', i.result_id)
                                        FROM public.scenario_execution_instructions i
                                        WHERE i.tenant_id = p_tenant_id
                                          AND i.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'INSTRUCTION', 'id', r ->> 'id',
                                           'missing', true))
                                   WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'REMEDIATION_PLAN', 'id', rp.id,
                                            'status', rp.status, 'version', rp.version,
                                            'cycle', rp.cycle,
                                            'submissionVersion', rp.submission_version)
                                        FROM public.remediation_plans rp
                                        WHERE rp.tenant_id = p_tenant_id
                                          AND rp.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'REMEDIATION_PLAN', 'id', r ->> 'id',
                                           'missing', true))
                                   ELSE COALESCE(
                                       (SELECT pg_catalog.jsonb_build_object(
                                            'type', 'MONITORING_RECORD', 'id', mr.id,
                                            'status', mr.status, 'version', mr.version,
                                            'lastReviewedAt', mr.last_reviewed_at,
                                            'nextReviewAt', mr.next_review_at)
                                        FROM public.monitoring_records mr
                                        WHERE mr.tenant_id = p_tenant_id
                                          AND mr.id = (r ->> 'id')::uuid),
                                       pg_catalog.jsonb_build_object(
                                           'type', 'MONITORING_RECORD', 'id', r ->> 'id',
                                           'missing', true))
                               END AS state
                        FROM pg_catalog.jsonb_array_elements(v_assessment.scope_refs) r) s),
        'evidence', (SELECT COALESCE(pg_catalog.jsonb_agg(
                         pg_catalog.jsonb_build_object(
                             'linkId', e.id, 'documentId', e.document_id,
                             'sha256', doc.sha256,
                             'processingStatus', doc.processing_status)
                         ORDER BY e.id), '[]'::jsonb)
                     FROM public.document_evidence_links e
                     JOIN public.documents doc
                       ON doc.tenant_id = e.tenant_id AND doc.id = e.document_id
                     WHERE e.tenant_id = p_tenant_id
                       AND e.target_type = 'OUTCOME_ASSESSMENT'
                       AND e.target_id = v_assessment.id
                       AND e.unlinked_at IS NULL),
        'sources', pg_catalog.jsonb_build_object(
            'baseline', CASE v_assessment.content -> 'baseline' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'baseline' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'baseline' ->> 'sourceType', 'NONE'))
                END,
            'current', CASE v_assessment.content -> 'current' ->> 'sourceType'
                WHEN 'DOCUMENT' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'DOCUMENT', 'id', doc.id, 'sha256', doc.sha256,
                         'processingStatus', doc.processing_status)
                     FROM public.documents doc
                     WHERE doc.tenant_id = p_tenant_id
                       AND doc.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'DOCUMENT', 'missing', true))
                WHEN 'REMEDIATION_PLAN' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'REMEDIATION_PLAN', 'id', rp.id,
                         'status', rp.status, 'version', rp.version)
                     FROM public.remediation_plans rp
                     WHERE rp.tenant_id = p_tenant_id
                       AND rp.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'REMEDIATION_PLAN', 'missing', true))
                WHEN 'MONITORING_RECORD' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'MONITORING_RECORD', 'id', mr.id,
                         'status', mr.status, 'version', mr.version)
                     FROM public.monitoring_records mr
                     WHERE mr.tenant_id = p_tenant_id
                       AND mr.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'MONITORING_RECORD', 'missing', true))
                WHEN 'INSTRUCTION' THEN COALESCE(
                    (SELECT pg_catalog.jsonb_build_object(
                         'type', 'INSTRUCTION', 'id', i.id,
                         'status', i.status, 'version', i.version)
                     FROM public.scenario_execution_instructions i
                     WHERE i.tenant_id = p_tenant_id
                       AND i.id = (v_assessment.content -> 'current' ->> 'sourceId')::uuid),
                    pg_catalog.jsonb_build_object('type', 'INSTRUCTION', 'missing', true))
                ELSE pg_catalog.jsonb_build_object(
                    'type', COALESCE(v_assessment.content -> 'current' ->> 'sourceType', 'NONE'))
                END))
    INTO v_fingerprint;
    IF v_fingerprint IS DISTINCT FROM v_version.source_fingerprint THEN
        SELECT pg_catalog.string_agg(k, ', ' ORDER BY k) INTO v_changed_keys
        FROM pg_catalog.jsonb_object_keys(v_version.source_fingerprint) k
        WHERE (v_version.source_fingerprint -> k) IS DISTINCT FROM (v_fingerprint -> k);
        RAISE EXCEPTION 'stale assessment: source records changed since submission (%); a corrected version is required before a decision',
            COALESCE(v_changed_keys, 'sources') USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.outcome_assessment_decisions (
        tenant_id, assessment_id, submission_version, decision_type, reason,
        decided_by_user_id)
    VALUES (p_tenant_id, p_assessment_id, p_submission_version, p_decision_type,
            NULLIF(pg_catalog.btrim(COALESCE(p_reason, '')), ''), p_actor_id)
    RETURNING id INTO v_id;
    UPDATE public.outcome_assessments
    SET status = p_decision_type,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.decide_outcome_assessment(uuid, uuid, int, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.decide_outcome_assessment(uuid, uuid, int, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.decide_outcome_assessment(uuid, uuid, int, text, text, uuid) OWNER TO validexia_outcome_assessment_owner;

-- ---------------------------------------------------------------------------
-- Evidence target extension (M3.12): OUTCOME_ASSESSMENT joins the target
-- types. The three V28 functions are replaced with identical bodies plus the
-- new branch. Like decision packages, evidence changes on an assessment do
-- not withdraw a submission: linking and unlinking are refused unless the
-- assessment is DRAFT, so the evidence set a reviewer judges is exactly the
-- set that was submitted. At most 50 active evidence links per assessment.
-- No document is copied or duplicated; the same document may support an
-- assessment and other records through separate links.
-- ---------------------------------------------------------------------------

ALTER TABLE public.document_evidence_links
    DROP CONSTRAINT IF EXISTS document_evidence_links_target_type_check;
ALTER TABLE public.document_evidence_links
    ADD CONSTRAINT document_evidence_links_target_type_check
    CHECK (target_type IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                           'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD',
                           'SCENARIO_DECISION_PACKAGE', 'OUTCOME_ASSESSMENT'));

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
    v_assessment_status text;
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
                                'SCENARIO_DECISION_PACKAGE', 'OUTCOME_ASSESSMENT') THEN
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
    ELSIF p_target_type = 'OUTCOME_ASSESSMENT' THEN
        SELECT a.status INTO v_assessment_status
        FROM public.outcome_assessments a
        WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id
        FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'outcome assessment not found in tenant';
        END IF;
        IF v_assessment_status <> 'DRAFT' THEN
            RAISE EXCEPTION 'evidence can only be linked while the outcome assessment is a draft'
                USING ERRCODE = '22023';
        END IF;
        IF (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = p_tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT'
              AND e.target_id = p_target_id AND e.unlinked_at IS NULL) >= 50 THEN
            RAISE EXCEPTION 'an outcome assessment can carry at most 50 active evidence links'
                USING ERRCODE = '22023';
        END IF;
        -- An assessment spans a decision, not one vendor: no vendor
        -- consistency check applies (tenant and Ready checks above still do).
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
    v_assessment_status text;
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
    IF v_target_type = 'OUTCOME_ASSESSMENT' THEN
        SELECT a.status INTO v_assessment_status
        FROM public.outcome_assessments a
        WHERE a.id = v_target_id AND a.tenant_id = p_tenant_id
        FOR UPDATE;
        IF v_assessment_status IS DISTINCT FROM 'DRAFT' THEN
            RAISE EXCEPTION 'evidence can only be unlinked while the outcome assessment is a draft'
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
                                 'SCENARIO_DECISION_PACKAGE', 'OUTCOME_ASSESSMENT') THEN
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
