import { API_BASE_URL, API_TIMEOUT } from './config';
import { normalizeApiError } from './errorHandler';
import { CLERK_ENABLED, getClerkToken } from '../auth/clerkConfig';

interface RequestOptions extends RequestInit {
 params?: Record<string, string | number>;
 timeout?: number;
 retries?: number;
 retryDelay?: number;
 /** Session/bootstrap calls must not carry a stale tenant selection: the
  * backend would (correctly) deny a foreign/suspended X-Tenant-Id before
  * the endpoint that establishes the right one ever runs (M3.39). */
 skipTenantHeader?: boolean;
}

class HttpClient {
 private async getAuthHeader(): Promise<Record<string, string>> {
 // With Clerk configured (M3.38), every request carries a fresh session
 // token from Clerk's getToken (refresh near expiry handled by the SDK);
 // signed out means no header and an honest backend 401. Without Clerk
 // the demo behaves exactly as before (legacy stored token, normally
 // absent).
 if (CLERK_ENABLED) {
 const token = await getClerkToken();
 return token ? { Authorization: `Bearer ${token}` } : {};
 }
 const token = localStorage.getItem('validexia_auth_token');
 return token ? { Authorization: `Bearer ${token}` } : {};
 }

 private getTenantHeader(): Record<string, string> {
 // Tenant selection is per-request: the backend re-verifies membership for
 // the X-Tenant-Id header on every call (ClerkAuthenticationFilter). The
 // value is established from GET /session by shared/api/session.ts.
 const tenantId = localStorage.getItem('validexia_tenant_id');
 return tenantId ? { 'X-Tenant-Id': tenantId } : {};
 }

 private async handleResponse<T>(response: Response): Promise<T> {
 if (response.status === 401) {
 localStorage.removeItem('validexia_auth_token');
 window.dispatchEvent(new CustomEvent('auth:session-expired'));
 }

 if (!response.ok) {
 let errorData;
 try {
 errorData = await response.json();
 } catch {
 errorData = { message: response.statusText };
 }
 throw { status: response.status, data: errorData };
 }

 if (response.status === 204) {
 return {} as T;
 }

 return response.json();
 }

 async request<T>(endpoint: string, options: RequestOptions = {}): Promise<T> {
 const { params, timeout = API_TIMEOUT, retries = 1, retryDelay = 1000, skipTenantHeader, ...fetchOptions } = options;

 let url = `${API_BASE_URL}${endpoint}`;
 if (params) {
 const searchParams = new URLSearchParams();
 Object.entries(params).forEach(([key, val]) => searchParams.append(key, String(val)));
 url += `?${searchParams.toString()}`;
 }

 const isFormData = typeof FormData !== 'undefined' && fetchOptions.body instanceof FormData;

 let attempt = 0;
 while (true) {
 // Headers are rebuilt per attempt so a retry carries a fresh Clerk token.
 const headers: Record<string, string> = {
 // FormData must set its own multipart Content-Type (with boundary).
 ...(isFormData ? {} : { 'Content-Type': 'application/json' }),
 'Accept': 'application/json',
 ...(await this.getAuthHeader()),
 ...(skipTenantHeader ? {} : this.getTenantHeader()),
 ...(fetchOptions.headers as Record<string, string>),
 };
 const controller = new AbortController();
 const timer = setTimeout(() => controller.abort(), timeout);
 // Respect caller's signal: abort our controller if they abort theirs
 const callerSignal = (fetchOptions as RequestInit).signal;
 if (callerSignal) {
 if (callerSignal.aborted) controller.abort();
 else callerSignal.addEventListener('abort', () => controller.abort(), { once: true });
 }

 try {
 const response = await fetch(url, {
 ...fetchOptions,
 headers,
 signal: controller.signal,
 });

 clearTimeout(timer);
 return await this.handleResponse<T>(response);
 } catch (error) {
 clearTimeout(timer);
 attempt++;

 const normalized = normalizeApiError(error);
 const isClientError = normalized.status >= 400 && normalized.status < 500;
 
 if (attempt >= retries || isClientError || normalized.code === 'REQUEST_CANCELLED') {
 throw normalized;
 }

 await new Promise((resolve) => setTimeout(resolve, retryDelay * attempt));
 }
 }
 }

 get<T>(endpoint: string, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'GET' });
 }

 post<T>(endpoint: string, body?: unknown, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'POST', body: JSON.stringify(body) });
 }

 put<T>(endpoint: string, body?: unknown, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'PUT', body: JSON.stringify(body) });
 }

 patch<T>(endpoint: string, body?: unknown, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'PATCH', body: JSON.stringify(body) });
 }

 delete<T>(endpoint: string, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'DELETE' });
 }

 /** Multipart upload; the browser supplies the multipart boundary. */
 postForm<T>(endpoint: string, form: FormData, options?: RequestOptions) {
 return this.request<T>(endpoint, { ...options, method: 'POST', body: form, retries: 1 });
 }

 /**
  * Authenticated binary download. Errors keep the {status, data:{code,message}}
  * shape so normalizeApiError renders the backend's explicit error.
  */
 async getBlob(endpoint: string, options?: RequestOptions): Promise<{ blob: Blob; fileName: string | null }> {
 const { params, timeout = API_TIMEOUT, ...fetchOptions } = options ?? {};
 let url = `${API_BASE_URL}${endpoint}`;
 if (params) {
 const searchParams = new URLSearchParams();
 Object.entries(params).forEach(([key, val]) => searchParams.append(key, String(val)));
 url += `?${searchParams.toString()}`;
 }
 const controller = new AbortController();
 const timer = setTimeout(() => controller.abort(), timeout);
 const callerSignal = (fetchOptions as RequestInit).signal;
 if (callerSignal) {
 if (callerSignal.aborted) controller.abort();
 else callerSignal.addEventListener('abort', () => controller.abort(), { once: true });
 }
 try {
 const response = await fetch(url, {
 ...fetchOptions,
 method: 'GET',
 headers: {
 ...(await this.getAuthHeader()),
 ...this.getTenantHeader(),
 ...(fetchOptions.headers as Record<string, string>),
 },
 signal: controller.signal,
 });
 if (response.status === 401) {
 localStorage.removeItem('validexia_auth_token');
 window.dispatchEvent(new CustomEvent('auth:session-expired'));
 }
 if (!response.ok) {
 let errorData;
 try {
 errorData = await response.json();
 } catch {
 errorData = { message: response.statusText };
 }
 throw { status: response.status, data: errorData };
 }
 const disposition = response.headers.get('Content-Disposition') ?? '';
 const star = /filename\*=UTF-8''([^;]+)/i.exec(disposition);
 const plain = /filename="([^"]+)"/.exec(disposition);
 let fileName: string | null = null;
 if (star) {
 try { fileName = decodeURIComponent(star[1]); } catch { fileName = star[1]; }
 } else if (plain) {
 fileName = plain[1];
 }
 return { blob: await response.blob(), fileName };
 } catch (error) {
 throw normalizeApiError(error);
 } finally {
 clearTimeout(timer);
 }
 }
}

export const api = new HttpClient();