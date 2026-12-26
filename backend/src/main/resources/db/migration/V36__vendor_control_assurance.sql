-- V36: Vendor-bound control assurance foundation (M3.32, Option A).
--
-- M3.31 inventoried residual-risk facts and found no vendor-level record
-- of control existence, implementation, effectiveness, independent
-- verification, or validity. This migration adds exactly that record:
-- a named control registered against one vendor in one of eight fixed
-- founder-approved domains, append-only assessments that keep
-- implementation and effectiveness as separate explicit judgments (each
-- with its own rationale and a validity window of at most 12 calendar
-- months), a one-time verification by a DIFFERENT tenant member than the
-- assessor, and verified evidence citations bound while verification is
-- pending (existing CitationVerifier, as in M3.30).
--
-- This is a tenant judgment record. It is not a vendor portal,
-- certification, audit, or proof a control works. VERIFIED means a
-- second member reviewed the assessment and its stated basis; it is not
-- a technical test or certification. CURRENT (derived) means verified
-- and inside its validity window and not superseded by an effective
-- verified successor; it does not mean EFFECTIVE -- the statuses stay
-- separate facts. No score, weight, grade, band, confidence, or vendor
-- aggregate exists anywhere in this schema.
--
-- Assessments form a single linear supersession chain per control: the
-- first assessment supersedes nothing, every later one supersedes the
-- current head, enforced by locking the control row in the record
-- function and by a unique index on the superseded id (no branching,
-- no cycles: a superseded row must already exist). History, including
-- verifications of superseded assessments, is never rewritten; expiry
-- and supersession are derived at read time, never mutated, and there
-- is no automatic renewal.
--
-- Ownership and security follow V33-V35: validexia_vendors_owner, FORCE
-- RLS with tenant-context policies, composite tenant-aware FKs,
-- SECURITY DEFINER functions with pinned search_path, fail-closed
-- tenant guard, actor bound to trusted app.user_id with active
-- membership on mutations, PUBLIC revoked, EXECUTE only for
-- validexia_app, no direct application table privileges. Cross-module
-- SELECT grants for evidence resolution already exist from V35.
--
-- ROLLBACK: forward-only like every migration. Undoing after merge
-- means a new forward migration dropping the functions, triggers, and
-- tables; that destroys recorded control history by definition.

-- ---------------------------------------------------------------------------
-- 1. vendor_controls: a named control identified against one vendor.
-- No row means nothing was registered; it never means the vendor has no
-- controls. NOT_IMPLEMENTED on an assessment means this named, identified
-- control is not implemented -- there is no presence scale. Immutable:
-- no update/delete path exists.
-- ---------------------------------------------------------------------------
CREATE TABLE public.vendor_controls (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    domain text NOT NULL CHECK (domain IN (
        'GOVERNANCE_SECURITY_MANAGEMENT',
        'IDENTITY_ACCESS_MANAGEMENT',
        'DATA_PROTECTION_PRIVACY',
        'VULNERABILITY_SECURITY_OPERATIONS',
        'INCIDENT_RESPONSE_BREACH_MANAGEMENT',
        'BUSINESS_CONTINUITY_DISASTER_RECOVERY',
        'SUBCONTRACTOR_FOURTH_PARTY_MANAGEMENT',
        'COMPLIANCE_INDEPENDENT_ASSURANCE')),
    name text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(name)) BETWEEN 1 AND 200),
    description text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(description)) BETWEEN 1 AND 4000),
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, vendor_id, id),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES public.vendors (tenant_id, id)
        ON DELETE RESTRICT
);
CREATE INDEX vendor_controls_vendor_idx
    ON public.vendor_controls (tenant_id, vendor_id, domain, created_at);

-- ---------------------------------------------------------------------------
-- 2. vendor_control_assessments: append-only judgments. Implementation
-- and effectiveness are independent explicit statuses, never derived
-- from each other, each with a mandatory rationale (for NOT_APPLICABLE
-- the rationale is the required explanation). No silent defaults: both
-- statuses and both validity dates are required. The only rejected
-- combinations are demonstrably contradictory ones, not a scoring
-- policy: NOT_APPLICABLE must apply to both axes or neither, and an
-- effectiveness claim of EFFECTIVE/PARTIALLY_EFFECTIVE requires the
-- control to be at least partially implemented.
-- ---------------------------------------------------------------------------
CREATE TABLE public.vendor_control_assessments (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    control_id uuid NOT NULL,
    implementation_status text NOT NULL CHECK (implementation_status IN (
        'NOT_ASSESSED', 'NOT_IMPLEMENTED', 'PARTIALLY_IMPLEMENTED',
        'IMPLEMENTED', 'NOT_APPLICABLE')),
    implementation_rationale text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(implementation_rationale))
            BETWEEN 1 AND 4000),
    effectiveness_status text NOT NULL CHECK (effectiveness_status IN (
        'NOT_ASSESSED', 'INEFFECTIVE', 'PARTIALLY_EFFECTIVE',
        'EFFECTIVE', 'NOT_APPLICABLE')),
    effectiveness_rationale text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(effectiveness_rationale))
            BETWEEN 1 AND 4000),
    source_description text
        CHECK (source_description IS NULL
            OR pg_catalog.char_length(pg_catalog.btrim(source_description))
                BETWEEN 1 AND 1000),
    valid_from date NOT NULL,
    valid_until date NOT NULL,
    assessed_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    supersedes_assessment_id uuid,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, control_id, id),
    UNIQUE (tenant_id, vendor_id, control_id, id),
    FOREIGN KEY (tenant_id, vendor_id, control_id)
        REFERENCES public.vendor_controls (tenant_id, vendor_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, control_id, supersedes_assessment_id)
        REFERENCES public.vendor_control_assessments (tenant_id, control_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_vendor_control_assessments_validity_window
        CHECK (valid_until >= valid_from
            AND valid_until <= (valid_from + pg_catalog.make_interval(months => 12))::date),
    CONSTRAINT chk_vendor_control_assessments_not_applicable_pair
        CHECK ((implementation_status = 'NOT_APPLICABLE')
            = (effectiveness_status = 'NOT_APPLICABLE')),
    CONSTRAINT chk_vendor_control_assessments_effectiveness_requires_implementation
        CHECK (effectiveness_status NOT IN ('EFFECTIVE', 'PARTIALLY_EFFECTIVE')
            OR implementation_status IN ('PARTIALLY_IMPLEMENTED', 'IMPLEMENTED'))
);
-- One successor per assessment: the chain cannot branch, even on direct
-- insert. Combined with the self FK (the superseded row must already
-- exist in the same tenant/control), cycles are impossible.
CREATE UNIQUE INDEX vendor_control_assessments_supersedes_key
    ON public.vendor_control_assessments (tenant_id, supersedes_assessment_id)
    WHERE supersedes_assessment_id IS NOT NULL;
CREATE INDEX vendor_control_assessments_control_idx
    ON public.vendor_control_assessments (tenant_id, control_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- 3. vendor_control_assessment_verifications: one terminal decision per
-- assessment, by a different member than the assessor (enforced in the
-- verify function at the database boundary, not only in Java). A
-- rejected assessment cannot be edited or re-verified; correction is a
-- new assessment superseding it.
-- ---------------------------------------------------------------------------
CREATE TABLE public.vendor_control_assessment_verifications (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    control_id uuid NOT NULL,
    assessment_id uuid NOT NULL,
    decision text NOT NULL CHECK (decision IN ('VERIFIED', 'REJECTED')),
    rationale text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(rationale)) BETWEEN 1 AND 4000),
    verified_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, assessment_id),
    FOREIGN KEY (tenant_id, vendor_id, control_id, assessment_id)
        REFERENCES public.vendor_control_assessments (tenant_id, vendor_id, control_id, id)
        ON DELETE RESTRICT
);

-- ---------------------------------------------------------------------------
-- 4. vendor_control_assessment_evidence_links: verified citations bound
-- to one assessment, only while its verification is pending (enforced
-- in the link/unlink functions under the assessment row lock). Soft
-- unlink preserves history; relink creates a new row. No document
-- bytes, page text, or quotation content is duplicated here.
-- ---------------------------------------------------------------------------
CREATE TABLE public.vendor_control_assessment_evidence_links (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    control_id uuid NOT NULL,
    assessment_id uuid NOT NULL,
    evidence_record_id uuid NOT NULL,
    linked_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    unlinked_by_user_id uuid REFERENCES public.users(id),
    unlinked_at timestamptz,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, control_id)
        REFERENCES public.vendor_controls (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, control_id, assessment_id)
        REFERENCES public.vendor_control_assessments (tenant_id, control_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, evidence_record_id)
        REFERENCES public.evidence_records (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_vendor_control_evidence_links_unlink_metadata
        CHECK ((unlinked_at IS NULL) = (unlinked_by_user_id IS NULL)),
    CONSTRAINT chk_vendor_control_evidence_links_unlink_after_link
        CHECK (unlinked_at IS NULL OR unlinked_at >= created_at)
);
CREATE UNIQUE INDEX vendor_control_evidence_links_active_link_key
    ON public.vendor_control_assessment_evidence_links
        (tenant_id, assessment_id, evidence_record_id)
    WHERE unlinked_at IS NULL;
CREATE INDEX vendor_control_evidence_links_assessment_idx
    ON public.vendor_control_assessment_evidence_links (tenant_id, assessment_id);
CREATE INDEX vendor_control_evidence_links_evidence_idx
    ON public.vendor_control_assessment_evidence_links (tenant_id, evidence_record_id);

ALTER TABLE public.vendor_controls OWNER TO validexia_vendors_owner;
ALTER TABLE public.vendor_control_assessments OWNER TO validexia_vendors_owner;
ALTER TABLE public.vendor_control_assessment_verifications
    OWNER TO validexia_vendors_owner;
ALTER TABLE public.vendor_control_assessment_evidence_links
    OWNER TO validexia_vendors_owner;

ALTER TABLE public.vendor_controls ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_controls FORCE ROW LEVEL SECURITY;
CREATE POLICY vendor_controls_owner_tenant
    ON public.vendor_controls
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

ALTER TABLE public.vendor_control_assessments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_control_assessments FORCE ROW LEVEL SECURITY;
CREATE POLICY vendor_control_assessments_owner_tenant
    ON public.vendor_control_assessments
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

ALTER TABLE public.vendor_control_assessment_verifications ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_control_assessment_verifications FORCE ROW LEVEL SECURITY;
CREATE POLICY vendor_control_assessment_verifications_owner_tenant
    ON public.vendor_control_assessment_verifications
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

ALTER TABLE public.vendor_control_assessment_evidence_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_control_assessment_evidence_links FORCE ROW LEVEL SECURITY;
CREATE POLICY vendor_control_evidence_links_owner_tenant
    ON public.vendor_control_assessment_evidence_links
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Controls, assessments, and verifications are immutable/append-only for
-- every role: correction is always a new row, never an edit.
CREATE FUNCTION public.vendor_control_append_only_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'vendor control records are append-only';
END $$;
REVOKE ALL ON FUNCTION public.vendor_control_append_only_guard() FROM PUBLIC;
ALTER FUNCTION public.vendor_control_append_only_guard()
    OWNER TO validexia_vendors_owner;
CREATE TRIGGER vendor_controls_append_only
    BEFORE UPDATE OR DELETE ON public.vendor_controls
    FOR EACH ROW EXECUTE FUNCTION public.vendor_control_append_only_guard();
CREATE TRIGGER vendor_control_assessments_append_only
    BEFORE UPDATE OR DELETE ON public.vendor_control_assessments
    FOR EACH ROW EXECUTE FUNCTION public.vendor_control_append_only_guard();
CREATE TRIGGER vendor_control_assessment_verifications_append_only
    BEFORE UPDATE OR DELETE ON public.vendor_control_assessment_verifications
    FOR EACH ROW EXECUTE FUNCTION public.vendor_control_append_only_guard();

-- ---------------------------------------------------------------------------
-- Functions. Derived assessment state (read-time only, database date):
--   PENDING_VERIFICATION  no verification decision exists
--   REJECTED              the terminal decision was REJECTED
--   NOT_YET_VALID         VERIFIED but valid_from is in the future
--   EXPIRED               VERIFIED but valid_until has passed
--   SUPERSEDED            VERIFIED, in window, and a VERIFIED successor's
--                         valid_from has arrived
--   CURRENT               VERIFIED, in window, no effective verified
--                         successor
-- Precedence is exactly that order. A pending or rejected successor
-- never invalidates the prior verified assessment; a verified successor
-- supersedes from its valid_from. CURRENT says nothing about whether
-- the control is implemented or effective.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.register_vendor_control(
    p_tenant_id uuid, p_vendor_id uuid, p_domain text, p_name text,
    p_description text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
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
    IF NOT EXISTS (SELECT 1 FROM public.vendors v
                   WHERE v.id = p_vendor_id AND v.tenant_id = p_tenant_id) THEN
        RETURN NULL;
    END IF;
    INSERT INTO public.vendor_controls (
        tenant_id, vendor_id, domain, name, description, created_by_user_id)
    VALUES (p_tenant_id, p_vendor_id, p_domain,
            pg_catalog.btrim(p_name), pg_catalog.btrim(p_description), v_actor)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.register_vendor_control(uuid, uuid, text, text, text, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.register_vendor_control(uuid, uuid, text, text, text, uuid)
    TO validexia_app;
ALTER FUNCTION public.register_vendor_control(uuid, uuid, text, text, text, uuid)
    OWNER TO validexia_vendors_owner;

-- Controls for one vendor with the latest (chain-head) assessment
-- summary. No vendor-level aggregate is computed.
CREATE FUNCTION public.list_vendor_controls(p_tenant_id uuid, p_vendor_id uuid)
RETURNS TABLE (
    id uuid, vendor_id uuid, domain text, name text, description text,
    created_by_user_id uuid, created_at timestamptz,
    assessment_count bigint,
    latest_assessment_id uuid, latest_implementation_status text,
    latest_effectiveness_status text, latest_valid_from date,
    latest_valid_until date, latest_assessed_by_user_id uuid,
    latest_assessed_at timestamptz, latest_verification_decision text,
    latest_derived_state text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT c.id, c.vendor_id, c.domain, c.name, c.description,
           c.created_by_user_id, c.created_at,
           (SELECT pg_catalog.count(*) FROM public.vendor_control_assessments a
            WHERE a.tenant_id = c.tenant_id AND a.control_id = c.id),
           head.id, head.implementation_status, head.effectiveness_status,
           head.valid_from, head.valid_until, head.assessed_by_user_id,
           head.created_at, ver.decision,
           CASE
               WHEN head.id IS NULL THEN NULL
               WHEN ver.id IS NULL THEN 'PENDING_VERIFICATION'
               WHEN ver.decision = 'REJECTED' THEN 'REJECTED'
               WHEN head.valid_from > CURRENT_DATE THEN 'NOT_YET_VALID'
               WHEN head.valid_until < CURRENT_DATE THEN 'EXPIRED'
               ELSE 'CURRENT'
           END
    FROM public.vendor_controls c
    LEFT JOIN public.vendor_control_assessments head
        ON head.tenant_id = c.tenant_id AND head.control_id = c.id
        AND NOT EXISTS (SELECT 1 FROM public.vendor_control_assessments s
                        WHERE s.tenant_id = head.tenant_id
                          AND s.supersedes_assessment_id = head.id)
    LEFT JOIN public.vendor_control_assessment_verifications ver
        ON ver.tenant_id = head.tenant_id AND ver.assessment_id = head.id
    WHERE c.tenant_id = p_tenant_id AND c.vendor_id = p_vendor_id
    ORDER BY c.created_at, c.id;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_controls(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_controls(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_vendor_controls(uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Record one assessment. The control row lock serializes concurrent
-- successors; p_supersedes_assessment_id must name the current head
-- (NULL only for the first assessment). Returns NULL when the control
-- is not in the tenant/vendor (safe not-found).
CREATE FUNCTION public.record_vendor_control_assessment(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid,
    p_implementation_status text, p_implementation_rationale text,
    p_effectiveness_status text, p_effectiveness_rationale text,
    p_source_description text, p_valid_from date, p_valid_until date,
    p_supersedes_assessment_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_head uuid;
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
    PERFORM 1 FROM public.vendor_controls c
    WHERE c.id = p_control_id AND c.tenant_id = p_tenant_id
      AND c.vendor_id = p_vendor_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    SELECT a.id INTO v_head
    FROM public.vendor_control_assessments a
    WHERE a.tenant_id = p_tenant_id AND a.control_id = p_control_id
      AND NOT EXISTS (SELECT 1 FROM public.vendor_control_assessments s
                      WHERE s.tenant_id = a.tenant_id
                        AND s.supersedes_assessment_id = a.id);
    IF p_supersedes_assessment_id IS DISTINCT FROM v_head THEN
        RAISE EXCEPTION 'supersedes must name the current head assessment';
    END IF;
    INSERT INTO public.vendor_control_assessments (
        tenant_id, vendor_id, control_id,
        implementation_status, implementation_rationale,
        effectiveness_status, effectiveness_rationale,
        source_description, valid_from, valid_until,
        assessed_by_user_id, supersedes_assessment_id)
    VALUES (p_tenant_id, p_vendor_id, p_control_id,
            p_implementation_status, pg_catalog.btrim(p_implementation_rationale),
            p_effectiveness_status, pg_catalog.btrim(p_effectiveness_rationale),
            CASE WHEN p_source_description IS NULL THEN NULL
                 ELSE pg_catalog.btrim(p_source_description) END,
            p_valid_from, p_valid_until, v_actor, p_supersedes_assessment_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.record_vendor_control_assessment(
    uuid, uuid, uuid, text, text, text, text, text, date, date, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_vendor_control_assessment(
    uuid, uuid, uuid, text, text, text, text, text, date, date, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.record_vendor_control_assessment(
    uuid, uuid, uuid, text, text, text, text, text, date, date, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Full assessment history for one control, newest first, with the
-- terminal verification (if any) and the derived state.
CREATE FUNCTION public.list_vendor_control_assessments(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid)
RETURNS TABLE (
    id uuid, control_id uuid,
    implementation_status text, implementation_rationale text,
    effectiveness_status text, effectiveness_rationale text,
    source_description text, valid_from date, valid_until date,
    assessed_by_user_id uuid, created_at timestamptz,
    supersedes_assessment_id uuid,
    verification_decision text, verification_rationale text,
    verified_by_user_id uuid, verified_at timestamptz,
    derived_state text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.control_id,
           a.implementation_status, a.implementation_rationale,
           a.effectiveness_status, a.effectiveness_rationale,
           a.source_description, a.valid_from, a.valid_until,
           a.assessed_by_user_id, a.created_at, a.supersedes_assessment_id,
           ver.decision, ver.rationale, ver.verified_by_user_id, ver.created_at,
           CASE
               WHEN ver.id IS NULL THEN 'PENDING_VERIFICATION'
               WHEN ver.decision = 'REJECTED' THEN 'REJECTED'
               WHEN a.valid_from > CURRENT_DATE THEN 'NOT_YET_VALID'
               WHEN a.valid_until < CURRENT_DATE THEN 'EXPIRED'
               WHEN EXISTS (SELECT 1
                            FROM public.vendor_control_assessments s
                            JOIN public.vendor_control_assessment_verifications sv
                                ON sv.tenant_id = s.tenant_id
                                AND sv.assessment_id = s.id
                                AND sv.decision = 'VERIFIED'
                            WHERE s.tenant_id = a.tenant_id
                              AND s.supersedes_assessment_id = a.id
                              AND s.valid_from <= CURRENT_DATE)
                   THEN 'SUPERSEDED'
               ELSE 'CURRENT'
           END
    FROM public.vendor_control_assessments a
    LEFT JOIN public.vendor_control_assessment_verifications ver
        ON ver.tenant_id = a.tenant_id AND ver.assessment_id = a.id
    WHERE a.tenant_id = p_tenant_id AND a.vendor_id = p_vendor_id
      AND a.control_id = p_control_id
    ORDER BY a.created_at DESC, a.id DESC;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_control_assessments(uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_control_assessments(uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.list_vendor_control_assessments(uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- One terminal verification decision. The assessment row lock also
-- serializes against evidence link/unlink, which are pending-only.
-- Assessor != verifier is enforced here, at the database boundary.
-- Returns NULL for safe not-found.
CREATE FUNCTION public.verify_vendor_control_assessment(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid,
    p_assessment_id uuid, p_decision text, p_rationale text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_assessor uuid;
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
    SELECT a.assessed_by_user_id INTO v_assessor
    FROM public.vendor_control_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
      AND a.vendor_id = p_vendor_id AND a.control_id = p_control_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF v_actor = v_assessor THEN
        RAISE EXCEPTION 'verifier must differ from assessor';
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_control_assessment_verifications v
               WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id) THEN
        RAISE EXCEPTION 'assessment already decided';
    END IF;
    INSERT INTO public.vendor_control_assessment_verifications (
        tenant_id, vendor_id, control_id, assessment_id,
        decision, rationale, verified_by_user_id)
    VALUES (p_tenant_id, p_vendor_id, p_control_id, p_assessment_id,
            p_decision, pg_catalog.btrim(p_rationale), v_actor)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.verify_vendor_control_assessment(
    uuid, uuid, uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.verify_vendor_control_assessment(
    uuid, uuid, uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.verify_vendor_control_assessment(
    uuid, uuid, uuid, uuid, text, text, uuid) OWNER TO validexia_vendors_owner;

-- Resolve one evidence citation for verification (M3.30 pattern): stored
-- quotation/hash and stored page text/hash, never caller-supplied.
CREATE FUNCTION public.resolve_vendor_control_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid,
    p_assessment_id uuid, p_evidence_record_id uuid)
RETURNS TABLE (
    evidence_record_id uuid, document_id uuid, document_vendor_id uuid,
    document_processing_status text, page_id uuid, page_number int,
    quote_text text, quote_sha256 text,
    page_text text, page_text_sha256 text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.document_id, d.vendor_id, d.processing_status,
           e.page_id, e.page_number, e.quote_text, e.quote_sha256,
           p.text_content, p.text_sha256
    FROM public.vendor_control_assessments a
    JOIN public.evidence_records e
        ON e.tenant_id = p_tenant_id AND e.id = p_evidence_record_id
    JOIN public.documents d
        ON d.tenant_id = e.tenant_id AND d.id = e.document_id
    LEFT JOIN public.document_pages p
        ON p.tenant_id = e.tenant_id AND p.document_id = e.document_id
        AND p.page_number = e.page_number
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
      AND a.vendor_id = p_vendor_id AND a.control_id = p_control_id;
END $$;
REVOKE ALL ON FUNCTION public.resolve_vendor_control_evidence(uuid, uuid, uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_vendor_control_evidence(uuid, uuid, uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.resolve_vendor_control_evidence(uuid, uuid, uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Link a verified citation while verification is pending. The
-- application verifies the quotation (CitationVerifier) in the same
-- transaction first; the assessment row lock serializes against the
-- verification decision. Returns NULL for safe not-found.
CREATE FUNCTION public.link_vendor_control_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid,
    p_assessment_id uuid, p_evidence_record_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_doc_status text;
    v_doc_vendor uuid;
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
    PERFORM 1 FROM public.vendor_control_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
      AND a.vendor_id = p_vendor_id AND a.control_id = p_control_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_control_assessment_verifications v
               WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id) THEN
        RAISE EXCEPTION 'evidence can only change while verification is pending';
    END IF;
    SELECT d.processing_status, d.vendor_id INTO v_doc_status, v_doc_vendor
    FROM public.evidence_records e
    JOIN public.documents d
        ON d.tenant_id = e.tenant_id AND d.id = e.document_id
    WHERE e.id = p_evidence_record_id AND e.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF v_doc_status <> 'Ready' THEN
        RAISE EXCEPTION 'document is not Ready';
    END IF;
    IF v_doc_vendor IS NOT NULL AND v_doc_vendor IS DISTINCT FROM p_vendor_id THEN
        RAISE EXCEPTION 'document belongs to a different vendor';
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_control_assessment_evidence_links l
               WHERE l.tenant_id = p_tenant_id
                 AND l.assessment_id = p_assessment_id
                 AND l.evidence_record_id = p_evidence_record_id
                 AND l.unlinked_at IS NULL) THEN
        RAISE EXCEPTION 'evidence is already linked to this assessment';
    END IF;
    INSERT INTO public.vendor_control_assessment_evidence_links (
        tenant_id, control_id, assessment_id, evidence_record_id, linked_by_user_id)
    VALUES (p_tenant_id, p_control_id, p_assessment_id, p_evidence_record_id, v_actor)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.link_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) OWNER TO validexia_vendors_owner;

-- Soft unlink, pending-only. Returns 'UNLINKED', 'ALREADY_UNLINKED', or
-- 'NOT_FOUND' (safe not-found); raises when already decided.
CREATE FUNCTION public.unlink_vendor_control_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid,
    p_assessment_id uuid, p_link_id uuid, p_actor_id uuid)
RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_unlinked_at timestamptz;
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
    PERFORM 1 FROM public.vendor_control_assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
      AND a.vendor_id = p_vendor_id AND a.control_id = p_control_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN 'NOT_FOUND';
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_control_assessment_verifications v
               WHERE v.tenant_id = p_tenant_id AND v.assessment_id = p_assessment_id) THEN
        RAISE EXCEPTION 'evidence can only change while verification is pending';
    END IF;
    SELECT l.unlinked_at INTO v_unlinked_at
    FROM public.vendor_control_assessment_evidence_links l
    WHERE l.id = p_link_id AND l.tenant_id = p_tenant_id
      AND l.assessment_id = p_assessment_id AND l.control_id = p_control_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN 'NOT_FOUND';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN 'ALREADY_UNLINKED';
    END IF;
    UPDATE public.vendor_control_assessment_evidence_links l
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE l.id = p_link_id AND l.tenant_id = p_tenant_id;
    RETURN 'UNLINKED';
END $$;
REVOKE ALL ON FUNCTION public.unlink_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_vendor_control_evidence(
    uuid, uuid, uuid, uuid, uuid, uuid) OWNER TO validexia_vendors_owner;

-- Link history for one assessment (active and unlinked; the application
-- filters to active by default). Metadata only.
CREATE FUNCTION public.list_vendor_control_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_control_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    id uuid, assessment_id uuid, evidence_record_id uuid,
    document_id uuid, page_number int, quote_text text,
    linked_by_user_id uuid, created_at timestamptz,
    unlinked_by_user_id uuid, unlinked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT l.id, l.assessment_id, l.evidence_record_id,
           e.document_id, e.page_number, e.quote_text,
           l.linked_by_user_id, l.created_at,
           l.unlinked_by_user_id, l.unlinked_at
    FROM public.vendor_control_assessment_evidence_links l
    JOIN public.vendor_control_assessments a
        ON a.tenant_id = l.tenant_id AND a.id = l.assessment_id
    JOIN public.evidence_records e
        ON e.tenant_id = l.tenant_id AND e.id = l.evidence_record_id
    WHERE l.tenant_id = p_tenant_id
      AND l.assessment_id = p_assessment_id
      AND l.control_id = p_control_id
      AND a.vendor_id = p_vendor_id
    ORDER BY l.created_at, l.id;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_control_evidence(uuid, uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_control_evidence(uuid, uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.list_vendor_control_evidence(uuid, uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;
