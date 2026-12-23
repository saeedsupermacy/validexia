// src/features/remediation/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors RemediationController / RemediationData
 * (backend, /api/v1/remediation) field for field (M3.13). A plan remediates
 * one APPROVED finding; actions are work items; decisions are the append-only
 * human record. Completed actions never auto-close a plan, and evidence
 * (linked through the documents API as REMEDIATION_PLAN) never proves
 * resolution. The decider/submitter are always server-recorded from the
 * authenticated actor — no request body carries them.
 */

export type PlanStatus =
 | 'OPEN' | 'IN_PROGRESS' | 'SUBMITTED_FOR_REVIEW' | 'REOPENED' | 'CLOSED' | 'RISK_ACCEPTED';
export type ActionStatus = 'NOT_STARTED' | 'IN_PROGRESS' | 'COMPLETED' | 'BLOCKED';
export type DecisionType = 'CLOSE_COMPLETED' | 'ACCEPT_RISK' | 'REJECT_SUBMISSION' | 'REOPEN';

export interface ApiPlan {
 id: string;
 tenantId: string;
 findingId: string;
 assessmentId: string;
 vendorId: string;
 findingTitle: string;
 findingStatus: string;
 severity: string;
 title: string;
 description: string | null;
 status: PlanStatus;
 ownerUserId: string;
 /** ISO date, or null = not scheduled. */
 dueDate: string | null;
 /** Derived server-side; terminal plans are never overdue. */
 overdue: boolean;
 createdByUserId: string;
 version: number;
 submissionVersion: number;
 submittedByUserId: string | null;
 submittedAt: string | null;
 cycle: number;
 actionTotal: number;
 actionCompleted: number;
 actionBlocked: number;
 evidenceCount: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiAction {
 id: string;
 tenantId: string;
 planId: string;
 title: string;
 description: string | null;
 status: ActionStatus;
 ownerUserId: string | null;
 dueDate: string | null;
 overdue: boolean;
 createdByUserId: string;
 version: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiDecision {
 id: string;
 tenantId: string;
 planId: string;
 planTitle: string;
 planStatus: string;
 findingId: string;
 findingTitle: string;
 severity: string;
 decisionType: DecisionType;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
 previousDecisionId: string | null;
}

export interface ApiPlanDetail {
 plan: ApiPlan;
 actions: ApiAction[];
 decisions: ApiDecision[];
}

export interface ApiEligibleFinding {
 findingId: string;
 assessmentId: string;
 vendorId: string;
 title: string;
 severity: string;
 findingType: string;
 status: string;
 decidedAt: string | null;
 hasActivePlan: boolean;
 activePlanId: string | null;
}

export interface PlanListQuery {
 status?: string;
 ownerUserId?: string;
 severity?: string;
 dueBefore?: string;
 overdue?: boolean;
}

export interface CreatePlanBody {
 findingId: string;
 title: string;
 description: string | null;
 ownerUserId: string;
 dueDate: string | null;
}

export interface UpdatePlanBody {
 expectedVersion: number;
 title: string;
 description: string | null;
 ownerUserId: string;
 dueDate: string | null;
 status: string;
 reason: string | null;
}

export interface CreateActionBody {
 title: string;
 description: string | null;
 ownerUserId: string | null;
 dueDate: string | null;
}

export interface UpdateActionBody {
 expectedVersion: number;
 title: string;
 description: string | null;
 ownerUserId: string | null;
 dueDate: string | null;
 status: string;
 reason: string | null;
}

export const remediationApi = {
 listPlans: (query: PlanListQuery = {}, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (query.status) params.status = query.status;
 if (query.ownerUserId) params.ownerUserId = query.ownerUserId;
 if (query.severity) params.severity = query.severity;
 if (query.dueBefore) params.dueBefore = query.dueBefore;
 if (query.overdue !== undefined) params.overdue = String(query.overdue);
 return api.get<ApiPlan[]>('/remediation/plans', { params, signal });
 },

 eligibleFindings: (signal?: AbortSignal) =>
 api.get<ApiEligibleFinding[]>('/remediation/eligible-findings', { signal }),

 createPlan: (body: CreatePlanBody) => api.post<ApiPlan>('/remediation/plans', body),

 getPlan: (planId: string, signal?: AbortSignal) =>
 api.get<ApiPlanDetail>(`/remediation/plans/${planId}`, { signal }),

 updatePlan: (planId: string, body: UpdatePlanBody) =>
 api.patch<ApiPlan>(`/remediation/plans/${planId}`, body),

 createAction: (planId: string, body: CreateActionBody) =>
 api.post<ApiAction>(`/remediation/plans/${planId}/actions`, body),

 updateAction: (planId: string, actionId: string, body: UpdateActionBody) =>
 api.patch<ApiAction>(`/remediation/plans/${planId}/actions/${actionId}`, body),

 submit: (planId: string, expectedVersion: number) =>
 api.post<ApiPlan>(`/remediation/plans/${planId}/submit`, { expectedVersion }),

 decide: (planId: string, expectedVersion: number, decisionType: DecisionType, reason: string) =>
 api.post<ApiPlanDetail>(`/remediation/plans/${planId}/decisions`, {
 expectedVersion,
 decisionType,
 reason,
 }),

 decisionHistory: (limit = 100, offset = 0, signal?: AbortSignal) =>
 api.get<ApiDecision[]>('/remediation/decisions', {
 params: { limit: String(limit), offset: String(offset) },
 signal,
 }),
};
