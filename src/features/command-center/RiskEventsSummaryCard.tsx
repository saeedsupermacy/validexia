// src/features/command-center/RiskEventsSummaryCard.tsx
import { AlertTriangle, ArrowUpRight, ShieldAlert } from 'lucide-react';
import { SectionHeading, StatusChip, DataTable } from '../../shared/ui/ledger';
import { navigateTo } from '../../shared/navigation';

export interface RiskEventSummary {
  id: string;
  title: string;
  vendorName: string;
  severity: 'Critical' | 'High' | 'Medium' | 'Low';
  detectedDate: string;
  context: string;
}

export const OPEN_EVENTS: RiskEventSummary[] = [
  { id: 'RE-2026-204', title: 'SMS Carrier Gateway Outage — MFA Bypass Risk', vendorName: 'Twilio Verify', severity: 'Critical', detectedDate: 'Oct 06, 2026', context: 'SMS delivery failing in the EU region — fall back to authenticator apps until the carrier recovers.' },
  { id: 'RE-2026-302', title: 'DPA Region Flag — Unauthorized EU Data Transfer', vendorName: 'Snowflake Data Cloud', severity: 'High', detectedDate: 'Oct 03, 2026', context: 'EU data observed replicating to a US-region bucket against the residency policy.' },
  { id: 'RE-2026-118', title: 'Edge Cipher Deprecation Warning (TLS 1.1)', vendorName: 'Fastly Global CDN', severity: 'Medium', detectedDate: 'Oct 05, 2026', context: 'Legacy endpoints still negotiate TLS 1.1 — upgrade to TLS 1.2+ before the deprecation deadline.' },
  { id: 'RE-2026-310', title: 'Dark Web Credential Exposure - Institutional Service Accounts', vendorName: 'Apex Gateway', severity: 'High', detectedDate: 'Oct 09, 2026', context: '3 institutional service accounts matching the vendor domain found in a credential dump.' },
];

const severityTone: Record<string, 'critical' | 'high' | 'moderate' | 'low'> = {
  Critical: 'critical',
  High: 'high',
  Medium: 'moderate',
  Low: 'low',
};

const severityIcon: Record<string, React.ReactNode> = {
  Critical: <ShieldAlert aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-critical" />,
  High: <AlertTriangle aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-high" />,
  Medium: <AlertTriangle aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-warning" />,
  Low: <AlertTriangle aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-info" />,
};

export function RiskEventsSummaryCard() {
  return (
    <section>
      <SectionHeading
        title="Active risk events"
        description="Live threat signals requiring assessment."
        actions={(
          <span className="text-xs font-mono">
            <span className="text-risk-critical font-semibold">{OPEN_EVENTS.filter(e => e.severity === 'Critical').length} Critical</span>
            <span className="text-text-tertiary"> / {OPEN_EVENTS.length} Open</span>
          </span>
        )}
      />
      <DataTable
        caption="Active risk events"
        rows={OPEN_EVENTS}
        rowKey={(ev) => ev.id}
        onRowClick={(ev) => navigateTo('risk-events', { search: ev.vendorName, from: 'Command Center' })}
        rowLabel={(ev) => `${ev.title}, ${ev.severity} severity. View this risk event.`}
        columns={[
          {
            key: 'vendor',
            header: 'Vendor',
            render: (ev) => (
              <span className="inline-flex items-center gap-2">
                <span aria-hidden="true" className="shrink-0">{severityIcon[ev.severity]}</span>
                <span>
                  <span className="block text-sm font-medium text-text-primary">{ev.vendorName}</span>
                  <span className="block text-xs text-text-tertiary">Risk event</span>
                </span>
              </span>
            ),
          },
          {
            key: 'event',
            header: 'Event',
            render: (ev) => (
              <span>
                <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('risk-events', { search: ev.vendorName, from: 'Command Center' }); }} className="text-sm font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded text-left">
                  {ev.title}
                </button>
                <span className="block text-xs text-text-secondary mt-0.5"><strong className="text-text-primary font-medium">Context: </strong>{ev.context}</span>
              </span>
            ),
          },
          {
            key: 'severity',
            header: 'Severity',
            render: (ev) => <StatusChip label={ev.severity} tone={severityTone[ev.severity]} />,
          },
          {
            key: 'detected',
            header: 'Detected',
            render: (ev) => <span className="text-xs font-mono text-text-tertiary tabular-nums">{ev.detectedDate}</span>,
          },
          {
            key: 'action',
            header: '',
            render: (ev) => (
              <button type="button" onClick={(e) => { e.stopPropagation(); navigateTo('risk-events', { search: ev.vendorName, from: 'Command Center' }); }} className="inline-flex items-center gap-1 text-xs font-medium text-accent hover:underline focus:outline-none focus:ring-2 focus:ring-info rounded whitespace-nowrap">
                Inspect Event
                <ArrowUpRight aria-hidden="true" size={16} strokeWidth={1.5} />
              </button>
            ),
          },
        ]}
      />
      <div className="pt-3 flex justify-end">
        <button
          type="button"
          onClick={() => navigateTo('risk-events')}
          className="font-medium text-accent hover:underline inline-flex items-center gap-1 text-xs focus:outline-none focus:ring-2 focus:ring-info rounded px-1"
        >
          <span>View all events</span>
          <ArrowUpRight aria-hidden="true" size={16} strokeWidth={1.5} />
        </button>
      </div>
    </section>
  );
}
