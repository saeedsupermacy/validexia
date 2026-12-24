# Validexia UI — The Ledger

Design direction for the AI third-party risk management platform. Established
in M3.22 (Enterprise UI Foundation); register migration completed in M3.24
(UI Phase 2) — every workspace now uses the primitives below, and `<Card`
has no remaining usages in `src`. Future UI work — human or AI-generated —
follows this document instead of defaulting to generic SaaS patterns. New
record lists are `DataTable` registers with a `FilterBar`; new detail views
are `DetailDrawer`/`MetadataList` or ruled sections; new figures are
`MetricStrip` with denominators. Do not reintroduce card grids.

## Identity

A risk register / audit ledger: ruled lines, tabular figures, stamped
decisions, mono references. Credible to compliance buyers, distinct from
score-ring competitors, and structurally resistant to AI-generic sameness
(Inter + indigo + identical rounded cards + eyebrow labels + count-ups).

Signatures, enforced everywhere:

1. **Ledger rule** — 2px ink rule under page titles (`.ledger-rule`),
   mono reference line above where a record reference exists.
2. **Decision stamps** — mono bordered uppercase stamps for human decisions
   (`DecisionStamp`); brass is reserved for approved/accepted stamps and the
   wordmark rule, never general chrome.
3. **Reference IDs in mono** — vendor codes, audit sequence, hash prefixes
   (`ReferenceId`, `font-mono`), provenance as visual identity.

## Typography

- IBM Plex Sans (UI) + IBM Plex Mono (IDs, hashes, timestamps, figures).
  Free under OFL, loaded from Google Fonts; no paid fonts.
- Scale: 12 label/table header · **13 primary UI/table body** · 14 emphasized
  body/forms · 16 section title · 20 page title · 28 maximum metric.
- Weights 400/500/600 only. No routine bold.
- `tabular-nums` on all data; numbers right-aligned in tables.
- Sentence case everywhere. Uppercase only in 12px table headers and decision
  stamps, letter-spacing at most 0.05em. No eyebrow labels above headings.

## Color

Role tokens live in `src/index.css`; components never use raw hex.

- Light: warm-paper base `#F7F6F3`, white surface, sidebar `#EFEEE9`,
  ink `#1A1D21`, hairlines `#E3E1DA`/`#D8D5CB`.
- Dark: ink base `#101214`, surface `#16191D`, hairlines white 7–11%.
- One flat accent: petrol `#0B5563` light / `#3FA7B8` dark, interactive
  elements only (primary action, links, active nav, focus, selection).
  Button fill uses `--accent-solid` so white label text keeps AA contrast
  in both themes.
- Brass `#7A5F1F` light / `#C9A44A` dark: wordmark rule + approved stamps only.
- Semantic risk/status colors are signals with one consistent meaning.
  Color budget: at least 90% neutral pixels; accent at most 2%.
- No gradients, no glow, no glassmorphism in product UI.

## Geometry, spacing, density

- Radius: 2px chips/inputs detail, 4px buttons/inputs, 6px panels/dialogs,
  0 on table rows, full only for avatars/status dots.
- 4px spacing grid; page padding 20–24px; panel padding 16px; table rows
  36px; controls 28–32px; sidebar 232px / 56px collapsed; topbar 48px.
- Full-width content flush to hairlines. No centered max-width columns in
  workspaces, no floating cards on gray.
- Hairline borders separate surfaces. Shadow only for floating overlays
  (menus, dialogs, drawers) via `--shadow-pop`.

## Components (`src/shared/ui/`)

- `core.tsx` — Button, Card (flat hairline panel), Badge, StatusBadge
  (dot + words, never pulsing, never color alone), EmptyState (left-aligned,
  in place, one explanation + one action), SectionLabel (sentence case),
  MetricValue (static tabular number), ScoreValue (plain figure, no ring).
- `ledger.tsx` — PageHeader, SectionHeading, MetricStrip (ruled figure row
  with denominators, replaces KPI card grids), DecisionStamp, StatusChip,
  ReferenceId, DataTable (register standard), FilterBar (applied-filter
  chips), DetailDrawer, MetadataList.
- Table-first: registers (vendors, findings, actions, events, audit) are
  tables with sticky ruled headers, filter bars, sort state, pagination,
  in-table loading/empty/error states. Cards only for a distinct entity or
  task, never as the default container for a list.
- Icons: Lucide, 16px, stroke 1.5, monochrome, functional only. No
  icon-in-colored-circle, no sparkles; AI is labelled in text.
- Charts: one per view by default, bars over donuts, hairline gridlines,
  direct labels, semantic palette, always paired with its numbers/table.
  No decorative charts, no fake trends.

## Status and honesty

- Status is text plus indicator, never color alone.
- Every number carries its denominator/definition where one exists.
- Demo/unsupported data is labelled as such, never styled as real.
- Approval, execution, effectiveness and causation are visually distinct
  states; a stamp never implies more than the recorded decision.

## Accessibility (WCAG 2.2 AA)

- Contrast at least 4.5:1 body text, 3:1 large text and UI boundaries.
  Tertiary text token is AA on both bases; do not lighten it.
- Visible 2px focus outline on every interactive element; logical tab
  order; skip link; semantic landmarks and heading order.
- Icon-only controls have accessible names; errors are programmatic
  (`role="alert"` / described-by), not color-only.
- Dialogs/drawers: Esc closes, focus moves in on open.
- `prefers-reduced-motion` disables animation. Motion is feedback only
  (120–180ms hover/focus/drawer/dialog); nothing animates on page load,
  numbers never count up, badges never pulse.
- Layout holds at 200% zoom; tables scroll horizontally by design rather
  than clipping columns silently.

## Anti-generic rules (do not reintroduce)

Purple/blue gradients, gradient heroes or text, glow, glassmorphism, blobs,
indigo primary, Inter, eyebrow labels, identical rounded-card grids, giant
metric cards, identical four-card layouts, oversized headings, decorative
charts, fake activity feeds or AI recommendations, greeting sections,
random heading icons, excessive pills, emoji icons, shadow everywhere,
marketing panels, score rings, pulsing dots, count-up numbers.

Variety comes from the job each workspace does; consistency comes from the
shared tokens and primitives above.
