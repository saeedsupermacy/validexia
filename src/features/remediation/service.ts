// src/features/remediation/service.ts
import {
 remediationApi,
 type ApiAction,
 type ApiDecision,
 type ApiEligibleFinding,
 type ApiPlan,
 type ApiPlanDetail,
 type CreateActionBody,
 type CreatePlanBody,
 type DecisionType,
 type PlanListQuery,
 type UpdateActionBody,
 type UpdatePlanBody,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Remediation / Decisions UI and the real backend
 * (M3.13). No demo data and no fallback: loads surface honestly, server
 * records are validated before rendering, and mutations are reflected only
 * after the server confirms them.
 */

export const PLAN_STATUS_LABELS: Record<string, string> = {
 OPEN: 'Open',
 IN_PROGRESS: 'In progress',
 SUBMITTED_FOR_REVIEW: 'Submitted for review',
 REOPENED: 'Reopened',
 CLOSED: 'Closed',
 RISK_ACCEPTED: 'Risk accepted',
};

export const ACTION_STATUS_LABELS: Record<string, string> = {
 NOT_STARTED: 'Not started',
 IN_PROGRESS: 'In progress',
 COMPLETED: 'Completed',
 BLOCKED: 'Blocked',
};

export const DECISION_LABELS: Record<string, string> = {
 CLOSE_COMPLETED: 'Closed — completed',
 ACCEPT_RISK: 'Risk accepted',
 REJECT_SUBMISSION: 'Submission rejected',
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
 if (!isoDate) return 'Not scheduled';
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

/** Fail-closed validation of one server plan record. */
export function parsePlan(raw: unknown): ApiPlan {
 const record = asRecord(raw, 'remediation plan record');
 const status = requireString(record, 'status', 'remediation plan record');
 if (!(status in PLAN_STATUS_LABELS)) {
 throw new Error(`remediation plan record has an unknown status ${status}`);
 }
 return {
 id: requireString(record, 'id', 'remediation plan record'),
 tenantId: requireString(record, 'tenantId', 'remediation plan record'),
 findingId: requireString(record, 'findingId', 'remediation plan record'),
 assessmentId: requireString(record, 'assessmentId', 'remediation plan record'),
 vendorId: requireString(record, 'vendorId', 'remediation plan record'),
 findingTitle: requireString(record, 'findingTitle', 'remediation plan record'),
 findingStatus: requireString(record, 'findingStatus', 'remediation plan record'),
 severity: requireString(record, 'severity', 'remediation plan record'),
 title: requireString(record, 'title', 'remediation plan record'),
 description: nullableString(record, 'description', 'remediation plan record'),
 status: status as ApiPlan['status'],
 ownerUserId: requireString(record, 'ownerUserId', 'remediation plan record'),
 dueDate: nullableString(record, 'dueDate', 'remediation plan record'),
 overdue: requireBoolean(record, 'overdue', 'remediation plan record'),
 createdByUserId: requireString(record, 'createdByUserId', 'remediation plan record'),
 version: requireNumber(record, 'version', 'remediation plan record'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'remediation plan record'),
 submittedByUserId: nullableString(record, 'submittedByUserId', 'remediation plan record'),
 submittedAt: nullableString(record, 'submittedAt', 'remediation plan record'),
 cycle: requireNumber(record, 'cycle', 'remediation plan record'),
 actionTotal: requireNumber(record, 'actionTotal', 'remediation plan record'),
 actionCompleted: requireNumber(record, 'actionCompleted', 'remediation plan record'),
 actionBlocked: requireNumber(record, 'actionBlocked', 'remediation plan record'),
 evidenceCount: requireNumber(record, 'evidenceCount', 'remediation plan record'),
 createdAt: requireString(record, 'createdAt', 'remediation plan record'),
 updatedAt: requireString(record, 'updatedAt', 'remediation plan record'),
 };
}

export function parseAction(raw: unknown): ApiAction {
 const record = asRecord(raw, 'remediation action record');
 const status = requireString(record, 'status', 'remediation action record');
 if (!(status in ACTION_STATUS_LABELS)) {
 throw new Error(`remediation action record has an unknown status ${status}`);
 }
 return {
 id: requireString(record, 'id', 'remediation action record'),
 tenantId: requireString(record, 'tenantId', 'remediation action record'),
 planId: requireString(record, 'planId', 'remediation action record'),
 title: requireString(record, 'title', 'remediation action record'),
 description: nullableString(record, 'description', 'remediation action record'),
 status: status as ApiAction['status'],
 ownerUserId: nullableString(record, 'ownerUserId', 'remediation action record'),
 dueDate: nullableString(record, 'dueDate', 'remediation action record'),
 overdue: requireBoolean(record, 'overdue', 'remediation action record'),
 createdByUserId: requireString(record, 'createdByUserId', 'remediation action record'),
 version: requireNumber(record, 'version', 'remediation action record'),
 createdAt: requireString(record, 'createdAt', 'remediation action record'),
 updatedAt: requireString(record, 'updatedAt', 'remediation action record'),
 };
}

export function parseDecision(raw: unknown): ApiDecision {
 const record = asRecord(raw, 'remediation decision record');
 const decisionType = requireString(record, 'decisionType', 'remediation decision record');
 if (!(decisionType in DECISION_LABELS)) {
 throw new Error(`remediation decision record has an unknown decisionType ${decisionType}`);
 }
 return {
 id: requireString(record, 'id', 'remediation decision record'),
 tenantId: requireString(record, 'tenantId', 'remediation decision record'),
 planId: requireString(record, 'planId', 'remediation decision record'),
 planTitle: requireString(record, 'planTitle', 'remediation decision record'),
 planStatus: requireString(record, 'planStatus', 'remediation decision record'),
 findingId: requireString(record, 'findingId', 'remediation decision record'),
 findingTitle: requireString(record, 'findingTitle', 'remediation decision record'),
 severity: requireString(record, 'severity', 'remediation decision record'),
 decisionType: decisionType as ApiDecision['decisionType'],
 reason: requireString(record, 'reason', 'remediation decision record'),
 decidedByUserId: requireString(record, 'decidedByUserId', 'remediation decision record'),
 decidedAt: requireString(record, 'decidedAt', 'remediation decision record'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'remediation decision record'),
 previousDecisionId: nullableString(record, 'previousDecisionId', 'remediation decision record'),
 };
}

export function parseDetail(raw: unknown): ApiPlanDetail {
 const record = asRecord(raw, 'remediation plan detail');
 if (!Array.isArray(record.actions)) throw new Error('remediation plan detail is missing its actions');
 if (!Array.isArray(record.decisions)) throw new Error('remediation plan detail is missing its decisions');
 return {
 plan: parsePlan(record.plan),
 actions: record.actions.map(parseAction),
 decisions: record.decisions.map(parseDecision),
 };
}

export function parseEligibleFinding(raw: unknown): ApiEligibleFinding {
 const record = asRecord(raw, 'eligible finding record');
 return {
 findingId: requireString(record, 'findingId', 'eligible finding record'),
 assessmentId: requireString(record, 'assessmentId', 'eligible finding record'),
 vendorId: requireString(record, 'vendorId', 'eligible finding record'),
 title: requireString(record, 'title', 'eligible finding record'),
 severity: requireString(record, 'severity', 'eligible finding record'),
 findingType: requireString(record, 'findingType', 'eligible finding record'),
 status: requireString(record, 'status', 'eligible finding record'),
 decidedAt: nullableString(record, 'decidedAt', 'eligible finding record'),
 hasActivePlan: requireBoolean(record, 'hasActivePlan', 'eligible finding record'),
 activePlanId: nullableString(record, 'activePlanId', 'eligible finding record'),
 };
}

export async function loadPlans(
 query: PlanListQuery,
 signal?: AbortSignal,
): Promise<{ plans: ApiPlan[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 const plans = await remediationApi.listPlans(query, signal);
 if (!Array.isArray(plans)) throw new Error('remediation plan list is not an array');
 return { plans: plans.map(parsePlan), tenant };
}

export async function loadEligibleFindings(signal?: AbortSignal): Promise<ApiEligibleFinding[]> {
 await ensureTenantContext(signal);
 const findings = await remediationApi.eligibleFindings(signal);
 if (!Array.isArray(findings)) throw new Error('eligible finding list is not an array');
 return findings.map(parseEligibleFinding);
}

export async function loadPlanDetail(planId: string, signal?: AbortSignal): Promise<ApiPlanDetail> {
 await ensureTenantContext(signal);
 return parseDetail(await remediationApi.getPlan(planId, signal));
}

export async function createPlan(body: CreatePlanBody): Promise<ApiPlan> {
 await ensureTenantContext();
 return parsePlan(await remediationApi.createPlan(body));
}

export async function updatePlan(planId: string, body: UpdatePlanBody): Promise<ApiPlan> {
 await ensureTenantContext();
 return parsePlan(await remediationApi.updatePlan(planId, body));
}

export async function createAction(planId: string, body: CreateActionBody): Promise<ApiAction> {
 await ensureTenantContext();
 return parseAction(await remediationApi.createAction(planId, body));
}

export async function updateAction(
 planId: string,
 actionId: string,
 body: UpdateActionBody,
): Promise<ApiAction> {
 await ensureTenantContext();
 return parseAction(await remediationApi.updateAction(planId, actionId, body));
}

export async function submitPlan(planId: string, expectedVersion: number): Promise<ApiPlan> {
 await ensureTenantContext();
 return parsePlan(await remediationApi.submit(planId, expectedVersion));
}

export async function decidePlan(
 planId: string,
 expectedVersion: number,
 decisionType: DecisionType,
 reason: string,
): Promise<ApiPlanDetail> {
 await ensureTenantContext();
 return parseDetail(await remediationApi.decide(planId, expectedVersion, decisionType, reason));
}

export async function loadDecisionHistory(
 signal?: AbortSignal,
): Promise<{ decisions: ApiDecision[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 const decisions = await remediationApi.decisionHistory(100, 0, signal);
 if (!Array.isArray(decisions)) throw new Error('decision history is not an array');
 return { decisions: decisions.map(parseDecision), tenant };
}

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
