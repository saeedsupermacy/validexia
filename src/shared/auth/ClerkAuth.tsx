import { useEffect } from 'react';
import { ClerkProvider, SignedIn, SignedOut, SignInButton, UserButton, useAuth } from '@clerk/clerk-react';
import { CLERK_PUBLISHABLE_KEY, setClerkTokenGetter } from './clerkConfig';

/**
 * Clerk sign-in affordance (M3.38). This module is lazy-loaded only when
 * VITE_CLERK_PUBLISHABLE_KEY is set at build time; the public demo never
 * downloads the Clerk SDK. Narrow auth wiring only — no layout, theme, or
 * navigation changes. Signed-out visitors still see the app shell and the
 * labelled demo fallback; real API calls simply carry no token and the
 * backend answers honestly. Tenant selection stays as-is (M3.39).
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
 <UserButton />
 </SignedIn>
 </ClerkProvider>
 );
}
