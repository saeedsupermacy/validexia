-- V45: Tenant deletion lifecycle (M3.56). Closes the legal-docs gap: no
-- self-service tenant deletion existed.
--
-- Lifecycle: an active OWNER requests deletion with the exact tenant name
-- as confirmation plus a reason. The tenant is suspended immediately and a
-- PENDING request with a 30-day grace period is recorded; during grace the
-- authentication filter blocks every tenant surface except deletion status,
-- cancellation, and owner data export. An owner may cancel during grace
-- (tenant returns to active). After grace, a scheduled job deletes storage
-- objects through the storage adapter first (idempotent; failure leaves the
-- tenant untouched for the next cycle), then purge_tenant_data hard-deletes
-- every tenant row and leaves a minimal non-personal tombstone (tenant id,
-- purge time, per-table counts -- no name, reason, or user).
--
-- Authority: request/cancel/status are owner-only inside the database
-- (foreign/member/admin indistinguishable P0002 -> 404 at the API), with
-- fail-closed app.tenant_id/app.user_id context guards. The due-list is
-- context-free for the scheduler but hard-codes pending+past-grace and a
-- bound; purge itself requires the tenant context.
--
-- Purge mechanics: a dedicated NOLOGIN owner (validexia_tenant_purge_owner)
-- holds DELETE only through tenant-context-keyed RLS policies. Foreign keys
-- become DEFERRABLE INITIALLY IMMEDIATE (normal behaviour unchanged); only
-- the purge transaction defers them, so delete order cannot strand rows.
-- Append-only/immutability guards gain one narrow bypass: DELETE of a row
-- whose tenant matches BOTH app.tenant_id and app.tenant_purge contexts.
-- The app role holds no direct DELETE grants, so the GUC alone grants
-- nothing. Directory users (Clerk identities) are never deleted here.
--
-- ROLLBACK: forward-only.

DO $$ BEGIN
    CREATE ROLE validexia_tenant_purge_owner NOLOGIN NOSUPERUSER NOCREATEDB
        NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

CREATE TABLE public.tenant_deletion_requests (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants (id),
    requested_by_user_id uuid NOT NULL REFERENCES public.users (id),
    reason text NOT NULL CHECK (pg_catalog.char_length(pg_catalog.btrim(reason)) BETWEEN 1 AND 500),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CANCELLED')),
    requested_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    purge_after timestamptz NOT NULL,
    cancelled_by_user_id uuid REFERENCES public.users (id),
    cancelled_at timestamptz,
    CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)),
    CHECK ((cancelled_by_user_id IS NULL) = (cancelled_at IS NULL)),
    CHECK (purge_after > requested_at)
);
CREATE UNIQUE INDEX tenant_deletion_requests_one_pending
    ON public.tenant_deletion_requests (tenant_id) WHERE status = 'PENDING';
CREATE INDEX tenant_deletion_requests_due_idx
    ON public.tenant_deletion_requests (purge_after) WHERE status = 'PENDING';
ALTER TABLE public.tenant_deletion_requests OWNER TO validexia_tenant_purge_owner;
ALTER TABLE public.tenant_deletion_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_deletion_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_deletion_requests_purge_owner ON public.tenant_deletion_requests
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
-- Context-free reads by the purge owner (list_memberships grace flag, the
-- scheduler due-list) run before any tenant context exists; the owner role
-- is NOLOGIN and reachable only through definer functions that hard-code
-- their predicates (audit_owner_all precedent).
CREATE POLICY tenant_deletion_requests_owner_all ON public.tenant_deletion_requests
    FOR ALL TO validexia_tenant_purge_owner
    USING (true) WITH CHECK (true);

CREATE TABLE public.tenant_deletion_tombstones (
    tenant_id uuid PRIMARY KEY,
    purged_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    record_counts jsonb NOT NULL DEFAULT '{}'::jsonb
);
ALTER TABLE public.tenant_deletion_tombstones OWNER TO validexia_tenant_purge_owner;
ALTER TABLE public.tenant_deletion_tombstones ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_deletion_tombstones FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_deletion_tombstones_purge_owner ON public.tenant_deletion_tombstones
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- Directory reads/writes the lifecycle functions need (no users delete, ever).
GRANT SELECT ON public.users TO validexia_tenant_purge_owner;
GRANT SELECT, DELETE ON public.memberships TO validexia_tenant_purge_owner;
GRANT SELECT, UPDATE (status), DELETE ON public.tenants TO validexia_tenant_purge_owner;
GRANT SELECT ON public.documents TO validexia_tenant_purge_owner;

-- list_memberships gains tenant status + deletion-pending so the auth filter
-- can enforce grace-period access on every request.
DROP FUNCTION public.list_memberships(text);
CREATE FUNCTION public.list_memberships(p_subject text)
RETURNS TABLE (tenant_id uuid, tenant_name text, role text, membership_status text,
               tenant_status text, deletion_pending boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
    SELECT m.tenant_id, t.name, m.role, m.status, t.status,
           EXISTS (SELECT 1 FROM public.tenant_deletion_requests r
                   WHERE r.tenant_id = t.id AND r.status = 'PENDING')
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id
    JOIN public.tenants t ON t.id = m.tenant_id
    WHERE u.external_subject = p_subject
$$;
REVOKE ALL ON FUNCTION public.list_memberships(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_memberships(text) TO validexia_app;
ALTER FUNCTION public.list_memberships(text) OWNER TO validexia_tenant_purge_owner;


-- Shared owner gate: returns the actor user id or raises P0002 (safe 404).
CREATE FUNCTION public.tenant_deletion_require_owner(p_subject text, p_tenant_id uuid)
RETURNS uuid
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE v_user_id uuid;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    SELECT u.id INTO v_user_id
    FROM public.users u
    JOIN public.memberships m ON m.user_id = u.id AND m.tenant_id = p_tenant_id
    WHERE u.external_subject = p_subject
      AND u.status = 'active' AND NOT u.banned AND NOT u.deprovisioned
      AND m.role = 'owner' AND m.status = 'active';
    IF v_user_id IS NULL
       OR pg_catalog.current_setting('app.user_id', true) IS DISTINCT FROM v_user_id::text THEN
        RAISE EXCEPTION 'tenant not found' USING ERRCODE = 'P0002';
    END IF;
    RETURN v_user_id;
END $$;
REVOKE ALL ON FUNCTION public.tenant_deletion_require_owner(text, uuid) FROM PUBLIC;
ALTER FUNCTION public.tenant_deletion_require_owner(text, uuid)
    OWNER TO validexia_tenant_purge_owner;

CREATE FUNCTION public.request_tenant_deletion(
    p_subject text, p_tenant_id uuid, p_confirmation_name text, p_reason text)
RETURNS TABLE (request_id uuid, tenant_id uuid, status text,
               requested_at timestamptz, purge_after timestamptz)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_user_id uuid := public.tenant_deletion_require_owner(p_subject, p_tenant_id);
    v_tenant public.tenants%ROWTYPE;
    v_request public.tenant_deletion_requests%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF p_reason IS NULL
       OR pg_catalog.char_length(pg_catalog.btrim(p_reason)) NOT BETWEEN 1 AND 500 THEN
        RAISE EXCEPTION 'a deletion reason of 1-500 characters is required'
            USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_tenant FROM public.tenants WHERE id = p_tenant_id FOR UPDATE;
    IF p_confirmation_name IS NULL OR p_confirmation_name <> v_tenant.name THEN
        RAISE EXCEPTION 'confirmation must exactly match the tenant name'
            USING ERRCODE = '22023';
    END IF;
    IF v_tenant.status <> 'active' THEN
        RAISE EXCEPTION 'tenant is not active' USING ERRCODE = '23505';
    END IF;
    BEGIN
        INSERT INTO public.tenant_deletion_requests
            (tenant_id, requested_by_user_id, reason, purge_after)
        VALUES (p_tenant_id, v_user_id, pg_catalog.btrim(p_reason),
                pg_catalog.now() + interval '30 days')
        RETURNING * INTO v_request;
    EXCEPTION WHEN unique_violation THEN
        RAISE EXCEPTION 'a deletion request is already pending' USING ERRCODE = '23505';
    END;
    UPDATE public.tenants SET status = 'suspended' WHERE id = p_tenant_id;
    RETURN QUERY SELECT v_request.id, v_request.tenant_id, v_request.status,
                        v_request.requested_at, v_request.purge_after;
END $$;
REVOKE ALL ON FUNCTION public.request_tenant_deletion(text, uuid, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.request_tenant_deletion(text, uuid, text, text)
    TO validexia_app;
ALTER FUNCTION public.request_tenant_deletion(text, uuid, text, text)
    OWNER TO validexia_tenant_purge_owner;

CREATE FUNCTION public.get_tenant_deletion(p_subject text, p_tenant_id uuid)
RETURNS TABLE (request_id uuid, tenant_id uuid, status text,
               requested_at timestamptz, purge_after timestamptz,
               cancelled_at timestamptz)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    PERFORM public.tenant_deletion_require_owner(p_subject, p_tenant_id);
    RETURN QUERY
        SELECT r.id, r.tenant_id, r.status, r.requested_at, r.purge_after, r.cancelled_at
        FROM public.tenant_deletion_requests r
        WHERE r.tenant_id = p_tenant_id
        ORDER BY r.requested_at DESC LIMIT 1;
END $$;
REVOKE ALL ON FUNCTION public.get_tenant_deletion(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_tenant_deletion(text, uuid) TO validexia_app;
ALTER FUNCTION public.get_tenant_deletion(text, uuid) OWNER TO validexia_tenant_purge_owner;

CREATE FUNCTION public.cancel_tenant_deletion(p_subject text, p_tenant_id uuid)
RETURNS TABLE (request_id uuid, tenant_id uuid, status text,
               requested_at timestamptz, purge_after timestamptz,
               cancelled_at timestamptz)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_user_id uuid := public.tenant_deletion_require_owner(p_subject, p_tenant_id);
    v_request public.tenant_deletion_requests%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    PERFORM 1 FROM public.tenants WHERE id = p_tenant_id FOR UPDATE;
    SELECT * INTO v_request FROM public.tenant_deletion_requests r
    WHERE r.tenant_id = p_tenant_id AND r.status = 'PENDING' FOR UPDATE;
    IF v_request.id IS NULL THEN
        RAISE EXCEPTION 'no pending deletion request' USING ERRCODE = '23505';
    END IF;
    IF v_request.purge_after <= pg_catalog.now() THEN
        RAISE EXCEPTION 'grace period has ended; deletion can no longer be cancelled'
            USING ERRCODE = '23505';
    END IF;
    UPDATE public.tenant_deletion_requests
    SET status = 'CANCELLED', cancelled_by_user_id = v_user_id,
        cancelled_at = pg_catalog.now()
    WHERE id = v_request.id RETURNING * INTO v_request;
    UPDATE public.tenants SET status = 'active' WHERE id = p_tenant_id;
    RETURN QUERY SELECT v_request.id, v_request.tenant_id, v_request.status,
                        v_request.requested_at, v_request.purge_after, v_request.cancelled_at;
END $$;
REVOKE ALL ON FUNCTION public.cancel_tenant_deletion(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.cancel_tenant_deletion(text, uuid) TO validexia_app;
ALTER FUNCTION public.cancel_tenant_deletion(text, uuid)
    OWNER TO validexia_tenant_purge_owner;

-- Scheduler due-list (context-free, hard-coded predicate + bound): tenants
-- past grace with their document storage objects for adapter deletion.
CREATE FUNCTION public.list_due_tenant_deletions(p_limit int)
RETURNS TABLE (tenant_id uuid, documents jsonb)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF p_limit IS NULL OR p_limit < 1 OR p_limit > 100 THEN
        RAISE EXCEPTION 'invalid due-list bound' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
        SELECT r.tenant_id,
               coalesce((SELECT pg_catalog.jsonb_agg(
                             pg_catalog.jsonb_build_object(
                                 'documentId', d.id, 'storageKey', d.storage_key)
                             ORDER BY d.created_at, d.id)
                         FROM public.documents d
                         WHERE d.tenant_id = r.tenant_id
                           AND d.storage_key <> ''), '[]'::jsonb)
        FROM public.tenant_deletion_requests r
        WHERE r.status = 'PENDING' AND r.purge_after <= pg_catalog.now()
        ORDER BY r.purge_after, r.tenant_id
        LIMIT p_limit;
END $$;
REVOKE ALL ON FUNCTION public.list_due_tenant_deletions(int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_due_tenant_deletions(int) TO validexia_app;
ALTER FUNCTION public.list_due_tenant_deletions(int) OWNER TO validexia_tenant_purge_owner;

-- Purge DELETE surface: tenant-context-keyed policies only.

GRANT SELECT, DELETE ON public.access_grant_evidence TO validexia_tenant_purge_owner;
CREATE POLICY access_grant_evidence_purge_delete ON public.access_grant_evidence
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.access_grants TO validexia_tenant_purge_owner;
CREATE POLICY access_grants_purge_delete ON public.access_grants
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.agent_approvals TO validexia_tenant_purge_owner;
CREATE POLICY agent_approvals_purge_delete ON public.agent_approvals
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.agent_definitions TO validexia_tenant_purge_owner;
CREATE POLICY agent_definitions_purge_delete ON public.agent_definitions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.agent_runs TO validexia_tenant_purge_owner;
CREATE POLICY agent_runs_purge_delete ON public.agent_runs
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.agent_tasks TO validexia_tenant_purge_owner;
CREATE POLICY agent_tasks_purge_delete ON public.agent_tasks
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.arrangement_fourth_parties TO validexia_tenant_purge_owner;
CREATE POLICY arrangement_fourth_parties_purge_delete ON public.arrangement_fourth_parties
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.arrangement_fourth_party_evidence TO validexia_tenant_purge_owner;
CREATE POLICY arrangement_fourth_party_evidence_purge_delete ON public.arrangement_fourth_party_evidence
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.assessment_claims TO validexia_tenant_purge_owner;
CREATE POLICY assessment_claims_purge_delete ON public.assessment_claims
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.assessment_findings TO validexia_tenant_purge_owner;
CREATE POLICY assessment_findings_purge_delete ON public.assessment_findings
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.assessments TO validexia_tenant_purge_owner;
CREATE POLICY assessments_purge_delete ON public.assessments
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.document_evidence_links TO validexia_tenant_purge_owner;
CREATE POLICY document_evidence_links_purge_delete ON public.document_evidence_links
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.document_pages TO validexia_tenant_purge_owner;
CREATE POLICY document_pages_purge_delete ON public.document_pages
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.documents TO validexia_tenant_purge_owner;
CREATE POLICY documents_purge_delete ON public.documents
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.evidence_provenance_records TO validexia_tenant_purge_owner;
CREATE POLICY evidence_provenance_records_purge_delete ON public.evidence_provenance_records
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.evidence_records TO validexia_tenant_purge_owner;
CREATE POLICY evidence_records_purge_delete ON public.evidence_records
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.fourth_parties TO validexia_tenant_purge_owner;
CREATE POLICY fourth_parties_purge_delete ON public.fourth_parties
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.internal_systems TO validexia_tenant_purge_owner;
CREATE POLICY internal_systems_purge_delete ON public.internal_systems
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.monitoring_pause_periods TO validexia_tenant_purge_owner;
CREATE POLICY monitoring_pause_periods_purge_delete ON public.monitoring_pause_periods
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.monitoring_records TO validexia_tenant_purge_owner;
CREATE POLICY monitoring_records_purge_delete ON public.monitoring_records
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.monitoring_reviews TO validexia_tenant_purge_owner;
CREATE POLICY monitoring_reviews_purge_delete ON public.monitoring_reviews
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.outcome_assessment_decisions TO validexia_tenant_purge_owner;
CREATE POLICY outcome_assessment_decisions_purge_delete ON public.outcome_assessment_decisions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.outcome_assessment_versions TO validexia_tenant_purge_owner;
CREATE POLICY outcome_assessment_versions_purge_delete ON public.outcome_assessment_versions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.outcome_assessments TO validexia_tenant_purge_owner;
CREATE POLICY outcome_assessments_purge_delete ON public.outcome_assessments
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.remediation_actions TO validexia_tenant_purge_owner;
CREATE POLICY remediation_actions_purge_delete ON public.remediation_actions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.remediation_decisions TO validexia_tenant_purge_owner;
CREATE POLICY remediation_decisions_purge_delete ON public.remediation_decisions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.remediation_plans TO validexia_tenant_purge_owner;
CREATE POLICY remediation_plans_purge_delete ON public.remediation_plans
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.risk_acceptances TO validexia_tenant_purge_owner;
CREATE POLICY risk_acceptances_purge_delete ON public.risk_acceptances
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.risk_event_decisions TO validexia_tenant_purge_owner;
CREATE POLICY risk_event_decisions_purge_delete ON public.risk_event_decisions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.risk_events TO validexia_tenant_purge_owner;
CREATE POLICY risk_events_purge_delete ON public.risk_events
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_decision_package_decisions TO validexia_tenant_purge_owner;
CREATE POLICY scenario_decision_package_decisions_purge_delete ON public.scenario_decision_package_decisions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_decision_package_versions TO validexia_tenant_purge_owner;
CREATE POLICY scenario_decision_package_versions_purge_delete ON public.scenario_decision_package_versions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_decision_packages TO validexia_tenant_purge_owner;
CREATE POLICY scenario_decision_packages_purge_delete ON public.scenario_decision_packages
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_execution_history TO validexia_tenant_purge_owner;
CREATE POLICY scenario_execution_history_purge_delete ON public.scenario_execution_history
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_execution_instructions TO validexia_tenant_purge_owner;
CREATE POLICY scenario_execution_instructions_purge_delete ON public.scenario_execution_instructions
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.scenario_execution_plans TO validexia_tenant_purge_owner;
CREATE POLICY scenario_execution_plans_purge_delete ON public.scenario_execution_plans
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.tenant_member_invitations TO validexia_tenant_purge_owner;
CREATE POLICY tenant_member_invitations_purge_delete ON public.tenant_member_invitations
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.third_party_arrangements TO validexia_tenant_purge_owner;
CREATE POLICY third_party_arrangements_purge_delete ON public.third_party_arrangements
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_control_assessment_evidence_links TO validexia_tenant_purge_owner;
CREATE POLICY vendor_control_assessment_evidence_links_purge_delete ON public.vendor_control_assessment_evidence_links
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_control_assessment_verifications TO validexia_tenant_purge_owner;
CREATE POLICY vendor_control_assessment_verifications_purge_delete ON public.vendor_control_assessment_verifications
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_control_assessments TO validexia_tenant_purge_owner;
CREATE POLICY vendor_control_assessments_purge_delete ON public.vendor_control_assessments
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_controls TO validexia_tenant_purge_owner;
CREATE POLICY vendor_controls_purge_delete ON public.vendor_controls
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_dependent_systems TO validexia_tenant_purge_owner;
CREATE POLICY vendor_dependent_systems_purge_delete ON public.vendor_dependent_systems
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_fourth_parties TO validexia_tenant_purge_owner;
CREATE POLICY vendor_fourth_parties_purge_delete ON public.vendor_fourth_parties
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_fourth_party_evidence TO validexia_tenant_purge_owner;
CREATE POLICY vendor_fourth_party_evidence_purge_delete ON public.vendor_fourth_party_evidence
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_risk_input_assessments TO validexia_tenant_purge_owner;
CREATE POLICY vendor_risk_input_assessments_purge_delete ON public.vendor_risk_input_assessments
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendor_risk_input_evidence_links TO validexia_tenant_purge_owner;
CREATE POLICY vendor_risk_input_evidence_links_purge_delete ON public.vendor_risk_input_evidence_links
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.vendors TO validexia_tenant_purge_owner;
CREATE POLICY vendors_purge_delete ON public.vendors
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));
GRANT SELECT, DELETE ON public.audit_events TO validexia_tenant_purge_owner;
GRANT SELECT, DELETE ON public.audit_chain_heads TO validexia_tenant_purge_owner;
CREATE POLICY audit_events_purge_delete ON public.audit_events
    FOR ALL TO validexia_tenant_purge_owner
    USING (tenant_key = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_key = pg_catalog.current_setting('app.tenant_id', true));
-- Due-list storage keys: readable by the purge owner only for tenants whose
-- grace has already ended (the scheduler runs before tenant context exists).
CREATE POLICY documents_purge_due_select ON public.documents
    FOR SELECT TO validexia_tenant_purge_owner
    USING (EXISTS (SELECT 1 FROM public.tenant_deletion_requests r
                   WHERE r.tenant_id = documents.tenant_id AND r.status = 'PENDING'
                     AND r.purge_after <= pg_catalog.now()));

-- Foreign keys deferrable (initially immediate: normal behaviour unchanged);
-- only the purge transaction defers them.
DO $$
DECLARE r record;
BEGIN
    FOR r IN
        SELECT c.conname, t.relname AS table_name
        FROM pg_catalog.pg_constraint c
        JOIN pg_catalog.pg_class t ON t.oid = c.conrelid
        JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
        WHERE c.contype = 'f' AND n.nspname = 'public' AND NOT c.condeferrable
    LOOP
        EXECUTE pg_catalog.format(
            'ALTER TABLE public.%I ALTER CONSTRAINT %I DEFERRABLE INITIALLY IMMEDIATE',
            r.table_name, r.conname);
    END LOOP;
END $$;

-- Narrow purge bypass in append-only/immutability guards: DELETE proceeds
-- only when the row's tenant matches both tenant contexts. Bodies are
-- otherwise preserved verbatim from pg_proc.
DO $$
DECLARE
    r record;
    v_body text;
    v_bypass text := 'IF TG_OP = ''DELETE'' '
        || 'AND pg_catalog.current_setting(''app.tenant_id'', true) = OLD.tenant_id::text '
        || 'AND pg_catalog.current_setting(''app.tenant_purge'', true) = OLD.tenant_id::text '
        || 'THEN RETURN OLD; END IF; ';
BEGIN
    FOR r IN
        SELECT p.proname, p.prosrc
        FROM pg_catalog.pg_proc p
        JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public' AND p.proname IN ('scenario_decision_history_append_only_guard', 'scenario_decision_packages_immutable_guard', 'scenario_execution_history_append_only_guard', 'scenario_execution_instructions_guard', 'scenario_execution_plans_guard', 'outcome_assessment_history_append_only_guard', 'outcome_assessments_guard', 'vendor_risk_input_append_only_guard', 'vendor_risk_input_value_guard', 'vendor_control_append_only_guard', 'tenant_member_invitation_guard', 'risk_acceptances_guard', 'evidence_provenance_guard', 'monitoring_pause_periods_guard')
    LOOP
        IF pg_catalog.strpos(r.prosrc, 'app.tenant_purge') > 0 THEN
            CONTINUE;
        END IF;
        v_body := pg_catalog.regexp_replace(
            r.prosrc, '^(\s*BEGIN\s*)', '\1' || v_bypass, 'i');
        IF v_body = r.prosrc THEN
            RAISE EXCEPTION 'guard % has no BEGIN to patch', r.proname;
        END IF;
        EXECUTE pg_catalog.format(
            'CREATE OR REPLACE FUNCTION public.%I() RETURNS trigger '
            || 'LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp '
            || 'AS $guard$%s$guard$', r.proname, v_body);
    END LOOP;
END $$;

CREATE FUNCTION public.purge_tenant_data(p_tenant_id uuid)
RETURNS jsonb
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_counts jsonb := '{}'::jsonb;
    v_table text;
    v_deleted bigint;
    v_total bigint := 0;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    PERFORM 1 FROM public.tenants WHERE id = p_tenant_id FOR UPDATE;
    IF NOT FOUND THEN
        -- Idempotent replay: already purged (tombstone) or never existed.
        SELECT record_counts INTO v_counts FROM public.tenant_deletion_tombstones
        WHERE tenant_id = p_tenant_id;
        RETURN coalesce(v_counts, '{}'::jsonb);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.tenant_deletion_requests
                   WHERE tenant_id = p_tenant_id AND status = 'PENDING'
                     AND purge_after <= pg_catalog.now()) THEN
        RAISE EXCEPTION 'tenant is not due for purge' USING ERRCODE = '23505';
    END IF;

    PERFORM pg_catalog.set_config('app.tenant_purge', p_tenant_id::text, true);
    SET CONSTRAINTS ALL DEFERRED;

    FOREACH v_table IN ARRAY ARRAY['access_grant_evidence', 'access_grants', 'agent_approvals', 'agent_definitions', 'agent_runs', 'agent_tasks', 'arrangement_fourth_parties', 'arrangement_fourth_party_evidence', 'assessment_claims', 'assessment_findings', 'assessments', 'document_evidence_links', 'document_pages', 'documents', 'evidence_provenance_records', 'evidence_records', 'fourth_parties', 'internal_systems', 'monitoring_pause_periods', 'monitoring_records', 'monitoring_reviews', 'outcome_assessment_decisions', 'outcome_assessment_versions', 'outcome_assessments', 'remediation_actions', 'remediation_decisions', 'remediation_plans', 'risk_acceptances', 'risk_event_decisions', 'risk_events', 'scenario_decision_package_decisions', 'scenario_decision_package_versions', 'scenario_decision_packages', 'scenario_execution_history', 'scenario_execution_instructions', 'scenario_execution_plans', 'tenant_member_invitations', 'third_party_arrangements', 'vendor_control_assessment_evidence_links', 'vendor_control_assessment_verifications', 'vendor_control_assessments', 'vendor_controls', 'vendor_dependent_systems', 'vendor_fourth_parties', 'vendor_fourth_party_evidence', 'vendor_risk_input_assessments', 'vendor_risk_input_evidence_links', 'vendors', 'memberships', 'tenant_deletion_requests']
    LOOP
        EXECUTE pg_catalog.format(
            'DELETE FROM public.%I WHERE tenant_id = $1', v_table)
            USING p_tenant_id;
        GET DIAGNOSTICS v_deleted = ROW_COUNT;
        IF v_deleted > 0 THEN
            v_counts := v_counts || pg_catalog.jsonb_build_object(v_table, v_deleted);
            v_total := v_total + v_deleted;
        END IF;
    END LOOP;

    DELETE FROM public.audit_events WHERE tenant_key = p_tenant_id::text;
    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    IF v_deleted > 0 THEN
        v_counts := v_counts || pg_catalog.jsonb_build_object('audit_events', v_deleted);
        v_total := v_total + v_deleted;
    END IF;
    DELETE FROM public.audit_chain_heads WHERE tenant_key = p_tenant_id::text;

    v_counts := v_counts || pg_catalog.jsonb_build_object('totalRecords', v_total + 1);
    INSERT INTO public.tenant_deletion_tombstones (tenant_id, record_counts)
    VALUES (p_tenant_id, v_counts)
    ON CONFLICT (tenant_id) DO NOTHING;

    DELETE FROM public.tenants WHERE id = p_tenant_id;
    RETURN v_counts;
END $$;
REVOKE ALL ON FUNCTION public.purge_tenant_data(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_tenant_data(uuid) TO validexia_app;
ALTER FUNCTION public.purge_tenant_data(uuid) OWNER TO validexia_tenant_purge_owner;
