// src/features/command-center/PortfolioRiskCard.tsx
import { ShieldQuestion, Info } from 'lucide-react';
import { MetricValue } from '../../shared/ui/core';
import { SectionHeading } from '../../shared/ui/ledger';
import { navigateTo } from '../../shared/navigation';
import { buildPortfolioMatrix, portfolioHeadline } from '../../data/vendors';
import type { PortfolioCell } from '../../data/vendors';

function RiskMatrixCell({ data }: { data: PortfolioCell }) {
 const bgColors: Record<string, string> = {
 Critical: 'bg-risk-critical/15 hover:bg-risk-critical/20 border-risk-critical/25 text-risk-critical',
 High: 'bg-risk-high/15 hover:bg-risk-high/20 border-risk-high/25 text-risk-high',
 Moderate: 'bg-status-warning/15 hover:bg-status-warning/20 border-status-warning/25 text-status-warning',
 Low: 'bg-black/[0.04] dark:bg-white/[0.05] hover:bg-black/[0.06] dark:hover:bg-white/[0.07] border-border-subtle text-text-primary'
 };

 const riskLabel = data.risk;

 return (
 <button 
 type="button"
 className={`relative group flex flex-col items-center justify-center p-3 border rounded-md transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-info w-full h-full min-h-[72px] ${bgColors[data.risk]}`}
 onClick={() => navigateTo('vendors', { riskLevels: data.risk, criticalities: data.tier })}
 aria-label={`${data.count} vendors in ${data.tier} with ${riskLabel} risk. ${data.unverified} unverified. View filtered.`}
 >
 <span className="text-xl font-semibold tabular-nums tracking-tight">{data.count}</span>
 
 <div className="flex gap-2 mt-1 opacity-90" aria-hidden="true">
 {data.unverified > 0 && (
 <div className="flex items-center gap-0.5 text-xs text-risk-high font-semibold">
 <ShieldQuestion aria-hidden="true" size={16} strokeWidth={1.5} />
 <span>{data.unverified}</span>
 </div>
 )}
 </div>

 <div className="absolute z-20 hidden group-hover:block bottom-full left-1/2 -translate-x-1/2 mb-2 w-52 bg-surface border border-border-strong rounded-md shadow-pop p-3 text-left cursor-default pointer-events-none">
 <p className="text-xs font-semibold text-text-primary mb-2 border-b border-border pb-1.5">{data.tier} / {riskLabel} Risk</p>
 <div className="text-xs text-text-secondary space-y-1.5">
 <div className="flex justify-between"><span>Total Vendors:</span> <span className="font-semibold text-text-primary tabular-nums">{data.count}</span></div>
 <div className="flex justify-between"><span>Unverified Evidence:</span> <span className="font-semibold text-risk-high tabular-nums">{data.unverified}</span></div>
 
 </div>
 </div>
 </button>
 );
}

export function PortfolioRiskCard() {
 const matrix = buildPortfolioMatrix();
 const headline = portfolioHeadline();
 const cell = (tier: string, risk: string) => matrix.find(c => c.tier === tier && c.risk === risk)!;
 const TIERS = ['Tier 1', 'Tier 2', 'Tier 3'] as const;
 return (
 <section>
 <SectionHeading title="Portfolio exposure & concentration" />
 <div className="border border-border bg-surface rounded-md p-4 flex flex-col space-y-4">
 <p className="text-xs text-text-secondary flex items-start gap-1.5 leading-relaxed m-0">
 <Info aria-hidden="true" size={16} strokeWidth={1.5} className="text-info shrink-0 mt-0.5" />
 <span>
 <strong className="text-text-primary font-semibold"><MetricValue value={headline.tier1HighCritical} /> Tier-1 vendors</strong> exhibit High or Critical security risk, and <strong className="text-text-primary font-semibold"><MetricValue value={headline.unverified} /></strong> lack verified evidence confidence.
 </span>
 </p>
 
 <table className="sr-only">
 <caption>Portfolio Risk Distribution by Business Impact and Security Risk</caption>
 <thead>
 <tr>
 <th scope="col">Business Impact</th>
 <th scope="col">Low Risk</th>
 <th scope="col">Moderate Risk</th>
 <th scope="col">High Risk</th>
 <th scope="col">Critical Risk</th>
 </tr>
 </thead>
 <tbody>
 {TIERS.map(tier => (
 <tr key={tier}>
 <td>{tier}</td>
 {(['Low', 'Moderate', 'High', 'Critical'] as const).map(risk => {
 const c = cell(tier, risk);
 return <td key={risk}>{c.count} vendors ({c.unverified} unverified)</td>;
 })}
 </tr>
 ))}
 </tbody>
 </table>

 <div className="grid grid-cols-[auto_1fr_1fr_1fr_1fr] gap-2.5 items-center" aria-hidden="true">
 <div></div>
 <div className="text-center text-xs font-medium text-text-tertiary pb-1">Low</div>
 <div className="text-center text-xs font-medium text-text-tertiary pb-1">Moderate</div>
 <div className="text-center text-xs font-medium text-text-tertiary pb-1">High</div>
 <div className="text-center text-xs font-medium text-risk-critical pb-1">Critical</div>
 
 <div className="text-right pr-3 text-xs font-semibold text-text-primary">Tier 1<span className="block text-xs font-normal text-text-tertiary mt-0.5">Critical</span></div>
 <RiskMatrixCell data={cell('Tier 1', 'Low')} />
 <RiskMatrixCell data={cell('Tier 1', 'Moderate')} />
 <RiskMatrixCell data={cell('Tier 1', 'High')} />
 <RiskMatrixCell data={cell('Tier 1', 'Critical')} />

 <div className="text-right pr-3 text-xs font-semibold text-text-primary">Tier 2<span className="block text-xs font-normal text-text-tertiary mt-0.5">Important</span></div>
 <RiskMatrixCell data={cell('Tier 2', 'Low')} />
 <RiskMatrixCell data={cell('Tier 2', 'Moderate')} />
 <RiskMatrixCell data={cell('Tier 2', 'High')} />
 <RiskMatrixCell data={cell('Tier 2', 'Critical')} />

 <div className="text-right pr-3 text-xs font-semibold text-text-primary">Tier 3<span className="block text-xs font-normal text-text-tertiary mt-0.5">Standard</span></div>
 <RiskMatrixCell data={cell('Tier 3', 'Low')} />
 <RiskMatrixCell data={cell('Tier 3', 'Moderate')} />
 <RiskMatrixCell data={cell('Tier 3', 'High')} />
 <RiskMatrixCell data={cell('Tier 3', 'Critical')} />
 </div>

 <div className="pt-3 border-t border-border flex flex-wrap items-center justify-between gap-4 text-xs text-text-tertiary">
 <div className="flex items-center gap-1.5">
 <ShieldQuestion aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-high" />
 <span>Unverified evidence (low confidence)</span>
 </div>
 </div>
 </div>
 </section>
 );
}