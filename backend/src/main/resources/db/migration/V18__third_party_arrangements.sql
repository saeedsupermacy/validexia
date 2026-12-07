-- V18: Third-party arrangements register — a persisted register of a
-- tenant's third-party arrangements and the firm's own materiality
-- assessment of each one (M3.4).
--
-- The framing follows the FCA's material third party reporting regime
-- (PS26/2, finalised guidance FG26/4): a third-party arrangement is an
-- arrangement of any form under which a third party provides the firm a
-- product or service, and an arrangement is MATERIAL where its disruption
-- or failure could cause intolerable harm to clients, risk the soundness
-- or stability of the UK financial system, or cast serious doubt on the
-- firm's ability to meet its threshold conditions, the Principles or the
-- operational resilience rules. Materiality under FG26/4 is a case-by-case
-- determination by the firm, weighing factors such as the link to
-- regulated activities, the size and complexity of the function supported,
-- the effect on continuity and compliance, and how easily the provider
-- could be replaced. This register is jurisdiction-specific to that FCA
-- framing; it is not a DORA register of information and does not borrow
-- AMLA concepts.
--
-- An arrangement is a SEPARATE record from its vendor: one vendor can sit
-- behind several arrangements (different services, different functions,
-- different materiality outcomes). The link to the vendor is a composite
-- foreign key, so an arrangement can only ever attach to a vendor of the
-- same tenant.
--
-- Materiality here is the firm's recorded determination — 'Material' or
-- 'Not Material' — plus the basis the firm recorded for it. It is NEVER
-- computed by the platform, and it is deliberately distinct from the
-- vendor's own criticality tier (V12: 'Tier 1'/'Tier 2'/'Tier 3'), which
-- describes the vendor relationship, not this arrangement. Nothing in
-- this migration submits anything to a regulator, and storing a record
-- here does not by itself make a firm compliant with PS26/2/FG26/4: the
-- FCA register template additionally asks for due-diligence evidence
-- (risk assessment, audit, financial and cyber due-diligence outcomes,
-- senior-manager sign-off, substitutability, delivery locations) that
-- this slice deliberately does NOT capture yet.
--
-- Tenant isolation copies the established platform pattern (V5/V6/V12):
-- a NOLOGIN owner role holds the table; the application role has NO
-- direct table access — every read and write goes through SECURITY
-- DEFINER functions owned by that role; every function carries the
-- fail-closed tenant guard; the table is under FORCE ROW LEVEL SECURITY
-- with a tenant policy bound to the owner role.
--
-- There is no delete: ending an arrangement is a status flip, so the
-- register keeps its history.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing
-- means a NEW forward migration that drops the functions, then the
-- table, then the role (in that order); that rollback is lossless only
-- while no arrangement rows exist.

DO $$
BEGIN
    CREATE ROLE validexia_arrangements_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

CREATE TABLE public.third_party_arrangements (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    vendor_id uuid NOT NULL,
    service_name text NOT NULL,
    business_function text,
    description text,
    materiality text NOT NULL
        CHECK (materiality IN ('Material', 'Not Material')),
    materiality_basis text,
    owner_user_id uuid REFERENCES public.users(id),
    status text NOT NULL DEFAULT 'Active'
        CHECK (status IN ('Active', 'Ended')),
    start_date date,
    end_date date,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    CHECK (end_date IS NULL OR start_date IS NULL OR end_date >= start_date),
    -- Composite FK: an arrangement can only attach to a vendor of the
    -- SAME tenant, and RESTRICT (never CASCADE) so vendor history — and
    -- the register records that reference it — cannot be deleted away.
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES public.vendors (tenant_id, id)
        ON DELETE RESTRICT
);
CREATE INDEX third_party_arrangements_vendor_idx
    ON public.third_party_arrangements (tenant_id, vendor_id);

ALTER TABLE public.third_party_arrangements OWNER TO validexia_arrangements_owner;

-- The create/update functions verify that a named owner actually belongs
-- to the tenant (see the membership check in those functions). That read
-- is the one cross-module table access this slice needs; it is granted
-- to the owner role only, never to the application role. The functions
-- also read public.users for the existence half of that check (a
-- nonexistent owner must surface as the owner FK violation, not as a
-- membership failure), so the same owner-only grant covers it.
GRANT SELECT ON public.memberships TO validexia_arrangements_owner;
GRANT SELECT ON public.users TO validexia_arrangements_owner;

ALTER TABLE public.third_party_arrangements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.third_party_arrangements FORCE ROW LEVEL SECURITY;

-- Policy form matches V5 (no TO clause; FOR ALL with USING/WITH CHECK).
CREATE POLICY arrangements_owner_tenant ON public.third_party_arrangements
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- ---------------------------------------------------------------------------
-- Functions. All SECURITY DEFINER with pinned search_path, all fail-closed.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.create_arrangement(
    p_tenant_id uuid, p_vendor_id uuid, p_service_name text, p_business_function text,
    p_description text, p_materiality text, p_materiality_basis text,
    p_owner_user_id uuid, p_status text, p_start_date date, p_end_date date)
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
    INSERT INTO public.third_party_arrangements (
        tenant_id, vendor_id, service_name, business_function, description,
        materiality, materiality_basis, owner_user_id, status, start_date, end_date)
    VALUES (
        p_tenant_id, p_vendor_id, p_service_name, p_business_function, p_description,
        p_materiality, p_materiality_basis, p_owner_user_id,
        COALESCE(p_status, 'Active'), p_start_date, p_end_date)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_arrangement(uuid, uuid, text, text, text, text, text, uuid, text, date, date) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_arrangement(uuid, uuid, text, text, text, text, text, uuid, text, date, date) TO validexia_app;
ALTER FUNCTION public.create_arrangement(uuid, uuid, text, text, text, text, text, uuid, text, date, date) OWNER TO validexia_arrangements_owner;

CREATE FUNCTION public.update_arrangement(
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
REVOKE ALL ON FUNCTION public.update_arrangement(uuid, uuid, uuid, text, text, text, text, text, uuid, text, date, date) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_arrangement(uuid, uuid, uuid, text, text, text, text, text, uuid, text, date, date) TO validexia_app;
ALTER FUNCTION public.update_arrangement(uuid, uuid, uuid, text, text, text, text, text, uuid, text, date, date) OWNER TO validexia_arrangements_owner;

CREATE FUNCTION public.get_arrangement(p_tenant_id uuid, p_arrangement_id uuid)
RETURNS TABLE (
    id uuid, vendor_id uuid, service_name text, business_function text,
    description text, materiality text, materiality_basis text,
    owner_user_id uuid, status text, start_date date, end_date date,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_id, a.service_name, a.business_function, a.description,
           a.materiality, a.materiality_basis, a.owner_user_id, a.status,
           a.start_date, a.end_date, a.created_at, a.updated_at
    FROM public.third_party_arrangements a
    WHERE a.id = p_arrangement_id AND a.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_arrangement(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_arrangement(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_arrangement(uuid, uuid) OWNER TO validexia_arrangements_owner;

CREATE FUNCTION public.list_arrangements(p_tenant_id uuid)
RETURNS TABLE (
    id uuid, vendor_id uuid, service_name text, business_function text,
    description text, materiality text, materiality_basis text,
    owner_user_id uuid, status text, start_date date, end_date date,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT a.id, a.vendor_id, a.service_name, a.business_function, a.description,
           a.materiality, a.materiality_basis, a.owner_user_id, a.status,
           a.start_date, a.end_date, a.created_at, a.updated_at
    FROM public.third_party_arrangements a
    WHERE a.tenant_id = p_tenant_id
    ORDER BY a.updated_at DESC;
END $$;
REVOKE ALL ON FUNCTION public.list_arrangements(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_arrangements(uuid) TO validexia_app;
ALTER FUNCTION public.list_arrangements(uuid) OWNER TO validexia_arrangements_owner;
