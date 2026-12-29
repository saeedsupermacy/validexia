import { useCallback, useEffect, useState } from 'react';
import { Scale } from 'lucide-react';
import { EmptyState } from '../../shared/ui/core';
import { DataTable, DecisionStamp, FilterBar, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { HeatStrip, Panel } from '../../shared/ui/interiors';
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

const selectCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';

function decisionStamp(decisionType: string) {
 const tone = decisionType === 'CLOSE_COMPLETED' || decisionType === 'ACCEPT_RISK'
 ? 'approved' as const
 : decisionType === 'REJECT_SUBMISSION' ? 'rejected' as const : 'neutral' as const;
 return <DecisionStamp tone={tone} label={DECISION_LABELS[decisionType] ?? decisionType} />;
}

function severityChip(severity: string) {
 const tone = severity === 'Critical' ? 'critical' as const
 : severity === 'High' ? 'high' as const
 : severity === 'Medium' ? 'moderate' as const
 : severity === 'Low' ? 'low' as const : 'neutral' as const;
 return <StatusChip tone={tone} label={severity} />;
}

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
 <PageHeader
 reference="Assurance & Audits"
 title="Decisions"
 description="Read-only history of human remediation decisions — closure, risk acceptance, rejected submissions, and reopens — each with its reason, decider, and the submission it judged. Decisions are recorded in the Remediation workspace and are never edited or deleted."
 />

 {visible.length > 0 && (
 <Panel kicker="Human decisions" title="Outcome strip" description="One cell per decision shown, oldest judgement first in register order. Risk acceptance is a recorded human call, never a score.">
 <HeatStrip
 ariaLabel={`Decision outcomes: ${visible.map(d => `${d.planTitle} ${DECISION_LABELS[d.decisionType] ?? d.decisionType}`).join(', ')}`}
 cells={visible.map(d => ({
 label: DECISION_LABELS[d.decisionType] ?? d.decisionType,
 tone: d.decisionType.includes('ACCEPT') ? 'warn' as const : d.decisionType.includes('REJECT') || d.decisionType.includes('REOPEN') ? 'bad' as const : 'ok' as const,
 title: `${d.planTitle} — ${DECISION_LABELS[d.decisionType] ?? d.decisionType}`,
 }))}
 />
 </Panel>
 )}

 <section aria-label="Decision history">
 <SectionHeading title="Decision history" count={visible.length} />
 <FilterBar
 chips={[
 ...(typeFilter ? [{ label: `Decision: ${DECISION_LABELS[typeFilter] ?? typeFilter}`, onRemove: () => setTypeFilter('') }] : []),
 ...(severityFilter ? [{ label: `Severity: ${severityFilter}`, onRemove: () => setSeverityFilter('') }] : []),
 ]}
 onClearAll={typeFilter || severityFilter
 ? () => { setTypeFilter(''); setSeverityFilter(''); }
 : undefined}
 >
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
 </FilterBar>

 {error && <p className="text-sm text-risk-critical mb-4" role="alert">{error}</p>}
 {decisions === null && <p className="text-sm text-text-secondary">Loading decision history…</p>}
 {decisions !== null && visible.length === 0 && !error && (
 <EmptyState icon={Scale} title="No decisions recorded"
 description="When a reviewer closes a plan, accepts risk, rejects a submission, or reopens a plan, the decision appears here with its reason."
 whatItIs="An append-only record of human remediation decisions for this tenant."
 whyItsEmpty="No decision matches the current filters, or none has been recorded yet." />
 )}
 {visible.length > 0 && (
 <DataTable
 caption="Decision history"
 columns={[
 {
 key: 'decision',
 header: 'Decision',
 render: (decision) => (
 <span>
 {decisionStamp(decision.decisionType)}
 <span className="block text-xs text-text-secondary mt-1 font-mono">Submission #{decision.submissionVersion}</span>
 </span>
 ),
 },
 {
 key: 'plan',
 header: 'Plan / finding',
 render: (decision) => (
 <span>
 <span className="block font-medium text-text-primary">{decision.planTitle}</span>
 <span className="block text-xs text-text-secondary">{decision.findingTitle}</span>
 </span>
 ),
 },
 { key: 'severity', header: 'Severity', render: (decision) => severityChip(decision.severity) },
 { key: 'reason', header: 'Reason', render: (decision) => <span className="block max-w-xs">{decision.reason}</span> },
 { key: 'decidedBy', header: 'Decided by', render: (decision) => userLabel(decision.decidedByUserId, tenant) },
 { key: 'when', header: 'When', render: (decision) => <span className="font-mono text-xs">{formatInstant(decision.decidedAt)}</span> },
 {
 key: 'planNow',
 header: 'Plan now',
 render: (decision) => (
 <StatusChip tone="neutral" label={PLAN_STATUS_LABELS[decision.planStatus] ?? decision.planStatus} />
 ),
 },
 ]}
 rows={visible}
 rowKey={(decision) => decision.id}
 />
 )}
 </section>

 <section aria-label="Outcome effectiveness review">
 <SectionHeading title="Outcome effectiveness review" />
 <p className="text-sm text-text-secondary mt-1 max-w-2xl">
 Pending human outcome assessments awaiting an independent manager decision, with their
 proposed conclusions, evidence, and limitations. The submitter can never decide their own
 assessment; approving records a human conclusion only and establishes no causality.
 </p>
 <OutcomeAssessmentsPanel tenant={tenant} />
 </section>

 <section aria-label="Scenario decision packages">
 <SectionHeading title="Scenario decision packages" />
 <p className="text-sm text-text-secondary mt-1 max-w-2xl mb-4">
 Documented preparation around historical simulation snapshots, with evidence and
 independent manager review. Approving a package approves the preparation only and
 authorizes no execution.
 </p>
 <ScenarioDecisionPackages />
 </section>
 </div>
 );
}
