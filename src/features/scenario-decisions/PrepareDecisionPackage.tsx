// src/features/scenario-decisions/PrepareDecisionPackage.tsx
import { useEffect, useState } from 'react';
import { Scale } from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { Input } from '../../shared/ui/forms';
import { showToast } from '../../shared/ui/toast';
import { ensureTenantContext } from '../../shared/api/session';
import type { ApiPreviewRequest } from '../simulator/api';
import { apiErrorMessage, createPackage } from './service';

/**
 * Prepare-decision entry point from a completed comparison (M3.18). Only the
 * scenario definitions are sent: the server recomputes the comparison and
 * captures the bounded historical snapshot from that recomputation, so the
 * snapshot reflects stored records at creation time and may differ from the
 * comparison on screen if records changed in between. Creating a package
 * changes no other record.
 */

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function PrepareDecisionPackage({
 scenarios,
 onPackageCreated,
}: {
 scenarios: ApiPreviewRequest[];
 onPackageCreated?: (packageId: string) => void;
}) {
 const [title, setTitle] = useState('');
 const [ownerUserId, setOwnerUserId] = useState('');
 const [reviewerUserId, setReviewerUserId] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 useEffect(() => {
 let cancelled = false;
 ensureTenantContext()
 .then(tenant => { if (!cancelled) setOwnerUserId(current => current || tenant.userId); })
 .catch(() => { /* owner stays blank; the form explains what is needed */ });
 return () => { cancelled = true; };
 }, []);

 const create = async () => {
 if (!title.trim()) {
 setError('Give the package a title.');
 return;
 }
 if (!UUID_PATTERN.test(ownerUserId.trim())) {
 setError('Owner must be a user ID (UUID) of an active tenant member.');
 return;
 }
 if (reviewerUserId.trim() && !UUID_PATTERN.test(reviewerUserId.trim())) {
 setError('Reviewer must be a user ID (UUID) of an active owner or admin, or blank.');
 return;
 }
 setBusy(true);
 setError(null);
 try {
 const detail = await createPackage({
 title: title.trim(),
 description: null,
 scenarios,
 ownerUserId: ownerUserId.trim(),
 reviewerUserId: reviewerUserId.trim() || null,
 });
 showToast('Decision package created as a draft.', 'success');
 onPackageCreated?.(detail.decisionPackage.id);
 } catch (createError) {
 setError(apiErrorMessage(createError));
 } finally {
 setBusy(false);
 }
 };

 return (
 <section aria-label="Prepare decision package" className="border border-border bg-surface rounded-md p-4 mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0 flex items-center gap-2">
 <Scale aria-hidden="true" size={16} strokeWidth={1.5} />
 Prepare decision package
 </h3>
 <p className="text-sm text-text-secondary mt-1">
 Document preparation, evidence, and independent review around this comparison.
 The server recomputes the comparison from these scenario definitions and captures
 a bounded historical snapshot; if records changed since this comparison ran, the
 snapshot reflects the newer records. Creating a package changes nothing else and
 approving it later authorizes no execution.
 </p>
 <div className="grid gap-4 md:grid-cols-3 mt-4">
 <label className="text-xs text-text-secondary">Package title
 <Input className="mt-1" value={title} onChange={e => setTitle(e.target.value)} placeholder="e.g. Cloud concentration preparation" /></label>
 <label className="text-xs text-text-secondary">Owner user ID (UUID)
 <Input className="mt-1" value={ownerUserId} onChange={e => setOwnerUserId(e.target.value)} /></label>
 <label className="text-xs text-text-secondary">Reviewer user ID (UUID, optional)
 <Input className="mt-1" value={reviewerUserId} onChange={e => setReviewerUserId(e.target.value)} placeholder="Blank = any independent manager" /></label>
 </div>
 {error && <p className="text-sm text-risk-critical mt-3" role="alert">{error}</p>}
 <Button
 type="button" variant="primary" size="sm" className="mt-4"
 disabled={busy} isLoading={busy}
 onClick={() => void create()}
 >
 Create draft package
 </Button>
 </section>
 );
}
