// src/features/vendors/VendorDetailWorkspace.tsx
import { useState, useEffect, useMemo } from 'react';
import {
 Lock, Gavel, ChevronDown, Upload, Wrench, ExternalLink, UserX
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { PageHeader, SectionHeading, StatusChip, ReferenceId, DataTable, MetadataList } from '../../shared/ui/ledger';
import { NetworkErrorBanner, PermissionErrorModal, ExpiredSessionModal } from '../../shared/ui/ErrorStates';
import { navigateTo } from '../../shared/navigation';
import { WhyThisExposure } from './WhyThisExposure';
import { BusinessImpactSection } from './BusinessImpactSection';
import { RiskDimensionsSection } from './RiskDimensionsSection';
import { hasAuthoredDetail, buildExposureModel, buildBusinessImpactModel, buildRiskDimensionsModel } from './vendorDetailModel';
import { offboardVendor, getVendorsWithStatus } from '../../data/vendors';
import type { VendorRecord } from '../../data/vendors';
import { fetchVendorOnApi, apiErrorMessage } from './service';
import type { ApiVendor } from './api';
import { LiveVendorDetail } from './LiveVendorDetail';
import { getEvidenceForVendor } from '../../data/evidence';
import { getRemediationsForVendor, addRemediation, type RemediationSeverity } from '../../data/remediation';
import { getDecisionsForVendor, addDecision, type DecisionType } from '../../data/decisions';
import { recordMaterialChange } from '../../data/materialChanges';
import { showToast } from '../../shared/ui/toast';
import { Dialog } from '../../shared/ui/Dialog';

/** Detail view-model: canonical vendor fields plus related shared evidence/remediation/decision records. */
export interface VendorDetailViewModel extends VendorRecord {
 category: string;
 domain: string;
 dependentSystems: Array<{ name: string; dataHandled: string; residency: string }>;
 evidence: Array<{ name: string; status: string; date: string; confidence?: string }>;
 remediation: Array<{ id?: string; title: string; owner: string; aging: string; severity?: string }>;
 decisions: Array<{ date: string; action: string; actor: string; rationale: string }>;
}

interface VendorDetailProps {
 vendorId?: string;
 onBack?: () => void;
}

/**
 * Resolves the record source before rendering: a vendor that exists on the
 * real API gets the live detail view (real fields only); an id that only
 * exists in the demo registry keeps the existing demo detail; an id that
 * exists in neither shows an honest not-found state.
 */
type DetailResolution =
 | { phase: 'checking' }
 | { phase: 'live'; vendor: ApiVendor }
 | { phase: 'fixture' }
 | { phase: 'notfound'; message: string };

export function VendorDetailWorkspace({ vendorId = 'vend-001', onBack }: VendorDetailProps) {
 // Keyed by vendorId: an outcome only applies to the id it was resolved for,
 // so switching vendors derives 'checking' without a synchronous setState.
 const [resolved, setResolved] = useState<{ forId: string; outcome: DetailResolution } | null>(null);
 const resolution: DetailResolution =
 resolved && resolved.forId === vendorId ? resolved.outcome : { phase: 'checking' };

 useEffect(() => {
 let cancelled = false;
 (async () => {
 try {
 const vendor = await fetchVendorOnApi(vendorId);
 if (!cancelled) setResolved({ forId: vendorId, outcome: { phase: 'live', vendor } });
 } catch (error) {
 if (cancelled) return;
 if (getVendorsWithStatus().some(v => v.id === vendorId)) {
 setResolved({ forId: vendorId, outcome: { phase: 'fixture' } });
 } else {
 setResolved({ forId: vendorId, outcome: { phase: 'notfound', message: apiErrorMessage(error) } });
 }
 }
 })();
 return () => { cancelled = true; };
 }, [vendorId]);

 if (resolution.phase === 'checking') {
 return (
 <div className="pb-28">
 <div role="status" className="flex items-center gap-2.5 rounded-md border border-border bg-surface px-4 py-3 text-sm text-text-secondary">
 <div aria-hidden="true" className="w-4 h-4 border-2 border-accent/25 border-t-accent rounded-full animate-spin"></div>
 Loading vendor record…
 </div>
 </div>
 );
 }
 if (resolution.phase === 'live') {
 return <LiveVendorDetail initialVendor={resolution.vendor} onBack={onBack} />;
 }
 if (resolution.phase === 'notfound') {
 return (
 <div className="pb-28 space-y-4">
 <button
 type="button"
 onClick={onBack}
 className="text-xs font-semibold text-text-tertiary hover:text-text-primary transition-colors focus:outline-none focus:ring-2 focus:ring-info rounded"
 >
 ← Back to Vendor Portfolio
 </button>
 <div role="alert" className="rounded-md border border-border bg-surface px-5 py-6 text-center">
 <p className="text-sm font-semibold text-text-primary m-0">Vendor not found</p>
 <p className="text-sm text-text-secondary mt-1 m-0">{resolution.message}</p>
 </div>
 </div>
 );
 }
 return <FixtureVendorDetailWorkspace vendorId={vendorId} onBack={onBack} />;
}

function FixtureVendorDetailWorkspace({ vendorId = 'vend-001', onBack }: VendorDetailProps) {
 const [isActionsOpen, setIsActionsOpen] = useState(false);
 const [isOffboardOpen, setIsOffboardOpen] = useState(false);
 const [offboardChecklist, setOffboardChecklist] = useState({ accessRevoked: false, dataDestroyed: false, contractsClosed: false });
 const [isRemediationOpen, setIsRemediationOpen] = useState(false);
 const [isDecisionOpen, setIsDecisionOpen] = useState(false);
 const [remediationForm, setRemediationForm] = useState({ title: '', issue: '', severity: 'High' as RemediationSeverity, owner: '' });
 const [decisionForm, setDecisionForm] = useState({ title: '', type: 'Approve' as DecisionType, rationale: '' });
 // Bumped after creating a remediation/decision so the store-derived sections re-read.
 const [refreshTick, setRefreshTick] = useState(0);
 const [hasNetworkError, setHasNetworkError] = useState(false);
 const [showPermissionModal, setShowPermissionModal] = useState(false);
 const [showSessionExpired, setShowSessionExpired] = useState(false);

 useEffect(() => {
 const handleKeyDown = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 setIsActionsOpen(false);
 setIsOffboardOpen(false);
 setIsRemediationOpen(false);
 setIsDecisionOpen(false);
 setHasNetworkError(false);
 setShowPermissionModal(false);
 setShowSessionExpired(false);
 }
 };
 document.addEventListener('keydown', handleKeyDown);
 return () => document.removeEventListener('keydown', handleKeyDown);
 }, []);

 // Source of truth: shared vendor registry (matches the Vendors table).
 const sharedVendor = getVendorsWithStatus().find(v => v.id === vendorId) || getVendorsWithStatus()[0];
 const resolvedId = sharedVendor?.id ?? vendorId;
 const resolvedName = sharedVendor?.name ?? 'Unknown Vendor';

 // Evidence / remediation / decisions come from the live stores (demo seeds +
 // anything the user created), so this page can never disagree with the tabs.
 // Re-read when refreshTick bumps so newly created records appear immediately.
 const storeEvidence = useMemo(
 () => getEvidenceForVendor(resolvedId, resolvedName),
 [resolvedId, resolvedName, refreshTick]
 );
 const storeRemediations = useMemo(
 () => getRemediationsForVendor(resolvedId),
 [resolvedId, refreshTick]
 );
 const storeDecisions = useMemo(
 () => getDecisionsForVendor(resolvedId),
 [resolvedId, refreshTick]
 );

 // Vendors that ship with authored demo narratives keep them; everyone else
 // (user-added vendors) gets an honest model built from their OWN record —
 // never another vendor's story.
 const useHonestModels = !hasAuthoredDetail(resolvedId);
 const honestExposure = useMemo(
 () => (useHonestModels && sharedVendor ? buildExposureModel(sharedVendor) : undefined),
 [useHonestModels, sharedVendor]
 );
 const honestBusinessImpact = useMemo(
 () => (useHonestModels && sharedVendor ? buildBusinessImpactModel(sharedVendor) : undefined),
 [useHonestModels, sharedVendor]
 );
 const honestRiskDimensions = useMemo(
 () => (useHonestModels && sharedVendor ? buildRiskDimensionsModel(sharedVendor) : undefined),
 [useHonestModels, sharedVendor]
 );

 const vendor: VendorDetailViewModel = {
  ...(sharedVendor as VendorRecord),
  name: resolvedName,
  code: sharedVendor?.code ?? '—',
  criticality: sharedVendor?.criticality ?? 'Tier 2',
  monitoringStatus: sharedVendor?.monitoringStatus ?? '—',
  lastMaterialChange: sharedVendor?.lastMaterialChange ?? '—',
  category: sharedVendor?.category ?? '—',
  domain: sharedVendor?.domain ?? sharedVendor?.website ?? '',
  dependentSystems: sharedVendor?.dependentSystems ?? [],
  evidence: storeEvidence.map(ev => ({ name: ev.artifactName, status: ev.status, date: ev.expirationDate, confidence: ev.confidence })),
  remediation: storeRemediations.map(r => ({ id: r.id, title: r.title, owner: r.owner, aging: `${r.agingDays}d`, severity: r.severity })),
  decisions: storeDecisions.map(d => ({ date: d.timestamp, action: d.decisionTitle, actor: d.decisionMaker, rationale: d.decisionRationale })),
 };

 const isTerminated = vendor.status === 'Terminated';

 const handleCreateRemediation = () => {
 if (!remediationForm.title.trim()) return;
 const rec = addRemediation({
 title: remediationForm.title.trim(),
 issue: remediationForm.issue.trim() || remediationForm.title.trim(),
 vendorId: resolvedId,
 vendorName: resolvedName,
 owner: remediationForm.owner.trim() || 'Unassigned',
 severity: remediationForm.severity,
 });
 recordMaterialChange({
 objectName: resolvedName,
 objectType: 'Remediation',
 eventType: 'remediation_status',
 changeSummary: `New remediation opened: ${rec.title}`,
 severity: rec.severity === 'Critical' ? 'critical' : rec.severity === 'High' ? 'high' : rec.severity === 'Moderate' ? 'moderate' : 'low',
 contextReason: `Created from the vendor profile. Severity: ${rec.severity}. Owner: ${rec.owner}.`,
 actionLabel: 'View Remediation',
 });
 showToast(`Remediation created for ${resolvedName}`, 'success');
 setRemediationForm({ title: '', issue: '', severity: 'High', owner: '' });
 setIsRemediationOpen(false);
 setRefreshTick(t => t + 1);
 };

 const handleCreateDecision = () => {
 if (!decisionForm.title.trim()) return;
 const rec = addDecision({
 vendorId: resolvedId,
 vendorName: resolvedName,
 decisionTitle: decisionForm.title.trim(),
 decisionType: decisionForm.type,
 decisionRationale: decisionForm.rationale.trim() || 'Recorded from the vendor profile.',
 });
 recordMaterialChange({
 objectName: resolvedName,
 objectType: 'Decision',
 eventType: 'risk_change',
 changeSummary: `Governance decision recorded: ${rec.decisionTitle}`,
 severity: 'info',
 contextReason: `Decision type: ${rec.decisionType}. ${rec.decisionRationale}`,
 actionLabel: 'View Decisions',
 });
 showToast(`Decision recorded for ${resolvedName}`, 'success');
 setDecisionForm({ title: '', type: 'Approve', rationale: '' });
 setIsDecisionOpen(false);
 setRefreshTick(t => t + 1);
 };

 return (
 <div className="space-y-6 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Vendor detail workspace loaded for {vendor.name} ({vendor.code}).
 </div>

 {hasNetworkError && <NetworkErrorBanner onRetry={() => setHasNetworkError(false)} />}
 {showPermissionModal && <PermissionErrorModal onClose={() => setShowPermissionModal(false)} />}
 {showSessionExpired && <ExpiredSessionModal onReauth={() => setShowSessionExpired(false)} />}

 <div className="flex items-center justify-between">
 <button
 type="button"
 onClick={onBack}
 className="text-xs font-medium text-text-tertiary hover:text-text-primary transition-colors flex items-center gap-1.5 focus:outline-none focus:ring-2 focus:ring-info rounded"
 >
 <span>← Back to Vendor Portfolio</span>
 </button>
 </div>

 <PageHeader
 reference={vendor.code}
 title={vendor.name}
 description={`${vendor.category} · ${vendor.domain} · ${vendor.monitoringStatus}`}
 actions={(
 <>
 <div className="relative flex items-center gap-2 shrink-0">
 <Button variant="primary" size="sm" disabled={isTerminated} title={isTerminated ? 'Vendor is terminated — assessments are disabled' : undefined} onClick={() => navigateTo('assessments', { vendorName: vendor.name, launchAssessment: 'true', from: 'Vendor Profile' })} aria-label={`Start assessment for ${vendor.name}`}>
 Start Assessment
 </Button>
 <div className="relative">
 <Button variant="secondary" size="sm" onClick={() => setIsActionsOpen(!isActionsOpen)} className="gap-1.5">
 <span>Actions</span>
 <ChevronDown size={16} strokeWidth={1.5} />
 </Button>
 {isActionsOpen && (
 <div role="menu" className="absolute right-0 mt-2 w-52 bg-surface border border-border-strong rounded-md shadow-pop z-50 p-1.5 space-y-0.5">
 <button role="menuitem" disabled={isTerminated} onClick={() => { setIsActionsOpen(false); navigateTo('evidence', { vendorName: vendor.name, openUpload: 'true', from: 'Vendor Profile' }); }} className="w-full text-left px-3 py-2 text-xs font-medium text-text-secondary hover:text-text-primary hover:bg-surface-hover rounded-md flex items-center gap-2 disabled:opacity-40 disabled:cursor-not-allowed disabled:hover:bg-transparent disabled:hover:text-text-secondary">
 <Upload size={16} strokeWidth={1.5} /> Upload Evidence
 </button>
 <button role="menuitem" disabled={isTerminated} onClick={() => { setIsActionsOpen(false); setIsRemediationOpen(true); }} className="w-full text-left px-3 py-2 text-xs font-medium text-text-secondary hover:text-text-primary hover:bg-surface-hover rounded-md flex items-center gap-2 disabled:opacity-40 disabled:cursor-not-allowed disabled:hover:bg-transparent disabled:hover:text-text-secondary">
 <Wrench size={16} strokeWidth={1.5} /> Create Remediation
 </button>
 <button role="menuitem" disabled={isTerminated} onClick={() => { setIsActionsOpen(false); setIsDecisionOpen(true); }} className="w-full text-left px-3 py-2 text-xs font-medium text-text-secondary hover:text-text-primary hover:bg-surface-hover rounded-md flex items-center gap-2 disabled:opacity-40 disabled:cursor-not-allowed disabled:hover:bg-transparent disabled:hover:text-text-secondary">
 <Gavel size={16} strokeWidth={1.5} /> Create Decision
 </button>
 <div className="h-px bg-border-subtle my-1" />
 <button role="menuitem" onClick={() => { setIsActionsOpen(false); if (vendor.domain) window.open(`https://${vendor.domain}`, '_blank', 'noopener'); }} className="w-full text-left px-3 py-2 text-xs font-medium text-text-secondary hover:text-text-primary hover:bg-surface-hover rounded-md flex items-center gap-2">
 <ExternalLink size={16} strokeWidth={1.5} /> Open Vendor Portal
 </button>
 {!isTerminated && (
 <>
 <div className="h-px bg-border-subtle my-1" />
 <button role="menuitem" onClick={() => { setIsActionsOpen(false); setIsOffboardOpen(true); setOffboardChecklist({ accessRevoked: false, dataDestroyed: false, contractsClosed: false }); }} className="w-full text-left px-3 py-2 text-xs font-medium text-risk-critical hover:bg-risk-critical/10 rounded-md flex items-center gap-2">
 <UserX size={16} strokeWidth={1.5} /> Offboard Vendor
 </button>
 </>
 )}
 </div>
 )}
 </div>
 </div>
 </>
 )}
 />
 <div className="flex flex-wrap items-center gap-2">
 <ReferenceId value={vendor.code} />
 <StatusChip label={vendor.criticality} tone="neutral" />
 {isTerminated && <StatusChip label="Terminated" tone="neutral" />}
 </div>
 <MetadataList items={[
 { term: 'Last material change', value: <span className="font-mono tabular-nums">{vendor.lastMaterialChange}</span> },
 ...(vendor.inherentRisk !== undefined ? [
 { term: 'Inherent risk', value: <span className="tabular-nums">{vendor.inherentRisk}</span> },
 { term: 'Residual risk', value: <span className="tabular-nums">{vendor.residualRisk}</span> },
 ] : []),
 ...(vendor.contractEnd ? [
 { term: 'Contract', value: (
 <span className="inline-flex items-center gap-2">
 <span className="font-mono tabular-nums">{vendor.contractStart} → {vendor.contractEnd}</span>
 {(() => {
 const daysLeft = Math.ceil((new Date(vendor.contractEnd).getTime() - Date.now()) / (1000 * 60 * 60 * 24));
 if (daysLeft < 0) return <StatusChip label="Expired" tone="critical" />;
 if (daysLeft < 90) return <StatusChip label={`Renews in ${daysLeft}d`} tone="moderate" />;
 return null;
 })()}
 </span>
 ) },
 ] : []),
 ]} />
 {vendor.inherentRisk !== undefined && (
 <div aria-label={`Inherent risk ${vendor.inherentRisk}, residual risk ${vendor.residualRisk}`}>
 <div className="h-1.5 rounded-sm bg-base border border-border overflow-hidden max-w-md" aria-hidden="true">
 <div className="h-full bg-risk-critical" style={{ width: `${vendor.inherentRisk}%` }} />
 </div>
 <p className="text-xs text-text-tertiary mt-1 m-0" title="Inherent risk is the exposure before controls; residual is what remains after your mitigations.">
 Inherent: <span className="font-medium text-text-primary tabular-nums">{vendor.inherentRisk}</span> → Residual: <span className="font-medium text-text-primary tabular-nums">{vendor.residualRisk}</span> ⓘ
 </p>
 </div>
 )}

 {/* Narrative sections: authored vendors keep their demo story; everyone else
 gets an honest model built from their OWN record — never borrowed fiction. */}
 <WhyThisExposure model={honestExposure} vendorName={vendor.name} />

 <BusinessImpactSection model={honestBusinessImpact} />
 <RiskDimensionsSection model={honestRiskDimensions} />

 <div className="grid grid-cols-1 lg:grid-cols-2 gap-6 items-start">
 <section>
 <SectionHeading title="Dependent systems & data scope" />
 <DataTable
 caption="Dependent systems and data scope"
 rows={vendor.dependentSystems}
 rowKey={(sys) => sys.name}
 onRowClick={() => navigateTo('fourth-parties', { vendorId: vendor.id, vendorName: vendor.name })}
 emptyMessage="No dependent systems recorded for this vendor yet."
 columns={[
 {
 key: 'system',
 header: 'System',
 render: (sys) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('fourth-parties', { vendorId: vendor.id, vendorName: vendor.name }); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {sys.name}
 </button>
 <span className="flex items-center gap-1.5 text-xs text-text-secondary mt-0.5">
 <Lock aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />
 <span>Data Classification: <strong className="text-text-primary font-medium">{sys.dataHandled}</strong></span>
 </span>
 </span>
 ),
 },
 {
 key: 'residency',
 header: 'Residency',
 render: (sys) => <span className="text-xs font-mono text-text-secondary">{sys.residency}</span>,
 },
 ]}
 />
 </section>

 <section>
 <SectionHeading title="Evidence & artifact verification" />
 <DataTable
 caption="Evidence and artifact verification"
 rows={vendor.evidence}
 rowKey={(ev) => ev.name}
 onRowClick={() => navigateTo('evidence', { vendorName: vendor.name })}
 emptyMessage="No evidence artifacts recorded for this vendor yet."
 columns={[
 {
 key: 'artifact',
 header: 'Artifact',
 render: (ev) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('evidence', { vendorName: vendor.name }); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {ev.name}
 </button>
 <span className="block text-xs text-text-tertiary mt-0.5 tabular-nums">{ev.date}</span>
 </span>
 ),
 },
 {
 key: 'status',
 header: 'Status',
 render: (ev) => <StatusChip label={ev.status} tone={ev.status === 'Expired' || ev.status === 'Missing' ? 'critical' : ev.status === 'Expiring' || ev.status === 'Stale' ? 'moderate' : 'low'} />,
 },
 ]}
 />
 </section>
 </div>

 <div className="grid grid-cols-1 lg:grid-cols-2 gap-6 items-start">
 <section>
 <SectionHeading title="Active remediation queue" />
 <DataTable
 caption="Active remediation queue"
 rows={vendor.remediation}
 rowKey={(rem) => rem.id ?? rem.title}
 onRowClick={() => navigateTo('remediation', { vendorName: vendor.name })}
 emptyMessage="No open remediation items for this vendor."
 columns={[
 {
 key: 'item',
 header: 'Item',
 render: (rem) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('remediation', { vendorName: vendor.name }); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {rem.title}
 </button>
 <span className="block text-xs text-text-secondary mt-0.5">Owner: <strong className="text-text-primary font-medium">{rem.owner}</strong></span>
 </span>
 ),
 },
 {
 key: 'aging',
 header: 'Aging',
 numeric: true,
 render: (rem) => <StatusChip label={rem.aging} tone={rem.severity === 'Critical' ? 'critical' : rem.severity === 'High' ? 'high' : rem.severity === 'Moderate' ? 'moderate' : 'neutral'} />,
 },
 ]}
 />
 </section>

 <section>
 <SectionHeading title="Governance decision history" />
 <DataTable
 caption="Governance decision history"
 rows={vendor.decisions}
 rowKey={(dec) => `${dec.date}-${dec.action}`}
 onRowClick={() => navigateTo('decisions', { vendorName: vendor.name })}
 emptyMessage="No governance decisions recorded for this vendor yet."
 columns={[
 {
 key: 'decision',
 header: 'Decision',
 render: (dec) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('decisions', { vendorName: vendor.name }); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {dec.action}
 </button>
 <span className="block text-xs text-text-secondary mt-0.5">Actor: <strong className="text-text-primary font-medium">{dec.actor}</strong></span>
 <span className="block text-xs text-text-secondary italic mt-0.5">"{dec.rationale}"</span>
 </span>
 ),
 },
 {
 key: 'date',
 header: 'Date',
 render: (dec) => <span className="text-xs font-mono text-text-tertiary tabular-nums">{dec.date}</span>,
 },
 ]}
 />
 </section>
 </div>
  <Dialog open={isOffboardOpen} onClose={() => setIsOffboardOpen(false)} title={`Offboard ${vendor.name}`} maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 <div className="flex items-center gap-3">
 <UserX aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-critical shrink-0" />
 <div>
 <h2 className="text-base font-semibold text-text-primary m-0">Offboard {vendor.name}?</h2>
 <p className="text-xs text-text-secondary mt-0.5 m-0">This terminates the vendor relationship. Complete all steps.</p>
 </div>
 </div>
 <div className="space-y-2.5">
 {[
 { key: 'accessRevoked', label: 'Revoke all system access', desc: 'Disable API keys, SSO, and integrations' },
 { key: 'dataDestroyed', label: 'Confirm data destruction', desc: 'Vendor confirms deletion of your data per DPA' },
 { key: 'contractsClosed', label: 'Close contracts & billing', desc: 'Terminate agreements and settle final invoices' },
 ].map((item) => (
 <label key={item.key} className="flex items-start gap-3 p-3 rounded-md border border-border bg-base cursor-pointer hover:border-border-strong transition-colors">
 <input
 type="checkbox"
 checked={offboardChecklist[item.key as keyof typeof offboardChecklist]}
 onChange={(e) => setOffboardChecklist({ ...offboardChecklist, [item.key]: e.target.checked })}
 className="mt-0.5 w-4 h-4 rounded accent-risk-critical"
 />
 <span>
 <span className="block text-sm font-semibold text-text-primary">{item.label}</span>
 <span className="block text-xs text-text-tertiary mt-0.5">{item.desc}</span>
 </span>
 </label>
 ))}
 </div>
 <div className="flex items-center justify-end gap-2 pt-1">
 <Button variant="secondary" size="sm" onClick={() => setIsOffboardOpen(false)}>Cancel</Button>
 <Button
 variant="primary"
 size="sm"
 disabled={!offboardChecklist.accessRevoked || !offboardChecklist.dataDestroyed || !offboardChecklist.contractsClosed}
 onClick={() => {
 if (offboardVendor(vendor.id, offboardChecklist)) {
 recordMaterialChange({
 objectName: vendor.name,
 objectType: 'Vendor',
 eventType: 'risk_change',
 changeSummary: `${vendor.name} was offboarded and marked Terminated`,
 severity: 'high',
 contextReason: 'Offboarding checklist completed: access revoked, data destroyed, contracts closed.',
 actionLabel: 'View Vendors',
 });
 showToast(`${vendor.name} offboarded`, 'success');
 setIsOffboardOpen(false);
 navigateTo('vendors');
 }
 }}
 className="bg-risk-critical hover:bg-risk-critical/90 border-risk-critical"
 >
 Confirm Offboarding
 </Button>
 </div>
 </div>
  </Dialog>

  <Dialog open={isRemediationOpen} onClose={() => setIsRemediationOpen(false)} title={`Create Remediation — ${vendor.name}`} maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 <div>
 <h2 className="text-base font-semibold text-text-primary m-0">Create remediation</h2>
 <p className="text-xs text-text-secondary mt-1 m-0">Open a corrective action item for {vendor.name}. It appears here and in the Remediation tab immediately.</p>
 </div>
 <div>
 <label htmlFor="rem-title" className="block text-xs font-medium text-text-secondary mb-1.5">Title</label>
 <input
 id="rem-title"
 type="text"
 value={remediationForm.title}
 onChange={(e) => setRemediationForm({ ...remediationForm, title: e.target.value })}
 placeholder="e.g. Renew expired SOC 2 attestation"
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 <div>
 <label htmlFor="rem-issue" className="block text-xs font-medium text-text-secondary mb-1.5">Description</label>
 <textarea
 id="rem-issue"
 value={remediationForm.issue}
 onChange={(e) => setRemediationForm({ ...remediationForm, issue: e.target.value })}
 placeholder="What needs to be fixed?"
 rows={3}
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info resize-y"
 />
 </div>
 <div className="grid grid-cols-2 gap-3">
 <div>
 <label htmlFor="rem-severity" className="block text-xs font-medium text-text-secondary mb-1.5">Severity</label>
 <select
 id="rem-severity"
 value={remediationForm.severity}
 onChange={(e) => setRemediationForm({ ...remediationForm, severity: e.target.value as RemediationSeverity })}
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option value="Critical">Critical</option>
 <option value="High">High</option>
 <option value="Moderate">Moderate</option>
 <option value="Low">Low</option>
 </select>
 </div>
 <div>
 <label htmlFor="rem-owner" className="block text-xs font-medium text-text-secondary mb-1.5">Owner</label>
 <input
 id="rem-owner"
 type="text"
 value={remediationForm.owner}
 onChange={(e) => setRemediationForm({ ...remediationForm, owner: e.target.value })}
 placeholder="Unassigned"
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 </div>
 <div className="flex items-center justify-end gap-2 pt-1">
 <Button variant="secondary" size="sm" onClick={() => setIsRemediationOpen(false)}>Cancel</Button>
 <Button variant="primary" size="sm" disabled={!remediationForm.title.trim()} onClick={handleCreateRemediation}>Create Remediation</Button>
 </div>
 </div>
  </Dialog>

  <Dialog open={isDecisionOpen} onClose={() => setIsDecisionOpen(false)} title={`Create Decision — ${vendor.name}`} maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 <div>
 <h2 className="text-base font-semibold text-text-primary m-0">Create decision</h2>
 <p className="text-xs text-text-secondary mt-1 m-0">Record a governance decision for {vendor.name}. It appears here and in the Decisions ledger immediately.</p>
 </div>
 <div>
 <label htmlFor="dec-title" className="block text-xs font-medium text-text-secondary mb-1.5">Decision title</label>
 <input
 id="dec-title"
 type="text"
 value={decisionForm.title}
 onChange={(e) => setDecisionForm({ ...decisionForm, title: e.target.value })}
 placeholder="e.g. Approve conditional use pending evidence renewal"
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 <div>
 <label htmlFor="dec-type" className="block text-xs font-medium text-text-secondary mb-1.5">Decision type</label>
 <select
 id="dec-type"
 value={decisionForm.type}
 onChange={(e) => setDecisionForm({ ...decisionForm, type: e.target.value as DecisionType })}
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option value="Approve">Approve</option>
 <option value="Approve with conditions">Approve with conditions</option>
 <option value="Reject">Reject</option>
 <option value="Accept risk">Accept risk</option>
 <option value="Request remediation">Request remediation</option>
 <option value="Reassess">Reassess</option>
 </select>
 </div>
 <div>
 <label htmlFor="dec-rationale" className="block text-xs font-medium text-text-secondary mb-1.5">Rationale</label>
 <textarea
 id="dec-rationale"
 value={decisionForm.rationale}
 onChange={(e) => setDecisionForm({ ...decisionForm, rationale: e.target.value })}
 placeholder="Why is this the right call? This becomes the audit trail."
 rows={3}
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info resize-y"
 />
 </div>
 <div className="flex items-center justify-end gap-2 pt-1">
 <Button variant="secondary" size="sm" onClick={() => setIsDecisionOpen(false)}>Cancel</Button>
 <Button variant="primary" size="sm" disabled={!decisionForm.title.trim()} onClick={handleCreateDecision}>Record Decision</Button>
 </div>
 </div>
  </Dialog>
</div>
 



);
}