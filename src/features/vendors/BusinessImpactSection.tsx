// src/features/vendors/BusinessImpactSection.tsx
import React, { useState } from 'react';
import { 
 Briefcase, Database, DollarSign, ShieldAlert, Clock, 
 RefreshCw, Server, FileText 
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { SectionHeading, StatusChip, DataTable, DetailDrawer, MetadataList } from '../../shared/ui/ledger';

export interface BusinessImpactDimension {
 id: string;
 label: string;
 icon: React.ReactNode;
 severity: 'Critical' | 'High' | 'Moderate' | 'Low';
 headline: string;
 detailedAnalysis: string;
 metricLabel: string;
 metricValue: string;
}

export interface BusinessImpactModel {
 vendorId: string;
 overallImpactTier: string;
 summaryRationale: string;
 dimensions: BusinessImpactDimension[];
}

const DEFAULT_BUSINESS_IMPACT_MODEL: BusinessImpactModel = {
 vendorId: 'vend-001',
 overallImpactTier: 'Tier 1 - Extreme Business Exposure',
 summaryRationale: 'While technical perimeter security may be hardened, this vendor represents an existential operational risk due to tight coupling with core billing engines and multi-month vendor replacement friction.',
 dimensions: [
 {
 id: 'data_sensitivity',
 label: 'Data Sensitivity',
 icon: <Database aria-hidden="true" size={16} className="text-info" />,
 severity: 'Critical',
 headline: 'PCI-DSS Level 1 & Customer PII Handled',
 detailedAnalysis: 'Processes unencrypted primary account numbers (PAN) and authentication tokens across 3 active API gateways. Any data exfiltration triggers mandatory 72-hour regulatory disclosure under GDPR/CCPA.',
 metricLabel: 'Records Processed',
 metricValue: '1.4M active user records'
 },
 {
 id: 'operational_criticality',
 label: 'Operational Criticality',
 icon: <Server aria-hidden="true" size={16} className="text-risk-critical" />,
 severity: 'Critical',
 headline: 'Core Billing & Invoicing Dependency',
 detailedAnalysis: 'Serves as the underlying infrastructure for automated invoicing and payment settlement. An outage directly halts cash collection workflows within 4 hours.',
 metricLabel: 'Max Tolerable Downtime',
 metricValue: '2 hours (RTO)'
 },
 {
 id: 'revenue_dependency',
 label: 'Revenue Dependency',
 icon: <DollarSign aria-hidden="true" size={16} className="text-risk-critical" />,
 severity: 'High',
 headline: '$4.2M Quarterly Transaction Throughput',
 detailedAnalysis: 'Directly mediates approximately 35% of total enterprise recurring billing transactions. Failure results in immediate revenue deferral and billing queue stalls.',
 metricLabel: 'Throughput Share',
 metricValue: '35% of ARR flow'
 },
 {
 id: 'regulatory_impact',
 label: 'Regulatory Impact',
 icon: <ShieldAlert aria-hidden="true" size={16} className="text-status-warning" />,
 severity: 'High',
 headline: 'Strict DPA & SOC 2 Mandates',
 detailedAnalysis: 'Bound by strict Data Processing Agreements (DPAs) with severe indemnification caps. Non-compliance exposes the firm to statutory fines up to 4% of global turnover.',
 metricLabel: 'Statutory Exposure',
 metricValue: 'Up to €20M / 4% global rev'
 },
 {
 id: 'recovery_requirements',
 label: 'Recovery Requirements',
 icon: <Clock aria-hidden="true" size={16} className="text-status-warning" />,
 severity: 'Moderate',
 headline: 'Aggressive RPO / RTO SLAs',
 detailedAnalysis: 'Disaster recovery targets demand a Recovery Point Objective (RPO) of zero data loss and Recovery Time Objective (RTO) under 60 minutes for secondary failover.',
 metricLabel: 'SLA Target',
 metricValue: 'RPO: 0 | RTO: <60m'
 },
 {
 id: 'replacement_difficulty',
 label: 'Replacement Difficulty',
 icon: <RefreshCw aria-hidden="true" size={16} className="text-risk-critical" />,
 severity: 'Critical',
 headline: '6–9 Month Technical Migration Horizon',
 detailedAnalysis: 'Proprietary database schemas and custom SDK integrations mean migrating to an alternative cloud hosting provider requires deep engineering refactoring and extensive QA cycles.',
 metricLabel: 'Estimated Migration',
 metricValue: '210 engineering days'
 },
 {
 id: 'internal_system_dependency',
 label: 'Internal System Dependency',
 icon: <Briefcase aria-hidden="true" size={16} className="text-info" />,
 severity: 'High',
 headline: 'Tightly Coupled Microservices',
 detailedAnalysis: 'Connected directly to 4 internal microservices via synchronous gRPC calls. A failure cascades upstream, degrading customer dashboard responsiveness.',
 metricLabel: 'Upstream Services',
 metricValue: '4 dependent clusters'
 },
 {
 id: 'contractual_dependency',
 label: 'Contractual Dependency',
 icon: <FileText aria-hidden="true" size={16} className="text-text-secondary" />,
 severity: 'Moderate',
 headline: 'Multi-Year Lock-in with 90-Day Notice',
 detailedAnalysis: 'Current contract runs through Q4 2028 with strict early termination penalties equivalent to remaining licensing fees.',
 metricLabel: 'Lock-in Horizon',
 metricValue: 'Active through Oct 2028'
 }
 ]
};

export function BusinessImpactSection({ model = DEFAULT_BUSINESS_IMPACT_MODEL }: { model?: BusinessImpactModel }) {
 const [selectedDimension, setSelectedDimension] = useState<BusinessImpactDimension | null>(null);

 const getSeverityChip = (severity: BusinessImpactDimension['severity']) => {
 switch (severity) {
 case 'Critical': return <StatusChip label="Critical" tone="critical" />;
 case 'High': return <StatusChip label="High" tone="high" />;
 case 'Moderate': return <StatusChip label="Moderate" tone="moderate" />;
 case 'Low': return <StatusChip label="Low" tone="low" />;
 }
 };

 return (
 <section>
 <SectionHeading
 title="Business impact & enterprise coupling"
 description="Structured operational, financial, and regulatory exposure dimensions"
 actions={<StatusChip label={model.overallImpactTier} tone="critical" />}
 />
 <div className="border border-border bg-surface rounded-md p-4 space-y-4">
 <div className="border-l-2 border-border-strong pl-3 space-y-1">
 <span className="text-xs font-medium text-text-tertiary">Impact synthesis</span>
 <p className="text-sm font-medium text-text-primary leading-relaxed m-0">
 "{model.summaryRationale}"
 </p>
 </div>

 <DataTable
 caption="Business impact dimensions"
 rows={model.dimensions}
 rowKey={(dim) => dim.id}
 onRowClick={(dim) => setSelectedDimension(dim)}
 rowLabel={(dim) => `Inspect business impact dimension ${dim.label}: ${dim.headline}`}
 columns={[
 {
 key: 'dimension',
 header: 'Dimension',
 render: (dim) => (
 <span className="inline-flex items-center gap-2">
 <span aria-hidden="true" className="shrink-0">{dim.icon}</span>
 <button type="button" onClick={(e) => { e.stopPropagation(); setSelectedDimension(dim); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
 {dim.label}
 </button>
 </span>
 ),
 },
 {
 key: 'headline',
 header: 'Headline',
 render: (dim) => <span className="text-sm text-text-primary">{dim.headline}</span>,
 },
 {
 key: 'metric',
 header: 'Metric',
 render: (dim) => (
 <span className="text-xs font-mono text-text-tertiary">
 {dim.metricLabel}: <strong className="text-text-primary font-medium">{dim.metricValue}</strong>
 </span>
 ),
 },
 {
 key: 'severity',
 header: 'Severity',
 render: (dim) => getSeverityChip(dim.severity),
 },
 ]}
 />
 </div>

 <DetailDrawer
 open={selectedDimension !== null}
 title={selectedDimension?.label ?? ''}
 reference="Detailed operational exposure analysis"
 onClose={() => setSelectedDimension(null)}
 >
 {selectedDimension && (
 <div className="space-y-4">
 <MetadataList items={[
 { term: 'Severity level', value: getSeverityChip(selectedDimension.severity) },
 { term: selectedDimension.metricLabel, value: <span className="font-mono">{selectedDimension.metricValue}</span> },
 ]} />
 <div className="space-y-1.5">
 <span className="text-xs font-medium text-text-tertiary block">Key finding</span>
 <p className="text-sm font-medium text-text-primary m-0">{selectedDimension.headline}</p>
 </div>
 <div className="space-y-1.5">
 <span className="text-xs font-medium text-text-tertiary block">Operational impact analysis</span>
 <p className="text-sm text-text-secondary leading-relaxed m-0">
 {selectedDimension.detailedAnalysis}
 </p>
 </div>
 <div className="pt-3 border-t border-border flex justify-end">
 <Button type="button" size="sm" onClick={() => setSelectedDimension(null)}>
 Close Inspector
 </Button>
 </div>
 </div>
 )}
 </DetailDrawer>
 </section>
 );
}