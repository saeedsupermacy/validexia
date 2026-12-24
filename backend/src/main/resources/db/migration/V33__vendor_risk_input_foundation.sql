-- V33: Vendor risk input foundation (M3.28).
--
-- Founder approved the M3.27 recommendations: add the missing inherent-risk
-- input fields first, with provenance, before any score. No canonical
-- taxonomy exists in this codebase for data-accessed classification,
-- business impact, or substitutability, and M3.28 must not invent one
-- silently (taxonomy stop rule). This migration therefore captures the
-- taxonomy-independent mechanism only: per-dimension human assessments
-- (ASSESSED with a bounded rationale, or explicitly UNKNOWN) with
-- assessor/timestamp/source provenance, append-only so history is the
-- record. Proposed value taxonomies are documented for founder decision
-- in docs/scoring/M3.28-vendor-risk-input-foundation.md; no value column
-- exists until one is approved.
--
-- It also fixes the Tier 3 masquerade (M3.27 decision A/H): vendors gain
-- criticality_explicit. Existing rows are false — honestly, because a
-- pre-V33 row cannot prove whether its tier was chosen or defaulted.
-- New creates record whether criticality was supplied; updates (which
-- require criticality at the API) mark it explicit. No row is
-- reclassified and no score is derived.
--
-- No score/health/snapshot/model/contribution object is created.
-- Input completeness is not score completeness.
--
-- ROLLBACK: forward-only like every migration. Undoing after merge means
-- a new forward migration dropping the functions, trigger, table, and
-- column; that destroys recorded assessments by definition.

ALTER TABLE public.vendors
    ADD COLUMN criticality_explicit boolean NOT NULL DEFAULT false;

CREATE TABLE public.vendor_risk_input_assessments (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    dimension text NOT NULL
        CHECK (dimension IN ('DATA_ACCESSED', 'BUSINESS_IMPACT', 'SUBSTITUTABILITY')),
    assessment_state text NOT NULL
        CHECK (assessment_state IN ('ASSESSED', 'UNKNOWN')),
    rationale text NOT NULL
        CHECK (pg_catalog.char_length(pg_catalog.btrim(rationale)) BETWEEN 1 AND 4000),
    source_description text
        CHECK (source_description IS NULL
            OR pg_catalog.char_length(pg_catalog.btrim(source_description)) BETWEEN 1 AND 1000),
    assessed_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES public.vendors (tenant_id, id)
        ON DELETE RESTRICT
);
CREATE INDEX vendor_risk_input_assessments_vendor_idx
    ON public.vendor_risk_input_assessments (tenant_id, vendor_id, dimension, created_at DESC);

ALTER TABLE public.vendor_risk_input_assessments OWNER TO validexia_vendors_owner;
ALTER TABLE public.vendor_risk_input_assessments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_risk_input_assessments FORCE ROW LEVEL SECURITY;
CREATE POLICY vendor_risk_input_assessments_owner_tenant
    ON public.vendor_risk_input_assessments
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE FUNCTION public.vendor_risk_input_append_only_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'vendor risk input assessments are append-only';
END $$;
REVOKE ALL ON FUNCTION public.vendor_risk_input_append_only_guard() FROM PUBLIC;
ALTER FUNCTION public.vendor_risk_input_append_only_guard()
    OWNER TO validexia_vendors_owner;
CREATE TRIGGER vendor_risk_input_assessments_append_only
    BEFORE UPDATE OR DELETE ON public.vendor_risk_input_assessments
    FOR EACH ROW EXECUTE FUNCTION public.vendor_risk_input_append_only_guard();

-- ---------------------------------------------------------------------------
-- Vendor create/update/read functions: same signatures, criticality
-- explicitness recorded and exposed. get/list return one more column, so
-- they are dropped and recreated.
-- ---------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION public.create_vendor(
    p_tenant_id uuid, p_name text, p_legal_name text, p_lei text, p_jurisdiction text,
    p_code text, p_category text, p_domain text,
    p_website text, p_description text, p_criticality text, p_owner_user_id uuid,
    p_contract_start date, p_contract_end date, p_tiering_complete boolean)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_owner_user_id IS NOT NULL
        AND EXISTS (SELECT 1 FROM public.users u WHERE u.id = p_owner_user_id)
        AND NOT EXISTS (
            SELECT 1 FROM public.memberships m
            WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'owner is not a member of the tenant'
            USING ERRCODE = 'foreign_key_violation';
    END IF;
    INSERT INTO public.vendors (
        tenant_id, name, legal_name, lei, jurisdiction, code, category, domain,
        website, description,
        criticality, criticality_explicit, owner_user_id, contract_start, contract_end,
        tiering_complete)
    VALUES (
        p_tenant_id, p_name, p_legal_name, p_lei, p_jurisdiction, p_code, p_category,
        p_domain, p_website, p_description,
        COALESCE(p_criticality, 'Tier 3'), p_criticality IS NOT NULL,
        p_owner_user_id, p_contract_start, p_contract_end,
        COALESCE(p_tiering_complete, false))
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION public.update_vendor(
    p_tenant_id uuid, p_vendor_id uuid, p_name text, p_legal_name text, p_lei text,
    p_jurisdiction text, p_category text, p_domain text,
    p_website text, p_description text, p_criticality text, p_owner_user_id uuid,
    p_contract_start date, p_contract_end date, p_tiering_complete boolean)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_rows int;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_owner_user_id IS NOT NULL
        AND EXISTS (SELECT 1 FROM public.users u WHERE u.id = p_owner_user_id)
        AND NOT EXISTS (
            SELECT 1 FROM public.memberships m
            WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'owner is not a member of the tenant'
            USING ERRCODE = 'foreign_key_violation';
    END IF;
    UPDATE public.vendors
    SET name = p_name, legal_name = p_legal_name, lei = p_lei,
        jurisdiction = p_jurisdiction,
        category = p_category, domain = p_domain, website = p_website,
        description = p_description, criticality = p_criticality,
        criticality_explicit = p_criticality IS NOT NULL,
        owner_user_id = p_owner_user_id, contract_start = p_contract_start,
        contract_end = p_contract_end, tiering_complete = p_tiering_complete,
        updated_at = pg_catalog.now()
    WHERE id = p_vendor_id AND tenant_id = p_tenant_id;
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    RETURN v_rows = 1;
END $$;

DROP FUNCTION public.get_vendor(uuid, uuid);
CREATE FUNCTION public.get_vendor(p_tenant_id uuid, p_vendor_id uuid)
RETURNS TABLE (
    id uuid, name text, legal_name text, lei text, jurisdiction text,
    code text, category text, domain text, website text,
    description text, criticality text, criticality_explicit boolean,
    owner_user_id uuid, status text,
    contract_start date, contract_end date, tiering_complete boolean,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT v.id, v.name, v.legal_name, v.lei, v.jurisdiction,
           v.code, v.category, v.domain, v.website, v.description,
           v.criticality, v.criticality_explicit, v.owner_user_id, v.status,
           v.contract_start, v.contract_end,
           v.tiering_complete, v.created_at, v.updated_at
    FROM public.vendors v
    WHERE v.id = p_vendor_id AND v.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_vendor(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_vendor(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_vendor(uuid, uuid) OWNER TO validexia_vendors_owner;

DROP FUNCTION public.list_vendors(uuid);
CREATE FUNCTION public.list_vendors(p_tenant_id uuid)
RETURNS TABLE (
    id uuid, name text, legal_name text, lei text, jurisdiction text,
    code text, category text, domain text, website text,
    description text, criticality text, criticality_explicit boolean,
    owner_user_id uuid, status text,
    contract_start date, contract_end date, tiering_complete boolean,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT v.id, v.name, v.legal_name, v.lei, v.jurisdiction,
           v.code, v.category, v.domain, v.website, v.description,
           v.criticality, v.criticality_explicit, v.owner_user_id, v.status,
           v.contract_start, v.contract_end,
           v.tiering_complete, v.created_at, v.updated_at
    FROM public.vendors v
    WHERE v.tenant_id = p_tenant_id
    ORDER BY v.name;
END $$;
REVOKE ALL ON FUNCTION public.list_vendors(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendors(uuid) TO validexia_app;
ALTER FUNCTION public.list_vendors(uuid) OWNER TO validexia_vendors_owner;

-- ---------------------------------------------------------------------------
-- Risk input record/read. Recording returns NULL when the vendor is not
-- in the calling tenant (safe not-found, foreign existence not revealed).
-- The assessor must be a tenant member; identity comes from the verified
-- principal at the API layer, never from a request body.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.record_vendor_risk_input(
    p_tenant_id uuid, p_vendor_id uuid, p_dimension text, p_assessment_state text,
    p_rationale text, p_source_description text, p_assessed_by_user_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.vendors v
        WHERE v.id = p_vendor_id AND v.tenant_id = p_tenant_id) THEN
        RETURN NULL;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_assessed_by_user_id AND m.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'assessor is not a member of the tenant'
            USING ERRCODE = 'foreign_key_violation';
    END IF;
    INSERT INTO public.vendor_risk_input_assessments (
        tenant_id, vendor_id, dimension, assessment_state, rationale,
        source_description, assessed_by_user_id)
    VALUES (
        p_tenant_id, p_vendor_id, p_dimension, p_assessment_state,
        pg_catalog.btrim(p_rationale),
        CASE WHEN p_source_description IS NULL THEN NULL
             ELSE pg_catalog.btrim(p_source_description) END,
        p_assessed_by_user_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, uuid)
    TO validexia_app;
ALTER FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, uuid)
    OWNER TO validexia_vendors_owner;

CREATE FUNCTION public.list_vendor_risk_inputs(p_tenant_id uuid, p_vendor_id uuid)
RETURNS TABLE (
    id uuid, dimension text, assessment_state text, rationale text,
    source_description text, assessed_by_user_id uuid, created_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.dimension, a.assessment_state, a.rationale,
           a.source_description, a.assessed_by_user_id, a.created_at
    FROM public.vendor_risk_input_assessments a
    WHERE a.vendor_id = p_vendor_id AND a.tenant_id = p_tenant_id
    ORDER BY a.created_at DESC, a.id DESC;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_risk_inputs(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_risk_inputs(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_vendor_risk_inputs(uuid, uuid)
    OWNER TO validexia_vendors_owner;
