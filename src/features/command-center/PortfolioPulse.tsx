// src/features/command-center/PortfolioPulse.tsx
import { getVendors } from '../../data/vendors';
import { navigateTo } from '../../shared/navigation';
import { MetricStrip } from '../../shared/ui/ledger';

const RISK_PENALTY: Record<string, number> = { Critical: 12, High: 7, Moderate: 3, Low: 0 };
const TIER_WEIGHT: Record<string, number> = { 'Tier 1': 1.5, 'Tier 2': 1, 'Tier 3': 0.5 };

/**
 * Portfolio health: 100 minus per-vendor risk penalties (tier-weighted),
 * plus a kicker for missing evidence. Transparent and recomputed from the
 * shared vendor list — never hardcoded.
 */
export function portfolioHealthScore(): number {
  const penalty = getVendors().reduce((sum, v) => {
    const base = (RISK_PENALTY[v.riskLevel] ?? 0) * (TIER_WEIGHT[v.criticality] ?? 1);
    const evidenceKicker = v.evidenceStatus === 'Missing' ? 5 : 0;
    return sum + base + evidenceKicker;
  }, 0);
  return Math.max(0, Math.round(100 - penalty));
}

/** Vendors that need a human right now: high/critical risk or missing evidence. */
export function vendorsNeedingAttention(): number {
  return getVendors().filter(
    v => v.riskLevel === 'High' || v.riskLevel === 'Critical' || v.evidenceStatus === 'Missing'
  ).length;
}

function healthBand(score: number): { label: string; className: string } {
  if (score >= 80) return { label: 'Healthy', className: 'text-status-success' };
  if (score >= 50) return { label: 'Watch', className: 'text-status-warning' };
  return { label: 'At Risk', className: 'text-risk-critical' };
}

export function PortfolioPulse({ changed24h, breachedCount }: { changed24h: number; breachedCount: number }) {
  const score = portfolioHealthScore();
  const band = healthBand(score);
  const needsYou = vendorsNeedingAttention();

  const scrollToChanges = () => {
    document.getElementById('material-changes-feed')?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  return (
    <MetricStrip
      ariaLabel="Portfolio pulse summary"
      items={[
        {
          label: `${band.label} · Portfolio health`,
          value: <>{score}<span className="text-xs font-medium text-text-tertiary">/100</span></>,
          tone: score >= 80 ? 'success' : score >= 50 ? 'warning' : 'critical',
          onClick: () => navigateTo('vendors'),
          ariaLabel: `Portfolio health score ${score} out of 100, rated ${band.label}. View vendors.`,
        },
        {
          label: 'vendors need you now',
          detail: `of ${getVendors().length}`,
          value: needsYou,
          onClick: () => navigateTo('vendors', { needsAttention: 'true', from: 'Command Center' }),
          ariaLabel: `${needsYou} of ${getVendors().length} vendors need your attention. View vendors that need attention.`,
        },
        {
          label: 'material changes in 24h',
          value: changed24h,
          onClick: scrollToChanges,
          ariaLabel: `${changed24h} material changes in the last 24 hours. Scroll to feed.`,
        },
        {
          label: 'SLA breached',
          value: breachedCount,
          tone: breachedCount > 0 ? 'critical' : 'default',
          onClick: () => navigateTo('remediation'),
          ariaLabel: `${breachedCount} SLA-breached remediations. View remediation.`,
        },
      ]}
    />
  );
}
