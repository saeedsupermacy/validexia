// src/features/command-center/RemediationHealthCard.tsx
import { ArrowRight, UserCheck, CheckCircle2 } from 'lucide-react';
import { SectionHeading, MetricStrip, DataTable } from '../../shared/ui/ledger';
import { navigateTo } from '../../shared/navigation';

import { getRemediations } from '../../data/remediation';

// Local view type kept for the card's rendering (lowercase severity for styling)
interface RemediationItem {
 id: string;
 title: string;
 vendorName: string;
 vendorId: string;
 findingId: string;
 owner: string;
 agingDays: number;
 severity: 'critical' | 'high' | 'moderate' | 'low';
 dueDate: string;
}

/** Card items derived from the single shared remediation dataset — never hardcoded separately. */
export const DEV_ACTIVE_REMEDIATIONS: RemediationItem[] = getRemediations().map(r => ({
 id: r.id,
 title: r.title,
 vendorName: r.vendorName,
 vendorId: r.vendorId,
 findingId: r.evidenceFindingRef,
 owner: r.owner,
 agingDays: r.agingDays,
 severity: r.severity.toLowerCase() as RemediationItem['severity'],
 dueDate: r.dueDate,
}));

export function RemediationHealthCard() {
 const openCount = DEV_ACTIVE_REMEDIATIONS.length;
 const slaDays: Record<string, number> = { critical: 14, high: 30, moderate: 60, low: 90 };
 const breachedCount = DEV_ACTIVE_REMEDIATIONS.filter(i => i.agingDays > (slaDays[i.severity] ?? 90)).length;
 const bucket = (min: number, max: number) => DEV_ACTIVE_REMEDIATIONS.filter(i => i.agingDays >= min && i.agingDays < max).length;
 const agingBuckets = [
 { label: '<30d', count: bucket(0, 30), bucketKey: 'under30' },
 { label: '30–60d', count: bucket(30, 60), bucketKey: '30to60' },
 { label: '60–90d', count: bucket(60, 90), bucketKey: '60to90' },
 { label: '>90d (Breach)', count: bucket(90, Infinity), bucketKey: 'breach' },
 ];
 const handleItemClick = (item: RemediationItem, step: 'item' | 'vendor' | 'finding') => {
 if (step === 'vendor') {
 navigateTo('vendors', { vendorId: item.vendorId });
 } else if (step === 'finding') {
 navigateTo('evidence', { vendorName: item.vendorName });
 } else {
 navigateTo('remediation', { search: item.vendorName });
 }
 };

 return (
 <section>
 <SectionHeading
 title="Remediation health & SLA tracking"
 description="Tracking vulnerability resolution velocity and aging buckets."
 actions={(
 <span className="flex items-center gap-1.5 text-xs font-mono">
 <span className="text-risk-critical font-semibold">{breachedCount} Breached</span>
 <span className="text-text-tertiary">/ {openCount} Open</span>
 </span>
 )}
 />
 <div className="border border-border bg-surface rounded-md p-4 flex flex-col space-y-4">
 <div>
 <div className="flex justify-between text-xs font-medium mb-1">
 <span className="text-text-secondary">Vulnerability aging distribution</span>
 <span className="text-text-tertiary font-normal">SLA threshold: 90 days</span>
 </div>
 <p className="text-xs text-text-tertiary mb-2">How long open issues have waited for a fix — older boxes are closer to (or past) their deadline. Click a box to see those items.</p>
 <MetricStrip
 ariaLabel="Vulnerability aging distribution"
 items={agingBuckets.map((b, i) => ({
 label: b.label,
 detail: `of ${openCount}`,
 value: b.count,
 tone: i === 3 && b.count > 0 ? 'critical' as const : i >= 1 && b.count > 0 ? 'warning' as const : 'default' as const,
 onClick: () => navigateTo('remediation', { agingBucket: b.bucketKey }),
 ariaLabel: `${b.count} items aging ${b.label}. View in remediation.`,
 }))}
 />
 </div>

 <div>
 <div className="flex items-center justify-between mb-2">
 <h3 className="text-sm font-semibold text-text-primary m-0">Critical action queue</h3>
 <span className="text-xs text-text-tertiary">Workflow navigation path</span>
 </div>
 <DataTable
 caption="Critical remediation action queue"
 rows={DEV_ACTIVE_REMEDIATIONS}
 rowKey={(item) => item.id}
 columns={[
 {
 key: 'item',
 header: 'Item',
 render: (item) => (
 <button type="button" onClick={() => handleItemClick(item, 'item')} className="text-left text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded">
 {item.title}
 </button>
 ),
 },
 {
 key: 'due',
 header: 'Due',
 render: (item) => <span className={`text-xs font-medium tabular-nums ${item.severity === 'critical' ? 'text-risk-critical' : 'text-status-warning'}`}>{item.dueDate}</span>,
 },
 {
 key: 'owner',
 header: 'Owner',
 render: (item) => (
 <span className="inline-flex items-center gap-1.5 text-xs text-text-secondary">
 <UserCheck aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />
 <span>Owner: <strong className="text-text-primary font-medium">{item.owner}</strong></span>
 </span>
 ),
 },
 {
 key: 'path',
 header: 'Path',
 render: (item) => (
 <span className="inline-flex items-center gap-1.5 text-xs">
 <button type="button" onClick={() => handleItemClick(item, 'vendor')} className="text-accent hover:underline font-medium focus:outline-none focus:ring-2 focus:ring-info rounded" title="Jump to Vendor Profile">
 {item.vendorName}
 </button>
 <span className="text-text-tertiary" aria-hidden="true">→</span>
 <button type="button" onClick={() => handleItemClick(item, 'finding')} className="text-accent hover:underline font-medium focus:outline-none focus:ring-2 focus:ring-info rounded" title="Inspect underlying evidence finding">
 Finding Audit
 </button>
 </span>
 ),
 },
 ]}
 />
 </div>

 <div className="pt-3 border-t border-border flex items-center justify-between text-xs text-text-secondary">
 <div className="flex items-center gap-1.5">
 <CheckCircle2 aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-success" />
 <span>Velocity: <strong className="text-text-primary font-semibold">14.2d avg</strong> (30d)</span>
 </div>
 <button
 type="button"
 onClick={() => navigateTo('remediation')}
 className="font-medium text-accent hover:underline inline-flex items-center gap-1 focus:outline-none focus:ring-2 focus:ring-info rounded px-1"
 >
 <span>View all {openCount}</span>
 <ArrowRight aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 </div>
 </div>
 </section>
 );
}