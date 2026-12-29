// src/shared/ui/forms.tsx
import React from 'react';

export interface InputProps extends React.InputHTMLAttributes<HTMLInputElement> {
 error?: string;
}

export const Input = React.forwardRef<HTMLInputElement, InputProps>(
 ({ className = '', error, ...props }, ref) => {
 return (
 <div className="w-full">
 <input
 ref={ref}
 className={`flex h-10 w-full rounded-full border bg-surface px-4 py-1 text-body shadow-sm transition-colors placeholder:text-text-tertiary disabled:cursor-not-allowed disabled:opacity-50 ${
 error ? 'border-risk-critical' : 'border-border hover:border-border-strong'
 } ${className}`}
 {...props}
 />
 {error && <p className="mt-1.5 text-xs text-risk-critical m-0">{error}</p>}
 </div>
 );
 }
);
Input.displayName = 'Input';

export const Textarea = React.forwardRef<HTMLTextAreaElement, React.TextareaHTMLAttributes<HTMLTextAreaElement>>(
 ({ className = '', ...props }, ref) => {
 return (
 <textarea
 ref={ref}
 className={`flex min-h-[88px] w-full rounded-[18px] border border-border bg-surface px-4 py-3 text-body shadow-sm transition-colors placeholder:text-text-tertiary hover:border-border-strong disabled:cursor-not-allowed disabled:opacity-50 resize-y ${className}`}
 {...props}
 />
 );
 }
);
Textarea.displayName = 'Textarea';

export const Checkbox = React.forwardRef<HTMLInputElement, React.InputHTMLAttributes<HTMLInputElement>>(
 ({ className = '', ...props }, ref) => {
 return (
 <input
 type="checkbox"
 ref={ref}
 className={`h-4 w-4 shrink-0 cursor-pointer disabled:cursor-not-allowed disabled:opacity-50 ${className}`}
 {...props}
 />
 );
 }
);
Checkbox.displayName = 'Checkbox';