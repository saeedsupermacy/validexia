-- V22: bulk reads for Fourth-Party Dependency Impact & Concentration
-- Intelligence (M3.8).
--
-- M3.8 is a read-only service-layer projection over the M3.7 fourth-party
-- records plus arrangements, vendors and access grants: no new tables, no
-- new source of truth, no write path, no composite score. The reads it
-- cannot compose from the existing functions without corrupting the
-- metrics are the complete tenant sets: V21's list functions are paginated
-- (limit/offset, capped at 500 by the API), and concentration counts
-- computed over a truncated page would silently understate distinct
-- vendor/arrangement counts. Evidence presence has the same problem in
-- N+1 form: V21's evidence lists are per-record. This migration therefore
-- adds the bulk equivalents, exactly as V20 did for M3.6: every fourth
-- party, vendor relationship and arrangement association in the calling
-- tenant (same row shapes as the V21 list functions), plus every ACTIVE
-- evidence link for both claim kinds in one call.
--
-- Same pattern as V21: SECURITY DEFINER, pinned search_path, fail-closed
-- tenant guard, owned by validexia_fourth_parties_owner (which owns the
-- tables under FORCE RLS), EXECUTE granted to the application role only.
-- Read-only; no table, policy or grant changes.
--
-- ROLLBACK: forward-only. Undoing means a new migration dropping these
-- functions; no data is affected.

CREATE FUNCTION public.list_all_fourth_parties(p_tenant_id uuid)
RETURNS TABLE (id uuid, name text, party_type text, description text, status text, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT f.id, f.name, f.party_type, f.description, f.status, f.created_by_user_id, f.verified_by_user_id, f.verified_at, f.verification_note, f.ended_by_user_id, f.ended_at, f.end_reason, f.created_at, f.updated_at
    FROM public.fourth_parties f
    WHERE f.tenant_id = p_tenant_id
    ORDER BY f.id;
END $$;
REVOKE ALL ON FUNCTION public.list_all_fourth_parties(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_all_fourth_parties(uuid) TO validexia_app;
ALTER FUNCTION public.list_all_fourth_parties(uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_all_vendor_fourth_parties(p_tenant_id uuid)
RETURNS TABLE (id uuid, vendor_id uuid, vendor_name text, fourth_party_id uuid, fourth_party_name text, relationship_type text, relationship_explanation text, data_handled text, residency text, status text, fourth_party_status text, source_kind text, source_reference text, source_dependent_system_id uuid, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT r.id, r.vendor_id, v.name, r.fourth_party_id, f.name, r.relationship_type, r.relationship_explanation, r.data_handled, r.residency, r.status, f.status, r.source_kind, r.source_reference, r.source_dependent_system_id, r.created_by_user_id, r.verified_by_user_id, r.verified_at, r.verification_note, r.ended_by_user_id, r.ended_at, r.end_reason, r.created_at, r.updated_at
    FROM public.vendor_fourth_parties r
    JOIN public.vendors v ON v.tenant_id = r.tenant_id AND v.id = r.vendor_id
    JOIN public.fourth_parties f ON f.tenant_id = r.tenant_id AND f.id = r.fourth_party_id
    WHERE r.tenant_id = p_tenant_id
    ORDER BY r.id;
END $$;
REVOKE ALL ON FUNCTION public.list_all_vendor_fourth_parties(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_all_vendor_fourth_parties(uuid) TO validexia_app;
ALTER FUNCTION public.list_all_vendor_fourth_parties(uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_all_arrangement_fourth_parties(p_tenant_id uuid)
RETURNS TABLE (id uuid, vendor_fourth_party_id uuid, arrangement_id uuid, arrangement_service_name text, arrangement_materiality text, vendor_id uuid, fourth_party_id uuid, fourth_party_name text, relationship_status text, status text, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_fourth_party_id, a.arrangement_id, ar.service_name, ar.materiality, r.vendor_id, r.fourth_party_id, f.name, r.status, a.status, a.created_by_user_id, a.verified_by_user_id, a.verified_at, a.verification_note, a.ended_by_user_id, a.ended_at, a.end_reason, a.created_at, a.updated_at
    FROM public.arrangement_fourth_parties a
    JOIN public.vendor_fourth_parties r ON r.tenant_id = a.tenant_id AND r.id = a.vendor_fourth_party_id
    JOIN public.fourth_parties f ON f.tenant_id = a.tenant_id AND f.id = r.fourth_party_id
    JOIN public.third_party_arrangements ar ON ar.tenant_id = a.tenant_id AND ar.id = a.arrangement_id
    WHERE a.tenant_id = p_tenant_id
    ORDER BY a.id;
END $$;
REVOKE ALL ON FUNCTION public.list_all_arrangement_fourth_parties(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_all_arrangement_fourth_parties(uuid) TO validexia_app;
ALTER FUNCTION public.list_all_arrangement_fourth_parties(uuid) OWNER TO validexia_fourth_parties_owner;

-- Every ACTIVE evidence link (not unlinked) for both claim kinds. The
-- kind discriminator keeps relationship evidence and association evidence
-- distinct; linking evidence never confirms anything (M3.7), so presence
-- is reported as provenance only.
CREATE FUNCTION public.list_all_fourth_party_evidence_links(p_tenant_id uuid)
RETURNS TABLE (kind text, parent_id uuid, document_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT 'VENDOR_RELATIONSHIP'::text, e.parent_id, e.document_id
    FROM public.vendor_fourth_party_evidence e
    WHERE e.tenant_id = p_tenant_id AND e.unlinked_at IS NULL
    UNION ALL
    SELECT 'ARRANGEMENT_ASSOCIATION'::text, e.parent_id, e.document_id
    FROM public.arrangement_fourth_party_evidence e
    WHERE e.tenant_id = p_tenant_id AND e.unlinked_at IS NULL
    ORDER BY 1, 2, 3;
END $$;
REVOKE ALL ON FUNCTION public.list_all_fourth_party_evidence_links(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_all_fourth_party_evidence_links(uuid) TO validexia_app;
ALTER FUNCTION public.list_all_fourth_party_evidence_links(uuid) OWNER TO validexia_fourth_parties_owner;
