// src/features/arrangements/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors ArrangementController (backend,
 * /api/v1/arrangements) field for field (M3.4, migration V18).
 *
 * An arrangement is a separate record from its vendor: the register holds
 * one row per arrangement (vendor + service/function), with the firm's own
 * materiality determination for it. Materiality here is the FCA PS26/2 /
 * FG26/4 concept — a case-by-case determination recorded by the firm — and
 * is NOT the vendor's criticality tier; the two are never conflated.
 */

export type ApiMateriality = 'Material' | 'Not Material';
export type ApiArrangementStatus = 'Active' | 'Ended';

export interface ApiArrangement {
 id: string;
 vendorId: string;
 serviceName: string;
 businessFunction: string | null;
 description: string | null;
 materiality: ApiMateriality;
 materialityBasis: string | null;
 ownerUserId: string | null;
 status: ApiArrangementStatus;
 /** ISO date (yyyy-mm-dd) or null. */
 startDate: string | null;
 /** ISO date (yyyy-mm-dd) or null. */
 endDate: string | null;
 /** ISO instant. */
 createdAt: string;
 /** ISO instant. */
 updatedAt: string;
}

/** POST body. status may be omitted (the database defaults it to Active);
 *  materiality may NOT be omitted — there is no default determination. */
export interface ArrangementCreatePayload {
 vendorId: string;
 serviceName: string;
 businessFunction: string | null;
 description: string | null;
 materiality: ApiMateriality;
 materialityBasis: string | null;
 ownerUserId: string | null;
 status?: ApiArrangementStatus;
 startDate: string | null;
 endDate: string | null;
}

/** PUT body — a full replacement, so every field is sent every time. */
export interface ArrangementUpdatePayload {
 vendorId: string;
 serviceName: string;
 businessFunction: string | null;
 description: string | null;
 materiality: ApiMateriality;
 materialityBasis: string | null;
 ownerUserId: string | null;
 status: ApiArrangementStatus;
 startDate: string | null;
 endDate: string | null;
}

export const arrangementsApi = {
 list: (signal?: AbortSignal) => api.get<ApiArrangement[]>('/arrangements', { signal }),

 getById: (id: string, signal?: AbortSignal) =>
 api.get<ApiArrangement>(`/arrangements/${id}`, { signal }),

 create: (payload: ArrangementCreatePayload) =>
 api.post<ApiArrangement>('/arrangements', payload),

 update: (id: string, payload: ArrangementUpdatePayload) =>
 api.put<ApiArrangement>(`/arrangements/${id}`, payload),
};
