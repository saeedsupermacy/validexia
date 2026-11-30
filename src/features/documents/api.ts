// src/features/documents/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors DocumentData / DocumentController
 * (backend, /api/v1/documents) field for field. A document is a stored,
 * tenant-scoped PDF; its processingStatus is exactly 'Ready' once page
 * extraction has completed. This adapter only reads the list — the
 * upload workflow lives elsewhere and is not part of it.
 */

export interface ApiDocument {
 id: string;
 tenantId: string;
 /** The vendor this document belongs to, or null for a tenant-level document. */
 vendorId: string | null;
 fileName: string;
 fileType: string;
 /** Bytes. */
 fileSize: number;
 sha256: string;
 storageKey: string;
 /** Extraction lifecycle, e.g. 'Processing' or 'Ready'. */
 processingStatus: string;
 pageCount: number;
 uploadedByUserId: string | null;
 /** ISO instant. */
 createdAt: string;
 /** ISO instant. */
 updatedAt: string;
}

export const documentsApi = {
 /** GET /documents — the caller's tenant only; optionally one vendor's documents. */
 list: (vendorId?: string, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (vendorId) params.vendorId = vendorId;
 return api.get<ApiDocument[]>('/documents', { params, signal });
 },
};
