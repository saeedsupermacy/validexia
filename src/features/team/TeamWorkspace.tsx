// src/features/team/TeamWorkspace.tsx
import { useState, useEffect, useRef } from 'react';
import {
 Users, Shield, Mail, UserPlus, ArrowRight, X, ShieldCheck, Search,
 UserCheck, UserX, RefreshCw, KeyRound
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetadataList, PageHeader, StatusChip } from '../../shared/ui/ledger';
import { NetworkErrorBanner, PermissionErrorModal, ExpiredSessionModal } from '../../shared/ui/ErrorStates';
import { getNavParams, clearNavParams } from '../../shared/navigation';
import { Dialog } from '../../shared/ui/Dialog';

export type UserRole = 'Admin' | 'Analyst' | 'Viewer' | 'Custom';
export type UserStatus = 'Active' | 'Pending Invitation' | 'Suspended';

export interface TeamMember {
 id: string;
 name: string;
 email: string;
 role: UserRole;
 customRoleName?: string;
 status: UserStatus;
 lastActivity: string;
}

export interface RoleDefinition {
 name: UserRole;
 description: string;
 userCount: number;
 permissions: string[];
 isCustom?: boolean;
}

const DEV_TEAM_MEMBERS: TeamMember[] = [
 {
 id: 'usr_01',
 name: 'Sarah Jenkins',
 email: 'sarah.jenkins@validexia.io',
 role: 'Admin',
 status: 'Active',
 lastActivity: '2 mins ago',
 },
 {
 id: 'usr_02',
 name: 'Marcus Chen',
 email: 'marcus.chen@validexia.io',
 role: 'Analyst',
 status: 'Active',
 lastActivity: '1 hour ago',
 },
 {
 id: 'usr_03',
 name: 'Alex Rivera',
 email: 'alex.rivera@validexia.io',
 role: 'Analyst',
 status: 'Active',
 lastActivity: '3 hours ago',
 },
 {
 id: 'usr_04',
 name: 'Elena Rostova',
 email: 'elena.rostova@validexia.io',
 role: 'Viewer',
 status: 'Active',
 lastActivity: '2 days ago',
 },
 {
 id: 'usr_05',
 name: 'David Kim',
 email: 'david.kim@validexia.io',
 role: 'Custom',
 customRoleName: 'External Auditor',
 status: 'Pending Invitation',
 lastActivity: 'Never (Invited today)',
 }
];

const ROLES_DEFINITIONS: RoleDefinition[] = [
 {
 name: 'Admin',
 description: 'Full administrative control over tenant settings, integrations, user provisioning, and destructive overrides.',
 userCount: 1,
 permissions: ['tenant:write', 'users:manage', 'integrations:write', 'decisions:override', 'audit:read']
 },
 {
 name: 'Analyst',
 description: 'Core operational role for reviewing vendor assessments, ingesting evidence artifacts, and managing remediation items.',
 userCount: 2,
 permissions: ['vendors:write', 'evidence:upload', 'remediation:manage', 'assessments:review', 'audit:read']
 },
 {
 name: 'Viewer',
 description: 'Read-only access to risk dashboards, evidence repositories, and verified decision ledgers for executive stakeholders.',
 userCount: 1,
 permissions: ['vendors:read', 'evidence:read', 'reports:generate', 'audit:read']
 },
 {
 name: 'Custom',
 description: 'Configurable role templates (e.g., External Auditor, Legal Counsel) scoped to specific read or compliance sub-ledgers.',
 userCount: 1,
 permissions: ['audit:read', 'reports:generate', 'evidence:read (scoped)'],
 isCustom: true
 }
];

export function TeamWorkspace() {
 const [activeTab, setActiveTab] = useState<'users' | 'roles'>('users');
 const [searchQuery, setSearchQuery] = useState('');
 const [members, setMembers] = useState<TeamMember[]>(DEV_TEAM_MEMBERS);
 const [selectedUser, setSelectedUser] = useState<TeamMember | null>(null);
 const [isInviteModalOpen, setIsInviteModalOpen] = useState(false);

 // Deep link: pre-fill search when arriving from another tab
 useEffect(() => {
 const params = getNavParams();
 const q = params.search;
 if (q && typeof q === 'string') {
 setSearchQuery(q);
 setActiveTab('users');
 }
 if (q) clearNavParams();
 }, []);
 const [selectedRole, setSelectedRole] = useState<string>('Analyst');
 const [customRoleInput, setCustomRoleInput] = useState('');
 const [inviteEmail, setInviteEmail] = useState('');
 const [, setIsAnimating] = useState(false);

 // Error simulation states
 const [hasNetworkError, setHasNetworkError] = useState(false);
 const [showPermissionModal, setShowPermissionModal] = useState(false);
 const [showSessionExpired, setShowSessionExpired] = useState(false);

 // Refs for Focus Management & Trapping
 const modalRef = useRef<HTMLDivElement>(null);
 const inviteButtonRef = useRef<HTMLButtonElement>(null);

 // Focus Trapping and Escape Key Handler for Modal
 useEffect(() => {
 const handleKeyDown = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 if (isInviteModalOpen) {
 setIsInviteModalOpen(false);
 inviteButtonRef.current?.focus();
 }
 if (selectedUser) setSelectedUser(null);
 if (hasNetworkError) setHasNetworkError(false);
 if (showPermissionModal) setShowPermissionModal(false);
 if (showSessionExpired) setShowSessionExpired(false);
 }
 };
 document.addEventListener('keydown', handleKeyDown);
 return () => document.removeEventListener('keydown', handleKeyDown);
 }, [isInviteModalOpen, selectedUser, hasNetworkError, showPermissionModal, showSessionExpired]);

 useEffect(() => {
 if (isInviteModalOpen) {
 requestAnimationFrame(() => setIsAnimating(true));

 const handleModalTab = (e: KeyboardEvent) => {
 if (e.key === 'Tab' && modalRef.current) {
 const focusableElements = modalRef.current.querySelectorAll(
 'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])'
 );
 const firstElement = focusableElements[0] as HTMLElement;
 const lastElement = focusableElements[focusableElements.length - 1] as HTMLElement;

 if (e.shiftKey) {
 if (document.activeElement === firstElement) {
 lastElement?.focus();
 e.preventDefault();
 }
 } else {
 if (document.activeElement === lastElement) {
 firstElement?.focus();
 e.preventDefault();
 }
 }
 }
 };

 document.addEventListener('keydown', handleModalTab);
 return () => document.removeEventListener('keydown', handleModalTab);
 } else {
 setIsAnimating(false);
 }
 }, [isInviteModalOpen]);

 const filteredMembers = members.filter(user => 
 user.name.toLowerCase().includes(searchQuery.toLowerCase()) ||
 user.email.toLowerCase().includes(searchQuery.toLowerCase()) ||
 user.role.toLowerCase().includes(searchQuery.toLowerCase())
 );

 const updateMember = (id: string, patch: Partial<TeamMember>) => {
 setMembers(prev => prev.map(m => m.id === id ? { ...m, ...patch } : m));
 setSelectedUser(prev => prev && prev.id === id ? { ...prev, ...patch } : prev);
 };

 const selectedUserScopes = selectedUser
 ? ROLES_DEFINITIONS.find(r => r.name === selectedUser.role)?.permissions ?? []
 : [];

 const getStatusChip = (status: UserStatus) => {
 switch (status) {
 case 'Active': return <StatusChip tone="low" label="Active" />;
 case 'Pending Invitation': return <StatusChip tone="moderate" label="Pending" />;
 case 'Suspended': return <StatusChip tone="critical" label="Suspended" />;
 }
 };

 const getRoleChip = (role: UserRole, customName?: string) => {
 const tones: Record<UserRole, 'info' | 'neutral' | 'moderate'> = {
 'Admin': 'info',
 'Analyst': 'info',
 'Viewer': 'neutral',
 'Custom': 'moderate',
 };
 return <StatusChip tone={tones[role]} label={role === 'Custom' && customName ? customName : role} />;
 };

 return (
 <div className="space-y-6 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Team workspace loaded. {filteredMembers.length} team members match your query.
 </div>

 {hasNetworkError && <NetworkErrorBanner onRetry={() => setHasNetworkError(false)} />}
 {showPermissionModal && <PermissionErrorModal onClose={() => setShowPermissionModal(false)} />}
 {showSessionExpired && <ExpiredSessionModal onReauth={() => setShowSessionExpired(false)} />}

 <PageHeader
 title="Team & Access Control"
 description="Manage user provisioning, roles, and backend-enforced security permissions."
 actions={(
 <Button
 type="button"
 ref={inviteButtonRef}
 variant="primary"
 onClick={() => setIsInviteModalOpen(true)}
 className="gap-2"
 >
 <UserPlus aria-hidden="true" size={16} strokeWidth={1.5} /> Invite Team Member
 </Button>
 )}
 />

 {/* Sub-navigation Tabs */}
 <div className="flex items-center gap-2 border-b border-border pb-3" role="tablist" aria-label="Team views">
 <button
 type="button"
 role="tab"
 aria-selected={activeTab === 'users'}
 aria-controls="users-panel"
 id="users-tab"
 onClick={() => setActiveTab('users')}
 className={`flex items-center gap-2 px-3 py-1.5 rounded-md border text-sm font-medium transition-colors focus:outline-none focus:ring-2 focus:ring-info ${
 activeTab === 'users'
 ? 'bg-interactive text-text-primary border-border-strong'
 : 'border-transparent text-text-secondary hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 <Users aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-secondary" />
 <span>Users ({members.length})</span>
 </button>

 <button
 type="button"
 role="tab"
 aria-selected={activeTab === 'roles'}
 aria-controls="roles-panel"
 id="roles-tab"
 onClick={() => setActiveTab('roles')}
 className={`flex items-center gap-2 px-3 py-1.5 rounded-md border text-sm font-medium transition-colors focus:outline-none focus:ring-2 focus:ring-info ${
 activeTab === 'roles'
 ? 'bg-interactive text-text-primary border-border-strong'
 : 'border-transparent text-text-secondary hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 <Shield aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-secondary" />
 <span>Roles & Permissions Matrix</span>
 </button>
 </div>

 {/* Users Tab View */}
 {activeTab === 'users' && (
 <div id="users-panel" role="tabpanel" aria-labelledby="users-tab">
 <FilterBar
 chips={searchQuery ? [{ label: `Search: ${searchQuery}`, onRemove: () => setSearchQuery('') }] : []}
 onClearAll={() => setSearchQuery('')}
 >
 <div className="relative flex-1 max-w-md">
 <label htmlFor="teamSearchInput" className="sr-only">Search team members</label>
 <Search aria-hidden="true" size={16} strokeWidth={1.5} className="absolute left-3 top-1/2 -translate-y-1/2 text-text-tertiary" />
 <input
 id="teamSearchInput"
 type="search"
 value={searchQuery}
 onChange={(e) => setSearchQuery(e.target.value)}
 placeholder="Search by name, email, or role..."
 className="w-full bg-surface border border-border rounded-md pl-9 pr-4 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 <span className="text-xs text-text-tertiary font-mono ml-auto">Backend RBAC Enforced</span>
 </FilterBar>

 <DataTable
 caption="List of team members, roles, and statuses"
 rows={filteredMembers}
 rowKey={user => user.id}
 onRowClick={user => setSelectedUser(user)}
 rowLabel={user => `Configure permissions for ${user.name}`}
 columns={[
 {
 key: 'user', header: 'User & Email',
 render: user => (
 <>
 <div className="font-medium text-text-primary">{user.name}</div>
 <div className="text-xs font-mono text-text-tertiary mt-0.5 flex items-center gap-1">
 <Mail aria-hidden="true" size={16} strokeWidth={1.5} /> <span>{user.email}</span>
 </div>
 </>
 ),
 },
 { key: 'role', header: 'Role', render: user => getRoleChip(user.role, user.customRoleName) },
 { key: 'status', header: 'Status', render: user => getStatusChip(user.status) },
 {
 key: 'activity', header: 'Last Activity',
 render: user => <span className="font-mono text-xs text-text-secondary">{user.lastActivity}</span>,
 },
 {
 key: 'manage', header: 'Manage',
 render: user => (
 <button
 type="button"
 onClick={(e) => { e.stopPropagation(); setSelectedUser(user); }}
 aria-label={`Configure permissions for ${user.name}`}
 className="inline-flex items-center gap-1 px-2.5 py-1 text-sm font-medium text-text-secondary bg-base hover:bg-surface-hover border border-border rounded-md transition-colors focus:ring-2 focus:ring-info focus:outline-none"
 >
 Configure <ArrowRight aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 ),
 },
 ]}
 />
 </div>
 )}

 {/* Roles & Permissions Tab View */}
 {activeTab === 'roles' && (
 <div id="roles-panel" role="tabpanel" aria-labelledby="roles-tab">
 <DataTable
 caption="Roles and permissions matrix"
 rows={ROLES_DEFINITIONS}
 rowKey={role => role.name}
 columns={[
 {
 key: 'role', header: 'Role',
 render: role => (
 <div className="flex items-center gap-2">
 <ShieldCheck aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-secondary shrink-0" />
 <span className="font-medium text-text-primary">{role.name}</span>
 {role.isCustom && <StatusChip tone="moderate" label="Future Custom Role" />}
 </div>
 ),
 },
 {
 key: 'users', header: 'Active users assigned', numeric: true,
 render: role => <span className="font-mono text-xs">{role.userCount}</span>,
 },
 {
 key: 'description', header: 'Description',
 render: role => (
 <>
 <span className="text-text-secondary">{role.description}</span>
 <p className="text-xs font-mono text-text-tertiary mt-1 m-0">Server-Side Authorization Validated</p>
 </>
 ),
 },
 {
 key: 'scopes', header: 'Enforced Backend Scopes',
 render: role => (
 <div className="flex flex-wrap gap-1.5" aria-label={`Scopes for ${role.name}`}>
 {role.permissions.map((perm, idx) => (
 <span key={idx} className="font-mono text-xs px-2 py-0.5 bg-base border border-border rounded-sm text-text-primary">
 {perm}
 </span>
 ))}
 </div>
 ),
 },
 ]}
 />
 </div>
 )}

 {/* Accessible Invite Modal with Focus Trap */}
 <Dialog open={isInviteModalOpen} onClose={() => { setIsInviteModalOpen(false); inviteButtonRef.current?.focus(); }} title="Invite Team Member" maxWidth="max-w-md">
 <div className="p-6 space-y-6">
 <div className="flex items-start justify-between border-b border-border pb-4">
 <div>
 <h2 id="invite-modal-title" className="text-base font-semibold text-text-primary m-0">Invite Team Member</h2>
 <p id="invite-modal-desc" className="text-xs text-text-tertiary mt-0.5 m-0">Invite a teammate to this demo workspace. Demo: no email is sent.</p>
 </div>
 <button 
 type="button"
 onClick={() => {
 setIsInviteModalOpen(false);
 inviteButtonRef.current?.focus();
 }} 
 aria-label="Close invite modal"
 className="p-1.5 rounded-md hover:bg-surface-hover text-text-tertiary hover:text-text-primary transition-colors focus:outline-none focus:ring-2 focus:ring-info"
 >
 <X aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 </div>

 <div className="space-y-4 text-xs">
 <div className="space-y-1.5">
 <label htmlFor="inviteEmailInput" className="text-xs font-medium text-text-secondary block">Email Address</label>
 <input 
 id="inviteEmailInput"
 type="email" 
 placeholder="colleague@enterprise.com"
 value={inviteEmail}
 onChange={(e) => setInviteEmail(e.target.value)}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>

 <div className="space-y-1.5">
 <label htmlFor="inviteRoleSelect" className="text-xs font-medium text-text-secondary block">Assigned Role</label>
 <select 
 id="inviteRoleSelect"
 value={selectedRole}
 onChange={(e) => setSelectedRole(e.target.value)}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option value="Analyst">Analyst (Core Operations)</option>
 <option value="Admin">Admin (Tenant Management)</option>
 <option value="Viewer">Viewer (Read-Only Executive)</option>
 <option value="Custom">Custom Role (Type Custom Name)</option>
 </select>
 </div>

 {selectedRole === 'Custom' && (
 <div className="space-y-1.5 animate-in fade-in duration-200">
 <label htmlFor="customRoleNameInput" className="text-xs font-medium text-text-secondary block">Custom Role Name</label>
 <input 
 id="customRoleNameInput"
 type="text" 
 value={customRoleInput}
 onChange={(e) => setCustomRoleInput(e.target.value)}
 placeholder="e.g. External Auditor, Legal Counsel" 
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 )}

 <div className="p-3 border border-border rounded-md text-text-secondary text-sm leading-relaxed">
 <strong>Demo note:</strong> no email is sent. Invited members appear in the list with "Pending Invitation" status. Roles are illustrative only.
 </div>
 </div>

 <div className="flex items-center justify-between pt-4 border-t border-border">
 <Button 
 type="button"
 variant="secondary" 
 size="sm" 
 onClick={() => {
 setIsInviteModalOpen(false);
 inviteButtonRef.current?.focus();
 }}
 >
 Cancel
 </Button>
 <Button 
 type="button"
 variant="primary" 
 size="sm" 
 onClick={() => {
 if (inviteEmail.trim()) {
 const newMember: TeamMember = {
 id: `tm-${Date.now()}`,
 name: inviteEmail.split('@')[0],
 email: inviteEmail.trim(),
 role: selectedRole as UserRole,
 customRoleName: selectedRole === 'Custom' && customRoleInput.trim() ? customRoleInput.trim() : undefined,
 status: 'Pending Invitation',
 lastActivity: 'Invited just now',
 };
 setMembers(prev => [...prev, newMember]);
 setInviteEmail('');
 setCustomRoleInput('');
 }
 setIsInviteModalOpen(false);
 inviteButtonRef.current?.focus();
 }}
 disabled={!inviteEmail.trim()}
 >
 Send Invitation
 </Button>
 </div>
 </div>
 </Dialog>

 <DetailDrawer
 open={selectedUser !== null}
 title={selectedUser?.name ?? ''}
 reference={selectedUser?.email}
 onClose={() => setSelectedUser(null)}
 >
 {selectedUser && (
 <div className="space-y-5">
 <div className="flex items-center gap-3">
 <div className="w-10 h-10 rounded-full bg-interactive border border-border text-text-secondary flex items-center justify-center text-sm font-semibold shrink-0" aria-hidden="true">
 {selectedUser.name.split(' ').map(n => n[0]).join('')}
 </div>
 <div className="flex items-center gap-2">
 {getRoleChip(selectedUser.role, selectedUser.customRoleName)}
 {getStatusChip(selectedUser.status)}
 </div>
 </div>

 <MetadataList items={[
 { term: 'Last Activity', value: <span className="font-mono text-xs">{selectedUser.lastActivity}</span> },
 { term: 'Mode', value: (
 <span className="inline-flex items-center gap-1.5">
 <ShieldCheck aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-warning" />
 Demo (client-side)
 </span>
 ) },
 ]} />

 <div className="space-y-2.5">
 <span className="text-xs font-medium text-text-secondary flex items-center gap-1.5">
 <KeyRound aria-hidden="true" size={16} strokeWidth={1.5} /> Enforced Permission Scopes
 </span>
 <div className="flex flex-wrap gap-1.5">
 {selectedUserScopes.map((perm, idx) => (
 <span key={idx} className="font-mono text-xs px-2 py-0.5 bg-base border border-border rounded-sm text-text-primary">
 {perm}
 </span>
 ))}
 </div>
 </div>

 <div className="space-y-2">
 <label htmlFor="drawerRoleSelect" className="text-xs font-medium text-text-secondary block">Assigned Role</label>
 <select
 id="drawerRoleSelect"
 value={selectedUser.role}
 onChange={(e) => updateMember(selectedUser.id, { role: e.target.value as UserRole })}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option value="Admin">Admin (Tenant Management)</option>
 <option value="Analyst">Analyst (Core Operations)</option>
 <option value="Viewer">Viewer (Read-Only Executive)</option>
 <option value="Custom">Custom Role</option>
 </select>
 </div>

 <div className="border-t border-border pt-4 flex items-center gap-2.5">
 {selectedUser.status === 'Suspended' ? (
 <Button
 type="button"
 variant="primary"
 size="sm"
 onClick={() => updateMember(selectedUser.id, { status: 'Active' })}
 className="flex-1 gap-1.5"
 >
 <UserCheck aria-hidden="true" size={16} strokeWidth={1.5} /> Reactivate User
 </Button>
 ) : (
 <Button
 type="button"
 variant="secondary"
 size="sm"
 onClick={() => updateMember(selectedUser.id, { status: 'Suspended' })}
 className="flex-1 gap-1.5 text-risk-critical hover:bg-risk-critical/10"
 >
 <UserX aria-hidden="true" size={16} strokeWidth={1.5} /> Suspend Access
 </Button>
 )}
 {selectedUser.status === 'Pending Invitation' && (
 <Button
 type="button"
 variant="secondary"
 size="sm"
 onClick={() => updateMember(selectedUser.id, { status: 'Active', lastActivity: 'Just now (invitation accepted)' })}
 className="flex-1 gap-1.5"
 >
 <RefreshCw aria-hidden="true" size={16} strokeWidth={1.5} /> Resend Invitation
 </Button>
 )}
 </div>
 </div>
 )}
 </DetailDrawer>

 </div>
 );
}
