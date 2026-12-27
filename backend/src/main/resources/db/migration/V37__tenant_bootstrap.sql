-- V37: tenant bootstrap (M3.39). Until now tenants/memberships could only be
-- created by manual SQL (M3.33 finding): a signed-in user with no membership
-- had no way to obtain a workspace. This migration adds exactly one
-- subject-keyed SECURITY DEFINER function that atomically creates the
-- caller's first workspace tenant plus their owner membership.
--
-- Duplicate/abuse rule (explicit): at most ONE bootstrap tenant per user,
-- ever. bootstrap_owner_user_id is unique where present; a repeat call
-- returns the existing bootstrap tenant instead of creating another
-- (idempotent retry), whatever name it carries. Creating additional tenants
-- is deliberately not offered here — that is a future product/member-
-- management decision, not a bootstrap concern. Manual-SQL tenants leave
-- the column NULL and are unaffected.
--
-- The tenant id is supplied by the caller (a fresh random UUID) so the
-- application can establish the tenant transaction context BEFORE the
-- transaction begins, which is what makes the TENANT_BOOTSTRAPPED audit
-- append atomic with the creation under the audit INSERT policy. The id
-- grants nothing: membership is created for the verified subject only, and
-- every later request re-verifies membership server-side.

ALTER TABLE public.tenants
    ADD COLUMN bootstrap_owner_user_id uuid REFERENCES public.users (id);

CREATE UNIQUE INDEX tenants_bootstrap_owner_unique
    ON public.tenants (bootstrap_owner_user_id)
    WHERE bootstrap_owner_user_id IS NOT NULL;

CREATE OR REPLACE FUNCTION public.bootstrap_tenant(
    p_subject text, p_name text, p_tenant_id uuid)
RETURNS TABLE (tenant_id uuid, tenant_name text, tenant_status text,
               membership_role text, created boolean)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_user_id uuid;
    v_name text := pg_catalog.btrim(p_name);
    v_slug_base text;
    v_slug text;
    v_attempt int := 0;
    v_constraint text;
BEGIN
    IF p_subject IS NULL OR p_tenant_id IS NULL THEN
        RAISE EXCEPTION 'bootstrap requires a subject and a tenant id'
            USING ERRCODE = '22023';
    END IF;
    IF v_name IS NULL OR pg_catalog.length(v_name) < 1
       OR pg_catalog.length(v_name) > 80
       OR v_name ~ '[[:cntrl:]]' THEN
        RAISE EXCEPTION 'workspace name must be 1-80 characters without control characters'
            USING ERRCODE = '22023';
    END IF;

    -- Lock the directory user row: concurrent bootstrap calls for the same
    -- user serialize here, so exactly one creates and the rest replay.
    SELECT u.id INTO v_user_id
    FROM public.users u
    WHERE u.external_subject = p_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
    FOR UPDATE;
    IF v_user_id IS NULL THEN
        RAISE EXCEPTION 'account is not active' USING ERRCODE = '42501';
    END IF;

    -- Idempotent replay: this user already bootstrapped a workspace.
    RETURN QUERY
        SELECT t.id, t.name, t.status, m.role, false
        FROM public.tenants t
        JOIN public.memberships m
          ON m.tenant_id = t.id AND m.user_id = v_user_id
        WHERE t.bootstrap_owner_user_id = v_user_id;
    IF FOUND THEN
        RETURN;
    END IF;

    v_slug_base := pg_catalog.btrim(
        pg_catalog.regexp_replace(pg_catalog.lower(v_name), '[^a-z0-9]+', '-', 'g'), '-');
    IF v_slug_base = '' THEN
        v_slug_base := 'workspace';
    END IF;
    v_slug_base := pg_catalog.left(v_slug_base, 40);

    LOOP
        v_attempt := v_attempt + 1;
        v_slug := v_slug_base || '-'
            || pg_catalog.substr(
                   pg_catalog.md5(v_user_id::text || ':' || v_attempt::text), 1, 8);
        BEGIN
            INSERT INTO public.tenants (id, name, slug, bootstrap_owner_user_id)
            VALUES (p_tenant_id, v_name, v_slug, v_user_id);
            EXIT;
        EXCEPTION WHEN unique_violation THEN
            GET STACKED DIAGNOSTICS v_constraint = CONSTRAINT_NAME;
            -- Only a slug collision is retryable; anything else (tenant id,
            -- bootstrap owner) is a real conflict and must surface.
            IF v_constraint <> 'tenants_slug_key' OR v_attempt >= 5 THEN
                RAISE;
            END IF;
        END;
    END LOOP;

    INSERT INTO public.memberships (user_id, tenant_id, role, status)
    VALUES (v_user_id, p_tenant_id, 'owner', 'active');

    RETURN QUERY SELECT p_tenant_id, v_name, 'active'::text, 'owner'::text, true;
END $$;
REVOKE ALL ON FUNCTION public.bootstrap_tenant(text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.bootstrap_tenant(text, text, uuid) TO validexia_app;
ALTER FUNCTION public.bootstrap_tenant(text, text, uuid) OWNER TO validexia_directory_owner;
