// src/features/ai/BriefResultView.tsx
import { Ban, CheckCircle2 } from 'lucide-react';
import type { ParsedBrief } from './briefParsing';

/**
 * The one rendering of a Vendor Intelligence Brief, shared by the Workbench
 * brief panel and the vendor record's brief history: an abstention renders
 * as an abstention (with its reason and gaps), a brief renders its summary,
 * cited key facts, data gaps and questions for the vendor.
 */
export function BriefResultView({ brief }: { brief: ParsedBrief }) {
 if (brief.abstained) {
 return (
 <div className="flex items-start gap-2.5 rounded-lg border border-status-warning/30 bg-status-warning/10 px-3.5 py-3">
 <Ban aria-hidden="true" size={16} className="text-status-warning shrink-0 mt-0.5" />
 <div>
 <p className="text-sm font-semibold text-text-primary m-0">The agent abstained</p>
 <p className="text-sm text-text-secondary mt-0.5 m-0">
 {brief.abstentionReason ?? 'The vendor record does not contain enough information for a defensible brief.'}
 </p>
 {brief.dataGaps.length > 0 && (
 <>
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary mt-3 mb-1">Missing information</p>
 <ul className="list-disc pl-5 space-y-0.5 text-sm text-text-secondary m-0">
 {brief.dataGaps.map((gap, i) => <li key={i}>{gap}</li>)}
 </ul>
 </>
 )}
 </div>
 </div>
 );
 }

 return (
 <div className="space-y-4">
 <div className="flex items-center gap-2 text-status-success">
 <CheckCircle2 aria-hidden="true" size={15} />
 <span className="text-xs font-semibold uppercase tracking-wider">Brief — from the vendor record</span>
 </div>
 {brief.summary && <p className="text-sm text-text-primary m-0 leading-relaxed">{brief.summary}</p>}
 {brief.keyFacts.length > 0 && (
 <div>
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary mb-1.5">Key facts</p>
 <ul className="space-y-1.5 m-0 p-0 list-none">
 {brief.keyFacts.map((fact, i) => (
 <li key={i} className="text-sm text-text-secondary flex flex-wrap items-baseline gap-2">
 <span>{fact.text}</span>
 {fact.source && (
 <span className="text-xs font-mono font-semibold uppercase tracking-wider px-1.5 py-0.5 rounded bg-info/10 text-info border border-info/20">
 source: {fact.source}
 </span>
 )}
 </li>
 ))}
 </ul>
 </div>
 )}
 {brief.dataGaps.length > 0 && (
 <div>
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary mb-1.5">Data gaps</p>
 <ul className="list-disc pl-5 space-y-0.5 text-sm text-text-secondary m-0">
 {brief.dataGaps.map((gap, i) => <li key={i}>{gap}</li>)}
 </ul>
 </div>
 )}
 {brief.questionsForVendor.length > 0 && (
 <div>
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary mb-1.5">Questions for the vendor</p>
 <ul className="list-disc pl-5 space-y-0.5 text-sm text-text-secondary m-0">
 {brief.questionsForVendor.map((q, i) => <li key={i}>{q}</li>)}
 </ul>
 </div>
 )}
 {!brief.summary && brief.keyFacts.length === 0 && brief.dataGaps.length === 0 && brief.questionsForVendor.length === 0 && (
 <p className="text-sm text-text-tertiary m-0">The brief came back empty — no summary, facts, gaps or questions were returned.</p>
 )}
 </div>
 );
}
