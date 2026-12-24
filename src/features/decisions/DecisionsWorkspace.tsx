import { useCallback, useEffect, useState } from 'react';
import { Scale } from 'lucide-react';
import { Card, CardContent, CardHeader, CardTitle, EmptyState, SectionLabel, StatusBadge } from '../../shared/ui/core';
import type { TenantContext } from '../../shared/api/session';
import type { ApiDecision } from '../remediation/api';
import {
 DECISION_LABELS,
 PLAN_STATUS_LABELS,
 apiErrorMessage,
 formatInstant,
 loadDecisionHistory,
 userLabel,
} from '../remediation/service';
import { ScenarioDecisionPackages } from '../scenario-decisions/ScenarioDecisionPackages';
import { OutcomeAssessmentsPanel } from '../outcome-assessments/OutcomeAssessmentsPanel';

/**
 * Real Decisions workspace (M3.13) — read-only history of human remediation
 * decisions from the server. Decisions are made in the Remediation
 * workspace by an independent owner/admin reviewer; this view never edits,
 * deletes, or fabricates a decision. No demo data.
 */

const selectCls = 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';

export function DecisionsWorkspace() {
 const [decisions, setDecisions] = useState<ApiDecision[] | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [typeFilter, setTypeFilter] = useState('');
 const [severityFilter, setSeverityFilter] = useState('');

 const load = useCallback(async () => {
 try {
 const result = await loadDecisionHistory();
 setDecisions(result.decisions);
 setTenant(result.tenant);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setDecisions([]);
 }
 }, []);

 useEffect(() => { void load(); }, [load]);

 const visible = (decisions ?? []).filter(decision =>
 (typeFilter === '' || decision.decisionType === typeFilter)
 && (severityFilter === '' || decision.severity === severityFilter));

 return (
 <div className="space-y-6">
 <div>
 <SectionLabel>Assurance &amp; Audits</SectionLabel>
 <h2 className="text-2xl font-semibold text-text-primary mt-1">Decisions</h2>
 <p className="text-sm text-text-secondary mt-1 max-w-2xl">
 Read-only history of human remediation decisions — closure, risk acceptance, rejected
 submissions, and reopens — each with its reason, decider, and the submission it judged.
 Decisions are recorded in the Remediation workspace and are never edited or deleted.
 </p>
 </div>

 <Card>
 <CardHeader><CardTitle>Decision history</CardTitle></CardHeader>
 <CardContent>
 <div className="flex flex-wrap gap-3 mb-4">
 <label className="text-xs text-text-secondary">Decision
 <select aria-label="Decision type filter" className={`${selectCls} mt-1`} value={typeFilter} onChange={e => setTypeFilter(e.target.value)}>
 <option value="">All decisions</option>
 {Object.entries(DECISION_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Severity
 <select aria-label="Severity filter" className={`${selectCls} mt-1`} value={severityFilter} onChange={e => setSeverityFilter(e.target.value)}>
 <option value="">All severities</option>
 {['Critical', 'High', 'Medium', 'Low'].map(value => <option key={value} value={value}>{value}</option>)}
 </select></label>
 </div>

 {error && <p className="text-sm text-risk-critical mb-4">{error}</p>}
 {decisions === null && <p className="text-sm text-text-secondary">Loading decision history…</p>}
 {decisions !== null && visible.length === 0 && !error && (
 <EmptyState icon={Scale} title="No decisions recorded"
 description="When a reviewer closes a plan, accepts risk, rejects a submission, or reopens a plan, the decision appears here with its reason."
 whatItIs="An append-only record of human remediation decisions for this tenant."
 whyItsEmpty="No decision matches the current filters, or none has been recorded yet." />
 )}
 {visible.length > 0 && (
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead><tr className="text-left text-xs text-text-secondary border-b border-border">
 <th className="py-2 pr-3">Decision</th><th className="py-2 pr-3">Plan / finding</th>
 <th className="py-2 pr-3">Severity</th><th className="py-2 pr-3">Reason</th>
 <th className="py-2 pr-3">Decided by</th><th className="py-2 pr-3">When</th>
 <th className="py-2">Plan now</th>
 </tr></thead>
 <tbody>
 {visible.map(decision => (
 <tr key={decision.id} className="border-b border-border/60">
 <td className="py-3 pr-3">
 <StatusBadge
 status={decision.decisionType === 'CLOSE_COMPLETED' ? 'success'
 : decision.decisionType === 'ACCEPT_RISK' ? 'warning'
 : decision.decisionType === 'REJECT_SUBMISSION' ? 'critical' : 'info'}
 label={DECISION_LABELS[decision.decisionType] ?? decision.decisionType} />
 <p className="text-xs text-text-secondary mt-1">Submission #{decision.submissionVersion}</p>
 </td>
 <td className="py-3 pr-3">
 <p className="font-medium text-text-primary">{decision.planTitle}</p>
 <p className="text-xs text-text-secondary">{decision.findingTitle}</p>
 </td>
 <td className="py-3 pr-3">{decision.severity}</td>
 <td className="py-3 pr-3 max-w-xs">{decision.reason}</td>
 <td className="py-3 pr-3">{userLabel(decision.decidedByUserId, tenant)}</td>
 <td className="py-3 pr-3">{formatInstant(decision.decidedAt)}</td>
 <td className="py-3">{PLAN_STATUS_LABELS[decision.planStatus] ?? decision.planStatus}</td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 )}
 </CardContent>
 </Card>

 <div>
 <h3 className="text-lg font-semibold text-text-primary mt-2">
 Outcome effectiveness review
 </h3>
 <p className="text-sm text-text-secondary mt-1 max-w-2xl">
 Pending human outcome assessments awaiting an independent manager decision, with their
 proposed conclusions, evidence, and limitations. The submitter can never decide their own
 assessment; approving records a human conclusion only and establishes no causality.
 </p>
 <OutcomeAssessmentsPanel tenant={tenant} />
 </div>

 <div>
 <h3 className="text-lg font-semibold text-text-primary mt-2">Scenario decision packages</h3>
 <p className="text-sm text-text-secondary mt-1 max-w-2xl mb-4">
 Documented preparation around historical simulation snapshots, with evidence and
 independent manager review. Approving a package approves the preparation only and
 authorizes no execution.
 </p>
 <ScenarioDecisionPackages />
 </div>
 </div>
 );
}
