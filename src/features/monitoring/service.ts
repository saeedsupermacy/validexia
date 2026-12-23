// src/features/monitoring/service.ts
import {
 monitoringApi,
 riskEventsApi,
 type ApiMonitoringDetail,
 type ApiMonitoringRecord,
 type ApiMonitoringReview,
 type ApiRiskEvent,
 type ApiRiskEventDecision,
 type ApiRiskEventDetail,
 type CreateEventBody,
 type CreateRecordBody,
 type EventDecisionType,
 type EventListQuery,
 type RecordListQuery,
 type ReviewOutcome,
 type TargetType,
 type UpdateEventBody,
 type UpdateRecordBody,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';
import { vendorsApi } from '../vendors/api';
import { fourthPartiesApi } from '../fourth-parties/api';
import { arrangementsApi } from '../arrangements/api';
import { internalSystemsApi } from '../internal-systems/api';
import { accessGrantsApi } from '../access-grants/api';

/**
 * Adapter seam between the Monitoring / Risk Events UI and the real backend
 * (M3.14). No demo data and no fallback: loads surface honestly, server
 * records are validated before rendering, and mutations are reflected only
 * after the server confirms them.
 */

export const HONEST_NOTICE =
 'Monitoring records track review ownership and cadence. Risk events are generated from supported changes within Validexia or entered by users. External continuous monitoring is not enabled.';

export const TARGET_TYPE_LABELS: Record<string, string> = {
 VENDOR: 'Vendor',
 FOURTH_PARTY: 'Fourth party',
 ARRANGEMENT: 'Arrangement',
 INTERNAL_SYSTEM: 'Internal system',
 ACCESS_GRANT: 'Access grant',
};

export const RECORD_STATUS_LABELS: Record<string, string> = {
 ACTIVE: 'Active',
 PAUSED: 'Paused',
 CLOSED: 'Closed',
};

export const CADENCE_LABELS: Record<string, string> = {
 WEEKLY: 'Weekly',
 MONTHLY: 'Monthly',
 QUARTERLY: 'Quarterly',
 SEMIANNUALLY: 'Semiannually',
 ANNUALLY: 'Annually',
};

export const REVIEW_OUTCOME_LABELS: Record<string, string> = {
 NO_CHANGE: 'No change',
 ISSUE_IDENTIFIED: 'Issue identified',
 FOLLOW_UP_REQUIRED: 'Follow-up required',
};

export const EVENT_STATUS_LABELS: Record<string, string> = {
 NEW: 'New',
 TRIAGED: 'Triaged',
 IN_REVIEW: 'In review',
 RESOLVED: 'Resolved',
 ACCEPTED: 'Risk accepted',
 FALSE_POSITIVE: 'False positive',
};

export const EVENT_TYPE_LABELS: Record<string, string> = {
 FOURTH_PARTY_RELATIONSHIP_CHANGE: 'Fourth-party relationship change',
 ARRANGEMENT_ASSOCIATION_CHANGE: 'Arrangement association change',
 ACCESS_GRANT_CHANGE: 'Access grant change',
 ASSESSMENT_FINDING: 'Assessment finding',
 MONITORING_REVIEW_ISSUE: 'Monitoring review issue',
 EXTERNAL_OBSERVATION: 'External observation (user-reported)',
 OTHER: 'Other (user-reported)',
};

export const SEVERITY_LABELS: Record<string, string> = {
 LOW: 'Low',
 MEDIUM: 'Medium',
 HIGH: 'High',
 CRITICAL: 'Critical',
 UNASSESSED: 'Unassessed',
};

export const SOURCE_TYPE_LABELS: Record<string, string> = {
 INTERNAL_DOMAIN_EVENT: 'Generated within Validexia',
 MANUAL_OBSERVATION: 'User-reported',
};

export const EVENT_DECISION_LABELS: Record<string, string> = {
 RESOLVE: 'Resolved',
 ACCEPT_RISK: 'Risk accepted',
 FALSE_POSITIVE: 'False positive',
 REOPEN: 'Reopened',
};

export function isManager(tenant: TenantContext | null): boolean {
 return tenant !== null && (tenant.role === 'owner' || tenant.role === 'admin');
}

export function userLabel(userId: string | null, tenant: TenantContext | null): string {
 if (!userId) return 'Unassigned';
 if (tenant && userId === tenant.userId) return 'You';
 return `User ${userId.slice(0, 8)}…`;
}

export function formatDate(isoDate: string | null): string {
 if (!isoDate) return '—';
 const date = new Date(`${isoDate}T00:00:00`);
 return Number.isNaN(date.getTime()) ? isoDate : date.toLocaleDateString();
}

export function formatInstant(iso: string | null): string {
 if (!iso) return '—';
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object') throw new Error(`${what} is not an object`);
 return raw as Record<string, unknown>;
}

function requireString(record: Record<string, unknown>, field: string, what: string): string {
 const value = record[field];
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function nullableString(record: Record<string, unknown>, field: string, what: string): string | null {
 const value = record[field];
 if (value === null || value === undefined) return null;
 if (typeof value !== 'string') throw new Error(`${what} has an invalid ${field}`);
 return value;
}

function requireNumber(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value)) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function requireBoolean(record: Record<string, unknown>, field: string, what: string): boolean {
 const value = record[field];
 if (typeof value !== 'boolean') throw new Error(`${what} is missing a valid ${field}`);
 return value;
}

function requireEnum(
 record: Record<string, unknown>,
 field: string,
 labels: Record<string, string>,
 what: string,
): string {
 const value = requireString(record, field, what);
 if (!(value in labels)) throw new Error(`${what} has an unknown ${field} ${value}`);
 return value;
}

/** Fail-closed validation of one server monitoring record. */
export function parseRecord(raw: unknown): ApiMonitoringRecord {
 const what = 'monitoring record';
 const record = asRecord(raw, what);
 return {
 id: requireString(record, 'id', what),
 tenantId: requireString(record, 'tenantId', what),
 targetType: requireEnum(record, 'targetType', TARGET_TYPE_LABELS, what) as ApiMonitoringRecord['targetType'],
 targetId: requireString(record, 'targetId', what),
 targetLabel: nullableString(record, 'targetLabel', what),
 vendorId: nullableString(record, 'vendorId', what),
 fourthPartyId: nullableString(record, 'fourthPartyId', what),
 arrangementId: nullableString(record, 'arrangementId', what),
 internalSystemId: nullableString(record, 'internalSystemId', what),
 accessGrantId: nullableString(record, 'accessGrantId', what),
 ownerUserId: requireString(record, 'ownerUserId', what),
 status: requireEnum(record, 'status', RECORD_STATUS_LABELS, what) as ApiMonitoringRecord['status'],
 cadence: requireEnum(record, 'cadence', CADENCE_LABELS, what) as ApiMonitoringRecord['cadence'],
 notes: nullableString(record, 'notes', what),
 lastReviewedAt: nullableString(record, 'lastReviewedAt', what),
 nextReviewAt: requireString(record, 'nextReviewAt', what),
 overdue: requireBoolean(record, 'overdue', what),
 createdByUserId: requireString(record, 'createdByUserId', what),
 version: requireNumber(record, 'version', what),
 reviewCount: requireNumber(record, 'reviewCount', what),
 openEventCount: requireNumber(record, 'openEventCount', what),
 evidenceCount: requireNumber(record, 'evidenceCount', what),
 createdAt: requireString(record, 'createdAt', what),
 updatedAt: requireString(record, 'updatedAt', what),
 };
}

export function parseReview(raw: unknown): ApiMonitoringReview {
 const what = 'monitoring review record';
 const record = asRecord(raw, what);
 return {
 id: requireString(record, 'id', what),
 tenantId: requireString(record, 'tenantId', what),
 monitoringId: requireString(record, 'monitoringId', what),
 outcome: requireEnum(record, 'outcome', REVIEW_OUTCOME_LABELS, what) as ApiMonitoringReview['outcome'],
 notes: nullableString(record, 'notes', what),
 reviewedByUserId: requireString(record, 'reviewedByUserId', what),
 reviewedAt: requireString(record, 'reviewedAt', what),
 };
}

/** Fail-closed validation of one server risk event. */
export function parseEvent(raw: unknown): ApiRiskEvent {
 const what = 'risk event record';
 const record = asRecord(raw, what);
 return {
 id: requireString(record, 'id', what),
 tenantId: requireString(record, 'tenantId', what),
 title: requireString(record, 'title', what),
 description: nullableString(record, 'description', what),
 eventType: requireEnum(record, 'eventType', EVENT_TYPE_LABELS, what) as ApiRiskEvent['eventType'],
 severity: requireEnum(record, 'severity', SEVERITY_LABELS, what) as ApiRiskEvent['severity'],
 status: requireEnum(record, 'status', EVENT_STATUS_LABELS, what) as ApiRiskEvent['status'],
 sourceType: requireEnum(record, 'sourceType', SOURCE_TYPE_LABELS, what) as ApiRiskEvent['sourceType'],
 sourceAction: nullableString(record, 'sourceAction', what),
 sourceReference: nullableString(record, 'sourceReference', what),
 targetType: requireEnum(record, 'targetType', TARGET_TYPE_LABELS, what) as ApiRiskEvent['targetType'],
 targetId: requireString(record, 'targetId', what),
 targetLabel: nullableString(record, 'targetLabel', what),
 vendorId: nullableString(record, 'vendorId', what),
 fourthPartyId: nullableString(record, 'fourthPartyId', what),
 arrangementId: nullableString(record, 'arrangementId', what),
 internalSystemId: nullableString(record, 'internalSystemId', what),
 accessGrantId: nullableString(record, 'accessGrantId', what),
 monitoringId: nullableString(record, 'monitoringId', what),
 findingId: nullableString(record, 'findingId', what),
 findingTitle: nullableString(record, 'findingTitle', what),
 remediationPlanId: nullableString(record, 'remediationPlanId', what),
 remediationTitle: nullableString(record, 'remediationTitle', what),
 ownerUserId: nullableString(record, 'ownerUserId', what),
 reporterUserId: nullableString(record, 'reporterUserId', what),
 notes: nullableString(record, 'notes', what),
 detectedAt: requireString(record, 'detectedAt', what),
 observedAt: nullableString(record, 'observedAt', what),
 version: requireNumber(record, 'version', what),
 submissionVersion: requireNumber(record, 'submissionVersion', what),
 submittedByUserId: nullableString(record, 'submittedByUserId', what),
 submittedAt: nullableString(record, 'submittedAt', what),
 evidenceCount: requireNumber(record, 'evidenceCount', what),
 createdAt: requireString(record, 'createdAt', what),
 updatedAt: requireString(record, 'updatedAt', what),
 };
}

export function parseDecision(raw: unknown): ApiRiskEventDecision {
 const what = 'risk event decision record';
 const record = asRecord(raw, what);
 return {
 id: requireString(record, 'id', what),
 tenantId: requireString(record, 'tenantId', what),
 riskEventId: requireString(record, 'riskEventId', what),
 eventTitle: requireString(record, 'eventTitle', what),
 eventStatus: requireString(record, 'eventStatus', what),
 decisionType: requireEnum(record, 'decisionType', EVENT_DECISION_LABELS, what) as ApiRiskEventDecision['decisionType'],
 reason: requireString(record, 'reason', what),
 decidedByUserId: requireString(record, 'decidedByUserId', what),
 decidedAt: requireString(record, 'decidedAt', what),
 submissionVersion: requireNumber(record, 'submissionVersion', what),
 previousStatus: requireString(record, 'previousStatus', what),
 previousDecisionId: nullableString(record, 'previousDecisionId', what),
 };
}

export function parseRecordDetail(raw: unknown): ApiMonitoringDetail {
 const record = asRecord(raw, 'monitoring record detail');
 if (!Array.isArray(record.reviews)) throw new Error('monitoring detail is missing its reviews');
 if (!Array.isArray(record.relatedEvents)) throw new Error('monitoring detail is missing its related events');
 return {
 record: parseRecord(record.record),
 reviews: record.reviews.map(parseReview),
 relatedEvents: record.relatedEvents.map(parseEvent),
 };
}

export function parseEventDetail(raw: unknown): ApiRiskEventDetail {
 const record = asRecord(raw, 'risk event detail');
 if (!Array.isArray(record.decisions)) throw new Error('risk event detail is missing its decisions');
 return {
 event: parseEvent(record.event),
 decisions: record.decisions.map(parseDecision),
 };
}

export async function loadRecords(
 query: RecordListQuery,
 signal?: AbortSignal,
): Promise<{ records: ApiMonitoringRecord[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 const records = await monitoringApi.listRecords(query, signal);
 if (!Array.isArray(records)) throw new Error('monitoring record list is not an array');
 return { records: records.map(parseRecord), tenant };
}

export async function loadRecordDetail(monitoringId: string, signal?: AbortSignal): Promise<ApiMonitoringDetail> {
 await ensureTenantContext(signal);
 return parseRecordDetail(await monitoringApi.getRecord(monitoringId, signal));
}

export async function createRecord(body: CreateRecordBody): Promise<ApiMonitoringRecord> {
 await ensureTenantContext();
 return parseRecord(await monitoringApi.createRecord(body));
}

export async function updateRecord(monitoringId: string, body: UpdateRecordBody): Promise<ApiMonitoringRecord> {
 await ensureTenantContext();
 return parseRecord(await monitoringApi.updateRecord(monitoringId, body));
}

export async function createReview(
 monitoringId: string,
 outcome: ReviewOutcome,
 notes: string | null,
): Promise<ApiMonitoringDetail> {
 await ensureTenantContext();
 return parseRecordDetail(await monitoringApi.createReview(monitoringId, outcome, notes));
}

export async function pauseRecord(monitoringId: string, expectedVersion: number, reason: string): Promise<ApiMonitoringRecord> {
 await ensureTenantContext();
 return parseRecord(await monitoringApi.pauseRecord(monitoringId, expectedVersion, reason));
}

export async function closeRecord(monitoringId: string, expectedVersion: number, reason: string): Promise<ApiMonitoringRecord> {
 await ensureTenantContext();
 return parseRecord(await monitoringApi.closeRecord(monitoringId, expectedVersion, reason));
}

export async function loadEvents(
 query: EventListQuery,
 signal?: AbortSignal,
): Promise<{ events: ApiRiskEvent[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 const events = await riskEventsApi.listEvents(query, signal);
 if (!Array.isArray(events)) throw new Error('risk event list is not an array');
 return { events: events.map(parseEvent), tenant };
}

export async function loadEventDetail(riskEventId: string, signal?: AbortSignal): Promise<ApiRiskEventDetail> {
 await ensureTenantContext(signal);
 return parseEventDetail(await riskEventsApi.getEvent(riskEventId, signal));
}

export async function createEvent(body: CreateEventBody): Promise<ApiRiskEvent> {
 await ensureTenantContext();
 return parseEvent(await riskEventsApi.createEvent(body));
}

export async function updateEvent(riskEventId: string, body: UpdateEventBody): Promise<ApiRiskEvent> {
 await ensureTenantContext();
 return parseEvent(await riskEventsApi.updateEvent(riskEventId, body));
}

export async function assignEvent(
 riskEventId: string,
 expectedVersion: number,
 ownerUserId: string | null,
 reason: string,
): Promise<ApiRiskEvent> {
 await ensureTenantContext();
 return parseEvent(await riskEventsApi.assignEvent(riskEventId, expectedVersion, ownerUserId, reason));
}

export async function triageEvent(riskEventId: string, expectedVersion: number): Promise<ApiRiskEvent> {
 await ensureTenantContext();
 return parseEvent(await riskEventsApi.triageEvent(riskEventId, expectedVersion));
}

export async function submitEvent(riskEventId: string, expectedVersion: number): Promise<ApiRiskEvent> {
 await ensureTenantContext();
 return parseEvent(await riskEventsApi.submitEvent(riskEventId, expectedVersion));
}

export async function decideEvent(
 riskEventId: string,
 expectedVersion: number,
 decisionType: EventDecisionType,
 reason: string,
): Promise<ApiRiskEventDetail> {
 await ensureTenantContext();
 return parseEventDetail(await riskEventsApi.decideEvent(riskEventId, expectedVersion, decisionType, reason));
}

export interface TargetOption {
 id: string;
 label: string;
}

/**
 * Real tenant records a monitoring record or manual event can target, from
 * each module's own API. Labels are display only; the server re-validates
 * existence and tenant.
 */
export async function loadTargetOptions(
 targetType: TargetType,
 signal?: AbortSignal,
): Promise<TargetOption[]> {
 await ensureTenantContext(signal);
 switch (targetType) {
 case 'VENDOR': {
 const vendors = await vendorsApi.list(signal);
 return vendors.map(vendor => ({ id: vendor.id, label: `${vendor.name} (${vendor.code})` }));
 }
 case 'FOURTH_PARTY': {
 const parties = await fourthPartiesApi.list(undefined, 100, 0, signal);
 return parties.map(party => ({ id: party.id, label: `${party.name} — ${party.status}` }));
 }
 case 'ARRANGEMENT': {
 const arrangements = await arrangementsApi.list(signal);
 return arrangements.map(arrangement => ({
 id: arrangement.id,
 label: `${arrangement.serviceName} — ${arrangement.materiality}`,
 }));
 }
 case 'INTERNAL_SYSTEM': {
 const systems = await internalSystemsApi.list(signal);
 return systems.map(system => ({ id: system.id, label: `${system.name} — ${system.status}` }));
 }
 case 'ACCESS_GRANT': {
 const grants = await accessGrantsApi.list({}, signal);
 return grants.map(grant => ({
 id: grant.id,
 label: `Grant ${grant.id.slice(0, 8)}… — ${grant.privilegeLevel}, ${grant.lifecycleStatus}`,
 }));
 }
 }
}

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
