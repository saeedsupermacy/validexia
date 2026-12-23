// src/features/documents/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors DocumentController / DocumentData
 * (backend, /api/v1/documents) field for field (M3.12). A document is a
 * stored, tenant-scoped file (PDF, plain text, Markdown, or CSV) in local
 * development storage; responses carry metadata and the server checksum
 * only — never a storage key or filesystem path.
 */

export type DocumentTargetType =
 | 'VENDOR' | 'ARRANGEMENT' | 'ASSESSMENT' | 'FOURTH_PARTY' | 'REMEDIATION_PLAN'
 | 'RISK_EVENT' | 'MONITORING_RECORD' | 'SCENARIO_DECISION_PACKAGE'
 | 'OUTCOME_ASSESSMENT';

export interface ApiDocument {
 id: string;
 tenantId: string;
 /** The vendor this document was assigned to at upload, or null. */
 vendorId: string | null;
 fileName: string;
 /** Server-determined media type, e.g. 'application/pdf' or 'text/plain'. */
 fileType: string;
 /** Bytes. */
 fileSize: number;
 /** Server-computed SHA-256 of the stored bytes. */
 sha256: string;
 /** Processing lifecycle: 'Processing', 'Ready', or 'Failed'. */
 processingStatus: string;
 /** PDF pages; 0 for text-family documents (no page extraction). */
 pageCount: number;
 uploadedByUserId: string | null;
 /** Always 'LOCAL_DEVELOPMENT' — the only storage adapter that exists. */
 storageMode: string;
 /** ISO instant. */
 createdAt: string;
 /** ISO instant. */
 updatedAt: string;
}

export interface ApiDocumentLink {
 id: string;
 documentId: string;
 targetType: DocumentTargetType;
 targetId: string;
 linkedByUserId: string;
 /** ISO instant. */
 createdAt: string;
 unlinkedByUserId: string | null;
 /** ISO instant, or null while the link is active. */
 unlinkedAt: string | null;
}

export interface ApiDocumentDetail extends ApiDocument {
 /** Active evidence links only. */
 links: ApiDocumentLink[];
}

export interface ApiDocumentPage {
 items: ApiDocument[];
 total: number;
 limit: number;
 offset: number;
}

export interface ApiStorageStatus {
 configured: boolean;
 mode: string;
 warning: string;
 maxFileSizeBytes: number;
 maxPageCount: number;
 supportedMediaTypes: string[];
 supportedExtensions: string[];
}

export interface DocumentListQuery {
 vendorId?: string;
 fileName?: string;
 fileType?: string;
 uploadedByUserId?: string;
 createdFrom?: string;
 createdTo?: string;
 targetType?: DocumentTargetType;
 targetId?: string;
 limit?: number;
 offset?: number;
}

export const documentsApi = {
 /**
  * GET /documents — bounded, filtered page of the caller's tenant only.
  */
 listPage: (query: DocumentListQuery = {}, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (query.vendorId) params.vendorId = query.vendorId;
 if (query.fileName) params.fileName = query.fileName;
 if (query.fileType) params.fileType = query.fileType;
 if (query.uploadedByUserId) params.uploadedByUserId = query.uploadedByUserId;
 if (query.createdFrom) params.createdFrom = query.createdFrom;
 if (query.createdTo) params.createdTo = query.createdTo;
 if (query.targetType && query.targetId) {
 params.targetType = query.targetType;
 params.targetId = query.targetId;
 }
 params.limit = String(query.limit ?? 25);
 params.offset = String(query.offset ?? 0);
 return api.get<ApiDocumentPage>('/documents', { params, signal });
 },

 /**
  * Compatibility read for existing evidence pickers (access grants,
  * fourth parties): the first bounded page (100) as a plain array.
  * The Documents workspace uses listPage with real pagination.
  */
 list: async (vendorId?: string, signal?: AbortSignal): Promise<ApiDocument[]> => {
 const page = await documentsApi.listPage({ vendorId, limit: 100, offset: 0 }, signal);
 return page.items;
 },

 getById: (id: string, signal?: AbortSignal) =>
 api.get<ApiDocumentDetail>(`/documents/${id}`, { signal }),

 storageStatus: (signal?: AbortSignal) =>
 api.get<ApiStorageStatus>('/documents/storage-status', { signal }),

 /** Multipart upload; resolves only after the server confirms storage. */
 upload: (file: File, vendorId?: string) => {
 const form = new FormData();
 form.append('file', file);
 const endpoint = vendorId
 ? `/documents?vendorId=${encodeURIComponent(vendorId)}`
 : '/documents';
 return api.postForm<ApiDocument>(endpoint, form);
 },

 /** Authenticated download; the server forces attachment + nosniff. */
 download: (id: string, signal?: AbortSignal) =>
 api.getBlob(`/documents/${id}/download`, { signal }),

 listLinks: (id: string, signal?: AbortSignal) =>
 api.get<ApiDocumentLink[]>(`/documents/${id}/evidence-links`, { signal }),

 link: (id: string, targetType: DocumentTargetType, targetId: string) =>
 api.post<ApiDocumentLink>(`/documents/${id}/evidence-links`, { targetType, targetId }),

 unlink: (id: string, linkId: string) =>
 api.delete<Record<string, never>>(`/documents/${id}/evidence-links/${linkId}`),
};
