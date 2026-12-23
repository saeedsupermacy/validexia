-- V26: Monitoring records and risk events (M3.14).
--
-- SCOPE. Internal monitoring records track review ownership and cadence for
-- one typed target (vendor / fourth party / arrangement / internal system /
-- access grant). Risk events are generated from a small allowlist of
-- supported changes WITHIN Validexia (same transaction as the source change,
-- only when the target has an ACTIVE monitoring record) or entered manually
-- by a user as a labelled user-reported observation. External continuous
-- monitoring is NOT enabled: there is no external ingestion, scanning, threat
-- intelligence, polling, queue, scheduler, or notification in this slice.
--
-- MONITORING. Status ACTIVE / PAUSED / CLOSED; cadence WEEKLY / MONTHLY /
-- QUARTERLY / SEMIANNUALLY / ANNUALLY (CUSTOM is deferred — no custom
-- interval exists). One ACTIVE record per tenant+target is enforced by
-- partial unique indexes, so concurrent creates cannot both win; paused and
-- closed history stays readable and a fresh record may follow a close.
-- Reviews are append-only; recording one updates last_reviewed_at and
-- next_review_at (review date + cadence interval) atomically. Overdue is
-- DERIVED (next_review_at < current_date AND status = 'ACTIVE'), never
-- stored; paused/closed records are never overdue. No reminders or jobs.
--
-- RISK EVENTS. Severity LOW / MEDIUM / HIGH / CRITICAL / UNASSESSED; system
-- events are born UNASSESSED (severity is never inferred) and a severity
-- change requires a reason. Source is INTERNAL_DOMAIN_EVENT (allowlisted
-- mapping, traceable source action + reference, idempotent on the unique
-- (tenant_id, source_event_key)) or MANUAL_OBSERVATION (reporter is the
-- authenticated actor, server-derived; the client cannot set source type,
-- reporter, or tenant, and cannot impersonate an internal event — the manual
-- function hard-codes the source and only accepts EXTERNAL_OBSERVATION /
-- OTHER). Lifecycle NEW -> TRIAGED -> IN_REVIEW, terminal RESOLVED /
-- ACCEPTED / FALSE_POSITIVE, explicit REOPEN with reason preserving every
-- prior decision. Final decisions require a pending submission, are
-- manager-only (owner/admin), need a reason, and are append-only rows
-- committed atomically with the status change. The reporter, the submitter,
-- and the event owner cannot decide (self-decision blocked here and in the
-- service). A material change after submission (edit / assign / severity /
-- evidence link or unlink) clears the submission so nobody decides on stale
-- content. Linking a finding or remediation plan never changes their state;
-- closing or accepting an event never closes remediation or a finding.
--
-- GENERATION ALLOWLIST (enforced again in record_system_risk_event):
--   MONITORING_REVIEW_ISSUE          <- MONITORING_REVIEW_RECORDED (issue /
--                                       follow-up outcome), target = the
--                                       monitoring record's target
--   FOURTH_PARTY_RELATIONSHIP_CHANGE <- VENDOR_FOURTH_PARTY_CONFIRMED /
--                                       REVOKED / ENDED and FOURTH_PARTY_
--                                       CONFIRMED / REVOKED / ENDED,
--                                       target FOURTH_PARTY
--   ARRANGEMENT_ASSOCIATION_CHANGE   <- ARRANGEMENT_FOURTH_PARTY_CONFIRMED /
--                                       REVOKED / ENDED, target ARRANGEMENT
--   ACCESS_GRANT_CHANGE              <- ACCESS_GRANT_CONFIRMED / REVOKED /
--                                       SUSPENDED / REINSTATED / REJECTED,
--                                       target ACCESS_GRANT
--   ASSESSMENT_FINDING               <- ASSESSMENT_FINDING_DECIDED,
--                                       target VENDOR, finding linked
--   EXTERNAL_OBSERVATION / OTHER     <- manual entry only
-- Unsupported, deliberately not faked: VENDOR_STATUS_CHANGE (no vendor
-- lifecycle audit action exists on main) and REMEDIATION_OVERDUE (overdue is
-- derived only; there is no persisted transition to hook).
--
-- EVIDENCE. Reuses M3.12 document_evidence_links with two new target types,
-- RISK_EVENT and MONITORING_RECORD. Evidence is supporting material, never
-- proof; unlinking preserves the document. Linking/unlinking evidence on a
-- risk event with a pending submission clears that submission.
--
-- TENANCY (M3.11 guarantees). Per-module NOLOGIN owner role, FORCE RLS with
-- the tenant policy on every table, SECURITY DEFINER functions with pinned
-- search_path and INLINED fail-closed tenant/actor/membership guards (no
-- helper functions), composite tenant FKs for every typed target and link,
-- and no direct table grants to validexia_app. Audit rows are appended by
-- the application in the same transaction, as in V16/V21/V24/V25.
--
-- ROLLBACK: forward-only, like every migration in this codebase. Undoing it
-- after merge means a NEW forward migration dropping the functions, then the
-- tables, then the owner role, and restoring the V25 evidence functions and
-- target-type check. Lossless only while no monitoring data exists.

DO $$
BEGIN
    CREATE ROLE validexia_monitoring_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;

-- Tables ------------------------------------------------------------------------

CREATE TABLE public.monitoring_records (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    target_type text NOT NULL
        CHECK (target_type IN ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT',
                               'INTERNAL_SYSTEM', 'ACCESS_GRANT')),
    vendor_id uuid,
    fourth_party_id uuid,
    arrangement_id uuid,
    internal_system_id uuid,
    access_grant_id uuid,
    owner_user_id uuid NOT NULL REFERENCES public.users(id),
    status text NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'PAUSED', 'CLOSED')),
    cadence text NOT NULL
        CHECK (cadence IN ('WEEKLY', 'MONTHLY', 'QUARTERLY', 'SEMIANNUALLY', 'ANNUALLY')),
    notes text CHECK (notes IS NULL OR pg_catalog.length(notes) <= 5000),
    last_reviewed_at date,
    next_review_at date NOT NULL,
    created_by_user_id uuid NOT NULL REFERENCES public.users(id),
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id)
        REFERENCES public.vendors (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, fourth_party_id)
        REFERENCES public.fourth_parties (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, arrangement_id)
        REFERENCES public.third_party_arrangements (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, internal_system_id)
        REFERENCES public.internal_systems (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, access_grant_id)
        REFERENCES public.access_grants (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_monitoring_records_target
        CHECK (
        (target_type = 'VENDOR' AND vendor_id IS NOT NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'FOURTH_PARTY' AND fourth_party_id IS NOT NULL AND vendor_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'ARRANGEMENT' AND arrangement_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'INTERNAL_SYSTEM' AND internal_system_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'ACCESS_GRANT' AND access_grant_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL)),
    CONSTRAINT chk_monitoring_records_review_dates
        CHECK (last_reviewed_at IS NULL OR next_review_at > last_reviewed_at)
);

-- One ACTIVE record per tenant+target, enforced by the database (one partial
-- unique index per typed target column). Paused/closed rows fall out, so
-- history stays readable and a fresh record may follow.
CREATE UNIQUE INDEX monitoring_records_one_active_per_vendor
    ON public.monitoring_records (tenant_id, vendor_id)
    WHERE status = 'ACTIVE' AND vendor_id IS NOT NULL;
CREATE UNIQUE INDEX monitoring_records_one_active_per_fourth_party
    ON public.monitoring_records (tenant_id, fourth_party_id)
    WHERE status = 'ACTIVE' AND fourth_party_id IS NOT NULL;
CREATE UNIQUE INDEX monitoring_records_one_active_per_arrangement
    ON public.monitoring_records (tenant_id, arrangement_id)
    WHERE status = 'ACTIVE' AND arrangement_id IS NOT NULL;
CREATE UNIQUE INDEX monitoring_records_one_active_per_internal_system
    ON public.monitoring_records (tenant_id, internal_system_id)
    WHERE status = 'ACTIVE' AND internal_system_id IS NOT NULL;
CREATE UNIQUE INDEX monitoring_records_one_active_per_access_grant
    ON public.monitoring_records (tenant_id, access_grant_id)
    WHERE status = 'ACTIVE' AND access_grant_id IS NOT NULL;
CREATE INDEX monitoring_records_tenant_status_idx
    ON public.monitoring_records (tenant_id, status, next_review_at);
CREATE INDEX monitoring_records_tenant_owner_idx
    ON public.monitoring_records (tenant_id, owner_user_id);

-- Append-only: no update or delete function exists for this table.
CREATE TABLE public.monitoring_reviews (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    monitoring_id uuid NOT NULL,
    outcome text NOT NULL
        CHECK (outcome IN ('NO_CHANGE', 'ISSUE_IDENTIFIED', 'FOLLOW_UP_REQUIRED')),
    notes text CHECK (notes IS NULL OR pg_catalog.length(notes) <= 5000),
    reviewed_by_user_id uuid NOT NULL REFERENCES public.users(id),
    reviewed_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, monitoring_id)
        REFERENCES public.monitoring_records (tenant_id, id) ON DELETE RESTRICT
);
CREATE INDEX monitoring_reviews_record_idx
    ON public.monitoring_reviews (tenant_id, monitoring_id, reviewed_at, id);

CREATE TABLE public.risk_events (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    title text NOT NULL CHECK (pg_catalog.btrim(title) <> '' AND pg_catalog.length(title) <= 300),
    description text CHECK (description IS NULL OR pg_catalog.length(description) <= 5000),
    event_type text NOT NULL
        CHECK (event_type IN ('FOURTH_PARTY_RELATIONSHIP_CHANGE',
                              'ARRANGEMENT_ASSOCIATION_CHANGE', 'ACCESS_GRANT_CHANGE',
                              'ASSESSMENT_FINDING', 'MONITORING_REVIEW_ISSUE',
                              'EXTERNAL_OBSERVATION', 'OTHER')),
    severity text NOT NULL DEFAULT 'UNASSESSED'
        CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL', 'UNASSESSED')),
    status text NOT NULL DEFAULT 'NEW'
        CHECK (status IN ('NEW', 'TRIAGED', 'IN_REVIEW',
                          'RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE')),
    source_type text NOT NULL
        CHECK (source_type IN ('INTERNAL_DOMAIN_EVENT', 'MANUAL_OBSERVATION')),
    source_action text CHECK (source_action IS NULL OR pg_catalog.length(source_action) <= 120),
    source_reference text
        CHECK (source_reference IS NULL OR pg_catalog.length(source_reference) <= 500),
    source_event_key text
        CHECK (source_event_key IS NULL OR pg_catalog.length(source_event_key) <= 300),
    target_type text NOT NULL
        CHECK (target_type IN ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT',
                               'INTERNAL_SYSTEM', 'ACCESS_GRANT')),
    vendor_id uuid,
    fourth_party_id uuid,
    arrangement_id uuid,
    internal_system_id uuid,
    access_grant_id uuid,
    monitoring_id uuid,
    finding_id uuid,
    remediation_plan_id uuid,
    owner_user_id uuid REFERENCES public.users(id),
    reporter_user_id uuid REFERENCES public.users(id),
    notes text CHECK (notes IS NULL OR pg_catalog.length(notes) <= 5000),
    detected_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    observed_at timestamptz,
    version int NOT NULL DEFAULT 1 CHECK (version >= 1),
    submission_version int NOT NULL DEFAULT 0 CHECK (submission_version >= 0),
    submitted_by_user_id uuid REFERENCES public.users(id),
    submitted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id)
        REFERENCES public.vendors (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, fourth_party_id)
        REFERENCES public.fourth_parties (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, arrangement_id)
        REFERENCES public.third_party_arrangements (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, internal_system_id)
        REFERENCES public.internal_systems (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, access_grant_id)
        REFERENCES public.access_grants (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, monitoring_id)
        REFERENCES public.monitoring_records (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, finding_id)
        REFERENCES public.assessment_findings (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, remediation_plan_id)
        REFERENCES public.remediation_plans (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_risk_events_target
        CHECK (
        (target_type = 'VENDOR' AND vendor_id IS NOT NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'FOURTH_PARTY' AND fourth_party_id IS NOT NULL AND vendor_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'ARRANGEMENT' AND arrangement_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND internal_system_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'INTERNAL_SYSTEM' AND internal_system_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND access_grant_id IS NULL)
            OR         (target_type = 'ACCESS_GRANT' AND access_grant_id IS NOT NULL AND vendor_id IS NULL AND fourth_party_id IS NULL AND arrangement_id IS NULL AND internal_system_id IS NULL)),
    -- Provenance is structural: internal events carry the allowlisted source
    -- action and idempotency key and no reporter; manual events carry the
    -- server-derived reporter and no internal source identity.
    CONSTRAINT chk_risk_events_provenance
        CHECK ((source_type = 'INTERNAL_DOMAIN_EVENT'
                AND source_action IS NOT NULL AND source_event_key IS NOT NULL
                AND reporter_user_id IS NULL)
            OR (source_type = 'MANUAL_OBSERVATION'
                AND source_action IS NULL AND source_event_key IS NULL
                AND reporter_user_id IS NOT NULL)),
    CONSTRAINT chk_risk_events_submission_metadata
        CHECK ((submitted_at IS NULL) = (submitted_by_user_id IS NULL))
);

-- Idempotency for generated events: one event per tenant + source occurrence.
CREATE UNIQUE INDEX risk_events_source_event_key_unique
    ON public.risk_events (tenant_id, source_event_key)
    WHERE source_event_key IS NOT NULL;
CREATE INDEX risk_events_tenant_status_idx
    ON public.risk_events (tenant_id, status, created_at DESC);
CREATE INDEX risk_events_tenant_owner_idx
    ON public.risk_events (tenant_id, owner_user_id);
CREATE INDEX risk_events_monitoring_idx
    ON public.risk_events (tenant_id, monitoring_id, created_at DESC);

-- Append-only: no update or delete function exists for this table.
CREATE TABLE public.risk_event_decisions (
    id uuid PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    risk_event_id uuid NOT NULL,
    decision_type text NOT NULL
        CHECK (decision_type IN ('RESOLVE', 'ACCEPT_RISK', 'FALSE_POSITIVE', 'REOPEN')),
    reason text NOT NULL
        CHECK (pg_catalog.btrim(reason) <> '' AND pg_catalog.length(reason) <= 2000),
    decided_by_user_id uuid NOT NULL REFERENCES public.users(id),
    decided_at timestamptz NOT NULL DEFAULT pg_catalog.now(),
    submission_version int NOT NULL CHECK (submission_version >= 0),
    previous_status text NOT NULL
        CHECK (previous_status IN ('NEW', 'TRIAGED', 'IN_REVIEW',
                                   'RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE')),
    previous_decision_id uuid,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, risk_event_id)
        REFERENCES public.risk_events (tenant_id, id) ON DELETE RESTRICT,
    FOREIGN KEY (tenant_id, previous_decision_id)
        REFERENCES public.risk_event_decisions (tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_risk_event_decisions_previous
        CHECK ((decision_type = 'REOPEN') = (previous_decision_id IS NOT NULL))
);
CREATE INDEX risk_event_decisions_event_idx
    ON public.risk_event_decisions (tenant_id, risk_event_id, decided_at, id);

ALTER TABLE public.monitoring_records   OWNER TO validexia_monitoring_owner;
ALTER TABLE public.monitoring_reviews   OWNER TO validexia_monitoring_owner;
ALTER TABLE public.risk_events          OWNER TO validexia_monitoring_owner;
ALTER TABLE public.risk_event_decisions OWNER TO validexia_monitoring_owner;

-- Cross-module reads for the owner role only (never validexia_app):
--   memberships            : actor / owner eligibility and manager checks.
--   target tables          : typed-target existence, tenant, display labels.
--   assessment_findings /
--   remediation_plans      : optional event links and their labels.
--   document_evidence_links: evidence counts on reads.
--   users                  : FK integrity checks.
GRANT SELECT ON public.memberships TO validexia_monitoring_owner;
GRANT SELECT ON public.users TO validexia_monitoring_owner;
GRANT SELECT ON public.vendors TO validexia_monitoring_owner;
GRANT SELECT ON public.fourth_parties TO validexia_monitoring_owner;
GRANT SELECT ON public.third_party_arrangements TO validexia_monitoring_owner;
GRANT SELECT ON public.internal_systems TO validexia_monitoring_owner;
GRANT SELECT ON public.access_grants TO validexia_monitoring_owner;
GRANT SELECT ON public.assessment_findings TO validexia_monitoring_owner;
GRANT SELECT ON public.remediation_plans TO validexia_monitoring_owner;
GRANT SELECT ON public.document_evidence_links TO validexia_monitoring_owner;

ALTER TABLE public.monitoring_records   ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.monitoring_records   FORCE ROW LEVEL SECURITY;
ALTER TABLE public.monitoring_reviews   ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.monitoring_reviews   FORCE ROW LEVEL SECURITY;
ALTER TABLE public.risk_events          ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.risk_events          FORCE ROW LEVEL SECURITY;
ALTER TABLE public.risk_event_decisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.risk_event_decisions FORCE ROW LEVEL SECURITY;

CREATE POLICY monitoring_records_owner_tenant ON public.monitoring_records
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY monitoring_reviews_owner_tenant ON public.monitoring_reviews
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY risk_events_owner_tenant ON public.risk_events
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE POLICY risk_event_decisions_owner_tenant ON public.risk_event_decisions
    FOR ALL
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

-- ---------------------------------------------------------------------------
-- Monitoring reads. Overdue is derived here exactly as documented: ACTIVE and
-- next_review_at before today. Paused/closed records are never overdue.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.list_monitoring_records(p_tenant_id uuid, p_target_type text, p_owner_user_id uuid, p_status text, p_overdue boolean, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, target_type text, target_id uuid, target_label text,
    vendor_id uuid, fourth_party_id uuid, arrangement_id uuid,
    internal_system_id uuid, access_grant_id uuid,
    owner_user_id uuid, status text, cadence text, notes text,
    last_reviewed_at date, next_review_at date, overdue boolean,
    created_by_user_id uuid, version int, review_count bigint,
    open_event_count bigint, evidence_count bigint,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_target_type IS NOT NULL AND p_target_type NOT IN
        ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN ('ACTIVE', 'PAUSED', 'CLOSED') THEN
        RAISE EXCEPTION 'unknown monitoring status' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT m.id, m.tenant_id, m.target_type,
           COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                    m.internal_system_id, m.access_grant_id),
           COALESCE(v.name, fp.name, a.service_name, s.name,
                    CASE WHEN m.access_grant_id IS NOT NULL
                         THEN COALESCE(gv.name, 'Vendor') || ' -> '
                              || COALESCE(gs.name, 'System') END),
           m.vendor_id, m.fourth_party_id, m.arrangement_id,
           m.internal_system_id, m.access_grant_id,
           m.owner_user_id, m.status, m.cadence, m.notes,
           m.last_reviewed_at, m.next_review_at,
           (m.status = 'ACTIVE' AND m.next_review_at < CURRENT_DATE),
           m.created_by_user_id, m.version,
           (SELECT pg_catalog.count(*) FROM public.monitoring_reviews r
            WHERE r.tenant_id = m.tenant_id AND r.monitoring_id = m.id),
           (SELECT pg_catalog.count(*) FROM public.risk_events e
            WHERE e.tenant_id = m.tenant_id AND e.monitoring_id = m.id
              AND e.status NOT IN ('RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE')),
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links l
            WHERE l.tenant_id = m.tenant_id AND l.target_type = 'MONITORING_RECORD'
              AND l.target_id = m.id AND l.unlinked_at IS NULL),
           m.created_at, m.updated_at
    FROM public.monitoring_records m
    LEFT JOIN public.vendors v
      ON v.tenant_id = m.tenant_id AND v.id = m.vendor_id
    LEFT JOIN public.fourth_parties fp
      ON fp.tenant_id = m.tenant_id AND fp.id = m.fourth_party_id
    LEFT JOIN public.third_party_arrangements a
      ON a.tenant_id = m.tenant_id AND a.id = m.arrangement_id
    LEFT JOIN public.internal_systems s
      ON s.tenant_id = m.tenant_id AND s.id = m.internal_system_id
    LEFT JOIN public.access_grants g
      ON g.tenant_id = m.tenant_id AND g.id = m.access_grant_id
    LEFT JOIN public.vendors gv
      ON gv.tenant_id = g.tenant_id AND gv.id = g.vendor_id
    LEFT JOIN public.internal_systems gs
      ON gs.tenant_id = g.tenant_id AND gs.id = g.internal_system_id
    WHERE m.tenant_id = p_tenant_id
      AND (p_target_type IS NULL OR m.target_type = p_target_type)
      AND (p_owner_user_id IS NULL OR m.owner_user_id = p_owner_user_id)
      AND (p_status IS NULL OR m.status = p_status)
      AND (p_overdue IS NULL
           OR (m.status = 'ACTIVE' AND m.next_review_at < CURRENT_DATE) = p_overdue)
    ORDER BY (m.status = 'ACTIVE' AND m.next_review_at < CURRENT_DATE) DESC,
             m.next_review_at, m.created_at DESC, m.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_monitoring_records(uuid, text, uuid, text, boolean, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_monitoring_records(uuid, text, uuid, text, boolean, int, int) TO validexia_app;
ALTER FUNCTION public.list_monitoring_records(uuid, text, uuid, text, boolean, int, int) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.get_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, target_type text, target_id uuid, target_label text,
    vendor_id uuid, fourth_party_id uuid, arrangement_id uuid,
    internal_system_id uuid, access_grant_id uuid,
    owner_user_id uuid, status text, cadence text, notes text,
    last_reviewed_at date, next_review_at date, overdue boolean,
    created_by_user_id uuid, version int, review_count bigint,
    open_event_count bigint, evidence_count bigint,
    created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT m.id, m.tenant_id, m.target_type,
           COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                    m.internal_system_id, m.access_grant_id),
           COALESCE(v.name, fp.name, a.service_name, s.name,
                    CASE WHEN m.access_grant_id IS NOT NULL
                         THEN COALESCE(gv.name, 'Vendor') || ' -> '
                              || COALESCE(gs.name, 'System') END),
           m.vendor_id, m.fourth_party_id, m.arrangement_id,
           m.internal_system_id, m.access_grant_id,
           m.owner_user_id, m.status, m.cadence, m.notes,
           m.last_reviewed_at, m.next_review_at,
           (m.status = 'ACTIVE' AND m.next_review_at < CURRENT_DATE),
           m.created_by_user_id, m.version,
           (SELECT pg_catalog.count(*) FROM public.monitoring_reviews r
            WHERE r.tenant_id = m.tenant_id AND r.monitoring_id = m.id),
           (SELECT pg_catalog.count(*) FROM public.risk_events e
            WHERE e.tenant_id = m.tenant_id AND e.monitoring_id = m.id
              AND e.status NOT IN ('RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE')),
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links l
            WHERE l.tenant_id = m.tenant_id AND l.target_type = 'MONITORING_RECORD'
              AND l.target_id = m.id AND l.unlinked_at IS NULL),
           m.created_at, m.updated_at
    FROM public.monitoring_records m
    LEFT JOIN public.vendors v
      ON v.tenant_id = m.tenant_id AND v.id = m.vendor_id
    LEFT JOIN public.fourth_parties fp
      ON fp.tenant_id = m.tenant_id AND fp.id = m.fourth_party_id
    LEFT JOIN public.third_party_arrangements a
      ON a.tenant_id = m.tenant_id AND a.id = m.arrangement_id
    LEFT JOIN public.internal_systems s
      ON s.tenant_id = m.tenant_id AND s.id = m.internal_system_id
    LEFT JOIN public.access_grants g
      ON g.tenant_id = m.tenant_id AND g.id = m.access_grant_id
    LEFT JOIN public.vendors gv
      ON gv.tenant_id = g.tenant_id AND gv.id = g.vendor_id
    LEFT JOIN public.internal_systems gs
      ON gs.tenant_id = g.tenant_id AND gs.id = g.internal_system_id
    WHERE m.tenant_id = p_tenant_id AND m.id = p_monitoring_id;
END $$;
REVOKE ALL ON FUNCTION public.get_monitoring_record(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_monitoring_record(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_monitoring_record(uuid, uuid) OWNER TO validexia_monitoring_owner;

-- ---------------------------------------------------------------------------
-- Monitoring create / update / pause / close / review.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.create_monitoring_record(p_tenant_id uuid, p_target_type text, p_target_id uuid, p_owner_user_id uuid, p_cadence text, p_notes text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_vendor_id uuid;
    v_fourth_party_id uuid;
    v_arrangement_id uuid;
    v_internal_system_id uuid;
    v_access_grant_id uuid;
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
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_cadence IS NULL OR p_cadence NOT IN
        ('WEEKLY', 'MONTHLY', 'QUARTERLY', 'SEMIANNUALLY', 'ANNUALLY') THEN
        RAISE EXCEPTION 'unknown cadence' USING ERRCODE = '22023';
    END IF;
    IF p_target_type IS NULL OR p_target_type NOT IN
        ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    IF p_target_id IS NULL THEN
        RAISE EXCEPTION 'target id is required' USING ERRCODE = '22023';
    END IF;
    v_vendor_id := CASE WHEN p_target_type = 'VENDOR' THEN p_target_id END;
    v_fourth_party_id := CASE WHEN p_target_type = 'FOURTH_PARTY' THEN p_target_id END;
    v_arrangement_id := CASE WHEN p_target_type = 'ARRANGEMENT' THEN p_target_id END;
    v_internal_system_id := CASE WHEN p_target_type = 'INTERNAL_SYSTEM' THEN p_target_id END;
    v_access_grant_id := CASE WHEN p_target_type = 'ACCESS_GRANT' THEN p_target_id END;
    IF (p_target_type = 'VENDOR' AND NOT EXISTS (
            SELECT 1 FROM public.vendors v
            WHERE v.id = p_target_id AND v.tenant_id = p_tenant_id))
       OR (p_target_type = 'FOURTH_PARTY' AND NOT EXISTS (
            SELECT 1 FROM public.fourth_parties f
            WHERE f.id = p_target_id AND f.tenant_id = p_tenant_id))
       OR (p_target_type = 'ARRANGEMENT' AND NOT EXISTS (
            SELECT 1 FROM public.third_party_arrangements a
            WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id))
       OR (p_target_type = 'INTERNAL_SYSTEM' AND NOT EXISTS (
            SELECT 1 FROM public.internal_systems s
            WHERE s.id = p_target_id AND s.tenant_id = p_tenant_id))
       OR (p_target_type = 'ACCESS_GRANT' AND NOT EXISTS (
            SELECT 1 FROM public.access_grants g
            WHERE g.id = p_target_id AND g.tenant_id = p_tenant_id)) THEN
        RAISE EXCEPTION 'target not found in tenant';
    END IF;
    IF p_owner_user_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
          AND m.status = 'active') THEN
        RAISE EXCEPTION 'monitoring owner is not an active member of the tenant'
            USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM public.monitoring_records m
               WHERE m.tenant_id = p_tenant_id AND m.status = 'ACTIVE'
                 AND m.target_type = p_target_type
                 AND COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                              m.internal_system_id, m.access_grant_id) = p_target_id) THEN
        RAISE EXCEPTION 'an active monitoring record already exists for this target';
    END IF;
    -- The partial unique indexes are the real guard under concurrency; the
    -- precheck above only produces the friendlier message in the common case.
    -- First review is due one cadence interval after creation.
    INSERT INTO public.monitoring_records (
        tenant_id, target_type, vendor_id, fourth_party_id, arrangement_id,
        internal_system_id, access_grant_id, owner_user_id, cadence, notes,
        next_review_at, created_by_user_id)
    VALUES (
        p_tenant_id, p_target_type, v_vendor_id, v_fourth_party_id,
        v_arrangement_id, v_internal_system_id, v_access_grant_id,
        p_owner_user_id, p_cadence, p_notes,
        (CURRENT_DATE + (CASE p_cadence
            WHEN 'WEEKLY' THEN interval '7 days'
            WHEN 'MONTHLY' THEN interval '1 month'
            WHEN 'QUARTERLY' THEN interval '3 months'
            WHEN 'SEMIANNUALLY' THEN interval '6 months'
            ELSE interval '1 year' END))::date, p_actor_id)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_monitoring_record(uuid, text, uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_monitoring_record(uuid, text, uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.create_monitoring_record(uuid, text, uuid, uuid, text, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.update_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_owner_user_id uuid, p_cadence text, p_notes text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_manager boolean;
    v_record public.monitoring_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    v_manager := v_role IN ('owner', 'admin');
    IF p_cadence IS NULL OR p_cadence NOT IN
        ('WEEKLY', 'MONTHLY', 'QUARTERLY', 'SEMIANNUALLY', 'ANNUALLY') THEN
        RAISE EXCEPTION 'unknown cadence' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status = 'CLOSED' THEN
        RAISE EXCEPTION 'a closed monitoring record cannot be edited' USING ERRCODE = '22023';
    END IF;
    IF NOT v_manager AND p_actor_id <> v_record.owner_user_id
       AND p_actor_id <> v_record.created_by_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner, its creator, or a manager can edit this record';
    END IF;
    IF p_owner_user_id IS NULL THEN
        RAISE EXCEPTION 'monitoring owner is required' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id <> v_record.owner_user_id THEN
        IF NOT v_manager THEN
            RAISE EXCEPTION 'only a manager (owner or admin) can reassign the monitoring owner';
        END IF;
        IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
            RAISE EXCEPTION 'a reason is required to reassign the monitoring owner'
                USING ERRCODE = '22023';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM public.memberships m
                       WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
                         AND m.status = 'active') THEN
            RAISE EXCEPTION 'monitoring owner is not an active member of the tenant'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF p_cadence <> v_record.cadence
       AND (p_reason IS NULL OR pg_catalog.btrim(p_reason) = '') THEN
        RAISE EXCEPTION 'a reason is required to change the cadence' USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id = v_record.owner_user_id
       AND p_cadence = v_record.cadence
       AND p_notes IS NOT DISTINCT FROM v_record.notes THEN
        RETURN false;
    END IF;
    UPDATE public.monitoring_records
    SET owner_user_id = p_owner_user_id,
        cadence = p_cadence,
        notes = p_notes,
        -- A cadence change re-derives the next review from the last review
        -- (or creation, before the first review) at the new interval.
        next_review_at = CASE WHEN p_cadence <> v_record.cadence
            THEN (COALESCE(v_record.last_reviewed_at, v_record.created_at::date)
                  + (CASE p_cadence
            WHEN 'WEEKLY' THEN interval '7 days'
            WHEN 'MONTHLY' THEN interval '1 month'
            WHEN 'QUARTERLY' THEN interval '3 months'
            WHEN 'SEMIANNUALLY' THEN interval '6 months'
            ELSE interval '1 year' END))::date
            ELSE next_review_at END,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_monitoring_record(uuid, uuid, int, uuid, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_monitoring_record(uuid, uuid, int, uuid, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_monitoring_record(uuid, uuid, int, uuid, text, text, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.pause_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status NOT IN ('ACTIVE') THEN
        RAISE EXCEPTION 'this monitoring record cannot be paused from its current status'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can do this';
    END IF;
    UPDATE public.monitoring_records
    SET status = 'PAUSED', version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) TO validexia_app;
ALTER FUNCTION public.pause_monitoring_record(uuid, uuid, int, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.close_monitoring_record(p_tenant_id uuid, p_monitoring_id uuid, p_expected_version int, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the monitoring record changed since it was read';
    END IF;
    IF v_record.status NOT IN ('ACTIVE', 'PAUSED') THEN
        RAISE EXCEPTION 'this monitoring record cannot be closed from its current status'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can do this';
    END IF;
    UPDATE public.monitoring_records
    SET status = 'CLOSED', version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) TO validexia_app;
ALTER FUNCTION public.close_monitoring_record(uuid, uuid, int, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.list_monitoring_reviews(p_tenant_id uuid, p_monitoring_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, monitoring_id uuid, outcome text, notes text,
    reviewed_by_user_id uuid, reviewed_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT r.id, r.tenant_id, r.monitoring_id, r.outcome, r.notes,
           r.reviewed_by_user_id, r.reviewed_at
    FROM public.monitoring_reviews r
    WHERE r.tenant_id = p_tenant_id AND r.monitoring_id = p_monitoring_id
    ORDER BY r.reviewed_at, r.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_monitoring_reviews(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_monitoring_reviews(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_monitoring_reviews(uuid, uuid, int, int) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.create_monitoring_review(p_tenant_id uuid, p_monitoring_id uuid, p_outcome text, p_notes text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_record public.monitoring_records%ROWTYPE;
    v_id uuid;
    v_cadence text;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_outcome IS NULL OR p_outcome NOT IN
        ('NO_CHANGE', 'ISSUE_IDENTIFIED', 'FOLLOW_UP_REQUIRED') THEN
        RAISE EXCEPTION 'unknown review outcome' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'monitoring record not found in tenant';
    END IF;
    IF v_record.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'only an active monitoring record can be reviewed'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin') AND p_actor_id <> v_record.owner_user_id THEN
        RAISE EXCEPTION 'only the monitoring owner or a manager can complete this review';
    END IF;
    INSERT INTO public.monitoring_reviews (
        tenant_id, monitoring_id, outcome, notes, reviewed_by_user_id)
    VALUES (p_tenant_id, p_monitoring_id, p_outcome, p_notes, p_actor_id)
    RETURNING id INTO v_id;
    -- Atomic with the review row: last/next review move together. Next is
    -- the review date plus one cadence interval, computed in the database.
    v_cadence := v_record.cadence;
    UPDATE public.monitoring_records
    SET last_reviewed_at = CURRENT_DATE,
        next_review_at = (CURRENT_DATE + (CASE v_cadence
            WHEN 'WEEKLY' THEN interval '7 days'
            WHEN 'MONTHLY' THEN interval '1 month'
            WHEN 'QUARTERLY' THEN interval '3 months'
            WHEN 'SEMIANNUALLY' THEN interval '6 months'
            ELSE interval '1 year' END))::date,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_monitoring_id AND tenant_id = p_tenant_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_monitoring_review(uuid, uuid, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_monitoring_review(uuid, uuid, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.create_monitoring_review(uuid, uuid, text, text, uuid) OWNER TO validexia_monitoring_owner;

-- ---------------------------------------------------------------------------
-- Risk event reads.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.list_risk_events(p_tenant_id uuid, p_status text, p_severity text, p_event_type text, p_source_type text, p_target_type text, p_owner_user_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, title text, description text, event_type text,
    severity text, status text, source_type text, source_action text,
    source_reference text, target_type text, target_id uuid, target_label text,
    vendor_id uuid, fourth_party_id uuid, arrangement_id uuid,
    internal_system_id uuid, access_grant_id uuid,
    monitoring_id uuid, finding_id uuid, finding_title text,
    remediation_plan_id uuid, remediation_title text,
    owner_user_id uuid, reporter_user_id uuid, notes text,
    detected_at timestamptz, observed_at timestamptz, version int,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF p_status IS NOT NULL AND p_status NOT IN
        ('NEW', 'TRIAGED', 'IN_REVIEW', 'RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE') THEN
        RAISE EXCEPTION 'unknown risk event status' USING ERRCODE = '22023';
    END IF;
    IF p_severity IS NOT NULL AND p_severity NOT IN
        ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL', 'UNASSESSED') THEN
        RAISE EXCEPTION 'unknown severity' USING ERRCODE = '22023';
    END IF;
    IF p_event_type IS NOT NULL AND p_event_type NOT IN
        ('FOURTH_PARTY_RELATIONSHIP_CHANGE', 'ARRANGEMENT_ASSOCIATION_CHANGE',
         'ACCESS_GRANT_CHANGE', 'ASSESSMENT_FINDING', 'MONITORING_REVIEW_ISSUE',
         'EXTERNAL_OBSERVATION', 'OTHER') THEN
        RAISE EXCEPTION 'unknown risk event type' USING ERRCODE = '22023';
    END IF;
    IF p_source_type IS NOT NULL AND p_source_type NOT IN
        ('INTERNAL_DOMAIN_EVENT', 'MANUAL_OBSERVATION') THEN
        RAISE EXCEPTION 'unknown source type' USING ERRCODE = '22023';
    END IF;
    IF p_target_type IS NOT NULL AND p_target_type NOT IN
        ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    RETURN QUERY
    SELECT e.id, e.tenant_id, e.title, e.description, e.event_type,
           e.severity, e.status, e.source_type, e.source_action,
           e.source_reference, e.target_type,
           COALESCE(e.vendor_id, e.fourth_party_id, e.arrangement_id,
                    e.internal_system_id, e.access_grant_id),
           COALESCE(v.name, fp.name, a.service_name, s.name,
                    CASE WHEN e.access_grant_id IS NOT NULL
                         THEN COALESCE(gv.name, 'Vendor') || ' -> '
                              || COALESCE(gs.name, 'System') END),
           e.vendor_id, e.fourth_party_id, e.arrangement_id,
           e.internal_system_id, e.access_grant_id,
           e.monitoring_id, e.finding_id, f.title,
           e.remediation_plan_id, rp.title,
           e.owner_user_id, e.reporter_user_id, e.notes,
           e.detected_at, e.observed_at, e.version,
           e.submission_version, e.submitted_by_user_id, e.submitted_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links l
            WHERE l.tenant_id = e.tenant_id AND l.target_type = 'RISK_EVENT'
              AND l.target_id = e.id AND l.unlinked_at IS NULL),
           e.created_at, e.updated_at
    FROM public.risk_events e
    LEFT JOIN public.vendors v
      ON v.tenant_id = e.tenant_id AND v.id = e.vendor_id
    LEFT JOIN public.fourth_parties fp
      ON fp.tenant_id = e.tenant_id AND fp.id = e.fourth_party_id
    LEFT JOIN public.third_party_arrangements a
      ON a.tenant_id = e.tenant_id AND a.id = e.arrangement_id
    LEFT JOIN public.internal_systems s
      ON s.tenant_id = e.tenant_id AND s.id = e.internal_system_id
    LEFT JOIN public.access_grants g
      ON g.tenant_id = e.tenant_id AND g.id = e.access_grant_id
    LEFT JOIN public.vendors gv
      ON gv.tenant_id = g.tenant_id AND gv.id = g.vendor_id
    LEFT JOIN public.internal_systems gs
      ON gs.tenant_id = g.tenant_id AND gs.id = g.internal_system_id
    LEFT JOIN public.assessment_findings f
      ON f.tenant_id = e.tenant_id AND f.id = e.finding_id
    LEFT JOIN public.remediation_plans rp
      ON rp.tenant_id = e.tenant_id AND rp.id = e.remediation_plan_id
    WHERE e.tenant_id = p_tenant_id
      AND (p_status IS NULL OR e.status = p_status)
      AND (p_severity IS NULL OR e.severity = p_severity)
      AND (p_event_type IS NULL OR e.event_type = p_event_type)
      AND (p_source_type IS NULL OR e.source_type = p_source_type)
      AND (p_target_type IS NULL OR e.target_type = p_target_type)
      AND (p_owner_user_id IS NULL OR e.owner_user_id = p_owner_user_id)
    ORDER BY e.created_at DESC, e.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_risk_events(uuid, text, text, text, text, text, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_risk_events(uuid, text, text, text, text, text, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_risk_events(uuid, text, text, text, text, text, uuid, int, int) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.get_risk_event(p_tenant_id uuid, p_risk_event_id uuid)
RETURNS TABLE (
    id uuid, tenant_id uuid, title text, description text, event_type text,
    severity text, status text, source_type text, source_action text,
    source_reference text, target_type text, target_id uuid, target_label text,
    vendor_id uuid, fourth_party_id uuid, arrangement_id uuid,
    internal_system_id uuid, access_grant_id uuid,
    monitoring_id uuid, finding_id uuid, finding_title text,
    remediation_plan_id uuid, remediation_title text,
    owner_user_id uuid, reporter_user_id uuid, notes text,
    detected_at timestamptz, observed_at timestamptz, version int,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT e.id, e.tenant_id, e.title, e.description, e.event_type,
           e.severity, e.status, e.source_type, e.source_action,
           e.source_reference, e.target_type,
           COALESCE(e.vendor_id, e.fourth_party_id, e.arrangement_id,
                    e.internal_system_id, e.access_grant_id),
           COALESCE(v.name, fp.name, a.service_name, s.name,
                    CASE WHEN e.access_grant_id IS NOT NULL
                         THEN COALESCE(gv.name, 'Vendor') || ' -> '
                              || COALESCE(gs.name, 'System') END),
           e.vendor_id, e.fourth_party_id, e.arrangement_id,
           e.internal_system_id, e.access_grant_id,
           e.monitoring_id, e.finding_id, f.title,
           e.remediation_plan_id, rp.title,
           e.owner_user_id, e.reporter_user_id, e.notes,
           e.detected_at, e.observed_at, e.version,
           e.submission_version, e.submitted_by_user_id, e.submitted_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links l
            WHERE l.tenant_id = e.tenant_id AND l.target_type = 'RISK_EVENT'
              AND l.target_id = e.id AND l.unlinked_at IS NULL),
           e.created_at, e.updated_at
    FROM public.risk_events e
    LEFT JOIN public.vendors v
      ON v.tenant_id = e.tenant_id AND v.id = e.vendor_id
    LEFT JOIN public.fourth_parties fp
      ON fp.tenant_id = e.tenant_id AND fp.id = e.fourth_party_id
    LEFT JOIN public.third_party_arrangements a
      ON a.tenant_id = e.tenant_id AND a.id = e.arrangement_id
    LEFT JOIN public.internal_systems s
      ON s.tenant_id = e.tenant_id AND s.id = e.internal_system_id
    LEFT JOIN public.access_grants g
      ON g.tenant_id = e.tenant_id AND g.id = e.access_grant_id
    LEFT JOIN public.vendors gv
      ON gv.tenant_id = g.tenant_id AND gv.id = g.vendor_id
    LEFT JOIN public.internal_systems gs
      ON gs.tenant_id = g.tenant_id AND gs.id = g.internal_system_id
    LEFT JOIN public.assessment_findings f
      ON f.tenant_id = e.tenant_id AND f.id = e.finding_id
    LEFT JOIN public.remediation_plans rp
      ON rp.tenant_id = e.tenant_id AND rp.id = e.remediation_plan_id
    WHERE e.tenant_id = p_tenant_id AND e.id = p_risk_event_id;
END $$;
REVOKE ALL ON FUNCTION public.get_risk_event(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_risk_event(uuid, uuid) TO validexia_app;
ALTER FUNCTION public.get_risk_event(uuid, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.list_risk_events_for_monitoring(p_tenant_id uuid, p_monitoring_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, title text, description text, event_type text,
    severity text, status text, source_type text, source_action text,
    source_reference text, target_type text, target_id uuid, target_label text,
    vendor_id uuid, fourth_party_id uuid, arrangement_id uuid,
    internal_system_id uuid, access_grant_id uuid,
    monitoring_id uuid, finding_id uuid, finding_title text,
    remediation_plan_id uuid, remediation_title text,
    owner_user_id uuid, reporter_user_id uuid, notes text,
    detected_at timestamptz, observed_at timestamptz, version int,
    submission_version int, submitted_by_user_id uuid, submitted_at timestamptz,
    evidence_count bigint, created_at timestamptz, updated_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_record public.monitoring_records%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    SELECT * INTO v_record
    FROM public.monitoring_records m
    WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    RETURN QUERY
    SELECT e.id, e.tenant_id, e.title, e.description, e.event_type,
           e.severity, e.status, e.source_type, e.source_action,
           e.source_reference, e.target_type,
           COALESCE(e.vendor_id, e.fourth_party_id, e.arrangement_id,
                    e.internal_system_id, e.access_grant_id),
           COALESCE(v.name, fp.name, a.service_name, s.name,
                    CASE WHEN e.access_grant_id IS NOT NULL
                         THEN COALESCE(gv.name, 'Vendor') || ' -> '
                              || COALESCE(gs.name, 'System') END),
           e.vendor_id, e.fourth_party_id, e.arrangement_id,
           e.internal_system_id, e.access_grant_id,
           e.monitoring_id, e.finding_id, f.title,
           e.remediation_plan_id, rp.title,
           e.owner_user_id, e.reporter_user_id, e.notes,
           e.detected_at, e.observed_at, e.version,
           e.submission_version, e.submitted_by_user_id, e.submitted_at,
           (SELECT pg_catalog.count(*) FROM public.document_evidence_links l
            WHERE l.tenant_id = e.tenant_id AND l.target_type = 'RISK_EVENT'
              AND l.target_id = e.id AND l.unlinked_at IS NULL),
           e.created_at, e.updated_at
    FROM public.risk_events e
    LEFT JOIN public.vendors v
      ON v.tenant_id = e.tenant_id AND v.id = e.vendor_id
    LEFT JOIN public.fourth_parties fp
      ON fp.tenant_id = e.tenant_id AND fp.id = e.fourth_party_id
    LEFT JOIN public.third_party_arrangements a
      ON a.tenant_id = e.tenant_id AND a.id = e.arrangement_id
    LEFT JOIN public.internal_systems s
      ON s.tenant_id = e.tenant_id AND s.id = e.internal_system_id
    LEFT JOIN public.access_grants g
      ON g.tenant_id = e.tenant_id AND g.id = e.access_grant_id
    LEFT JOIN public.vendors gv
      ON gv.tenant_id = g.tenant_id AND gv.id = g.vendor_id
    LEFT JOIN public.internal_systems gs
      ON gs.tenant_id = g.tenant_id AND gs.id = g.internal_system_id
    LEFT JOIN public.assessment_findings f
      ON f.tenant_id = e.tenant_id AND f.id = e.finding_id
    LEFT JOIN public.remediation_plans rp
      ON rp.tenant_id = e.tenant_id AND rp.id = e.remediation_plan_id
    WHERE e.tenant_id = p_tenant_id
      AND (e.monitoring_id = p_monitoring_id
           OR (e.target_type = v_record.target_type
               AND COALESCE(e.vendor_id, e.fourth_party_id, e.arrangement_id,
                            e.internal_system_id, e.access_grant_id)
                   = COALESCE(v_record.vendor_id, v_record.fourth_party_id,
                              v_record.arrangement_id, v_record.internal_system_id,
                              v_record.access_grant_id)))
    ORDER BY e.created_at DESC, e.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_risk_events_for_monitoring(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_risk_events_for_monitoring(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_risk_events_for_monitoring(uuid, uuid, int, int) OWNER TO validexia_monitoring_owner;

-- ---------------------------------------------------------------------------
-- Risk event manual entry and lifecycle. The manual function hard-codes
-- MANUAL_OBSERVATION and the reporter = authenticated actor: there is no
-- parameter through which a client could impersonate an internal event.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.create_manual_risk_event(p_tenant_id uuid, p_title text, p_description text, p_event_type text, p_severity text, p_target_type text, p_target_id uuid, p_monitoring_id uuid, p_finding_id uuid, p_remediation_plan_id uuid, p_observed_at timestamptz, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_vendor_id uuid;
    v_fourth_party_id uuid;
    v_arrangement_id uuid;
    v_internal_system_id uuid;
    v_access_grant_id uuid;
    v_monitoring public.monitoring_records%ROWTYPE;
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
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    IF p_event_type IS NULL OR p_event_type NOT IN ('EXTERNAL_OBSERVATION', 'OTHER') THEN
        RAISE EXCEPTION 'manual risk events must be EXTERNAL_OBSERVATION or OTHER'
            USING ERRCODE = '22023';
    END IF;
    IF p_severity IS NOT NULL AND p_severity NOT IN
        ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL', 'UNASSESSED') THEN
        RAISE EXCEPTION 'unknown severity' USING ERRCODE = '22023';
    END IF;
    IF p_observed_at IS NOT NULL
       AND p_observed_at > pg_catalog.now() + interval '1 day' THEN
        RAISE EXCEPTION 'observed date cannot be in the future' USING ERRCODE = '22023';
    END IF;
    IF p_target_type IS NULL OR p_target_type NOT IN
        ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    IF p_target_id IS NULL THEN
        RAISE EXCEPTION 'target id is required' USING ERRCODE = '22023';
    END IF;
    v_vendor_id := CASE WHEN p_target_type = 'VENDOR' THEN p_target_id END;
    v_fourth_party_id := CASE WHEN p_target_type = 'FOURTH_PARTY' THEN p_target_id END;
    v_arrangement_id := CASE WHEN p_target_type = 'ARRANGEMENT' THEN p_target_id END;
    v_internal_system_id := CASE WHEN p_target_type = 'INTERNAL_SYSTEM' THEN p_target_id END;
    v_access_grant_id := CASE WHEN p_target_type = 'ACCESS_GRANT' THEN p_target_id END;
    IF (p_target_type = 'VENDOR' AND NOT EXISTS (
            SELECT 1 FROM public.vendors v
            WHERE v.id = p_target_id AND v.tenant_id = p_tenant_id))
       OR (p_target_type = 'FOURTH_PARTY' AND NOT EXISTS (
            SELECT 1 FROM public.fourth_parties f
            WHERE f.id = p_target_id AND f.tenant_id = p_tenant_id))
       OR (p_target_type = 'ARRANGEMENT' AND NOT EXISTS (
            SELECT 1 FROM public.third_party_arrangements a
            WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id))
       OR (p_target_type = 'INTERNAL_SYSTEM' AND NOT EXISTS (
            SELECT 1 FROM public.internal_systems s
            WHERE s.id = p_target_id AND s.tenant_id = p_tenant_id))
       OR (p_target_type = 'ACCESS_GRANT' AND NOT EXISTS (
            SELECT 1 FROM public.access_grants g
            WHERE g.id = p_target_id AND g.tenant_id = p_tenant_id)) THEN
        RAISE EXCEPTION 'target not found in tenant';
    END IF;
    IF p_monitoring_id IS NOT NULL THEN
        SELECT * INTO v_monitoring
        FROM public.monitoring_records m
        WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'monitoring record not found in tenant';
        END IF;
        IF v_monitoring.target_type <> p_target_type
           OR COALESCE(v_monitoring.vendor_id, v_monitoring.fourth_party_id,
                       v_monitoring.arrangement_id, v_monitoring.internal_system_id,
                       v_monitoring.access_grant_id) <> p_target_id THEN
            RAISE EXCEPTION 'monitoring record is for a different target'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    IF p_finding_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.assessment_findings f
        WHERE f.id = p_finding_id AND f.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'finding not found in tenant';
    END IF;
    IF p_remediation_plan_id IS NOT NULL THEN
        IF NOT EXISTS (SELECT 1 FROM public.remediation_plans rp
                       WHERE rp.id = p_remediation_plan_id AND rp.tenant_id = p_tenant_id) THEN
            RAISE EXCEPTION 'remediation plan not found in tenant';
        END IF;
        IF p_finding_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM public.remediation_plans rp
            WHERE rp.id = p_remediation_plan_id AND rp.tenant_id = p_tenant_id
              AND rp.finding_id = p_finding_id) THEN
            RAISE EXCEPTION 'remediation plan is for a different finding'
                USING ERRCODE = '22023';
        END IF;
    END IF;
    INSERT INTO public.risk_events (
        tenant_id, title, description, event_type, severity, status,
        source_type, target_type, vendor_id, fourth_party_id, arrangement_id,
        internal_system_id, access_grant_id, monitoring_id, finding_id,
        remediation_plan_id, reporter_user_id, observed_at)
    VALUES (
        p_tenant_id, pg_catalog.btrim(p_title), p_description, p_event_type,
        COALESCE(p_severity, 'UNASSESSED'), 'NEW', 'MANUAL_OBSERVATION',
        p_target_type, v_vendor_id, v_fourth_party_id, v_arrangement_id,
        v_internal_system_id, v_access_grant_id, p_monitoring_id, p_finding_id,
        p_remediation_plan_id, p_actor_id, p_observed_at)
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.create_manual_risk_event(uuid, text, text, text, text, text, uuid, uuid, uuid, uuid, timestamptz, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.create_manual_risk_event(uuid, text, text, text, text, text, uuid, uuid, uuid, uuid, timestamptz, uuid) TO validexia_app;
ALTER FUNCTION public.create_manual_risk_event(uuid, text, text, text, text, text, uuid, uuid, uuid, uuid, timestamptz, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.update_risk_event(p_tenant_id uuid, p_risk_event_id uuid, p_expected_version int, p_title text, p_description text, p_severity text, p_notes text, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_manager boolean;
    v_event public.risk_events%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    v_manager := v_role IN ('owner', 'admin');
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    IF p_severity IS NULL OR p_severity NOT IN
        ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL', 'UNASSESSED') THEN
        RAISE EXCEPTION 'unknown severity' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_event
    FROM public.risk_events e
    WHERE e.id = p_risk_event_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk event not found in tenant';
    END IF;
    IF v_event.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the risk event changed since it was read';
    END IF;
    IF v_event.status IN ('RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE') THEN
        RAISE EXCEPTION 'a terminal risk event cannot be edited; reopen it first'
            USING ERRCODE = '22023';
    END IF;
    IF NOT v_manager
       AND p_actor_id IS DISTINCT FROM v_event.owner_user_id
       AND p_actor_id IS DISTINCT FROM v_event.reporter_user_id THEN
        RAISE EXCEPTION 'only the event owner, its reporter, or a manager can edit this event';
    END IF;
    IF p_severity <> v_event.severity
       AND (p_reason IS NULL OR pg_catalog.btrim(p_reason) = '') THEN
        RAISE EXCEPTION 'a reason is required to change severity' USING ERRCODE = '22023';
    END IF;
    IF pg_catalog.btrim(p_title) = v_event.title
       AND p_description IS NOT DISTINCT FROM v_event.description
       AND p_severity = v_event.severity
       AND p_notes IS NOT DISTINCT FROM v_event.notes THEN
        RETURN false;
    END IF;
    -- Material change: any pending submission is cleared (stale protection).
    UPDATE public.risk_events
    SET title = pg_catalog.btrim(p_title),
        description = p_description,
        severity = p_severity,
        notes = p_notes,
        submitted_by_user_id = NULL,
        submitted_at = NULL,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_risk_event_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.update_risk_event(uuid, uuid, int, text, text, text, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.update_risk_event(uuid, uuid, int, text, text, text, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.update_risk_event(uuid, uuid, int, text, text, text, text, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.assign_risk_event(p_tenant_id uuid, p_risk_event_id uuid, p_expected_version int, p_owner_user_id uuid, p_reason text, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_event public.risk_events%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'only a manager (owner or admin) can assign a risk event';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required to assign a risk event' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_event
    FROM public.risk_events e
    WHERE e.id = p_risk_event_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk event not found in tenant';
    END IF;
    IF v_event.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the risk event changed since it was read';
    END IF;
    IF v_event.status IN ('RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE') THEN
        RAISE EXCEPTION 'a terminal risk event cannot be assigned; reopen it first'
            USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.user_id = p_owner_user_id AND m.tenant_id = p_tenant_id
          AND m.status = 'active') THEN
        RAISE EXCEPTION 'event owner is not an active member of the tenant'
            USING ERRCODE = '22023';
    END IF;
    IF p_owner_user_id IS NOT DISTINCT FROM v_event.owner_user_id THEN
        RETURN false;
    END IF;
    -- Material change: any pending submission is cleared (stale protection).
    UPDATE public.risk_events
    SET owner_user_id = p_owner_user_id,
        submitted_by_user_id = NULL,
        submitted_at = NULL,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_risk_event_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.assign_risk_event(uuid, uuid, int, uuid, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.assign_risk_event(uuid, uuid, int, uuid, text, uuid) TO validexia_app;
ALTER FUNCTION public.assign_risk_event(uuid, uuid, int, uuid, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.triage_risk_event(p_tenant_id uuid, p_risk_event_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_event public.risk_events%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    SELECT * INTO v_event
    FROM public.risk_events e
    WHERE e.id = p_risk_event_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk event not found in tenant';
    END IF;
    IF v_event.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the risk event changed since it was read';
    END IF;
    IF v_event.status <> 'NEW' THEN
        RAISE EXCEPTION 'only a new risk event can be triaged' USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin')
       AND p_actor_id IS DISTINCT FROM v_event.owner_user_id THEN
        RAISE EXCEPTION 'only the event owner or a manager can triage this event';
    END IF;
    UPDATE public.risk_events
    SET status = 'TRIAGED', version = version + 1, updated_at = pg_catalog.now()
    WHERE id = p_risk_event_id AND tenant_id = p_tenant_id;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.triage_risk_event(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.triage_risk_event(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.triage_risk_event(uuid, uuid, int, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.submit_risk_event(p_tenant_id uuid, p_risk_event_id uuid, p_expected_version int, p_actor_id uuid)
RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_event public.risk_events%ROWTYPE;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    SELECT * INTO v_event
    FROM public.risk_events e
    WHERE e.id = p_risk_event_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk event not found in tenant';
    END IF;
    IF v_event.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the risk event changed since it was read';
    END IF;
    IF v_event.status NOT IN ('TRIAGED', 'IN_REVIEW') THEN
        RAISE EXCEPTION 'only a triaged or in-review risk event can be submitted'
            USING ERRCODE = '22023';
    END IF;
    IF v_event.submitted_by_user_id IS NOT NULL THEN
        RAISE EXCEPTION 'this risk event already has a pending submission'
            USING ERRCODE = '22023';
    END IF;
    IF v_role NOT IN ('owner', 'admin')
       AND p_actor_id IS DISTINCT FROM v_event.owner_user_id THEN
        RAISE EXCEPTION 'only the event owner or a manager can submit this event';
    END IF;
    UPDATE public.risk_events
    SET status = 'IN_REVIEW',
        submission_version = submission_version + 1,
        submitted_by_user_id = p_actor_id,
        submitted_at = pg_catalog.now(),
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_risk_event_id AND tenant_id = p_tenant_id
    RETURNING submission_version INTO v_event.submission_version;
    RETURN v_event.submission_version;
END $$;
REVOKE ALL ON FUNCTION public.submit_risk_event(uuid, uuid, int, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.submit_risk_event(uuid, uuid, int, uuid) TO validexia_app;
ALTER FUNCTION public.submit_risk_event(uuid, uuid, int, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.decide_risk_event(p_tenant_id uuid, p_risk_event_id uuid, p_expected_version int, p_decision_type text, p_reason text, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_event public.risk_events%ROWTYPE;
    v_previous uuid;
    v_decision_id uuid;
    v_new_status text;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS NULL
        OR pg_catalog.btrim(pg_catalog.current_setting('app.user_id', true)) = ''
        OR NOT pg_catalog.pg_input_is_valid(pg_catalog.current_setting('app.user_id', true), 'uuid') THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF v_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'deciding requires an owner or admin role in this tenant';
    END IF;
    IF p_decision_type IS NULL OR p_decision_type NOT IN
        ('RESOLVE', 'ACCEPT_RISK', 'FALSE_POSITIVE', 'REOPEN') THEN
        RAISE EXCEPTION 'unknown decision type' USING ERRCODE = '22023';
    END IF;
    IF p_reason IS NULL OR pg_catalog.btrim(p_reason) = '' THEN
        RAISE EXCEPTION 'a reason is required for every decision' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_event
    FROM public.risk_events e
    WHERE e.id = p_risk_event_id AND e.tenant_id = p_tenant_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'risk event not found in tenant';
    END IF;
    IF v_event.version <> p_expected_version THEN
        RAISE EXCEPTION 'stale version: the risk event changed since it was read';
    END IF;
    IF p_decision_type = 'REOPEN' THEN
        IF v_event.status NOT IN ('RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE') THEN
            RAISE EXCEPTION 'only a terminal risk event can be reopened'
                USING ERRCODE = '22023';
        END IF;
        SELECT d.id INTO v_previous
        FROM public.risk_event_decisions d
        WHERE d.tenant_id = p_tenant_id AND d.risk_event_id = p_risk_event_id
        ORDER BY d.decided_at DESC, d.id DESC
        LIMIT 1;
        IF v_previous IS NULL THEN
            RAISE EXCEPTION 'a terminal risk event without a decision cannot be reopened'
                USING ERRCODE = '22023';
        END IF;
        v_new_status := 'IN_REVIEW';
    ELSE
        IF v_event.submitted_by_user_id IS NULL THEN
            RAISE EXCEPTION 'there is no pending submission to decide on'
                USING ERRCODE = '22023';
        END IF;
        IF p_actor_id = v_event.submitted_by_user_id
           OR p_actor_id IS NOT DISTINCT FROM v_event.owner_user_id
           OR p_actor_id IS NOT DISTINCT FROM v_event.reporter_user_id THEN
            RAISE EXCEPTION 'self-decision is not allowed: the reporter, submitter, and event owner cannot decide this event';
        END IF;
        v_previous := NULL;
        v_new_status := CASE p_decision_type
            WHEN 'RESOLVE' THEN 'RESOLVED'
            WHEN 'ACCEPT_RISK' THEN 'ACCEPTED'
            ELSE 'FALSE_POSITIVE'
        END;
    END IF;
    INSERT INTO public.risk_event_decisions (
        tenant_id, risk_event_id, decision_type, reason, decided_by_user_id,
        submission_version, previous_status, previous_decision_id)
    VALUES (
        p_tenant_id, p_risk_event_id, p_decision_type, pg_catalog.btrim(p_reason),
        p_actor_id, v_event.submission_version, v_event.status, v_previous)
    RETURNING id INTO v_decision_id;
    UPDATE public.risk_events
    SET status = v_new_status,
        submitted_by_user_id = NULL,
        submitted_at = NULL,
        version = version + 1,
        updated_at = pg_catalog.now()
    WHERE id = p_risk_event_id AND tenant_id = p_tenant_id;
    RETURN v_decision_id;
END $$;
REVOKE ALL ON FUNCTION public.decide_risk_event(uuid, uuid, int, text, text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.decide_risk_event(uuid, uuid, int, text, text, uuid) TO validexia_app;
ALTER FUNCTION public.decide_risk_event(uuid, uuid, int, text, text, uuid) OWNER TO validexia_monitoring_owner;
CREATE FUNCTION public.list_risk_event_decisions(p_tenant_id uuid, p_risk_event_id uuid, p_limit int, p_offset int)
RETURNS TABLE (
    id uuid, tenant_id uuid, risk_event_id uuid, event_title text,
    event_status text, decision_type text, reason text,
    decided_by_user_id uuid, decided_at timestamptz,
    submission_version int, previous_status text, previous_decision_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch';
    END IF;
    RETURN QUERY
    SELECT d.id, d.tenant_id, d.risk_event_id, e.title, e.status,
           d.decision_type, d.reason, d.decided_by_user_id, d.decided_at,
           d.submission_version, d.previous_status, d.previous_decision_id
    FROM public.risk_event_decisions d
    JOIN public.risk_events e
      ON e.tenant_id = d.tenant_id AND e.id = d.risk_event_id
    WHERE d.tenant_id = p_tenant_id
      AND (p_risk_event_id IS NULL OR d.risk_event_id = p_risk_event_id)
    ORDER BY d.decided_at, d.id
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 500)
    OFFSET GREATEST(COALESCE(p_offset, 0), 0);
END $$;
REVOKE ALL ON FUNCTION public.list_risk_event_decisions(uuid, uuid, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_risk_event_decisions(uuid, uuid, int, int) TO validexia_app;
ALTER FUNCTION public.list_risk_event_decisions(uuid, uuid, int, int) OWNER TO validexia_monitoring_owner;

-- ---------------------------------------------------------------------------
-- Internal generation. Called by the application inside the source change's
-- transaction. Inserts ONLY when an ACTIVE monitoring record exists for the
-- target (or the explicitly named record is active and matches the target);
-- otherwise returns NULL and inserts nothing. Idempotent on
-- (tenant_id, source_event_key): a duplicate occurrence is a no-op. The
-- event-type / source-action / target-type allowlist is enforced here so a
-- direct function call cannot invent a mapping.
-- ---------------------------------------------------------------------------
CREATE FUNCTION public.record_system_risk_event(p_tenant_id uuid, p_event_type text, p_source_action text, p_source_event_key text, p_source_reference text, p_title text, p_description text, p_target_type text, p_target_id uuid, p_monitoring_id uuid, p_finding_id uuid, p_actor_id uuid)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_role text;
    v_vendor_id uuid;
    v_fourth_party_id uuid;
    v_arrangement_id uuid;
    v_internal_system_id uuid;
    v_access_grant_id uuid;
    v_monitoring_id uuid;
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
    IF p_actor_id IS DISTINCT FROM pg_catalog.current_setting('app.user_id', true)::uuid THEN
        RAISE EXCEPTION 'actor context mismatch';
    END IF;
    SELECT m.role INTO v_role
    FROM public.memberships m
    WHERE m.user_id = p_actor_id AND m.tenant_id = p_tenant_id AND m.status = 'active';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'actor is not an active member of the tenant';
    END IF;
    IF p_title IS NULL OR pg_catalog.btrim(p_title) = '' THEN
        RAISE EXCEPTION 'title is required' USING ERRCODE = '22023';
    END IF;
    IF p_source_event_key IS NULL OR pg_catalog.btrim(p_source_event_key) = '' THEN
        RAISE EXCEPTION 'source event key is required' USING ERRCODE = '22023';
    END IF;
    IF NOT (
        (p_event_type = 'MONITORING_REVIEW_ISSUE'
         AND p_source_action = 'MONITORING_REVIEW_RECORDED')
        OR (p_event_type = 'FOURTH_PARTY_RELATIONSHIP_CHANGE'
            AND p_target_type = 'FOURTH_PARTY'
            AND p_source_action IN ('VENDOR_FOURTH_PARTY_CONFIRMED',
                'VENDOR_FOURTH_PARTY_REVOKED', 'VENDOR_FOURTH_PARTY_ENDED',
                'FOURTH_PARTY_CONFIRMED', 'FOURTH_PARTY_REVOKED',
                'FOURTH_PARTY_ENDED'))
        OR (p_event_type = 'ARRANGEMENT_ASSOCIATION_CHANGE'
            AND p_target_type = 'ARRANGEMENT'
            AND p_source_action IN ('ARRANGEMENT_FOURTH_PARTY_CONFIRMED',
                'ARRANGEMENT_FOURTH_PARTY_REVOKED',
                'ARRANGEMENT_FOURTH_PARTY_ENDED'))
        OR (p_event_type = 'ACCESS_GRANT_CHANGE'
            AND p_target_type = 'ACCESS_GRANT'
            AND p_source_action IN ('ACCESS_GRANT_CONFIRMED', 'ACCESS_GRANT_REVOKED',
                'ACCESS_GRANT_SUSPENDED', 'ACCESS_GRANT_REINSTATED',
                'ACCESS_GRANT_REJECTED'))
        OR (p_event_type = 'ASSESSMENT_FINDING'
            AND p_target_type = 'VENDOR'
            AND p_source_action = 'ASSESSMENT_FINDING_DECIDED')
    ) THEN
        RAISE EXCEPTION 'unsupported risk event mapping' USING ERRCODE = '22023';
    END IF;
    IF p_target_type IS NULL OR p_target_type NOT IN
        ('VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT') THEN
        RAISE EXCEPTION 'unknown target type' USING ERRCODE = '22023';
    END IF;
    IF p_target_id IS NULL THEN
        RAISE EXCEPTION 'target id is required' USING ERRCODE = '22023';
    END IF;
    v_vendor_id := CASE WHEN p_target_type = 'VENDOR' THEN p_target_id END;
    v_fourth_party_id := CASE WHEN p_target_type = 'FOURTH_PARTY' THEN p_target_id END;
    v_arrangement_id := CASE WHEN p_target_type = 'ARRANGEMENT' THEN p_target_id END;
    v_internal_system_id := CASE WHEN p_target_type = 'INTERNAL_SYSTEM' THEN p_target_id END;
    v_access_grant_id := CASE WHEN p_target_type = 'ACCESS_GRANT' THEN p_target_id END;
    IF (p_target_type = 'VENDOR' AND NOT EXISTS (
            SELECT 1 FROM public.vendors v
            WHERE v.id = p_target_id AND v.tenant_id = p_tenant_id))
       OR (p_target_type = 'FOURTH_PARTY' AND NOT EXISTS (
            SELECT 1 FROM public.fourth_parties f
            WHERE f.id = p_target_id AND f.tenant_id = p_tenant_id))
       OR (p_target_type = 'ARRANGEMENT' AND NOT EXISTS (
            SELECT 1 FROM public.third_party_arrangements a
            WHERE a.id = p_target_id AND a.tenant_id = p_tenant_id))
       OR (p_target_type = 'INTERNAL_SYSTEM' AND NOT EXISTS (
            SELECT 1 FROM public.internal_systems s
            WHERE s.id = p_target_id AND s.tenant_id = p_tenant_id))
       OR (p_target_type = 'ACCESS_GRANT' AND NOT EXISTS (
            SELECT 1 FROM public.access_grants g
            WHERE g.id = p_target_id AND g.tenant_id = p_tenant_id)) THEN
        RAISE EXCEPTION 'target not found in tenant';
    END IF;
    IF p_finding_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.assessment_findings f
        WHERE f.id = p_finding_id AND f.tenant_id = p_tenant_id) THEN
        RAISE EXCEPTION 'finding not found in tenant';
    END IF;
    -- Active-monitoring gate. An explicitly named record (monitoring review
    -- issue) must itself be ACTIVE and for this target; otherwise the one
    -- ACTIVE record for the target is used. No active record, no event.
    IF p_monitoring_id IS NOT NULL THEN
        SELECT m.id INTO v_monitoring_id
        FROM public.monitoring_records m
        WHERE m.id = p_monitoring_id AND m.tenant_id = p_tenant_id
          AND m.status = 'ACTIVE' AND m.target_type = p_target_type
          AND COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                       m.internal_system_id, m.access_grant_id) = p_target_id;
    ELSE
        SELECT m.id INTO v_monitoring_id
        FROM public.monitoring_records m
        WHERE m.tenant_id = p_tenant_id AND m.status = 'ACTIVE'
          AND m.target_type = p_target_type
          AND COALESCE(m.vendor_id, m.fourth_party_id, m.arrangement_id,
                       m.internal_system_id, m.access_grant_id) = p_target_id;
    END IF;
    IF v_monitoring_id IS NULL THEN
        RETURN NULL;
    END IF;
    INSERT INTO public.risk_events (
        tenant_id, title, description, event_type, severity, status,
        source_type, source_action, source_reference, source_event_key,
        target_type, vendor_id, fourth_party_id, arrangement_id,
        internal_system_id, access_grant_id, monitoring_id, finding_id)
    VALUES (
        p_tenant_id, pg_catalog.btrim(p_title), p_description, p_event_type,
        'UNASSESSED', 'NEW', 'INTERNAL_DOMAIN_EVENT', p_source_action,
        p_source_reference, p_source_event_key, p_target_type, v_vendor_id,
        v_fourth_party_id, v_arrangement_id, v_internal_system_id,
        v_access_grant_id, v_monitoring_id, p_finding_id)
    ON CONFLICT (tenant_id, source_event_key)
        WHERE source_event_key IS NOT NULL
        DO NOTHING
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.record_system_risk_event(uuid, text, text, text, text, text, text, text, uuid, uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_system_risk_event(uuid, text, text, text, text, text, text, text, uuid, uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.record_system_risk_event(uuid, text, text, text, text, text, text, text, uuid, uuid, uuid, uuid) OWNER TO validexia_monitoring_owner;

-- ---------------------------------------------------------------------------
-- Evidence target extension (M3.12): RISK_EVENT and MONITORING_RECORD join
-- the target types. The three V25 functions are replaced with identical
-- bodies plus the new branches; vendor consistency resolves through the
-- event/record vendor target when there is one. Linking/unlinking evidence
-- on a risk event with a pending submission clears that submission
-- (material change), which needs a narrow column grant to the documents
-- owner; the FORCE RLS policy still binds it to the tenant context.
-- ---------------------------------------------------------------------------

ALTER TABLE public.document_evidence_links
    DROP CONSTRAINT IF EXISTS document_evidence_links_target_type_check;
ALTER TABLE public.document_evidence_links
    ADD CONSTRAINT document_evidence_links_target_type_check
    CHECK (target_type IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                           'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD'));

GRANT SELECT ON public.risk_events TO validexia_documents_owner;
GRANT SELECT ON public.monitoring_records TO validexia_documents_owner;
GRANT UPDATE (submitted_by_user_id, submitted_at, version, updated_at)
    ON public.risk_events TO validexia_documents_owner;
CREATE OR REPLACE FUNCTION public.link_document_evidence(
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
       OR p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                                'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD') THEN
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
    ELSIF p_target_type = 'REMEDIATION_PLAN' THEN
        SELECT a.vendor_id INTO v_target_vendor
        FROM public.remediation_plans p
        JOIN public.assessment_findings f
          ON f.tenant_id = p.tenant_id AND f.id = p.finding_id
        JOIN public.assessments a
          ON a.tenant_id = f.tenant_id AND a.id = f.assessment_id
        WHERE p.id = p_target_id AND p.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'remediation plan not found in tenant';
        END IF;
    ELSIF p_target_type = 'RISK_EVENT' THEN
        SELECT e.vendor_id INTO v_target_vendor
        FROM public.risk_events e
        WHERE e.id = p_target_id AND e.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'risk event not found in tenant';
        END IF;
    ELSIF p_target_type = 'MONITORING_RECORD' THEN
        SELECT m.vendor_id INTO v_target_vendor
        FROM public.monitoring_records m
        WHERE m.id = p_target_id AND m.tenant_id = p_tenant_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'monitoring record not found in tenant';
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
    -- Material change to a submitted plan: withdraw the submission so the
    -- reviewer never decides on a different evidence set than was submitted.
    IF p_target_type = 'RISK_EVENT' THEN
        -- Material change to an event with a pending submission: clear it so
        -- the decider never judges a different evidence set than submitted.
        UPDATE public.risk_events
        SET submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_target_id AND tenant_id = p_tenant_id
          AND submitted_by_user_id IS NOT NULL;
    END IF;
    IF p_target_type = 'REMEDIATION_PLAN' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = p_target_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    END IF;
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.link_document_evidence(uuid, uuid, text, uuid, uuid) OWNER TO validexia_documents_owner;
CREATE OR REPLACE FUNCTION public.unlink_document_evidence(
    p_tenant_id uuid, p_link_id uuid, p_actor_id uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_actor uuid;
    v_unlinked_at timestamptz;
    v_target_type text;
    v_target_id uuid;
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
    SELECT e.unlinked_at, e.target_type, e.target_id
    INTO v_unlinked_at, v_target_type, v_target_id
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
    IF v_target_type = 'RISK_EVENT' THEN
        UPDATE public.risk_events
        SET submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = v_target_id AND tenant_id = p_tenant_id
          AND submitted_by_user_id IS NOT NULL;
    END IF;
    IF v_target_type = 'REMEDIATION_PLAN' THEN
        UPDATE public.remediation_plans
        SET status = 'IN_PROGRESS',
            submitted_by_user_id = NULL,
            submitted_at = NULL,
            version = version + 1,
            updated_at = pg_catalog.now()
        WHERE id = v_target_id AND tenant_id = p_tenant_id
          AND status = 'SUBMITTED_FOR_REVIEW';
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) TO validexia_app;
ALTER FUNCTION public.unlink_document_evidence(uuid, uuid, uuid) OWNER TO validexia_documents_owner;
CREATE OR REPLACE FUNCTION public.list_documents_page(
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
       AND p_target_type NOT IN ('VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY',
                                 'REMEDIATION_PLAN', 'RISK_EVENT', 'MONITORING_RECORD') THEN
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
