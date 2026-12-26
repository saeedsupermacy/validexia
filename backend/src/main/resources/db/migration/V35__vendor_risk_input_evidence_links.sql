-- V35: Risk input evidence binding (M3.30).
--
-- M3.28/M3.29 gave vendor risk inputs typed, attributable human judgments.
-- This migration binds one such assessment to one EXISTING evidence
-- citation (evidence_records, V13): which assessment is supported by which
-- document/page quotation, who attached it, when, and whether the link is
-- still active. It answers nothing else. A link does not establish that
-- the vendor is safe, the assessment is correct, the evidence is
-- sufficient, the issuer is trustworthy, or the document is current.
-- Evidence association is not evidence confidence; confidence, freshness,
-- and sufficiency are not implemented anywhere in this schema.
--
-- Citation verification stays in the application layer, reusing the
-- existing deterministic CitationVerifier against the stored page text
-- (the same verifier the assessments slice uses) inside the same
-- transaction as the link insert and the audit append. This migration
-- provides the tenant-scoped resolve read that feeds it: the stored
-- quotation, its hash, and the stored page text/hash are read from the
-- database, never supplied by the caller. The database independently
-- enforces tenant-safe references (composite FKs), the platform evidence
-- rules (Ready documents only; a document assigned to a vendor links only
-- to that vendor's records, as in V16/V21/V24), one active link per
-- (assessment, evidence) pair, and soft unlink with preserved history.
--
-- Ownership follows the V16/V21 parent-module convention: the link table
-- and its functions belong to validexia_vendors_owner (the assessment's
-- module). Cross-module SELECT grants below let that owner resolve the
-- evidence citation under each table's own FORCE RLS policy; they are
-- read-only and expose exactly the calling tenant's rows. The
-- application role receives EXECUTE on the functions only, never direct
-- table privileges.
--
-- evidence_records gains UNIQUE (tenant_id, id) so the link table can
-- hold a composite tenant-aware FK to it. This adds an index/constraint
-- only; no evidence row is rewritten, backfilled, or reinterpreted.
--
-- ROLLBACK: forward-only like every migration. Undoing after merge means
-- a new forward migration dropping the functions, the table, the grants,
-- and the unique constraint; that destroys recorded link history by
-- definition.

ALTER TABLE public.evidence_records
    ADD CONSTRAINT evidence_records_tenant_id_id_key UNIQUE (tenant_id, id);

CREATE TABLE public.vendor_risk_input_evidence_links (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    risk_input_assessment_id uuid NOT NULL,
    evidence_record_id uuid NOT NULL,
    linked_by_user_id uuid NOT NULL REFERENCES public.users(id),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    unlinked_by_user_id uuid REFERENCES public.users(id),
    unlinked_at timestamptz,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, risk_input_assessment_id)
        REFERENCES public.vendor_risk_input_assessments (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, evidence_record_id)
        REFERENCES public.evidence_records (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_vendor_risk_input_evidence_links_unlink_metadata
        CHECK ((unlinked_at IS NULL) = (unlinked_by_user_id IS NULL)),
    CONSTRAINT chk_vendor_risk_input_evidence_links_unlink_after_link
        CHECK (unlinked_at IS NULL OR unlinked_at >= created_at)
);

ALTER TABLE public.vendor_risk_input_evidence_links OWNER TO validexia_vendors_owner;

-- Cross-module reads for the owner role only (never the application
-- role): resolve the evidence citation, its document, and the stored
-- page text for citation verification. memberships SELECT was already
-- granted to this owner in V12.
GRANT SELECT ON public.evidence_records TO validexia_vendors_owner;
GRANT SELECT ON public.documents TO validexia_vendors_owner;
GRANT SELECT ON public.document_pages TO validexia_vendors_owner;

ALTER TABLE public.vendor_risk_input_evidence_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_risk_input_evidence_links FORCE ROW LEVEL SECURITY;

CREATE POLICY vendor_risk_input_evidence_links_owner_tenant
    ON public.vendor_risk_input_evidence_links
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- One active link per (assessment, evidence) pair; assessment and
-- evidence lookups (history included).
CREATE UNIQUE INDEX vendor_risk_input_evidence_links_active_link_key
    ON public.vendor_risk_input_evidence_links
        (tenant_id, risk_input_assessment_id, evidence_record_id)
    WHERE unlinked_at IS NULL;
CREATE INDEX vendor_risk_input_evidence_links_assessment_idx
    ON public.vendor_risk_input_evidence_links (tenant_id, risk_input_assessment_id);
CREATE INDEX vendor_risk_input_evidence_links_evidence_idx
    ON public.vendor_risk_input_evidence_links (tenant_id, evidence_record_id);

-- ---------------------------------------------------------------------------
-- Functions. All SECURITY DEFINER with pinned search_path, all fail-closed
-- on tenant context; mutations additionally bind the actor to the trusted
-- app.user_id context and require active tenant membership (V16/V24
-- pattern). Safe not-found: a foreign or nonexistent assessment/evidence
-- resolves to zero rows / NULL, never revealing another tenant's record.
-- ---------------------------------------------------------------------------

-- Resolve one evidence citation for verification: the stored quotation
-- and hash plus the stored page text and hash for the cited page number
-- (the durable citation anchor; page rows are replaced on re-extraction,
-- V13). Returns zero rows when the assessment is not in the tenant/vendor
-- or the evidence record is not in the tenant. Page fields are NULL when
-- the citation has no page number or no stored page matches it; the
-- application rejects those links rather than inventing a verification.
CREATE FUNCTION public.resolve_vendor_risk_input_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_assessment_id uuid,
    p_evidence_record_id uuid)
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
    FROM public.vendor_risk_input_assessments a
    JOIN public.evidence_records e
        ON e.tenant_id = p_tenant_id AND e.id = p_evidence_record_id
    JOIN public.documents d
        ON d.tenant_id = e.tenant_id AND d.id = e.document_id
    LEFT JOIN public.document_pages p
        ON p.tenant_id = e.tenant_id AND p.document_id = e.document_id
        AND p.page_number = e.page_number
    WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
      AND a.vendor_id = p_vendor_id;
END $$;
REVOKE ALL ON FUNCTION public.resolve_vendor_risk_input_evidence(uuid, uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_vendor_risk_input_evidence(uuid, uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.resolve_vendor_risk_input_evidence(uuid, uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Link a verified citation to an assessment. The application verifies
-- the quotation against the stored page text (CitationVerifier) in the
-- same transaction before calling this; the checks here re-enforce every
-- tenant/rule boundary independently. Returns NULL for safe not-found
-- (assessment or evidence outside the tenant/vendor).
CREATE FUNCTION public.link_vendor_risk_input_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_assessment_id uuid,
    p_evidence_record_id uuid, p_actor_id uuid)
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
    IF NOT EXISTS (SELECT 1 FROM public.vendor_risk_input_assessments a
                   WHERE a.id = p_assessment_id AND a.tenant_id = p_tenant_id
                     AND a.vendor_id = p_vendor_id) THEN
        RETURN NULL;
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
    IF EXISTS (SELECT 1 FROM public.vendor_risk_input_evidence_links l
               WHERE l.tenant_id = p_tenant_id
                 AND l.risk_input_assessment_id = p_assessment_id
                 AND l.evidence_record_id = p_evidence_record_id
                 AND l.unlinked_at IS NULL) THEN
        RAISE EXCEPTION 'evidence is already linked to this assessment';
    END IF;
    INSERT INTO public.vendor_risk_input_evidence_links (
        tenant_id, risk_input_assessment_id, evidence_record_id, linked_by_user_id)
    VALUES (p_tenant_id, p_assessment_id, p_evidence_record_id, v_actor)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.link_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.link_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Soft unlink: the association row is preserved with actor/timestamp;
-- the evidence record and document are never touched. Returns
-- 'UNLINKED', 'ALREADY_UNLINKED' (repeat unlink is rejected by the
-- application), or 'NOT_FOUND' (safe not-found for foreign/nonexistent).
CREATE FUNCTION public.unlink_vendor_risk_input_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_assessment_id uuid,
    p_link_id uuid, p_actor_id uuid)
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
    SELECT l.unlinked_at INTO v_unlinked_at
    FROM public.vendor_risk_input_evidence_links l
    JOIN public.vendor_risk_input_assessments a
        ON a.tenant_id = l.tenant_id AND a.id = l.risk_input_assessment_id
    WHERE l.id = p_link_id AND l.tenant_id = p_tenant_id
      AND l.risk_input_assessment_id = p_assessment_id
      AND a.vendor_id = p_vendor_id
    FOR UPDATE OF l;
    IF NOT FOUND THEN
        RETURN 'NOT_FOUND';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN 'ALREADY_UNLINKED';
    END IF;
    UPDATE public.vendor_risk_input_evidence_links l
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE l.id = p_link_id AND l.tenant_id = p_tenant_id;
    RETURN 'UNLINKED';
END $$;
REVOKE ALL ON FUNCTION public.unlink_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.unlink_vendor_risk_input_evidence(uuid, uuid, uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;

-- Link history for one assessment (active and unlinked; the application
-- filters to active by default). Metadata only: no storage keys, paths,
-- or document bytes ever leave through this read.
CREATE FUNCTION public.list_vendor_risk_input_evidence(
    p_tenant_id uuid, p_vendor_id uuid, p_assessment_id uuid)
RETURNS TABLE (
    id uuid, risk_input_assessment_id uuid, evidence_record_id uuid,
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
    SELECT l.id, l.risk_input_assessment_id, l.evidence_record_id,
           e.document_id, e.page_number, e.quote_text,
           l.linked_by_user_id, l.created_at,
           l.unlinked_by_user_id, l.unlinked_at
    FROM public.vendor_risk_input_evidence_links l
    JOIN public.vendor_risk_input_assessments a
        ON a.tenant_id = l.tenant_id AND a.id = l.risk_input_assessment_id
    JOIN public.evidence_records e
        ON e.tenant_id = l.tenant_id AND e.id = l.evidence_record_id
    WHERE l.tenant_id = p_tenant_id
      AND l.risk_input_assessment_id = p_assessment_id
      AND a.vendor_id = p_vendor_id
    ORDER BY l.created_at, l.id;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_risk_input_evidence(uuid, uuid, uuid)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_risk_input_evidence(uuid, uuid, uuid)
    TO validexia_app;
ALTER FUNCTION public.list_vendor_risk_input_evidence(uuid, uuid, uuid)
    OWNER TO validexia_vendors_owner;
