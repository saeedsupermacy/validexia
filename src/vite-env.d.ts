/// <reference types="vite/client" />

interface ImportMetaEnv {
 readonly VITE_API_BASE_URL?: string;
 readonly VITE_API_TIMEOUT?: string;
 /**
  * Clerk publishable key (public browser config, M3.38). When unset or
  * empty the app runs in demo mode with no Clerk SDK load. Never put a
  * Clerk secret key in a VITE_* variable.
  */
 readonly VITE_CLERK_PUBLISHABLE_KEY?: string;
}

interface ImportMeta {
 readonly env: ImportMetaEnv;
}
