// src/features/ai/AIPlaygroundWorkspace.tsx
import { useState, useEffect } from 'react';
import { getNavParams, clearNavParams } from '../../shared/navigation';
import { DeepLinkBanner } from '../../shared/ui/DeepLinkBanner';
import { Eyebrow } from '../../shared/ui/core';
import { VendorBriefPanel } from './VendorBriefPanel';
import { AgentRunsPanel } from './AgentRunsPanel';

export function AIPlaygroundWorkspace() {
 const [deepLink, setDeepLink] = useState<string | null>(null);
 const [briefVendorId, setBriefVendorId] = useState<string | undefined>(undefined);
 useEffect(() => {
 const params = getNavParams();
 if (params.vendorName && typeof params.vendorName === 'string') {
 setDeepLink(params.vendorName as string);
 clearNavParams();
 }
 if (params.vendorId && typeof params.vendorId === 'string') {
 setBriefVendorId(params.vendorId as string);
 }
 }, []);

 return (
 <div className="space-y-6 max-w-5xl mx-auto pb-28 animate-in fade-in duration-300">
 <div className="flex flex-col sm:flex-row sm:items-end justify-between gap-4 border-b border-border pb-6">
 <div>
 <Eyebrow>Intelligence</Eyebrow>
 <h1 className="text-page-title flex items-center gap-3">AI Workbench</h1>
 <p className="text-xs text-text-tertiary mt-1">Every result here comes from a real AgentEngine run against your tenant's data. Nothing in this workspace is scripted or simulated.</p>
 {deepLink && (
 <div className="mt-3">
 <DeepLinkBanner
 label={`Vendor context = "${deepLink}"`}
 source="Vendors"
 onClear={() => setDeepLink(null)}
 />
 </div>
 )}
 </div>
 </div>

 <VendorBriefPanel initialVendorId={briefVendorId} />

 <AgentRunsPanel />
 </div>
 );
}
