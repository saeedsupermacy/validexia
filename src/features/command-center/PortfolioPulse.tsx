// src/features/command-center/PortfolioPulse.tsx
import { useEffect, useState } from 'react';
import { ArrowRight } from 'lucide-react';
import { getVendors } from '../../data/vendors';
import { navigateTo } from '../../shared/navigation';
import { Tilt, Magnetic } from '../../shared/ui/motion';

/** Vendors that need a human right now: high/critical risk or missing evidence. */
export function vendorsNeedingAttention(): number {
  return getVendors().filter(
    v => v.riskLevel === 'High' || v.riskLevel === 'Critical' || v.evidenceStatus === 'Missing'
  ).length;
}

/**
 * Verdict hero (UI Phase 1 reference mix): dark ink tilt card, animated
 * coverage donut from real demo counts, honest denominators. No invented
 * portfolio score — coverage is shown, never a fabricated health number.
 */
export function PortfolioPulse({ changed24h, breachedCount }: { changed24h: number; breachedCount: number }) {
  const vendors = getVendors();
  const total = vendors.length;
  const assessed = vendors.filter(v => v.assessmentStatus === 'Completed').length;
  const monitored = vendors.filter(v => v.monitoringStatus === 'Active').length;
  const needsYou = vendorsNeedingAttention();
  const pct = total ? Math.round((assessed / total) * 100) : 0;
  const [shown, setShown] = useState(0);
  useEffect(() => {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) { setShown(pct); return; }
    const t = setTimeout(() => setShown(pct), 120);
    return () => clearTimeout(t);
  }, [pct]);
  const scrollToChanges = () =>
    document.getElementById('material-changes-feed')?.scrollIntoView({ behavior: 'smooth', block: 'start' });

  return (
    <div className="grid grid-cols-1 xl:grid-cols-[1.5fr_1fr] gap-5 items-stretch">
      <Tilt max={3} className="rounded-3xl">
        <section aria-label="Portfolio verdict" className="relative overflow-hidden rounded-3xl bg-[#10131f] text-[#fbfaf6] px-6 py-6 md:px-8 md:py-7 h-full shadow-pop">
          <div aria-hidden="true" className="absolute inset-0 pointer-events-none"
            style={{ background: 'radial-gradient(420px circle at var(--glare-x,80%) var(--glare-y,10%), rgba(198,242,78,.16), transparent 65%)' }} />
          <div className="relative flex flex-wrap items-center gap-6" style={{ transform: 'translateZ(26px)' }}>
            <div className="relative shrink-0" role="img" aria-label={`Assessment coverage ${assessed} of ${total} vendors, ${pct} percent`}>
              <div aria-hidden="true" className="vx-donut w-[132px] h-[132px] rounded-full"
                style={{ ['--vx-p' as string]: `${shown}%`, background: 'conic-gradient(#c6f24e var(--vx-p), rgba(255,255,255,.14) 0)' }} />
              <div aria-hidden="true" className="absolute inset-[14px] rounded-full bg-[#10131f] grid place-items-center text-center">
                <span><span className="block font-display text-[30px] font-extrabold tracking-tight tabular-nums leading-none">{pct}%</span>
                <span className="block text-[11px] text-[#aab2c9] mt-1">assessed</span></span>
              </div>
            </div>
            <div className="min-w-[240px] flex-1">
              <p className="m-0 text-[11px] font-semibold uppercase tracking-[0.16em] text-[#c6f24e]">Portfolio verdict · demo data</p>
              <h2 className="font-display text-[30px] leading-[1.08] font-bold tracking-[-0.02em] m-0 mt-2">
                {needsYou} vendors need you now. <span className="text-[#aab2c9]">No score until the inputs earn it.</span>
              </h2>
              <p className="text-sm text-[#aab2c9] mt-2 mb-0">{assessed} of {total} assessed · {monitored} of {total} monitored · coverage shown, never defaulted.</p>
              <div className="mt-5 flex flex-wrap gap-2.5">
                <Magnetic>
                  <button type="button" onClick={() => navigateTo('vendors', { needsAttention: 'true', from: 'Command Center' })}
                    className="inline-flex items-center gap-2 h-11 px-5 rounded-full bg-[#c6f24e] text-[#141824] text-sm font-semibold hover:opacity-90">
                    Review vendors <ArrowRight aria-hidden="true" size={16} strokeWidth={2} />
                  </button>
                </Magnetic>
                <button type="button" onClick={scrollToChanges}
                  className="inline-flex items-center h-11 px-5 rounded-full border border-white/25 text-sm font-semibold hover:bg-white/10">
                  {changed24h} changes in 24h
                </button>
              </div>
            </div>
          </div>
        </section>
      </Tilt>
      <div className="grid grid-cols-2 gap-5">
        {[
          { label: 'vendors need you', detail: `of ${total}`, value: needsYou, go: () => navigateTo('vendors', { needsAttention: 'true', from: 'Command Center' }) },
          { label: 'material changes · 24h', detail: 'live feed below', value: changed24h, go: scrollToChanges },
          { label: 'SLA breached', detail: 'remediation', value: breachedCount, go: () => navigateTo('remediation') },
          { label: 'monitored', detail: `of ${total}`, value: monitored, go: () => navigateTo('monitoring') },
        ].map(m => (
          <button key={m.label} type="button" onClick={m.go}
            className="vx-lift text-left bg-surface border border-border-subtle rounded-2xl shadow-sm px-5 py-4">
            <span className={`block font-display text-[34px] font-extrabold tracking-tight tabular-nums leading-none ${m.label === 'SLA breached' && breachedCount > 0 ? 'text-risk-critical' : 'text-text-primary'}`}>{m.value}</span>
            <span className="block text-sm font-medium text-text-secondary mt-2">{m.label}</span>
            <span className="block text-xs text-text-tertiary">{m.detail}</span>
          </button>
        ))}
      </div>
    </div>
  );
}
