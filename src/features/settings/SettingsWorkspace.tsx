// src/features/settings/SettingsWorkspace.tsx
import React, { useState, useEffect } from 'react';
import { 
 Building2, Sliders, FileText, Bell, ShieldAlert, Blocks, 
 Database, Palette, CheckCircle2, AlertTriangle, Save 
} from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { MetricStrip, PageHeader, SectionHeading } from '../../shared/ui/ledger';
import { NetworkErrorBanner, PermissionErrorModal, ExpiredSessionModal } from '../../shared/ui/ErrorStates';

export type SettingsCategory = 
 | 'Organization' 
 | 'Risk model' 
 | 'Policies' 
 | 'Notifications' 
 | 'Security' 
 | 'Integrations' 
 | 'Data' 
 | 'Appearance';

export function SettingsWorkspace() {
 const [activeCategory, setActiveCategory] = useState<SettingsCategory>('Security');
 const [savedToast, setSavedToast] = useState(false);

 // Error simulation states
 const [hasNetworkError, setHasNetworkError] = useState(false);
 const [showPermissionModal, setShowPermissionModal] = useState(false);
 const [showSessionExpired, setShowSessionExpired] = useState(false);

 // Safe localStorage read — returns fallback if storage is blocked
 const safeGet = (key: string, fallback: string): string => {
 try {
 return localStorage.getItem(key) || fallback;
 } catch {
 return fallback;
 }
 };

 // Form states for demonstration
 const [orgName, setOrgName] = useState(() => safeGet('vx-orgName', 'Validexia Enterprise Global'));
 const [riskTolerance, setRiskTolerance] = useState(() => safeGet('vx-riskTolerance', 'Balanced: flag vendors scoring 65+'));
 const [mfaEnforced, setMfaEnforced] = useState(() => safeGet('vx-mfaEnforced', 'true') !== 'false');
 const [sessionTimeout, setSessionTimeout] = useState(() => safeGet('vx-sessionTimeout', '15 Minutes of Inactivity'));
 const [themeMode, setThemeMode] = useState(() => safeGet('vx-themeMode', 'System Default (Dark / Light)'));
 const [complianceProfile, setComplianceProfile] = useState(() => safeGet('vx-complianceProfile', 'SOC 2 Type II & GDPR'));
 const [dataResidency, setDataResidency] = useState(() => safeGet('vx-dataResidency', 'EU Central (Frankfurt - AWS eu-central-1)'));
 const [policyDpa, setPolicyDpa] = useState(() => safeGet('vx-policyDpa', 'true') !== 'false');
 const [policyCipher, setPolicyCipher] = useState(() => safeGet('vx-policyCipher', 'true') !== 'false');
 const [notifyRiskPings, setNotifyRiskPings] = useState(() => safeGet('vx-notifyRiskPings', 'true') !== 'false');
 const [notifyDigest, setNotifyDigest] = useState(() => safeGet('vx-notifyDigest', 'true') !== 'false');
 const [apiKey, setApiKey] = useState(() => safeGet('vx-masterApiKey', 'vx_live_9981247819234819237489'));
 const [ipWhitelist, setIpWhitelist] = useState(() => safeGet('vx-ipWhitelist', '192.168.1.0/24\n10.0.4.0/22\n172.16.8.12/32'));

 useEffect(() => {
 const handleKeyDown = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 if (hasNetworkError) setHasNetworkError(false);
 if (showPermissionModal) setShowPermissionModal(false);
 if (showSessionExpired) setShowSessionExpired(false);
 }
 };
 document.addEventListener('keydown', handleKeyDown);
 return () => document.removeEventListener('keydown', handleKeyDown);
 }, [hasNetworkError, showPermissionModal, showSessionExpired]);

 const handleSave = () => {
 try {
 localStorage.setItem('vx-orgName', orgName);
 localStorage.setItem('vx-riskTolerance', riskTolerance);
 localStorage.setItem('vx-mfaEnforced', String(mfaEnforced));
 localStorage.setItem('vx-sessionTimeout', sessionTimeout);
 localStorage.setItem('vx-themeMode', themeMode);
 localStorage.setItem('vx-complianceProfile', complianceProfile);
 localStorage.setItem('vx-dataResidency', dataResidency);
 localStorage.setItem('vx-policyDpa', String(policyDpa));
 localStorage.setItem('vx-policyCipher', String(policyCipher));
 localStorage.setItem('vx-notifyRiskPings', String(notifyRiskPings));
 localStorage.setItem('vx-notifyDigest', String(notifyDigest));
 localStorage.setItem('vx-masterApiKey', apiKey);
 localStorage.setItem('vx-ipWhitelist', ipWhitelist);
 } catch { /* storage unavailable */ }
 setSavedToast(true);
 setTimeout(() => setSavedToast(false), 3000);
 };

 const regenerateApiKey = () => {
 const hex = Array.from({ length: 22 }, () => '0123456789abcdef'[Math.floor(Math.random() * 16)]).join('');
 const next = `vx_live_${hex}`;
 setApiKey(next);
 try { localStorage.setItem('vx-masterApiKey', next); } catch { /* storage unavailable */ }
 };

 /** Map the Appearance dropdown to the real app theme (vx-theme, used by AppShell). */
 const applyThemeMode = (mode: string) => {
 try {
 if (mode.startsWith('Forced Dark')) {
 localStorage.setItem('vx-theme', 'dark');
 document.documentElement.classList.add('dark');
 } else if (mode.startsWith('Forced Light')) {
 localStorage.setItem('vx-theme', 'light');
 document.documentElement.classList.remove('dark');
 } else {
 // System Default — clear override so AppShell falls back to prefers-color-scheme
 localStorage.removeItem('vx-theme');
 const prefersDark = window.matchMedia('(prefers-color-scheme: dark)').matches;
 document.documentElement.classList.toggle('dark', prefersDark);
 }
 } catch { /* storage unavailable */ }
 };

 const categories: { id: SettingsCategory; label: string; icon: React.ReactNode; serious?: boolean }[] = [
 { id: 'Organization', label: 'Organization', icon: <Building2 aria-hidden="true" size={16} /> },
 { id: 'Risk model', label: 'Risk Model & Scoring', icon: <Sliders aria-hidden="true" size={16} /> },
 { id: 'Policies', label: 'Enterprise Policies', icon: <FileText aria-hidden="true" size={16} /> },
 { id: 'Notifications', label: 'Alerts & Notifications', icon: <Bell aria-hidden="true" size={16} /> },
 { id: 'Security', label: 'Security & Access Control', icon: <ShieldAlert aria-hidden="true" size={16} />, serious: true },
 { id: 'Integrations', label: 'Integrations & Webhooks', icon: <Blocks aria-hidden="true" size={16} /> },
 { id: 'Data', label: 'Data Retention & Residency', icon: <Database aria-hidden="true" size={16} />, serious: true },
 { id: 'Appearance', label: 'Appearance & UI', icon: <Palette aria-hidden="true" size={16} /> },
 ];

 return (
 <div className="space-y-6 pb-28">
 
 <div aria-live="polite" className="sr-only">
 Settings workspace loaded. Active settings category: {activeCategory}.
 </div>

 {hasNetworkError && <NetworkErrorBanner onRetry={() => setHasNetworkError(false)} />}
 {showPermissionModal && <PermissionErrorModal onClose={() => setShowPermissionModal(false)} />}
 {showSessionExpired && <ExpiredSessionModal onReauth={() => setShowSessionExpired(false)} />}

 <PageHeader
 title="Settings"
 description="Configure global risk thresholds, security policies, and administrative preferences."
 actions={savedToast ? (
 <div className="flex items-center gap-2 border border-status-success px-3 py-1.5 rounded-md text-xs font-medium text-status-success">
 <CheckCircle2 aria-hidden="true" size={16} strokeWidth={1.5} /> Settings updated successfully
 </div>
 ) : undefined}
 />

 <div className="grid grid-cols-1 lg:grid-cols-4 gap-6 items-start">
 
 {/* Left Sub-Navigation Sidebar (1 col) */}
 <nav className="border border-border bg-surface rounded-md lg:sticky lg:top-6">
 <div className="p-2 space-y-1" role="group" aria-label="Settings Categories">
 {categories.map(cat => (
 <button
 key={cat.id}
 type="button"
 onClick={() => setActiveCategory(cat.id)}
 className={`w-full text-left px-3 py-2 rounded-md text-sm font-medium transition-colors flex items-center justify-between focus:outline-none focus:ring-2 focus:ring-info ${
 activeCategory === cat.id
 ? 'bg-interactive text-text-primary border border-border-strong'
 : 'text-text-secondary hover:bg-surface-hover hover:text-text-primary'
 }`}
 >
 <div className="flex items-center gap-2.5 truncate">
 <span aria-hidden="true" className="text-text-secondary">
 {cat.icon}
 </span>
 <span className="truncate">{cat.label}</span>
 </div>
 {cat.serious && (
 <span aria-hidden="true" className="w-2 h-2 rounded-full bg-risk-critical shrink-0" title="High-stakes security section" />
 )}
 </button>
 ))}
 </div>
 </nav>

 {/* Right Content Area (3 cols) */}
 <div className="lg:col-span-3 space-y-6">
 
 {/* 1. ORGANIZATION SETTINGS */}
 {activeCategory === 'Organization' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Organization & Tenant Profile" />
 <div className="space-y-4 text-sm">
 <div className="space-y-1.5">
 <label htmlFor="tenantOrgNameInput" className="text-xs font-medium text-text-secondary block">Tenant Organization Name</label>
 <input 
 id="tenantOrgNameInput"
 type="text" 
 value={orgName} 
 onChange={(e) => setOrgName(e.target.value)}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-primary font-medium focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>

 <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
 <div className="space-y-1.5">
 <label htmlFor="tenantIdInput" className="text-xs font-medium text-text-secondary block">Tenant ID (UUID)</label>
 <input id="tenantIdInput" type="text" readOnly value="ten_994821a...77b" className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm font-mono text-text-tertiary" />
 </div>
 <div className="space-y-1.5">
 <label htmlFor="primaryComplianceSelect" className="text-xs font-medium text-text-secondary block">Primary Industry Compliance</label>
 <select id="primaryComplianceSelect" value={complianceProfile} onChange={(e) => setComplianceProfile(e.target.value)} className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-info">
 <option>SOC 2 Type II & GDPR</option>
 <option>HIPAA & HITRUST</option>
 <option>PCI-DSS Level 1</option>
 </select>
 </div>
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Organization
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 2. RISK MODEL SETTINGS */}
 {activeCategory === 'Risk model' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Quantitative Risk Scoring & Thresholds" />
 <div className="space-y-4 text-sm">
 <div className="space-y-1.5">
 <label htmlFor="riskToleranceSelect" className="text-xs font-medium text-text-secondary block">Default Portfolio Risk Tolerance Profile</label>
 <select 
 id="riskToleranceSelect"
 value={riskTolerance}
 onChange={(e) => setRiskTolerance(e.target.value)}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option>Strict: flag vendors scoring 80+</option>
 <option>Balanced: flag vendors scoring 65+</option>
 <option>Cautious: flag vendors scoring 40+</option>
 </select>
 </div>

 <div className="space-y-2">
 <span className="font-medium text-text-primary">Scoring Weighting Factors</span>
 <MetricStrip
 ariaLabel="Scoring weighting factors"
 items={[
 { label: 'SOC 2 Attestation', value: '40%' },
 { label: 'Cipher / TLS Hygiene', value: '35%' },
 { label: 'Subprocessor Risk', value: '25%' },
 ]}
 />
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Update Risk Model
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 3. POLICIES SETTINGS */}
 {activeCategory === 'Policies' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Enterprise Compliance Policies" />
 <div className="space-y-4 text-sm">
 <div className="space-y-3">
 <label className="flex items-start gap-3 py-3 border-b border-border-subtle cursor-pointer">
 <input type="checkbox" checked={policyDpa} onChange={(e) => setPolicyDpa(e.target.checked)} className="mt-0.5 rounded border-border text-info focus:ring-info" />
 <div>
 <span className="font-semibold text-text-primary block">Mandatory DPA Execution for Tier 1 Subprocessors</span>
 <span className="text-xs text-text-tertiary">Automatically flag any vendor onboarding missing an executed Data Processing Agreement.</span>
 </div>
 </label>

 <label className="flex items-start gap-3 py-3 border-b border-border-subtle cursor-pointer">
 <input type="checkbox" checked={policyCipher} onChange={(e) => setPolicyCipher(e.target.checked)} className="mt-0.5 rounded border-border text-info focus:ring-info" />
 <div>
 <span className="font-semibold text-text-primary block">Strict Cipher Deprecation (Block TLS 1.0/1.1)</span>
 <span className="text-xs text-text-tertiary">Instantly trigger risk score degradation if active endpoints support legacy TLS handshakes.</span>
 </div>
 </label>
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Policies
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 4. NOTIFICATIONS SETTINGS */}
 {activeCategory === 'Notifications' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Alert & Signal Routing" />
 <div className="space-y-4 text-sm">
 <div className="space-y-3">
 <label className="flex items-center justify-between py-3 border-b border-border-subtle cursor-pointer">
 <div>
 <span className="font-semibold text-text-primary block">Critical Risk Event Pings</span>
 <span className="text-xs text-text-tertiary">Send Slack alerts immediately upon critical vendor telemetry shifts.</span>
 </div>
 <input type="checkbox" checked={notifyRiskPings} onChange={(e) => setNotifyRiskPings(e.target.checked)} className="rounded border-border text-info focus:ring-info" />
 </label>

 <label className="flex items-center justify-between py-3 border-b border-border-subtle cursor-pointer">
 <div>
 <span className="font-semibold text-text-primary block">Weekly Executive Risk Digest</span>
 <span className="text-xs text-text-tertiary">Email summary report to board directors and CISO every Monday at 08:00 UTC.</span>
 </div>
 <input type="checkbox" checked={notifyDigest} onChange={(e) => setNotifyDigest(e.target.checked)} className="rounded border-border text-info focus:ring-info" />
 </label>
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Preferences
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 5. SECURITY SETTINGS (HIGH-STAKES / SERIOUS) */}
 {activeCategory === 'Security' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Security & Strict Access Control (High-Stakes)" />
 <div className="space-y-6 text-sm">
 
 <div className="p-4 border border-status-warning rounded-md flex items-start gap-3">
 <AlertTriangle aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-warning shrink-0 mt-0.5" />
 <div className="space-y-1">
 <strong className="text-text-primary font-semibold">Strict Tenant Isolation Enforced</strong>
 <p className="text-text-secondary leading-relaxed m-0">
 Modifying cryptographic session timeouts, SAML SSO enforcement, or IP allowlists directly impacts tenant audit defensibility and SOC 2 compliance posture.
 </p>
 </div>
 </div>

 <div className="space-y-4">
 <label className="flex items-center justify-between py-3 border-b border-border-subtle cursor-pointer">
 <div>
 <span className="font-semibold text-text-primary block text-sm">Enforce Multi-Factor Authentication (MFA)</span>
 <span className="text-text-tertiary">Require all tenant users to authenticate via hardware token or TOTP authenticator app.</span>
 </div>
 <input 
 type="checkbox" 
 checked={mfaEnforced} 
 onChange={(e) => setMfaEnforced(e.target.checked)}
 className="w-4 h-4 rounded border-border text-risk-critical focus:ring-risk-critical" 
 />
 </label>

 <div className="space-y-1.5">
 <label htmlFor="sessionTimeoutSelect" className="text-xs font-medium text-text-secondary block">Administrative Session Timeout</label>
 <select 
 id="sessionTimeoutSelect"
 value={sessionTimeout}
 onChange={(e) => setSessionTimeout(e.target.value)}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-risk-critical"
 >
 <option>15 Minutes of Inactivity</option>
 <option>30 Minutes of Inactivity</option>
 <option>1 Hour (Strict Enterprise Policy)</option>
 </select>
 </div>

 <div className="space-y-1.5 pt-2">
 <label htmlFor="ipWhitelistTextarea" className="text-xs font-medium text-text-secondary block">Corporate IP Whitelist (CIDR Notation)</label>
 <textarea 
 id="ipWhitelistTextarea"
 rows={3}
 value={ipWhitelist}
 onChange={(e) => setIpWhitelist(e.target.value)}
 placeholder={"192.168.1.0/24\n10.0.4.0/22"}
 className="w-full bg-base border border-border rounded-md p-3 font-mono text-sm text-text-secondary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 </div>

 <div className="pt-4 border-t border-border flex justify-end items-center">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Security Settings
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 6. INTEGRATIONS SETTINGS */}
 {activeCategory === 'Integrations' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Global Webhook & API Keys" />
 <div className="space-y-4 text-sm">
 <div className="space-y-1.5">
 <label htmlFor="masterApiKeyInput" className="text-xs font-medium text-text-secondary block">Demo API Key <span className="normal-case font-medium">(not a real secret)</span></label>
 <div className="flex gap-2">
 <input id="masterApiKeyInput" type="password" readOnly value={apiKey} className="flex-1 bg-base border border-border rounded-md px-3 py-2 font-mono text-sm text-text-tertiary" />
 <Button type="button" variant="secondary" size="sm" onClick={regenerateApiKey}>Regenerate</Button>
 </div>
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Integrations
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 7. DATA SETTINGS (HIGH-STAKES / SERIOUS) */}
 {activeCategory === 'Data' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Data Residency & Immutable Retention (High-Stakes)" />
 <div className="space-y-6 text-sm">
 
 <div className="space-y-4">
 <div className="space-y-1.5">
 <label htmlFor="dataResidencySelect" className="text-xs font-medium text-text-secondary block">Primary Data Residency Jurisdiction</label>
 <select id="dataResidencySelect" value={dataResidency} onChange={(e) => setDataResidency(e.target.value)} className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-risk-critical">
 <option>EU Central (Frankfurt - AWS eu-central-1)</option>
 <option>US East (N. Virginia - AWS us-east-1)</option>
 <option>Switzerland (Zurich - AWS ch-east-1)</option>
 </select>
 </div>

 <div className="space-y-1.5">
 <label htmlFor="retentionPeriodInput" className="text-xs font-medium text-text-secondary block">Audit Log Retention Period</label>
 <input id="retentionPeriodInput" type="text" readOnly value="7 Years (demo setting)" className="w-full bg-base border border-border rounded-md px-3 py-2 font-mono text-sm text-text-tertiary" />
 </div>
 </div>

 <div className="pt-4 border-t border-border flex justify-end items-center">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Data Settings
 </Button>
 </div>
 </div>
 </section>
 )}

 {/* 8. APPEARANCE SETTINGS (COSMETIC) */}
 {activeCategory === 'Appearance' && (
 <section className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Appearance & Theme Preferences (Cosmetic)" />
 <div className="space-y-4 text-sm">
 <div className="space-y-1.5">
 <label htmlFor="colorThemeSelect" className="text-xs font-medium text-text-secondary block">Color Theme Mode</label>
 <select 
 id="colorThemeSelect"
 value={themeMode}
 onChange={(e) => { setThemeMode(e.target.value); applyThemeMode(e.target.value); }}
 className="w-full bg-base border border-border rounded-md px-3 py-2 text-sm text-text-secondary font-medium focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option>System Default (Dark / Light)</option>
 <option>Forced Dark Mode (High Contrast)</option>
 <option>Forced Light Mode</option>
 </select>
 </div>

 <div className="pt-4 border-t border-border flex justify-end">
 <Button type="button" variant="primary" size="sm" onClick={handleSave} className="gap-1.5">
 <Save aria-hidden="true" size={16} strokeWidth={1.5} /> Save Appearance
 </Button>
 </div>
 </div>
 </section>
 )}

 </div>

 </div>

 </div>
 );
}