// src/shared/ui/core.tsx
import React, { useState } from 'react';
import { Loader2, Check, Copy, LucideIcon } from 'lucide-react';

interface ButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
 variant?: 'primary' | 'secondary' | 'outline' | 'ghost' | 'danger' | 'inverted';
 size?: 'sm' | 'md' | 'lg';
 isLoading?: boolean;
}

export const Button = React.forwardRef<HTMLButtonElement, ButtonProps>(
 ({ className = '', variant = 'primary', size = 'md', isLoading, children, disabled, type = 'button', ...props }, ref) => {
 const baseStyles = 'inline-flex items-center justify-center font-medium tracking-tight transition-all duration-150 disabled:opacity-50 disabled:pointer-events-none motion-interactive cursor-pointer';
 
 const variants = {
 primary: 'rounded-full bg-accent-solid text-[#fbfaf6] dark:text-[#141824] hover:opacity-90 border border-transparent shadow-sm',
 secondary: 'rounded-full bg-surface text-text-primary hover:bg-selected border border-border',
 outline: 'rounded-full border border-border bg-transparent text-text-primary hover:bg-surface-hover/50',
 ghost: 'rounded-full bg-transparent text-text-secondary hover:text-text-primary hover:bg-surface-hover',
 danger: 'rounded-full bg-risk-critical text-white hover:opacity-90',
 inverted: 'rounded-full bg-inverse text-text-inverse hover:opacity-90 border border-transparent',
 };

 const sizes = {
 sm: 'h-8 px-3.5 text-xs font-semibold',
 md: 'h-9 px-4 text-sm font-semibold',
 lg: 'h-11 px-5 text-sm font-semibold',
 };

 return (
 <button ref={ref} type={type} disabled={disabled || isLoading} className={`${baseStyles} ${variants[variant]} ${sizes[size]} ${className}`} {...props}>
 {isLoading && <Loader2 aria-hidden="true" size={14} strokeWidth={1.5} className="mr-2 animate-spin motion-reduce:animate-none" />}
 {children}
 </button>
 );
 }
);
Button.displayName = 'Button';

export function CopyButton({ textToCopy, label }: { textToCopy: string; label?: string }) {
 const [copied, setCopied] = useState(false);

 const handleCopy = (e: React.MouseEvent) => {
 e.stopPropagation();
 navigator.clipboard.writeText(textToCopy);
 setCopied(true);
 setTimeout(() => setCopied(false), 2000);
 };

 return (
 <button type="button" onClick={handleCopy} className="inline-flex items-center gap-1.5 px-2 py-1 rounded-md bg-surface border border-border hover:bg-surface-hover text-xs font-mono text-text-secondary hover:text-text-primary transition-all duration-150 active:scale-95" title="Copy to clipboard">
 {copied ? (
 <>
 <Check aria-hidden="true" size={12} strokeWidth={1.5} className="text-status-success animate-in fade-in duration-150" />
 <span className="text-status-success font-medium">Copied</span>
 </>
 ) : (
 <>
 <Copy aria-hidden="true" size={12} strokeWidth={1.5} className="text-text-tertiary" />
 <span>{label || textToCopy}</span>
 </>
 )}
 </button>
 );
}

export function Card({ className = '', ...props }: React.HTMLAttributes<HTMLDivElement>) {
 return <div className={`vx-panel overflow-hidden vx-lift ${className}`} {...props} />;
}

export function CardHeader({ className = '', ...props }: React.HTMLAttributes<HTMLDivElement>) {
 return <div className={`flex flex-col space-y-1 px-5 pt-5 pb-3 ${className}`} {...props} />;
}

export function CardTitle({ className = '', ...props }: React.HTMLAttributes<HTMLHeadingElement>) {
 return <h3 className={`text-sm font-semibold text-text-primary tracking-tight m-0 ${className}`} {...props} />;
}

export function CardContent({ className = '', ...props }: React.HTMLAttributes<HTMLDivElement>) {
 return <div className={`px-5 pb-5 pt-0 ${className}`} {...props} />;
}

export function Badge({ className = '', children, ...props }: React.HTMLAttributes<HTMLSpanElement>) {
 return (
 <span className={`inline-flex items-center rounded-full px-2.5 py-1 text-xs font-semibold text-text-secondary bg-interactive border border-border-subtle transition-colors duration-150 ${className}`} {...props}>
 {children}
 </span>
 );
}

export function StatusBadge({ status, label }: { status: 'critical' | 'high' | 'moderate' | 'low' | 'info' | 'success' | 'warning', label: string }) {
 const dotColors = {
 critical: 'bg-risk-critical',
 high: 'bg-risk-high',
 moderate: 'bg-risk-moderate',
 low: 'bg-risk-low',
 info: 'bg-status-info',
 success: 'bg-status-success',
 warning: 'bg-status-warning',
 };

 return (
 <div className="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 bg-interactive border border-border-subtle transition-colors duration-150">
 <div aria-hidden="true" className={`w-1.5 h-1.5 rounded-full ${dotColors[status]}`} />
 <span className="text-xs font-medium text-text-primary tracking-tight">{label}</span>
 </div>
 );
}

export function Divider({ className = '' }: { className?: string }) {
 return <hr className={`border-t border-border-subtle w-full my-4 ${className}`} />;
}

export function Skeleton({ className = '', ...props }: React.HTMLAttributes<HTMLDivElement>) {
 return <div className={`animate-pulse rounded-[14px] bg-interactive ${className}`} {...props} />;
}

interface EmptyStateProps {
 icon: LucideIcon;
 title: string;
 description: string;
 whatItIs: string;
 whyItsEmpty: string;
 actionLabel?: string;
 onAction?: () => void;
}

/* Ledger empty state: left-aligned, in place, one explanation + one action. */
export function EmptyState({ icon: Icon, title, description, whatItIs, whyItsEmpty, actionLabel, onAction }: EmptyStateProps) {
 return (
 <div className="vx-panel relative overflow-hidden px-6 py-7 my-4">
 <div aria-hidden="true" className="vx-halftone absolute -top-4 right-0 w-56 h-24 pointer-events-none" />
 <div className="relative flex items-start gap-4">
 <span className="vx-medallion" aria-hidden="true"><Icon size={18} strokeWidth={1.5} /></span>
 <div className="min-w-0">
 <h3 className="font-display text-base font-bold tracking-tight text-text-primary m-0">{title}</h3>
 <p className="text-sm text-text-secondary mt-1 m-0">{description}</p>
 <dl className="mt-3 space-y-1.5 text-sm">
 <div className="flex gap-2"><dt className="text-text-tertiary shrink-0">What this area is</dt><dd className="text-text-primary m-0">{whatItIs}</dd></div>
 <div className="flex gap-2"><dt className="text-text-tertiary shrink-0">Why it is empty</dt><dd className="text-text-secondary m-0">{whyItsEmpty}</dd></div>
 </dl>
 {actionLabel && onAction && (
 <div className="mt-4">
 <Button type="button" variant="primary" size="md" onClick={onAction}>
 {actionLabel}
 </Button>
 </div>
 )}
 </div>
 </div>
 </div>
 );
}

/* Sentence-case section label. Replaces the old uppercase eyebrow treatment. */
export function SectionLabel({ children, className = '' }: { children: React.ReactNode; className?: string }) {
 return (
 <p className={`text-xs font-medium text-text-secondary mb-1.5 ${className}`}>
 {children}
 </p>
 );
}

/* Plain tabular number. Numbers appear; they do not count up. */
export function MetricValue({ value, className = '' }: { value: number; className?: string }) {
 return <span className={`tabular-nums ${className}`}>{value}</span>;
}

/* Plain score figure with band label — no ring, no gauge theatre. */
export function ScoreValue({ score }: { score: number }) {
 const clamped = Math.max(0, Math.min(100, score));
 const band =
 clamped >= 75 ? { label: 'Critical', className: 'text-risk-critical' }
 : clamped >= 55 ? { label: 'High', className: 'text-risk-high' }
 : clamped >= 35 ? { label: 'Moderate', className: 'text-risk-moderate' }
 : { label: 'Low', className: 'text-risk-low' };
 return (
 <span className="inline-flex items-baseline gap-1.5" role="img" aria-label={`Risk score ${clamped} out of 100, ${band.label}, higher means riskier`}>
 <span aria-hidden="true" className={`font-mono text-base font-semibold tabular-nums ${band.className}`}>{clamped}</span>
 <span aria-hidden="true" className="text-xs text-text-tertiary">/100</span>
 </span>
 );
}
