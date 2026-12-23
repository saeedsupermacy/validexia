-- V21: Fourth-party relationship intelligence (M3.7).
--
-- Three separate claims, three separate records: a fourth-party
-- organization exists (fourth_parties); a vendor has a relationship with
-- it (vendor_fourth_parties); that relationship is relevant to a
-- particular arrangement (arrangement_fourth_parties). Confirming one
-- claim never confirms another. Every relationship/association is born
-- UNVERIFIED — including vendor-provided lists and promotions of legacy
-- dependent-system names — and confirmation requires an owner/admin who
-- is NOT the proposer, plus a mandatory verification note (evidence is
-- optional and linking it never confirms anything). REVOKED/ENDED are
-- terminal with a required reason; history is preserved, nothing is
-- deleted. A material change to a CONFIRMED record returns it to
-- UNVERIFIED; the prior verification survives in the audit log.
--
-- vendor_dependent_systems (V12) is untouched legacy: a name a customer
-- typed, not a confirmed fourth-party record. Promotion is an explicit
-- human action (promote_dependent_system) that creates an UNVERIFIED
-- relationship with the legacy row id as provenance; the original row is
-- never modified, matched, or auto-linked to arrangements/evidence.
-- source_dependent_system_id deliberately carries NO foreign key: the
-- legacy replace-as-set PUT deletes and re-adds rows, and an FK would
-- break that unchanged write path. The id is provenance, not a live link.
--
-- Tenant isolation copies the platform pattern (V5/V6/V12/V16/V18): a
-- NOLOGIN owner role holds the tables; the application role has NO direct
-- table access — SECURITY DEFINER functions only, pinned search_path,
-- fail-closed tenant guard, actor bound to app.user_id with an
-- active-membership check on every mutation, owner/admin gate inside the
-- confirm functions. FORCE ROW LEVEL SECURITY with tenant policies.
-- Composite FKs keep every link inside one tenant; the arrangement
-- association additionally enforces vendor consistency in its create
-- function (arrangement.vendor must equal relationship.vendor).
--
-- ROLLBACK: forward-only. Undoing means a NEW forward migration dropping
-- the functions, then the tables, then the role; lossless only while no
-- fourth-party rows exist.

DO $$
BEGIN
    CREATE ROLE validexia_fourth_parties_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

CREATE TABLE public.fourth_parties (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    name text NOT NULL,
    party_type text NOT NULL,
    description text,
    status text NOT NULL DEFAULT 'UNVERIFIED',
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    verified_by_user_id uuid REFERENCES public.users(id),
    verified_at timestamptz,
    verification_note text,
    ended_by_user_id uuid REFERENCES public.users(id),
    ended_at timestamptz,
    end_reason text,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    CONSTRAINT chk_fourth_parties_status
        CHECK (status IN ('UNVERIFIED', 'CONFIRMED', 'REVOKED', 'ENDED')),
    CONSTRAINT chk_fourth_parties_verification_metadata
        CHECK ((status = 'CONFIRMED' AND verified_by_user_id IS NOT NULL AND verified_at IS NOT NULL
                AND verification_note IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(verification_note)) > 0
                AND verified_by_user_id <> created_by_user_id)
            OR (status <> 'CONFIRMED')),
    CONSTRAINT chk_fourth_parties_ended_metadata
        CHECK ((status IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NOT NULL
                AND ended_at IS NOT NULL AND end_reason IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(end_reason)) > 0)
            OR (status NOT IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NULL
                AND ended_at IS NULL AND end_reason IS NULL)),
    CONSTRAINT chk_fourth_parties_name_nonempty
        CHECK (pg_catalog.char_length(pg_catalog.btrim(name)) > 0),
    CONSTRAINT chk_fourth_parties_party_type
        CHECK (party_type IN ('SUBPROCESSOR', 'DATA_PROCESSOR', 'CLOUD_INFRASTRUCTURE_PROVIDER',
            'SAAS_TECHNOLOGY_PROVIDER', 'PROFESSIONAL_SERVICES_PROVIDER', 'OTHER')),
    CONSTRAINT chk_fourth_parties_other_description
        CHECK (party_type <> 'OTHER'
            OR (description IS NOT NULL AND pg_catalog.char_length(pg_catalog.btrim(description)) > 0)),
    CONSTRAINT chk_fourth_parties_updated_after_created
        CHECK (updated_at >= created_at)
);

CREATE TABLE public.vendor_fourth_parties (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    fourth_party_id uuid NOT NULL,
    relationship_type text NOT NULL,
    relationship_explanation text,
    data_handled text,
    residency text,
    status text NOT NULL DEFAULT 'UNVERIFIED',
    source_kind text NOT NULL,
    source_reference text,
    source_dependent_system_id uuid,
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    verified_by_user_id uuid REFERENCES public.users(id),
    verified_at timestamptz,
    verification_note text,
    ended_by_user_id uuid REFERENCES public.users(id),
    ended_at timestamptz,
    end_reason text,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES public.vendors (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, fourth_party_id) REFERENCES public.fourth_parties (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_vendor_fourth_parties_relationship_type
        CHECK (relationship_type IN ('SUBCONTRACTOR', 'SUBPROCESSOR', 'SERVICE_PROVIDER',
            'TECHNOLOGY_PROVIDER', 'INFRASTRUCTURE_PROVIDER', 'OTHER')),
    CONSTRAINT chk_vendor_fourth_parties_other_explanation
        CHECK (relationship_type <> 'OTHER'
            OR (relationship_explanation IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(relationship_explanation)) > 0)),
    CONSTRAINT chk_vendor_fourth_parties_status
        CHECK (status IN ('UNVERIFIED', 'CONFIRMED', 'REVOKED', 'ENDED')),
    CONSTRAINT chk_vendor_fourth_parties_source_kind
        CHECK (source_kind IN ('CUSTOMER_ENTERED', 'VENDOR_DEPENDENT_SYSTEM_PROMOTION',
            'VENDOR_PROVIDED', 'DOCUMENT_EXTRACTED', 'EXTERNAL_INGESTION', 'UNKNOWN')),
    CONSTRAINT chk_vendor_fourth_parties_promotion_source
        CHECK ((source_kind = 'VENDOR_DEPENDENT_SYSTEM_PROMOTION')
            = (source_dependent_system_id IS NOT NULL)),
    CONSTRAINT chk_vendor_fourth_parties_verification_metadata
        CHECK ((status = 'CONFIRMED' AND verified_by_user_id IS NOT NULL AND verified_at IS NOT NULL
                AND verification_note IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(verification_note)) > 0
                AND verified_by_user_id <> created_by_user_id)
            OR (status <> 'CONFIRMED')),
    CONSTRAINT chk_vendor_fourth_parties_ended_metadata
        CHECK ((status IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NOT NULL
                AND ended_at IS NOT NULL AND end_reason IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(end_reason)) > 0)
            OR (status NOT IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NULL
                AND ended_at IS NULL AND end_reason IS NULL)),
    CONSTRAINT chk_vendor_fourth_parties_updated_after_created
        CHECK (updated_at >= created_at)
);

CREATE TABLE public.arrangement_fourth_parties (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_fourth_party_id uuid NOT NULL,
    arrangement_id uuid NOT NULL,
    status text NOT NULL DEFAULT 'UNVERIFIED',
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    verified_by_user_id uuid REFERENCES public.users(id),
    verified_at timestamptz,
    verification_note text,
    ended_by_user_id uuid REFERENCES public.users(id),
    ended_at timestamptz,
    end_reason text,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_fourth_party_id)
        REFERENCES public.vendor_fourth_parties (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, arrangement_id)
        REFERENCES public.third_party_arrangements (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_arrangement_fourth_parties_status
        CHECK (status IN ('UNVERIFIED', 'CONFIRMED', 'REVOKED', 'ENDED')),
    CONSTRAINT chk_arrangement_fourth_parties_verification_metadata
        CHECK ((status = 'CONFIRMED' AND verified_by_user_id IS NOT NULL AND verified_at IS NOT NULL
                AND verification_note IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(verification_note)) > 0
                AND verified_by_user_id <> created_by_user_id)
            OR (status <> 'CONFIRMED')),
    CONSTRAINT chk_arrangement_fourth_parties_ended_metadata
        CHECK ((status IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NOT NULL
                AND ended_at IS NOT NULL AND end_reason IS NOT NULL
                AND pg_catalog.char_length(pg_catalog.btrim(end_reason)) > 0)
            OR (status NOT IN ('REVOKED', 'ENDED') AND ended_by_user_id IS NULL
                AND ended_at IS NULL AND end_reason IS NULL)),
    CONSTRAINT chk_arrangement_fourth_parties_updated_after_created
        CHECK (updated_at >= created_at)
);

CREATE TABLE public.vendor_fourth_party_evidence (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    parent_id uuid NOT NULL,
    document_id uuid NOT NULL,
    linked_by_user_id uuid NOT NULL REFERENCES public.users(id),
    unlinked_by_user_id uuid REFERENCES public.users(id),
    unlinked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES public.vendor_fourth_parties (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, document_id) REFERENCES public.documents (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_vendor_fourth_party_evidence_unlink_metadata
        CHECK ((unlinked_at IS NULL) = (unlinked_by_user_id IS NULL)),
    CONSTRAINT chk_vendor_fourth_party_evidence_unlink_after_link
        CHECK (unlinked_at IS NULL OR unlinked_at >= created_at)
);

CREATE TABLE public.arrangement_fourth_party_evidence (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    parent_id uuid NOT NULL,
    document_id uuid NOT NULL,
    linked_by_user_id uuid NOT NULL REFERENCES public.users(id),
    unlinked_by_user_id uuid REFERENCES public.users(id),
    unlinked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES public.arrangement_fourth_parties (tenant_id, id)
        ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, document_id) REFERENCES public.documents (tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_arrangement_fourth_party_evidence_unlink_metadata
        CHECK ((unlinked_at IS NULL) = (unlinked_by_user_id IS NULL)),
    CONSTRAINT chk_arrangement_fourth_party_evidence_unlink_after_link
        CHECK (unlinked_at IS NULL OR unlinked_at >= created_at)
);

ALTER TABLE public.fourth_parties OWNER TO validexia_fourth_parties_owner;
ALTER TABLE public.vendor_fourth_parties OWNER TO validexia_fourth_parties_owner;
ALTER TABLE public.arrangement_fourth_parties OWNER TO validexia_fourth_parties_owner;
ALTER TABLE public.vendor_fourth_party_evidence OWNER TO validexia_fourth_parties_owner;
ALTER TABLE public.arrangement_fourth_party_evidence OWNER TO validexia_fourth_parties_owner;

-- Cross-module reads for the owner role only (never the application
-- role): memberships for actor/role checks; vendors + arrangements for
-- name/materiality joins and the vendor-consistency check; documents for
-- the evidence rule; vendor_dependent_systems for promotion. Each sits
-- under its own FORCE RLS tenant policy, so inside a transaction with
-- app.tenant_id set these expose exactly the calling tenant's rows.
GRANT SELECT ON public.memberships TO validexia_fourth_parties_owner;
GRANT SELECT ON public.vendors TO validexia_fourth_parties_owner;
GRANT SELECT ON public.third_party_arrangements TO validexia_fourth_parties_owner;
GRANT SELECT ON public.documents TO validexia_fourth_parties_owner;
GRANT SELECT ON public.vendor_dependent_systems TO validexia_fourth_parties_owner;

ALTER TABLE public.fourth_parties ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.fourth_parties FORCE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_fourth_parties ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_fourth_parties FORCE ROW LEVEL SECURITY;
ALTER TABLE public.arrangement_fourth_parties ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.arrangement_fourth_parties FORCE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_fourth_party_evidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.vendor_fourth_party_evidence FORCE ROW LEVEL SECURITY;
ALTER TABLE public.arrangement_fourth_party_evidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.arrangement_fourth_party_evidence FORCE ROW LEVEL SECURITY;

CREATE POLICY fourth_parties_owner_tenant ON public.fourth_parties
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
CREATE POLICY vendor_fourth_parties_owner_tenant ON public.vendor_fourth_parties
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
CREATE POLICY arrangement_fourth_parties_owner_tenant ON public.arrangement_fourth_parties
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
CREATE POLICY vendor_fourth_party_evidence_owner_tenant ON public.vendor_fourth_party_evidence
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
CREATE POLICY arrangement_fourth_party_evidence_owner_tenant ON public.arrangement_fourth_party_evidence
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE INDEX vendor_fourth_parties_vendor_idx
    ON public.vendor_fourth_parties (tenant_id, vendor_id);
CREATE INDEX vendor_fourth_parties_fourth_party_idx
    ON public.vendor_fourth_parties (tenant_id, fourth_party_id);
-- One live promotion per legacy dependent-system row (idempotency backstop;
-- a revoked/ended promotion may be promoted again as a new claim).
CREATE UNIQUE INDEX vendor_fourth_parties_live_promotion_key
    ON public.vendor_fourth_parties (tenant_id, source_dependent_system_id)
    WHERE source_dependent_system_id IS NOT NULL AND status IN ('UNVERIFIED', 'CONFIRMED');
CREATE INDEX arrangement_fourth_parties_arrangement_idx
    ON public.arrangement_fourth_parties (tenant_id, arrangement_id);
CREATE INDEX arrangement_fourth_parties_relationship_idx
    ON public.arrangement_fourth_parties (tenant_id, vendor_fourth_party_id);
-- One live association per (relationship, arrangement) pair.
CREATE UNIQUE INDEX arrangement_fourth_parties_live_pair_key
    ON public.arrangement_fourth_parties (tenant_id, vendor_fourth_party_id, arrangement_id)
    WHERE status IN ('UNVERIFIED', 'CONFIRMED');
CREATE UNIQUE INDEX vendor_fourth_party_evidence_active_link_key
    ON public.vendor_fourth_party_evidence (tenant_id, parent_id, document_id)
    WHERE unlinked_at IS NULL;
CREATE UNIQUE INDEX arrangement_fourth_party_evidence_active_link_key
    ON public.arrangement_fourth_party_evidence (tenant_id, parent_id, document_id)
    WHERE unlinked_at IS NULL;

-- ---------------------------------------------------------------------------
-- Functions. All SECURITY DEFINER with pinned search_path, all fail-closed.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.create_fourth_party(p_tenant_id uuid, p_name text, p_party_type text, p_description text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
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
    INSERT INTO public.fourth_parties (tenant_id, name, party_type, description, created_by_user_id)
    VALUES (p_tenant_id, p_name, p_party_type, p_description, v_actor)
    RETURNING id INTO v_actor;
    RETURN v_actor;
END $$;
REVOKE ALL ON FUNCTION public.create_fourth_party(uuid, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_fourth_party(uuid, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.create_fourth_party(uuid, text, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.update_fourth_party(p_tenant_id uuid, p_fourth_party_id uuid, p_name text, p_party_type text, p_description text, p_actor_id uuid)
RETURNS TABLE (kind text, id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_old_name text;
    v_old_type text;
    v_old_status text;
    v_old_verified_by uuid;
    v_old_verified_at timestamptz;
    v_old_note text;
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
    SELECT f.name, f.party_type, f.status, f.verified_by_user_id, f.verified_at,
           f.verification_note
    INTO v_old_name, v_old_type, v_old_status, v_old_verified_by, v_old_verified_at, v_old_note
    FROM public.fourth_parties f
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'fourth party not found in tenant';
    END IF;
    IF v_old_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'record is terminal';
    END IF;
    UPDATE public.fourth_parties f
    SET name = p_name, party_type = p_party_type, description = p_description,
        status = CASE WHEN v_old_status = 'CONFIRMED'
                        AND (v_old_name IS DISTINCT FROM p_name
                             OR v_old_type IS DISTINCT FROM p_party_type)
                      THEN 'UNVERIFIED' ELSE f.status END,
        verified_by_user_id = CASE WHEN v_old_status = 'CONFIRMED'
                        AND (v_old_name IS DISTINCT FROM p_name
                             OR v_old_type IS DISTINCT FROM p_party_type)
                      THEN NULL ELSE f.verified_by_user_id END,
        verified_at = CASE WHEN v_old_status = 'CONFIRMED'
                        AND (v_old_name IS DISTINCT FROM p_name
                             OR v_old_type IS DISTINCT FROM p_party_type)
                      THEN NULL ELSE f.verified_at END,
        verification_note = CASE WHEN v_old_status = 'CONFIRMED'
                        AND (v_old_name IS DISTINCT FROM p_name
                             OR v_old_type IS DISTINCT FROM p_party_type)
                      THEN NULL ELSE f.verification_note END,
        updated_at = pg_catalog.now()
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id;
    -- A material identity change (name or type) invalidates prior
    -- confirmations of this party's vendor relationships: they return to
    -- UNVERIFIED and must be confirmed again. History stays in audit.
    IF v_old_name IS DISTINCT FROM p_name OR v_old_type IS DISTINCT FROM p_party_type THEN
        -- Snapshot prior verification atomically with the reset: rows are
        -- locked in the prior CTE (confirm also locks), so no confirmation
        -- can slip between snapshot and reset and lose its basis.
        RETURN QUERY SELECT 'ENTITY'::text, p_fourth_party_id, v_old_verified_by,
                            v_old_verified_at, v_old_note;
        RETURN QUERY
        WITH prior AS (
            SELECT r.id, r.verified_by_user_id, r.verified_at, r.verification_note
            FROM public.vendor_fourth_parties r
            WHERE r.tenant_id = p_tenant_id AND r.fourth_party_id = p_fourth_party_id
              AND r.status = 'CONFIRMED'
            FOR UPDATE
        ), reset AS (
            UPDATE public.vendor_fourth_parties r
            SET status = 'UNVERIFIED', verified_by_user_id = NULL, verified_at = NULL,
                verification_note = NULL, updated_at = pg_catalog.now()
            FROM prior
            WHERE r.id = prior.id AND r.tenant_id = p_tenant_id
            RETURNING r.id
        )
        SELECT 'RELATIONSHIP'::text, prior.id, prior.verified_by_user_id, prior.verified_at,
               prior.verification_note
        FROM prior JOIN reset ON reset.id = prior.id;
    END IF;
    RETURN;
END $$;
REVOKE ALL ON FUNCTION public.update_fourth_party(uuid, uuid, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_fourth_party(uuid, uuid, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_fourth_party(uuid, uuid, text, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.get_fourth_party(p_tenant_id uuid, p_fourth_party_id uuid)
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
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_fourth_party(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_fourth_party(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_fourth_party(uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_fourth_parties(p_tenant_id uuid, p_party_type text, p_limit int, p_offset int)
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
      AND (p_party_type IS NULL OR f.party_type = p_party_type)
    ORDER BY f.updated_at DESC, f.id
    LIMIT p_limit OFFSET p_offset;
END $$;
REVOKE ALL ON FUNCTION public.list_fourth_parties(uuid, text, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_fourth_parties(uuid, text, int, int) TO validexia_app;
ALTER FUNCTION public.list_fourth_parties(uuid, text, int, int) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.create_vendor_fourth_party(p_tenant_id uuid, p_vendor_id uuid, p_fourth_party_id uuid, p_relationship_type text, p_relationship_explanation text, p_data_handled text, p_residency text, p_source_kind text, p_source_reference text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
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
    IF p_source_kind NOT IN ('CUSTOMER_ENTERED', 'VENDOR_PROVIDED') THEN
        RAISE EXCEPTION 'source kind is not an active capture path';
    END IF;
    -- No live fourth-party claims for a terminated vendor (mirrors the
    -- access-grant rule: termination is one-way). The insert below is
    -- conditional on the vendor still being non-terminated, so a
    -- termination committing between check and insert cannot slip a
    -- live claim in.
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(
            'vendor-fourth-parties:' || p_tenant_id::text || ':' || p_vendor_id::text, 0));
    IF NOT EXISTS (SELECT 1 FROM public.vendors v
                   WHERE v.id = p_vendor_id AND v.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'vendor not found in tenant';
    END IF;
    PERFORM 1 FROM public.fourth_parties f
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'fourth party not found in tenant';
    END IF;
    IF EXISTS (SELECT 1 FROM public.fourth_parties f
               WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id
                 AND f.status IN ('REVOKED', 'ENDED')) THEN
        RAISE EXCEPTION 'fourth party is terminal';
    END IF;
    INSERT INTO public.vendor_fourth_parties (
        tenant_id, vendor_id, fourth_party_id, relationship_type, relationship_explanation,
        data_handled, residency, status, source_kind, source_reference, created_by_user_id)
    SELECT p_tenant_id, p_vendor_id, p_fourth_party_id, p_relationship_type,
        p_relationship_explanation, p_data_handled, p_residency, 'UNVERIFIED', p_source_kind,
        p_source_reference, v_actor
    WHERE EXISTS (SELECT 1 FROM public.vendors v
                  WHERE v.id = p_vendor_id AND v.tenant_id = p_tenant_id
                    AND v.status <> 'Terminated')
    RETURNING id INTO v_actor;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor is terminated';
    END IF;
    RETURN v_actor;
END $$;
REVOKE ALL ON FUNCTION public.create_vendor_fourth_party(uuid, uuid, uuid, text, text, text, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_vendor_fourth_party(uuid, uuid, uuid, text, text, text, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.create_vendor_fourth_party(uuid, uuid, uuid, text, text, text, text, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.update_vendor_fourth_party(p_tenant_id uuid, p_relationship_id uuid, p_relationship_type text, p_relationship_explanation text, p_data_handled text, p_residency text, p_actor_id uuid)
RETURNS TABLE (previous_status text, verified_by_user_id uuid, verified_at timestamptz, verification_note text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
    v_type text;
    v_explanation text;
    v_data text;
    v_residency text;
    v_verified_by uuid;
    v_verified_at timestamptz;
    v_note text;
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
    -- Prior verification captured under the row lock, atomically with
    -- any reset below (confirm takes the same lock).
    SELECT r.status, r.relationship_type, r.relationship_explanation, r.data_handled, r.residency,
           r.verified_by_user_id, r.verified_at, r.verification_note
    INTO v_status, v_type, v_explanation, v_data, v_residency,
         v_verified_by, v_verified_at, v_note
    FROM public.vendor_fourth_parties r
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor fourth-party relationship not found in tenant';
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'relationship is terminal';
    END IF;
    -- Material change to a CONFIRMED record returns it to UNVERIFIED.
    IF v_status = 'CONFIRMED' AND (v_type IS DISTINCT FROM p_relationship_type
        OR v_explanation IS DISTINCT FROM p_relationship_explanation
        OR v_data IS DISTINCT FROM p_data_handled
        OR v_residency IS DISTINCT FROM p_residency) THEN
        UPDATE public.vendor_fourth_parties r
        SET relationship_type = p_relationship_type,
            relationship_explanation = p_relationship_explanation,
            data_handled = p_data_handled, residency = p_residency,
            status = 'UNVERIFIED', verified_by_user_id = NULL, verified_at = NULL,
            verification_note = NULL, updated_at = pg_catalog.now()
        WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
    ELSE
        UPDATE public.vendor_fourth_parties r
        SET relationship_type = p_relationship_type,
            relationship_explanation = p_relationship_explanation,
            data_handled = p_data_handled, residency = p_residency,
            updated_at = pg_catalog.now()
        WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
    END IF;
    RETURN QUERY SELECT v_status, v_verified_by, v_verified_at, v_note;
END $$;
REVOKE ALL ON FUNCTION public.update_vendor_fourth_party(uuid, uuid, text, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_vendor_fourth_party(uuid, uuid, text, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_vendor_fourth_party(uuid, uuid, text, text, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.confirm_vendor_fourth_party(p_tenant_id uuid, p_relationship_id uuid, p_verification_note text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
    v_proposer uuid;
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
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_actor AND m.tenant_id = p_tenant_id
                     AND m.status = 'active' AND m.role IN ('owner', 'admin')) THEN
        RAISE EXCEPTION 'actor is not permitted to confirm fourth-party records';
    END IF;
    IF p_verification_note IS NULL OR pg_catalog.btrim(p_verification_note) = '' THEN
        RAISE EXCEPTION 'verification note is required';
    END IF;
    -- Serialize with fourth-party identity changes: identity update
    -- locks the entity row first, then relationships; confirm takes a
    -- share lock on the entity before locking the relationship, so a
    -- confirmation cannot commit after an identity reset skipped it.
    PERFORM 1 FROM public.fourth_parties f
    JOIN public.vendor_fourth_parties r
      ON r.tenant_id = f.tenant_id AND r.fourth_party_id = f.id
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id
      AND f.status NOT IN ('REVOKED', 'ENDED')
    FOR SHARE OF f;
    IF NOT FOUND AND EXISTS (SELECT 1 FROM public.vendor_fourth_parties r
                             WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'fourth party is terminal';
    END IF;
    SELECT r.status, r.created_by_user_id INTO v_status, v_proposer
    FROM public.vendor_fourth_parties r
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor fourth-party relationship not found in tenant';
    END IF;
    IF v_status = 'CONFIRMED' THEN
        RETURN false;
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'record is terminal and cannot be confirmed';
    END IF;
    IF v_proposer = v_actor THEN
        RAISE EXCEPTION 'proposer cannot confirm their own record';
    END IF;
    UPDATE public.vendor_fourth_parties r
    SET status = 'CONFIRMED', verified_by_user_id = v_actor,
        verified_at = pg_catalog.now(), verification_note = p_verification_note,
        updated_at = pg_catalog.now()
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.confirm_vendor_fourth_party(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.confirm_vendor_fourth_party(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.confirm_vendor_fourth_party(uuid, uuid, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.end_vendor_fourth_party(p_tenant_id uuid, p_relationship_id uuid, p_new_status text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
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
    IF p_new_status NOT IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'new status must be REVOKED or ENDED';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'end reason is required';
    END IF;
    SELECT r.status INTO v_status
    FROM public.vendor_fourth_parties r
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor fourth-party relationship not found in tenant';
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RETURN false;
    END IF;
    UPDATE public.vendor_fourth_parties r
    SET status = p_new_status, ended_by_user_id = v_actor,
        ended_at = pg_catalog.now(), end_reason = p_reason,
        updated_at = pg_catalog.now()
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.end_vendor_fourth_party(uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.end_vendor_fourth_party(uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.end_vendor_fourth_party(uuid, uuid, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.get_vendor_fourth_party(p_tenant_id uuid, p_relationship_id uuid)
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
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_vendor_fourth_party(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_vendor_fourth_party(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_vendor_fourth_party(uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_vendor_fourth_parties(p_tenant_id uuid, p_vendor_id uuid, p_fourth_party_id uuid, p_status text, p_limit int, p_offset int)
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
      AND (p_vendor_id IS NULL OR r.vendor_id = p_vendor_id)
      AND (p_fourth_party_id IS NULL OR r.fourth_party_id = p_fourth_party_id)
      AND (p_status IS NULL OR r.status = p_status)
    ORDER BY r.updated_at DESC, r.id
    LIMIT p_limit OFFSET p_offset;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_fourth_parties(uuid, uuid, uuid, text, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_fourth_parties(uuid, uuid, uuid, text, int, int) TO validexia_app;
ALTER FUNCTION public.list_vendor_fourth_parties(uuid, uuid, uuid, text, int, int) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.create_arrangement_fourth_party(p_tenant_id uuid, p_vendor_fourth_party_id uuid, p_arrangement_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_rel_vendor uuid;
    v_rel_status text;
    v_arr_vendor uuid;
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
    SELECT r.vendor_id, r.status INTO v_rel_vendor, v_rel_status
    FROM public.vendor_fourth_parties r
    JOIN public.fourth_parties f
      ON f.tenant_id = r.tenant_id AND f.id = r.fourth_party_id
    WHERE r.id = p_vendor_fourth_party_id AND r.tenant_id = p_tenant_id
    FOR SHARE OF r, f;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor fourth-party relationship not found in tenant';
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_fourth_parties r
               JOIN public.fourth_parties f
                 ON f.tenant_id = r.tenant_id AND f.id = r.fourth_party_id
               WHERE r.id = p_vendor_fourth_party_id AND r.tenant_id = p_tenant_id
                 AND f.status IN ('REVOKED', 'ENDED')) THEN
        RAISE EXCEPTION 'fourth party is terminal';
    END IF;
    IF v_rel_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'relationship is terminal';
    END IF;
    -- Serialize against arrangement vendor changes (update_arrangement
    -- takes the same advisory lock): the fourth-parties owner holds
    -- SELECT only on arrangements, so a row lock is not available here.
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(
            'arrangement-fourth-parties:' || p_tenant_id::text || ':' || p_arrangement_id::text,
            0));
    SELECT ar.vendor_id INTO v_arr_vendor
    FROM public.third_party_arrangements ar
    WHERE ar.id = p_arrangement_id AND ar.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'arrangement not found in tenant';
    END IF;
    IF v_arr_vendor IS DISTINCT FROM v_rel_vendor THEN
        RAISE EXCEPTION 'arrangement belongs to a different vendor than the relationship';
    END IF;
    INSERT INTO public.arrangement_fourth_parties (
        tenant_id, vendor_fourth_party_id, arrangement_id, status, created_by_user_id)
    VALUES (p_tenant_id, p_vendor_fourth_party_id, p_arrangement_id, 'UNVERIFIED', v_actor)
    RETURNING id INTO v_actor;
    RETURN v_actor;
END $$;
REVOKE ALL ON FUNCTION public.create_arrangement_fourth_party(uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_arrangement_fourth_party(uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.create_arrangement_fourth_party(uuid, uuid, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.confirm_arrangement_fourth_party(p_tenant_id uuid, p_association_id uuid, p_verification_note text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
    v_proposer uuid;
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
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_actor AND m.tenant_id = p_tenant_id
                     AND m.status = 'active' AND m.role IN ('owner', 'admin')) THEN
        RAISE EXCEPTION 'actor is not permitted to confirm fourth-party records';
    END IF;
    IF p_verification_note IS NULL OR pg_catalog.btrim(p_verification_note) = '' THEN
        RAISE EXCEPTION 'verification note is required';
    END IF;
    PERFORM 1 FROM public.fourth_parties f
    JOIN public.vendor_fourth_parties rel
      ON rel.tenant_id = f.tenant_id AND rel.fourth_party_id = f.id
    JOIN public.arrangement_fourth_parties a
      ON a.tenant_id = rel.tenant_id AND a.vendor_fourth_party_id = rel.id
    WHERE a.id = p_association_id AND a.tenant_id = p_tenant_id
      AND f.status NOT IN ('REVOKED', 'ENDED')
      AND rel.status NOT IN ('REVOKED', 'ENDED')
    FOR SHARE OF f, rel;
    IF NOT FOUND AND EXISTS (SELECT 1 FROM public.arrangement_fourth_parties a
                             WHERE a.id = p_association_id AND a.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'fourth party is terminal';
    END IF;
    SELECT r.status, r.created_by_user_id INTO v_status, v_proposer
    FROM public.arrangement_fourth_parties r
    WHERE r.id = p_association_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'arrangement fourth-party association not found in tenant';
    END IF;
    IF v_status = 'CONFIRMED' THEN
        RETURN false;
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'record is terminal and cannot be confirmed';
    END IF;
    IF v_proposer = v_actor THEN
        RAISE EXCEPTION 'proposer cannot confirm their own record';
    END IF;
    UPDATE public.arrangement_fourth_parties r
    SET status = 'CONFIRMED', verified_by_user_id = v_actor,
        verified_at = pg_catalog.now(), verification_note = p_verification_note,
        updated_at = pg_catalog.now()
    WHERE r.id = p_association_id AND r.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.confirm_arrangement_fourth_party(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.confirm_arrangement_fourth_party(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.confirm_arrangement_fourth_party(uuid, uuid, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.end_arrangement_fourth_party(p_tenant_id uuid, p_association_id uuid, p_new_status text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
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
    IF p_new_status NOT IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'new status must be REVOKED or ENDED';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'end reason is required';
    END IF;
    SELECT r.status INTO v_status
    FROM public.arrangement_fourth_parties r
    WHERE r.id = p_association_id AND r.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'arrangement fourth-party association not found in tenant';
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RETURN false;
    END IF;
    UPDATE public.arrangement_fourth_parties r
    SET status = p_new_status, ended_by_user_id = v_actor,
        ended_at = pg_catalog.now(), end_reason = p_reason,
        updated_at = pg_catalog.now()
    WHERE r.id = p_association_id AND r.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.end_arrangement_fourth_party(uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.end_arrangement_fourth_party(uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.end_arrangement_fourth_party(uuid, uuid, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.get_arrangement_fourth_party(p_tenant_id uuid, p_association_id uuid)
RETURNS TABLE (id uuid, vendor_fourth_party_id uuid, arrangement_id uuid, arrangement_service_name text, arrangement_materiality text, vendor_id uuid, fourth_party_id uuid, fourth_party_name text, relationship_status text, status text, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_fourth_party_id, a.arrangement_id, ar.service_name, ar.materiality, r.vendor_id, r.fourth_party_id, f.name, r.status, a.status, a.created_by_user_id, a.verified_by_user_id, a.verified_at, a.verification_note, a.ended_by_user_id, a.ended_at, a.end_reason, a.created_at, a.updated_at
    FROM public.arrangement_fourth_parties a JOIN public.vendor_fourth_parties r ON r.tenant_id = a.tenant_id AND r.id = a.vendor_fourth_party_id JOIN public.fourth_parties f ON f.tenant_id = a.tenant_id AND f.id = r.fourth_party_id JOIN public.third_party_arrangements ar ON ar.tenant_id = a.tenant_id AND ar.id = a.arrangement_id
    WHERE a.id = p_association_id AND a.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_arrangement_fourth_party(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_arrangement_fourth_party(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_arrangement_fourth_party(uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_arrangement_fourth_parties(p_tenant_id uuid, p_arrangement_id uuid, p_vendor_fourth_party_id uuid, p_status text, p_limit int, p_offset int)
RETURNS TABLE (id uuid, vendor_fourth_party_id uuid, arrangement_id uuid, arrangement_service_name text, arrangement_materiality text, vendor_id uuid, fourth_party_id uuid, fourth_party_name text, relationship_status text, status text, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_fourth_party_id, a.arrangement_id, ar.service_name, ar.materiality, r.vendor_id, r.fourth_party_id, f.name, r.status, a.status, a.created_by_user_id, a.verified_by_user_id, a.verified_at, a.verification_note, a.ended_by_user_id, a.ended_at, a.end_reason, a.created_at, a.updated_at
    FROM public.arrangement_fourth_parties a JOIN public.vendor_fourth_parties r ON r.tenant_id = a.tenant_id AND r.id = a.vendor_fourth_party_id JOIN public.fourth_parties f ON f.tenant_id = a.tenant_id AND f.id = r.fourth_party_id JOIN public.third_party_arrangements ar ON ar.tenant_id = a.tenant_id AND ar.id = a.arrangement_id
    WHERE a.tenant_id = p_tenant_id
      AND (p_arrangement_id IS NULL OR a.arrangement_id = p_arrangement_id)
      AND (p_vendor_fourth_party_id IS NULL OR a.vendor_fourth_party_id = p_vendor_fourth_party_id)
      AND (p_status IS NULL OR a.status = p_status)
    ORDER BY a.updated_at DESC, a.id
    LIMIT p_limit OFFSET p_offset;
END $$;
REVOKE ALL ON FUNCTION public.list_arrangement_fourth_parties(uuid, uuid, uuid, text, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_arrangement_fourth_parties(uuid, uuid, uuid, text, int, int) TO validexia_app;
ALTER FUNCTION public.list_arrangement_fourth_parties(uuid, uuid, uuid, text, int, int) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.promote_dependent_system(p_tenant_id uuid, p_dependent_system_id uuid, p_name text, p_party_type text, p_description text, p_relationship_type text, p_relationship_explanation text, p_existing_fourth_party_id uuid, p_actor_id uuid)
RETURNS TABLE (fourth_party_id uuid, relationship_id uuid, created boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_vendor uuid;
    v_data text;
    v_residency text;
    v_fp uuid;
    v_rel uuid;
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
    -- Serialize concurrent promotions of the same legacy row with an
    -- advisory lock (the owner role holds SELECT only on the legacy
    -- table, so FOR UPDATE is not available — and must not be: promotion
    -- never writes the legacy row). The second promoter then sees the
    -- first one's relationship and returns it instead of duplicating.
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(p_tenant_id::text || ':' || p_dependent_system_id::text, 0));
    SELECT d.vendor_id, d.data_handled, d.residency INTO v_vendor, v_data, v_residency
    FROM public.vendor_dependent_systems d
    WHERE d.id = p_dependent_system_id AND d.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'dependent system not found in tenant';
    END IF;
    SELECT r.fourth_party_id, r.id INTO v_fp, v_rel
    FROM public.vendor_fourth_parties r
    WHERE r.tenant_id = p_tenant_id
      AND r.source_dependent_system_id = p_dependent_system_id
      AND r.status IN ('UNVERIFIED', 'CONFIRMED');
    IF FOUND THEN
        RETURN QUERY SELECT v_fp, v_rel, false;
        RETURN;
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(
            'vendor-fourth-parties:' || p_tenant_id::text || ':' || v_vendor::text, 0));
    IF EXISTS (SELECT 1 FROM public.vendors v
               WHERE v.id = v_vendor AND v.tenant_id = p_tenant_id
                 AND v.status = 'Terminated') THEN
        RAISE EXCEPTION 'vendor is terminated';
    END IF;
    IF p_existing_fourth_party_id IS NOT NULL THEN
        SELECT f.id INTO v_fp
        FROM public.fourth_parties f
        WHERE f.id = p_existing_fourth_party_id AND f.tenant_id = p_tenant_id
        FOR SHARE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'fourth party not found in tenant';
        END IF;
        IF EXISTS (SELECT 1 FROM public.fourth_parties f
                   WHERE f.id = p_existing_fourth_party_id AND f.tenant_id = p_tenant_id
                     AND f.status IN ('REVOKED', 'ENDED')) THEN
            RAISE EXCEPTION 'fourth party is terminal';
        END IF;
    ELSE
        INSERT INTO public.fourth_parties (tenant_id, name, party_type, description, created_by_user_id)
        VALUES (p_tenant_id, p_name, p_party_type, p_description, v_actor)
        RETURNING id INTO v_fp;
    END IF;
    INSERT INTO public.vendor_fourth_parties (
        tenant_id, vendor_id, fourth_party_id, relationship_type, relationship_explanation,
        data_handled, residency, status, source_kind, source_reference,
        source_dependent_system_id, created_by_user_id)
    SELECT p_tenant_id, v_vendor, v_fp, p_relationship_type, p_relationship_explanation,
        v_data, v_residency, 'UNVERIFIED', 'VENDOR_DEPENDENT_SYSTEM_PROMOTION',
        p_dependent_system_id::text, p_dependent_system_id, v_actor
    WHERE EXISTS (SELECT 1 FROM public.vendors v
                  WHERE v.id = v_vendor AND v.tenant_id = p_tenant_id
                    AND v.status <> 'Terminated')
    RETURNING id INTO v_rel;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor is terminated';
    END IF;
    RETURN QUERY SELECT v_fp, v_rel, true;
    RETURN;
END $$;
REVOKE ALL ON FUNCTION public.promote_dependent_system(uuid, uuid, text, text, text, text, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.promote_dependent_system(uuid, uuid, text, text, text, text, text, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.promote_dependent_system(uuid, uuid, text, text, text, text, text, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.link_vendor_fourth_party_evidence(p_tenant_id uuid, p_relationship_id uuid, p_document_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_vendor uuid;
    v_doc_status text;
    v_doc_vendor uuid;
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
    SELECT r.vendor_id INTO v_vendor
    FROM public.vendor_fourth_parties r
    WHERE r.id = p_relationship_id AND r.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'vendor fourth-party relationship not found in tenant';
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
    IF v_doc_vendor IS NOT NULL AND v_doc_vendor IS DISTINCT FROM v_vendor THEN
        RAISE EXCEPTION 'document belongs to a different vendor';
    END IF;
    IF EXISTS (SELECT 1 FROM public.vendor_fourth_party_evidence e
               WHERE e.tenant_id = p_tenant_id AND e.parent_id = p_relationship_id
                 AND e.document_id = p_document_id AND e.unlinked_at IS NULL) THEN
        RAISE EXCEPTION 'evidence is already linked to this record';
    END IF;
    INSERT INTO public.vendor_fourth_party_evidence (tenant_id, parent_id, document_id, linked_by_user_id)
    VALUES (p_tenant_id, p_relationship_id, p_document_id, v_actor)
    RETURNING id INTO v_actor;
    RETURN v_actor;
END $$;
REVOKE ALL ON FUNCTION public.link_vendor_fourth_party_evidence(uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_vendor_fourth_party_evidence(uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_vendor_fourth_party_evidence(uuid, uuid, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.unlink_vendor_fourth_party_evidence(p_tenant_id uuid, p_link_id uuid, p_actor_id uuid)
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
    FROM public.vendor_fourth_party_evidence e
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'evidence link not found in tenant';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN false;
    END IF;
    UPDATE public.vendor_fourth_party_evidence e
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.unlink_vendor_fourth_party_evidence(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_vendor_fourth_party_evidence(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_vendor_fourth_party_evidence(uuid, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_vendor_fourth_party_evidence(p_tenant_id uuid, p_relationship_id uuid)
RETURNS TABLE (id uuid, parent_id uuid, document_id uuid, linked_by_user_id uuid, created_at timestamptz, unlinked_by_user_id uuid, unlinked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.parent_id, e.document_id, e.linked_by_user_id,
           e.created_at, e.unlinked_by_user_id, e.unlinked_at
    FROM public.vendor_fourth_party_evidence e
    WHERE e.tenant_id = p_tenant_id AND e.parent_id = p_relationship_id
    ORDER BY e.created_at, e.id;
END $$;
REVOKE ALL ON FUNCTION public.list_vendor_fourth_party_evidence(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_vendor_fourth_party_evidence(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_vendor_fourth_party_evidence(uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.link_arrangement_fourth_party_evidence(p_tenant_id uuid, p_association_id uuid, p_document_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_vendor uuid;
    v_doc_status text;
    v_doc_vendor uuid;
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
    SELECT rel.vendor_id INTO v_vendor
    FROM public.arrangement_fourth_parties r
    JOIN public.vendor_fourth_parties rel
      ON rel.tenant_id = r.tenant_id AND rel.id = r.vendor_fourth_party_id
    WHERE r.id = p_association_id AND r.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'arrangement fourth-party association not found in tenant';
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
    IF v_doc_vendor IS NOT NULL AND v_doc_vendor IS DISTINCT FROM v_vendor THEN
        RAISE EXCEPTION 'document belongs to a different vendor';
    END IF;
    IF EXISTS (SELECT 1 FROM public.arrangement_fourth_party_evidence e
               WHERE e.tenant_id = p_tenant_id AND e.parent_id = p_association_id
                 AND e.document_id = p_document_id AND e.unlinked_at IS NULL) THEN
        RAISE EXCEPTION 'evidence is already linked to this record';
    END IF;
    INSERT INTO public.arrangement_fourth_party_evidence (tenant_id, parent_id, document_id, linked_by_user_id)
    VALUES (p_tenant_id, p_association_id, p_document_id, v_actor)
    RETURNING id INTO v_actor;
    RETURN v_actor;
END $$;
REVOKE ALL ON FUNCTION public.link_arrangement_fourth_party_evidence(uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_arrangement_fourth_party_evidence(uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_arrangement_fourth_party_evidence(uuid, uuid, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.unlink_arrangement_fourth_party_evidence(p_tenant_id uuid, p_link_id uuid, p_actor_id uuid)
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
    FROM public.arrangement_fourth_party_evidence e
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'evidence link not found in tenant';
    END IF;
    IF v_unlinked_at IS NOT NULL THEN
        RETURN false;
    END IF;
    UPDATE public.arrangement_fourth_party_evidence e
    SET unlinked_by_user_id = v_actor, unlinked_at = pg_catalog.now()
    WHERE e.id = p_link_id AND e.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.unlink_arrangement_fourth_party_evidence(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_arrangement_fourth_party_evidence(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_arrangement_fourth_party_evidence(uuid, uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.list_arrangement_fourth_party_evidence(p_tenant_id uuid, p_association_id uuid)
RETURNS TABLE (id uuid, parent_id uuid, document_id uuid, linked_by_user_id uuid, created_at timestamptz, unlinked_by_user_id uuid, unlinked_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.parent_id, e.document_id, e.linked_by_user_id,
           e.created_at, e.unlinked_by_user_id, e.unlinked_at
    FROM public.arrangement_fourth_party_evidence e
    WHERE e.tenant_id = p_tenant_id AND e.parent_id = p_association_id
    ORDER BY e.created_at, e.id;
END $$;
REVOKE ALL ON FUNCTION public.list_arrangement_fourth_party_evidence(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_arrangement_fourth_party_evidence(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.list_arrangement_fourth_party_evidence(uuid, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.confirm_fourth_party(p_tenant_id uuid, p_fourth_party_id uuid, p_verification_note text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
    v_proposer uuid;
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
    IF NOT EXISTS (SELECT 1 FROM public.memberships m
                   WHERE m.user_id = v_actor AND m.tenant_id = p_tenant_id
                     AND m.status = 'active' AND m.role IN ('owner', 'admin')) THEN
        RAISE EXCEPTION 'actor is not permitted to confirm fourth-party records';
    END IF;
    IF p_verification_note IS NULL OR pg_catalog.btrim(p_verification_note) = '' THEN
        RAISE EXCEPTION 'verification note is required';
    END IF;
    SELECT f.status, f.created_by_user_id INTO v_status, v_proposer
    FROM public.fourth_parties f
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'fourth party not found in tenant';
    END IF;
    IF v_status = 'CONFIRMED' THEN
        RETURN false;
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'record is terminal and cannot be confirmed';
    END IF;
    IF v_proposer = v_actor THEN
        RAISE EXCEPTION 'proposer cannot confirm their own record';
    END IF;
    UPDATE public.fourth_parties f
    SET status = 'CONFIRMED', verified_by_user_id = v_actor,
        verified_at = pg_catalog.now(), verification_note = p_verification_note,
        updated_at = pg_catalog.now()
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.confirm_fourth_party(uuid, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.confirm_fourth_party(uuid, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.confirm_fourth_party(uuid, uuid, text, uuid) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.end_fourth_party(p_tenant_id uuid, p_fourth_party_id uuid, p_new_status text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_status text;
    v_proposer uuid;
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
    IF p_new_status NOT IN ('REVOKED', 'ENDED') THEN
        RAISE EXCEPTION 'new status must be REVOKED or ENDED';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'end reason is required';
    END IF;
    SELECT f.status INTO v_status
    FROM public.fourth_parties f
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'fourth party not found in tenant';
    END IF;
    IF v_status IN ('REVOKED', 'ENDED') THEN
        RETURN false;
    END IF;
    UPDATE public.fourth_parties f
    SET status = p_new_status, ended_by_user_id = v_actor,
        ended_at = pg_catalog.now(), end_reason = p_reason,
        updated_at = pg_catalog.now()
    WHERE f.id = p_fourth_party_id AND f.tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.end_fourth_party(uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.end_fourth_party(uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.end_fourth_party(uuid, uuid, text, text, uuid) OWNER TO validexia_fourth_parties_owner;

-- Vendor consistency must survive arrangement updates, not just
-- association creation: replacing update_arrangement (V18) with the same
-- body plus a guard that refuses a vendor change which would strand a
-- live association on a relationship of a different vendor. The
-- arrangements owner gets SELECT on the two fourth-party tables for this
-- check only (FORCE RLS keeps it tenant-bound).
GRANT SELECT ON public.arrangement_fourth_parties TO validexia_arrangements_owner;
GRANT SELECT ON public.vendor_fourth_parties TO validexia_arrangements_owner;

CREATE OR REPLACE FUNCTION public.update_arrangement(
    p_tenant_id uuid, p_arrangement_id uuid, p_vendor_id uuid, p_service_name text,
    p_business_function text, p_description text, p_materiality text,
    p_materiality_basis text, p_owner_user_id uuid, p_status text,
    p_start_date date, p_end_date date)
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
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(
            'arrangement-fourth-parties:' || p_tenant_id::text || ':' || p_arrangement_id::text,
            0));
    PERFORM 1 FROM public.third_party_arrangements ar
    WHERE ar.id = p_arrangement_id AND ar.tenant_id = p_tenant_id
    FOR UPDATE;
    IF EXISTS (
        SELECT 1
        FROM public.arrangement_fourth_parties a
        JOIN public.vendor_fourth_parties r
          ON r.tenant_id = a.tenant_id AND r.id = a.vendor_fourth_party_id
        WHERE a.tenant_id = p_tenant_id AND a.arrangement_id = p_arrangement_id
          AND a.status IN ('UNVERIFIED', 'CONFIRMED')
          AND r.vendor_id IS DISTINCT FROM p_vendor_id) THEN
        RAISE EXCEPTION 'arrangement has fourth-party associations for a different vendor'
            USING ERRCODE = 'check_violation';
    END IF;
    UPDATE public.third_party_arrangements
    SET vendor_id = p_vendor_id, service_name = p_service_name,
        business_function = p_business_function, description = p_description,
        materiality = p_materiality, materiality_basis = p_materiality_basis,
        owner_user_id = p_owner_user_id, status = p_status,
        start_date = p_start_date, end_date = p_end_date,
        updated_at = pg_catalog.now()
    WHERE id = p_arrangement_id AND tenant_id = p_tenant_id;
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    RETURN v_rows = 1;
END $$;

CREATE FUNCTION public.list_arrangement_fourth_parties_for_entity(
    p_tenant_id uuid, p_fourth_party_id uuid, p_limit int)
RETURNS TABLE (id uuid, vendor_fourth_party_id uuid, arrangement_id uuid, arrangement_service_name text, arrangement_materiality text, vendor_id uuid, fourth_party_id uuid, fourth_party_name text, relationship_status text, status text, created_by_user_id uuid, verified_by_user_id uuid, verified_at timestamptz, verification_note text, ended_by_user_id uuid, ended_at timestamptz, end_reason text, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_fourth_party_id, a.arrangement_id, ar.service_name, ar.materiality,
           r.vendor_id, r.fourth_party_id, f.name, r.status, a.status, a.created_by_user_id,
           a.verified_by_user_id, a.verified_at, a.verification_note, a.ended_by_user_id,
           a.ended_at, a.end_reason, a.created_at, a.updated_at
    FROM public.arrangement_fourth_parties a
    JOIN public.vendor_fourth_parties r
      ON r.tenant_id = a.tenant_id AND r.id = a.vendor_fourth_party_id
    JOIN public.fourth_parties f ON f.tenant_id = a.tenant_id AND f.id = r.fourth_party_id
    JOIN public.third_party_arrangements ar
      ON ar.tenant_id = a.tenant_id AND ar.id = a.arrangement_id
    WHERE a.tenant_id = p_tenant_id AND r.fourth_party_id = p_fourth_party_id
    ORDER BY a.updated_at DESC, a.id
    LIMIT p_limit;
END $$;
REVOKE ALL ON FUNCTION public.list_arrangement_fourth_parties_for_entity(uuid, uuid, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_arrangement_fourth_parties_for_entity(uuid, uuid, int) TO validexia_app;
ALTER FUNCTION public.list_arrangement_fourth_parties_for_entity(uuid, uuid, int) OWNER TO validexia_fourth_parties_owner;

CREATE FUNCTION public.fourth_party_overview(p_tenant_id uuid)
RETURNS TABLE (fourth_parties bigint, relationships_unverified bigint, relationships_confirmed bigint, relationships_revoked bigint, relationships_ended bigint, associations_unverified bigint, associations_confirmed bigint, associations_revoked bigint, associations_ended bigint, evidence_links bigint, promotions bigint, dependent_system_names bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY SELECT
        (SELECT pg_catalog.count(*) FROM public.fourth_parties f WHERE f.tenant_id = p_tenant_id),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_parties r WHERE r.tenant_id = p_tenant_id AND r.status = 'UNVERIFIED'),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_parties r WHERE r.tenant_id = p_tenant_id AND r.status = 'CONFIRMED'),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_parties r WHERE r.tenant_id = p_tenant_id AND r.status = 'REVOKED'),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_parties r WHERE r.tenant_id = p_tenant_id AND r.status = 'ENDED'),
        (SELECT pg_catalog.count(*) FROM public.arrangement_fourth_parties a WHERE a.tenant_id = p_tenant_id AND a.status = 'UNVERIFIED'),
        (SELECT pg_catalog.count(*) FROM public.arrangement_fourth_parties a WHERE a.tenant_id = p_tenant_id AND a.status = 'CONFIRMED'),
        (SELECT pg_catalog.count(*) FROM public.arrangement_fourth_parties a WHERE a.tenant_id = p_tenant_id AND a.status = 'REVOKED'),
        (SELECT pg_catalog.count(*) FROM public.arrangement_fourth_parties a WHERE a.tenant_id = p_tenant_id AND a.status = 'ENDED'),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_party_evidence e WHERE e.tenant_id = p_tenant_id AND e.unlinked_at IS NULL)
          + (SELECT pg_catalog.count(*) FROM public.arrangement_fourth_party_evidence e WHERE e.tenant_id = p_tenant_id AND e.unlinked_at IS NULL),
        (SELECT pg_catalog.count(*) FROM public.vendor_fourth_parties r WHERE r.tenant_id = p_tenant_id AND r.source_kind = 'VENDOR_DEPENDENT_SYSTEM_PROMOTION'),
        (SELECT pg_catalog.count(*) FROM public.vendor_dependent_systems d WHERE d.tenant_id = p_tenant_id);
END $$;
REVOKE ALL ON FUNCTION public.fourth_party_overview(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.fourth_party_overview(uuid) TO validexia_app;
ALTER FUNCTION public.fourth_party_overview(uuid) OWNER TO validexia_fourth_parties_owner;

-- Serialize vendor termination with fourth-party relationship inserts
-- (create/promote take the same advisory lock): a termination can no
-- longer commit between their vendor-status check and insert.
CREATE OR REPLACE FUNCTION public.terminate_vendor(p_tenant_id uuid, p_vendor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_rows int;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(
        pg_catalog.hashtextextended(
            'vendor-fourth-parties:' || p_tenant_id::text || ':' || p_vendor_id::text, 0));
    UPDATE public.vendors
    SET status = 'Terminated', updated_at = pg_catalog.now()
    WHERE id = p_vendor_id AND tenant_id = p_tenant_id AND status = 'Active';
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    RETURN v_rows = 1;
END $$;
REVOKE ALL ON FUNCTION public.terminate_vendor(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.terminate_vendor(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.terminate_vendor(uuid, uuid) OWNER TO validexia_vendors_owner;
