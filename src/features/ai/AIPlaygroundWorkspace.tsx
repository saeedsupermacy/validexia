// src/features/ai/AIPlaygroundWorkspace.tsx
import { useState, useEffect } from 'react';
import { getNavParams, clearNavParams } from '../../shared/navigation';
import { DeepLinkBanner } from '../../shared/ui/DeepLinkBanner';
import { PageHeader } from '../../shared/ui/ledger';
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
 <div className="space-y-6 pb-28">
 <PageHeader
 reference="Intelligence"
 title="AI Workbench"
 description="Every result here comes from a real AgentEngine run against your tenant's data. Nothing in this workspace is scripted or simulated."
 />
 {deepLink && (
 <DeepLinkBanner
 label={`Vendor context = "${deepLink}"`}
 source="Vendors"
 onClear={() => setDeepLink(null)}
 />
 )}

 <VendorBriefPanel initialVendorId={briefVendorId} />

 <AgentRunsPanel />
 </div>
 );
}
