// src/shared/ui/interiors.tsx
// Phase 2 deep-interior primitives: paper panels, ink console panels,
// heatstrips, lineage rails, compare columns and queue rows shared by the
// remaining workspaces. Presentational only — data, permissions and actions
// stay with the owning workspace. Honest states only: tones map to recorded
// state, never to invented scores.
import React from 'react';

export type InteriorTone = 'ok' | 'warn' | 'bad' | 'info' | 'none' | 'lime';

/** Paper panel with optional kicker/title/description/actions header. */
export function Panel({ kicker, title, description, actions, ink = false, className = '', children }: {
 kicker?: string;
 title?: string;
 description?: string;
 actions?: React.ReactNode;
 ink?: boolean;
 className?: string;
 children: React.ReactNode;
}) {
 return (
 <section className={`${ink ? 'vx-ink' : 'vx-panel'} p-5 ${className}`}>
 {ink && <div aria-hidden="true" className="vx-ink-glow" />}
 {(kicker || title || actions) && (
 <div className="relative flex flex-wrap items-start justify-between gap-3 mb-4">
 <div className="min-w-0">
 {kicker && <p className={`vx-kicker ${ink ? 'vx-kicker-lime' : ''} m-0 mb-1.5`}>{kicker}</p>}
 {title && <h2 className="font-display text-xl font-bold tracking-tight text-text-primary m-0">{title}</h2>}
 {description && <p className="text-sm text-text-secondary mt-1 m-0 max-w-2xl">{description}</p>}
 </div>
 {actions && <div className="flex items-center gap-2 shrink-0">{actions}</div>}
 </div>
 )}
 <div className="relative">{children}</div>
 </section>
 );
}

export interface HeatCell {
 label: string;
 tone: InteriorTone;
 title?: string;
}

/**
 * One cell per domain/record. The label is always rendered as text (never
 * colour alone); cells pop in staggered, transform/opacity only.
 */
export function HeatStrip({ cells, ariaLabel }: { cells: HeatCell[]; ariaLabel: string }) {
 return (
 <div role="img" aria-label={ariaLabel} className="vx-heat">
 {cells.map((cell, i) => (
 <span
 key={`${cell.label}-${i}`}
 title={cell.title ?? cell.label}
 className={`vx-heat-cell vx-heat-${cell.tone}`}
 style={{ animationDelay: `${i * 45}ms` }}
 >
 <span className="truncate px-1">{cell.label}</span>
 </span>
 ))}
 </div>
 );
}

export interface RailNode {
 title: React.ReactNode;
 detail?: React.ReactNode;
 meta?: string;
 tone?: 'lime' | 'bad' | 'warn' | 'plain';
}

/** Provenance / lineage rail: ruled spine, node per recorded step. */
export function LineageRail({ nodes, ariaLabel }: { nodes: RailNode[]; ariaLabel: string }) {
 return (
 <ol aria-label={ariaLabel} className="vx-rail list-none m-0 p-0 space-y-4">
 {nodes.map((node, i) => (
 <li key={i} className={`vx-rail-node ${node.tone && node.tone !== 'plain' ? `vx-rail-node-${node.tone}` : ''}`}>
 <div className="flex flex-wrap items-baseline justify-between gap-x-3">
 <span className="text-sm font-semibold text-text-primary">{node.title}</span>
 {node.meta && <span className="font-mono text-xs text-text-tertiary">{node.meta}</span>}
 </div>
 {node.detail && <div className="text-sm text-text-secondary mt-0.5">{node.detail}</div>}
 </li>
 ))}
 </ol>
 );
}

/** Side-by-side compare columns (scenario A/B, before/after). */
export function CompareColumns({ left, right }: {
 left: { kicker: string; title: string; children: React.ReactNode };
 right: { kicker: string; title: string; children: React.ReactNode };
}) {
 const col = (c: { kicker: string; title: string; children: React.ReactNode }, ink: boolean) => (
 <div className={`${ink ? 'vx-ink' : 'vx-inset'} p-5 min-w-0`}>
 {ink && <div aria-hidden="true" className="vx-ink-glow" />}
 <p className={`vx-kicker ${ink ? 'vx-kicker-lime' : ''} m-0 mb-1.5 relative`}>{c.kicker}</p>
 <h3 className="font-display text-lg font-bold tracking-tight text-text-primary m-0 mb-3 relative">{c.title}</h3>
 <div className="relative">{c.children}</div>
 </div>
 );
 return (
 <div className="grid gap-4 md:grid-cols-2">
 {col(left, false)}
 {col(right, true)}
 </div>
 );
}

/** Approval / work queue row: medallion, title+detail, trailing actions. */
export function QueueRow({ icon, title, detail, meta, actions, active = false }: {
 icon?: React.ReactNode;
 title: React.ReactNode;
 detail?: React.ReactNode;
 meta?: React.ReactNode;
 actions?: React.ReactNode;
 active?: boolean;
}) {
 return (
 <div className={`vx-queue-row flex items-center gap-3.5 rounded-[18px] border border-border-subtle bg-surface px-4 py-3.5 shadow-sm ${active ? 'vx-row-active' : ''}`}>
 {icon && <span className="vx-medallion vx-medallion-soft">{icon}</span>}
 <div className="min-w-0 flex-1">
 <div className="text-sm font-semibold text-text-primary truncate">{title}</div>
 {detail && <div className="text-sm text-text-secondary truncate">{detail}</div>}
 </div>
 {meta && <div className="shrink-0 text-right">{meta}</div>}
 {actions && <div className="flex items-center gap-2 shrink-0">{actions}</div>}
 </div>
 );
}

/** Due/cadence meter with honest label (elapsed share of the recorded window). */
export function CadenceMeter({ fraction, tone, label }: {
 fraction: number;
 tone: 'ok' | 'warn' | 'bad';
 label: string;
}) {
 const clamped = Math.max(0, Math.min(1, fraction));
 const colors = { ok: '#027a48', warn: '#b54708', bad: '#c81e12' };
 return (
 <div>
 <div className="vx-meter" role="img" aria-label={label}>
 <span style={{ width: `${Math.round(clamped * 100)}%`, background: colors[tone] }} />
 </div>
 <p className="text-xs text-text-tertiary mt-1.5 m-0">{label}</p>
 </div>
 );
}
