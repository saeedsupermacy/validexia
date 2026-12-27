import { Component, Suspense, lazy, type ReactNode } from 'react';
import { CLERK_ENABLED } from './clerkConfig';

/**
 * Header slot for Clerk sign-in controls (M3.38). Renders nothing at all
 * when no publishable key is configured — the demo header is unchanged and
 * the Clerk SDK chunk is never requested. If the SDK chunk fails to load
 * (offline, blocked), the slot stays empty instead of blanking the app.
 */

const ClerkAuth = lazy(() => import('./ClerkAuth'));

class AuthErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
 state = { failed: false };
 static getDerivedStateFromError() {
 return { failed: true };
 }
 render() {
 return this.state.failed ? null : this.props.children;
 }
}

export function AuthControlsSlot() {
 if (!CLERK_ENABLED) return null;
 return (
 <AuthErrorBoundary>
 <Suspense fallback={null}>
 <ClerkAuth />
 </Suspense>
 </AuthErrorBoundary>
 );
}
