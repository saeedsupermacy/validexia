// src/features/ai/agentsApi.ts
import { api } from '../../shared/api/client';
import { ensureTenantContext } from '../../shared/api/session';

/**
 * AgentEngine REST contract — mirrors AgentController (backend,
 * /api/v1/agents). A run's `result` and each task's `output` are JSON
 * strings (or null), not parsed objects; callers parse defensively.
 */

export type RunMode = 'ASSIST' | 'APPROVAL' | 'AUTONOMOUS';
export type RunState = 'PENDING' | 'RUNNING' | 'WAITING_APPROVAL' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
export type TaskState = 'PENDING' | 'RUNNING' | 'WAITING_APPROVAL' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED' | 'CANCELLED';

export interface AgentTask {
 id: string;
 seq: number;
 toolKey: string;
 riskClass: string;
 state: TaskState;
 output: string | null;
 error: string | null;
 attempts: number;
}

export interface AgentRun {
 id: string;
 agentKey: string;
 objective: string;
 mode: RunMode;
 state: RunState;
 result: string | null;
 error: string | null;
 /** The run's context JSON string (e.g. {"vendorId": "…"}); present once the backend exposes it. */
 context?: string | null;
 tasks: AgentTask[];
}

export interface AgentApproval {
 id: string;
 runId: string;
 taskId: string;
 state: string;
 reason: string;
 decisionReason: string | null;
}

export interface CreateRunPayload {
 agentKey: string;
 objective: string;
 mode: RunMode;
 idempotencyKey?: string;
 /** JSON string carried into the run; the vendor.intelligence agent reads vendorId from it. */
 context?: string;
}

export const agentsApi = {
 createRun: async (payload: CreateRunPayload): Promise<AgentRun> => {
 await ensureTenantContext();
 return api.post<AgentRun>('/agents/runs', payload);
 },

 getRun: async (runId: string, signal?: AbortSignal): Promise<AgentRun> => {
 await ensureTenantContext(signal);
 return api.get<AgentRun>(`/agents/runs/${runId}`, { signal });
 },

 listRuns: async (params?: { agentKey?: string; vendorId?: string }): Promise<AgentRun[]> => {
 await ensureTenantContext();
 const query = new URLSearchParams();
 if (params?.agentKey) query.set('agentKey', params.agentKey);
 if (params?.vendorId) query.set('vendorId', params.vendorId);
 const suffix = query.toString();
 return api.get<AgentRun[]>(`/agents/runs${suffix ? `?${suffix}` : ''}`);
 },

 resumeRun: async (runId: string): Promise<AgentRun> => {
 await ensureTenantContext();
 return api.post<AgentRun>(`/agents/runs/${runId}/resume`, {});
 },

 /** Pending approvals only — the backend lists nothing else. */
 listApprovals: async (): Promise<AgentApproval[]> => {
 await ensureTenantContext();
 return api.get<AgentApproval[]>('/agents/approvals');
 },

 decideApproval: async (
 approvalId: string,
 decision: 'APPROVED' | 'REJECTED',
 reason?: string,
 ): Promise<AgentRun> => {
 await ensureTenantContext();
 return api.post<AgentRun>(`/agents/approvals/${approvalId}/decision`, {
 decision,
 ...(reason ? { reason } : {}),
 });
 },
};

/** The agent definition key for the Vendor Intelligence Brief specialist. */
export const VENDOR_INTELLIGENCE_AGENT_KEY = 'vendor.intelligence';
