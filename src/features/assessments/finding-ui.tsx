// src/features/assessments/finding-ui.tsx
import { FileText } from 'lucide-react';
import type { ApiFinding } from './api';
import { shortId } from './view';

/**
 * Shared finding presentation components for the assessment screens
 * (detail and analyst review): the badge and the evidence-citation
 * block. The citation shows only fields the server resolved and
 * verified — a finding without an evidence record renders no
 * citation block. (The badge tone maps live in view.ts.)
 */

export function FindingBadge({ className, children }: { className: string; children: string }) {
 return (
 <span className={`px-2.5 py-1 rounded-full text-[10px] font-semibold uppercase tracking-wider w-fit ${className}`}>
 {children}
 </span>
 );
}

/** The server-verified citation for a finding, or nothing when the
 *  finding carries no evidence reference. */
export function FindingCitation({ finding }: { finding: ApiFinding }) {
 if (!finding.evidenceRecordId) return null;
 return (
 <div className="rounded-md bg-black/[0.03] dark:bg-white/[0.04] px-3 py-2.5 space-y-1">
 <p className="text-[11px] font-semibold uppercase tracking-wider text-text-tertiary flex items-center gap-1.5">
 <FileText aria-hidden="true" size={12} /> Evidence citation (server-verified)
 </p>
 {finding.evidenceQuote && (
 <p className="text-sm text-text-primary italic">“{finding.evidenceQuote}”</p>
 )}
 <p className="text-[11px] text-text-tertiary">
 Record {shortId(finding.evidenceRecordId)}
 {finding.evidencePageNumber !== null && <> · Page {finding.evidencePageNumber}</>}
 {finding.claimId && <> · Claim {shortId(finding.claimId)}</>}
 </p>
 </div>
 );
}
