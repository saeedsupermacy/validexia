-- V34: Typed vendor risk dimension values (M3.29).
--
-- Founder approved the simple qualitative scales (2026-12-26):
--   DATA_ACCESSED     NONE / INTERNAL / CONFIDENTIAL / REGULATED
--   BUSINESS_IMPACT   LOW / MODERATE / HIGH / SEVERE
--   SUBSTITUTABILITY  READILY_SUBSTITUTABLE / SUBSTITUTABLE_WITH_EFFORT /
--                     DIFFICULT / NO_ALTERNATIVE
-- Qualitative only: no numeric mapping, weight, or score is introduced.
--
-- dimension_value is nullable because historical M3.28 ASSESSED rows have
-- no typed value and must be preserved exactly as recorded (legacy
-- untyped, surfaced as VALUE_NOT_RECORDED) — never backfilled, inferred,
-- converted, or deleted. New records are stricter, enforced in the
-- database itself: ASSESSED requires a value valid for its dimension,
-- UNKNOWN requires NULL. NONE is an explicit assessed conclusion,
-- distinct from UNKNOWN and from NOT_ASSESSED (absence of a record).
--
-- ROLLBACK: forward-only like every migration.

ALTER TABLE public.vendor_risk_input_assessments
    ADD COLUMN dimension_value text
        CHECK (dimension_value IS NULL
            OR (dimension = 'DATA_ACCESSED'
                AND dimension_value IN ('NONE', 'INTERNAL', 'CONFIDENTIAL', 'REGULATED'))
            OR (dimension = 'BUSINESS_IMPACT'
                AND dimension_value IN ('LOW', 'MODERATE', 'HIGH', 'SEVERE'))
            OR (dimension = 'SUBSTITUTABILITY'
                AND dimension_value IN (
                    'READILY_SUBSTITUTABLE', 'SUBSTITUTABLE_WITH_EFFORT',
                    'DIFFICULT', 'NO_ALTERNATIVE')));

-- State/value rule for NEW records. A CHECK cannot express this without
-- rejecting historical untyped ASSESSED rows, so a BEFORE INSERT guard
-- enforces it; existing rows are untouched.
CREATE FUNCTION public.vendor_risk_input_value_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.assessment_state = 'ASSESSED' AND NEW.dimension_value IS NULL THEN
        RAISE EXCEPTION 'ASSESSED risk input requires a typed dimension value'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.assessment_state = 'UNKNOWN' AND NEW.dimension_value IS NOT NULL THEN
        RAISE EXCEPTION 'UNKNOWN risk input must not carry a dimension value'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.vendor_risk_input_value_guard() FROM PUBLIC;
ALTER FUNCTION public.vendor_risk_input_value_guard()
    OWNER TO validexia_vendors_owner;
CREATE TRIGGER vendor_risk_input_assessments_value_guard
    BEFORE INSERT ON public.vendor_risk_input_assessments
    FOR EACH ROW EXECUTE FUNCTION public.vendor_risk_input_value_guard();

-- Record/read functions gain the typed value; signatures change, so the
-- old ones are dropped explicitly. Same owner, pinned search_path,
-- fail-closed tenant guard, membership check, safe not-found.
DROP FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, uuid);
CREATE FUNCTION public.record_vendor_risk_input(
    p_tenant_id uuid, p_vendor_id uuid, p_dimension text, p_assessment_state text,
    p_dimension_value text, p_rationale text, p_source_description text,
    p_assessed_by_user_id uuid)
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
        tenant_id, vendor_id, dimension, assessment_state, dimension_value,
        rationale, source_description, assessed_by_user_id)
    VALUES (
        p_tenant_id, p_vendor_id, p_dimension, p_assessment_state, p_dimension_value,
        pg_catalog.btrim(p_rationale),
        CASE WHEN p_source_description IS NULL THEN NULL
             ELSE pg_catalog.btrim(p_source_description) END,
        p_assessed_by_user_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, text, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, text, uuid)
    TO validexia_app;
ALTER FUNCTION public.record_vendor_risk_input(uuid, uuid, text, text, text, text, text, uuid)
    OWNER TO validexia_vendors_owner;

DROP FUNCTION public.list_vendor_risk_inputs(uuid, uuid);
CREATE FUNCTION public.list_vendor_risk_inputs(p_tenant_id uuid, p_vendor_id uuid)
RETURNS TABLE (
    id uuid, dimension text, assessment_state text, dimension_value text,
    rationale text, source_description text, assessed_by_user_id uuid,
    created_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.dimension, a.assessment_state, a.dimension_value, a.rationale,
           a.source_description, a.assessed_by_user_id, a.created_at
    FROM public.vendor_risk_input_assessments a
    WHERE a.vendor_id = p_vendor_id AND a.tenant_id = p_tenant_id
    ORDER BY a.created_at DESC, a.id DESC;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_risk_inputs(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_risk_inputs(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_vendor_risk_inputs(uuid, uuid)
    OWNER TO validexia_vendors_owner;
