import { useEffect, useState } from 'react';
import { ClerkProvider, SignedIn, SignedOut, SignInButton, UserButton, useAuth } from '@clerk/clerk-react';
import { CLERK_PUBLISHABLE_KEY, setClerkTokenGetter } from './clerkConfig';
import { bootstrapTenant, fetchSession, selectTenant, type SessionMembership } from '../api/session';

/**
 * Clerk sign-in affordance (M3.38) + tenant bootstrap/selection (M3.39).
 * This module is lazy-loaded only when VITE_CLERK_PUBLISHABLE_KEY is set at
 * build time; the public demo never downloads the Clerk SDK. Narrow auth
 * wiring only — no layout, theme, or navigation changes. Signed-out
 * visitors still see the app shell and the labelled demo fallback; real API
 * calls simply carry no token and the backend answers honestly.
 */

function TokenRegistrar() {
 const { getToken, isLoaded, isSignedIn } = useAuth();

 useEffect(() => {
 setClerkTokenGetter(() => getToken());
 return () => setClerkTokenGetter(null);
 }, [getToken]);

 useEffect(() => {
 // A signed-out browser must not keep a previous user's tenant selection
 // or any legacy stored token.
 if (isLoaded && !isSignedIn) {
 try {
 localStorage.removeItem('validexia_tenant_id');
 localStorage.removeItem('validexia_auth_token');
 } catch { /* storage unavailable */ }
 }
 }, [isLoaded, isSignedIn]);

 return null;
}

/**
 * Signed-in tenant handoff (M3.39), header-slot only:
 * - no active membership → create-your-workspace form (explicit POST
 *   /tenants/bootstrap; nothing is auto-created);
 * - several active memberships → tenant switcher (server-validated);
 * - exactly one → nothing extra.
 * If the session call fails (backend unreachable), render nothing rather
 * than blocking the shell; workspaces surface their own honest errors.
 */
function TenantControls() {
 const { isLoaded, isSignedIn } = useAuth();
 const [active, setActive] = useState<SessionMembership[] | null>(null);
 const [name, setName] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 useEffect(() => {
 if (!isLoaded || !isSignedIn) return;
 let cancelled = false;
 fetchSession()
 .then(session => {
 if (!cancelled) {
 setActive((session.memberships ?? []).filter(m => m.status === 'active'));
 }
 })
 .catch(() => { /* backend unreachable: stay silent, shell unchanged */ });
 return () => { cancelled = true; };
 }, [isLoaded, isSignedIn]);

 if (!active) return null;

 const inputClass =
 'px-2 py-1.5 rounded-md border border-border bg-surface text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info';
 const buttonClass =
 'px-3 py-1.5 rounded-md border border-border text-sm font-medium text-text-secondary hover:bg-surface-hover hover:text-text-primary transition-colors focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';

 if (active.length === 0) {
 const create = async () => {
 const trimmed = name.trim();
 if (!trimmed || busy) return;
 setBusy(true);
 setError(null);
 try {
 await bootstrapTenant(trimmed);
 // Reload so every workspace re-resolves against the new tenant.
 window.location.reload();
 } catch {
 setBusy(false);
 setError('Could not create workspace. Try again.');
 }
 };
 return (
 <span className="flex items-center gap-2">
 <input
 type="text"
 value={name}
 maxLength={80}
 onChange={e => setName(e.target.value)}
 onKeyDown={e => { if (e.key === 'Enter') void create(); }}
 placeholder="Workspace name"
 aria-label="Workspace name"
 className={inputClass}
 />
 <button type="button" disabled={busy || !name.trim()} onClick={() => void create()} className={buttonClass}>
 {busy ? 'Creating…' : 'Create workspace'}
 </button>
 {error && <span className="text-xs text-risk-critical">{error}</span>}
 </span>
 );
 }

 if (active.length > 1) {
 let stored: string | null = null;
 try { stored = localStorage.getItem('validexia_tenant_id'); } catch { /* storage unavailable */ }
 const current = active.find(m => m.tenantId === stored) ?? active[0];
 const switchTo = async (tenantId: string) => {
 if (busy || tenantId === current.tenantId) return;
 setBusy(true);
 try {
 await selectTenant(tenantId);
 window.location.reload();
 } catch {
 setBusy(false);
 }
 };
 return (
 <select
 aria-label="Active workspace"
 value={current.tenantId}
 disabled={busy}
 onChange={e => void switchTo(e.target.value)}
 className={inputClass}
 >
 {active.map(m => (
 <option key={m.tenantId} value={m.tenantId}>{m.tenantName}</option>
 ))}
 </select>
 );
 }

 return null;
}

export default function ClerkAuth() {
 if (!CLERK_PUBLISHABLE_KEY) return null;
 return (
 <ClerkProvider publishableKey={CLERK_PUBLISHABLE_KEY} afterSignOutUrl="/">
 <TokenRegistrar />
 <SignedOut>
 <SignInButton mode="modal">
 <button
 type="button"
 className="px-3 py-1.5 rounded-md border border-border text-sm font-medium text-text-secondary hover:bg-surface-hover hover:text-text-primary transition-colors focus:outline-none focus:ring-2 focus:ring-info"
 >
 Sign in
 </button>
 </SignInButton>
 </SignedOut>
 <SignedIn>
 <span className="flex items-center gap-2">
 <TenantControls />
 <UserButton />
 </span>
 </SignedIn>
 </ClerkProvider>
 );
}
