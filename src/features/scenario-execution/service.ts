// src/features/scenario-execution/service.ts
import {
 scenarioExecutionApi,
 type AddInstructionBody,
 type ApiCapability,
 type ApiExecutionDetail,
 type ApiExecutionHistoryEvent,
 type ApiExecutionPage,
 type ApiExecutionPlan,
 type ApiInstruction,
 type ExecutionPlanStatus,
 type InstructionStatus,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the decision execution UI and the real backend
 * (M3.19). No demo data and no fallback: loads surface honestly, server
 * records are validated before rendering, and every state shown is
 * server-confirmed — there is no optimistic success anywhere in this flow.
 */

export const EXECUTION_NOTICE =
 'Package approval confirms independent review of the proposal. Operational execution requires separate authorization.';

export const PLAN_STATUS_LABELS: Record<ExecutionPlanStatus, string> = {
 DRAFT: 'Draft plan',
 READY: 'Ready to execute',
 PARTIALLY_EXECUTED: 'Partially executed',
 COMPLETED: 'Completed',
 CANCELLED: 'Cancelled',
 BLOCKED: 'Blocked',
};

export const INSTRUCTION_STATUS_LABELS: Record<InstructionStatus, string> = {
 PROPOSED: 'Proposed',
 AUTHORIZED: 'Authorized',
 EXECUTING: 'Executing',
 SUCCEEDED: 'Succeeded',
 FAILED: 'Failed',
 BLOCKED: 'Blocked',
 CANCELLED: 'Cancelled',
};

export const ACTION_LABELS: Record<string, string> = {
 REMEDIATION_PLAN_CREATE: 'Create remediation plan',
 REMEDIATION_ACTION_CREATE: 'Create remediation action',
 REMEDIATION_OWNER_ASSIGN: 'Assign remediation plan owner',
 MONITORING_OWNER_ASSIGN: 'Assign monitoring owner',
 MONITORING_CADENCE_CHANGE: 'Change monitoring cadence',
 MONITORING_FOLLOW_UP_REVIEW: 'Record monitoring follow-up review',
 RISK_ACCEPTANCE: 'Accept risk',
 GRANT_REVOCATION: 'Revoke access grant',
 VENDOR_STATUS_CHANGE: 'Change vendor status',
};

export const HISTORY_EVENT_LABELS: Record<string, string> = {
 PLAN_CREATED: 'Execution plan created',
 PLAN_STATUS_CHANGED: 'Plan status changed',
 PLAN_CANCELLED: 'Execution plan cancelled',
 INSTRUCTION_PROPOSED: 'Instruction proposed',
 INSTRUCTION_UPDATED: 'Draft instruction updated',
 INSTRUCTION_AUTHORIZED: 'Instruction authorized (not executed)',
 INSTRUCTION_CANCELLED: 'Instruction cancelled',
 EXECUTION_STARTED: 'Execution started',
 EXECUTION_SUCCEEDED: 'Execution succeeded',
 EXECUTION_FAILED: 'Execution failed',
 EXECUTION_BLOCKED: 'Execution blocked',
};

const PLAN_STATUSES = Object.keys(PLAN_STATUS_LABELS);
const INSTRUCTION_STATUSES = Object.keys(INSTRUCTION_STATUS_LABELS);

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
 throw new Error(`${what} is not an object`);
 }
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

function objectOrNull(raw: unknown, what: string): Record<string, unknown> | null {
 if (raw === null || raw === undefined) return null;
 return asRecord(raw, what);
}

export function parsePlan(raw: unknown): ApiExecutionPlan {
 const record = asRecord(raw, 'execution plan');
 const status = requireString(record, 'status', 'execution plan');
 if (!PLAN_STATUSES.includes(status)) {
 throw new Error(`execution plan has an unknown status ${status}`);
 }
 return {
 id: requireString(record, 'id', 'execution plan'),
 tenantId: requireString(record, 'tenantId', 'execution plan'),
 packageId: requireString(record, 'packageId', 'execution plan'),
 packageTitle: requireString(record, 'packageTitle', 'execution plan'),
 packageStatus: requireString(record, 'packageStatus', 'execution plan'),
 approvedSubmissionVersion: requireNumber(record, 'approvedSubmissionVersion', 'execution plan'),
 approvalDecisionId: requireString(record, 'approvalDecisionId', 'execution plan'),
 status: status as ExecutionPlanStatus,
 createdByUserId: requireString(record, 'createdByUserId', 'execution plan'),
 cancelledByUserId: nullableString(record, 'cancelledByUserId', 'execution plan'),
 cancelledAt: nullableString(record, 'cancelledAt', 'execution plan'),
 cancelReason: nullableString(record, 'cancelReason', 'execution plan'),
 instructionTotal: requireNumber(record, 'instructionTotal', 'execution plan'),
 instructionProposed: requireNumber(record, 'instructionProposed', 'execution plan'),
 instructionAuthorized: requireNumber(record, 'instructionAuthorized', 'execution plan'),
 instructionSucceeded: requireNumber(record, 'instructionSucceeded', 'execution plan'),
 instructionFailed: requireNumber(record, 'instructionFailed', 'execution plan'),
 instructionBlocked: requireNumber(record, 'instructionBlocked', 'execution plan'),
 instructionCancelled: requireNumber(record, 'instructionCancelled', 'execution plan'),
 version: requireNumber(record, 'version', 'execution plan'),
 createdAt: requireString(record, 'createdAt', 'execution plan'),
 updatedAt: requireString(record, 'updatedAt', 'execution plan'),
 };
}

export function parseInstruction(raw: unknown): ApiInstruction {
 const record = asRecord(raw, 'execution instruction');
 const status = requireString(record, 'status', 'execution instruction');
 if (!INSTRUCTION_STATUSES.includes(status)) {
 throw new Error(`execution instruction has an unknown status ${status}`);
 }
 const precondition = objectOrNull(record.precondition, 'instruction precondition');
 return {
 id: requireString(record, 'id', 'execution instruction'),
 tenantId: requireString(record, 'tenantId', 'execution instruction'),
 planId: requireString(record, 'planId', 'execution instruction'),
 actionType: requireString(record, 'actionType', 'execution instruction'),
 targetType: requireString(record, 'targetType', 'execution instruction'),
 targetId: requireString(record, 'targetId', 'execution instruction'),
 parameters: asRecord(record.parameters, 'instruction parameters'),
 status: status as InstructionStatus,
 idempotencyKey: requireString(record, 'idempotencyKey', 'execution instruction'),
 createdByUserId: requireString(record, 'createdByUserId', 'execution instruction'),
 authorizedByUserId: nullableString(record, 'authorizedByUserId', 'execution instruction'),
 authorizedAt: nullableString(record, 'authorizedAt', 'execution instruction'),
 executedByUserId: nullableString(record, 'executedByUserId', 'execution instruction'),
 executedAt: nullableString(record, 'executedAt', 'execution instruction'),
 attemptCount: requireNumber(record, 'attemptCount', 'execution instruction'),
 failureCode: nullableString(record, 'failureCode', 'execution instruction'),
 failureDescription: nullableString(record, 'failureDescription', 'execution instruction'),
 resultType: nullableString(record, 'resultType', 'execution instruction'),
 resultId: nullableString(record, 'resultId', 'execution instruction'),
 resultSummary: objectOrNull(record.resultSummary, 'instruction result summary'),
 cancelledByUserId: nullableString(record, 'cancelledByUserId', 'execution instruction'),
 cancelledAt: nullableString(record, 'cancelledAt', 'execution instruction'),
 cancelReason: nullableString(record, 'cancelReason', 'execution instruction'),
 precondition: precondition === null ? null : {
 satisfied: requireBoolean(precondition, 'satisfied', 'instruction precondition'),
 code: nullableString(precondition, 'code', 'instruction precondition'),
 message: nullableString(precondition, 'message', 'instruction precondition'),
 },
 version: requireNumber(record, 'version', 'execution instruction'),
 createdAt: requireString(record, 'createdAt', 'execution instruction'),
 updatedAt: requireString(record, 'updatedAt', 'execution instruction'),
 };
}

export function parseHistoryEvent(raw: unknown): ApiExecutionHistoryEvent {
 const record = asRecord(raw, 'execution history event');
 return {
 id: requireString(record, 'id', 'execution history event'),
 tenantId: requireString(record, 'tenantId', 'execution history event'),
 planId: requireString(record, 'planId', 'execution history event'),
 instructionId: nullableString(record, 'instructionId', 'execution history event'),
 eventType: requireString(record, 'eventType', 'execution history event'),
 actorUserId: requireString(record, 'actorUserId', 'execution history event'),
 details: asRecord(record.details, 'execution history details'),
 createdAt: requireString(record, 'createdAt', 'execution history event'),
 };
}

export function parseDetail(raw: unknown): ApiExecutionDetail {
 const record = asRecord(raw, 'execution plan detail');
 if (!Array.isArray(record.instructions)) throw new Error('execution detail is missing instructions');
 if (!Array.isArray(record.history)) throw new Error('execution detail is missing history');
 return {
 plan: parsePlan(record.plan),
 instructions: record.instructions.map(parseInstruction),
 history: record.history.map(parseHistoryEvent),
 };
}

export function parsePage(raw: unknown): ApiExecutionPage {
 const record = asRecord(raw, 'execution plan page');
 if (!Array.isArray(record.items)) throw new Error('execution plan page is missing items');
 return {
 items: record.items.map(parsePlan),
 total: requireNumber(record, 'total', 'execution plan page'),
 limit: requireNumber(record, 'limit', 'execution plan page'),
 offset: requireNumber(record, 'offset', 'execution plan page'),
 };
}

export function parseCapability(raw: unknown): ApiCapability {
 const record = asRecord(raw, 'execution capability');
 return {
 actionType: requireString(record, 'actionType', 'execution capability'),
 label: requireString(record, 'label', 'execution capability'),
 supported: requireBoolean(record, 'supported', 'execution capability'),
 existingOperation: nullableString(record, 'existingOperation', 'execution capability'),
 authorization: requireString(record, 'authorization', 'execution capability'),
 note: requireString(record, 'note', 'execution capability'),
 };
}

export async function loadCapabilities(signal?: AbortSignal): Promise<ApiCapability[]> {
 await ensureTenantContext();
 const raw = await scenarioExecutionApi.capabilities(signal);
 if (!Array.isArray(raw)) throw new Error('capability matrix is not a list');
 return raw.map(parseCapability);
}

export async function loadPlansForPackage(
 packageId: string,
 signal?: AbortSignal,
): Promise<{ page: ApiExecutionPage; tenant: TenantContext }> {
 const tenant = await ensureTenantContext();
 const page = parsePage(await scenarioExecutionApi.list(packageId, signal));
 return { page, tenant };
}

export async function loadPlanDetail(
 planId: string,
 signal?: AbortSignal,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 const detail = parseDetail(await scenarioExecutionApi.detail(planId, signal));
 if (detail.plan.id !== planId) {
 throw new Error('execution plan detail does not match the requested plan');
 }
 return detail;
}

export async function createExecutionPlan(packageId: string): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.createPlan(packageId));
}

export async function addInstruction(
 planId: string,
 body: AddInstructionBody,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.addInstruction(planId, body));
}

export async function authorizeInstruction(
 planId: string,
 instructionId: string,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.authorize(planId, instructionId));
}

export async function executeInstruction(
 planId: string,
 instructionId: string,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.execute(planId, instructionId));
}

export async function retryInstruction(
 planId: string,
 instructionId: string,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.retry(planId, instructionId));
}

export async function cancelInstruction(
 planId: string,
 instructionId: string,
 reason: string,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.cancelInstruction(planId, instructionId, reason));
}

export async function cancelExecutionPlan(
 planId: string,
 reason: string,
): Promise<ApiExecutionDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioExecutionApi.cancelPlan(planId, reason));
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
