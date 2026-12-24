// src/features/command-center/CommandCenter.tsx
import { 
 AlertCircle, ShieldAlert, Clock, Activity, 
 FileX, Filter, FileText, Network, Scale
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { PageHeader, SectionHeading, MetricStrip, StatusChip, DataTable } from '../../shared/ui/ledger';
import { PortfolioRiskCard } from './PortfolioRiskCard';
import { getVendors } from '../../data/vendors';
import { getDecisions } from '../../data/decisions';
import { PortfolioPulse } from './PortfolioPulse';
import { materialChanges24h } from '../../data/materialChanges';
import { RiskEventsSummaryCard } from './RiskEventsSummaryCard';
import { DEV_ACTIVE_REMEDIATIONS } from './RemediationHealthCard';
import { MaterialChangesTimeline } from './MaterialChangesTimeline';
import { EvidenceHealthCard } from './EvidenceHealthCard';
import { RemediationHealthCard } from './RemediationHealthCard';
import { navigateTo, ViewKey } from '../../shared/navigation';


type TriageStatus = 'overdue' | 'warning' | 'pending';

export interface TriageItem {
 id: string;
 category: 'evidence' | 'risk' | 'remediation' | 'assessment' | 'contract' | 'fourth_party';
 vendor: string;
 what: string;
 why: string;
 who: string;
 whenLabel: string;
 status: TriageStatus;
 nextAction: string;
}

export const DEV_TRIAGE_ITEMS: TriageItem[] = [
 { 
 id: 't1', 
 category: 'remediation',
 vendor: 'SecureAuth Identity', 
 what: 'Critical vulnerability patching SLA breached', 
 why: 'Unpatched Zero-Day (CVE-2026-1045) exposed on perimeter scan.',
 who: 'Marcus Chen',
 whenLabel: '94 days overdue',
 status: 'overdue',
 nextAction: 'Escalate'
 },
 { 
 id: 't2', 
 category: 'evidence',
 vendor: 'CloudScale Infrastructure', 
 what: 'SOC 2 Type II report expired', 
 why: 'Creates a critical compliance gap for a Tier 1 infrastructure provider.',
 who: 'Sarah Jenkins',
 whenLabel: 'Overdue by 2 days',
 status: 'overdue',
 nextAction: 'Request Update'
 },
 { 
 id: 't3', 
 category: 'risk',
 vendor: 'Apex Gateway', 
 what: 'Material risk score increase (68 → 76)', 
 why: 'Multiple dark web credential exposures detected in the last 48 hours.',
 who: 'Security Ops',
 whenLabel: 'Today',
 status: 'warning',
 nextAction: 'Investigate'
 },
 { 
 id: 't4', 
 category: 'assessment',
 vendor: 'DataFlow Analytics', 
 what: 'Annual SIG Core assessment submitted', 
 why: 'Vendor has completed the questionnaire and uploaded supporting artifacts.',
 who: 'Alex Rivera',
 whenLabel: 'Due in 2 days',
 status: 'pending',
 nextAction: 'Review'
 },
 { 
 id: 't5', 
 category: 'fourth_party',
 vendor: 'GlobalHR Systems', 
 what: 'New 4th-party sub-processor detected', 
 why: 'Added AWS eu-central-1, altering our approved geographic data residency boundaries.',
 who: 'Sarah Jenkins',
 whenLabel: 'Due in 7 days',
 status: 'pending',
 nextAction: 'Audit Sub-processor'
 },
];

/** Build triage items for expired vendor contracts.
 *  Surfaces vendors whose contractEnd has passed without renewal. */
function buildContractTriageItems(): TriageItem[] {
 const today = new Date();
 today.setHours(0, 0, 0, 0);
 return getVendors()
 .filter(v => v.status === 'Active' && v.contractEnd)
 .filter(v => {
 const end = new Date(v.contractEnd!);
 end.setHours(0, 0, 0, 0);
 return end < today;
 })
 .map(v => {
 const end = new Date(v.contractEnd!);
 const daysOverdue = Math.floor((today.getTime() - end.getTime()) / 86400000);
 const endLabel = end.toLocaleDateString('en-US', { month: 'short', day: 'numeric', year: 'numeric' });
 return {
 id: `contract-${v.id}`,
 category: 'contract' as const,
 vendor: v.name,
 what: 'Vendor contract expired',
 why: `Contract ended ${endLabel} (${daysOverdue} days ago). Renewal or offboarding decision required.`,
 who: v.owner,
 whenLabel: `Expired ${daysOverdue}d ago`,
 status: 'overdue' as const,
 nextAction: 'Review Contract',
 };
 });
}

/** Full triage list: static items + dynamically detected contract expirations. */
export function getTriageItems(): TriageItem[] {
 return [...DEV_TRIAGE_ITEMS, ...buildContractTriageItems()];
}

const getCategoryIcon = (category: TriageItem['category']) => {
 switch (category) {
 case 'remediation': return <ShieldAlert aria-hidden="true" size={16} className="text-risk-critical" strokeWidth={1.5} />;
 case 'evidence': return <FileX aria-hidden="true" size={16} className="text-risk-high" strokeWidth={1.5} />;
 case 'risk': return <Activity aria-hidden="true" size={16} className="text-status-warning" strokeWidth={1.5} />;
 case 'assessment': return <FileText aria-hidden="true" size={16} className="text-status-info" strokeWidth={1.5} />;
 case 'contract': return <Scale aria-hidden="true" size={16} className="text-text-secondary" strokeWidth={1.5} />;
 case 'fourth_party': return <Network aria-hidden="true" size={16} className="text-text-secondary" strokeWidth={1.5} />;
 default: return <AlertCircle aria-hidden="true" size={16} className="text-text-secondary" strokeWidth={1.5} />;
 }
};

const getStatusTone = (status: TriageStatus) => {
 switch (status) {
 case 'overdue': return 'critical' as const;
 case 'warning': return 'moderate' as const;
 case 'pending': return 'neutral' as const;
 }
};

export function CommandCenter() {
 const triageItems = getTriageItems();
 const recentDecisions = getDecisions().slice(0, 3);
 const handleTriageNavigate = (item: TriageItem) => {
 const viewMap: Record<string, ViewKey> = {
 remediation: 'remediation',
 evidence: 'evidence',
 assessment: 'assessments',
 monitoring: 'monitoring',
 vendor: 'vendors',
 fourth_party: 'fourth-parties',
 risk: 'risk-events',
 };
 const target = viewMap[item.category] || 'vendors';
 navigateTo(target, { vendorName: item.vendor });
 };
 return (
 <div className="space-y-8 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Command Center loaded. {triageItems.length} critical items require operational triage today.
 </div>

 {/* 1. Page Header */}
 <PageHeader
 reference="Overview"
 title="Command center"
 description={`${triageItems.length} open items require operational triage today.`}
 actions={(
 <span className="flex items-center text-xs text-text-tertiary font-mono" aria-label="Last updated time">
 <Clock aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
 Last updated: {new Date().toLocaleDateString('en-US', { month: 'short', day: 'numeric' })} at {new Date().toLocaleTimeString('en-US', { hour: 'numeric', minute: '2-digit' })}
 </span>
 )}
 />

 {/* 1b. Portfolio Pulse — the hook: health, stakes, and what's new, all live */}
 <PortfolioPulse
          changed24h={materialChanges24h()}
          breachedCount={DEV_ACTIVE_REMEDIATIONS.filter(i => { const s: Record<string, number> = { critical: 14, high: 30, moderate: 60, low: 90 }; return i.agingDays > (s[i.severity] ?? 90); }).length}
        />

 {/* 2. Needs Attention — attention register, not a boxed card list */}
 <section aria-label="Needs attention">
 <SectionHeading title="Needs attention" description={`${triageItems.length} items · triage queue`} />
 <DataTable
 caption="Needs attention triage queue"
 rows={triageItems}
 rowKey={(item) => item.id}
 onRowClick={handleTriageNavigate}
 rowLabel={(item) => `Review ${item.what} for ${item.vendor}. Status: ${item.status}. Assigned to ${item.who}.`}
 columns={[
 {
 key: 'vendor',
 header: 'Vendor',
 render: (item) => (
 <span className="inline-flex items-start gap-2">
 <span className="mt-0.5 shrink-0">{getCategoryIcon(item.category)}</span>
 <span>
 <span className="block text-sm font-medium text-text-primary">{item.vendor}</span>
 <span className="block text-xs text-text-tertiary">{item.category.replace('_', ' ')}</span>
 </span>
 </span>
 ),
 },
 {
 key: 'item',
 header: 'Item',
 render: (item) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); handleTriageNavigate(item); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {item.what}
 </button>
 <span className="block text-xs text-text-secondary mt-0.5">{item.why}</span>
 </span>
 ),
 },
 {
 key: 'owner',
 header: 'Owner',
 render: (item) => <span className="text-xs text-text-secondary">{item.who}</span>,
 },
 {
 key: 'due',
 header: 'Due',
 render: (item) => <StatusChip label={item.whenLabel} tone={getStatusTone(item.status)} />,
 },
 {
 key: 'action',
 header: '',
 render: (item) => (
 <Button type="button" variant="secondary" size="sm" onClick={(e) => { e.stopPropagation(); handleTriageNavigate(item); }}>
 {item.nextAction}
 </Button>
 ),
 },
 ]}
 />
 </section>

 {/* 3. Dashboard cards: two independent columns that grow with their own content.
 No rigid rows — any height difference only appears at the page bottom, never as a mid-page void. */}
 <div className="grid grid-cols-1 lg:grid-cols-2 gap-6 items-start">
 <div className="flex flex-col gap-6 min-w-0">
 <PortfolioRiskCard />

  <section>
 <SectionHeading title="Program coverage" />
 {(() => {
 const known = getVendors().length;
 const tiered = getVendors().filter(v => v.tieringComplete !== false).length;
 const assessed = getVendors().filter(v => v.assessmentStatus === 'Completed').length;
 const monitored = getVendors().filter(v => v.monitoringStatus === 'Active').length;
 const untiered = known - tiered;
 return (<>
 <MetricStrip
 ariaLabel="Program coverage"
 items={[
 { label: 'Known', value: known, onClick: () => navigateTo('vendors'), ariaLabel: `${known} known vendors. View vendors.` },
 { label: 'Tiered', detail: `of ${known}`, value: tiered, onClick: () => navigateTo('vendors'), ariaLabel: `${tiered} tiered vendors. View vendors.` },
 { label: 'Assessed', detail: `of ${known}`, value: assessed, onClick: () => navigateTo('vendors', { assessmentStatus: 'Completed' }), ariaLabel: `${assessed} assessed vendors. View vendors with completed assessments.` },
 { label: 'Monitored', detail: `of ${known}`, value: monitored, onClick: () => navigateTo('vendors'), ariaLabel: `${monitored} monitored vendors. View vendors.` },
 ]}
 />
 {untiered > 0 && (
 <div className="mt-3 flex items-start gap-2 text-sm text-text-secondary">
 <Filter aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary shrink-0 mt-0.5" />
 <p className="m-0"><strong className="text-text-primary font-semibold">{untiered} vendors</strong> have no tier. Assign one so they get the right review schedule.</p>
 </div>
 )}
 </>);
 })()}
  </section>
 <EvidenceHealthCard />
 </div>
 <div className="flex flex-col gap-6 min-w-0">
 <MaterialChangesTimeline />
 <RiskEventsSummaryCard />
 <RemediationHealthCard />
 </div>
 </div>



 {/* 6. Decisions */}
 <section>
 <SectionHeading title="Decisions" description="The official record of governance calls — who decided what, for which vendor, and when. Click a row to open it in the Decisions tab." />
 <DataTable
 caption="Governance decisions ledger"
 rows={recentDecisions}
 rowKey={(decision) => decision.id}
 onRowClick={(decision) => navigateTo('decisions', { search: decision.id })}
 rowLabel={(decision) => `Decision: ${decision.decisionTitle} for ${decision.vendorName}. View decision ${decision.id}.`}
 columns={[
 {
 key: 'timestamp',
 header: 'Timestamp',
 render: (decision) => <span className="text-text-tertiary tabular-nums font-mono text-xs">{decision.timestamp}</span>,
 },
 {
 key: 'action',
 header: 'Action',
 render: (decision) => (
 <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('decisions', { search: decision.id }); }} className="font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {decision.decisionTitle}
 </button>
 ),
 },
 {
 key: 'entity',
 header: 'Entity',
 render: (decision) => <span className="text-text-secondary">{decision.vendorName}</span>,
 },
 {
 key: 'actor',
 header: 'Actor',
 render: (decision) => <span className="text-text-secondary">{decision.decisionMaker}</span>,
 },
 ]}
 />
 </section>

 </div>
 );
}