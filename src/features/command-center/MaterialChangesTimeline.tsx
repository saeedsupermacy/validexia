// src/features/command-center/MaterialChangesTimeline.tsx
import { useState } from 'react';
import { Filter } from 'lucide-react';
import { SectionHeading, FilterBar } from '../../shared/ui/ledger';
import { MaterialChangeEvent } from './MaterialChangeEvent';
import { getMaterialChanges } from '../../data/materialChanges';

export function MaterialChangesTimeline() {
 const [selectedFilter, setSelectedFilter] = useState<string>('all');

 const events = getMaterialChanges();
 const filteredEvents = events.filter(event => {
 if (selectedFilter === 'all') return true;
 if (selectedFilter === 'critical') return event.severity === 'critical' || event.severity === 'high';
 return event.eventType === selectedFilter;
 });

 return (
 <section id="material-changes-feed">
 <SectionHeading title="Material changes & decision feed" description="What changed across your portfolio — risk scores, evidence, remediations, contracts — newest first. Things you do in the app appear here too." />
 <div className="border border-border bg-surface rounded-md p-4">
 <FilterBar
 chips={selectedFilter !== 'all' ? [{ label: selectedFilter === 'critical' ? 'Critical+High' : 'Risk Shifts', onRemove: () => setSelectedFilter('all') }] : []}
 onClearAll={selectedFilter !== 'all' ? () => setSelectedFilter('all') : undefined}
 >
 <span className="flex items-center gap-1 text-xs text-text-tertiary font-medium" role="group" aria-label="Timeline Filters">
 <Filter aria-hidden="true" size={16} strokeWidth={1.5} />
 <span>Filter:</span>
 </span>
 <button
 type="button"
 onClick={() => setSelectedFilter('all')}
 aria-pressed={selectedFilter === 'all'}
 className={`px-2.5 py-1 rounded-md text-xs font-medium transition-colors focus:outline-none focus:ring-2 focus:ring-info border ${
 selectedFilter === 'all'
 ? 'bg-surface-hover text-text-primary border-border-strong'
 : 'bg-surface text-text-secondary border-border hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 All
 </button>
 <button
 type="button"
 onClick={() => setSelectedFilter('critical')}
 aria-pressed={selectedFilter === 'critical'}
 className={`px-2.5 py-1 rounded-md text-xs font-medium transition-colors focus:outline-none focus:ring-2 focus:ring-info border ${
 selectedFilter === 'critical'
 ? 'bg-surface-hover text-text-primary border-border-strong'
 : 'bg-surface text-text-secondary border-border hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 Critical+High
 </button>
 <button
 type="button"
 onClick={() => setSelectedFilter('risk_change')}
 aria-pressed={selectedFilter === 'risk_change'}
 className={`px-2.5 py-1 rounded-md text-xs font-medium transition-colors focus:outline-none focus:ring-2 focus:ring-info border ${
 selectedFilter === 'risk_change'
 ? 'bg-surface-hover text-text-primary border-border-strong'
 : 'bg-surface text-text-secondary border-border hover:text-text-primary hover:bg-surface-hover'
 }`}
 >
 Risk Shifts
 </button>
 </FilterBar>
 <div>
 {filteredEvents.length > 0 ? (
 filteredEvents.map(event => (
 <MaterialChangeEvent key={event.id} event={event} />
 ))
 ) : (
 <p className="py-8 text-sm text-text-tertiary m-0">
 No material changes match the selected filter criteria.
 </p>
 )}
 </div>
 </div>
 </section>
 );
}