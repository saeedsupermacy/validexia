// src/features/evidence/ExtractedFactsWorkspace.tsx
import { useState, useEffect } from 'react';
import { 
 
 FileText, Search, Check, X, Info, Link 
} from 'lucide-react';
import { DataTable, DecisionStamp, FilterBar, PageHeader } from '../../shared/ui/ledger';
import { navigateTo, getNavParams, clearNavParams } from '../../shared/navigation';

export type ExtractionStatus = 'AI Extracted' | 'Manual Verified' | 'Needs Audit';
export type ReviewerDecisionStatus = 'Pending' | 'Verified' | 'Flagged';

export interface ExtractedFactRecord {
 id: string;
 factStatement: string;
 sourceDocument: string;
 vendorName: string;
 exactLocation: string;
 confidenceScore: string;
 extractionStatus: ExtractionStatus;
 reviewerStatus: ReviewerDecisionStatus;
 relatedControl: string;
}

const DEV_FACTS_DATA: ExtractedFactRecord[] = [
 {
 id: 'fact-01',
 factStatement: 'Encryption at rest is enabled using AES-256 keys managed via AWS KMS.',
 sourceDocument: 'CloudScale_SOC2_TypeII_2026.pdf',
 vendorName: 'CloudScale Infrastructure',
 exactLocation: 'Page 14, Section 4.1 (Data Encryption)',
 confidenceScore: '96.4% High',
 extractionStatus: 'AI Extracted',
 reviewerStatus: 'Verified',
 relatedControl: 'CC6.1 Logical Access Controls'
 },
 {
 id: 'fact-02',
 factStatement: 'Multi-factor authentication (MFA) is strictly enforced for all administrative console access.',
 sourceDocument: 'SecureAuth_ISO27001_Audit_Q4.pdf',
 vendorName: 'SecureAuth Identity',
 exactLocation: 'Page 8, Sub-clause 9.1.2 (Privileged Access)',
 confidenceScore: '92.1% High',
 extractionStatus: 'AI Extracted',
 reviewerStatus: 'Pending',
 relatedControl: 'ISO A.9 Access Control'
 },
 {
 id: 'fact-03',
 factStatement: 'Perimeter gateway firewall utilizes deprecated cipher suites on port 8443.',
 sourceDocument: 'ApexGateway_PenTest_2026.pdf',
 vendorName: 'Apex Gateway Payments',
 exactLocation: 'Page 22, Findings Log #3',
 confidenceScore: '74.5% Medium',
 extractionStatus: 'Needs Audit',
 reviewerStatus: 'Flagged',
 relatedControl: 'OWASP Top 10 / Vuln Mgmt'
 },
 {
 id: 'fact-04',
 factStatement: 'Automated daily database backups are replicated across multi-region object storage.',
 sourceDocument: 'DataFlow_SIG_Lite_v4.xlsx',
 vendorName: 'DataFlow Analytics',
 exactLocation: 'Tab 3, Row 44 (Disaster Recovery)',
 confidenceScore: '98.9% High',
 extractionStatus: 'Manual Verified',
 reviewerStatus: 'Verified',
 relatedControl: 'SIG-BCR-02 Backup Integrity'
 }
];

export function ExtractedFactsWorkspace() {
 const [facts, setFacts] = useState<ExtractedFactRecord[]>(DEV_FACTS_DATA);
 const [searchQuery, setSearchQuery] = useState('');
 const [statusFilter, setStatusFilter] = useState<string>('All');

 // Deep link: pre-fill search when arriving from another tab
 useEffect(() => {
 const params = getNavParams();
 const q = params.search || params.vendorName;
 if (q && typeof q === 'string') {
 setSearchQuery(q);
 }
 if (q) clearNavParams();
 }, []);

 useEffect(() => {
 const handleKeyDown = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 if (searchQuery) setSearchQuery('');
 }
 };
 document.addEventListener('keydown', handleKeyDown);
 return () => document.removeEventListener('keydown', handleKeyDown);
 }, [searchQuery]);

 const filteredFacts = facts.filter(f => {
 const matchesSearch = 
 f.factStatement.toLowerCase().includes(searchQuery.toLowerCase()) ||
 f.vendorName.toLowerCase().includes(searchQuery.toLowerCase()) ||
 f.sourceDocument.toLowerCase().includes(searchQuery.toLowerCase()) ||
 f.relatedControl.toLowerCase().includes(searchQuery.toLowerCase());
 const matchesStatus = statusFilter === 'All' || f.reviewerStatus === statusFilter;
 return matchesSearch && matchesStatus;
 });

 const handleUpdateStatus = (id: string, newStatus: ReviewerDecisionStatus) => {
 setFacts(prev => prev.map(f => f.id === id ? { ...f, reviewerStatus: newStatus } : f));
 };

 const getReviewerBadge = (status: ReviewerDecisionStatus) => {
 switch (status) {
 case 'Verified':
 return <DecisionStamp tone="approved" label="Verified" />;
 case 'Pending':
 return <DecisionStamp tone="pending" label="Pending review" />;
 case 'Flagged':
 return <DecisionStamp tone="rejected" label="Flagged / disputed" />;
 }
 };

 return (
 <div className="space-y-6 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Extracted evidence facts ledger loaded. {filteredFacts.length} fact records match your filter criteria.
 </div>

 <PageHeader
 reference="Program"
 title="Extracted Evidence Facts Ledger"
 description="Inspect parsed compliance facts with strict source provenance, page citations, and confidence tracing."
 />

 {/* Epistemic Provenance Notice */}
 <div className="bg-base border border-border p-4 rounded-md flex items-start gap-3 text-xs text-text-secondary">
 <Info aria-hidden="true" size={16} className="text-info shrink-0 mt-0.5" />
 <p className="m-0">
 <strong className="text-text-primary">Epistemic Rule:</strong> AI-extracted compliance facts are unverified assertions until explicitly reviewed and tied to a verified control mapping. Provenance citations are mandatory for all risk model ingestions.
 </p>
 </div>

 <FilterBar
 chips={statusFilter !== 'All' ? [{ label: `Reviewer status: ${statusFilter}`, onRemove: () => setStatusFilter('All') }] : []}
 onClearAll={() => { setStatusFilter('All'); setSearchQuery(''); }}
 >
 <div className="relative w-full sm:w-80">
 <label htmlFor="factsSearchInput" className="sr-only">Search facts, vendors, controls</label>
 <Search aria-hidden="true" size={16} className="absolute left-3.5 top-1/2 -translate-y-1/2 text-text-tertiary" />
 <input
 id="factsSearchInput"
 type="search"
 value={searchQuery}
 onChange={(e) => setSearchQuery(e.target.value)}
 placeholder="Search facts, vendors, controls..."
 className="w-full bg-surface border border-border rounded-md pl-10 pr-4 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>

 <div className="flex items-center gap-2 overflow-x-auto pb-1 sm:pb-0" role="group" aria-label="Reviewer Status Filters">
 {['All', 'Verified', 'Pending', 'Flagged'].map((st) => (
 <button
 key={st}
 type="button"
 onClick={() => setStatusFilter(st)}
 className={`px-3 py-1.5 rounded-md text-xs font-semibold whitespace-nowrap transition-colors focus:outline-none focus:ring-2 focus:ring-info ${
 statusFilter === st
 ? 'bg-surface-hover text-text-primary font-semibold border border-border-strong'
 : 'bg-base border border-border text-text-secondary hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 {st}
 </button>
 ))}
 </div>
 </FilterBar>

 <DataTable
 caption="Extracted Evidence Facts and Provenance Ledger"
 rows={filteredFacts}
 rowKey={fact => fact.id}
 emptyMessage="No extracted facts match your filter criteria."
 columns={[
 {
 key: 'statement',
 header: 'Extracted statement',
 render: fact => (
 <p className="text-xs font-semibold text-text-primary leading-normal m-0 max-w-sm">
 "{fact.factStatement}"
 </p>
 ),
 },
 {
 key: 'source',
 header: 'Source & location citation',
 render: fact => (
 <>
 <div className="text-xs font-semibold text-text-primary flex items-center gap-1.5">
 <FileText aria-hidden="true" size={14} className="text-text-tertiary shrink-0" />
 <span className="truncate">{fact.sourceDocument}</span>
 </div>
 <span className="text-xs font-mono text-info mt-0.5 block">{fact.exactLocation}</span>
 </>
 ),
 },
 {
 key: 'control',
 header: 'Related control & vendor',
 render: fact => (
 <>
 <span className="text-xs font-mono font-medium text-text-primary bg-base px-2 py-1 rounded-sm border border-border block w-fit">
 {fact.relatedControl}
 </span>
 <span className="text-xs text-text-tertiary mt-1 block">{fact.vendorName}</span>
 </>
 ),
 },
 {
 key: 'confidence',
 header: 'Confidence & parsing',
 render: fact => (
 <>
 <span className="text-xs font-mono font-semibold text-text-primary block tabular-nums">{fact.confidenceScore}</span>
 <span className="text-xs text-text-tertiary font-medium">{fact.extractionStatus}</span>
 </>
 ),
 },
 {
 key: 'reviewer',
 header: 'Reviewer status',
 render: fact => getReviewerBadge(fact.reviewerStatus),
 },
 {
 key: 'actions',
 header: 'Governance actions',
 numeric: true,
 render: fact => (
 <div className="flex items-center justify-end gap-2 whitespace-nowrap">
 <button
 type="button"
 onClick={() => navigateTo('evidence', { vendorName: fact.vendorName })}
 className="inline-flex items-center gap-1.5 h-8 px-2.5 rounded-md text-xs font-semibold text-accent bg-accent-muted hover:bg-accent-muted transition-colors focus:outline-none focus:ring-2 focus:ring-info"
 >
 <Link aria-hidden="true" size={12} className="opacity-70" /> Show Citation
 </button>
 <button
 type="button"
 onClick={() => handleUpdateStatus(fact.id, 'Verified')}
 className={`inline-flex items-center gap-1.5 h-8 px-3 rounded-md text-xs font-semibold transition-all focus:outline-none focus:ring-2 focus:ring-info ${
 fact.reviewerStatus === 'Verified'
 ? 'bg-status-success text-white border border-transparent'
 : 'bg-status-success/10 text-status-success border border-transparent hover:bg-status-success/15 dark:text-status-success'
 }`}
 >
 <Check aria-hidden="true" size={14} />
 <span>Verify</span>
 </button>
 <button
 type="button"
 onClick={() => handleUpdateStatus(fact.id, 'Flagged')}
 className={`inline-flex items-center gap-1.5 h-8 px-3 rounded-md text-xs font-semibold transition-all focus:outline-none focus:ring-2 focus:ring-info ${
 fact.reviewerStatus === 'Flagged'
 ? 'bg-risk-critical text-white border border-transparent'
 : 'bg-risk-critical/10 text-risk-critical border border-transparent hover:bg-risk-critical/15 dark:text-risk-critical'
 }`}
 >
 <X aria-hidden="true" size={14} />
 <span>Flag</span>
 </button>
 </div>
 ),
 },
 ]}
 />

 </div>
 );
}