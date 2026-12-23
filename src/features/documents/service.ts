// src/features/documents/service.ts
import {
 documentsApi,
 type ApiDocument,
 type ApiDocumentDetail,
 type ApiDocumentLink,
 type ApiDocumentPage,
 type ApiStorageStatus,
 type DocumentListQuery,
 type DocumentTargetType,
} from './api';
import { vendorsApi } from '../vendors/api';
import { arrangementsApi } from '../arrangements/api';
import { assessmentsApi } from '../assessments/api';
import { fourthPartiesApi } from '../fourth-parties/api';
import { remediationApi } from '../remediation/api';
import { monitoringApi, riskEventsApi } from '../monitoring/api';
import { scenarioDecisionsApi } from '../scenario-decisions/api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';
import { outcomeAssessmentsApi } from '../outcome-assessments/api';

/**
 * Adapter seam between the Documents UI and the real backend (M3.12).
 * No demo data and no fallback: loads surface honestly, server records are
 * validated before rendering, and mutations are reflected only after the
 * server confirms them. Storage is local development storage — the UI
 * repeats the server's durability warning verbatim and never claims
 * durable, backed-up, or malware-scanned storage.
 */

export const TARGET_TYPE_LABELS: Record<DocumentTargetType, string> = {
 VENDOR: 'Vendor',
 ARRANGEMENT: 'Arrangement',
 ASSESSMENT: 'Assessment',
 FOURTH_PARTY: 'Fourth party',
 REMEDIATION_PLAN: 'Remediation plan',
 RISK_EVENT: 'Risk event',
 MONITORING_RECORD: 'Monitoring record',
 SCENARIO_DECISION_PACKAGE: 'Scenario decision package',
 OUTCOME_ASSESSMENT: 'Outcome assessment',
};

export interface TargetOption {
 id: string;
 label: string;
}

export interface DocumentsResult {
 page: ApiDocumentPage;
 status: ApiStorageStatus;
 tenant: TenantContext;
}

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object') throw new Error(`${what} is not an object`);
 return raw as Record<string, unknown>;
}

function requireString(record: Record<string, unknown>, field: string, what: string): string {
 const value = record[field];
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function nullableString(record: Record<string, unknown>, field: string, what: string): string | null {
 const value = record[field];
 if (value === null || value === undefined) return null;
 if (typeof value !== 'string') throw new Error(`${what} has an invalid ${field}`);
 return value;
}

function requireNumber(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value)) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

/** Fail-closed validation of one server document record. */
export function parseDocument(raw: unknown): ApiDocument {
 const record = asRecord(raw, 'document record');
 return {
 id: requireString(record, 'id', 'document record'),
 tenantId: requireString(record, 'tenantId', 'document record'),
 vendorId: nullableString(record, 'vendorId', 'document record'),
 fileName: requireString(record, 'fileName', 'document record'),
 fileType: requireString(record, 'fileType', 'document record'),
 fileSize: requireNumber(record, 'fileSize', 'document record'),
 sha256: requireString(record, 'sha256', 'document record'),
 processingStatus: requireString(record, 'processingStatus', 'document record'),
 pageCount: requireNumber(record, 'pageCount', 'document record'),
 uploadedByUserId: nullableString(record, 'uploadedByUserId', 'document record'),
 storageMode: requireString(record, 'storageMode', 'document record'),
 createdAt: requireString(record, 'createdAt', 'document record'),
 updatedAt: requireString(record, 'updatedAt', 'document record'),
 };
}

export function parseLink(raw: unknown): ApiDocumentLink {
 const record = asRecord(raw, 'evidence link record');
 const targetType = requireString(record, 'targetType', 'evidence link record');
 if (!(targetType in TARGET_TYPE_LABELS)) {
 throw new Error(`evidence link record has an unknown targetType ${targetType}`);
 }
 return {
 id: requireString(record, 'id', 'evidence link record'),
 documentId: requireString(record, 'documentId', 'evidence link record'),
 targetType: targetType as DocumentTargetType,
 targetId: requireString(record, 'targetId', 'evidence link record'),
 linkedByUserId: requireString(record, 'linkedByUserId', 'evidence link record'),
 createdAt: requireString(record, 'createdAt', 'evidence link record'),
 unlinkedByUserId: nullableString(record, 'unlinkedByUserId', 'evidence link record'),
 unlinkedAt: nullableString(record, 'unlinkedAt', 'evidence link record'),
 };
}

export function parseDetail(raw: unknown): ApiDocumentDetail {
 const record = asRecord(raw, 'document detail');
 const links = record.links;
 if (!Array.isArray(links)) throw new Error('document detail is missing its links');
 return { ...parseDocument(raw), links: links.map(parseLink) };
}

export function parsePage(raw: unknown): ApiDocumentPage {
 const record = asRecord(raw, 'document page');
 if (!Array.isArray(record.items)) throw new Error('document page is missing its items');
 return {
 items: record.items.map(parseDocument),
 total: requireNumber(record, 'total', 'document page'),
 limit: requireNumber(record, 'limit', 'document page'),
 offset: requireNumber(record, 'offset', 'document page'),
 };
}

export function parseStorageStatus(raw: unknown): ApiStorageStatus {
 const record = asRecord(raw, 'storage status');
 if (typeof record.configured !== 'boolean') {
 throw new Error('storage status is missing a valid configured flag');
 }
 const mediaTypes = record.supportedMediaTypes;
 const extensions = record.supportedExtensions;
 if (!Array.isArray(mediaTypes) || !Array.isArray(extensions)) {
 throw new Error('storage status is missing its supported types');
 }
 return {
 configured: record.configured,
 mode: requireString(record, 'mode', 'storage status'),
 warning: requireString(record, 'warning', 'storage status'),
 maxFileSizeBytes: requireNumber(record, 'maxFileSizeBytes', 'storage status'),
 maxPageCount: requireNumber(record, 'maxPageCount', 'storage status'),
 supportedMediaTypes: mediaTypes.map(String),
 supportedExtensions: extensions.map(String),
 };
}

export async function loadDocuments(
 query: DocumentListQuery,
 signal?: AbortSignal,
): Promise<DocumentsResult> {
 const tenant = await ensureTenantContext(signal);
 const [page, status] = await Promise.all([
 documentsApi.listPage(query, signal),
 documentsApi.storageStatus(signal),
 ]);
 return { page: parsePage(page), status: parseStorageStatus(status), tenant };
}

export async function loadDocumentDetail(
 id: string,
 signal?: AbortSignal,
): Promise<ApiDocumentDetail> {
 await ensureTenantContext(signal);
 return parseDetail(await documentsApi.getById(id, signal));
}

export async function uploadDocument(file: File, vendorId?: string): Promise<ApiDocument> {
 await ensureTenantContext();
 return parseDocument(await documentsApi.upload(file, vendorId));
}

export async function linkDocument(
 documentId: string,
 targetType: DocumentTargetType,
 targetId: string,
): Promise<ApiDocumentLink> {
 await ensureTenantContext();
 return parseLink(await documentsApi.link(documentId, targetType, targetId));
}

export async function loadReadyDocuments(signal?: AbortSignal): Promise<ApiDocument[]> {
 await ensureTenantContext(signal);
 const page = await documentsApi.listPage({ limit: 100, offset: 0 }, signal);
 return parsePage(page).items.filter(document => document.processingStatus === 'Ready');
}

export async function loadDocumentLinks(
 documentId: string,
 signal?: AbortSignal,
): Promise<ApiDocumentLink[]> {
 await ensureTenantContext(signal);
 const links = await documentsApi.listLinks(documentId, signal);
 return links.map(parseLink);
}

export async function unlinkDocument(documentId: string, linkId: string): Promise<void> {
 await ensureTenantContext();
 await documentsApi.unlink(documentId, linkId);
}

/** Downloads through the authenticated API and saves via a temporary object URL. */
export async function downloadDocument(document: ApiDocument): Promise<void> {
 await ensureTenantContext();
 const { blob, fileName } = await documentsApi.download(document.id);
 const url = URL.createObjectURL(blob);
 const anchor = window.document.createElement('a');
 anchor.href = url;
 anchor.download = fileName ?? document.fileName;
 window.document.body.appendChild(anchor);
 anchor.click();
 anchor.remove();
 URL.revokeObjectURL(url);
}

/**
 * Real tenant records a document can link to, from each module's own API.
 * Labels are display only; the server re-validates existence and tenant.
 */
export async function loadTargetOptions(
 targetType: DocumentTargetType,
 signal?: AbortSignal,
): Promise<TargetOption[]> {
 await ensureTenantContext(signal);
 switch (targetType) {
 case 'VENDOR': {
 const vendors = await vendorsApi.list(signal);
 return vendors.map(vendor => ({ id: vendor.id, label: `${vendor.name} (${vendor.code})` }));
 }
 case 'ARRANGEMENT': {
 const arrangements = await arrangementsApi.list(signal);
 return arrangements.map(arrangement => ({
 id: arrangement.id,
 label: `${arrangement.serviceName} — ${arrangement.materiality}`,
 }));
 }
 case 'ASSESSMENT': {
 const assessments = await assessmentsApi.list(undefined, signal);
 return assessments.map(assessment => ({
 id: assessment.id,
 label: `Assessment ${assessment.id.slice(0, 8)} — ${assessment.status}`,
 }));
 }
 case 'FOURTH_PARTY': {
 const parties = await fourthPartiesApi.list(undefined, 100, 0, signal);
 return parties.map(party => ({ id: party.id, label: `${party.name} — ${party.status}` }));
 }
 case 'REMEDIATION_PLAN': {
 const plans = await remediationApi.listPlans({}, signal);
 return plans.map(plan => ({ id: plan.id, label: `${plan.title} — ${plan.status}` }));
 }
 case 'RISK_EVENT': {
 const events = await riskEventsApi.listEvents({}, signal);
 return events.map(event => ({ id: event.id, label: `${event.title} — ${event.status}` }));
 }
 case 'MONITORING_RECORD': {
 const records = await monitoringApi.listRecords({}, signal);
 return records.map(record => ({
 id: record.id,
 label: `${record.targetLabel ?? record.targetType} — ${record.status}`,
 }));
 }
 case 'SCENARIO_DECISION_PACKAGE': {
 const page = await scenarioDecisionsApi.list({ limit: 100, offset: 0 }, signal);
 return page.items.map(item => ({
 id: item.id,
 label: `${item.title} — ${item.status}`,
 }));
 }
 case 'OUTCOME_ASSESSMENT': {
 const page = await outcomeAssessmentsApi.list({ limit: 100, offset: 0 }, signal);
 return page.items.map(item => ({
 id: item.id,
 label: `${item.packageTitle} — ${item.status}`,
 }));
 }
 }
}

/** Documents linked to one target (for detail evidence sections). */
export async function loadDocumentsForTarget(
 targetType: DocumentTargetType,
 targetId: string,
 signal?: AbortSignal,
): Promise<ApiDocument[]> {
 await ensureTenantContext(signal);
 const page = await documentsApi.listPage({ targetType, targetId, limit: 100, offset: 0 }, signal);
 return parsePage(page).items;
}

/** Client-side upload pre-check; the server re-validates everything. */
export function validateUploadFile(file: File, status: ApiStorageStatus | null): string | null {
 if (file.size === 0) return 'The selected file is empty.';
 const max = status?.maxFileSizeBytes;
 if (max !== undefined && file.size > max) {
 return `The file is ${formatBytes(file.size)}; the limit is ${formatBytes(max)}.`;
 }
 const extensions = status?.supportedExtensions ?? ['.pdf', '.txt', '.md', '.markdown', '.csv'];
 const lower = file.name.toLowerCase();
 if (!extensions.some(extension => lower.endsWith(extension))) {
 return `Unsupported file type. Accepted extensions: ${extensions.join(', ')}.`;
 }
 return null;
}

export function formatBytes(bytes: number): string {
 if (bytes < 1024) return `${bytes} B`;
 if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
 return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
}

export function formatInstant(iso: string): string {
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
