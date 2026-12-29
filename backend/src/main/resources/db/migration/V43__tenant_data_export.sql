-- V43: Tenant data export (M3.54).
--
-- Closes the legal-docs gap: no complete tenant data export existed, only
-- report CSVs. One read-only SECURITY DEFINER function returns the tenant's
-- records as a single jsonb object of named sections, each an array in
-- deterministic (created_at, id) order, bounded by p_max_rows per section
-- (the service refuses oversized exports rather than truncating silently).
--
-- AUTHORITY: active tenant OWNER only, enforced in the database on top of
-- the fail-closed tenant-context guard. Admins/members cannot export.
--
-- EXCLUSIONS by explicit column list (never SELECT *): document file bytes
-- and storage keys, external identity subjects (users.external_subject,
-- invitations.invitee_subject), session/token material (none stored here),
-- and webhook payloads. Evidence quote text and audit details are tenant
-- data and are included; audit hashes are hex-encoded for chain checking.
--
-- TENANCY: existing validexia_reporting_owner (read-only, table-less;
-- already holds SELECT on most source tables from V27). This migration adds
-- SELECT on the remaining export sources plus a tenant-keyed SELECT policy
-- on audit_events for the reporting owner. No new owner role, no direct
-- app grants, pinned search_path, PUBLIC revoked.
--
-- ROLLBACK: forward-only. Undoing means a new migration dropping the
-- function, the audit policy, and the added grants.

GRANT SELECT ON public.tenants TO validexia_reporting_owner;
GRANT SELECT ON public.memberships TO validexia_reporting_owner;
GRANT SELECT ON public.tenant_member_invitations TO validexia_reporting_owner;
GRANT SELECT ON public.assessment_claims TO validexia_reporting_owner;
GRANT SELECT ON public.evidence_records TO validexia_reporting_owner;
GRANT SELECT ON public.evidence_provenance_records TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_controls TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_control_assessments TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_control_assessment_verifications TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_control_assessment_evidence_links TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_risk_input_assessments TO validexia_reporting_owner;
GRANT SELECT ON public.vendor_risk_input_evidence_links TO validexia_reporting_owner;
GRANT SELECT ON public.monitoring_pause_periods TO validexia_reporting_owner;
GRANT SELECT ON public.risk_acceptances TO validexia_reporting_owner;
GRANT SELECT ON public.audit_events TO validexia_reporting_owner;

-- audit_events is FORCE RLS with app/audit-owner policies only; the export
-- reader gets a tenant-context-keyed SELECT policy, nothing broader.
CREATE POLICY audit_select_reporting ON public.audit_events
    FOR SELECT TO validexia_reporting_owner
    USING (tenant_key = pg_catalog.current_setting('app.tenant_id', true));

-- Invitations likewise carry app/directory-owner policies only (V38).
CREATE POLICY tenant_member_invitations_select_reporting
    ON public.tenant_member_invitations
    FOR SELECT TO validexia_reporting_owner
    USING (tenant_id::text = pg_catalog.current_setting('app.tenant_id', true));

CREATE FUNCTION public.export_tenant_data(p_tenant_id uuid, p_actor_id uuid, p_max_rows int)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    v_result jsonb;
BEGIN
    IF pg_catalog.current_setting('app.tenant_id', true) IS DISTINCT FROM p_tenant_id::text THEN
        RAISE EXCEPTION 'tenant context mismatch' USING ERRCODE = '42501';
    END IF;
    IF pg_catalog.current_setting('app.user_id', true) IS DISTINCT FROM p_actor_id::text THEN
        RAISE EXCEPTION 'actor context mismatch' USING ERRCODE = '42501';
    END IF;
    IF p_max_rows IS NULL OR p_max_rows < 1 OR p_max_rows > 100000 THEN
        RAISE EXCEPTION 'invalid export bound' USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.memberships m
        WHERE m.tenant_id = p_tenant_id AND m.user_id = p_actor_id
          AND m.role = 'owner' AND m.status = 'active'
    ) THEN
        RAISE EXCEPTION 'only an active tenant owner may export tenant data'
            USING ERRCODE = '42501';
    END IF;

    SELECT pg_catalog.jsonb_build_object(
        'tenant', (SELECT pg_catalog.to_jsonb(t) FROM (
            SELECT id, name, slug, status, bootstrap_owner_user_id, created_at
            FROM public.tenants WHERE id = p_tenant_id) t),
        'members', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT m.id, m.tenant_id, m.user_id, u.email, u.display_name,
                         m.role, m.status, m.created_at
                  FROM public.memberships m
                  JOIN public.users u ON u.id = m.user_id
                  WHERE m.tenant_id = p_tenant_id
                  ORDER BY m.created_at, m.id LIMIT p_max_rows + 1) x),
        'invitations', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, invited_by_user_id, role, status, created_at,
                         expires_at, accepted_at, accepted_user_id, revoked_at,
                         revoked_by_user_id
                  FROM public.tenant_member_invitations
                  WHERE tenant_id = p_tenant_id
                  ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendors', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, name, legal_name, lei, jurisdiction, code, category, domain, website, description, criticality, criticality_explicit, owner_user_id, status, contract_start, contract_end, tiering_complete, created_at, updated_at FROM public.vendors
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'arrangements', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, service_name, business_function, description, materiality, materiality_basis, owner_user_id, status, start_date, end_date, created_at, updated_at FROM public.third_party_arrangements
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'assessments', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, status, created_by_user_id, created_at, updated_at FROM public.assessments
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'assessmentClaims', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, assessment_id, question_text, answer_text, created_at FROM public.assessment_claims
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'assessmentFindings', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, assessment_id, claim_id, finding_type, severity, title, explanation, evidence_record_id, evidence_page_number, status, decided_by_user_id, decided_at, decision_reason, created_at, updated_at FROM public.assessment_findings
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'documents', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, file_name, file_type, file_size, sha256, processing_status, page_count, uploaded_by_user_id, created_at, updated_at FROM public.documents
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'evidenceRecords', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, document_id, page_number, quote_text, quote_sha256, created_at FROM public.evidence_records
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'evidenceProvenance', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.recorded_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, document_id, issuer_type, issuer_name, issued_on, valid_from, valid_until, scope_limitations, source_reference, record_status, review_status, recorded_by_user_id, recorded_at, reviewed_by_user_id, reviewed_at, review_note, supersedes_id, superseded_at FROM public.evidence_provenance_records
                  WHERE tenant_id = p_tenant_id ORDER BY recorded_at, id LIMIT p_max_rows + 1) x),
        'documentEvidenceLinks', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, document_id, target_type, target_id, linked_by_user_id, unlinked_by_user_id, unlinked_at, created_at FROM public.document_evidence_links
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorRiskInputs', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, dimension, assessment_state, dimension_value, rationale, source_description, assessed_by_user_id, created_at FROM public.vendor_risk_input_assessments
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorRiskInputEvidenceLinks', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, risk_input_assessment_id, evidence_record_id, linked_by_user_id, created_at, unlinked_by_user_id, unlinked_at FROM public.vendor_risk_input_evidence_links
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorControls', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, domain, name, description, created_by_user_id, created_at FROM public.vendor_controls
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorControlAssessments', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, control_id, implementation_status, implementation_rationale, effectiveness_status, effectiveness_rationale, source_description, valid_from, valid_until, assessed_by_user_id, created_at, supersedes_assessment_id FROM public.vendor_control_assessments
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorControlVerifications', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, vendor_id, control_id, assessment_id, decision, rationale, verified_by_user_id, created_at FROM public.vendor_control_assessment_verifications
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'vendorControlEvidenceLinks', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, control_id, assessment_id, evidence_record_id, linked_by_user_id, created_at, unlinked_by_user_id, unlinked_at FROM public.vendor_control_assessment_evidence_links
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'remediationPlans', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, finding_id, title, description, status, owner_user_id, due_date, created_by_user_id, version, submission_version, submitted_by_user_id, submitted_at, cycle, created_at, updated_at FROM public.remediation_plans
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'remediationActions', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, plan_id, title, description, status, owner_user_id, due_date, created_by_user_id, version, created_at, updated_at FROM public.remediation_actions
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'remediationDecisions', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.decided_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, plan_id, decision_type, reason, decided_by_user_id, decided_at, submission_version, previous_decision_id FROM public.remediation_decisions
                  WHERE tenant_id = p_tenant_id ORDER BY decided_at, id LIMIT p_max_rows + 1) x),
        'monitoringRecords', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, target_type, vendor_id, fourth_party_id, arrangement_id, internal_system_id, access_grant_id, owner_user_id, status, cadence, notes, last_reviewed_at, next_review_at, created_by_user_id, version, created_at, updated_at FROM public.monitoring_records
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'monitoringReviews', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.reviewed_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, monitoring_id, outcome, notes, reviewed_by_user_id, reviewed_at FROM public.monitoring_reviews
                  WHERE tenant_id = p_tenant_id ORDER BY reviewed_at, id LIMIT p_max_rows + 1) x),
        'monitoringPausePeriods', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, monitoring_id, legacy_pause, paused_at, paused_by_user_id, pause_reason, resumed_at, resumed_by_user_id, resume_reason, closed_at, closed_by_user_id, close_reason, created_at FROM public.monitoring_pause_periods
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'riskEvents', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.created_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, title, description, event_type, severity, status, source_type, source_action, source_reference, target_type, vendor_id, fourth_party_id, arrangement_id, internal_system_id, access_grant_id, monitoring_id, finding_id, remediation_plan_id, owner_user_id, reporter_user_id, notes, detected_at, observed_at, version, submission_version, submitted_by_user_id, submitted_at, created_at, updated_at FROM public.risk_events
                  WHERE tenant_id = p_tenant_id ORDER BY created_at, id LIMIT p_max_rows + 1) x),
        'riskEventDecisions', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.decided_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, risk_event_id, decision_type, reason, decided_by_user_id, decided_at, submission_version, previous_status, previous_decision_id FROM public.risk_event_decisions
                  WHERE tenant_id = p_tenant_id ORDER BY decided_at, id LIMIT p_max_rows + 1) x),
        'riskAcceptances', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.requested_at, x.id), '[]'::jsonb)
            FROM (SELECT id, tenant_id, target_type, remediation_plan_id, risk_event_id, rationale, compensating_controls, expires_on, status, requested_by_user_id, requested_at, decided_by_user_id, decided_at, decision_reason, revoked_by_user_id, revoked_at, revoke_reason, supersedes_id FROM public.risk_acceptances
                  WHERE tenant_id = p_tenant_id ORDER BY requested_at, id LIMIT p_max_rows + 1) x),
        'auditLog', (SELECT pg_catalog.coalesce(pg_catalog.jsonb_agg(pg_catalog.to_jsonb(x) ORDER BY x.seq), '[]'::jsonb)
            FROM (SELECT id, seq, actor_type, actor_id, action, entity_type, entity_id,
                         details, created_at,
                         pg_catalog.encode(prev_hash, 'hex') AS prev_hash,
                         pg_catalog.encode(event_hash, 'hex') AS event_hash
                  FROM public.audit_events
                  WHERE tenant_key = p_tenant_id::text
                  ORDER BY seq LIMIT p_max_rows + 1) x)
    ) INTO v_result;
    RETURN v_result;
END $$;
REVOKE ALL ON FUNCTION public.export_tenant_data(uuid, uuid, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.export_tenant_data(uuid, uuid, int) TO validexia_app;
ALTER FUNCTION public.export_tenant_data(uuid, uuid, int) OWNER TO validexia_reporting_owner;
