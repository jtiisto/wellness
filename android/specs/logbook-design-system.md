# Spec: Logbook Design System (Rounds 1–4: shell, Coach, Journal, Trends, Analysis+Tools)

Status: **COMPLETE.** Rounds 1 (shell + Coach), 2 (Journal), 3 (Trends) and 4
(Analysis + Tools) are all shipped and device-accepted on
`feature/logbook-design` (Round 3 accepted 2026-08-19; Round 4 accepted
2026-08-19 after one fix round). Round 4's mockup was
`plans/logbook-design/analysis-logbook.html`; the "Components — Analysis &
Tools" section below is its committed form. **Round 4 Phase 3 — the retirement —
has landed**: Graphite Signal is gone from the tree (theme, palette, defaults,
type/shape/space, module accents, the dual-system shell), `design-system.md` is
deleted, and the app draws in one design language. The whole app is Logbook.

**Amended 2026-08-21** by the cardio guide (`cardio-guidance.md`), which needed
two things the four rounds never had: a **motion** rule, because it is the first
surface that draws while something happens, and a **live instrument's**
vocabulary. Both are sections at the end, added rather than woven in — the
Round 4 resolutions' precedent, so a completed round stays readable as what it
was.

**Amended 2026-10-23** — the shared design language (principles, tokens,
type ramp, space/shape/interaction, shell, motion, launcher icon) now lives in
the conventions repo and is mirrored at [`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md);
this spec keeps the wellness-specific half and no longer restates the shared
one. Where an older passage below still describes shared rules, the mirror
wins.

## Goal

Replace Graphite Signal as the app's design language with **Logbook** — a
training-log system whose governing metaphor is a coach's paper logbook: one
flat surface, tabular numerals, coach's notation, ink — with color reserved for
exactly one meaning. The language is destined for the whole app; this round
converts the **app shell and the Coach feature**. Journal, Trends, Analysis and
Tools migrated in later rounds — the last of them in Round 4, whose retirement
phase then deleted Graphite Signal and its spec outright. Nothing in the tree
draws Graphite now.

Design source: `DESIGN-LANGUAGE.md` + `logbook-mockup.html` (past state) +
`logbook-scheduled.html` (scheduled state), local-only at the repo root's
`plans/logbook-design/`. This spec is their committed, Android-resolved form —
where they and this spec disagree, this spec wins.

Behavior contracts are untouched: every rule in [coach-ui.md](coach-ui.md)
(ports, gates, hook machine, set-grid write path, ghost lookup) stands. The
round adds pure presentation-derivation code (plate assignment, legend, eyebrow,
marks) to the tested state layer and restructures composables above it.

## Core principles

The six principles are the shared language's: see the mirror's Principles in
[`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md). A
"principle 2" or "principle 3" below uses its numbering. Wellness binds them to:

- **Colour means exercise tier.** **Tier = `exposure`** (the free-string
  identity key on `PlanExerciseDto`). Colours are assigned **positionally**:
  each distinct exposure string in a workout takes the next color from the fixed
  palette (red → blue → yellow → green) in order of first appearance; a 5th+
  distinct exposure renders a solid ink dot (colors never repeat). A legend
  under the header maps each dot to its string and is **load-bearing** —
  required on any screen showing tier dots.
- **Grouping is the superset bracket.** Superset membership is a thin ink square
  bracket in the left gutter spanning the grouped rows. Straight sets leave the
  gutter empty. No "Superset A" labels, no A1/A2 letters.
- **Completion is a tally.** Small filled ink marks, one per completed set;
  outlined when incomplete. No `2/3` pills.
- **The collapsed row is dot · name · scheme · tally.** Everything else lives in
  the expanded state.

## Migration state (dual themes)

| Surface | System |
|---|---|
| Shell (nav bar, snackbar, `ServerRecoveryScreen`) | **Logbook** (Round 1) |
| Coach | **Logbook** (Round 1) |
| Journal (day view + tracker config) | **Logbook** (Round 2) |
| Trends (all five sub-screens) | **Logbook** (Round 3) |
| Analysis, Tools | **Logbook** (Round 4 — shipped, device-accepted 2026-08-19) |
| *Graphite Signal* | **retired** (Round 4 Phase 3) — theme, palette, defaults, type/shape/space, module accents and `design-system.md` all deleted |

**This table is history now.** For the length of the migration each nav
destination was wrapped in its own theme and the Scaffold container color
followed the active destination's canvas, because the two systems genuinely
coexisted: a screen rendered under the other system's locals does not degrade,
it reads tokens that mean something else. Phases landed incrementally *inside*
each round — the shell moved first while Coach stayed wrapped in Graphite until
its rendering phases landed — and `ShellSystemTest` pinned each destination's
system twice (once in the route table, once in its own named case) so a flip was
always a deliberate multi-place edit.

The retirement collapsed all of it: one theme applied once at the shell's root,
`ShellSystem`/`shellSystemFor` gone with the field they read, and the test cut
down to what still means something (`ShellChromeTest` — the canvas is paper and
ink in both modes, the five routes, the start tab). Launch-window `colors.xml`
**flipped to Logbook paper in Round 2** with journal, the start destination;
every destination being paper now makes that agreement automatic.

## Tokens (`core/ui/theme/` — new `LogbookPalette.kt`, `LogbookType.kt`, `LogbookTheme.kt`; package stays `dev.jtiisto.wellness.core.ui.theme`, the Kover-excluded package)

### Color

The ten tokens and their light and dark values are the mirror's Tokens table in
[`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md);
`LogbookPalette.kt` implements it, and `test/test_conventions_mirror.py` fails
when the two disagree in either mode. Wellness spends the plates on tier dots
and also draws marginalia rails in `ruleStrong`.

Contrast resolutions (dots are non-text UI: 3:1 floor on their paper). All
values below are measured in Phase 1 and pinned by `LogbookPaletteTest`:

- Light `plateYellow`: the design doc's `#C99A2A` measures 2.47:1 on light
  paper. Darkened within the hue family to `#A87C1F` — **3.61:1**.
- Dark `plateBlue`: the design doc's `#2A5FA8` measures 2.87:1 on dark paper.
  Lightened along its own hue to `#2F6BBC` — **3.44:1**, in the same band as
  the other dark plates rather than scraping the floor.
- Dark `plateRed` keeps `#B92D3A` at **3.045:1** — it passes, but it is the
  thinnest margin in the palette; treat it as pinned, not as headroom.
- Remaining plates: light red 5.75, light blue 6.10, light green 4.83; dark
  yellow 7.08, dark green 3.62.
- **`inkSoft` and `inkFaint` are cut per mode** — "the light value holds" did
  not survive measurement, and this is what the table's original *verify
  contrast* note was for. `#71757B` misses 4.5:1 in *both* modes (4.44 light,
  3.94 dark), so light darkens to `#6A6D73` (**4.97:1**) and dark lightens to
  `#7D8288` (**4.72:1**). Reusing light `inkFaint` `#A6A9AD` in dark measures
  7.74:1 — *brighter than the soft tier above it*, inverting the ramp — so dark
  gets `#55585D` (**2.56:1**). The palette test asserts the ordering
  ink > inkSoft > inkFaint on paper so the inversion cannot come back.
- **`inkFaint` is a documented WCAG exemption**: ghost values on paper measure
  ≈2.3:1 light / ≈2.6:1 dark — *by design intent* ("not yet yours" must
  recede). The palette test asserts a ≥2:1 floor with the rationale in KDoc,
  not the 3:1 text floor.

Coach's former semantic-color usages are re-expressed in ink (see Components).
The mirror's live-signal exception has exactly two consumers here: the **HR
tone dot** (instrument reading) and the sync status indicator's states
(transient device truth); both are quiet dots, never fills or text colors.

Both exceptions borrow Graphite's semantic tokens, and both are rendered inside
a Logbook subtree — where `LocalWellnessPalette` is **not provided** and answers
with its `DarkPalette` default. Reading the local would therefore have painted a
dark-theme green onto light paper. `HrTone.color()` and the sync indicator
resolve the Graphite pair from the system's dark-mode setting instead (which is
how `WellnessTheme` picks its own, so Graphite is unchanged), and
`HrTone.logbookColor()` resolves it from the Logbook palette's own `isDark`.
This is the shape of the trap for every later round: a shared `core/ui`
component that still reads Graphite locals silently degrades to the *dark*
palette the moment its host destination flips.

### Type

The bundled faces, the eight-role ramp and the M3 adapter rule are the mirror's
Type section in [`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md).
The fonts are the repo's first font resources, in `core/ui/src/main/res/font/`,
with their OFL licence texts in `core/ui/font-licenses/`; together they cost
≈1–1.5 MB of APK. Plex Mono is tabular-figured natively — no `tnum` gymnastics
needed.

### Spacing, rules, shape, interaction

Grid, rules, radius, flatness, touch targets, press indication and the icon rule
are the mirror's "Space, shape, interaction" in
[`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md); touch targets keep
the [density pass](density-pass.md)'s visual-vs-interactive split unchanged.
`LogbookTheme` implements the press wash by replacing the M3 ripple via
`LocalIndication` inside Logbook subtrees (no bounded ripple animation). The
icon trim removed the prescription dumbbell and the meta-row location/phase
icons (now text labels); the survivors — nav glyphs, chevrons, lock, calendar —
render as outlined glyphs in ink, and eyebrow state glyphs are icon glyphs
tinted ink.

## Components — shell

Bottom nav, snackbar and the empty/error-state treatment are the mirror's Shell
section in [`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md).
Wellness adds:

- **Theme wiring**: `LogbookTheme {}` wraps the Scaffold + nav bar + coach
  destination; other destinations stay under `WellnessTheme` (each destination
  wrapped at the nav-graph dispatch). Scaffold container follows the active
  destination's canvas so tab switches never flash the wrong paper.
- **`ServerRecoveryScreen`** is the shell's empty/error state, drawn like the
  coach empty states.

## Components — Coach

### Header block
Eyebrow · display title · meta line · legend, replacing the banner system.
The workout lifecycle expresses **only** through the eyebrow, value color, and
mark fill — `ReadOnlyBannerRow` and `SemanticBanner`-for-read-only retire.

Eyebrow states (mono caps, ink-soft, glyph in ink):

| State | Eyebrow |
|---|---|
| Past | `PAST WORKOUT · READ-ONLY` (lock glyph) |
| Future | `SCHEDULED · LOG ON <WEEKDAY, MON D>` (calendar glyph) |
| Today, nothing logged, start not fired | `TODAY · READY TO LOG` (calendar glyph) — *new state the mockups don't cover; wording open* |
| Today, started (start hook fired or any data logged) | `IN PROGRESS · STARTED <time>` when the start-hook time exists, else `IN PROGRESS` (filled-dot glyph) |

Legend: one mono line mapping each plate dot to its exposure string in palette
order, strings uppercased in the legend only, rendered verbatim otherwise.
Required whenever any dot is visible on screen.

### Sections
Display-caps label with a 1.5dp ink underline; optional mono hint right-aligned
on the same baseline. **The hint is the block's timing only** — short by
construction (`formatInterval`). Rest guidance is free coaching prose that can
run to sentences and cannot share a baseline with the label; it renders as a
section marginalia below the head (device-found 2026-08-17: joining it into
the hint collapsed the label into a one-letter-per-line column — the label
also measures first now, so no future hint can crush it). Section-level
execution notes render as marginalia directly under the head. `UnreadablePlanDay` keeps its
banner *content* but restyles as marginalia + ink glyph (no `band` fill, no
error rail).

### Exercise rows
- 16dp left gutter on all strength rows. Grouped rows share a drawn bracket:
  1.5dp ink vertical stroke with 6dp horizontal ticks top/bottom, spanning the
  group (including any expanded content). Straight sets leave the gutter empty.
  `SupersetGroup`'s accent rail, 6% wash, label chip, and A/B/C hue rotation
  retire; `groupExercises` grouping data is reused as-is
  (`supersetDisplayLabel` stays ported/tested but rendering stops using it).
  Group-level execution notes render as marginalia inside the bracket above the
  first row.
- Collapsed row: plate dot inline with the name (wraps with text) · scheme +
  tally right-aligned in mono. Parsed-name pills (`NeutralPill`) become plain
  ink-soft text after the name; `ExposureChip` retires (the dot + legend carry
  exposure). Completed-name success-green retires (the tally says it).
- Tally: 6×11dp ink marks, ≤2dp radius, one per set — filled when completed,
  outlined `inkFaint` when not. Checklist rows tally per item (`9 items
  ▮▮▮▮▮▮▮▮▮`); cardio/duration rows keep value + one mark.
- Expanded detail (indented under the name column):
  - Meta line (mono): values ink 500, labels ink-soft — e.g. `35 lb/hand ·
    target RPE 7 · tempo 3-1-1-0` (invented example). The load slot accepts
    arbitrary strings (`load light band assist`) — never assume numeric; label
    it explicitly when it is not a weight. Replaces `PrescriptionRow` + its
    dumbbell icon.
  - Set table: mono, right-aligned numeric columns, hairline `rule` row
    dividers only — **no cell backgrounds, no zebra striping**. Column heads in
    `tableHeader` ink-faint. Set index numbers stay ink in all states (they are
    structure, not data).
  - Set completion mark: custom ink square (filled ✓-less mark when logged,
    outlined when not) replacing the M3 `Checkbox`, inside the same 48dp
    target, writing `{completed}` through the unchanged path.
  - **Ghost vs logged is a color state, not a layout state**: ghost values
    render `inkFaint`; once a set is logged its values switch to ink and its
    mark fills. Row structure never changes. Footer names provenance:
    scheduled/today `Ghost values · last at this tier · <date>`; completed
    workouts `Last at this tier · <date>` (replaces the `Last · <date>` hint).
    Never label ghosts "planned" or "target".
  - Entry cells (editable states): `WellnessDenseField` gains a **`NAKED`
    skin** — bare mono text at rest (indistinguishable from the read-only
    table), 1dp ink underline + cursor when focused. 48dp targets, string-backed
    commit semantics untouched. A **read-only day draws plain text, not disabled
    fields**: "no layout change between ghost and logged" is a rule about one
    table, and reserving a 48dp target per cell on a day with nothing to touch
    doubles the height of every past workout. The two render identically
    otherwise, which is what the skin exists for — so a naked field's value is
    ink whether or not it is enabled, and only *absence* recedes.
  - The row **chevron survives** the icon trim (the mockups, being static, show
    none): it is the only affordance saying a row opens, and chevrons are on the
    survivor list. Drawn ink-faint so it recedes from the metadata cluster.
  - Execution note as marginalia; then the user-notes field.

### Notes taxonomy (two kinds, opposite directions, distinct treatments)
1. **Execution notes (program → user)** — *marginalia*: italic ink-soft body
   with a 2dp `ruleStrong` left border, indented to the level they attach to
   (section / group / exercise). Same look at every level = same meaning.
   Replaces `GuidanceNote`'s warning rail.
2. **User notes (user → log)** — mono eyebrow label (`YOUR NOTES`,
   `PAIN / DISCOMFORT`) above roman ink body text. Never italic, never a left
   rule. Empty states are italic ink-faint, phrased by workout state:
   read-only `None recorded` · scheduled `None yet — recorded after the
   session` / `Added when you log this session` (exercise level) · editable
   `Add a note`.

### Calendar
- Trigger row: paper + bottom hairline (chrome fill retires).
- Popup: paper surface, 1dp `ruleStrong` border, **no shadow**, radius ≤2dp.
- Day status marks in ink: filled dot = completed, outlined = scheduled,
  slashed = missed (`statusColor` semantic mapping retires). Selected day =
  ink fill with paper numeral; today = ink underline under the numeral.
  Legend row updates to the mark language.

### Controls
- Hook buttons: Start = ink-filled (paper text); End = ink outline; PENDING =
  outline + `WORKING…` mono label; FIRED/LOCKED = ink-filled + ✓ glyph;
  FAILED = outline + ✗ glyph + `FAILED` mono label — **no semantic colors**.
  Undo stays a text button in ink. State machine untouched.
- `HrBpmChip` → bare mono value + tone dot, no container (tone colors kept —
  documented exception above). Capture sheets: paper container, 1dp `ruleStrong`
  top edge, drag handle restyled to a short ink rule.
- `ExtraSessionCard` → flat section treatment (rule-bounded, no card fill);
  buttons per hook-button language. The `off-plan` chip becomes an eyebrow
  label.
- Loading: M3 spinner tinted ink (unchanged mechanics).
- Session feedback: section header + mono labels per user-notes treatment.

## Components — Journal (Round 2; mockup: `journal-logbook-ink.html`)

**Journal renders no chromatic elements at all** — the pure-ink resolution the
user chose over an adherence color axis (2026-08-18). Principle 2 survives
unamended: color means tier, and journal has no tiers, so the page is entirely
ink. The PWA's semantic-honesty rules (avoided never success-styled, a slip is
crossed out rather than alarmed, no verdict where none exists) are carried by
**shape**, not hue. Behavioral contracts in [journal-ui.md](journal-ui.md) —
ports, schedule/target/rollup logic, entry presence semantics, `mergeEntry`,
stamping — are untouchable; this section replaces only its visual clauses.

### The week-mark grammar (one shape language for rows and rollups)
Drawn marks, ≤2dp radius where square, sized ~8dp in rows / 9dp in rollups:

| State (`recentDayStates` / `dayStatus`) | Mark |
|---|---|
| met (habit) | filled ink dot |
| partial | half-filled dot (left half ink, hairline outline) |
| open / quiet (on schedule, nothing logged) | ink-faint outline dot |
| missed | outline dot with a diagonal slash |
| off-schedule | short faint dash (a non-day, not a failure) |
| avoidance held | the **hoop**: ink-soft ring with a center point |
| avoidance broken | hoop with a diagonal slash |
| observation noted | filled ink diamond |
| observation expected, not noted | outline diamond |

The selected/today mark carries an offset outline ring (the strip's "you are
here"). Negative-polarity rows use hoop marks exclusively — a held avoidance
is never a filled "success" dot. A mono **shape legend** renders once under
the header (as mocked); it is one quiet line and it is what makes the grammar
self-describing.

**Three rules the table above cannot express** (found while deriving it, pinned
in `JournalNotationTest`; the mockup shows all three):

1. **Row class, not tracker type, picks the vocabulary.** A row is a habit, an
   avoidance or an observation *on the selected day* — the same three-way split
   `categoryRollup` makes, off the same `isActionable` predicate — because a
   tracker changes class over time (a goal added today leaves last week's days
   unjudged) and a row drawn in two vocabularies reads as noise.
2. **`quiet` is ambiguous and the row class resolves it**: outline diamond on an
   observation row, ink-faint open dot on a habit or avoidance row. Quiet appears
   legitimately mid-row on habit rows — a day before the tracker's target came
   into effect was non-actionable *that day* — and must not turn a run of dots
   into a run of diamonds.
3. **The today-open honesty rule.** When the run ends on the real today and the
   tracker has **no entry row** for it, a habit or avoidance row draws the open
   dot in place of the judged mark. The state model must answer for every day, so
   it says missed for an unlogged habit and held for an unlogged avoidance — but
   the day is not over and neither verdict is earned (the same principle as the
   app's irreversible-today streak rule). Any entry restores the judged mark.
   Observation rows are exempt: the outline diamond already says exactly this.
   Off-schedule and noted days are exempt too — only a verdict can be suspended.
   The rule **does not propagate to the rollup cluster**, which counts the
   category as `categoryRollup` reported it: the cluster speaks for a category,
   not for the one tracker whose day is still open.

### Screen structure
- Header: eyebrow (`TODAY · N OF M LOGGED` — derived, mono caps) · display-caps
  `JOURNAL` · the 7-day strip. **N counts entry *presence* for judgment** —
  `countsAsLogged`, never bare `completed` and not raw row existence
  (resolution 9): a row an uncheck emptied counts as nothing logged, while a
  written value counts even with the box cleared. **M is what is visible** that
  day, so an off-schedule tracker is not an omission. A browsed day swaps the
  date in for `TODAY`; a day with nothing visible drops the tally rather than
  reading `0 OF 0 LOGGED`. There is no third, un-writable voice — every day is
  editable (resolution 10).
- **Date strip**: 7 mono columns (day initial in eyebrow style over day number
  in data mono — the initial is the *locale's* narrow weekday, not a slice of
  the hard-coded English `dayName`), selected day = 2dp ink underline + ink
  numeral; **every column is tappable, always** (resolution 10 — the lock glyph
  and the faded rendering retire with the rule).
- **Categories become sections**: display-caps head + 1.5dp ink underline; the
  welded card, band, and `Modifier.welded()` retire (JournalScreen is their
  only consumer). Collapsed/expanded state and its persistence are unchanged —
  the chevron leads, rows show/hide, the head and rollup always render.
- **Rollup cluster** (replaces the Graphite signal ring; same
  `categoryRollup`/`describeCategoryRollup` state): one flat cluster,
  right-aligned in the head, classes in fixed order with a wider gap between
  classes — habit marks one-per-habit, **state-sorted** met → partial → open;
  then ONE avoidance hoop as worst-state collapse (any broken → slashed);
  then diamond + mono count of noted. Classes degrade by subtraction; nothing
  expected today → bare head. a11y: the existing `describeCategoryRollup`
  string on the merged head node.

### Rows
- Anatomy: ink entry mark (the coach set-mark component, same 48dp target,
  same `mergeEntry` write path) · name in `type.name` · value right-aligned in
  mono (`6 / 8 glasses`, `✓`, `70`) — ink when committed, ink-faint ghost when
  uncommitted or defaulted; an off-schedule-but-logged row carries a mono
  eyebrow label (`off`-style) instead of any tint.
- Second line, indented past the mark column: the target bar (3dp hairline
  track in `rule`, ink fill, only when `fillPct != null` — at-most targets get
  no bar, exactly as today) and the 7-day week marks right-aligned. The run is
  **one spoken node**: `describeRowMarks` names each day's drawn mark aloud
  (`Last 7 days: Mon done, Tue missed, …`), with each shape's word pinned by
  `a11yLabel` in the cluster's vocabulary (held/broken/noted). It speaks the
  *drawn* marks, not the states, so the today-open suspension survives aloud by
  construction — an open day is never read as "missed" to the one audience that
  cannot see the difference.
- Third line when present: the last-updated caption in faint mono.
- Widgets keep their contracts: quantifiable = NAKED numeric field, **End-aligned
  — the table convention** (the device pass overruled this spec's original
  "form-aligned Start": the rows stack into a value column read down the page,
  and Start left a gulf between each number and its own unit; End welds the
  pair into the one right-aligned token the mockups draw. An accumulator's `+`
  *leads* its cluster for the same reason — trailing, it pushed only its own
  row's numbers out of the column). Note = quiet multiline with the mono-caps
  label voice,
  evaluation = M3 Slider restyled to ink track/thumb via explicit colors,
  accumulator = paper sheet in the capture-sheet treatment. Checkbox semantics
  (default-write on ABSENT only) untouched.

### Config screen and chrome
- Config list + form follow the established Logbook form patterns: sections,
  mono-caps field labels, NAKED/quiet fields, ink buttons with explicit
  `LogbookShapes.soft`, marginalia for inline guidance. The weekday picker
  becomes seven mono day-initials over toggleable ink squares (the mark
  language, not FilterChips); paused dims the picker to ink-faint as today.
  Target parse errors render as ink text with a `!` glyph — no error color
  exists in Logbook.
- Delete confirm stays an `AlertDialog` — it inherits the Logbook M3 mapping
  (paper, 2dp, ink) with no per-callsite color work.
- `SyncStatusDot` (journal header) keeps its status colors — the documented
  live-signal exception. The bare dot draws no text, so unlike coach's
  labelled `SyncStatusIndicator` there are no `textStyle`/`labelColor` params
  to pass (implementation resolution 6 below).
- The launch-window `colors.xml` **flips to Logbook paper in this round** —
  journal is the start destination; this is the recorded trigger. Shell flip:
  journal → LOGBOOK in the destination table + `ShellSystemTest`'s pinned map
  + a `journalIsLogbook`-style pin (the deliberate multi-place edit).

### Round 2 implementation resolutions (2026-08-18)

Everything the section above did not settle, decided while building it.

1. **Three components hoisted into `core/ui/theme/`.** Features never depend on
   each other, and journal needed three things coach had written first: the
   set-completion mark (`InkMark` + `InkMarkToggle`), the button pair
   (`InkButton`/`InkOutlineButton`, now taking `label`/`glyph`/`note`/
   `stateDescription` rather than coach's `HookButtonSkin`), and the sheet's
   drawn top edge (`LogbookSheetHandle`). Coach consumes the hoisted versions;
   its hook-state machine keeps `HookGlyph`/`HookButtonSkin` and maps them onto
   the neutral `InkGlyph` at one callsite, so `CoachNotation`'s pins are
   untouched. **These are the design system's furniture, not coach's** — a
   second copy in another feature is how a language starts to drift.
2. **`WellnessDenseField.italic` → `ghostValue`.** The flag always meant "this
   value is a default, not yet the user's own"; each system now says it in its
   own voice — Graphite leans the value into italics, `NAKED` fades it to
   `inkFaint`. NAKED had ignored `italic` outright, which left journal's
   uncommitted values with no way to recede once its fields went bare.
3. **The row's three lines, resolved.** The mockup is a static rendering, so its
   "value" column holds text the live journal spends on a widget. Line 1 is
   mark · name (+ `OFF` label) · **widget**; line 2 is the target — its sentence
   over its bar — at the start, with the week-mark run right-aligned; line 3 is
   the last-updated caption alone. The target *text* had nowhere else to go
   (an at-most target draws no bar at all, so the bar cannot carry it), and
   stacking it over the bar keeps the run of marks measured first — the run is
   bounded at seven by construction, the target sentence is not.
4. **A simple row's value column stays empty.** The mockup draws `✓` beside a
   filled entry mark; the mark already said it, and the row's one metadata
   cluster is worth more than the repetition.
5. **The strip marks the selected day and nothing else.** It is a trailing
   window that *ends* today, so the last column is today by construction — a
   badge saying so is the page repeating its own shape back at itself. (Coach's
   calendar keeps its today underline because a month grid has no such
   guarantee.)
6. **`SyncStatusDot` takes no `textStyle`/`labelColor`** — unlike coach's
   `SyncStatusIndicator`, the bare dot draws no text, so there is no Graphite
   typography to override. Its status colours already resolve from the system's
   dark-mode setting rather than from `LocalWellnessPalette`, so the
   composition-local trap is closed for it. The bare dot (not the labelled
   indicator) stays journal's, for the reason its KDoc gives: the header line is
   the crowded one.
7. **The shape legend names seven of the nine marks**, in row-reading order, each
   beside the word `a11yLabel` already gives it. The omitted two are the negated
   forms of marks it does name — the slashed hoop and the hollow diamond — and
   both modifiers are taught on dots earlier in the same line. Pinned by
   `JournalNotationTest`, so a tenth mark cannot appear without a word.
8. **Section-head measurement order is the reverse of coach's.** Coach measures
   the *label* first because its sibling is free-running prose; here the sibling
   is the rollup cluster, whose width is bounded by the category's own tracker
   count — so the cluster measures first and the category name is the one that
   wraps. The readable failure of the two.
9. **An empty entry judges as no entry** *(user decision, device pass — all
   three stacks)*. Unchecking a negative tracker left the day reading "broken"
   forever: the uncheck writes `{completed: false}` and **keeps the row** (there
   is no entry delete on the wire), and every judgment site keyed off row
   existence. That is faithful PWA parity and it is wrong — **retraction must
   work**. For judgment, an entry counts as present iff `completed == true` OR
   its value is non-null; an all-empty row judges exactly like no row. A written
   value keeps the row judged even with the box cleared — the value is the
   assertion, and blanking the field is its retraction. One predicate per stack
   (`countsAsLogged` / `entryCountsAsLogged` / `entry_present`, plus a SQL form
   for the server aggregates that never load a row). **Row *visibility* is
   untouched** and still keys off raw existence: an emptied row has to stay on
   screen or the entry could never be reached to clear it. Write paths,
   tombstones and the absent-vs-explicit-null storage distinction are all
   unchanged. The rule **composes with the today-open honesty rule**: emptying
   today's row makes `hasEntry` false again, so today's mark returns to the
   open dot rather than a judged one — the retraction restores "no verdict
   yet", which is the point. Second device pass: **the uncheck also retracts
   the checkbox's own seeded default** — the seed outliving the uncheck kept
   every quantifiable-with-default tracker (most medications and supplements)
   reading noted/broken, the exact symptom the rule was built to fix; a value
   that differs from the seed still survives the uncheck. Third device pass:
   **blanking a note retracts it too** — the note commit wrote the text back
   unconditionally, so clearing the field stored `""`, and under this very rule
   an empty string is still a value: the row went on asserting a logged day
   forever with nothing on screen to show for it, and no gesture in the UI
   could take it back. A blank note now clears the value instead of writing it,
   which is the numeric field's own convention (emptying clears to absent)
   extended to text — the two write paths had simply drifted. Full rule in
   docs/ARCHITECTURE.md.
10. **The day lock retires; every day in the strip is editable** *(user
   decision, device pass — both clients)*. Past days locked on the device. The
   cause was the dirty-tracker rule doing exactly what it was designed to do —
   a pending tracker config edit locks all non-today days until it uploads —
   but with the phone offline that leaves a read-only week, and **fixing a
   forgotten log has to stay possible**. The whole rule goes: `isDayEditable`
   (both clients and the store query behind it), `DateCellState.enabled` and
   its lock glyph, `TrackerRowState.editable`, `JournalUiState.dayEditable`
   (the addendum's own addition, retired with what it explained),
   `JournalEyebrow.Locked`, the PWA's disabled rows and lock badge, and the
   now-orphaned `.date-lock` CSS and dirty-tracker DAO counts. Entry writes
   still mark only the entry dirty — that half fed the sync engine, not the
   lock, and is untouched.

## Components — Trends (Round 3; mockup: `trends-logbook-plates.html`)

**Color identifies a series, never a judgment** — the round's governing
resolution (user decision 2026-08-18, plates variant over pure ink). Principle
2 generalizes: in coach a plate dot means tier; in trends a plate means *which
series*, assigned **positionally per chart** in draw order exactly as coach
assigns per workout, decoded by a **mandatory legend** (the load-bearing-legend
rule applies to every chart showing a plate). No judgment — flagged, below
floor, missed, off-plan — ever takes a hue. Behavioral contracts in
[trends.md](trends.md) — geometry, ranges, caching, scrub, every pinned
builder — are untouchable; this section replaces its *deviation 2* (the
Graphite rendering clause) and nothing else.

### Series ink and plates
- **A chart's own subject is ink.** Single-series charts (weight, HRV, RHR,
  usage, composition strips, sparklines, lab strips) spend no color at all.
- **Derived means are annotations, not identities**: 7d mean = ink-soft dashed,
  28d mean = ink-faint dashed. Raw readings sitting under their own mean
  (`VALUE` tone) recede to ink-faint dots.
- **Additional real series take plates positionally**: first extra series =
  plate 1, second = plate 2 (progression: top-set ink, e1RM plate 1, RPE plate
  2; sleep: hours ink-soft bars, score plate 1 dots; body: weight ink, DEXA
  plate 1 rings + connecting line). Stacked bars: segments = plates 1–3 in
  stack order, folded remainder (`other`) = ink-faint. Weeks in progress keep
  today's 45% ink treatment.
- **Dark-mode plates are the same tokens** — no chart-specific fork. Measured
  (dataviz validator, 2026-08-18): light paper passes as a categorical set
  (worst adjacent pair yellow↔green protan ΔE 7.0 — legal with the mandated
  legend, and stacks never place those two adjacent); dark plate-yellow
  `#C99A2A` sits above the categorical lightness band and will read bright as
  a chart mark. **Accepted with rationale**: a plate must mean the same thing
  on a coach tier dot and a trends series or color stops being one language;
  the device pass judges the glow, and a dark-chart-only yellow step is the
  recorded fallback if it fails there.

### Judgment without color
- Flagged lab observations and HRV days below the floor draw as **open dots**
  (paper fill, ink outline) — the journal's "no verdict/attention" shape turned
  outward — with a mono `!` beside the value and on flagged table rows. The
  low floor itself is a dashed hairline.
- The weekly adherence ribbon is a **sequential ink ramp**: met = ink, partial
  = ink-soft, missed = rule, the in-progress lid = 45% ink over the cell — the
  three-rect painter's stack survives with new fills. Streaks read
  `run N · best M` in mono; the flame emoji retires.
- Overview's focus ribbons reuse the **journal week-mark grammar verbatim**
  (filled/half/open/slashed dots, dash for off) — `WeekMarkGlyph` hoists to
  `core/ui` for it (features never depend on each other; the mark language is
  the system's furniture).
- Stat-tile deltas are signed mono text (`+12% vs 4w`); direction needs no
  color and no glyph.

### Chrome
- Cards → **sections**: display-caps head + 1.5dp ink underline, mono
  sub-label right-aligned in the head, legend as one quiet mono line under it.
- The five-screen switcher → mono-caps tabs with the 2dp ink underline (the
  strip idiom); range selector → mono segments, active underlined; the stale
  badge → faint mono caption (`cached · 4m ago`), same slot, every state.
- Bands (target, Garmin baseline, lab reference) = faint rule wash bounded by
  hairline `rule-strong` edges; guides (8h sleep) = dashed hairlines; grid =
  hairline rules with mono ink-faint tick labels; tooltip surface = paper with
  a `rule-strong` hairline border, no shadow (the calendar-popup rule).
- Pickers (exercise/tracker/panel) and the retry button follow the established
  Logbook form/button patterns.

### Implementation shape (from the 2026-08-18 survey — the seam is deliberate)
- The entire color vocabulary is the `PlotTone` enum resolved in ONE pure file
  (`chart/ChartInk.kt`) plus `ChartTheme`. The re-theme re-answers the
  resolution and the 328-line `TrendsComponents.kt` chrome; the 194 chart
  tests and every builder stay untouched, except the open-dot judgment marks
  (`WARN` gains a hollow style), the `WeekMarkGlyph` focus-ribbon reuse, and
  one retag (usage's single key `STACK_0` → `BAR`, so a one-series card with no
  legend cannot draw a plate).
- **The resolution is keyed by chart: one pure per-chart plan file over a global
  default** (implementation finding, 2026-08-18). `PlotTone` is a *role*
  vocabulary and its roles are chart-ambiguous — eight charts spend
  `PRIMARY`/`ALT`, and on five they are a 7d/28d rolling mean while on three
  (progression's top set, sleep's hours bars, the aerobic proxy's sessions) they
  are the chart's own subject. A single global tone→style map cannot say both,
  and it cannot express this section's own rule that **plates are assigned
  positionally _per chart_** — the same `SECONDARY` role is the first extra
  series on Sleep (plate 1) and the second stack segment on Cardio (plate 2).
  So: `defaultSeriesStyle(tone)` states the common case, and a `ChartInk` plan
  states what a named chart actually draws, complete for that chart's series.
  Style is one `SeriesStyle(ink, mark)` covering color *and* form, so the legend
  swatch is derived from the same plan the canvas draws from and the two cannot
  drift. Every plate-carrying chart is named in the enum even where the default
  already lands right, and one test walks every plan asserting no two series on
  a chart resolve to the same color.
- Known traps: `LocalWellnessPalette`/`LocalModuleAccent` have **silent
  defaults** (a partial flip renders Graphite-dark chrome with Journal amber
  as the primary series — plausible and wrong, so the flip lands only with the
  full restyle); the card wrapper must stay `inline` (Kover); trends.md's
  deviation 2 is rewritten to point here in the same commit.

## Components — Analysis & Tools (Round 4; mockup: `analysis-logbook.html`)

The last two Graphite destinations, so the round that retires Graphite Signal
entirely (user decision 2026-08-19: full scope — Analysis, Tools, then the
retirement as its own phase after device acceptance). Analysis draws no
charts: the design surface is the **markdown report renderer** — LLM-authored
content on paper — plus the run/history chrome and Tools' card stack.
Behavior contracts in [analysis.md](analysis.md) and
[tools-hardening.md](tools-hardening.md) are untouchable except the clauses
this section names.

### Status markers (cross-stack: the wire serves judgment as data)

User decision 2026-08-19: the server serves content with status as neutral
data and **each client owns its representation** — the PWA keeps its emoji
look, Android draws ink. Today's colored status emoji are the model's own
house style (no prompt in this repo asks for them), so the vocabulary is
created, not changed:

- **Three tokens: `[ok]` / `[watch]` / `[act]`.** The wire authority is a
  vocabulary table in ARCHITECTURE.md (landing with the protocol commit —
  ONE atomic commit across server, PWA, Android). The analysis query prompts
  gain an output-contract clause naming the tokens.
- **The server normalizes at read time**: a pure function over
  `response_markdown` in the two body-serving endpoints rewrites the
  recognized legacy emoji/word status forms into tokens. Stored rows stay
  untouched (non-destructive, revisable), every legacy report serves in the
  one format, and the same function absorbs model non-compliance with the
  new prompt clause.
- **PWA**: token → emoji expansion in the same pre-parse slot that collapses
  today (`[ok]`→✅, `[watch]`→🟡, `[act]`→🔴) — the current look preserved,
  and the expansion gets real tests (the collapse never had any).
- **Android**: token → a new status inline in the report model, drawn as
  **ink mark + mono caps word** — filled dot `OK`, half dot `WATCH`, open
  dot + mono `!` `ACT` — the journal shape grammar turned onto content, with
  the marks' spoken words as the semantics. A thin legacy emoji→status
  mapping stays for stale device caches (payload_cache serves pre-change
  bodies after an upgrade); it feeds the same node.
- **Plain `✓` passes through untouched** (among the most common markers in
  the real corpus, and already monochrome ink — it needs no fix). Unknown
  tokens render as their literal text — degradation is readable. Most real
  reports carry no marker at all: unmarked prose is the normal case, not an
  edge.
- This supersedes analysis.md's collapse-regex contract (rewritten in the
  protocol commit, when it stops being true).

### Report renderer

- **Headings** rank against the report's own shallowest level (judgment call
  7) and take one of four faces, so that LLM structure reads as Logbook
  sections. (Owner, 2026-12-08: the earlier ramp set every sub-heading in the
  13sp body face, semibold then medium, and sub-headings read as body text.)

  | Rank (`headingRank`) | Face |
  |---|---|
  | 0, the top content level | display-caps (~15sp) over a `rule-strong` hairline |
  | 1 | `name` (14.5/19sp), ink |
  | 2 | `body` semibold, ink |
  | 3 and deeper | `eyebrow` caps, ink-soft |
- **Spacing** between blocks is one pure function,
  `blockGap(prev, next, topLevel, inListItem)`, and the renderer draws no other
  vertical space between blocks: a heading has no padding of its own above
  it, and the first block has no gap above it. The one exception is the
  thematic break, which keeps `8dp` of its own above and below its hairline
  on top of the gap, as before. First match wins:

  | Case | Gap |
  |---|---|
  | `next` is a rank 0 heading | `LogbookSpace.group` (18dp) |
  | `next` is any other heading | 12dp |
  | inside a list item | 4dp |
  | `prev` is a rank 1 or deeper heading | 4dp (a sub-heading binds to what it heads) |
  | otherwise | 8dp |
- **Quote blocks = marginalia** (italic ink-soft, 2dp `rule-strong` left
  border) — the execution-note treatment: an aside speaking to the reader.
- **Code blocks**: mono between top/bottom hairline rules, no fill, no box.
  **Inline code**: mono with a `rule-strong` underline — no tinted chip.
- **GFM tables = the set-table treatment**: mono cells, faint mono caps
  header over a `rule-strong` hairline, hairline row rules, no cell
  backgrounds or zebra; first column body-face Start-aligned, numeric
  columns End-aligned (table alignment is the caller's statement).
- Lists: en-dash ink-soft markers (the `•` retires) in a 16dp gutter, 4dp
  between items. Ordered lists set mono numbers in one gutter per list: the
  measured width of the list's last marker (the widest, the digits being
  mono) in the `data` style, plus `8dp`. The marker is one line that never
  wraps. No fixed width holds: `10.` in 12.5sp Plex Mono (advance 0.6em) is
  22.5dp wide at 1.0x and wrapped inside the earlier 16dp gutter; it is about
  29dp at a 1.3x font scale; and under Android's non-linear font scaling a
  gutter stated in `sp` grows more slowly than the 12.5sp text it holds
  (`24.sp` is 26.4dp at 1.3x), so only a measurement keeps `10.`, `100.` and a
  list that starts at `998` whole. The gutter is taken before the item text,
  so where the column is narrower than the gutters need (ordered lists nested
  several deep at a large font scale) the innermost marker clips and its text
  gets no width; accepted, reports do not nest that deep. Thematic break = `rule-strong` hairline;
  status lines per the token section.
- Failed report: ink + mono `!` (never `palette.error`); Try Again =
  outlined ink button.

### Run view and chrome

- The Run / Past-reports **pill switcher → the mono-caps tab strip** (the
  trends idiom; pills are an anti-pattern).
- **Query rows go text-only** (user decision: `queryIcon` and its test
  retire — the coach meta-row precedent). Title body 500, description
  ink-soft; the location field takes the NAKED dense-field skin (quiet
  underlined mono); Run = outlined ink button.
- **Progress**: mono elapsed clock over a hairline ink sweep — the accent
  spinner retires. Cancel = quiet ink button (settled, not disabled).
- **History rows**: mark · title · mono time · `✕` delete. Completed =
  filled dot; failed = open dot + mono `!` — never green/red. The delete
  confirm dialog stays M3, rendered through the Logbook adapter.
- Analysis snackbars keep their shell-level collection (the poll must
  outlive every sub-view — analysis.md's design). Do not move them.

### Tools

- The four cards (server status, actions, servers, strap) → **sections**;
  `ToolsCard`'s replacement stays `inline` (it already is).
- `palette.warning`/`palette.error` words → ink + mono `!`; the
  `accent.wash` active-server row → an ink selection marker (the nav
  underline idiom, not a tinted fill); the tonal accent icon button →
  outlined ink; the debug log stays mono; the six AlertDialogs render
  through the Logbook M3 adapter, behavior unchanged.

### Flip, and the retirement (its own phase, after device acceptance)

- **Flip = deliberate four-place edit**: both `WellnessApp` destination
  entries, the GRAPHITE `DestinationContent` branch (with its
  `LocalModuleAccent` provider), the `ShellSystemTest` map, and new
  `analysisIsLogbook`/`toolsIsLogbook` pins.
- **Retirement — LANDED 2026-08-19** (after the device pass accepted the flip;
  Graphite had to still exist in case the pass wanted something back):
  `ShellSystem`/`ShellChrome`
  collapse to one member; `graphiteChrome` and `systemsAreDistinguishable`
  retire as vacuous; `WellnessTheme`, `WellnessDefaults`, `ModuleAccent`/
  `LocalModuleAccent` and the already-unreachable `StubScreen` delete;
  `WellnessDenseField` keeps only the NAKED skin (BOXED/WELL/OUTLINED lose
  their last consumers); **the two live-signal exceptions (`HrBpmChip`,
  `SyncStatusDot`) extract their semantic color pairs into a Logbook-owned
  holder BEFORE `WellnessPalette` deletes** — `WellnessPaletteTest`'s
  semantic assertions move with them rather than dying. The two
  cross-system leaks fix first (`WellnessDenseField`'s NAKED path reads a
  Graphite spacing token; `HrBpmChip` reads `WellnessShape.pill`).
  `design-system.md` retires (deleted); the staleness sweep takes
  `values/themes.xml`'s comment with it.
- Known traps: Tools lives in `:app` (the module with no meaningful JVM
  coverage — watch the Kover aggregate); every new section wrapper is
  `inline`; report content arrives from a server pipeline — synthetic
  examples only in every fixture this round touches.

### Round 4 implementation resolutions (2026-08-19, P1b)

Everything the section above did not settle, decided while building it.

1. **Four pieces of furniture hoist into `core/ui/theme/`** — the round needed
   the same section head and the same tab strip in a *feature* module and in
   `:app`, and features never depend on each other: `LogbookSection` /
   `LogbookSectionHead` (both `inline`, so a caller's capturing `@Composable`
   lambda is inlined rather than compiled into a class Kover's `@Composable`
   filter cannot see past — Round 3's `SectionHead.trailing` finding, not
   repeated), `InkTabRow`, `InkJudgment` + `InkNotice`, and
   `InkOutlineButton.quiet`. Trends keeps its own copy of the head and the strip
   for now: Round 3 is **device-accepted**, and re-drawing an accepted surface to
   remove a duplicate is a risk with no user on the other end of it — the
   collapse belongs to the retirement phase, with the rest of the sweep.
   Journal's head stays its own either way (its measurement order is deliberately
   the reverse — resolution 8 of Round 2).
2. **`InkJudgment` is the judgment vocabulary in ink**, and it is one vocabulary:
   the report body's status markers and the history rows' verdicts are the same
   four shapes (filled, half, open, faint-open) drawn from one place. P1a's
   private mark drawing retires into it — which also moves that drawing code out
   of a counted module and into the Kover-excluded theme package, where the rest
   of the system's geometry already lives.
3. **`InkNotice` is the one shape for "read this line"**, and it replaced every
   `palette.error` and `palette.warning` on both destinations: the mono bang in
   its own gutter, the sentence in ink beside it, the bang dropped from the
   spoken node. A failed ping, a failed query, a strap warning, a bad URL and a
   disabled module are all it now.
4. **The header eyebrow is derived, not the module's name.** The mockup draws
   `ANALYSIS` twice — eyebrow and display title — which on a device reads as a
   bug. The eyebrow carries what the tab in force is standing on instead
   (`4 QUERIES`, `12 KEPT`, `RUNNING`, `REPORT`), which is the journal header's
   own rule; the section heads keep the mockup's counts as their qualifiers.
5. **The location field sets in the body face, not mono.** The mockup draws it
   mono because it drew it inside a row of values; principle 3 says numbers are
   mono and words are sans, and a town is words. It keeps the NAKED skin, a
   mono-caps label above it and a `ruleStrong` hairline under it — an empty naked
   field with no rule is not visibly a place to write.
6. **Inline code's underline takes the text's own ink.** Compose's `SpanStyle`
   has no colour for its decoration, so the mockup's `rule-strong` underline
   under ink text is not expressible in one span. Accepted rather than worked
   around: the alternative (setting the code itself in ink-soft) fades the one
   run on the line that is a literal value.
7. **A heading ranks against the report's own shallowest heading**, not against
   its absolute level (`topHeadingLevel` / `headingRank`, both pinned). A model
   that opens its outline at `##` means by it exactly what one opening at `#`
   does, and ranking absolutely would set the second one's sections in the
   third-tier face for no reason the reader can see.
8. **Tools takes no display title.** Every other destination has one because it
   has one subject; Tools is five unrelated sections, and a 34sp `TOOLS` over a
   17sp `SERVER` would be a title for the tab bar's benefit rather than the
   reader's. The section heads carry the page.
9. **The active row is ruled under in ink** — the nav-underline idiom, in the
   server list and on a capturing strap alike — with a mono word beside the
   name saying the state: `ACTIVE` on the server row, `CAPTURING` on the strap
   row (its state is not "active"; the word says what is true). The wash it
   replaced was also the *only* thing marking the row; the word means the
   state now survives being read aloud. (The strap half arrived in the review
   round — the first cut ruled the strap row and labeled only the server's.)
10. **ink-faint is a ghost tier, not a prose tier** (Round 4 device pass, dark
    mode). Dark `inkFaint` measures 2.56:1 *by design* — ghost values recede —
    and the first cut spent it on sentences: the report table's header row,
    the tools build stamp, every italic empty-state and hint line, the history
    `✕` control. On dark paper they read as barely-there. The rule the pass
    produced: **text meant to be read sets in ink-soft or above; a control
    keeps the 3:1 non-text floor; ink-faint keeps ghosts, unfilled marks,
    placeholders, and the deliberate in-flight/inactive recede** (a submitting
    query row, an inactive tab — transient or duplicated states, not reading
    material). Empty states keep their italic (the quietness) and take
    ink-soft (the legibility). Coach/journal/trends carry the same italic
    ink-faint empty-state pattern from their accepted rounds — aligning them
    rides the retirement phase's consistency sweep, not this fix round.
11. **The in-flight history row stacks its trailing cluster** — status word
    over timestamp, End-aligned. Side by side, the two unweighted texts
    out-measured the weighted title and crushed it to a letter column: the
    Round 1 Rows-measure-unweighted-first lesson, relearned on a device.

### Round 4 retirement resolutions (2026-08-19, P3)

The judgement calls the retirement itself needed.

1. **The live-signal exception gets its own file, not a corner of the palette.**
   `LiveSignalColors` (`core/ui/theme`) holds four colours — `live`, `waiting`,
   `attention`, `idle` — and has exactly two consumers, the HR tone dot and the
   sync dot. Naming them for the *reading* rather than for Graphite's semantics
   (`success`/`warning`/`error`/`syncIdle`) is the point: they are not a semantic
   palette that anything else may reach for, they are the instrument lights on a
   page that otherwise judges in ink. The values came across unchanged but were
   **re-measured against Logbook paper** rather than inherited on faith — all
   four clear the 3:1 graphical floor in both modes (the tightest is dark `idle`
   at 3.78:1). `LiveSignalColorsTest` carries the assertions;
   `WellnessPaletteTest`'s 4.5:1 *text* assertions deliberately did **not** come
   with them, because under Graphite these colours were also drawn as words and
   on paper they are only ever dots.
2. **Both dots resolve their mode from `LogbookTheme.palette.isDark`**, not from
   `isSystemInDarkTheme()`. The two used to disagree, for a good reason that
   expired: reading the system setting was how a component shared by both design
   systems avoided a Graphite local that would answer `DarkPalette` by default.
   With one theme, the theme is the authority — and a theme told to be dark on a
   light device now gets a dark-mode dot instead of a light one on dark paper.
3. **`DenseFieldSkin` collapses out of existence, not down to one member.** All
   twelve callsites passed `NAKED`; `FILLED` had already lost its last consumer
   (journal config wears the bare field like everything else). A one-member enum
   is the same vacuousness the shell's `ShellSystem` had, so the parameter goes
   with the branches, and `DenseFieldHint`, `columnHeaderStyle()` and the well
   fill go with them. The component **keeps its name** — `Wellness` is the app,
   not the retired system, and the historical specs that describe it by that name
   are describing it correctly.
4. **The trends strip adopts `InkTabRow`'s 2dp of tab padding.** Trends drew the
   first copy of the strip (Round 3); Round 4 hoisted the shared one and gave it
   2dp of horizontal padding per tab, so the active rule has a little air rather
   than ending exactly at the word. Collapsing the duplicate adopts that: with
   the strip's gap at 14dp instead of trends' 18dp the **words do not move at
   all**, and the only rendered difference is the active tab's underline running
   2dp past each end. Recorded rather than silent, because it is a change on a
   device-accepted surface — a deliberate refinement, not a regression, but the
   next device pass should see it named.
5. **The ink-faint sweep reached one file outside its stated scope.**
   `ServerRecoveryScreen`'s reassurance sentence ("Nothing has been synced or
   changed…") is prose in `:app` that neither Analysis nor Tools' fix round
   covered. It is the screen a failed server resolution leaves you on, which is
   the worst place to have a sentence you cannot read.
6. **Chevrons are controls, and controls keep 3:1.** The three expand/dropdown
   glyphs (coach's accordion, journal's select field, trends' metric picker) moved
   to `inkSoft` for the reason the analysis history's `✕` did in fix round 1: a
   glyph that identifies a control is non-text contrast, not decoration. A
   *disabled* control keeps `inkFaint` — an inactive component is exempt, and
   fading is how it says so.

## Motion (amendment, 2026-08-21 — the system's first motion rule)

Added by the cardio guide, which is the first surface in this app that draws
something *while it happens*. Nothing in Rounds 1–4 moved on its own: every
animation in the tree is a transition between two states a user asked for
(the accordion's expand, the sheet's slide), and the one component that ever
ran a continuous clock — `SyncStatusDot` — carries a comment recording what
that cost. The motion rule is what makes a live instrument legal without
reopening that.

The rules themselves — only user-asked transitions animate, a live display
ticks in discrete one-second steps from one clock per surface that lives only
while composed, and a live chart's axis never re-fits — are the mirror's Motion
section in [`docs/conventions/logbook-design.md`](../../docs/conventions/logbook-design.md).
What wellness binds them to:

1. **The cardio guide is the live surface.** One clock drives the whole overlay,
   so every number on it changes on the same step; a value that slid between two
   readings would be drawing a measurement nobody took.
2. **The clock is a `LaunchedEffect` keyed on the composition and nothing
   else.** This is not an optimisation: a permanent frame clock standing beside a
   `KEEP_SCREEN_ON` flag is a battery contract, and the composition is the only
   lifetime that cannot outlive what the user is looking at.
3. **The guide's domain is fixed once per session from the plan**, not from the
   data. Scrolling is the only motion permitted inside the plot.
4. **Geometry stays pure, ink stays in the painter.** The motion is a new
   `nowMs` handed to the same pure model function (the `PlotModel` → `drawPlot`
   seam), never state accumulated in a composable. Nothing about *what moves* is
   decided below the model.

## Components — Cardio guide (amendment, 2026-08-21)

A full-canvas paper overlay over the Coach day, drawn while a strap capture is
delivering: the live HR trace against the plan's target band. Its committed
contract is [cardio-guidance.md](cardio-guidance.md) — this section only records
what it adds to the design system's own vocabulary.

- **The header grammar** (binding user feedback, and the reusable part): between
  a title and an instrument, **one type size per line** — a mono-caps context
  line, then the live numbers on **one shared baseline** at fixed Start/End
  edges, then their small mono-caps labels in the same columns. No number's
  position may depend on a neighbour's text width; the numerals are mono, so
  they tick in place. The one size the ramp does not name — the arm's-length
  numeral — is a `copy()` at the callsite, per the `LogbookTypography` two-forms
  convention, not a ninth role.
- **Bands, grid and dashes are the Trends vocabulary verbatim**: faint `rule`
  wash bounded by `ruleStrong` hairlines, hairline gridlines with mono
  `inkFaint` tick labels, the guide dash for a reference line. The one addition
  is the **open-edged band**: a floor-only target is open-topped and a
  ceiling-only one open-bottomed, and the missing hairline *is* the instruction
  — unlike a Trends band, which clamps a missing bound to the plot edge.
- **Judgment stays ink** (Variant A, user-chosen 2026-08-21): a reading outside
  its target is an **open dot** plus the mono `!`, on the chart and beside the
  readout. The live-signal exception keeps its closed consumer set — the only
  colour on this screen is the strap's own `HrToneDot`, meaning what it has
  always meant.
- **The session strip** is a new mark: one block per segment across the whole
  ride — solid ink for the one being ridden, solid faint behind it, outlined
  ahead, **outlined and dashed** for time appended mid-session — with a cursor
  hairline. The dash means what the Trends means made it mean: derived, not
  planned.
- It is one caption and one picture, so it is **one semantics node**; the chart
  is another, carrying what the instrument *reads* rather than what it looks
  like. The drawn/spoken pair convention is `GuidanceNotation`'s, which is
  `CoachNotation`'s.

## Behavior

- All new rendering decisions (plate assignment, legend order, eyebrow state,
  tally counts, calendar marks, ghost footer strings) derive in **pure state
  code** (`CoachUiState` + helpers), unit-tested — composables stay thin.
- Plate assignment is per-workout and positional: distinct exposure strings in
  order of first appearance across the day's exercises.
- Any new layout-wrapper composable is **`inline`** (Kover capturing-lambda
  trap; `CardSurface` precedent).
- No sync, store, gate, or hook logic changes. Existing behavioral tests stay
  green unmodified.

## Tests

- **`LogbookPaletteTest`** (`:core:ui`): programmatic contrast, both modes —
  ink ≥4.5:1 and inkSoft ≥4.5:1 on paper; inkFaint ≥2:1 (documented ghost
  exemption); every plate dot ≥3:1 on its paper (final token values pinned
  here); all tokens fully opaque.
- **Coach state pins** (implemented across `CoachNotationTest`,
  `CoachUiStateTest`, `WorkoutHooksTest` and `:core:data`'s
  `CoachProgressTest`): positional plate assignment (order of first
  appearance, repeat exposures share a dot, 5th+ → ink, legend order with
  **verbatim strings** — all uppercasing happens at render, one casing
  convention for eyebrow and legend alike, per `CoachNotation`'s KDoc),
  eyebrow state matrix (past/future/today-ready/in-progress × hook state —
  only FIRED/LOCKED or logged data count as started — × hook-time
  present/absent/unparseable), tally-mark counts per widget type, calendar
  ink-mark mapping, ghost-footer provenance strings keyed on whether any
  ghost is still showing (so a half-logged past table still names its faint
  values), start-time bookkeeping (adopted only with the state it arrived
  with; cleared on retry, undo, session change).
- Gate: `./gradlew testDebugUnitTest :koverVerifyAggregated --no-build-cache`
  (≥85; the root task only, per `../docs/conventions/android.md`, Coverage);
  `./gradlew build assembleDebugAndroidTest` separately. Never module-scoped
  or `--tests`-filtered runs.
- Visual acceptance: APK on device per delivery phase (the design's actual
  gate), both themes.

## Dependencies

Three bundled OFL font families (resources only — no new libraries). Nothing
else new.

## Open Questions

1. Today-not-started eyebrow wording — `TODAY · READY TO LOG` proposed above.
2. ~~Exact adjusted plate token values (light yellow, dark blue)~~ — **resolved
   in Phase 1**: light `plateYellow` `#A87C1F` (3.61:1), dark `plateBlue`
   `#2F6BBC` (3.44:1). Measurement also forced two tokens the table had not
   flagged: `inkSoft` and `inkFaint` are now cut per mode (see Contrast
   resolutions). All four are pinned by `LogbookPaletteTest`.
