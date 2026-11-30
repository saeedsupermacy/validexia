// src/features/ai/briefParsing.ts
import type { AgentRun } from './agentsApi';

/**
 * Parsing of Vendor Intelligence Brief results out of agent runs, shared by
 * the Workbench brief panel and the vendor record's brief history. A run's
 * `result` is only a task-count summary; the brief itself is the final
 * task's `output` — a provenance envelope ({schemaVersion, agentKey,
 * vendorId, inputHash, model, brief}) whose `brief` member is the brief.
 * Anything that is not brief-shaped parses to null and must be shown raw,
 * never rendered as a brief.
 */

export interface BriefFact { text: string; source?: string }

export interface ParsedBrief {
 summary?: string;
 keyFacts: BriefFact[];
 dataGaps: string[];
 questionsForVendor: string[];
 abstained: boolean;
 abstentionReason?: string;
}

function asStringList(value: unknown): string[] {
 if (!Array.isArray(value)) return [];
 return value.filter((v): v is string => typeof v === 'string' && v.trim().length > 0);
}

function parseFact(value: unknown): BriefFact | null {
 if (typeof value === 'string') {
 const trimmed = value.trim();
 if (!trimmed) return null;
 // The backend encodes each keyFact as a JSON object string
 // ({"fact", "source_kind", "source", "value"}); unwrap it when present.
 if (trimmed.startsWith('{')) {
 try {
 return parseFact(JSON.parse(trimmed));
 } catch {
 /* not JSON — fall through and treat as plain text */
 }
 }
 return { text: trimmed };
 }
 if (value && typeof value === 'object') {
 const o = value as Record<string, unknown>;
 const text = [o.fact, o.text, o.value, o.statement].find(v => typeof v === 'string' && v.trim());
 if (!text) return null;
 const source = [o.source, o.sourceField, o.field, o.source_field].find(v => typeof v === 'string' && v.trim());
 return { text: text as string, source: source as string | undefined };
 }
 return null;
}

/** Parse a brief-shaped object; returns null when it is not brief-shaped. */
export function parseBriefObject(parsed: unknown): ParsedBrief | null {
 if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
 const o = parsed as Record<string, unknown>;
 const keyFacts = Array.isArray(o.keyFacts)
 ? o.keyFacts.map(parseFact).filter((f): f is BriefFact => f !== null)
 : [];
 // A brief-shaped object must carry at least one brief signal; any other
 // JSON object is not a brief and falls through to the raw-result warning.
 if (
 !(typeof o.summary === 'string' && o.summary.trim()) &&
 o.abstained !== true &&
 keyFacts.length === 0
 ) {
 return null;
 }
 return {
 summary: typeof o.summary === 'string' ? o.summary : undefined,
 keyFacts,
 dataGaps: asStringList(o.dataGaps),
 questionsForVendor: asStringList(o.questionsForVendor),
 abstained: o.abstained === true,
 abstentionReason: typeof o.abstentionReason === 'string' ? o.abstentionReason : undefined,
 };
}

/**
 * Extract the brief from a finished run. Returns the parsed brief plus the
 * raw string to show when the output is not brief-shaped.
 */
export function briefFromRun(run: AgentRun): { brief: ParsedBrief | null; raw: string | null } {
 const candidates = [...run.tasks]
 .filter(t => t.output)
 .sort((a, b) => a.seq - b.seq);
 const briefTask =
 candidates.filter(t => t.toolKey === 'vendor.intelligence.brief').pop() ??
 candidates.pop();
 const raw = briefTask?.output ?? run.result;
 if (!raw) return { brief: null, raw: null };
 let parsed: unknown;
 try { parsed = JSON.parse(raw); } catch { return { brief: null, raw }; }
 if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
 const envelope = parsed as Record<string, unknown>;
 if (envelope.brief && typeof envelope.brief === 'object') {
 return { brief: parseBriefObject(envelope.brief), raw };
 }
 }
 return { brief: parseBriefObject(parsed), raw };
}
