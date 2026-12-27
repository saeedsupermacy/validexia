/**
 * Clerk frontend wiring gate (M3.38).
 *
 * Sign-in is strictly env-gated: only when VITE_CLERK_PUBLISHABLE_KEY is set
 * at build time does the app load the Clerk SDK and offer sign-in. Without
 * it the app behaves exactly as the public demo always has — no SDK load,
 * no sign-in affordance, demo fallback untouched. The publishable key is
 * public configuration (it ships in the browser bundle by design); never
 * put a Clerk secret key in any VITE_* variable.
 *
 * This module deliberately does not import the Clerk SDK, so the demo
 * bundle pays nothing for auth. The SDK lives in ./ClerkAuth.tsx, which is
 * lazy-loaded only when a key is present.
 */

const rawKey = import.meta.env.VITE_CLERK_PUBLISHABLE_KEY;

export const CLERK_PUBLISHABLE_KEY: string | null =
 typeof rawKey === 'string' && rawKey.trim() !== '' ? rawKey.trim() : null;

export const CLERK_ENABLED = CLERK_PUBLISHABLE_KEY !== null;

type TokenGetter = () => Promise<string | null>;

let tokenGetter: TokenGetter | null = null;
let waiters: Array<() => void> = [];

/** Registered by the Clerk provider subtree once the SDK has mounted. */
export function setClerkTokenGetter(getter: TokenGetter | null): void {
 tokenGetter = getter;
 if (getter) {
 const pending = waiters;
 waiters = [];
 pending.forEach(resolve => resolve());
 }
}

/**
 * Fresh session token for one API request, via Clerk's getToken (which
 * refreshes near expiry). Returns null when Clerk is disabled, the user is
 * signed out, or the SDK has not mounted yet — the caller then sends no
 * Authorization header and the backend's honest 401 / demo fallback applies.
 * The short wait covers first paint, where workspace requests can fire
 * before the lazy Clerk chunk registers its getter.
 */
export async function getClerkToken(): Promise<string | null> {
 if (!CLERK_ENABLED) return null;
 if (!tokenGetter) {
 await Promise.race([
 new Promise<void>(resolve => waiters.push(resolve)),
 new Promise<void>(resolve => setTimeout(resolve, 3000)),
 ]);
 }
 if (!tokenGetter) return null;
 try {
 return await tokenGetter();
 } catch {
 return null;
 }
}
