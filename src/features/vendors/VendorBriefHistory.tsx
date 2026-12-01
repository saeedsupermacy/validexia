// src/features/vendors/VendorBriefHistory.tsx
import { useState, useEffect, useRef } from 'react';
import { AlertTriangle, Sparkles, XCircle } from 'lucide-react';
import { Card, CardHeader, CardTitle, CardContent, Button } from '../../shared/ui/core';
import { agentsApi, VENDOR_INTELLIGENCE_AGENT_KEY, type AgentRun } from '../ai/agentsApi';
import { briefFromRun } from '../ai/briefParsing';
import { BriefResultView } from '../ai/BriefResultView';
import { apiErrorMessage } from './service';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { navigateTo } from '../../shared/navigation';

/**
 * This vendor's Vendor Intelligence Brief history, read from the real
 * AgentEngine runs whose context names this vendor (PR B's vendorId
 * filter). Briefs render through the same BriefResultView as the
 * Workbench; a finished run whose output is not a valid brief is shown
 * raw, never dressed up as one.
 */

const MAX_RUNS_SHOWN = 3;

function stateBadgeClass(state: string): string {
 if (state === 'SUCCEEDED') return 'bg-status-success/10 text-status-success border-status-success/20';
 if (state === 'FAILED' || state === 'CANCELLED') return 'bg-risk-critical/10 text-risk-critical border-risk-critical/20';
 if (state === 'WAITING_APPROVAL' || state === 'PENDING') return 'bg-status-warning/10 text-status-warning border-status-warning/20';
 return 'bg-info/10 text-info border-info/20';
}

export function VendorBriefHistory({ vendorId, vendorName }: { vendorId: string; vendorName: string }) {
 const [runs, setRuns] = useState<AgentRun[] | null>(null);
 const [error, setError] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = async () => {
 const request = scopeRef.current!.begin();
 try {
 const result = await agentsApi.listRuns({ agentKey: VENDOR_INTELLIGENCE_AGENT_KEY, vendorId });
 if (!request.isLatest()) return;
 setRuns(result);
 setError(null);
 } catch (e) {
 if (!request.isLatest()) return;
 setError(apiErrorMessage(e));
 }
 };

 useEffect(() => {
 load();
 const scope = scopeRef.current;
 return () => scope?.abort();
 // eslint-disable-next-line react-hooks/exhaustive-deps
 }, [vendorId]);

 return (
 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-6 py-4 flex items-center justify-between">
 <CardTitle className="flex items-center gap-2 text-sm font-bold uppercase tracking-wider">
 <Sparkles aria-hidden="true" size={15} />
 Intelligence Brief History
 </CardTitle>
 <Button variant="secondary" size="sm" onClick={() => navigateTo('ai-playground', { vendorId, vendorName })}>
 Open in AI Workbench
 </Button>
 </CardHeader>
 <CardContent className="p-6 space-y-5">
 {error ? (
 <div role="alert" className="flex items-start gap-2.5 rounded-lg border border-status-warning/30 bg-status-warning/10 px-3.5 py-3">
 <AlertTriangle aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <div>
 <p className="text-sm text-text-secondary m-0">Brief history could not be loaded ({error}).</p>
 <Button variant="secondary" size="sm" className="mt-2" onClick={load}>Retry</Button>
 </div>
 </div>
 ) : runs === null ? (
 <p role="status" className="text-sm text-text-tertiary m-0">Loading brief history…</p>
 ) : runs.length === 0 ? (
 <p className="text-sm text-text-tertiary m-0">
 No brief has been generated for this vendor yet — use “Request Intelligence Brief” above to start one.
 </p>
 ) : (
 <>
 {runs.length > MAX_RUNS_SHOWN && (
 <p className="text-xs text-text-tertiary m-0">Showing the latest {MAX_RUNS_SHOWN} of {runs.length} brief runs.</p>
 )}
 {runs.slice(0, MAX_RUNS_SHOWN).map(run => {
 const outcome = run.state === 'SUCCEEDED' ? briefFromRun(run) : null;
 return (
 <div key={run.id} className="rounded-xl border border-border bg-base p-4 space-y-3">
 <div className="flex flex-wrap items-center gap-2 text-xs">
 <span className="font-bold text-text-primary">Brief run</span>
 <span className="font-mono text-text-tertiary">{run.id.slice(0, 8)}…</span>
 <span className={`inline-flex items-center font-semibold uppercase tracking-wider text-[10px] px-2 py-0.5 rounded border ${stateBadgeClass(run.state)}`}>
 {run.state}
 </span>
 </div>
 {run.state === 'FAILED' && (
 <div className="flex items-start gap-2 text-sm">
 <XCircle aria-hidden="true" size={15} className="text-risk-critical shrink-0 mt-0.5" />
 <p className="text-text-secondary m-0">{run.error ?? 'The run failed without a message. No brief was produced.'}</p>
 </div>
 )}
 {(run.state === 'PENDING' || run.state === 'RUNNING' || run.state === 'WAITING_APPROVAL') && (
 <p className="text-sm text-text-tertiary m-0">This run has not produced a brief yet.</p>
 )}
 {run.state === 'SUCCEEDED' && outcome?.brief && <BriefResultView brief={outcome.brief} />}
 {run.state === 'SUCCEEDED' && !outcome?.brief && (
 <div className="flex items-start gap-2.5 rounded-lg border border-status-warning/30 bg-status-warning/10 px-3.5 py-3">
 <AlertTriangle aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <div>
 <p className="text-sm font-bold text-text-primary m-0">The run finished, but its result is not a valid brief</p>
 <p className="text-sm text-text-secondary mt-0.5 m-0">It is not rendered as a brief. Open the run in the AI Workbench to inspect the raw result.</p>
 </div>
 </div>
 )}
 </div>
 );
 })}
 </>
 )}
 </CardContent>
 </Card>
 );
}
