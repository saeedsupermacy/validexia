-- V24: Document evidence links + bounded document list (M3.12).
--
-- WHY THIS MIGRATION EXISTS: before M3.12 a document could only point at one
-- vendor (documents.vendor_id, V13/V14) or be cited from evidence_records.
-- There was no way to attach a document as evidence to an arrangement, an
-- assessment, or a fourth party, and no multi-target link for vendors. The
-- existing link tables (access_grant_evidence V16, vendor/arrangement
-- fourth-party evidence V21) each bind documents to ONE parent type owned by
-- another module; reusing them for these four targets would need four more
-- tables in four modules. This migration adds ONE documents-owned link table
-- following exactly their pattern instead: tenant-composite FK to documents,
-- soft unlink with actor/timestamp, one ACTIVE link per (document, target),
-- SECURITY DEFINER functions with the fail-closed tenant guard and the
-- actor-binding + active-membership checks, FORCE RLS, no direct grants to
-- the application role, and no audit rows here (the application appends the
-- audit event in the same transaction, as in V16/V21).
--
-- SEMANTICS: a link records that a document is evidence FOR a record. It
-- never confirms, approves, or changes the target's status, materiality, or
-- risk, and unlinking preserves the document, its bytes, and every other
-- link. Target existence and tenant are validated inside the link function
-- per target type (the target tables are owned by other modules, so a
-- polymorphic FK is impossible; the cross-module SELECT grants below let the
-- documents owner verify targets under each table's own FORCE RLS policy).
-- A document assigned to a vendor may only link to that vendor's records
-- (vendor / arrangement / assessment), matching the V16/V21 evidence rule;
-- fourth parties have no single vendor, so no vendor check applies there.
-- Only Ready documents link, matching V16/V21.
--
-- The bounded list function replaces unbounded list reads for the Documents
-- workspace: filename/media/uploader/date/target filters and limit/offset
-- are applied tenant-scoped in the database, with the filtered total on each
-- row. A VENDOR target filter also matches the legacy documents.vendor_id
-- assignment, so pre-V24 vendor documents stay visible as that vendor's
-- evidence. list_documents (V13) is left untouched for existing callers.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, then the
-- table, then the cross-module grants. That is lossless only while no link
-- rows exist.

CREATE TABLE public.document_evidence_links (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    document_id uuid NOT NULL,
    target_type text NOT NULL
        CHECK (target_type IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY')),
    target_id uuid NOT NULL,
    linked_by_user_id uuid NOT NULL REFERENCES public.users(id),
    unlinked_by_user_id uuid REFERENCES public.users(id),
    unlinked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    FOREIGN KEY (tenant_id, document_id) REFERENCES public.documents (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_document_evidence_links_unlink_metadata
        CHECK ((unlinked_at IS NULL) = (unlinked_by_user_id IS NULL)),
    CONSTRAINT chk_document_evidence_links_unlink_after_link
        CHECK (unlinked_at IS NULL OR unlinked_at >= created_at)
);

ALTER TABLE public.document_evidence_links OWNER TO validexia_documents_owner;

-- Cross-module reads for the owner role only (never the application role):
-- memberships for the actor checks; the four target tables for existence,
-- tenant, and vendor-consistency validation. Each sits under its own FORCE
-- RLS tenant policy, so inside a transaction with app.tenant_id set these
-- expose exactly the calling tenant's rows.
GRANT SELECT ON public.memberships TO validexia_documents_owner;
GRANT SELECT ON public.vendors TO validexia_documents_owner;
GRANT SELECT ON public.third_party_arrangements TO validexia_documents_owner;
GRANT SELECT ON public.assessments TO validexia_documents_owner;
GRANT SELECT ON public.fourth_parties TO validexia_documents_owner;

ALTER TABLE public.document_evidence_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.document_evidence_links FORCE ROW LEVEL SECURITY;

CREATE POLICY document_evidence_links_owner_tenant ON public.document_evidence_links
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- One active link per (document, target); target and document lookups.
CREATE UNIQUE INDEX document_evidence_links_active_link_key
    ON public.document_evidence_links (tenant_id, document_id, target_type, target_id)
    WHERE unlinked_at IS NULL;
CREATE INDEX document_evidence_links_target_idx
    ON public.document_evidence_links (tenant_id, target_type, target_id)
    WHERE unlinked_at IS NULL;
CREATE INDEX document_evidence_links_document_idx
    ON public.document_evidence_links (tenant_id, document_id);

-- ---------------------------------------------------------------------------
-- Functions. All SECURITY DEFINER with pinned search_path, all fail-closed.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.link_document_evidence(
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
       OR p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY') THEN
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
    -- Target existence + tenant, per type; v_target_vendor carries the vendor
    -- the target belongs to (NULL for fourth parties, which have none).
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
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) OWNER TO validexia_documents_owner;

CREATE FUNCTION public.unlink_document_evidence(
    p_tenant_id uuid, p_link_id uuid, p_actor_id uuid)
RETURNS boolean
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
    SELECT e.unlinked_at INTO v_unlinked_at
    FROM public.document_evidence_links e
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'evidence link not found in tenant';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN false;
    END IF;
    UPDATE public.document_evidence_links e
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) OWNER TO validexia_documents_owner;

CREATE FUNCTION public.list_document_evidence_links(p_tenant_id uuid, p_document_id uuid)
RETURNS TABLE (
    id uuid, document_id uuid, target_type text, target_id uuid,
    linked_by_user_id uuid, created_at timestamptz,
    unlinked_by_user_id uuid, unlinked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.document_id, e.target_type, e.target_id, e.linked_by_user_id,
           e.created_at, e.unlinked_by_user_id, e.unlinked_at
    FROM public.document_evidence_links e
    WHERE e.tenant_id = p_tenant_id AND e.document_id = p_document_id
    ORDER BY e.created_at, e.id;
END $$;
REVOKE ALL ON FUNCTION public.list_document_evidence_links(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_document_evidence_links(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_document_evidence_links(uuid, uuid) OWNER TO validexia_documents_owner;

-- Bounded, filtered list. NULL filter = no filter. Limit is clamped to
-- 1..100 and offset to >= 0 here as well as in the controller, so a direct
-- function call cannot request an unbounded read. total_count is the
-- filtered total (window count), identical on every returned row.
CREATE FUNCTION public.list_documents_page(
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
       AND p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY') THEN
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
