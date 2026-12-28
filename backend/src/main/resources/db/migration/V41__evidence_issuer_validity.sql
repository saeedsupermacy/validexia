-- V41: Evidence issuer and validity provenance (M3.45).
--
-- Documents/evidence citations previously carried no issuer, issued date, or
-- validity window, so expired evidence was unrepresentable. This slice adds
-- an append-only provenance record per document (evidence citations drawn
-- from a document inherit that document's provenance): issuer type/name (or
-- an explicit UNKNOWN), issued/valid-from/valid-until dates, scope and
-- limitations, an optional source reference, and recorder provenance. Any
-- active member records; an independent owner/admin may mark the metadata
-- REVIEWED. Review means only that a second person checked the recorded
-- metadata against the document as presented -- it never claims the issuer
-- is authentic, the document is genuine/sufficient, or any linked claim is
-- confirmed. Recording a new provenance supersedes the prior current record
-- atomically; history is immutable. Validity is derived from the dates:
-- CURRENT / EXPIRED / NOT_YET_VALID / UNKNOWN_VALIDITY. No confidence score.
--
-- TENANCY: existing documents owner, FORCE RLS tenant policy, SECURITY
-- DEFINER functions with pinned search_path, fail-closed tenant + actor
-- guards, PUBLIC revoked, app EXECUTE only, no direct table grants. Audit
-- rows are appended by the application in the same transaction.
--
-- ROLLBACK: forward-only. Undoing after merge means a new migration dropping
-- functions, trigger, then table. Lossless only with no data.

CREATE TABLE public.evidence_provenance_records (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    document_id uuid NOT NULL,
    issuer_type text NOT NULL CHECK (issuer_type IN
        ('INTERNAL', 'VENDOR', 'THIRD_PARTY_AUDITOR', 'REGULATOR', 'OTHER', 'UNKNOWN')),
    issuer_name text CHECK (issuer_name IS NULL
        OR (pg_catalog.btrim(issuer_name) <> '' AND pg_catalog.length(issuer_name) <= 300)),
    issued_on date,
    valid_from date,
    valid_until date,
    scope_limitations text NOT NULL
        CHECK (pg_catalog.btrim(scope_limitations) <> ''
               AND pg_catalog.length(scope_limitations) <= 2000),
    source_reference text CHECK (source_reference IS NULL
        OR (pg_catalog.btrim(source_reference) <> ''
            AND pg_catalog.length(source_reference) <= 500)),
    record_status text NOT NULL DEFAULT 'ACTIVE'
        CHECK (record_status IN ('ACTIVE', 'SUPERSEDED')),
    review_status text NOT NULL DEFAULT 'RECORDED'
        CHECK (review_status IN ('RECORDED', 'REVIEWED')),
    recorded_by_user_id uuid NOT NULL REFERENCES public.users(id),
    recorded_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    reviewed_by_user_id uuid REFERENCES public.users(id),
    reviewed_at timestamptz,
    review_note text CHECK (review_note IS NULL
        OR (pg_catalog.btrim(review_note) <> '' AND pg_catalog.length(review_note) <= 2000)),
    supersedes_id uuid,
    superseded_at timestamptz,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, document_id)
        REFERENCES public.documents (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, supersedes_id)
        REFERENCES public.evidence_provenance_records (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_evidence_provenance_issuer CHECK (
        (issuer_type = 'UNKNOWN' AND issuer_name IS NULL)
        OR (issuer_type <> 'UNKNOWN' AND issuer_name IS NOT NULL)),
    CONSTRAINT chk_evidence_provenance_dates CHECK (
        (valid_from IS NULL OR valid_until IS NULL OR valid_from <= valid_until)
        AND (issued_on IS NULL OR valid_until IS NULL OR issued_on <= valid_until)),
    CONSTRAINT chk_evidence_provenance_review CHECK (
        (review_status = 'RECORDED' AND reviewed_by_user_id IS NULL
            AND reviewed_at IS NULL AND review_note IS NULL)
        OR (review_status = 'REVIEWED' AND reviewed_by_user_id IS NOT NULL
            AND reviewed_at IS NOT NULL AND review_note IS NOT NULL
            AND reviewed_by_user_id <> recorded_by_user_id)),
    CONSTRAINT chk_evidence_provenance_supersede CHECK (
        (record_status = 'ACTIVE' AND superseded_at IS NULL)
        OR (record_status = 'SUPERSEDED' AND superseded_at IS NOT NULL)),
    CONSTRAINT chk_evidence_provenance_no_self_supersede CHECK (supersedes_id IS DISTINCT FROM id)
);
CREATE UNIQUE INDEX evidence_provenance_one_active_key
    ON public.evidence_provenance_records (tenant_id, document_id)
    WHERE record_status = 'ACTIVE';
CREATE INDEX evidence_provenance_document_idx
    ON public.evidence_provenance_records (tenant_id, document_id, recorded_at DESC);
CREATE INDEX evidence_provenance_valid_until_idx
    ON public.evidence_provenance_records (tenant_id, valid_until)
    WHERE record_status = 'ACTIVE';

ALTER TABLE public.evidence_provenance_records OWNER TO validexia_documents_owner;

ALTER TABLE public.evidence_provenance_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.evidence_provenance_records FORCE ROW LEVEL SECURITY;
CREATE POLICY evidence_provenance_records_owner_tenant ON public.evidence_provenance_records
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Immutable history guard: core fields never change, deletes refused, only
-- ACTIVE -> SUPERSEDED and RECORDED -> REVIEWED (while ACTIVE) transitions.
CREATE FUNCTION public.evidence_provenance_guard()
RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'evidence provenance history is immutable' USING ERRCODE = '42501';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
       OR NEW.document_id IS DISTINCT FROM OLD.document_id
       OR NEW.issuer_type IS DISTINCT FROM OLD.issuer_type
       OR NEW.issuer_name IS DISTINCT FROM OLD.issuer_name
       OR NEW.issued_on IS DISTINCT FROM OLD.issued_on
       OR NEW.valid_from IS DISTINCT FROM OLD.valid_from
       OR NEW.valid_until IS DISTINCT FROM OLD.valid_until
       OR NEW.scope_limitations IS DISTINCT FROM OLD.scope_limitations
       OR NEW.source_reference IS DISTINCT FROM OLD.source_reference
       OR NEW.recorded_by_user_id IS DISTINCT FROM OLD.recorded_by_user_id
       OR NEW.recorded_at IS DISTINCT FROM OLD.recorded_at
       OR NEW.supersedes_id IS DISTINCT FROM OLD.supersedes_id THEN
        RAISE EXCEPTION 'evidence provenance core fields are immutable' USING ERRCODE = '42501';
    END IF;
    IF OLD.record_status = 'ACTIVE' AND NEW.record_status = 'SUPERSEDED'
       AND NEW.review_status IS NOT DISTINCT FROM OLD.review_status
       AND NEW.reviewed_by_user_id IS NOT DISTINCT FROM OLD.reviewed_by_user_id
       AND NEW.reviewed_at IS NOT DISTINCT FROM OLD.reviewed_at
       AND NEW.review_note IS NOT DISTINCT FROM OLD.review_note THEN
        RETURN NEW;
    END IF;
    IF OLD.record_status = 'ACTIVE' AND NEW.record_status = 'ACTIVE'
       AND OLD.review_status = 'RECORDED' AND NEW.review_status = 'REVIEWED'
       AND NEW.superseded_at IS NOT DISTINCT FROM OLD.superseded_at THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid evidence provenance transition' USING ERRCODE = '42501';
END $$;
REVOKE ALL ON FUNCTION public.evidence_provenance_guard() FROM PUBLIC;
ALTER FUNCTION public.evidence_provenance_guard() OWNER TO validexia_documents_owner;
CREATE TRIGGER evidence_provenance_guard_trigger
    BEFORE UPDATE OR DELETE ON public.evidence_provenance_records
    FOR EACH ROW EXECUTE FUNCTION public.evidence_provenance_guard();

-- Shared row shape with derived validity. A validity-status filter implies
-- current (ACTIVE) records only, so expiry surfacing never reports stale
-- superseded history. p_document_id non-null requires the document in-tenant.
CREATE FUNCTION public.list_evidence_provenance(
    p_tenant_id uuid, p_actor_id uuid, p_document_id uuid, p_validity_status text)
RETURNS TABLE (
    id uuid, tenant_id uuid, document_id uuid, document_file_name text,
    issuer_type text, issuer_name text, issued_on date, valid_from date,
    valid_until date, validity_status text, scope_limitations text,
    source_reference text, record_status text, review_status text,
    recorded_by_user_id uuid, recorded_at timestamptz,
    reviewed_by_user_id uuid, reviewed_at timestamptz, review_note text,
    supersedes_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF p_validity_status IS NOT NULL AND p_validity_status NOT IN
        ('CURRENT', 'EXPIRED', 'NOT_YET_VALID', 'UNKNOWN_VALIDITY') THEN
        RAISE EXCEPTION 'unknown validity status' USING ERRCODE = '22023';
    END IF;
    IF p_document_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.documents d
        WHERE d.id = p_document_id AND d.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'document not found in tenant' USING ERRCODE = 'P0002';
    END IF;
    RETURN QUERY
    SELECT r.id, r.tenant_id, r.document_id, d.file_name,
           r.issuer_type, r.issuer_name, r.issued_on, r.valid_from, r.valid_until,
           CASE WHEN r.valid_from IS NOT NULL AND r.valid_from > CURRENT_DATE
                    THEN 'NOT_YET_VALID'
                WHEN r.valid_until IS NOT NULL AND r.valid_until < CURRENT_DATE
                    THEN 'EXPIRED'
                WHEN r.valid_from IS NULL AND r.valid_until IS NULL
                    THEN 'UNKNOWN_VALIDITY'
                ELSE 'CURRENT' END,
           r.scope_limitations, r.source_reference, r.record_status, r.review_status,
           r.recorded_by_user_id, r.recorded_at,
           r.reviewed_by_user_id, r.reviewed_at, r.review_note, r.supersedes_id
    FROM public.evidence_provenance_records r
    JOIN public.documents d ON d.tenant_id = r.tenant_id AND d.id = r.document_id
    WHERE r.tenant_id = p_tenant_id
      AND (p_document_id IS NULL OR r.document_id = p_document_id)
      AND (p_validity_status IS NULL
           OR (r.record_status = 'ACTIVE'
               AND (CASE WHEN r.valid_from IS NOT NULL AND r.valid_from > CURRENT_DATE
                             THEN 'NOT_YET_VALID'
                         WHEN r.valid_until IS NOT NULL AND r.valid_until < CURRENT_DATE
                             THEN 'EXPIRED'
                         WHEN r.valid_from IS NULL AND r.valid_until IS NULL
                             THEN 'UNKNOWN_VALIDITY'
                         ELSE 'CURRENT' END) = p_validity_status))
    ORDER BY r.recorded_at DESC, r.id;
END $$;
REVOKE ALL ON FUNCTION public.list_evidence_provenance(uuid, uuid, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_evidence_provenance(uuid, uuid, uuid, text) TO validexia_app;
ALTER FUNCTION public.list_evidence_provenance(uuid, uuid, uuid, text)
    OWNER TO validexia_documents_owner;

-- Record new provenance, superseding the current record atomically under a
-- per-document advisory lock. Returns the new id; the superseded id (if any)
-- is readable from the new row's supersedes_id.
CREATE FUNCTION public.record_evidence_provenance(
    p_tenant_id uuid, p_document_id uuid, p_issuer_type text, p_issuer_name text,
    p_issued_on date, p_valid_from date, p_valid_until date,
    p_scope_limitations text, p_source_reference text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_prior_id uuid;
    v_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id
                     AND m.status = 'active') THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF p_issuer_type IS NULL OR p_issuer_type NOT IN
        ('INTERNAL', 'VENDOR', 'THIRD_PARTY_AUDITOR', 'REGULATOR', 'OTHER', 'UNKNOWN') THEN
        RAISE EXCEPTION 'unknown issuer type' USING ERRCODE = '22023';
    END IF;
    IF p_issuer_type = 'UNKNOWN' AND p_issuer_name IS NOT NULL
       AND pg_catalog.btrim(p_issuer_name) <> '' THEN
        RAISE EXCEPTION 'issuer name must be empty when issuer type is UNKNOWN'
            USING ERRCODE = '22023';
    END IF;
    IF p_issuer_type <> 'UNKNOWN'
       AND (p_issuer_name IS NULL OR pg_catalog.btrim(p_issuer_name) = '') THEN
        RAISE EXCEPTION 'issuer name is required unless issuer type is UNKNOWN'
            USING ERRCODE = '22023';
    END IF;
    IF p_scope_limitations IS NULL OR pg_catalog.btrim(p_scope_limitations) = '' THEN
        RAISE EXCEPTION 'scope and limitations are required' USING ERRCODE = '22023';
    END IF;
    IF p_valid_from IS NOT NULL AND p_valid_until IS NOT NULL
       AND p_valid_from > p_valid_until THEN
        RAISE EXCEPTION 'valid from must not be after valid until' USING ERRCODE = '22023';
    END IF;
    IF p_issued_on IS NOT NULL AND p_valid_until IS NOT NULL
       AND p_issued_on > p_valid_until THEN
        RAISE EXCEPTION 'issued date must not be after valid until' USING ERRCODE = '22023';
    END IF;
    IF (p_issued_on IS NOT NULL AND (p_issued_on < DATE '1900-01-01'
            OR p_issued_on > CURRENT_DATE + INTERVAL '10 years'))
       OR (p_valid_from IS NOT NULL AND (p_valid_from < DATE '1900-01-01'
            OR p_valid_from > CURRENT_DATE + INTERVAL '50 years'))
       OR (p_valid_until IS NOT NULL AND (p_valid_until < DATE '1900-01-01'
            OR p_valid_until > CURRENT_DATE + INTERVAL '50 years')) THEN
        RAISE EXCEPTION 'provenance dates are out of bounds' USING ERRCODE = '22023';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtext(p_tenant_id::text || ':evidence-provenance:' || p_document_id::text));
    IF NOT EXISTS (SELECT 1 FROM public.documents d
                   WHERE d.id = p_document_id AND d.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'document not found in tenant' USING ERRCODE = 'P0002';
    END IF;
    SELECT r.id INTO v_prior_id FROM public.evidence_provenance_records r
    WHERE r.tenant_id = p_tenant_id AND r.document_id = p_document_id
      AND r.record_status = 'ACTIVE'
    FOR UPDATE;
    IF v_prior_id IS NOT NULL THEN
        UPDATE public.evidence_provenance_records
        SET record_status = 'SUPERSEDED', superseded_at = pg_catalog.now()
        WHERE id = v_prior_id AND tenant_id = p_tenant_id;
    END IF;
    INSERT INTO public.evidence_provenance_records (
        tenant_id, document_id, issuer_type, issuer_name, issued_on, valid_from,
        valid_until, scope_limitations, source_reference, recorded_by_user_id,
        supersedes_id)
    VALUES (
        p_tenant_id, p_document_id, p_issuer_type,
        CASE WHEN p_issuer_type = 'UNKNOWN' THEN NULL
             ELSE pg_catalog.btrim(p_issuer_name) END,
        p_issued_on, p_valid_from, p_valid_until,
        pg_catalog.btrim(p_scope_limitations),
        NULLIF(pg_catalog.btrim(COALESCE(p_source_reference, '')), ''),
        p_actor_id, v_prior_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.record_evidence_provenance(
    uuid, uuid, text, text, date, date, date, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_evidence_provenance(
    uuid, uuid, text, text, date, date, date, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.record_evidence_provenance(
    uuid, uuid, text, text, date, date, date, text, text, uuid)
    OWNER TO validexia_documents_owner;

-- Independent manager review of the recorded metadata. Review never claims
-- authenticity, genuineness, sufficiency, or confirmation of any claim.
CREATE FUNCTION public.review_evidence_provenance(
    p_tenant_id uuid, p_provenance_id uuid, p_note text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.evidence_provenance_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid')
        OR p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant' USING ERRCODE = '42501';
    END IF;
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'reviewing evidence provenance requires an owner or admin role'
            USING ERRCODE = '42501';
    END IF;
    IF p_note IS NULL OR pg_catalog.btrim(p_note) = '' THEN
        RAISE EXCEPTION 'a review note is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record FROM public.evidence_provenance_records r
    WHERE r.id = p_provenance_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'evidence provenance not found in tenant' USING ERRCODE = 'P0002';
    END IF;
    IF p_actor_id = v_record.recorded_by_user_id THEN
        RAISE EXCEPTION 'self-review is not allowed: the recorder cannot review this provenance'
            USING ERRCODE = '42501';
    END IF;
    IF v_record.record_status <> 'ACTIVE' OR v_record.review_status <> 'RECORDED' THEN
        RAISE EXCEPTION 'only the current unreviewed provenance record can be reviewed'
            USING ERRCODE = '23505';
    END IF;
    UPDATE public.evidence_provenance_records
    SET review_status = 'REVIEWED',
        reviewed_by_user_id = p_actor_id,
        reviewed_at = pg_catalog.now(),
        review_note = pg_catalog.btrim(p_note)
    WHERE id = p_provenance_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.review_evidence_provenance(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.review_evidence_provenance(uuid, uuid, text, uuid)
    TO validexia_app;
ALTER FUNCTION public.review_evidence_provenance(uuid, uuid, text, uuid)
    OWNER TO validexia_documents_owner;
