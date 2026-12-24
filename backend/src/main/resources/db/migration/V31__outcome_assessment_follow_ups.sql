-- V31: Outcome review follow-up and reassessment (M3.23).
--
-- SCOPE AND BOUNDARY. M3.21 records one human observation and independently
-- reviewed effectiveness conclusion; it deliberately cannot revisit that
-- conclusion when new evidence or changed conditions arrive. This migration
-- adds explicit follow-up reassessment: a NEW assessment linked to an earlier
-- one by parent_assessment_id + the exact parent submission version, a
-- controlled follow-up trigger, a bounded reason, and identified source
-- records. The parent assessment, its frozen versions, its decisions, its
-- evidence links, and its approval are never rewritten, deleted, replaced,
-- or invalidated by a follow-up; a pending follow-up never displaces the
-- latest approved conclusion, and the existence of a follow-up never claims
-- the outcome changed. Initiation is explicit only: nothing here creates a
-- reassessment automatically, infers effectiveness, computes a score, or
-- establishes causality (causal_attribution stays NOT_ESTABLISHED).
--
-- CAPABILITY MATRIX (what existed vs what this adds).
--   M3.21 assessments/versions/decisions: lifecycle, structured content,
--     conclusion-evidence minimums, immutable submissions, independent
--     manager review with self-decision blocked, stale-source fingerprint --
--     all reused unchanged for follow-ups; a follow-up is an ordinary
--     assessment row with lineage columns, not a second engine.
--   M3.21 supersedes_assessment_id: correction of a terminal assessment --
--     kept as-is; follow-up lineage is the distinct, richer relationship
--     (trigger + reason + sources + exact parent version + comparison).
--   M3.12 evidence links (OUTCOME_ASSESSMENT target): reused; parent
--     evidence is NEVER auto-copied to a follow-up -- the assessor
--     deliberately re-selects documents, and retained vs added evidence is
--     derived from the two link sets, never duplicated rows.
--   M3.20 derived outcomes review: read-only projection unchanged; it now
--     also displays lineage and latest-submitted vs latest-approved labels.
--   Audit (existing AuditService): follow-up creation is audited in the
--     same transaction; no second chain.
--   Gap closed here: no record could link a reassessment to the exact
--     earlier submitted version it revisits, with why. Minimal migration:
--     five lineage columns on outcome_assessments, three functions
--     (eligibility, create follow-up, lineage read), extended list/get
--     reads, and one lineage guard trigger. No new tables.
--
-- ELIGIBILITY (checked at creation, revalidated at submit and decision):
-- the parent is in the same tenant, has an immutable submitted version with
-- an independent decision (APPROVED, REJECTED, or CHANGES_REQUESTED -- the
-- latter two only with the explicit trigger/reason stating what the earlier
-- decision means for this follow-up), and the follow-up inherits the exact
-- package, approved submission version, approval decision, execution plan,
-- and scope of the parent. A DRAFT parent has nothing reviewed to revisit,
-- a SUBMITTED parent is still awaiting its independent decision, and a
-- WITHDRAWN parent never carries an approved conclusion -- all three are
-- refused with a specific reason. Self-lineage and circular lineage are
-- refused in the application, in the create function, and again in the
-- lineage guard trigger; cross-tenant parents are refused by the composite
-- tenant foreign key and are indistinguishable from missing ones.
--
-- TRIGGERS (controlled vocabulary; the trigger alone never means the outcome
-- changed): NEW_EVIDENCE, CHANGED_OPERATIONAL_CONDITION,
-- NEW_MONITORING_OBSERVATION, REMEDIATION_STATUS_CHANGE,
-- PREVIOUSLY_UNAVAILABLE_SOURCE, CONTRADICTORY_EVIDENCE,
-- CORRECTION_TO_PRIOR_ASSESSMENT, OTHER_DOCUMENTED_REASON. Every follow-up
-- carries a bounded reason; source records are identified by typed id and
-- validated in-tenant, and are mandatory for the evidence/observation
-- triggers. The structured comparison (what was previously assessed vs the
-- new information, what changed / is unchanged / remains unknown, and why
-- that justifies revisiting the conclusion) lives in the assessment content
-- and is required before submission; it is human-written, never generated,
-- and a newer assessment is never presented as automatically better.
--
-- REVALIDATION: JUSTIFYING VS INVALIDATING CHANGE. Change between the parent
-- assessment and the follow-up (new evidence, changed operational state) is
-- the justification, recorded through the trigger, sources, and comparison;
-- it never makes the follow-up stale. Change that invalidates the follow-up
-- itself -- the parent withdrawn after creation, the pinned parent version
-- or its decision missing, a trigger source record no longer in the tenant,
-- or (M3.21, unchanged) material source change after the follow-up's own
-- submission -- refuses submission/decision with a specific reason; the
-- frozen versions are preserved and a corrected draft or a new follow-up is
-- the remedy. No silent approval on outdated sources.
--
-- TENANCY (M3.11 guarantees). Same owner role, FORCE RLS, SECURITY DEFINER
-- functions with pinned search_path and inlined fail-closed tenant/actor
-- guards, composite tenant foreign keys, and no direct table grants to
-- validexia_app (audit SELECT/INSERT only, unchanged).
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the new functions and
-- trigger, restoring the V30 list/get reads and guard, then dropping the
-- lineage columns. Lossless only while no follow-up data exists.

-- Lineage columns -------------------------------------------------------------

ALTER TABLE public.outcome_assessments
    ADD COLUMN parent_assessment_id uuid,
    ADD COLUMN parent_submission_version int,
    ADD COLUMN follow_up_trigger text,
    ADD COLUMN follow_up_reason text,
    ADD COLUMN follow_up_source_refs jsonb NOT NULL DEFAULT '[]'::jsonb;

ALTER TABLE public.outcome_assessments
    ADD CONSTRAINT fk_outcome_assessments_parent
        FOREIGN KEY (tenant_id, parent_assessment_id)
        REFERENCES public.outcome_assessments (tenant_id, id) ON DELETE RESTRICT,
    ADD CONSTRAINT chk_outcome_assessments_follow_up_all_or_none
        CHECK ((parent_assessment_id IS NULL) = (parent_submission_version IS NULL)
               AND (parent_assessment_id IS NULL) = (follow_up_trigger IS NULL)
               AND (parent_assessment_id IS NULL) = (follow_up_reason IS NULL)),
    ADD CONSTRAINT chk_outcome_assessments_parent_not_self
        CHECK (parent_assessment_id IS NULL OR parent_assessment_id <> id),
    ADD CONSTRAINT chk_outcome_assessments_parent_version
        CHECK (parent_submission_version IS NULL OR parent_submission_version >= 1),
    ADD CONSTRAINT chk_outcome_assessments_follow_up_trigger
        CHECK (follow_up_trigger IS NULL OR follow_up_trigger IN
               ('NEW_EVIDENCE', 'CHANGED_OPERATIONAL_CONDITION',
                'NEW_MONITORING_OBSERVATION', 'REMEDIATION_STATUS_CHANGE',
                'PREVIOUSLY_UNAVAILABLE_SOURCE', 'CONTRADICTORY_EVIDENCE',
                'CORRECTION_TO_PRIOR_ASSESSMENT', 'OTHER_DOCUMENTED_REASON')),
    ADD CONSTRAINT chk_outcome_assessments_follow_up_reason
        CHECK (follow_up_reason IS NULL
               OR (pg_catalog.btrim(follow_up_reason) <> ''
                   AND pg_catalog.length(follow_up_reason) <= 2000)),
    ADD CONSTRAINT chk_outcome_assessments_follow_up_source_refs
        CHECK (pg_catalog.jsonb_typeof(follow_up_source_refs) = 'array'
               AND pg_catalog.jsonb_array_length(follow_up_source_refs) <= 20
               AND pg_catalog.pg_column_size(follow_up_source_refs) <= 16384),
    ADD CONSTRAINT chk_outcome_assessments_follow_up_sources_present
        CHECK (parent_assessment_id IS NOT NULL
               OR pg_catalog.jsonb_array_length(follow_up_source_refs) = 0);

CREATE INDEX outcome_assessments_tenant_parent_idx
    ON public.outcome_assessments (tenant_id, parent_assessment_id, created_at)
    WHERE parent_assessment_id IS NOT NULL;

-- Trigger source records may name risk events; the owner role reads them for
-- in-tenant existence validation only and never writes them.
GRANT SELECT ON public.risk_events TO validexia_outcome_assessment_owner;

-- Guard: lineage provenance is immutable once recorded ------------------------

CREATE OR REPLACE FUNCTION public.outcome_assessments_guard()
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
       OR NEW.parent_assessment_id IS DISTINCT FROM OLD.parent_assessment_id
       OR NEW.parent_submission_version IS DISTINCT FROM OLD.parent_submission_version
       OR NEW.follow_up_trigger IS DISTINCT FROM OLD.follow_up_trigger
       OR NEW.follow_up_reason IS DISTINCT FROM OLD.follow_up_reason
       OR NEW.follow_up_source_refs IS DISTINCT FROM OLD.follow_up_source_refs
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

-- Lineage guard trigger ---------------------------------------------------------
-- INSERT: the parent must exist in the tenant, share the exact package /
-- approved version / approval decision / plan / scope context, and the
-- ancestor chain must be acyclic and bounded (no self or circular lineage,
-- even for a caller bypassing the create function).
-- UPDATE into SUBMITTED or into a decided state: revalidate the pinned
-- parent version, its decision, and the trigger source records, and (at
-- submission) require the structured comparison. Withdrawal and revise are
-- never blocked by lineage: correcting or abandoning a follow-up draft must
-- always remain possible. Justifying change (the trigger itself) is never
-- treated as stale; only invalidating change refuses, with the decision
-- path raising the stale-assessment error so the attempt is audited.

CREATE FUNCTION public.outcome_assessment_lineage_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_parent public.outcome_assessments%ROWTYPE;
    v_cursor uuid;
    v_next uuid;
    v_depth int := 0;
    v_prefix text := '';
    r jsonb;
BEGIN
    IF NEW.parent_assessment_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM NEW.tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF NEW.parent_assessment_id = NEW.id THEN
        RAISE EXCEPTION 'an outcome assessment cannot be its own follow-up parent'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_parent
    FROM public.outcome_assessments a
    WHERE a.id = NEW.parent_assessment_id AND a.tenant_id = NEW.tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'parent outcome assessment not found in tenant';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF v_parent.package_id IS DISTINCT FROM NEW.package_id
           OR v_parent.approved_submission_version IS DISTINCT FROM NEW.approved_submission_version
           OR v_parent.approval_decision_id IS DISTINCT FROM NEW.approval_decision_id
           OR v_parent.execution_plan_id IS DISTINCT FROM NEW.execution_plan_id
           OR v_parent.scope_type IS DISTINCT FROM NEW.scope_type
           OR v_parent.scope_refs IS DISTINCT FROM NEW.scope_refs THEN
            RAISE EXCEPTION 'a follow-up must preserve the parent package, approved version, execution plan, and scope'
                USING ERRCODE = '22023';
        END IF;
        v_cursor := NEW.parent_assessment_id;
        WHILE v_cursor IS NOT NULL LOOP
            v_depth := v_depth + 1;
            IF v_depth > 100 THEN
                RAISE EXCEPTION 'follow-up lineage is circular or unreasonably deep'
                    USING ERRCODE = '22023';
            END IF;
            IF v_cursor = NEW.id THEN
                RAISE EXCEPTION 'follow-up lineage must not be circular'
                    USING ERRCODE = '22023';
            END IF;
            SELECT a.parent_assessment_id INTO v_next
            FROM public.outcome_assessments a
            WHERE a.id = v_cursor AND a.tenant_id = NEW.tenant_id;
            v_cursor := v_next;
        END LOOP;
        RETURN NEW;
    END IF;
    -- UPDATE: the inherited context (including scope) can never drift from
    -- the parent, even while the follow-up is still a draft.
    IF NEW.scope_type IS DISTINCT FROM v_parent.scope_type
       OR NEW.scope_refs IS DISTINCT FROM v_parent.scope_refs THEN
        RAISE EXCEPTION 'a follow-up must preserve the parent package, approved version, execution plan, and scope'
            USING ERRCODE = '22023';
    END IF;
    -- Only submission and decision transitions revalidate lineage further.
    IF NOT ((OLD.status = 'DRAFT' AND NEW.status = 'SUBMITTED')
            OR (OLD.status = 'SUBMITTED'
                AND NEW.status IN ('APPROVED', 'REJECTED', 'CHANGES_REQUESTED'))) THEN
        RETURN NEW;
    END IF;
    IF OLD.status = 'SUBMITTED' THEN
        v_prefix := 'stale assessment: ';
    END IF;
    IF v_parent.status IN ('DRAFT', 'WITHDRAWN') THEN
        RAISE EXCEPTION '%the follow-up parent assessment is % and cannot support a reassessment; withdraw this follow-up or start a new assessment',
            v_prefix, pg_catalog.lower(v_parent.status) USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.outcome_assessment_versions v
                   WHERE v.tenant_id = NEW.tenant_id
                     AND v.assessment_id = NEW.parent_assessment_id
                     AND v.submission_version = NEW.parent_submission_version) THEN
        RAISE EXCEPTION '%the pinned parent submission version % no longer exists',
            v_prefix, NEW.parent_submission_version USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.outcome_assessment_decisions d
                   WHERE d.tenant_id = NEW.tenant_id
                     AND d.assessment_id = NEW.parent_assessment_id
                     AND d.submission_version = NEW.parent_submission_version) THEN
        RAISE EXCEPTION '%the pinned parent submission version % has no independent decision',
            v_prefix, NEW.parent_submission_version USING ERRCODE = '22023';
    END IF;
    FOR r IN SELECT value FROM pg_catalog.jsonb_array_elements(NEW.follow_up_source_refs) LOOP
        IF (r ->> 'type' = 'DOCUMENT' AND NOT EXISTS (
                SELECT 1 FROM public.documents doc
                WHERE doc.tenant_id = NEW.tenant_id AND doc.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'REMEDIATION_PLAN' AND NOT EXISTS (
                SELECT 1 FROM public.remediation_plans rp
                WHERE rp.tenant_id = NEW.tenant_id AND rp.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'MONITORING_RECORD' AND NOT EXISTS (
                SELECT 1 FROM public.monitoring_records mr
                WHERE mr.tenant_id = NEW.tenant_id AND mr.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'INSTRUCTION' AND NOT EXISTS (
                SELECT 1 FROM public.scenario_execution_instructions i
                WHERE i.tenant_id = NEW.tenant_id
                  AND i.plan_id = NEW.execution_plan_id
                  AND i.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'RISK_EVENT' AND NOT EXISTS (
                SELECT 1 FROM public.risk_events e
                WHERE e.tenant_id = NEW.tenant_id AND e.id = (r ->> 'id')::uuid)) THEN
            RAISE EXCEPTION '%a follow-up trigger source record is no longer available in the tenant',
                v_prefix USING ERRCODE = '22023';
        END IF;
    END LOOP;
    IF OLD.status = 'DRAFT' THEN
        IF pg_catalog.btrim(COALESCE(NEW.content -> 'comparison' ->> 'newInformation', '')) = ''
           OR pg_catalog.btrim(COALESCE(NEW.content -> 'comparison' ->> 'justification', '')) = ''
           OR (pg_catalog.btrim(COALESCE(NEW.content -> 'comparison' ->> 'changed', '')) = ''
               AND pg_catalog.btrim(COALESCE(NEW.content -> 'comparison' ->> 'unchanged', '')) = ''
               AND pg_catalog.btrim(COALESCE(NEW.content -> 'comparison' ->> 'unknown', '')) = '') THEN
            RAISE EXCEPTION 'a follow-up submission requires the structured comparison: new information, what changed / is unchanged / remains unknown, and why that justifies reassessment'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.outcome_assessment_lineage_guard() FROM PUBLIC;
ALTER FUNCTION public.outcome_assessment_lineage_guard()
    OWNER TO validexia_outcome_assessment_owner;
CREATE TRIGGER outcome_assessment_lineage_guard
    BEFORE INSERT OR UPDATE ON public.outcome_assessments
    FOR EACH ROW EXECUTE FUNCTION public.outcome_assessment_lineage_guard();

-- Extended reads: lineage fields, parent status, follow-up count, and the
-- active evidence document ids (so retained vs added evidence is derived,
-- never duplicated). Return shape changes require drop + recreate.

DROP FUNCTION public.list_outcome_assessments(uuid, uuid, uuid, text, int, int);
CREATE FUNCTION public.list_outcome_assessments(
    p_tenant_id uuid, p_package_id uuid, p_execution_plan_id uuid,
    p_status text, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, execution_plan_id uuid, scope_type text,
    scope_refs jsonb, status text, assessor_user_id uuid,
    supersedes_assessment_id uuid,
    parent_assessment_id uuid, parent_submission_version int,
    parent_status text, follow_up_trigger text, follow_up_reason text,
    follow_up_source_refs jsonb, follow_up_count bigint,
    content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, evidence_document_ids jsonb,
    latest_decision_type text,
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
           a.assessor_user_id, a.supersedes_assessment_id,
           a.parent_assessment_id, a.parent_submission_version,
           parent.status, a.follow_up_trigger, a.follow_up_reason,
           a.follow_up_source_refs,
           (SELECT pg_catalog.count(*) FROM public.outcome_assessments child
            WHERE child.tenant_id = a.tenant_id
              AND child.parent_assessment_id = a.id),
           a.content,
           a.observed_classification, a.conclusion, a.causal_attribution,
           a.submission_version, a.submitted_by_user_id, a.submitted_at,
           a.withdrawn_by_user_id, a.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           (SELECT COALESCE(pg_catalog.jsonb_agg(e.document_id ORDER BY e.created_at, e.id),
                            '[]'::jsonb)
            FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           d.decision_type, d.decided_by_user_id, d.decided_at, d.reason,
           a.version, a.created_at, a.updated_at,
           pg_catalog.count(*) OVER ()
    FROM public.outcome_assessments a
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = a.tenant_id AND pkg.id = a.package_id
    LEFT JOIN public.outcome_assessments parent
      ON parent.tenant_id = a.tenant_id AND parent.id = a.parent_assessment_id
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

DROP FUNCTION public.get_outcome_assessment(uuid, uuid);
CREATE FUNCTION public.get_outcome_assessment(p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, execution_plan_id uuid, scope_type text,
    scope_refs jsonb, status text, assessor_user_id uuid,
    supersedes_assessment_id uuid,
    parent_assessment_id uuid, parent_submission_version int,
    parent_status text, follow_up_trigger text, follow_up_reason text,
    follow_up_source_refs jsonb, follow_up_count bigint,
    content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, evidence_document_ids jsonb,
    latest_decision_type text,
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
           a.assessor_user_id, a.supersedes_assessment_id,
           a.parent_assessment_id, a.parent_submission_version,
           parent.status, a.follow_up_trigger, a.follow_up_reason,
           a.follow_up_source_refs,
           (SELECT pg_catalog.count(*) FROM public.outcome_assessments child
            WHERE child.tenant_id = a.tenant_id
              AND child.parent_assessment_id = a.id),
           a.content,
           a.observed_classification, a.conclusion, a.causal_attribution,
           a.submission_version, a.submitted_by_user_id, a.submitted_at,
           a.withdrawn_by_user_id, a.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           (SELECT COALESCE(pg_catalog.jsonb_agg(e.document_id ORDER BY e.created_at, e.id),
                            '[]'::jsonb)
            FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           d.decision_type, d.decided_by_user_id, d.decided_at, d.reason,
           a.version, a.created_at, a.updated_at
    FROM public.outcome_assessments a
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = a.tenant_id AND pkg.id = a.package_id
    LEFT JOIN public.outcome_assessments parent
      ON parent.tenant_id = a.tenant_id AND parent.id = a.parent_assessment_id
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

-- Follow-up eligibility: the same rules create enforces, returned as
-- explanations so the UI can show why a follow-up can or cannot start.
-- Read-only; checking eligibility creates and claims nothing.

CREATE FUNCTION public.get_outcome_assessment_follow_up_eligibility(
    p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    eligible boolean, reasons text[], parent_status text,
    parent_submission_version int, latest_decision_type text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_parent public.outcome_assessments%ROWTYPE;
    v_decision_type text;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    SELECT * INTO v_parent
    FROM public.outcome_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RETURN QUERY SELECT false,
            ARRAY['assessment not found in tenant']::text[],
            NULL::text, NULL::int, NULL::text;
        RETURN;
    END IF;
    SELECT d.decision_type INTO v_decision_type
    FROM public.outcome_assessment_decisions d
    WHERE d.tenant_id = p_tenant_id AND d.assessment_id = p_assessment_id
      AND d.submission_version = v_parent.submission_version;
    IF v_parent.status = 'DRAFT' THEN
        RETURN QUERY SELECT false,
            ARRAY['a draft has no submitted version to follow up; submit it and obtain an independent decision first']::text[],
            v_parent.status, NULL::int, v_decision_type;
    ELSIF v_parent.status = 'SUBMITTED' THEN
        RETURN QUERY SELECT false,
            ARRAY['this assessment is awaiting independent review; a follow-up revisits the reviewed submitted version, so wait for the decision']::text[],
            v_parent.status, v_parent.submission_version, v_decision_type;
    ELSIF v_parent.status = 'WITHDRAWN' THEN
        RETURN QUERY SELECT false,
            ARRAY['a withdrawn assessment cannot be followed up and never carries an approved conclusion; start a new assessment instead']::text[],
            v_parent.status, NULL::int, v_decision_type;
    ELSIF v_decision_type IS NULL
       OR NOT EXISTS (SELECT 1 FROM public.outcome_assessment_versions v
                      WHERE v.tenant_id = p_tenant_id
                        AND v.assessment_id = p_assessment_id
                        AND v.submission_version = v_parent.submission_version) THEN
        RETURN QUERY SELECT false,
            ARRAY['the submitted version or its independent decision is unavailable; provenance for a follow-up cannot be established']::text[],
            v_parent.status, v_parent.submission_version, v_decision_type;
    ELSIF v_parent.status = 'REJECTED' THEN
        RETURN QUERY SELECT true,
            ARRAY['the parent conclusion was rejected: the follow-up trigger and reason must state explicitly what that rejection means for this reassessment']::text[],
            v_parent.status, v_parent.submission_version, v_decision_type;
    ELSIF v_parent.status = 'CHANGES_REQUESTED' THEN
        RETURN QUERY SELECT true,
            ARRAY['changes were requested on the parent: revising the parent into a corrected version is the usual path; a follow-up must state explicitly why a separate reassessment is being started instead']::text[],
            v_parent.status, v_parent.submission_version, v_decision_type;
    ELSE
        RETURN QUERY SELECT true, ARRAY[]::text[],
            v_parent.status, v_parent.submission_version, v_decision_type;
    END IF;
END $$;
REVOKE ALL ON FUNCTION public.get_outcome_assessment_follow_up_eligibility(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_outcome_assessment_follow_up_eligibility(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_outcome_assessment_follow_up_eligibility(uuid, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Creates a DRAFT follow-up assessment linked to the parent's exact latest
-- decided submission version. Package, approved version, approval decision,
-- plan, and scope are inherited from the parent; evidence is deliberately
-- NOT copied. Creating the draft reassesses nothing and changes no parent
-- record.

CREATE FUNCTION public.create_outcome_assessment_follow_up(
    p_tenant_id uuid, p_parent_assessment_id uuid, p_follow_up_trigger text,
    p_follow_up_reason text, p_follow_up_source_refs jsonb, p_content jsonb,
    p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_parent public.outcome_assessments%ROWTYPE;
    v_id uuid;
    r jsonb;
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
    SELECT * INTO v_parent
    FROM public.outcome_assessments a
    WHERE a.id = p_parent_assessment_id AND a.tenant_id = p_tenant_id
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'parent outcome assessment not found in tenant';
    END IF;
    IF v_parent.status = 'DRAFT' THEN
        RAISE EXCEPTION 'a draft has no submitted version to follow up; submit it and obtain an independent decision first'
            USING ERRCODE = '22023';
    END IF;
    IF v_parent.status = 'SUBMITTED' THEN
        RAISE EXCEPTION 'this assessment is awaiting independent review; a follow-up revisits the reviewed submitted version, so wait for the decision'
            USING ERRCODE = '22023';
    END IF;
    IF v_parent.status = 'WITHDRAWN' THEN
        RAISE EXCEPTION 'a withdrawn assessment cannot be followed up and never carries an approved conclusion; start a new assessment instead'
            USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.outcome_assessment_versions v
                   WHERE v.tenant_id = p_tenant_id
                     AND v.assessment_id = p_parent_assessment_id
                     AND v.submission_version = v_parent.submission_version)
       OR NOT EXISTS (SELECT 1 FROM public.outcome_assessment_decisions d
                      WHERE d.tenant_id = p_tenant_id
                        AND d.assessment_id = p_parent_assessment_id
                        AND d.submission_version = v_parent.submission_version) THEN
        RAISE EXCEPTION 'the submitted version or its independent decision is unavailable; provenance for a follow-up cannot be established'
            USING ERRCODE = '22023';
    END IF;
    IF p_follow_up_trigger IS NULL OR p_follow_up_trigger NOT IN
        ('NEW_EVIDENCE', 'CHANGED_OPERATIONAL_CONDITION',
         'NEW_MONITORING_OBSERVATION', 'REMEDIATION_STATUS_CHANGE',
         'PREVIOUSLY_UNAVAILABLE_SOURCE', 'CONTRADICTORY_EVIDENCE',
         'CORRECTION_TO_PRIOR_ASSESSMENT', 'OTHER_DOCUMENTED_REASON') THEN
        RAISE EXCEPTION 'unknown follow-up trigger' USING ERRCODE = '22023';
    END IF;
    IF p_follow_up_reason IS NULL OR pg_catalog.btrim(p_follow_up_reason) = ''
       OR pg_catalog.length(p_follow_up_reason) > 2000 THEN
        RAISE EXCEPTION 'a follow-up reason of at most 2000 characters is required'
            USING ERRCODE = '22023';
    END IF;
    IF p_follow_up_source_refs IS NULL
       OR pg_catalog.jsonb_typeof(p_follow_up_source_refs) <> 'array'
       OR pg_catalog.jsonb_array_length(p_follow_up_source_refs) > 20 THEN
        RAISE EXCEPTION 'follow-up source references must name at most 20 explicit records'
            USING ERRCODE = '22023';
    END IF;
    IF p_follow_up_trigger IN ('NEW_EVIDENCE', 'NEW_MONITORING_OBSERVATION',
                               'PREVIOUSLY_UNAVAILABLE_SOURCE', 'CONTRADICTORY_EVIDENCE')
       AND pg_catalog.jsonb_array_length(p_follow_up_source_refs) = 0 THEN
        RAISE EXCEPTION 'this follow-up trigger must identify at least one source record'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(p_follow_up_source_refs) s
               WHERE pg_catalog.jsonb_typeof(s) <> 'object'
                  OR s ->> 'type' IS NULL
                  OR s ->> 'type' NOT IN ('DOCUMENT', 'REMEDIATION_PLAN',
                                          'MONITORING_RECORD', 'INSTRUCTION',
                                          'RISK_EVENT', 'MANUAL_OBSERVATION')
                  OR (s ->> 'type' <> 'MANUAL_OBSERVATION'
                      AND (s ->> 'id' IS NULL
                           OR NOT pg_catalog.pg_input_is_valid(s ->> 'id', 'uuid')))
                  OR (s ->> 'type' = 'MANUAL_OBSERVATION'
                      AND pg_catalog.btrim(COALESCE(s ->> 'label', '')) = '')) THEN
        RAISE EXCEPTION 'every follow-up source reference must be a typed explicit id (or a labelled manual observation)'
            USING ERRCODE = '22023';
    END IF;
    IF (SELECT pg_catalog.count(*) FROM pg_catalog.jsonb_array_elements(p_follow_up_source_refs) s
        WHERE s ->> 'type' <> 'MANUAL_OBSERVATION')
       <> (SELECT pg_catalog.count(DISTINCT (s ->> 'type') || ':' || (s ->> 'id'))
           FROM pg_catalog.jsonb_array_elements(p_follow_up_source_refs) s
           WHERE s ->> 'type' <> 'MANUAL_OBSERVATION') THEN
        RAISE EXCEPTION 'follow-up source references must not repeat a record'
            USING ERRCODE = '22023';
    END IF;
    FOR r IN SELECT value FROM pg_catalog.jsonb_array_elements(p_follow_up_source_refs) LOOP
        IF (r ->> 'type' = 'DOCUMENT' AND NOT EXISTS (
                SELECT 1 FROM public.documents doc
                WHERE doc.tenant_id = p_tenant_id AND doc.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'REMEDIATION_PLAN' AND NOT EXISTS (
                SELECT 1 FROM public.remediation_plans rp
                WHERE rp.tenant_id = p_tenant_id AND rp.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'MONITORING_RECORD' AND NOT EXISTS (
                SELECT 1 FROM public.monitoring_records mr
                WHERE mr.tenant_id = p_tenant_id AND mr.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'INSTRUCTION' AND NOT EXISTS (
                SELECT 1 FROM public.scenario_execution_instructions i
                WHERE i.tenant_id = p_tenant_id
                  AND i.plan_id = v_parent.execution_plan_id
                  AND i.id = (r ->> 'id')::uuid))
           OR (r ->> 'type' = 'RISK_EVENT' AND NOT EXISTS (
                SELECT 1 FROM public.risk_events e
                WHERE e.tenant_id = p_tenant_id AND e.id = (r ->> 'id')::uuid)) THEN
            RAISE EXCEPTION 'follow-up source record not found in tenant'
                USING ERRCODE = '22023';
        END IF;
    END LOOP;
    IF p_content IS NULL OR pg_catalog.jsonb_typeof(p_content) <> 'object' THEN
        RAISE EXCEPTION 'assessment content must be a structured object' USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.outcome_assessments (
        tenant_id, package_id, approved_submission_version, approval_decision_id,
        execution_plan_id, scope_type, scope_refs, assessor_user_id,
        parent_assessment_id, parent_submission_version, follow_up_trigger,
        follow_up_reason, follow_up_source_refs, content,
        observed_classification, conclusion)
    VALUES (p_tenant_id, v_parent.package_id, v_parent.approved_submission_version,
            v_parent.approval_decision_id, v_parent.execution_plan_id,
            v_parent.scope_type, v_parent.scope_refs, p_actor_id,
            p_parent_assessment_id, v_parent.submission_version,
            p_follow_up_trigger, pg_catalog.btrim(p_follow_up_reason),
            p_follow_up_source_refs, p_content,
            p_content ->> 'observedClassification', p_content ->> 'conclusion')
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_outcome_assessment_follow_up(uuid, uuid, text, text, jsonb, jsonb, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_outcome_assessment_follow_up(uuid, uuid, text, text, jsonb, jsonb, uuid) TO validexia_app;
ALTER FUNCTION public.create_outcome_assessment_follow_up(uuid, uuid, text, text, jsonb, jsonb, uuid) OWNER TO validexia_outcome_assessment_owner;

-- Lineage read: the whole parent/child tree containing one assessment
-- (ancestors to the root, then every descendant), chronological, bounded.
-- Read-only; viewing lineage changes nothing and a pending follow-up is
-- returned labelled by its own status, never as an approved conclusion.

CREATE FUNCTION public.list_outcome_assessment_lineage(
    p_tenant_id uuid, p_assessment_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, package_id uuid, package_title text,
    package_status text, approved_submission_version int,
    approval_decision_id uuid, execution_plan_id uuid, scope_type text,
    scope_refs jsonb, status text, assessor_user_id uuid,
    supersedes_assessment_id uuid,
    parent_assessment_id uuid, parent_submission_version int,
    parent_status text, follow_up_trigger text, follow_up_reason text,
    follow_up_source_refs jsonb, follow_up_count bigint,
    content jsonb,
    observed_classification text, conclusion text, causal_attribution text,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    withdrawn_by_user_id uuid, withdrawn_at timestamptz,
    evidence_count bigint, evidence_document_ids jsonb,
    latest_decision_type text,
    latest_decided_by_user_id uuid, latest_decided_at timestamptz,
    latest_decision_reason text,
    version int, created_at timestamptz, updated_at timestamptz,
    relation_depth int, total_count bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    WITH RECURSIVE ancestors AS (
        SELECT a.id, a.parent_assessment_id, 0 AS depth
        FROM public.outcome_assessments a
        WHERE a.tenant_id = p_tenant_id AND a.id = p_assessment_id
        UNION
        SELECT p.id, p.parent_assessment_id, anc.depth + 1
        FROM public.outcome_assessments p
        JOIN ancestors anc ON anc.parent_assessment_id = p.id
        WHERE p.tenant_id = p_tenant_id AND anc.depth < 100
    ), root AS (
        SELECT anc.id FROM ancestors anc ORDER BY anc.depth DESC LIMIT 1
    ), descendants AS (
        SELECT a.id, 0 AS depth
        FROM public.outcome_assessments a
        JOIN root ON root.id = a.id
        WHERE a.tenant_id = p_tenant_id
        UNION
        SELECT child.id, d.depth + 1
        FROM public.outcome_assessments child
        JOIN descendants d ON child.parent_assessment_id = d.id
        WHERE child.tenant_id = p_tenant_id AND d.depth < 100
    )
    SELECT a.id, a.tenant_id, a.package_id, pkg.title, pkg.status,
           a.approved_submission_version, a.approval_decision_id,
           a.execution_plan_id, a.scope_type, a.scope_refs, a.status,
           a.assessor_user_id, a.supersedes_assessment_id,
           a.parent_assessment_id, a.parent_submission_version,
           parent.status, a.follow_up_trigger, a.follow_up_reason,
           a.follow_up_source_refs,
           (SELECT pg_catalog.count(*) FROM public.outcome_assessments child
            WHERE child.tenant_id = a.tenant_id
              AND child.parent_assessment_id = a.id),
           a.content,
           a.observed_classification, a.conclusion, a.causal_attribution,
           a.submission_version, a.submitted_by_user_id, a.submitted_at,
           a.withdrawn_by_user_id, a.withdrawn_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           (SELECT COALESCE(pg_catalog.jsonb_agg(e.document_id ORDER BY e.created_at, e.id),
                            '[]'::jsonb)
            FROM public.document_evidence_links e
            WHERE e.tenant_id = a.tenant_id
              AND e.target_type = 'OUTCOME_ASSESSMENT' AND e.target_id = a.id
              AND e.unlinked_at IS NULL),
           d.decision_type, d.decided_by_user_id, d.decided_at, d.reason,
           a.version, a.created_at, a.updated_at,
           tree.depth,
           pg_catalog.count(*) OVER ()
    FROM descendants tree
    JOIN public.outcome_assessments a
      ON a.tenant_id = p_tenant_id AND a.id = tree.id
    JOIN public.scenario_decision_packages pkg
      ON pkg.tenant_id = a.tenant_id AND pkg.id = a.package_id
    LEFT JOIN public.outcome_assessments parent
      ON parent.tenant_id = a.tenant_id AND parent.id = a.parent_assessment_id
    LEFT JOIN LATERAL (
        SELECT dec.decision_type, dec.decided_by_user_id, dec.decided_at, dec.reason
        FROM public.outcome_assessment_decisions dec
        WHERE dec.tenant_id = a.tenant_id AND dec.assessment_id = a.id
        ORDER BY dec.submission_version DESC
        LIMIT 1) d ON true
    ORDER BY a.created_at, a.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 200)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_outcome_assessment_lineage(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_outcome_assessment_lineage(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_outcome_assessment_lineage(uuid, uuid, int, int) OWNER TO validexia_outcome_assessment_owner;
