// src/features/vendors/RiskDimensionsSection.tsx
import { useState } from 'react';
import { Info } from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { SectionHeading, StatusChip, DataTable, DetailDrawer, MetadataList } from '../../shared/ui/ledger';
import { HeatStrip } from '../../shared/ui/interiors';

export type EpistemicStatus = 'Known High' | 'Known Low' | 'Unknown' | 'Stale' | 'High Confidence' | 'Low Confidence';

export interface RiskDimensionItem {
 id: string;
 category: 'Security / Control Posture' | 'Business Impact' | 'Evidence Confidence' | 'Operational Dependency' | 'Exit Readiness' | 'Compliance & Regulatory';
 dimensionName: string;
 status: EpistemicStatus;
 confidenceScore: string;
 telemetrySummary: string;
 epistemicNote: string;
}

export interface RiskDimensionsModel {
 vendorId: string;
 dimensions: RiskDimensionItem[];
}

const DEFAULT_RISK_DIMENSIONS_MODEL: RiskDimensionsModel = {
 vendorId: 'vend-001',
 dimensions: [
 {
 id: 'dim_sec',
 category: 'Security / Control Posture',
 dimensionName: 'Perimeter Vulnerability Posture',
 status: 'Known High',
 confidenceScore: 'High Confidence (94% telemetry match)',
 telemetrySummary: '1 unpatched critical CVE (CVE-2026-1045) verified on external gateway.',
 epistemicNote: 'Scanned 4 hours ago via continuous automated surface discovery.'
 },
 {
 id: 'dim_biz',
 category: 'Business Impact',
 dimensionName: 'Core Billing & Ledger Coupling',
 status: 'Known High',
 confidenceScore: 'High Confidence (Direct architecture map)',
 telemetrySummary: 'Tightly coupled with automated payment settlements and invoicing queues.',
 epistemicNote: 'Verified against internal microservice dependency graph.'
 },
 {
 id: 'dim_evid',
 category: 'Evidence Confidence',
 dimensionName: 'SOC 2 Type II Attestation',
 status: 'Stale',
 confidenceScore: 'Low Confidence (Expired 4 days ago)',
 telemetrySummary: 'Attestation document expired on Oct 1, 2026; renewal report pending audit.',
 epistemicNote: 'Evidence validity lapsed; compliance status is currently unverified.'
 },
 {
 id: 'dim_dep',
 category: 'Operational Dependency',
 dimensionName: 'Sub-Processor & Cloud Infrastructure',
 status: 'Unknown',
 confidenceScore: 'Unknown / Unmapped',
 telemetrySummary: 'Tier-2 sub-processor data residency in non-standard jurisdictions is unconfirmed.',
 epistemicNote: 'Vendor failed to provide complete fourth-party sub-processor inventory.'
 },
 {
 id: 'dim_exit',
 category: 'Exit Readiness',
 dimensionName: 'Data Escrow & Transition Clause',
 status: 'Known Low',
 confidenceScore: 'High Confidence (Contract clause verified)',
 telemetrySummary: 'Standard 90-day transition assistance and secure data deletion verified in DPA.',
 epistemicNote: 'Legal review completed during Q3 contract onboarding.'
 }
 ]
};

export function RiskDimensionsSection({ model = DEFAULT_RISK_DIMENSIONS_MODEL }: { model?: RiskDimensionsModel }) {
 const [selectedDim, setSelectedDim] = useState<RiskDimensionItem | null>(null);

 // Epistemic status chip (ensuring Unknown/Stale never looks like low risk)
 const getEpistemicChip = (status: EpistemicStatus) => {
 switch (status) {
 case 'Known High': return <StatusChip label="Known High Risk" tone="critical" />;
 case 'Stale': return <StatusChip label="Stale Evidence" tone="moderate" />;
 case 'Unknown': return <StatusChip label="Unknown / Unverified" tone="moderate" />;
 case 'Known Low': return <StatusChip label="Known Low Risk" tone="low" />;
 default: return <StatusChip label={status} tone="neutral" />;
 }
 };

 return (
 <section>
 <SectionHeading
 title="Risk dimensions & epistemic certainty"
 description="Granular control breakdown with explicit confidence and uncertainty tracking"
 actions={(
 <span className="text-xs font-mono text-text-tertiary">
 {model.dimensions.length} Core Dimensions Tracked
 </span>
 )}
 />
 <div className="vx-panel p-5 space-y-4">
 <div className="flex items-start gap-2.5 text-xs text-text-secondary">
 <Info aria-hidden="true" size={16} strokeWidth={1.5} className="text-info shrink-0 mt-0.5" />
 <p className="m-0">
 Risk dimensions are evaluated with distinct confidence states. <strong className="text-text-primary font-medium">Unknown</strong> or <strong className="text-text-primary font-medium">Stale</strong> dimensions are intentionally highlighted to prevent unverified assumptions from mimicking low risk.
 </p>
 </div>

 <div>
 <p className="vx-kicker m-0 mb-2">Dimension strip · epistemic status</p>
 <HeatStrip
 ariaLabel={`Risk dimensions: ${model.dimensions.map(d => `${d.dimensionName} ${d.status}`).join(', ')}`}
 cells={model.dimensions.map(d => ({
 label: d.status,
 tone: d.status === 'Known High' ? 'bad' as const : d.status === 'Known Low' ? 'ok' as const : d.status === 'Unknown' ? 'none' as const : 'warn' as const,
 title: `${d.dimensionName} — ${d.status}`,
 }))}
 />
 </div>

 <DataTable
 caption="Risk dimensions"
 rows={model.dimensions}
 rowKey={(dim) => dim.id}
 onRowClick={(dim) => setSelectedDim(dim)}
 rowLabel={(dim) => `Inspect risk dimension ${dim.dimensionName}: ${dim.telemetrySummary}`}
 columns={[
 {
 key: 'dimension',
 header: 'Dimension',
 render: (dim) => (
 <span>
 <button type="button" onClick={(e) => { e.stopPropagation(); setSelectedDim(dim); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {dim.dimensionName}
 </button>
 <span className="block text-xs text-text-secondary mt-0.5">{dim.telemetrySummary}</span>
 </span>
 ),
 },
 {
 key: 'category',
 header: 'Category',
 render: (dim) => <span className="text-xs text-text-tertiary">{dim.category}</span>,
 },
 {
 key: 'confidence',
 header: 'Confidence',
 render: (dim) => <span className="text-xs font-mono text-text-tertiary">{dim.confidenceScore}</span>,
 },
 {
 key: 'status',
 header: 'Epistemic status',
 render: (dim) => getEpistemicChip(dim.status),
 },
 ]}
 />
 </div>

 <DetailDrawer
 open={selectedDim !== null}
 title={selectedDim?.dimensionName ?? ''}
 reference={selectedDim?.category}
 onClose={() => setSelectedDim(null)}
 >
 {selectedDim && (
 <div className="space-y-4">
 <MetadataList items={[
 { term: 'Epistemic status', value: getEpistemicChip(selectedDim.status) },
 { term: 'Confidence rationale', value: <span className="font-mono text-xs">{selectedDim.confidenceScore}</span> },
 ]} />
 <div className="space-y-1.5">
 <span className="text-xs font-medium text-text-tertiary block">Telemetry summary</span>
 <p className="text-sm font-medium text-text-primary leading-relaxed m-0">
 {selectedDim.telemetrySummary}
 </p>
 </div>
 <div className="space-y-1.5">
 <span className="text-xs font-medium text-text-tertiary block">Epistemic trace note</span>
 <p className="text-xs text-text-secondary leading-normal italic m-0">
 "{selectedDim.epistemicNote}"
 </p>
 </div>
 <div className="pt-3 border-t border-border flex justify-end">
 <Button type="button" size="sm" onClick={() => setSelectedDim(null)}>
 Close Inspector
 </Button>
 </div>
 </div>
 )}
 </DetailDrawer>
 </section>
 );
}