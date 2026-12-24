// src/features/vendors/WhyThisExposure.tsx
import { Info } from 'lucide-react';
import { SectionHeading, StatusChip, DataTable } from '../../shared/ui/ledger';
import { navigateTo } from '../../shared/navigation';

export interface ExposureDimension {
 id: string;
 label: string;
 status: 'Critical' | 'Warning' | 'Healthy' | 'Unknown';
 scoreImpact: string;
 narrative: string;
}

export interface ExposureExplanationModel {
 vendorId: string;
 compositeScore: number;
 engineState: 'Live' | 'Scheduled Recompute';
 summaryStatement: string;
 dimensions: ExposureDimension[];
}

interface WhyThisExposureProps {
 model?: ExposureExplanationModel;
 vendorName?: string;
}

// Each risk driver deep-links to the tab that owns that data.
const DIMENSION_DESTINATIONS: Record<string, 'remediation' | 'evidence' | 'risk-events' | 'fourth-parties' | 'vendors' | 'decisions'> = {
 security_posture: 'remediation',
 business_criticality: 'vendors',
 evidence_quality: 'evidence',
 material_events: 'risk-events',
 open_remediation: 'remediation',
 dependency_exposure: 'fourth-parties',
 exit_readiness: 'decisions',
};

const DEFAULT_FALLBACK_MODEL: ExposureExplanationModel = {
 vendorId: 'vend-001',
 compositeScore: 88,
 engineState: 'Live',
 summaryStatement: 'Composite risk posture is heavily weighted by an expired SOC 2 attestation combined with active perimeter CVE remediation aging past SLA thresholds.',
 dimensions: [
 {
 id: 'security_posture',
 label: 'Security / Control Posture',
 status: 'Critical',
 scoreImpact: '+32 pts risk',
 narrative: '1 unpatched CVE (CVE-2026-1045) detected on customer-facing perimeter gateway.'
 },
 {
 id: 'business_criticality',
 label: 'Business Criticality',
 status: 'Warning',
 scoreImpact: '+20 pts risk',
 narrative: 'Classified as Tier 1 - Critical with direct read/write conduits to the core billing ledger.'
 },
 {
 id: 'evidence_quality',
 label: 'Evidence Quality',
 status: 'Critical',
 scoreImpact: '+18 pts risk',
 narrative: 'Primary SOC 2 Type II attestation expired 4 days ago; recertification report pending.'
 },
 {
 id: 'material_events',
 label: 'Material Events',
 status: 'Healthy',
 scoreImpact: '0 pts impact',
 narrative: 'Zero dark web credential leaks or executive leadership changes recorded in the past 90 days.'
 },
 {
 id: 'open_remediation',
 label: 'Open Remediation',
 status: 'Warning',
 scoreImpact: '+10 pts risk',
 narrative: '5 active findings in queue, including 1 overdue finding exceeding 60-day SLA.'
 },
 {
 id: 'dependency_exposure',
 label: 'Dependency Exposure',
 status: 'Warning',
 scoreImpact: '+8 pts risk',
 narrative: '12 sub-processors mapped, with 2 operating in non-standard regulatory jurisdictions.'
 },
 {
 id: 'exit_readiness',
 label: 'Exit Readiness',
 status: 'Healthy',
 scoreImpact: '0 pts impact',
 narrative: 'Data escrow agreements and standard contractual transition clauses verified in DPA.'
 }
 ]
};

export function WhyThisExposure({ model = DEFAULT_FALLBACK_MODEL, vendorName }: WhyThisExposureProps) {
 const getStatusChip = (status: ExposureDimension['status']) => {
 switch (status) {
 case 'Critical': return <StatusChip label="Critical" tone="critical" />;
 case 'Warning': return <StatusChip label="Warning" tone="moderate" />;
 case 'Healthy': return <StatusChip label="Healthy" tone="low" />;
 default: return <StatusChip label="Pending Sync" tone="neutral" />;
 }
 };

 return (
 <section>
 <SectionHeading
 title="Why this exposure?"
 description="Deterministic risk driver decomposition engine"
 actions={(
 <span className="text-xs font-mono text-text-secondary">
 Engine State: <strong className="text-text-primary font-medium">{model.engineState}</strong>
 </span>
 )}
 />
 <div className="border border-border bg-surface rounded-md p-4 space-y-4">
 <div className="border-l-2 border-border-strong pl-3 space-y-1">
 <span className="text-xs font-medium text-text-tertiary">Synthesized risk driver rationale</span>
 <p className="text-sm font-medium text-text-primary leading-relaxed m-0">
 "{model.summaryStatement}"
 </p>
 </div>

 <DataTable
 caption="Risk driver dimensions"
 rows={model.dimensions}
 rowKey={(dim) => dim.id}
 onRowClick={(dim) => { const dest = DIMENSION_DESTINATIONS[dim.id]; if (dest && vendorName) navigateTo(dest, { vendorName }); }}
 rowLabel={(dim) => `${dim.label}: ${dim.narrative} View details.`}
 columns={[
 {
 key: 'dimension',
 header: 'Dimension',
 render: (dim) => (
 <span>
 <span className="block text-sm font-medium text-text-primary">{dim.label}</span>
 <span className="block text-xs text-text-secondary mt-0.5">{dim.narrative}</span>
 </span>
 ),
 },
 {
 key: 'impact',
 header: 'Score impact',
 numeric: true,
 render: (dim) => <span className="text-xs font-mono text-text-tertiary tabular-nums">{dim.scoreImpact}</span>,
 },
 {
 key: 'status',
 header: 'Status',
 render: (dim) => getStatusChip(dim.status),
 },
 ]}
 />

 <div className="flex items-center gap-2 pt-3 border-t border-border-subtle text-xs text-text-tertiary">
 <Info aria-hidden="true" size={16} strokeWidth={1.5} className="shrink-0 text-info" />
 <span className="m-0">This telemetry structure is fully modeled for automated ingestion via future governance decision engine webhooks.</span>
 </div>
 </div>
 </section>
 );
}