-- V23 (M3.11 tenant authorization assurance): close the cross-tenant oracle in
-- audit_verify_chain. Before this migration the application role could verify ANY
-- tenant's audit chain regardless of app.tenant_id, learning chain integrity and
-- the first bad sequence number for a foreign tenant. The function now fails
-- closed unless the requested tenant key matches the transaction tenant context
-- (SYSTEM verification requires the pre-tenant, empty context, mirroring the
-- audit_events INSERT policy). No audit semantics, hashing, or chain behaviour
-- change; AuditService.verifyChain establishes the matching context.

CREATE OR REPLACE FUNCTION public.audit_verify_chain(p_tenant_key text)
RETURNS TABLE (ok boolean, first_bad_seq bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    r record;
    v_context text := current_setting('app.tenant_id', true);
    v_expected_prev bytea := pg_catalog.decode(pg_catalog.repeat('00', 32), 'hex');
    v_expected_seq bigint := 0;
    v_hash bytea;
BEGIN
    IF p_tenant_key IS NULL
       OR NOT ((p_tenant_key = v_context)
               OR (p_tenant_key = 'SYSTEM' AND (v_context IS NULL OR v_context = ''))) THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    FOR r IN
        SELECT * FROM public.audit_events e WHERE e.tenant_key = p_tenant_key ORDER BY e.seq
    LOOP
        v_expected_seq := v_expected_seq + 1;
        IF r.seq <> v_expected_seq OR r.prev_hash <> v_expected_prev THEN
            RETURN QUERY SELECT false, r.seq;
            RETURN;
        END IF;
        v_hash := public.audit_event_hash(r.prev_hash, r.tenant_key, r.seq, r.actor_type,
                    r.actor_id, r.action, r.entity_type, r.entity_id, r.details, r.created_at);
        IF r.event_hash <> v_hash THEN
            RETURN QUERY SELECT false, r.seq;
            RETURN;
        END IF;
        v_expected_prev := r.event_hash;
    END LOOP;
    RETURN QUERY SELECT true, NULL::bigint;
END $$;
REVOKE ALL ON FUNCTION public.audit_verify_chain(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.audit_verify_chain(text) TO validexia_app;
ALTER FUNCTION public.audit_verify_chain(text) OWNER TO validexia_audit_owner;
