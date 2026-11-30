// src/features/access-grants/latestRequest.ts

/**
 * Latest-request-wins ordering for grant-list loads.
 *
 * The Access Grants workspace can have several list requests in flight
 * over its lifetime — the initial load, a refilter, a retry, a
 * post-mutation refresh. Only the most recently started request may
 * publish results: beginning a new request aborts the previous
 * request's signal and advances the generation, and a request whose
 * generation is no longer current (or whose signal was aborted) must
 * not touch visible state. That closes the race where a slow earlier
 * response — e.g. the initial load for a preselected vendor — lands
 * after a newer filtered response and overwrites it.
 */
export interface LatestRequest {
 /** Aborted when a newer request begins or the scope is torn down. */
 signal: AbortSignal;
 /** True only while this is the scope's current, non-aborted request. */
 isLatest(): boolean;
}

export class LatestRequestScope {
 private generation = 0;
 private controller: AbortController | null = null;

 /** Start a request, superseding (and aborting) any previous one. */
 begin(): LatestRequest {
 this.controller?.abort();
 const controller = new AbortController();
 this.controller = controller;
 const generation = ++this.generation;
 return {
 signal: controller.signal,
 isLatest: () => generation === this.generation && !controller.signal.aborted,
 };
 }

 /** Invalidate and abort the current request, if any (e.g. on unmount). */
 abort(): void {
 this.controller?.abort();
 this.generation += 1;
 }
}
