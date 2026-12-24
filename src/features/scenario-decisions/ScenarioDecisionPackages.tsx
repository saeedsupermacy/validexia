// src/features/scenario-decisions/ScenarioDecisionPackages.tsx
import { useCallback, useEffect, useState } from 'react';
import { FileCheck2, FlaskConical, Scale } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import {
 DataTable, DecisionStamp, FilterBar, MetadataList, ReferenceId, SectionHeading, StatusChip,
} from '../../shared/ui/ledger';
import { Checkbox, Input, Textarea } from '../../shared/ui/forms';
import { showToast } from '../../shared/ui/toast';
import { navigateTo, type NavParams, type ViewKey } from '../../shared/navigation';
import type { TenantContext } from '../../shared/api/session';
import { isManager, userLabel, formatInstant } from '../remediation/service';
import { loadReadyDocuments } from '../documents/service';
import type { ApiDocument } from '../documents/api';
import type {
 ApiPackageDetail,
 ApiPackageSummary,
 ApiSnapshotImpact,
 PackageDecisionType,
 PackageStatus,
 ProposedDisposition,
} from './api';
import {
 DISPOSITION_LABELS,
 LIMITATIONS_ACKNOWLEDGEMENT,
 PACKAGE_DECISION_LABELS,
 PACKAGE_STATUS_LABELS,
 apiErrorMessage,
 decidePackage,
 linkEvidence,
 loadPackageDetail,
 loadPackages,
 revisePackage,
 submitPackage,
 unlinkEvidence,
 updateDraft,
 withdrawPackage,
} from './service';
import { ExecutionPanel } from '../scenario-execution/ExecutionPanel';
import { OutcomesReviewPanel } from '../outcomes-review/OutcomesReviewPanel';

/**
 * Scenario decision packages (M3.18) — documented human preparation around a
 * historical comparison snapshot, with evidence links and independent
 * manager review. A simulation is not a finding, event, remediation,
 * accepted risk, or fact; approving a package approves the preparation only
 * and authorizes no execution. The snapshot is labelled historical and is
 * never recalculated here. No demo data; mutations render only after the
 * server confirms them.
 */

const selectCls = 'flex h-8 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function statusMark(status: PackageStatus) {
 switch (status) {
 case 'APPROVED': return <DecisionStamp tone="approved" label={PACKAGE_STATUS_LABELS[status]} />;
 case 'REJECTED': return <DecisionStamp tone="rejected" label={PACKAGE_STATUS_LABELS[status]} />;
 case 'SUBMITTED': return <StatusChip tone="info" label={PACKAGE_STATUS_LABELS[status]} />;
 case 'CHANGES_REQUESTED': return <StatusChip tone="moderate" label={PACKAGE_STATUS_LABELS[status]} />;
 default: return <StatusChip tone="neutral" label={PACKAGE_STATUS_LABELS[status]} />;
 }
}

function decisionMark(decisionType: PackageDecisionType) {
 const tone = decisionType === 'APPROVE_PREPARATION'
 ? 'approved' as const
 : decisionType === 'REJECT_PREPARATION' ? 'rejected' as const : 'pending' as const;
 return <DecisionStamp tone={tone} label={PACKAGE_DECISION_LABELS[decisionType]} />;
}

function typeLabel(rawType: string): string {
 const words = rawType
 .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
 .replace(/[_-]+/g, ' ')
 .trim()
 .toLowerCase();
 return words.length === 0 ? rawType : words.charAt(0).toUpperCase() + words.slice(1);
}

function impactDestination(
 impact: ApiSnapshotImpact,
): { view: ViewKey; params?: NavParams } | null {
 switch (impact.category.toLowerCase().replace(/[^a-z]/g, '')) {
 case 'vendor':
 return { view: 'vendors', params: { vendorId: impact.recordId, vendorName: impact.label } };
 case 'arrangement':
 return { view: 'arrangements', params: { arrangementId: impact.recordId } };
 case 'internalsystem':
 case 'system':
 return { view: 'internal-systems', params: { systemId: impact.recordId } };
 case 'fourthparty':
 case 'vendorrelationship':
 case 'arrangementassociation':
 return { view: 'fourth-parties' };
 case 'accessgrant':
 return { view: 'access-grants' };
 default:
 return null;
 }
}

function ImpactList({
 title,
 impacts,
 omitted,
 scenarioNames,
}: {
 title: string;
 impacts: ApiSnapshotImpact[];
 omitted: number;
 scenarioNames: string[];
}) {
 return (
 <div className="mt-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 {title} ({impacts.length}{omitted > 0 ? ` shown, ${omitted} omitted from snapshot` : ''})
 </h4>
 {impacts.length === 0 ? (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 None recorded in this snapshot{omitted > 0 ? ' beyond the omitted impacts' : ''}.
 </p>
 ) : (
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {impacts.slice(0, 50).map(impact => {
 const destination = impactDestination(impact);
 return (
 <li key={`${impact.category}-${impact.recordId}`} className="mb-2">
 {destination ? (
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => navigateTo(destination.view, destination.params)}
 >
 {impact.label}
 </button>
 ) : (
 <span className="font-medium text-text-primary">{impact.label}</span>
 )}
 <span className="block text-xs">
 {typeLabel(impact.category)} · <ReferenceId value={impact.recordId} /> · present in{' '}
 {impact.presentInScenarioIds
 .map(id => scenarioNames[Number(id.replace('scenario-', '')) - 1] ?? id)
 .join(', ') || 'no completed scenario'}
 </span>
 {impact.membership.map(entry => (
 <span key={entry.scenarioId} className="block text-xs">
 {scenarioNames[Number(entry.scenarioId.replace('scenario-', '')) - 1] ?? entry.scenarioId}
 : {entry.state === 'PRESENT' ? 'present' : entry.state === 'NOT_EVALUATED'
 ? 'not evaluated (refused)' : 'not affected'}
 {entry.effectsOmitted > 0 ? ` (${entry.effectsOmitted} effect(s) omitted from snapshot)` : ''}
 </span>
 ))}
 </li>
 );
 })}
 </ul>
 )}
 {impacts.length > 50 && (
 <p className="text-xs text-text-secondary mt-1">
 Showing the first 50 of {impacts.length} stored impacts.
 </p>
 )}
 </div>
 );
}

interface DraftForm {
 title: string;
 description: string;
 ownerUserId: string;
 reviewerUserId: string;
 proposedDisposition: string;
 summary: string;
 observations: string;
 limitationsAcknowledged: boolean;
 nextSteps: string;
 rationale: string;
}

function formFromDetail(detail: ApiPackageDetail): DraftForm {
 const pkg = detail.decisionPackage;
 return {
 title: pkg.title,
 description: pkg.description ?? '',
 ownerUserId: pkg.ownerUserId,
 reviewerUserId: pkg.reviewerUserId ?? '',
 proposedDisposition: pkg.proposedDisposition ?? '',
 summary: pkg.summary ?? '',
 observations: pkg.observations ?? '',
 limitationsAcknowledged: pkg.limitationsAcknowledged,
 nextSteps: pkg.nextSteps ?? '',
 rationale: pkg.rationale ?? '',
 };
}

export function ScenarioDecisionPackages({
 initialPackageId,
}: {
 initialPackageId?: string | null;
}) {
 const [packages, setPackages] = useState<ApiPackageSummary[] | null>(null);
 const [total, setTotal] = useState(0);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [statusFilter, setStatusFilter] = useState('');
 const [ownerFilter, setOwnerFilter] = useState('');
 const [createdFrom, setCreatedFrom] = useState('');
 const [createdTo, setCreatedTo] = useState('');
 const [detail, setDetail] = useState<ApiPackageDetail | null>(null);
 const [detailError, setDetailError] = useState<string | null>(null);
 const [form, setForm] = useState<DraftForm | null>(null);
 const [busy, setBusy] = useState(false);
 const [readyDocuments, setReadyDocuments] = useState<ApiDocument[]>([]);
 const [documentToLink, setDocumentToLink] = useState('');
 const [decisionReason, setDecisionReason] = useState('');
 const [withdrawReason, setWithdrawReason] = useState('');

 const loadList = useCallback(async () => {
 try {
 const result = await loadPackages({
 status: statusFilter || undefined,
 ownerUserId: UUID_PATTERN.test(ownerFilter.trim()) ? ownerFilter.trim() : undefined,
 createdFrom: createdFrom ? new Date(`${createdFrom}T00:00:00`).toISOString() : undefined,
 createdTo: createdTo ? new Date(`${createdTo}T23:59:59`).toISOString() : undefined,
 limit: 50,
 offset: 0,
 });
 setPackages(result.page.items);
 setTotal(result.page.total);
 setTenant(result.tenant);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setPackages([]);
 }
 }, [statusFilter, ownerFilter, createdFrom, createdTo]);

 useEffect(() => {
 let cancelled = false;
 loadPackages({
 status: statusFilter || undefined,
 ownerUserId: UUID_PATTERN.test(ownerFilter.trim()) ? ownerFilter.trim() : undefined,
 createdFrom: createdFrom ? new Date(`${createdFrom}T00:00:00`).toISOString() : undefined,
 createdTo: createdTo ? new Date(`${createdTo}T23:59:59`).toISOString() : undefined,
 limit: 50,
 offset: 0,
 })
 .then(result => {
 if (cancelled) return;
 setPackages(result.page.items);
 setTotal(result.page.total);
 setTenant(result.tenant);
 setError(null);
 })
 .catch((loadError: unknown) => {
 if (cancelled) return;
 setError(apiErrorMessage(loadError));
 setPackages([]);
 });
 return () => { cancelled = true; };
 }, [statusFilter, ownerFilter, createdFrom, createdTo]);

 const openPackage = useCallback(async (packageId: string) => {
 setDetailError(null);
 try {
 const result = await loadPackageDetail(packageId);
 setDetail(result.detail);
 setTenant(result.tenant);
 setForm(formFromDetail(result.detail));
 setDecisionReason('');
 setWithdrawReason('');
 } catch (loadError) {
 setDetailError(apiErrorMessage(loadError));
 }
 }, []);

 useEffect(() => {
 if (!initialPackageId) return;
 let cancelled = false;
 loadPackageDetail(initialPackageId)
 .then(result => {
 if (cancelled) return;
 setDetail(result.detail);
 setTenant(result.tenant);
 setForm(formFromDetail(result.detail));
 })
 .catch((loadError: unknown) => {
 if (!cancelled) setDetailError(apiErrorMessage(loadError));
 });
 return () => { cancelled = true; };
 }, [initialPackageId]);

 useEffect(() => {
 if (detail?.decisionPackage.status !== 'DRAFT') return;
 let cancelled = false;
 loadReadyDocuments()
 .then(documents => { if (!cancelled) setReadyDocuments(documents); })
 .catch(() => { if (!cancelled) setReadyDocuments([]); });
 return () => { cancelled = true; };
 }, [detail?.decisionPackage.id, detail?.decisionPackage.status]);

 const applyDetail = (next: ApiPackageDetail, message: string) => {
 setDetail(next);
 setForm(formFromDetail(next));
 setDecisionReason('');
 showToast(message, 'success');
 void loadList();
 };

 const run = async (action: () => Promise<ApiPackageDetail>, message: string) => {
 setBusy(true);
 try {
 applyDetail(await action(), message);
 } catch (actionError) {
 showToast(apiErrorMessage(actionError), 'error');
 } finally {
 setBusy(false);
 }
 };

 const pkg = detail?.decisionPackage ?? null;
 const me = tenant?.userId ?? null;
 const manager = isManager(tenant);
 const canEdit = pkg !== null && pkg.status === 'DRAFT' && me !== null
 && (manager || pkg.ownerUserId === me || pkg.createdByUserId === me);
 const canSubmit = canEdit;
 const canWithdraw = pkg !== null && me !== null
 && ['DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED'].includes(pkg.status)
 && (manager || pkg.ownerUserId === me || pkg.createdByUserId === me);
 const canRevise = pkg !== null && pkg.status === 'CHANGES_REQUESTED' && me !== null
 && (manager || pkg.ownerUserId === me || pkg.createdByUserId === me);
 const selfDecision = pkg !== null && me !== null
 && (pkg.submittedByUserId === me || pkg.ownerUserId === me);
 const reviewerMismatch = pkg !== null && pkg.reviewerUserId !== null
 && pkg.reviewerUserId !== me;
 const canDecide = pkg !== null && pkg.status === 'SUBMITTED' && manager
 && !selfDecision && !reviewerMismatch;

 const saveDraft = () => {
 if (!pkg || !form) return;
 if (!UUID_PATTERN.test(form.ownerUserId.trim())) {
 showToast('Owner must be a user ID (UUID) of an active tenant member.', 'error');
 return;
 }
 if (form.reviewerUserId.trim() && !UUID_PATTERN.test(form.reviewerUserId.trim())) {
 showToast('Reviewer must be a user ID (UUID) of an active owner or admin, or blank.', 'error');
 return;
 }
 void run(
 () => updateDraft(pkg.id, {
 expectedVersion: pkg.version,
 title: form.title,
 description: form.description.trim() || null,
 ownerUserId: form.ownerUserId.trim(),
 reviewerUserId: form.reviewerUserId.trim() || null,
 proposedDisposition: (form.proposedDisposition || null) as ProposedDisposition | null,
 summary: form.summary.trim() || null,
 observations: form.observations.trim() || null,
 limitationsAcknowledged: form.limitationsAcknowledged,
 nextSteps: form.nextSteps.trim() || null,
 rationale: form.rationale.trim() || null,
 }),
 'Draft saved.',
 );
 };

 const decide = (decisionType: PackageDecisionType) => {
 if (!pkg) return;
 if (!decisionReason.trim()) {
 showToast('A rationale is required for every decision.', 'error');
 return;
 }
 void run(
 () => decidePackage(pkg.id, pkg.version, decisionType, decisionReason.trim()),
 decisionType === 'APPROVE_PREPARATION'
 ? 'Preparation approved. This authorizes no execution.'
 : 'Decision recorded.',
 );
 };

 const snapshot = pkg?.comparisonSnapshot ?? null;
 const scenarioNames = snapshot?.scenarios.map(scenario => scenario.name) ?? [];
 const activeEvidence = detail?.evidence.filter(evidence => evidence.unlinkedAt === null) ?? [];
 const unlinkedEvidence = detail?.evidence.filter(evidence => evidence.unlinkedAt !== null) ?? [];

 return (
 <div>
 <div className="border border-status-warning bg-surface rounded-md p-4 mb-4" role="note">
 <p className="text-sm text-text-primary m-0 flex items-start gap-2">
 <FlaskConical aria-hidden="true" size={16} strokeWidth={1.5} className="mt-0.5 shrink-0" />
 <span>
 <span className="font-semibold">Decision preparation, not execution.</span>{' '}
 A package documents human preparation around a historical simulation snapshot.
 Simulations are not findings, events, remediation, accepted risk, or fact, and
 approving a package authorizes no change to any record.
 </span>
 </p>
 </div>

 <section aria-label="Decision packages">
 <SectionHeading title={`Decision packages (${total})`} />
 <FilterBar
 chips={[
 ...(statusFilter ? [{ label: `Status: ${PACKAGE_STATUS_LABELS[statusFilter as PackageStatus] ?? statusFilter}`, onRemove: () => setStatusFilter('') }] : []),
 ...(ownerFilter ? [{ label: `Owner user ID: ${ownerFilter}`, onRemove: () => setOwnerFilter('') }] : []),
 ...(createdFrom ? [{ label: `Created from: ${createdFrom}`, onRemove: () => setCreatedFrom('') }] : []),
 ...(createdTo ? [{ label: `Created to: ${createdTo}`, onRemove: () => setCreatedTo('') }] : []),
 ]}
 onClearAll={statusFilter || ownerFilter || createdFrom || createdTo
 ? () => { setStatusFilter(''); setOwnerFilter(''); setCreatedFrom(''); setCreatedTo(''); }
 : undefined}
 >
 <label className="text-xs text-text-secondary">Status
 <select aria-label="Package status filter" className={`${selectCls} mt-1`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
 <option value="">All statuses</option>
 {Object.entries(PACKAGE_STATUS_LABELS).map(([value, label]) => (
 <option key={value} value={value}>{label}</option>
 ))}
 </select></label>
 <label className="text-xs text-text-secondary">Owner user ID
 <Input aria-label="Package owner filter" className="mt-1" value={ownerFilter} onChange={e => setOwnerFilter(e.target.value)} placeholder="Owner UUID (optional)" /></label>
 <label className="text-xs text-text-secondary">Created from
 <Input aria-label="Created from filter" className="mt-1" type="date" value={createdFrom} onChange={e => setCreatedFrom(e.target.value)} /></label>
 <label className="text-xs text-text-secondary">Created to
 <Input aria-label="Created to filter" className="mt-1" type="date" value={createdTo} onChange={e => setCreatedTo(e.target.value)} /></label>
 </FilterBar>

 {error && <p className="text-sm text-risk-critical mt-4" role="alert">{error}</p>}
 {packages === null && <p className="text-sm text-text-secondary mt-4">Loading decision packages…</p>}
 {packages !== null && packages.length === 0 && !error && (
 <div className="mt-4">
 <EmptyState icon={Scale} title="No decision packages"
 description="Run a scenario comparison and choose “Prepare decision package” to document preparation, evidence, and independent review around it."
 whatItIs="A documented preparation package around a historical simulation snapshot."
 whyItsEmpty="No package matches the current filters, or none has been created yet." />
 </div>
 )}
 {packages !== null && packages.length > 0 && (
 <DataTable
 caption="Decision packages"
 columns={[
 {
 key: 'package',
 header: 'Package',
 render: (summary) => (
 <span>
 <button type="button" className="font-medium text-text-primary underline-offset-2 hover:underline text-left" onClick={() => void openPackage(summary.id)}>
 {summary.title}
 </button>
 <span className="block text-xs text-text-secondary mt-1">
 {summary.scenarioCount} scenarios · submission #{summary.submissionVersion}
 </span>
 </span>
 ),
 },
 { key: 'status', header: 'Status', render: (summary) => statusMark(summary.status) },
 {
 key: 'disposition',
 header: 'Proposed disposition',
 render: (summary) => (summary.proposedDisposition
 ? DISPOSITION_LABELS[summary.proposedDisposition] : 'Not proposed yet'),
 },
 { key: 'owner', header: 'Owner', render: (summary) => userLabel(summary.ownerUserId, tenant) },
 {
 key: 'snapshot',
 header: 'Snapshot',
 render: (summary) => (
 <span>
 Historical, {formatInstant(summary.comparisonGeneratedAt)}
 {summary.comparisonComplete ? '' : ' · incomplete comparison'}
 </span>
 ),
 },
 { key: 'evidence', header: 'Evidence', numeric: true, render: (summary) => <span className="font-mono">{summary.evidenceCount}</span> },
 { key: 'created', header: 'Created', render: (summary) => <span className="font-mono text-xs">{formatInstant(summary.createdAt)}</span> },
 ]}
 rows={packages}
 rowKey={(summary) => summary.id}
 />
 )}
 </section>

 {detailError && (
 <div className="border border-status-warning bg-surface rounded-md p-4 mt-4" role="alert">
 <p className="text-sm text-text-secondary m-0">Package could not be loaded: {detailError}</p>
 </div>
 )}

 {pkg && detail && snapshot && form && (
 <section aria-label={pkg.title} className="border border-border bg-surface rounded-md p-4 mt-4">
 <div className="flex flex-wrap items-center gap-3">
 <h2 className="text-base font-semibold text-text-primary m-0">{pkg.title}</h2>
 {statusMark(pkg.status)}
 {pkg.proposedDisposition && (
 <StatusChip tone="info" label={DISPOSITION_LABELS[pkg.proposedDisposition]} />
 )}
 </div>
 <div className="mt-3">
 <MetadataList items={[
 { term: 'Owner', value: userLabel(pkg.ownerUserId, tenant) },
 { term: 'Created by', value: userLabel(pkg.createdByUserId, tenant) },
 {
 term: 'Reviewer',
 value: pkg.reviewerUserId ? userLabel(pkg.reviewerUserId, tenant) : 'any independent manager',
 },
 ...(pkg.submittedByUserId ? [{
 term: 'Submitted by',
 value: `${userLabel(pkg.submittedByUserId, tenant)} at ${formatInstant(pkg.submittedAt)} (submission #${pkg.submissionVersion})`,
 }] : []),
 ...(pkg.withdrawnByUserId ? [{
 term: 'Withdrawn by',
 value: `${userLabel(pkg.withdrawnByUserId, tenant)} at ${formatInstant(pkg.withdrawnAt)}`,
 }] : []),
 ]} />
 </div>
 {pkg.status === 'APPROVED' && (
 <p className="text-sm text-text-secondary mt-2" role="note">
 Preparation approved. This is not execution authorization: no remediation, risk
 acceptance, vendor, grant, monitoring, or event change was made or authorized.
 </p>
 )}

 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 Historical comparison snapshot
 </h3>
 <p className="text-sm text-text-secondary mt-1">
 {snapshot.historicalNote} Generated {formatInstant(snapshot.generatedAt)}.
 Source records may have changed or been removed since; this snapshot stays as
 captured and remains understandable from its stored labels and stable ids.
 </p>
 <p className="text-sm text-text-secondary mt-1">{snapshot.notice}</p>
 {!snapshot.completeness.complete && (
 <p className="text-sm text-text-secondary mt-1" role="alert">
 Incomplete comparison: refused scenarios were not evaluated (never zero), and
 incomplete scenarios may understate recorded relationships.
 </p>
 )}
 <div className="grid gap-4 md:grid-cols-2 mt-4">
 {snapshot.scenarios.map(scenario => (
 <div key={scenario.scenarioId} className="border border-border bg-surface rounded-md p-4">
 <div className="flex flex-wrap items-center gap-2">
 <h4 className="text-sm font-semibold text-text-primary m-0">{scenario.name}</h4>
 {scenario.status === 'REFUSED'
 ? <StatusChip tone="moderate" label="Refused" />
 : <StatusChip tone="low" label="Completed" />}
 </div>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {typeLabel(scenario.scenarioType)} · target {scenario.targetName ?? scenario.targetId}
 {scenario.newMateriality && <> · hypothetical materiality: {scenario.newMateriality}</>}
 </p>
 {scenario.status === 'REFUSED' && scenario.refusal ? (
 <p className="text-sm text-text-secondary mt-3 mb-0">
 Refused ({scenario.refusal.code}): {scenario.refusal.message}
 </p>
 ) : (
 <>
 <p className="text-sm text-text-secondary mt-3 mb-0">
 {scenario.totalAffectedRecords} affected record(s) in total.
 </p>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {scenario.affectedCountsByCategory.map(count => (
 <li key={count.category}>
 {typeLabel(count.category)}: {count.distinctRecords}
 {' '}({count.directRecords} direct, {count.downstreamRecords} downstream)
 </li>
 ))}
 </ul>
 {scenario.resultSummary && (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 {scenario.resultSummary.hypotheticalStatement}
 </p>
 )}
 </>
 )}
 {scenario.limitations.length > 0 && (
 <ul className="text-xs text-text-secondary mt-3 mb-0 pl-5">
 {scenario.limitations.map(limitation => <li key={limitation}>{limitation}</li>)}
 </ul>
 )}
 </div>
 ))}
 </div>
 <ImpactList
 title="Shared impacts"
 impacts={snapshot.shared}
 omitted={snapshot.truncation.sharedImpactsOmitted}
 scenarioNames={scenarioNames}
 />
 <ImpactList
 title="Scenario-specific impacts"
 impacts={snapshot.scenarioSpecific}
 omitted={snapshot.truncation.scenarioSpecificImpactsOmitted}
 scenarioNames={scenarioNames}
 />
 <h4 className="text-sm font-semibold text-text-primary mt-6 mb-0">Source consistency</h4>
 <p className="text-sm text-text-secondary mt-1 mb-0">{snapshot.sourceConsistency.description}</p>
 <h4 className="text-sm font-semibold text-text-primary mt-4 mb-0">Limitations</h4>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {snapshot.limitations.map(limitation => <li key={limitation}>{limitation}</li>)}
 </ul>
 {snapshot.sourceRefs.length > 0 && (
 <>
 <h4 className="text-sm font-semibold text-text-primary mt-4 mb-0">Source references</h4>
 <ul className="text-xs text-text-secondary mt-2 mb-0 pl-5">
 {snapshot.sourceRefs.slice(0, 25).map(ref => <li key={ref} className="font-mono">{ref}</li>)}
 </ul>
 {snapshot.sourceRefs.length > 25 && (
 <p className="text-xs text-text-secondary mt-1">
 Showing the first 25 of {snapshot.sourceRefs.length} stored source references.
 </p>
 )}
 </>
 )}
 </div>

 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0">Preparation rationale</h3>
 {pkg.status === 'DRAFT' && !canEdit && (
 <p className="text-sm text-text-secondary mt-1" role="note">
 Only the package owner, its creator, or a manager can edit this draft.
 </p>
 )}
 {pkg.status !== 'DRAFT' && (
 <p className="text-sm text-text-secondary mt-1">
 Submitted content is frozen. Changes require a changes-requested decision and
 revision, or withdrawal.
 </p>
 )}
 <div className="grid gap-4 mt-4">
 <label className="text-xs text-text-secondary">Title
 <Input className="mt-1" value={form.title} disabled={!canEdit} onChange={e => setForm({ ...form, title: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Description
 <Textarea className="mt-1" value={form.description} disabled={!canEdit} onChange={e => setForm({ ...form, description: e.target.value })} /></label>
 <div className="grid gap-4 md:grid-cols-2">
 <label className="text-xs text-text-secondary">Owner user ID (UUID)
 <Input className="mt-1" value={form.ownerUserId} disabled={!canEdit} onChange={e => setForm({ ...form, ownerUserId: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Reviewer user ID (UUID, owner/admin, optional)
 <Input className="mt-1" value={form.reviewerUserId} disabled={!canEdit} onChange={e => setForm({ ...form, reviewerUserId: e.target.value })} placeholder="Blank = any independent manager" /></label>
 </div>
 <label className="text-xs text-text-secondary">Proposed disposition (proposal only, never an outcome)
 <select aria-label="Proposed disposition" className={`${selectCls} mt-1`} value={form.proposedDisposition} disabled={!canEdit} onChange={e => setForm({ ...form, proposedDisposition: e.target.value })}>
 <option value="">Not proposed yet</option>
 {Object.entries(DISPOSITION_LABELS).map(([value, label]) => (
 <option key={value} value={value}>{label}</option>
 ))}
 </select></label>
 <label className="text-xs text-text-secondary">Summary (required to submit)
 <Textarea className="mt-1" value={form.summary} disabled={!canEdit} onChange={e => setForm({ ...form, summary: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Observations (required to submit)
 <Textarea className="mt-1" value={form.observations} disabled={!canEdit} onChange={e => setForm({ ...form, observations: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Next steps (required to submit)
 <Textarea className="mt-1" value={form.nextSteps} disabled={!canEdit} onChange={e => setForm({ ...form, nextSteps: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Rationale (required to submit)
 <Textarea className="mt-1" value={form.rationale} disabled={!canEdit} onChange={e => setForm({ ...form, rationale: e.target.value })} /></label>
 <label className="flex items-start gap-2 text-sm text-text-secondary">
 <Checkbox
 checked={form.limitationsAcknowledged}
 disabled={!canEdit}
 onChange={e => setForm({ ...form, limitationsAcknowledged: e.target.checked })}
 />
 <span>{LIMITATIONS_ACKNOWLEDGEMENT}</span>
 </label>
 </div>
 {canEdit && (
 <div className="flex flex-wrap gap-3 mt-4">
 <Button type="button" variant="primary" size="sm" disabled={busy} onClick={saveDraft}>
 Save draft
 </Button>
 {canSubmit && (
 <Button
 type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => void run(
 () => submitPackage(pkg.id, pkg.version),
 'Submitted for independent review.',
 )}
 >
 Submit for review
 </Button>
 )}
 </div>
 )}
 {canRevise && (
 <Button
 type="button" variant="primary" size="sm" className="mt-4" disabled={busy}
 onClick={() => void run(() => revisePackage(pkg.id, pkg.version), 'Returned to draft for revision.')}
 >
 Revise (return to draft)
 </Button>
 )}
 </div>

 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0 flex items-center gap-2">
 <FileCheck2 aria-hidden="true" size={16} strokeWidth={1.5} />
 Evidence ({activeEvidence.length} linked)
 </h3>
 <p className="text-sm text-text-secondary mt-1">
 Evidence is supporting material only — linking never verifies a document or
 confirms the simulation. Links change only while the package is a draft, so the
 submitted set is exactly what the reviewer sees.
 </p>
 {activeEvidence.length === 0 && (
 <p className="text-sm text-text-secondary mt-2 mb-0">No evidence linked yet.</p>
 )}
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {activeEvidence.map(evidence => (
 <li key={evidence.linkId} className="mb-2">
 <span className="font-medium text-text-primary">{evidence.fileName}</span>
 <span className="block text-xs">
 {evidence.fileType} · {evidence.fileSize} bytes · {evidence.processingStatus}
 {' '}· linked by {userLabel(evidence.linkedByUserId, tenant)} at {formatInstant(evidence.linkedAt)}
 </span>
 {pkg.status === 'DRAFT' && canEdit && (
 <Button
 type="button" variant="outline" size="sm" className="mt-1" disabled={busy}
 onClick={() => void run(
 () => unlinkEvidence(pkg.id, evidence.linkId),
 'Evidence unlinked. The document is preserved.',
 )}
 >
 Unlink
 </Button>
 )}
 </li>
 ))}
 </ul>
 {unlinkedEvidence.length > 0 && (
 <p className="text-xs text-text-secondary mt-2">
 Previously unlinked: {unlinkedEvidence.map(evidence => evidence.fileName).join(', ')}
 {' '}(history retained).
 </p>
 )}
 {pkg.status === 'DRAFT' && canEdit && (
 <div className="flex flex-wrap items-end gap-3 mt-4">
 <label className="text-xs text-text-secondary">Ready document
 <select aria-label="Document to link" className={`${selectCls} mt-1`} value={documentToLink} onChange={e => setDocumentToLink(e.target.value)}>
 <option value="">Select a Ready document…</option>
 {readyDocuments
 .filter(document => !activeEvidence.some(evidence => evidence.documentId === document.id))
 .map(document => (
 <option key={document.id} value={document.id}>{document.fileName}</option>
 ))}
 </select></label>
 <Button
 type="button" variant="outline" size="sm" disabled={busy || !documentToLink}
 onClick={() => void run(
 () => linkEvidence(pkg.id, documentToLink),
 'Evidence linked.',
 )}
 >
 Link evidence
 </Button>
 </div>
 )}
 </div>

 {pkg.status === 'SUBMITTED' && (
 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0">Independent review</h3>
 {!manager && (
 <p className="text-sm text-text-secondary mt-1" role="note">
 Deciding requires an owner or admin role in this tenant.
 </p>
 )}
 {manager && selfDecision && (
 <p className="text-sm text-text-secondary mt-1" role="note">
 Self-decision is not allowed: the submitter and package owner cannot decide
 this package.
 </p>
 )}
 {manager && !selfDecision && reviewerMismatch && (
 <p className="text-sm text-text-secondary mt-1" role="note">
 Only the assigned reviewer ({userLabel(pkg.reviewerUserId, tenant)}) can decide
 this package.
 </p>
 )}
 {canDecide && (
 <>
 <label className="text-xs text-text-secondary block mt-3">Reviewer rationale (required)
 <Textarea className="mt-1" value={decisionReason} onChange={e => setDecisionReason(e.target.value)} /></label>
 <div className="flex flex-wrap gap-3 mt-3">
 <Button type="button" variant="primary" size="sm" disabled={busy} onClick={() => decide('APPROVE_PREPARATION')}>
 Approve preparation
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy} onClick={() => decide('REQUEST_CHANGES')}>
 Request changes
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy} onClick={() => decide('REJECT_PREPARATION')}>
 Reject preparation
 </Button>
 </div>
 <p className="text-xs text-text-secondary mt-2">
 Approving preparation authorizes no execution and changes no other record.
 </p>
 </>
 )}
 </div>
 )}

 {canWithdraw && (
 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0">Withdraw</h3>
 <label className="text-xs text-text-secondary block mt-2">Reason (optional)
 <Input className="mt-1" value={withdrawReason} onChange={e => setWithdrawReason(e.target.value)} /></label>
 <Button
 type="button" variant="outline" size="sm" className="mt-3" disabled={busy}
 onClick={() => void run(
 () => withdrawPackage(pkg.id, pkg.version, withdrawReason.trim() || null),
 'Package withdrawn. History stays readable.',
 )}
 >
 Withdraw package
 </Button>
 </div>
 )}

 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0">History</h3>
 {detail.versions.length === 0 && detail.decisions.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No submissions or decisions yet.
 </p>
 )}
 {detail.versions.map(version => (
 <div key={version.id} className="mt-3">
 <p className="text-sm text-text-secondary m-0">
 <span className="font-medium text-text-primary">
 Submission #{version.submissionVersion}
 </span>
 {' '}by {userLabel(version.submittedByUserId, tenant)} at {formatInstant(version.submittedAt)}
 {' '}· {DISPOSITION_LABELS[version.proposedDisposition]}
 {' '}· evidence: {version.evidenceRefs.length === 0
 ? 'none'
 : version.evidenceRefs.map(ref => ref.fileName).join(', ')}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Summary: {version.summary} Rationale: {version.rationale}
 </p>
 </div>
 ))}
 {detail.decisions.map(decision => (
 <div key={decision.id} className="mt-3">
 <p className="text-sm text-text-secondary m-0">
 {decisionMark(decision.decisionType)}
 {' '}by {userLabel(decision.decidedByUserId, tenant)} at {formatInstant(decision.decidedAt)}
 {' '}on submission #{decision.submissionVersion}: {decision.reason}
 </p>
 </div>
 ))}
 </div>

 <ExecutionPanel packageId={pkg.id} packageStatus={pkg.status} tenant={tenant} />

 <OutcomesReviewPanel packageId={pkg.id} tenant={tenant} />
 </section>
 )}
 </div>
 );
}
