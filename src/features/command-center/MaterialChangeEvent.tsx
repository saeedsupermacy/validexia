// src/features/command-center/MaterialChangeEvent.tsx
import { 
 ShieldAlert, FileCheck, AlertTriangle, Activity, 
 Network, Scale, Wrench, Clock, ArrowUpRight 
} from 'lucide-react';
import { navigateTo } from '../../shared/navigation';

export type ChangeEventType = 
 | 'risk_change' 
 | 'evidence_change' 
 | 'certificate_expiry' 
 | 'assessment_change' 
 | 'monitoring_signal' 
 | 'dependency_change' 
 | 'contract_obligation' 
 | 'remediation_status';

export type ChangeSeverity = 'critical' | 'high' | 'moderate' | 'low' | 'info';

export interface MaterialChangeEventData {
 id: string;
 timestamp: string;
 occurredAt?: number;
 objectName: string;
 objectType: string;
 eventType: ChangeEventType;
 changeSummary: string;
 severity: ChangeSeverity;
 contextReason: string;
 actionLabel?: string;
 actionUrl?: string;
}

interface MaterialChangeEventProps {
 event: MaterialChangeEventData;
}

function getEventIcon(type: ChangeEventType) {
 switch (type) {
 case 'risk_change': return <Activity aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'evidence_change': return <FileCheck aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'certificate_expiry': return <AlertTriangle aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'assessment_change': return <FileCheck aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'monitoring_signal': return <ShieldAlert aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'dependency_change': return <Network aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'contract_obligation': return <Scale aria-hidden="true" size={16} strokeWidth={1.5} />;
 case 'remediation_status': return <Wrench aria-hidden="true" size={16} strokeWidth={1.5} />;
 default: return <Clock aria-hidden="true" size={16} strokeWidth={1.5} />;
 }
}

function getSeverityDot(severity: ChangeSeverity) {
 switch (severity) {
 case 'critical': return 'bg-risk-critical';
 case 'high': return 'bg-risk-high';
 case 'moderate': return 'bg-risk-moderate';
 case 'low': return 'bg-status-info';
 case 'info': return 'bg-text-tertiary';
 }
}

const EVENT_DESTINATIONS: Record<string, 'risk-events' | 'evidence' | 'assessments' | 'monitoring' | 'fourth-parties' | 'vendors' | 'remediation'> = {
 risk_change: 'risk-events',
 evidence_change: 'evidence',
 certificate_expiry: 'evidence',
 assessment_change: 'assessments',
 monitoring_signal: 'monitoring',
 dependency_change: 'fourth-parties',
 contract_obligation: 'vendors',
 remediation_status: 'remediation',
};

export function MaterialChangeEvent({ event }: MaterialChangeEventProps) {
 const dotColorClass = getSeverityDot(event.severity);
 const handleCardClick = () => {
 const dest = EVENT_DESTINATIONS[event.eventType] || 'risk-events';
 navigateTo(dest, { vendorName: event.objectName });
 };

 return (
 <div className="flex items-start gap-3 border-b border-border-subtle py-3 last:border-b-0 group">
 <span className="relative shrink-0 mt-0.5 text-text-secondary" aria-hidden="true">
 {getEventIcon(event.eventType)}
 <span className={`absolute -top-0.5 -right-1 w-1.5 h-1.5 rounded-full ${dotColorClass}`} />
 </span>

 <button
 type="button"
 onClick={handleCardClick}
 className="flex-1 text-left hover:bg-surface-hover transition-colors focus:outline-none focus:ring-2 focus:ring-info cursor-pointer rounded-[14px] px-2 py-1 -my-1"
 aria-label={`${event.changeSummary} for ${event.objectName}. View details. Severity: ${event.severity}.`}
 >
 <div className="flex flex-wrap items-center justify-between gap-2 mb-1.5">
 <div className="flex items-center gap-2">
 <span className="text-xs font-medium text-text-primary">
 {event.objectName}
 </span>
 <span className="text-text-tertiary text-xs" aria-hidden="true">•</span>
 <span className="text-xs text-text-tertiary">
 {event.objectType}
 </span>
 </div>
 <span className="text-xs font-mono text-text-tertiary tabular-nums">
 {event.timestamp}
 </span>
 </div>

 <p className="text-sm font-semibold text-text-primary mb-2 leading-snug">
 {event.changeSummary}
 </p>

 <p className="text-xs text-text-secondary leading-relaxed mb-2">
 <strong className="text-text-primary font-semibold">Context: </strong>
 {event.contextReason}
 </p>

 {event.actionLabel && (
 <div className="flex items-center justify-end pt-2 border-t border-border-subtle">
 <span
 className="inline-flex items-center gap-1.5 text-xs font-medium text-accent"
 aria-hidden="true"
 >
 <span>{event.actionLabel}</span>
 <ArrowUpRight aria-hidden="true" size={16} strokeWidth={1.5} />
 </span>
 </div>
 )}
 </button>
 </div>
 );
}