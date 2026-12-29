// src/features/ai/AgentRunsPanel.tsx
import { useState, useEffect, useRef } from 'react';
import { AlertTriangle, CheckCircle2, Loader2, Play, RefreshCw, XCircle } from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { DataTable, DetailDrawer, MetadataList, ReferenceId, SectionHeading, StatusChip } from '../../shared/ui/ledger';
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

function stateTone(state: string): 'low' | 'critical' | 'moderate' | 'info' {
 if (state === 'SUCCEEDED') return 'low';
 if (state === 'FAILED' || state === 'CANCELLED') return 'critical';
 if (state === 'WAITING_APPROVAL' || state === 'PENDING') return 'moderate';
 return 'info';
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

 const expandedRun = runs?.find(run => run.id === expandedRunId) ?? null;

 return (
 <section className="vx-ink p-6"><div aria-hidden="true" className="vx-ink-glow" />
 <div className="relative space-y-5">
 <p className="vx-kicker vx-kicker-lime m-0">Agent governance · human approval</p>
 <SectionHeading
 title="Agent runs & approvals"
 description="Pending human decisions for parked runs, and this tenant's recent runs with their task states."
 actions={(
 <span className="flex items-center gap-2">
 <StatusChip tone="low" label="Real · AgentEngine" />
 <Button variant="secondary" size="sm" onClick={load} className="h-[32px]">
 <RefreshCw aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
 Refresh
 </Button>
 </span>
 )}
 />

 {loadError && approvals === null && runs === null ? (
 <div role="alert" className="vx-panel vx-panel-warn flex items-start gap-3 px-4 py-3.5">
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
 <div role="alert" className="vx-panel vx-panel-warn flex items-start gap-3 px-4 py-3.5">
 <AlertTriangle aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <p className="text-sm text-text-secondary m-0">
 The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.
 </p>
 </div>
 )}

 {actionError && (
 <div role="alert" className="vx-panel vx-panel-danger flex items-start gap-3 px-4 py-3.5">
 <XCircle aria-hidden="true" size={16} className="text-risk-critical shrink-0 mt-0.5" />
 <p className="text-sm text-text-secondary m-0">{actionError}</p>
 </div>
 )}

 <div>
 <h3 className="font-display text-base font-bold tracking-tight text-text-primary m-0 mb-3">Pending approvals</h3>
 {approvals.length === 0 ? (
 <p className="text-sm text-text-tertiary m-0">No runs are waiting for a decision.</p>
 ) : (
 <ul className="space-y-2.5 m-0 p-0 list-none">
 {approvals.map(approval => (
 <li key={approval.id} className="vx-queue-row rounded-[18px] border border-border-subtle bg-surface p-4 space-y-2.5 shadow-sm">
 <p className="text-sm text-text-primary m-0">{approval.reason}</p>
 <p className="text-xs text-text-tertiary m-0">
 Run <ReferenceId value={approval.runId} label={`${approval.runId.slice(0, 8)}…`} />
 </p>
 {proposalTasks(approval, runs).map(task => (
 <details key={task.id} className="vx-inset px-4 py-3">
 <summary className="text-xs font-semibold text-text-secondary cursor-pointer">
 Proposal from {task.toolKey} — review before approving
 </summary>
 <pre className="mt-2 max-h-64 overflow-auto whitespace-pre-wrap break-words font-mono text-xs leading-relaxed text-text-secondary m-0">{prettyOutput(task.output ?? '')}</pre>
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
 className="w-full rounded-full shadow-sm px-4 py-2.5 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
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
 <CheckCircle2 aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
 {decidingId === approval.id ? 'Sending…' : 'Approve'}
 </Button>
 <Button variant="secondary" size="sm" disabled={decidingId !== null} onClick={() => setRejectingId(approval.id)}>
 <XCircle aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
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
 <h3 className="font-display text-base font-bold tracking-tight text-text-primary m-0 mb-3">Recent runs</h3>
 <DataTable
 caption="Recent runs"
 rows={runs}
 rowKey={run => run.id}
 emptyMessage="No agent runs yet in this tenant."
 onRowClick={run => setExpandedRunId(expandedRunId === run.id ? null : run.id)}
 rowLabel={run => run.agentKey}
 columns={[
 {
 key: 'agent',
 header: 'Agent',
 render: run => (
 <button
 type="button"
 className="text-left"
 onClick={e => {
 e.stopPropagation();
 setExpandedRunId(expandedRunId === run.id ? null : run.id);
 }}
 aria-expanded={expandedRunId === run.id}
 >
 <span className="font-mono text-xs text-text-primary">{run.agentKey}</span>
 <span className="block text-xs text-text-secondary">{run.objective}</span>
 </button>
 ),
 },
 {
 key: 'mode',
 header: 'Mode',
 render: run => <span className="font-mono text-xs text-text-tertiary">{run.mode}</span>,
 },
 {
 key: 'state',
 header: 'State',
 render: run => (
 <span className="inline-flex items-center gap-1.5">
 {(run.state === 'PENDING' || run.state === 'RUNNING') && (
 <Loader2 aria-hidden="true" size={14} strokeWidth={1.5} className="animate-spin motion-reduce:animate-none" />
 )}
 <StatusChip tone={stateTone(run.state)} label={run.state} />
 </span>
 ),
 },
 {
 key: 'tasks',
 header: 'Tasks',
 numeric: true,
 render: run => `${run.tasks.length} tasks`,
 },
 ]}
 />
 </div>
 </>
 )}
 </div>

 <DetailDrawer
 open={expandedRun !== null}
 title={expandedRun?.agentKey ?? 'Agent run'}
 reference={expandedRun?.id}
 onClose={() => setExpandedRunId(null)}
 >
 {expandedRun && (
 <div className="space-y-4">
 <MetadataList
 items={[
 { term: 'Objective', value: expandedRun.objective },
 { term: 'Mode', value: <span className="font-mono text-xs">{expandedRun.mode}</span> },
 { term: 'State', value: <StatusChip tone={stateTone(expandedRun.state)} label={expandedRun.state} /> },
 { term: 'Tasks', value: `${expandedRun.tasks.length} tasks` },
 ]}
 />
 {expandedRun.tasks.length > 0 && (
 <ol className="space-y-1.5 m-0 p-0 list-none">
 {expandedRun.tasks.map(task => (
 <li key={task.id} className="flex flex-wrap items-center gap-2 text-xs">
 <span className="font-mono text-text-tertiary w-6">{task.seq}.</span>
 <span className="font-mono text-text-primary">{task.toolKey}</span>
 <span className="text-text-tertiary">({task.riskClass})</span>
 <StatusChip tone={stateTone(task.state)} label={task.state} />
 {task.error && <span className="text-risk-critical">— {task.error}</span>}
 {task.output && (
 <details className="w-full rounded-[14px] border border-border bg-surface px-3 py-2">
 <summary className="text-xs font-semibold text-text-secondary cursor-pointer">Task output</summary>
 <pre className="mt-2 max-h-64 overflow-auto whitespace-pre-wrap break-words font-mono text-xs leading-relaxed text-text-secondary m-0">{prettyOutput(task.output)}</pre>
 </details>
 )}
 </li>
 ))}
 </ol>
 )}
 {expandedRun.error && <p className="text-xs text-risk-critical m-0">{expandedRun.error}</p>}
 {(expandedRun.state === 'PENDING' || expandedRun.state === 'RUNNING') && (
 <Button variant="secondary" size="sm" disabled={resumingId !== null} onClick={() => resume(expandedRun)}>
 <Play aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
 {resumingId === expandedRun.id ? 'Resuming…' : 'Resume run'}
 </Button>
 )}
 </div>
 )}
 </DetailDrawer>
 </section>
 );
}
