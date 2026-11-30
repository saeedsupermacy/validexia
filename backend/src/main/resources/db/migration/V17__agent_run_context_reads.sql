-- V17: agent run reads also return the run's context.
--
-- The run context (agent_runs.context, stored since V5) carries the caller's
-- own scoping data for a run — for the vendor.intelligence agent, the
-- {"vendorId": ...} the brief was requested for. Until now the read functions
-- did not return it, so API clients could not discover which runs concern a
-- given vendor: a run's brief was unreachable from the vendor it describes.
--
-- Both read functions are dropped and recreated with `context jsonb` added to
-- their result; bodies, the V6 fail-closed tenant guard, and the
-- REVOKE/GRANT/owner triple are otherwise identical to V8. No table, policy,
-- or write path changes. V5–V16 are not edited.

-- Run reads also return the context -------------------------------------------
DROP FUNCTION public.get_agent_run(uuid, uuid);
CREATE FUNCTION public.get_agent_run(p_tenant_id uuid, p_run_id uuid)
RETURNS TABLE (id uuid, agent_key text, objective text, mode text, state text,
               result jsonb, error text, initiated_by uuid,
               created_at timestamptz, updated_at timestamptz, plan_ready boolean,
               context jsonb)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
        SELECT r.id, d.agent_key, r.objective, r.mode, r.state, r.result, r.error,
               r.initiated_by, r.created_at, r.updated_at, r.plan_ready, r.context
        FROM public.agent_runs r
        JOIN public.agent_definitions d ON d.id = r.agent_id
        WHERE r.tenant_id = p_tenant_id AND r.id = p_run_id;
END $$;
REVOKE ALL ON FUNCTION public.get_agent_run(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_agent_run(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_agent_run(uuid, uuid) OWNER TO validexia_agents_owner;

DROP FUNCTION public.list_agent_runs(uuid);
CREATE FUNCTION public.list_agent_runs(p_tenant_id uuid)
RETURNS TABLE (id uuid, agent_key text, objective text, mode text, state text,
               result jsonb, error text, initiated_by uuid,
               created_at timestamptz, updated_at timestamptz, plan_ready boolean,
               context jsonb)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
        SELECT r.id, d.agent_key, r.objective, r.mode, r.state, r.result, r.error,
               r.initiated_by, r.created_at, r.updated_at, r.plan_ready, r.context
        FROM public.agent_runs r
        JOIN public.agent_definitions d ON d.id = r.agent_id
        WHERE r.tenant_id = p_tenant_id
        ORDER BY r.created_at DESC;
END $$;
REVOKE ALL ON FUNCTION public.list_agent_runs(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_agent_runs(uuid) TO validexia_app;
ALTER FUNCTION public.list_agent_runs(uuid) OWNER TO validexia_agents_owner;
