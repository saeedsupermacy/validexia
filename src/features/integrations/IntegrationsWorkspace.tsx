// src/features/integrations/IntegrationsWorkspace.tsx
import { useState, useEffect } from 'react';
import {
 Shield, Lock, Cpu, Database, FileText, MessageSquare, Ticket, ShoppingBag, ArrowRight
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetadataList, PageHeader, StatusChip } from '../../shared/ui/ledger';
import { NetworkErrorBanner, PermissionErrorModal, ExpiredSessionModal } from '../../shared/ui/ErrorStates';

export type IntegrationCategory = 
 | 'Identity' 
 | 'Procurement' 
 | 'Ticketing' 
 | 'Communication' 
 | 'Security' 
 | 'GRC' 
 | 'Contracts' 
 | 'Data sources';

export type ConnectionStatus = 'Connected' | 'Not connected' | 'Needs attention' | 'Configuration';

export interface IntegrationCard {
 id: string;
 name: string;
 category: IntegrationCategory;
 description: string;
 status: ConnectionStatus;
 lastSync?: string;
 authType: string;
 backendSupported: boolean;
}

const DEV_INTEGRATIONS: IntegrationCard[] = [
 {
 id: 'int-okta',
 name: 'Okta Enterprise SSO & IAM',
 category: 'Identity',
 description: 'Sync administrative accounts, enforce MFA standards, and audit Single Sign-On session tokens.',
 status: 'Connected',
 lastSync: '10 mins ago',
 authType: 'OAuth 2.0 / SCIM',
 backendSupported: true
 },
 {
 id: 'int-azure',
 name: 'Azure Active Directory (Entra ID)',
 category: 'Identity',
 description: 'Import user groups and verify employee identity token lifecycles.',
 status: 'Needs attention',
 lastSync: '3 hours ago (Token Expiring)',
 authType: 'Microsoft Graph API',
 backendSupported: true
 },
 {
 id: 'int-lever',
 name: 'Lever & Workday Procurement',
 category: 'Procurement',
 description: 'Automatically onboard vendor contracts and flag unauthorized software purchases.',
 status: 'Not connected',
 authType: 'REST API Key',
 backendSupported: false
 },
 {
 id: 'int-jira',
 name: 'Jira Cloud & Service Management',
 category: 'Ticketing',
 description: 'Automatically create and track Remediation Tickets (CAPs) linked to security findings.',
 status: 'Connected',
 lastSync: '2 mins ago',
 authType: 'Atlassian Webhooks',
 backendSupported: true
 },
 {
 id: 'int-slack',
 name: 'Slack Enterprise Grid',
 category: 'Communication',
 description: 'Broadcast risk events, telemetry threshold breaches, and urgent remediation pings to channel leads.',
 status: 'Connected',
 lastSync: 'Just now',
 authType: 'Bot Token / Webhooks',
 backendSupported: true
 },
 {
 id: 'int-crowdstrike',
 name: 'CrowdStrike Falcon Endpoint Security',
 category: 'Security',
 description: 'Ingest endpoint threat telemetry and vendor host anomaly feeds.',
 status: 'Not connected',
 authType: 'OAuth 2.0 API Client',
 backendSupported: false
 },
 {
 id: 'int-archer',
 name: 'RSA Archer GRC',
 category: 'GRC',
 description: 'Sync enterprise control frameworks, audit checklists, and risk registers.',
 status: 'Needs attention',
 lastSync: '2 days ago (Sync Failure)',
 authType: 'SOAP / REST XML',
 backendSupported: false
 },
 {
 id: 'int-ironclad',
 name: 'Ironclad CLM Contracts',
 category: 'Contracts',
 description: 'Extract data privacy clauses, liability caps, and termination conditions from vendor MSAs.',
 status: 'Not connected',
 authType: 'Bearer Token',
 backendSupported: false
 },
 {
 id: 'int-snowflake',
 name: 'Snowflake Enterprise Data Warehouse',
 category: 'Data sources',
 description: 'Stream raw audit logs, transaction summaries, and compliance datasets into the intelligence engine.',
 status: 'Connected',
 lastSync: '1 hour ago',
 authType: 'Key-Pair JWT Authentication',
 backendSupported: true
 }
];

export function IntegrationsWorkspace() {
 const [selectedCategory, setSelectedCategory] = useState<string>('All');
 const [selectedIntegration, setSelectedIntegration] = useState<IntegrationCard | null>(null);

 // Error simulation states
 const [hasNetworkError, setHasNetworkError] = useState(false);
 const [showPermissionModal, setShowPermissionModal] = useState(false);
 const [showSessionExpired, setShowSessionExpired] = useState(false);

 useEffect(() => {
 const handleKeyDown = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 if (selectedIntegration) setSelectedIntegration(null);
 if (hasNetworkError) setHasNetworkError(false);
 if (showPermissionModal) setShowPermissionModal(false);
 if (showSessionExpired) setShowSessionExpired(false);
 }
 };
 document.addEventListener('keydown', handleKeyDown);
 return () => document.removeEventListener('keydown', handleKeyDown);
 }, [selectedIntegration, hasNetworkError, showPermissionModal, showSessionExpired]);

 const filteredIntegrations = DEV_INTEGRATIONS.filter(item => {
 if (selectedCategory === 'All') return true;
 return item.category === selectedCategory;
 });

 const getStatusChip = (status: ConnectionStatus) => {
 switch (status) {
 case 'Connected': return <StatusChip tone="low" label="Connected" />;
 case 'Needs attention': return <StatusChip tone="moderate" label="Needs attention" />;
 case 'Not connected': return <StatusChip tone="neutral" label="Not connected" />;
 case 'Configuration': return <StatusChip tone="info" label="Configuration" />;
 }
 };

 const getCategoryIcon = (category: IntegrationCategory) => {
 const cls = 'text-text-secondary shrink-0';
 switch (category) {
 case 'Identity': return <Lock aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Procurement': return <ShoppingBag aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Ticketing': return <Ticket aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Communication': return <MessageSquare aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Security': return <Shield aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'GRC': return <Cpu aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Contracts': return <FileText aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 case 'Data sources': return <Database aria-hidden="true" size={16} strokeWidth={1.5} className={cls} />;
 }
 };

 return (
 <div className="space-y-6 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Enterprise integrations workspace loaded. {filteredIntegrations.length} connectors match category filter {selectedCategory}.
 </div>

 {hasNetworkError && <NetworkErrorBanner onRetry={() => setHasNetworkError(false)} />}
 {showPermissionModal && <PermissionErrorModal onClose={() => setShowPermissionModal(false)} />}
 {showSessionExpired && <ExpiredSessionModal onReauth={() => setShowSessionExpired(false)} />}

 <PageHeader
 title="Enterprise Integrations Hub"
 description="Manage connectors across identity providers, ticketing systems, GRC repositories, and data sources."
 />

 <FilterBar
 chips={selectedCategory !== 'All' ? [{ label: `Category: ${selectedCategory}`, onRemove: () => setSelectedCategory('All') }] : []}
 onClearAll={() => setSelectedCategory('All')}
 >
 <div className="flex items-center gap-2 overflow-x-auto py-1" role="group" aria-label="Integration Category Filters">
 {['All', 'Identity', 'Procurement', 'Ticketing', 'Communication', 'Security', 'GRC', 'Contracts', 'Data sources'].map(cat => (
 <button
 key={cat}
 type="button"
 onClick={() => setSelectedCategory(cat)}
 aria-pressed={selectedCategory === cat}
 className={`px-3 py-1.5 rounded-md border text-sm font-medium whitespace-nowrap transition-colors focus:outline-none focus:ring-2 focus:ring-info ${
 selectedCategory === cat
 ? 'bg-interactive text-text-primary border-border-strong'
 : 'bg-surface border-border text-text-secondary hover:bg-surface-hover'
 }`}
 >
 {cat}
 </button>
 ))}
 </div>
 </FilterBar>

 <DataTable
 caption="Enterprise integrations"
 rows={filteredIntegrations}
 rowKey={integration => integration.id}
 onRowClick={integration => setSelectedIntegration(integration)}
 rowLabel={integration => `Configure integration ${integration.name}`}
 columns={[
 {
 key: 'integration', header: 'Integration',
 render: integration => (
 <div className="flex items-center gap-2.5">
 {getCategoryIcon(integration.category)}
 <div>
 <span className="font-medium text-text-primary">{integration.name}</span>
 <p className="text-xs text-text-tertiary m-0">{integration.category}</p>
 </div>
 </div>
 ),
 },
 {
 key: 'description', header: 'Description',
 render: integration => <span className="text-text-secondary">{integration.description}</span>,
 },
 {
 key: 'status', header: 'Status',
 render: integration => getStatusChip(integration.status),
 },
 {
 key: 'auth', header: 'Auth Type',
 render: integration => <span className="font-mono text-xs text-text-primary">{integration.authType}</span>,
 },
 {
 key: 'sync', header: 'Last Sync',
 render: integration => <span className="font-mono text-xs text-text-secondary">{integration.lastSync ?? '—'}</span>,
 },
 {
 key: 'backend', header: 'Backend',
 render: integration => (
 <span className="text-xs font-mono text-text-tertiary">
 {integration.backendSupported ? 'Live API Ready' : 'Dev Placeholder'}
 </span>
 ),
 },
 {
 key: 'action', header: 'Actions',
 render: integration => (
 <button
 type="button"
 onClick={(e) => { e.stopPropagation(); setSelectedIntegration(integration); }}
 aria-label={`Configure integration ${integration.name}`}
 className="inline-flex items-center gap-1 text-sm font-medium text-accent hover:underline focus:outline-none focus:ring-2 focus:ring-info rounded-md px-1"
 >
 Configure <ArrowRight aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 ),
 },
 ]}
 />

 <DetailDrawer
 open={selectedIntegration !== null}
 title={selectedIntegration?.name ?? ''}
 reference={selectedIntegration ? `${selectedIntegration.category} Connector` : undefined}
 onClose={() => setSelectedIntegration(null)}
 >
 {selectedIntegration && (
 <div className="space-y-4 text-sm">
 <div className="flex items-center gap-2.5">
 {getCategoryIcon(selectedIntegration.category)}
 <p className="text-text-secondary leading-relaxed m-0">{selectedIntegration.description}</p>
 </div>

 <MetadataList items={[
 { term: 'Connection State', value: getStatusChip(selectedIntegration.status) },
 { term: 'Sign-in method', value: <span className="font-mono text-xs font-medium">{selectedIntegration.authType}</span> },
 { term: 'Status', value: (
 <span className={selectedIntegration.backendSupported ? 'text-status-success font-medium' : 'text-status-warning font-medium'}>
 {selectedIntegration.backendSupported ? 'Simulated' : 'Development Placeholder'}
 </span>
 ) },
 ]} />

 {!selectedIntegration.backendSupported && (
 <div className="p-3 border border-status-warning rounded-md text-text-secondary text-sm">
 <strong>Note:</strong> This connector is currently a development placeholder. Live ingestion endpoints for this service are not yet active in the current backend release.
 </div>
 )}

 <div className="space-y-1.5 pt-2">
 <label htmlFor="integrationWebhookInput" className="text-xs font-medium text-text-secondary block">API Endpoint / Webhook URL</label>
 <input
 id="integrationWebhookInput"
 type="text"
 readOnly
 value={`https://api.validexia.io/v1/integrations/${selectedIntegration.id}/webhook`}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm font-mono text-text-secondary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>

 <div className="flex items-center justify-between pt-4 border-t border-border">
 <Button type="button" variant="secondary" size="sm" onClick={() => setSelectedIntegration(null)}>
 Cancel
 </Button>
 <Button type="button" variant="primary" size="sm" onClick={() => { setSelectedIntegration(null); }}>
 Save Configuration
 </Button>
 </div>
 </div>
 )}
 </DetailDrawer>

 </div>
 );
}
