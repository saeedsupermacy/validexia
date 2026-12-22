-- V19: atomic stale-proposal guard for extraction apply.
--
-- An extraction proposal snapshots the claim set it was made against
-- (baseClaims). Applying it must not overwrite edits made while the proposal
-- waited for approval, and the comparison must not race the replacement:
-- replace_assessment_claims_if_unchanged locks the assessment row, compares
-- the stored set with the snapshot and with the proposal, and only then
-- replaces — all in one function call, one transaction.
--
-- Outcomes: 'applied' (stored set equalled the snapshot; replaced),
-- 'already_applied' (stored set already equals the proposal but not the
-- snapshot — an agent retry after the write landed; nothing rewritten),
-- 'stale' (stored set differs from both; nothing written).
--
-- replace_assessment_claims (manual entry) and list_assessment_claims are
-- redefined only to take the same row lock / deterministic order
-- (created_at, id), so manual edits serialize with guarded applies and the
-- snapshot order matches the stored order.
--
-- ROLLBACK: forward-only. Undoing means a new migration dropping the guarded
-- function and restoring the V15 bodies of the other two.

CREATE OR REPLACE FUNCTION public.replace_assessment_claims(
    p_tenant_id uuid, p_assessment_id uuid, p_claims jsonb)
RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_count int;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    PERFORM 1 FROM public.assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'assessment not found in tenant';
    END IF;
    DELETE FROM public.assessment_claims
    WHERE tenant_id = p_tenant_id AND assessment_id = p_assessment_id;
    INSERT INTO public.assessment_claims (tenant_id, assessment_id, question_text, answer_text)
    SELECT p_tenant_id, p_assessment_id, c->>'question_text', c->>'answer_text'
    FROM pg_catalog.jsonb_array_elements(COALESCE(p_claims, '[]'::jsonb)) AS c;
    GET DIAGNOSTICS v_count = ROW_COUNT;
    UPDATE public.assessments
    SET updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN v_count;
END $$;

CREATE OR REPLACE FUNCTION public.list_assessment_claims(
    p_tenant_id uuid, p_assessment_id uuid)
RETURNS TABLE (id uuid, question_text text, answer_text text, created_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT c.id, c.question_text, c.answer_text, c.created_at
    FROM public.assessment_claims c
    WHERE c.tenant_id = p_tenant_id AND c.assessment_id = p_assessment_id
    ORDER BY c.created_at, c.id;
END $$;

CREATE FUNCTION public.replace_assessment_claims_if_unchanged(
    p_tenant_id uuid, p_assessment_id uuid, p_claims jsonb, p_base_claims jsonb)
RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_current jsonb;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    PERFORM 1 FROM public.assessments a
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'assessment not found in tenant';
    END IF;
    SELECT COALESCE(
               pg_catalog.jsonb_agg(
                   pg_catalog.jsonb_build_object(
                       'question_text', c.question_text,
                       'answer_text', c.answer_text)
                   ORDER BY c.created_at, c.id),
               '[]'::jsonb)
    INTO v_current
    FROM public.assessment_claims c
    WHERE c.tenant_id = p_tenant_id AND c.assessment_id = p_assessment_id;
    -- Retry recognition is order-insensitive: inserted rows share one
    -- transaction-stable created_at, so (created_at, id) order is not
    -- proposal order. Compare canonical sorted forms.
    IF (SELECT COALESCE(pg_catalog.jsonb_agg(e ORDER BY e->>'question_text', e->>'answer_text'),
                         '[]'::jsonb)
        FROM pg_catalog.jsonb_array_elements(v_current) AS e)
       = (SELECT COALESCE(pg_catalog.jsonb_agg(e ORDER BY e->>'question_text', e->>'answer_text'),
                           '[]'::jsonb)
          FROM pg_catalog.jsonb_array_elements(COALESCE(p_claims, '[]'::jsonb)) AS e)
       AND v_current <> COALESCE(p_base_claims, '[]'::jsonb) THEN
        RETURN 'already_applied';
    END IF;
    IF v_current <> COALESCE(p_base_claims, '[]'::jsonb) THEN
        RETURN 'stale';
    END IF;
    DELETE FROM public.assessment_claims
    WHERE tenant_id = p_tenant_id AND assessment_id = p_assessment_id;
    INSERT INTO public.assessment_claims (tenant_id, assessment_id, question_text, answer_text)
    SELECT p_tenant_id, p_assessment_id, c->>'question_text', c->>'answer_text'
    FROM pg_catalog.jsonb_array_elements(COALESCE(p_claims, '[]'::jsonb)) AS c;
    UPDATE public.assessments
    SET updated_at = pg_catalog.now()
    WHERE id = p_assessment_id AND tenant_id = p_tenant_id;
    RETURN 'applied';
END $$;
REVOKE ALL ON FUNCTION public.replace_assessment_claims_if_unchanged(uuid, uuid, jsonb, jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.replace_assessment_claims_if_unchanged(uuid, uuid, jsonb, jsonb) TO validexia_app;
ALTER FUNCTION public.replace_assessment_claims_if_unchanged(uuid, uuid, jsonb, jsonb) OWNER TO validexia_assessments_owner;
