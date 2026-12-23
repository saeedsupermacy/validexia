// src/features/monitoring/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors MonitoringController / RiskEventsController
 * (backend, /api/v1/monitoring and /api/v1/risk-events) field for field
 * (M3.14). Monitoring records track review ownership and cadence. Risk
 * events are generated from supported changes within Validexia or entered by
 * users. External continuous monitoring is not enabled. The reporter,
 * submitter, and decider are always server-recorded from the authenticated
 * actor — no request body carries them, and manual entry cannot impersonate
 * an internal event.
 */

export type TargetType = 'VENDOR' | 'FOURTH_PARTY' | 'ARRANGEMENT' | 'INTERNAL_SYSTEM' | 'ACCESS_GRANT';
export type RecordStatus = 'ACTIVE' | 'PAUSED' | 'CLOSED';
export type Cadence = 'WEEKLY' | 'MONTHLY' | 'QUARTERLY' | 'SEMIANNUALLY' | 'ANNUALLY';
export type ReviewOutcome = 'NO_CHANGE' | 'ISSUE_IDENTIFIED' | 'FOLLOW_UP_REQUIRED';
export type EventStatus = 'NEW' | 'TRIAGED' | 'IN_REVIEW' | 'RESOLVED' | 'ACCEPTED' | 'FALSE_POSITIVE';
export type EventType =
 | 'FOURTH_PARTY_RELATIONSHIP_CHANGE' | 'ARRANGEMENT_ASSOCIATION_CHANGE'
 | 'ACCESS_GRANT_CHANGE' | 'ASSESSMENT_FINDING' | 'MONITORING_REVIEW_ISSUE'
 | 'EXTERNAL_OBSERVATION' | 'OTHER';
export type Severity = 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL' | 'UNASSESSED';
export type SourceType = 'INTERNAL_DOMAIN_EVENT' | 'MANUAL_OBSERVATION';
export type EventDecisionType = 'RESOLVE' | 'ACCEPT_RISK' | 'FALSE_POSITIVE' | 'REOPEN';

export interface ApiMonitoringRecord {
 id: string;
 tenantId: string;
 targetType: TargetType;
 targetId: string;
 targetLabel: string | null;
 vendorId: string | null;
 fourthPartyId: string | null;
 arrangementId: string | null;
 internalSystemId: string | null;
 accessGrantId: string | null;
 ownerUserId: string;
 status: RecordStatus;
 cadence: Cadence;
 notes: string | null;
 /** ISO date, or null before the first review. */
 lastReviewedAt: string | null;
 /** ISO date. */
 nextReviewAt: string;
 /** Derived server-side; paused/closed records are never overdue. */
 overdue: boolean;
 createdByUserId: string;
 version: number;
 reviewCount: number;
 openEventCount: number;
 evidenceCount: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiMonitoringReview {
 id: string;
 tenantId: string;
 monitoringId: string;
 outcome: ReviewOutcome;
 notes: string | null;
 reviewedByUserId: string;
 reviewedAt: string;
}

export interface ApiMonitoringDetail {
 record: ApiMonitoringRecord;
 reviews: ApiMonitoringReview[];
 relatedEvents: ApiRiskEvent[];
}

export interface ApiRiskEvent {
 id: string;
 tenantId: string;
 title: string;
 description: string | null;
 eventType: EventType;
 severity: Severity;
 status: EventStatus;
 sourceType: SourceType;
 sourceAction: string | null;
 sourceReference: string | null;
 targetType: TargetType;
 targetId: string;
 targetLabel: string | null;
 vendorId: string | null;
 fourthPartyId: string | null;
 arrangementId: string | null;
 internalSystemId: string | null;
 accessGrantId: string | null;
 monitoringId: string | null;
 findingId: string | null;
 findingTitle: string | null;
 remediationPlanId: string | null;
 remediationTitle: string | null;
 ownerUserId: string | null;
 reporterUserId: string | null;
 notes: string | null;
 detectedAt: string;
 observedAt: string | null;
 version: number;
 submissionVersion: number;
 submittedByUserId: string | null;
 submittedAt: string | null;
 evidenceCount: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiRiskEventDecision {
 id: string;
 tenantId: string;
 riskEventId: string;
 eventTitle: string;
 eventStatus: string;
 decisionType: EventDecisionType;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
 previousStatus: string;
 previousDecisionId: string | null;
}

export interface ApiRiskEventDetail {
 event: ApiRiskEvent;
 decisions: ApiRiskEventDecision[];
}

export interface RecordListQuery {
 targetType?: string;
 ownerUserId?: string;
 status?: string;
 overdue?: boolean;
}

export interface CreateRecordBody {
 targetType: string;
 targetId: string;
 ownerUserId: string;
 cadence: string;
 notes: string | null;
}

export interface UpdateRecordBody {
 expectedVersion: number;
 ownerUserId: string;
 cadence: string;
 notes: string | null;
 reason: string | null;
}

export interface EventListQuery {
 status?: string;
 severity?: string;
 eventType?: string;
 sourceType?: string;
 targetType?: string;
 ownerUserId?: string;
}

export interface CreateEventBody {
 title: string;
 description: string | null;
 eventType: string;
 severity: string | null;
 targetType: string;
 targetId: string;
 monitoringId: string | null;
 findingId: string | null;
 remediationPlanId: string | null;
 observedAt: string | null;
}

export interface UpdateEventBody {
 expectedVersion: number;
 title: string;
 description: string | null;
 severity: string;
 notes: string | null;
 reason: string | null;
}

export const monitoringApi = {
 listRecords: (query: RecordListQuery = {}, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (query.targetType) params.targetType = query.targetType;
 if (query.ownerUserId) params.ownerUserId = query.ownerUserId;
 if (query.status) params.status = query.status;
 if (query.overdue !== undefined) params.overdue = String(query.overdue);
 return api.get<ApiMonitoringRecord[]>('/monitoring', { params, signal });
 },

 createRecord: (body: CreateRecordBody) => api.post<ApiMonitoringRecord>('/monitoring', body),

 getRecord: (monitoringId: string, signal?: AbortSignal) =>
 api.get<ApiMonitoringDetail>(`/monitoring/${monitoringId}`, { signal }),

 updateRecord: (monitoringId: string, body: UpdateRecordBody) =>
 api.patch<ApiMonitoringRecord>(`/monitoring/${monitoringId}`, body),

 createReview: (monitoringId: string, outcome: ReviewOutcome, notes: string | null) =>
 api.post<ApiMonitoringDetail>(`/monitoring/${monitoringId}/reviews`, { outcome, notes }),

 pauseRecord: (monitoringId: string, expectedVersion: number, reason: string) =>
 api.post<ApiMonitoringRecord>(`/monitoring/${monitoringId}/pause`, { expectedVersion, reason }),

 closeRecord: (monitoringId: string, expectedVersion: number, reason: string) =>
 api.post<ApiMonitoringRecord>(`/monitoring/${monitoringId}/close`, { expectedVersion, reason }),
};

export const riskEventsApi = {
 listEvents: (query: EventListQuery = {}, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (query.status) params.status = query.status;
 if (query.severity) params.severity = query.severity;
 if (query.eventType) params.eventType = query.eventType;
 if (query.sourceType) params.sourceType = query.sourceType;
 if (query.targetType) params.targetType = query.targetType;
 if (query.ownerUserId) params.ownerUserId = query.ownerUserId;
 return api.get<ApiRiskEvent[]>('/risk-events', { params, signal });
 },

 createEvent: (body: CreateEventBody) => api.post<ApiRiskEvent>('/risk-events', body),

 getEvent: (riskEventId: string, signal?: AbortSignal) =>
 api.get<ApiRiskEventDetail>(`/risk-events/${riskEventId}`, { signal }),

 updateEvent: (riskEventId: string, body: UpdateEventBody) =>
 api.patch<ApiRiskEvent>(`/risk-events/${riskEventId}`, body),

 assignEvent: (riskEventId: string, expectedVersion: number, ownerUserId: string | null, reason: string) =>
 api.post<ApiRiskEvent>(`/risk-events/${riskEventId}/assign`, { expectedVersion, ownerUserId, reason }),

 triageEvent: (riskEventId: string, expectedVersion: number) =>
 api.post<ApiRiskEvent>(`/risk-events/${riskEventId}/triage`, { expectedVersion }),

 submitEvent: (riskEventId: string, expectedVersion: number) =>
 api.post<ApiRiskEvent>(`/risk-events/${riskEventId}/submit`, { expectedVersion }),

 decideEvent: (riskEventId: string, expectedVersion: number, decisionType: EventDecisionType, reason: string) =>
 api.post<ApiRiskEventDetail>(`/risk-events/${riskEventId}/decisions`, {
 expectedVersion,
 decisionType,
 reason,
 }),
};
