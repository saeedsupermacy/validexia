// src/features/arrangements/csv.ts
import type { ApiArrangement } from './api';
import { vendorLabel } from './view';

/**
 * CSV export for the Arrangements Register — pure functions over the
 * records the workspace has already loaded from the real API, so the
 * export is exactly what the user sees (active filters applied by the
 * caller). No backend endpoint and no extra data: an export of the
 * register's fields is a data export, not a regulatory submission.
 *
 * Two safety rules are applied to every field, in this order:
 * 1. Formula-injection guard: a value whose first meaningful character —
 *    after any leading spaces or line feeds — is one of = + - @ (or which
 *    starts with a tab/CR) is prefixed with a single quote, so a
 *    spreadsheet opens it as text, never as a formula.
 * 2. RFC 4180 quoting: values containing a comma, quote, CR or LF are
 *    wrapped in double quotes, with internal quotes doubled.
 */

export const ARRANGEMENT_CSV_HEADERS: readonly string[] = [
 'Vendor',
 'Vendor ID',
 'Arrangement ID',
 'Service',
 'Business Function',
 'Description',
 'Materiality',
 'Materiality Basis',
 'Owner ID',
 'Status',
 'Start Date',
 'End Date',
 'Created At',
 'Updated At',
];

const FORMULA_LEAD_CHARS = new Set(['=', '+', '-', '@', '\t', '\r']);

/** Neutralises spreadsheet formula injection in one user-controlled value.
 *  Leading spaces and line feeds are skipped when looking for the trigger
 *  character: a value that begins with LF (or spaces, then LF) followed by
 *  a formula marker is guarded exactly like a direct prefix. */
export function guardFormula(value: string): string {
 const firstMeaningful = value.replace(/^[ \n]+/, '');
 if (firstMeaningful.length > 0 && FORMULA_LEAD_CHARS.has(firstMeaningful[0])) {
 return `'${value}`;
 }
 return value;
}

/** RFC 4180 field escaping (applied after the formula guard). */
export function escapeCsvField(value: string): string {
 const guarded = guardFormula(value);
 if (/[",\r\n]/.test(guarded)) {
 return `"${guarded.replace(/"/g, '""')}"`;
 }
 return guarded;
}

/** One arrangement as a CSV row, in header order. Dates stay ISO (yyyy-mm-dd
 *  for dates, the API's ISO timestamps for created/updated); empty optional
 *  fields export as empty cells. */
export function arrangementCsvRow(arrangement: ApiArrangement, names: Map<string, string>): string[] {
 return [
 vendorLabel(arrangement, names),
 arrangement.vendorId,
 arrangement.id,
 arrangement.serviceName,
 arrangement.businessFunction ?? '',
 arrangement.description ?? '',
 arrangement.materiality,
 arrangement.materialityBasis ?? '',
 arrangement.ownerUserId ?? '',
 arrangement.status,
 arrangement.startDate ?? '',
 arrangement.endDate ?? '',
 arrangement.createdAt,
 arrangement.updatedAt,
 ];
}

/**
 * The full CSV document: a UTF-8 byte-order mark (so Excel reads
 * non-ASCII text correctly when the downloaded file is opened directly),
 * then the stable header row plus one row per record, CRLF line endings,
 * and a trailing newline. The BOM precedes the headers — it is not part
 * of any header name. An empty record list yields the header row alone —
 * a valid, honest empty export.
 */
export function buildArrangementsCsv(arrangements: ApiArrangement[], names: Map<string, string>): string {
 const lines = [ARRANGEMENT_CSV_HEADERS.map(escapeCsvField).join(',')];
 for (const arrangement of arrangements) {
 lines.push(arrangementCsvRow(arrangement, names).map(escapeCsvField).join(','));
 }
 return '\uFEFF' + lines.join('\r\n') + '\r\n';
}

/** Filename identifying the register and the export date — no tenant data. */
export function arrangementsExportFilename(now: Date): string {
 const yyyy = now.getFullYear();
 const mm = String(now.getMonth() + 1).padStart(2, '0');
 const dd = String(now.getDate()).padStart(2, '0');
 return `arrangements-register-${yyyy}-${mm}-${dd}.csv`;
}
