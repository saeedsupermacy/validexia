-- V32: M3.26 agent governance — by-id approval read.
--
-- decideApproval previously located the approval by listing every approval in
-- the tenant and filtering in memory (ADR-001 known limitation). This adds a
-- dedicated by-id SECURITY DEFINER read with the same pattern as every other
-- agent function: validexia_agents_owner, pinned search_path, fail-closed
-- tenant guard (app.tenant_id must exactly equal p_tenant_id), PUBLIC
-- revoked, execute granted only to validexia_app.
--
-- The read validates the approval's relationships, not just its tenant: the
-- run and task must exist in the same tenant and the task must belong to the
-- run. A foreign, missing, or relationship-broken approval returns zero rows
-- — indistinguishable to the caller. Minimum data only: the same columns
-- list_agent_approvals already exposes, for one row.

CREATE OR REPLACE FUNCTION public.get_agent_approval(p_tenant_id uuid, p_approval_id uuid)
RETURNS TABLE (id uuid, run_id uuid, task_id uuid, state text, reason text,
               requested_at timestamptz, decided_by uuid,
               decision_reason text, decided_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
        SELECT a.id, a.run_id, a.task_id, a.state, a.reason, a.requested_at,
               a.decided_by, a.decision_reason, a.decided_at
        FROM public.agent_approvals a
        JOIN public.agent_runs r
          ON r.id = a.run_id AND r.tenant_id = a.tenant_id
        JOIN public.agent_tasks t
          ON t.id = a.task_id AND t.tenant_id = a.tenant_id AND t.run_id = a.run_id
        WHERE a.id = p_approval_id AND a.tenant_id = p_tenant_id;
END $$;
REVOKE ALL ON FUNCTION public.get_agent_approval(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_agent_approval(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_agent_approval(uuid, uuid) OWNER TO validexia_agents_owner;
