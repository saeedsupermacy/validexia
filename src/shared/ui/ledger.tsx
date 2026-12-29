// src/shared/ui/ledger.tsx
// M3.22 Ledger primitives: register-first building blocks shared by workspaces.
// See docs/ui-ledger.md. Presentational only — data, permissions and actions
// stay with the owning workspace.
import React, { useEffect, useRef } from 'react';
import { X } from 'lucide-react';

/** Page title block: mono reference line, title, 2px ink ledger rule, actions. */
export function PageHeader({ reference, title, description, actions }: {
 reference?: string;
 title: string;
 description?: string;
 actions?: React.ReactNode;
}) {
 return (
 <div className="relative pb-2 mb-6"><div aria-hidden="true" className="vx-halftone absolute -top-6 right-0 w-72 h-28 pointer-events-none" />
 <div className="flex flex-wrap items-end justify-between gap-3">
 <div className="min-w-0">
 {reference && <p className="inline-flex items-center gap-2 rounded-full border border-border bg-surface px-3 py-1 font-mono text-xs text-text-secondary m-0 mb-3 shadow-sm"><span aria-hidden="true" className="w-1.5 h-1.5 rounded-full bg-[#9bd84e]" />{reference}</p>}
 <h1 className="text-page-title m-0">{title}</h1>
 <div aria-hidden="true" className="mt-3 h-[5px] w-16 rounded-full bg-[#c6f24e]" />
 {description && <p className="text-base text-text-secondary mt-2 m-0 max-w-3xl">{description}</p>}
 </div>
 {actions && <div className="flex items-center gap-2 shrink-0">{actions}</div>}
 </div>
 </div>
 );
}

export function SectionHeading({ title, description, actions, count }: {
 title: string;
 description?: string;
 actions?: React.ReactNode;
 count?: number;
}) {
 return (
 <div className="flex flex-wrap items-end justify-between gap-2 mb-3 mt-2">
 <div>
 <div aria-hidden="true" className="mb-2 h-[4px] w-10 rounded-full bg-[#c6f24e]" />
 <h2 className="font-display text-xl font-bold tracking-tight text-text-primary m-0 flex items-center gap-2.5">{title}{count !== undefined && <span className="rounded-full bg-interactive border border-border-subtle px-2 py-0.5 font-mono text-xs font-semibold text-text-secondary">{count}</span>}</h2>
 {description && <p className="text-sm text-text-secondary mt-0.5 m-0">{description}</p>}
 </div>
 {actions}
 </div>
 );
}

export interface MetricStripItem {
 label: string;
 value: React.ReactNode;
 detail?: string;
 tone?: 'default' | 'critical' | 'warning' | 'success';
 onClick?: () => void;
 ariaLabel?: string;
}

/** One ruled row of plain figures with denominators — replaces KPI card grids. */
export function MetricStrip({ items, ariaLabel }: { items: MetricStripItem[]; ariaLabel: string }) {
 const tones = {
 default: 'text-text-primary',
 critical: 'text-risk-critical',
 warning: 'text-status-warning',
 success: 'text-status-success',
 };
 return (
 <div role="region" aria-label={ariaLabel} className="flex flex-wrap border border-border-subtle bg-surface rounded-[22px] shadow-sm divide-x divide-border-subtle overflow-hidden">
 {items.map((item, i) => {
 const ticks = { default: 'bg-border-strong', critical: 'bg-risk-critical', warning: 'bg-status-warning', success: 'bg-status-success' };
 const inner = (
 <>
 <span aria-hidden="true" className={`absolute left-5 top-0 h-[4px] w-8 rounded-b-full ${ticks[item.tone ?? 'default']}`} />
 <span className={`block font-display text-[28px] font-bold tabular-nums tracking-tight leading-tight ${tones[item.tone ?? 'default']}`}>{item.value}</span>
 <span className="block text-xs text-text-secondary mt-0.5">{item.label}{item.detail ? <span className="text-text-tertiary"> · {item.detail}</span> : null}</span>
 </>
 );
 const cls = 'relative flex-1 min-w-[140px] px-5 py-4 text-left transition-colors duration-200';
 return item.onClick ? (
 <button key={i} type="button" onClick={item.onClick} aria-label={item.ariaLabel} className={`${cls} hover:bg-surface-hover`}>
 {inner}
 </button>
 ) : (
 <div key={i} className={cls}>{inner}</div>
 );
 })}
 </div>
 );
}

/**
 * Decision stamp: mono bordered uppercase state. Brass is reserved for
 * approved/accepted decisions; other states use semantic or neutral ink.
 */
export function DecisionStamp({ label, tone = 'neutral' }: {
 label: string;
 tone?: 'approved' | 'rejected' | 'pending' | 'neutral';
}) {
 const tones = {
 approved: 'text-brass border-brass',
 rejected: 'text-risk-critical border-risk-critical',
 pending: 'text-status-warning border-status-warning',
 neutral: 'text-text-secondary border-border-strong',
 };
 return (
 <span className={`inline-flex items-center rounded-full border px-2.5 py-1 font-mono text-xs font-medium uppercase tracking-[0.05em] ${tones[tone]}`}>
 {label}
 </span>
 );
}

/** Status text with a non-color cue: dot plus words, never color alone. */
export function StatusChip({ label, tone = 'neutral' }: {
 label: string;
 tone?: 'critical' | 'high' | 'moderate' | 'low' | 'info' | 'neutral';
}) {
 const dots = {
 critical: 'bg-risk-critical',
 high: 'bg-risk-high',
 moderate: 'bg-risk-moderate',
 low: 'bg-risk-low',
 info: 'bg-status-info',
 neutral: 'bg-text-tertiary',
 };
 return (
 <span className="inline-flex items-center gap-1.5 rounded-full border border-border-subtle bg-interactive px-2.5 py-1 text-xs font-semibold text-text-primary">
 <span aria-hidden="true" className={`w-1.5 h-1.5 rounded-full ${dots[tone]}`} />
 {label}
 </span>
 );
}

/** Mono reference identifier with copy affordance (provenance as identity). */
export function ReferenceId({ value, label }: { value: string; label?: string }) {
 const [copied, setCopied] = React.useState(false);
 return (
 <button
 type="button"
 title={`Copy ${label ?? value}`}
 aria-label={`Copy reference ${value}`}
 onClick={(e) => {
 e.stopPropagation();
 navigator.clipboard?.writeText(value).catch(() => undefined);
 setCopied(true);
 setTimeout(() => setCopied(false), 1600);
 }}
 className="font-mono text-xs text-text-tertiary hover:text-text-primary underline decoration-dotted underline-offset-2"
 >
 {copied ? 'copied' : (label ?? value)}
 </button>
 );
}

export interface DataTableColumn<Row> {
 key: string;
 header: string;
 numeric?: boolean;
 sortDirection?: 'ascending' | 'descending' | 'none';
 onSort?: () => void;
 render: (row: Row) => React.ReactNode;
}

/**
 * Register table standard: sticky ruled header, 36px rows, numeric alignment,
 * in-table loading/empty/error states, horizontal scroll on narrow screens.
 * Sorting/pagination state stays with the workspace; this renders faithfully.
 */
export function DataTable<Row>({ caption, columns, rows, rowKey, state = 'ready', emptyMessage, errorMessage, onRowClick, rowLabel }: {
 caption: string;
 columns: DataTableColumn<Row>[];
 rows: Row[];
 rowKey: (row: Row) => string;
 state?: 'ready' | 'loading' | 'error';
 emptyMessage?: string;
 errorMessage?: string;
 onRowClick?: (row: Row) => void;
 rowLabel?: (row: Row) => string;
}) {
 return (
 <div className="border border-border-subtle bg-surface rounded-[22px] shadow-sm overflow-x-auto">
 <table className="vx-table">
 <caption className="sr-only">{caption}</caption>
 <thead>
 <tr>
 {columns.map(col => (
 <th key={col.key} scope="col" aria-sort={col.sortDirection} className={col.numeric ? 'num' : undefined}>
 {col.onSort ? (
 <button type="button" onClick={col.onSort} className="uppercase tracking-[0.05em] hover:text-text-primary">
 {col.header}{col.sortDirection === 'ascending' ? ' ↑' : col.sortDirection === 'descending' ? ' ↓' : ''}
 </button>
 ) : col.header}
 </th>
 ))}
 </tr>
 </thead>
 <tbody>
 {state === 'loading' && (
 <tr><td colSpan={columns.length} className="text-text-secondary" role="status">Loading…</td></tr>
 )}
 {state === 'error' && (
 <tr><td colSpan={columns.length} className="text-risk-critical" role="alert">{errorMessage ?? 'Records could not be loaded.'}</td></tr>
 )}
 {state === 'ready' && rows.length === 0 && (
 <tr><td colSpan={columns.length}><div className="relative px-2 py-8 text-center"><div aria-hidden="true" className="vx-halftone absolute inset-0 pointer-events-none opacity-60" /><p className="relative text-sm font-medium text-text-secondary m-0">{emptyMessage ?? 'No records match the current filters.'}</p></div></td></tr>
 )}
 {state === 'ready' && rows.map(row => (
 <tr
 key={rowKey(row)}
 onClick={onRowClick ? () => onRowClick(row) : undefined}
 className={onRowClick ? 'cursor-pointer' : undefined}
 aria-label={rowLabel ? rowLabel(row) : undefined}
 >
 {columns.map(col => (
 <td key={col.key} className={col.numeric ? 'num' : undefined}>{col.render(row)}</td>
 ))}
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 );
}

/** Filter toolbar: controls left, applied-filter chips + clear right. */
export function FilterBar({ children, chips, onClearAll }: {
 children: React.ReactNode;
 chips?: { label: string; onRemove: () => void }[];
 onClearAll?: () => void;
}) {
 return (
 <div className="flex flex-wrap items-center gap-2 mb-3">
 {children}
 {chips && chips.length > 0 && (
 <span className="flex flex-wrap items-center gap-1.5 ml-1">
 {chips.map(chip => (
 <button
 key={chip.label}
 type="button"
 onClick={chip.onRemove}
 aria-label={`Remove filter ${chip.label}`}
 className="inline-flex items-center gap-1 rounded-full border border-border bg-interactive px-2.5 py-1 text-xs text-text-primary hover:bg-selected"
 >
 {chip.label} <X aria-hidden="true" size={12} strokeWidth={1.5} />
 </button>
 ))}
 {onClearAll && (
 <button type="button" onClick={onClearAll} className="text-xs text-accent hover:underline px-1">
 Clear all
 </button>
 )}
 </span>
 )}
 </div>
 );
}

/**
 * Right detail drawer: record state without losing list context.
 * Esc closes, focus lands on the close control, overlay click closes.
 */
export function DetailDrawer({ open, title, reference, onClose, children }: {
 open: boolean;
 title: string;
 reference?: string;
 onClose: () => void;
 children: React.ReactNode;
}) {
 const closeRef = useRef<HTMLButtonElement>(null);
 useEffect(() => {
 if (!open) return;
 closeRef.current?.focus();
 const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose(); };
 document.addEventListener('keydown', onKey);
 return () => document.removeEventListener('keydown', onKey);
 }, [open, onClose]);
 if (!open) return null;
 return (
 <div className="fixed inset-0 z-50 flex justify-end" role="dialog" aria-modal="true" aria-label={title}>
 <button type="button" aria-label="Close detail panel" onClick={onClose} className="absolute inset-0 bg-overlay cursor-default" />
 <aside className="relative w-full max-w-[520px] h-full bg-surface border-l border-border shadow-pop overflow-y-auto rounded-l-3xl">
 <div className="sticky top-0 bg-surface border-b border-border px-5 py-4 flex items-start justify-between gap-3 overflow-hidden"><div aria-hidden="true" className="vx-halftone absolute -top-4 right-10 w-44 h-20 pointer-events-none" />
 <div className="min-w-0">
 {reference && <p className="font-mono text-xs text-text-tertiary m-0">{reference}</p>}
 <h2 className="text-base font-semibold text-text-primary m-0 truncate">{title}</h2>
 </div>
 <button
 ref={closeRef}
 type="button"
 onClick={onClose}
 aria-label="Close detail panel"
 className="relative p-1.5 rounded-full hover:bg-surface-hover text-text-secondary hover:text-text-primary shrink-0"
 >
 <X aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 </div>
 <div className="px-5 py-5">{children}</div>
 </aside>
 </div>
 );
}

/** Grouped metadata definition list for detail panels. */
export function MetadataList({ items }: { items: { term: string; value: React.ReactNode }[] }) {
 return (
 <dl className="divide-y divide-border-subtle border-y border-border-subtle">
 {items.map(item => (
 <div key={item.term} className="flex items-baseline justify-between gap-4 py-2">
 <dt className="text-xs text-text-tertiary shrink-0">{item.term}</dt>
 <dd className="text-sm text-text-primary text-right m-0 min-w-0">{item.value}</dd>
 </div>
 ))}
 </dl>
 );
}
