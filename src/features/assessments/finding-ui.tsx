// src/features/assessments/finding-ui.tsx
import { FileText } from 'lucide-react';
import type { ApiFinding } from './api';
import { shortId } from './view';
import { DecisionStamp, StatusChip } from '../../shared/ui/ledger';

/**
 * Shared finding presentation components for the assessment screens
 * (detail and analyst review): the badge and the evidence-citation
 * block. The citation shows only fields the server resolved and
 * verified — a finding without an evidence record renders no
 * citation block. (The badge tone maps live in view.ts.)
 */

/**
 * Ledger badge: a recorded human decision (Approved / Rejected /
 * Pending Approval) renders as a DecisionStamp — approval is never
 * generic success. Every other finding label (type, severity) is a
 * StatusChip whose tone follows the source class from view.ts.
 */
export function FindingBadge({ className, children }: { className: string; children: string }) {
 if (children === 'Approved') return <DecisionStamp label={children} tone="approved" />;
 if (children === 'Rejected') return <DecisionStamp label={children} tone="rejected" />;
 if (children === 'Pending Approval') return <DecisionStamp label={children} tone="pending" />;
 const tone = className.includes('risk-critical')
 ? 'critical' as const
 : className.includes('risk-high')
 ? 'high' as const
 : className.includes('status-warning')
 ? 'moderate' as const
 : className.includes('status-success')
 ? 'low' as const
 : 'neutral' as const;
 return <StatusChip label={children} tone={tone} />;
}

/** The server-verified citation for a finding, or nothing when the
 *  finding carries no evidence reference. */
export function FindingCitation({ finding }: { finding: ApiFinding }) {
 if (!finding.evidenceRecordId) return null;
 return (
 <div className="border-l-2 border-border-strong pl-3 py-1 space-y-1">
 <p className="text-xs font-medium text-text-tertiary flex items-center gap-1.5 m-0">
 <FileText aria-hidden="true" size={16} strokeWidth={1.5} /> Evidence citation (server-verified)
 </p>
 {finding.evidenceQuote && (
 <p className="text-sm text-text-primary italic m-0">“{finding.evidenceQuote}”</p>
 )}
 <p className="text-xs text-text-tertiary font-mono m-0">
 Record {shortId(finding.evidenceRecordId)}
 {finding.evidencePageNumber !== null && <> · Page {finding.evidencePageNumber}</>}
 {finding.claimId && <> · Claim {shortId(finding.claimId)}</>}
 </p>
 </div>
 );
}
