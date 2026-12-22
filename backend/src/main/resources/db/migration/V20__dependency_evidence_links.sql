-- V20: bulk active evidence links for Vendor Dependency Intelligence (M3.6).
--
-- The dependency projection (arrangements -> vendor -> access grant ->
-- internal system) is a read-only service-layer composition of the existing
-- tenant-guarded list functions; it needs no new tables and no new source of
-- truth. The one read it cannot compose without an N+1 pattern is evidence:
-- V16's list_access_grant_evidence is per-grant, so a portfolio view would
-- issue one query per grant. This migration adds the bulk equivalent: every
-- ACTIVE evidence link (not unlinked) in the calling tenant, in one call.
--
-- Same pattern as V16: SECURITY DEFINER, pinned search_path, fail-closed
-- tenant guard, owned by validexia_access_owner (which owns
-- access_grant_evidence under FORCE RLS), EXECUTE granted to the application
-- role only. Read-only; no table, policy or grant changes.
--
-- ROLLBACK: forward-only. Undoing means a new migration dropping this
-- function; no data is affected.

CREATE FUNCTION public.list_active_access_grant_evidence(p_tenant_id uuid)
RETURNS TABLE (grant_id uuid, document_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.grant_id, e.document_id
    FROM public.access_grant_evidence e
    WHERE e.tenant_id = p_tenant_id AND e.unlinked_at IS NULL
    ORDER BY e.grant_id, e.created_at, e.id;
END $$;
REVOKE ALL ON FUNCTION public.list_active_access_grant_evidence(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_active_access_grant_evidence(uuid) TO validexia_app;
ALTER FUNCTION public.list_active_access_grant_evidence(uuid) OWNER TO validexia_access_owner;

-- Bulk vendor dependent-system records (V12 table): names a vendor recorded
-- as depending on it, NOT linked to internal-system ids. The dependency
-- projection surfaces these as an explicit gap instead of name-matching
-- them into relationships; one tenant-wide call avoids per-vendor queries.
CREATE FUNCTION public.list_all_vendor_dependent_systems(p_tenant_id uuid)
RETURNS TABLE (vendor_id uuid, name text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT s.vendor_id, s.name
    FROM public.vendor_dependent_systems s
    WHERE s.tenant_id = p_tenant_id
    ORDER BY s.vendor_id, s.name;
END $$;
REVOKE ALL ON FUNCTION public.list_all_vendor_dependent_systems(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_all_vendor_dependent_systems(uuid) TO validexia_app;
ALTER FUNCTION public.list_all_vendor_dependent_systems(uuid) OWNER TO validexia_vendors_owner;
