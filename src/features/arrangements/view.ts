// src/features/arrangements/view.ts
import type { ApiArrangement } from './api';
import type { ApiVendor } from '../vendors/api';

/**
 * Pure presentation helpers for the Arrangements Register — kept separate
 * from the workspace so the filtering and counting rules are testable
 * without rendering.
 */

export interface ArrangementFilters {
 search: string;
 materiality: string;
 status: string;
}

/** Map of vendor id → display name, from the tenant's real vendor directory. */
export function vendorNameMap(vendors: ApiVendor[]): Map<string, string> {
 return new Map(vendors.map(v => [v.id, v.name]));
}

/** Display name for an arrangement's vendor — the real name, or a short id
 *  when the directory no longer returns that vendor. Never invented. */
export function vendorLabel(arrangement: ApiArrangement, names: Map<string, string>): string {
 return names.get(arrangement.vendorId) ?? `Vendor ${arrangement.vendorId.slice(0, 8)}…`;
}

export function filterArrangements(
 arrangements: ApiArrangement[],
 names: Map<string, string>,
 filters: ArrangementFilters,
): ApiArrangement[] {
 const query = filters.search.trim().toLowerCase();
 return arrangements.filter(a => {
 if (filters.materiality !== 'all' && a.materiality !== filters.materiality) return false;
 if (filters.status !== 'all' && a.status !== filters.status) return false;
 if (!query) return true;
 const vendorName = (names.get(a.vendorId) ?? '').toLowerCase();
 return (
 vendorName.includes(query)
 || a.serviceName.toLowerCase().includes(query)
 || (a.businessFunction ?? '').toLowerCase().includes(query)
 || a.vendorId.toLowerCase().includes(query)
 || a.id.toLowerCase().includes(query)
 );
 });
}

export function countByMateriality(arrangements: ApiArrangement[]): { material: number; notMaterial: number; active: number } {
 return {
 material: arrangements.filter(a => a.materiality === 'Material').length,
 notMaterial: arrangements.filter(a => a.materiality === 'Not Material').length,
 active: arrangements.filter(a => a.status === 'Active').length,
 };
}

/** Prepend a freshly created arrangement, replacing any same-id row. */
export function withCreatedArrangement(list: ApiArrangement[], created: ApiArrangement): ApiArrangement[] {
 return [created, ...list.filter(a => a.id !== created.id)];
}

export function formatInstant(iso: string | null): string {
 if (!iso) return '—';
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? '—' : date.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
}

export function formatDate(iso: string | null): string {
 if (!iso) return '—';
 const date = new Date(`${iso}T00:00:00`);
 return Number.isNaN(date.getTime()) ? '—' : date.toLocaleDateString(undefined, { dateStyle: 'medium' });
}
