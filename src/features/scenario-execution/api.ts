// src/features/scenario-execution/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors the decision execution endpoints
 * (backend, /api/v1/scenario-execution-plans) field for field (M3.19).
 *
 * Package approval confirms independent review of the proposal. Operational
 * execution requires separate authorization: each instruction is proposed,
 * separately authorized by a manager who did not author it, and only then
 * executed through the existing remediation / monitoring workflows. There is
 * no status, authorizer, or executor field anywhere in this contract, and
 * unsupported actions (risk acceptance, grant revocation, vendor status) are
 * shown in the capability matrix as not executable — never simulated.
 */

export type ExecutionPlanStatus =
 | 'DRAFT' | 'READY' | 'PARTIALLY_EXECUTED' | 'COMPLETED' | 'CANCELLED' | 'BLOCKED';

export type InstructionStatus =
 | 'PROPOSED' | 'AUTHORIZED' | 'EXECUTING' | 'SUCCEEDED' | 'FAILED' | 'BLOCKED' | 'CANCELLED';

export type ExecutionActionType =
 | 'REMEDIATION_PLAN_CREATE'
 | 'REMEDIATION_ACTION_CREATE'
 | 'REMEDIATION_OWNER_ASSIGN'
 | 'MONITORING_OWNER_ASSIGN'
 | 'MONITORING_CADENCE_CHANGE'
 | 'MONITORING_FOLLOW_UP_REVIEW';

export interface ApiExecutionPlan {
 id: string;
 tenantId: string;
 packageId: string;
 packageTitle: string;
 packageStatus: string;
 approvedSubmissionVersion: number;
 approvalDecisionId: string;
 status: ExecutionPlanStatus;
 createdByUserId: string;
 cancelledByUserId: string | null;
 cancelledAt: string | null;
 cancelReason: string | null;
 instructionTotal: number;
 instructionProposed: number;
 instructionAuthorized: number;
 instructionSucceeded: number;
 instructionFailed: number;
 instructionBlocked: number;
 instructionCancelled: number;
 version: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiPrecondition {
 satisfied: boolean;
 code: string | null;
 message: string | null;
}

export interface ApiInstruction {
 id: string;
 tenantId: string;
 planId: string;
 actionType: string;
 targetType: string;
 targetId: string;
 parameters: Record<string, unknown>;
 status: InstructionStatus;
 idempotencyKey: string;
 createdByUserId: string;
 authorizedByUserId: string | null;
 authorizedAt: string | null;
 executedByUserId: string | null;
 executedAt: string | null;
 attemptCount: number;
 failureCode: string | null;
 failureDescription: string | null;
 resultType: string | null;
 resultId: string | null;
 resultSummary: Record<string, unknown> | null;
 cancelledByUserId: string | null;
 cancelledAt: string | null;
 cancelReason: string | null;
 precondition: ApiPrecondition | null;
 version: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiExecutionHistoryEvent {
 id: string;
 tenantId: string;
 planId: string;
 instructionId: string | null;
 eventType: string;
 actorUserId: string;
 details: Record<string, unknown>;
 createdAt: string;
}

export interface ApiExecutionDetail {
 plan: ApiExecutionPlan;
 instructions: ApiInstruction[];
 history: ApiExecutionHistoryEvent[];
}

export interface ApiExecutionPage {
 items: ApiExecutionPlan[];
 total: number;
 limit: number;
 offset: number;
}

export interface ApiCapability {
 actionType: string;
 label: string;
 supported: boolean;
 existingOperation: string | null;
 authorization: string;
 note: string;
}

export interface AddInstructionBody {
 actionType: string;
 targetId: string;
 parameters: Record<string, unknown>;
 idempotencyKey: string;
}

export const scenarioExecutionApi = {
 capabilities: (signal?: AbortSignal) =>
 api.get<ApiCapability[]>('/scenario-execution-plans/capabilities', { signal }),

 list: (packageId: string, signal?: AbortSignal) =>
 api.get<ApiExecutionPage>('/scenario-execution-plans', {
 params: { packageId, limit: 50, offset: 0 },
 signal,
 }),

 createPlan: (packageId: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>('/scenario-execution-plans', { packageId }, { signal }),

 detail: (planId: string, signal?: AbortSignal) =>
 api.get<ApiExecutionDetail>(`/scenario-execution-plans/${planId}`, { signal }),

 addInstruction: (planId: string, body: AddInstructionBody, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(`/scenario-execution-plans/${planId}/instructions`, body, { signal }),

 updateInstruction: (
 planId: string,
 instructionId: string,
 parameters: Record<string, unknown>,
 signal?: AbortSignal,
 ) =>
 api.patch<ApiExecutionDetail>(
 `/scenario-execution-plans/${planId}/instructions/${instructionId}`,
 { parameters },
 { signal },
 ),

 authorize: (planId: string, instructionId: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(
 `/scenario-execution-plans/${planId}/instructions/${instructionId}/authorize`,
 undefined,
 { signal },
 ),

 execute: (planId: string, instructionId: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(
 `/scenario-execution-plans/${planId}/instructions/${instructionId}/execute`,
 undefined,
 { signal },
 ),

 retry: (planId: string, instructionId: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(
 `/scenario-execution-plans/${planId}/instructions/${instructionId}/retry`,
 undefined,
 { signal },
 ),

 cancelInstruction: (planId: string, instructionId: string, reason: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(
 `/scenario-execution-plans/${planId}/instructions/${instructionId}/cancel`,
 { reason },
 { signal },
 ),

 cancelPlan: (planId: string, reason: string, signal?: AbortSignal) =>
 api.post<ApiExecutionDetail>(`/scenario-execution-plans/${planId}/cancel`, { reason }, { signal }),
};
