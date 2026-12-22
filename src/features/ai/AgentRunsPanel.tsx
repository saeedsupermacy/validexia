// src/features/ai/AgentRunsPanel.tsx
import { useState, useEffect, useRef } from 'react';
import { AlertTriangle, CheckCircle2, ListChecks, Loader2, Play, RefreshCw, XCircle } from 'lucide-react';
import { Card, Button } from '../../shared/ui/core';
import { agentsApi, type AgentApproval, type AgentRun, type AgentTask } from './agentsApi';
import { apiErrorMessage } from '../vendors/service';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * The engine's operational surface: pending approval decisions and the
 * tenant's recent agent runs, all from the real /api/v1/agents API.
 * Decisions are sent to the engine and the lists are re-read from the
 * server afterwards — nothing is mutated locally or simulated.
 */

/** Pretty-prints a task's JSON output for review; falls back to the raw string. */
function prettyOutput(output: string): string {
 try {
 return JSON.stringify(JSON.parse(output), null, 2);
 } catch {
 return output;
 }
}

/**
 * The proposal a pending approval would authorize: the persisted outputs of
 * the succeeded tasks before the parked one in the same run. A bound apply
 * step consumes exactly those bytes, so the reviewer reads them here —
 * before deciding, not after.
 */
function proposalTasks(approval: AgentApproval, runs: AgentRun[]): AgentTask[] {
 const run = runs.find(r => r.id === approval.runId);
 if (!run) return [];
 const parked = run.tasks.find(t => t.id === approval.taskId);
 if (!parked) return [];
 return run.tasks.filter(t => t.seq < parked.seq && t.state === 'SUCCEEDED' && t.output);
}

function stateBadgeClass(state: string): string {
 if (state === 'SUCCEEDED') return 'bg-status-success/10 text-status-success border-status-success/20';
 if (state === 'FAILED' || state === 'CANCELLED') return 'bg-risk-critical/10 text-risk-critical border-risk-critical/20';
 if (state === 'WAITING_APPROVAL' || state === 'PENDING') return 'bg-status-warning/10 text-status-warning border-status-warning/20';
 return 'bg-info/10 text-info border-info/20';
}

export function AgentRunsPanel() {
 const [approvals, setApprovals] = useState<AgentApproval[] | null>(null);
 const [runs, setRuns] = useState<AgentRun[] | null>(null);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [actionError, setActionError] = useState<string | null>(null);
 const [decidingId, setDecidingId] = useState<string | null>(null);
 const [resumingId, setResumingId] = useState<string | null>(null);
 const [rejectingId, setRejectingId] = useState<string | null>(null);
 const [rejectReason, setRejectReason] = useState('');
 const [expandedRunId, setExpandedRunId] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = async () => {
 const request = scopeRef.current!.begin();
 try {
 const [pending, recent] = await Promise.all([
 agentsApi.listApprovals(request.signal),
 agentsApi.listRuns(undefined, request.signal),
 ]);
 if (!request.isLatest()) return;
 setApprovals(pending);
 setRuns(recent);
 setLoadError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 setLoadError(apiErrorMessage(error));
 }
 };

 useEffect(() => {
 load();
 const scope = scopeRef.current;
 return () => scope?.abort();
 // eslint-disable-next-line react-hooks/exhaustive-deps
 }, []);

 const decide = async (approval: AgentApproval, decision: 'APPROVED' | 'REJECTED') => {
 if (decidingId) return;
 setDecidingId(approval.id);
 setActionError(null);
 try {
 await agentsApi.decideApproval(
 approval.id,
 decision,
 decision === 'REJECTED' && rejectReason.trim() ? rejectReason.trim() : undefined,
 );
 setRejectingId(null);
 setRejectReason('');
 await load();
 } catch (error) {
 setActionError(apiErrorMessage(error));
 } finally {
 setDecidingId(null);
 }
 };

 const resume = async (run: AgentRun) => {
 if (resumingId) return;
 setResumingId(run.id);
 setActionError(null);
 try {
 await agentsApi.resumeRun(run.id);
 await load();
 } catch (error) {
 setActionError(apiErrorMessage(error));
 } finally {
 setResumingId(null);
 }
 };

 return (
 <Card className="shadow-sm">
 <div className="p-5 space-y-5">
 <div className="flex items-start justify-between gap-3">
 <div>
 <h2 className="text-sm font-bold text-text-primary m-0 flex items-center gap-2">
 <ListChecks aria-hidden="true" size={15} />
 Agent runs & approvals
 <span className="text-[10px] font-semibold uppercase tracking-wider px-2 py-0.5 rounded bg-status-success/10 text-status-success border border-status-success/20">
 Real · AgentEngine
 </span>
 </h2>
 <p className="text-xs text-text-secondary mt-1 m-0">
 Pending human decisions for parked runs, and this tenant's recent runs with their task states.
 </p>
 </div>
 <Button variant="secondary" size="sm" onClick={load} className="h-[32px]">
 <RefreshCw aria-hidden="true" size={13} className="mr-1.5" />
 Refresh
 </Button>
 </div>

 {loadError && approvals === null && runs === null ? (
 <div role="alert" className="flex items-start gap-2.5 rounded-lg border border-status-warning/30 bg-status-warning/10 px-3.5 py-3">
 <AlertTriangle aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <p className="text-sm text-text-secondary m-0">
 The live API is not reachable ({loadError}). Runs and approvals cannot be shown without it — nothing here is simulated.
 </p>
 </div>
 ) : approvals === null || runs === null ? (
 <p role="status" className="text-sm text-text-tertiary m-0">Loading runs and approvals…</p>
 ) : (
 <>
 {loadError && (
 <div role="alert" className="flex items-start gap-2.5 rounded-lg border border-status-warning/30 bg-status-warning/10 px-3.5 py-3">
 <AlertTriangle aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <p className="text-sm text-text-secondary m-0">
 The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.
 </p>
 </div>
 )}

 {actionError && (
 <div role="alert" className="flex items-start gap-2.5 rounded-lg border border-risk-critical/30 bg-risk-critical/10 px-3.5 py-3">
 <XCircle aria-hidden="true" size={16} className="text-risk-critical shrink-0 mt-0.5" />
 <p className="text-sm text-text-secondary m-0">{actionError}</p>
 </div>
 )}

 <div>
 <p className="text-xs font-bold uppercase tracking-wider text-text-tertiary mb-2">Pending approvals</p>
 {approvals.length === 0 ? (
 <p className="text-sm text-text-tertiary m-0">No runs are waiting for a decision.</p>
 ) : (
 <ul className="space-y-2.5 m-0 p-0 list-none">
 {approvals.map(approval => (
 <li key={approval.id} className="rounded-xl border border-border bg-base p-3.5 space-y-2.5">
 <p className="text-sm text-text-primary m-0">{approval.reason}</p>
 <p className="text-xs text-text-tertiary m-0">
 Run <span className="font-mono">{approval.runId.slice(0, 8)}…</span>
 </p>
 {proposalTasks(approval, runs).map(task => (
 <details key={task.id} className="rounded-lg border border-border bg-surface px-3 py-2">
 <summary className="text-xs font-semibold text-text-secondary cursor-pointer">
 Proposal from {task.toolKey} — review before approving
 </summary>
 <pre className="mt-2 max-h-64 overflow-auto whitespace-pre-wrap break-words text-[11px] leading-relaxed text-text-secondary m-0">{prettyOutput(task.output ?? '')}</pre>
 </details>
 ))}
 {rejectingId === approval.id ? (
 <div className="space-y-2">
 <label className="sr-only" htmlFor={`reject-reason-${approval.id}`}>Reason for rejection (optional)</label>
 <input
 id={`reject-reason-${approval.id}`}
 value={rejectReason}
 onChange={e => setRejectReason(e.target.value)}
 placeholder="Reason for rejection (optional)"
 className="w-full bg-surface border border-border rounded-lg px-3 py-2 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
 />
 <div className="flex gap-2">
 <Button variant="primary" size="sm" disabled={decidingId !== null} onClick={() => decide(approval, 'REJECTED')}>
 {decidingId === approval.id ? 'Sending…' : 'Confirm rejection'}
 </Button>
 <Button variant="secondary" size="sm" disabled={decidingId !== null} onClick={() => { setRejectingId(null); setRejectReason(''); }}>
 Cancel
 </Button>
 </div>
 </div>
 ) : (
 <div className="flex gap-2">
 <Button variant="primary" size="sm" disabled={decidingId !== null} onClick={() => decide(approval, 'APPROVED')}>
 <CheckCircle2 aria-hidden="true" size={13} className="mr-1.5" />
 {decidingId === approval.id ? 'Sending…' : 'Approve'}
 </Button>
 <Button variant="secondary" size="sm" disabled={decidingId !== null} onClick={() => setRejectingId(approval.id)}>
 <XCircle aria-hidden="true" size={13} className="mr-1.5" />
 Reject
 </Button>
 </div>
 )}
 </li>
 ))}
 </ul>
 )}
 </div>

 <div>
 <p className="text-xs font-bold uppercase tracking-wider text-text-tertiary mb-2">Recent runs</p>
 {runs.length === 0 ? (
 <p className="text-sm text-text-tertiary m-0">No agent runs yet in this tenant.</p>
 ) : (
 <ul className="space-y-2 m-0 p-0 list-none">
 {runs.map(run => (
 <li key={run.id} className="rounded-xl border border-border bg-base px-3.5 py-3">
 <button
 type="button"
 className="w-full flex flex-wrap items-center gap-2 text-left"
 onClick={() => setExpandedRunId(expandedRunId === run.id ? null : run.id)}
 aria-expanded={expandedRunId === run.id}
 >
 <span className="font-mono text-xs text-text-primary">{run.agentKey}</span>
 <span className="text-xs text-text-secondary truncate max-w-[280px]">{run.objective}</span>
 <span className="text-[10px] text-text-tertiary uppercase tracking-wider">{run.mode}</span>
 <span className={`inline-flex items-center gap-1.5 font-semibold uppercase tracking-wider text-[10px] px-2 py-0.5 rounded border ${stateBadgeClass(run.state)}`}>
 {(run.state === 'PENDING' || run.state === 'RUNNING') && <Loader2 aria-hidden="true" size={11} className="animate-spin" />}
 {run.state}
 </span>
 <span className="text-[11px] text-text-tertiary">{run.tasks.length} tasks</span>
 </button>
 {expandedRunId === run.id && (
 <div className="mt-3 space-y-2">
 {run.tasks.length > 0 && (
 <ol className="space-y-1.5 m-0 p-0 list-none">
 {run.tasks.map(task => (
 <li key={task.id} className="flex flex-wrap items-center gap-2 text-xs">
 <span className="font-mono text-text-tertiary w-6">{task.seq}.</span>
 <span className="font-mono text-text-primary">{task.toolKey}</span>
 <span className="text-text-tertiary">({task.riskClass})</span>
 <span className={`font-semibold ${task.state === 'SUCCEEDED' ? 'text-status-success' : task.state === 'FAILED' ? 'text-risk-critical' : 'text-text-secondary'}`}>{task.state}</span>
 {task.error && <span className="text-risk-critical">— {task.error}</span>}
 {task.output && (
 <details className="w-full rounded-lg border border-border bg-surface px-3 py-2">
 <summary className="text-[11px] font-semibold text-text-secondary cursor-pointer">Task output</summary>
 <pre className="mt-2 max-h-64 overflow-auto whitespace-pre-wrap break-words text-[11px] leading-relaxed text-text-secondary m-0">{prettyOutput(task.output)}</pre>
 </details>
 )}
 </li>
 ))}
 </ol>
 )}
 {run.error && <p className="text-xs text-risk-critical m-0">{run.error}</p>}
 {(run.state === 'PENDING' || run.state === 'RUNNING') && (
 <Button variant="secondary" size="sm" disabled={resumingId !== null} onClick={() => resume(run)}>
 <Play aria-hidden="true" size={13} className="mr-1.5" />
 {resumingId === run.id ? 'Resuming…' : 'Resume run'}
 </Button>
 )}
 </div>
 )}
 </li>
 ))}
 </ul>
 )}
 </div>
 </>
 )}
 </div>
 </Card>
 );
}
