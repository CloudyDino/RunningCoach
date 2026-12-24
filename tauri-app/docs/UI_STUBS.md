# UI stubs

The desktop and browser entry points inject the same `Services` implementation from `packages/ui`.
It makes no network requests and never retains a submitted key or OAuth token. Changes last for the
life of the running app; the remember checkbox records a session preference, not credentials.
The fixture clock is 9 December 2026, the clock used by Kotlin's `ScreenshotsTest`; screens read it from
`AppState.today` (Kotlin `AthleteClock`), never from a constant.

## Boundary shape

`Services` (`services/types.ts`) is the holder layer. Every intent is async, so each can become a Tauri
`invoke` or a Wasm call unchanged. State is pushed through `subscribe` as one `AppState` carrying
holder-shaped state modelled on Kotlin's `*State` classes: `dashboard` (`DashboardState`, a `Loadable`),
`calendar` (`CalendarState`: month, folder, weeks with done/planned/missed figures, the selected entry),
`generator` (`GeneratorState`: draft, field errors, anchor, history weeks and the preview with VDOT,
notices, checks and per-workout loads), `suggestions` (`SuggestionsState`: filter, plan, groups, Away
periods with their affected workouts, injury, the Realign suggestion), `realign` and `timeOff`. Holder
state lives in the service per athlete, above the tab switch, as Kotlin's `ConnectedShell` scopes its
holders, so the plan draft, the Suggestions filter and the Calendar month survive a tab change.

Screens hold only view state (open dialogs, touched fields, focus) and import nothing from `services/`
but types. Only `services/` modules are replaced when the real backend lands:

| Stub module | Stands in for | Future owner |
|---|---|---|
| `services/stub.ts` | Every intent and the per-athlete holder world | `ConnectedSessionServices`, the holders, Tauri commands |
| `services/projections.ts` | Dashboard, Calendar, Suggestions, season, Fitness zones and time-off projections | `DashboardHolder`, `CalendarHolder`, `SuggestionsHolder`, `Season`, `FormZone`, `TimeOffHolder` |
| `services/generator.ts` | Generator defaults, validation, fitness anchor and a synthetic preview (VDOT 41.1 or 42.1, 12/12 checks, minutes × intensity loads, the marathon readiness notice) | `GeneratorDefaults`, `GeneratorRequest`, `FitnessAnchorLabel`, `runningcoach-domain` generator and `PlanVerifier` |
| `services/readinessFixtures.ts` | A fixed snapshot of each athlete's readiness | `runningcoach-domain` `WellnessReadiness` (already ported) |
| `services/fixtures.ts`, `services/random.ts` | The synthetic world and fixture clock | intervals.icu through `runningcoach-data` |

Each builder and intent carries a `// BACKEND:` comment naming its replacement.

| UI boundary | Stub behavior | Future owner |
|---|---|---|
| Sign-in, logout, replace key | Fixture-only screenshot simulation; production A1–A3 own API-key and desktop/browser OAuth connect, restore, replacement and keep/clear | `ConnectHolder`, `runningcoach-data` credential store and OAuth adapters |
| Athletes | Synthetic roster, lookup by id, add/remove/switch | `ConnectedSessionServices`, `runningcoach-data` |
| Dashboard | Activities, fitness/fatigue, wellness and calendar summaries | `DashboardHolder`, `runningcoach-data` and `runningcoach-domain` |
| Calendar reads/edits | Workout snapshots, done/missed/off-target states, move/swap preview with week volumes and warnings, delete (no undo, as in Kotlin) | `CalendarHolder`, `CalendarMoves`, `CalendarDeletes`, `runningcoach-domain` |
| Time off, spans and injury | Inclusive date ranges, availability and resolution | `TimeOffHolder`, `SpanEditorHolder`, `AwayPeriodsHolder` |
| Plan builder and writes | Synthetic preview, Create only / Create and apply with the replace review, refusal of an existing folder name, goal edit (from Suggestions) | `SharedGeneratorHolder`, `SharedReplaceWrite`, generator and verifier in `runningcoach-domain` |
| Suggestions and threshold | Review, accept/reject, calendar mutation and receipts | `SuggestionsHolder`, `AcceptService`, `runningcoach-domain` and `runningcoach-data` |
| Realign and Away | `previewRealign` returns a proposal token; `realign(token)` applies exactly that proposal, refusing it if the plan changed since. Rewrites the applied plan in place from tomorrow | `RealignHolder`, `Realigner`, `AwayRule` |
| Preferences | In-memory units, theme, form display and ceiling | `runningcoach-data` preferences |
| Events, locking and recovery | State subscription, latency, serialized writes and simulated recovery | `AppEvents`, `LockState`, calendar/plan/accept recovery |

## Fixtures

`services/fixtures.ts` mirrors `ScreenshotsTest`'s synthetic athletes:

- Alex Rivera's history comes from a port of Kotlin's seeded `Random(7)` (`services/random.ts`), so weekly
  run totals (28, 25, 34, 20, 32, 16, 27, 32, 24, 30, 30, 27, then 3.9 mi this week) and each run's pace
  and heart rate match the oracle.
- Plan workouts carry Kotlin's structured steps (`workoutSteps.ts` formats them), which give the drawer's step rows,
  paces, distances and durations ("2 × 15 min T" is 8.0 mi, 1:08:23).
- Readiness is a fixed snapshot of Kotlin's `WellnessReadiness` output (`services/readinessFixtures.ts`);
  the TypeScript copy of the rule was deleted, since the Rust port replaces it.
- A Realign suggestion is open whenever a plan is applied, so the Realign card shows on Suggestions as
  Kotlin's does for that suggestion. "Follow intervals.icu" form display uses a per-athlete fixture flag.
- Spans are Kotlin's: an older trip, the 12–15 Dec "Family trip" holiday, the 23–29 Dec family visit
  (away) and the 11–15 Jan 2027 conference (limited to 45 min).
- Jordan Kim's plan has an unknown method, so its drawer shows Kotlin's disabled Move to… and Delete
  workout with their notes. Kotlin's own fixture plan has an unknown method; Alex's keeps a known one here
  so move, swap and delete can be exercised.

Use `?scenario=sign-in`, `loading`, `empty`, `error`, `pending`, `locked`, or `no-plan`.
`error` fails the first read so retry can be exercised. These scenarios do not reproduce the
real services' transactional guarantees or rule and generator results.

## Screenshot comparison

Render the Kotlin `ScreenshotsTest` in an archived scratch checkout. Use `npm run build` in
`tauri-app`, then run `npm run preview -w runningcoach-web -- --port 4273 --strictPort` and
`npm run preview -w runningcoach-desktop -- --port 4274 --strictPort` in separate terminals.
With Playwright Chromium and ImageMagick installed, run
`node web-tests/capture.mjs <Kotlin screenshot directory> <output directory>`.
Comparison PNGs put Kotlin on the left and Svelte on the right. The phone agenda images are
Svelte-only; this desktop Kotlin screenshot suite has no corresponding phone calendar fixture.

The comparison covers both themes, all five tabs, sign-in, a workout move check and the
720 px Dashboard (16 pairs). Layout, copy and data correspond for the Dashboard, Calendar, the
move check and the New plan page. Remaining known differences:

- Dashboard: the oracle's default render uses the plan variant of the season card (no race goal)
  and a "For information" suggestions summary; the stub's Alex has a race goal and actionable
  suggestions, so the race variant and suggestion rows show instead. Fitness and Form values are
  representative.
- Calendar: the drawer shows a Time row for every planned workout; Kotlin shows it only when the
  workout carries a duration. The oracle's main render has no away periods; the stub's family
  visit is hatched as in Kotlin's availability render.
- Plan: the stub fills the weekly ceiling from settings (47 mi), where Kotlin leaves it blank;
  generation, pace targets, VDOT, checks, "Est. load" figures, readiness notices and projections are
  synthetic.
- Realign: the verdict, chart and biggest changes follow Kotlin, but proposals, notes, failing
  checks and the realigned goal are synthetic.
- Suggestions still uses small synthetic groups with a modal review; Kotlin's inline review cards,
  Away period cards with their per-day diffs, "Copy for AI" and the keyboard hints row aren't
  ported yet. Settings has additional fixture spans, and the inactive AI provider controls are
  not ported.
- Screens show representative states, not all 117 Kotlin fixture states.

## 2026-12-23 — F4 adapter boundary and unavailable ownership

The production desktop and web entry points no longer construct `StubServices`. Desktop uses the
narrow Tauri bridge, and web loads the generated Wasm module through `WasmServices`. Both use the
same subscribe-before-snapshot, monotonic generation/revision merge and scrubbed error adapter.

Every `keyof Services` member belongs to exactly one slice in `services/ownership.ts`. F4 owns
`subscribe`, `refresh` and `recover`; all other members remain the later slice's explicit
unavailable state until that owner registers a real contribution. An unavailable call emits
`UNAVAILABLE` for the UI and rejects; it cannot retry, use a scenario or fall through to fixture
data. The old `releaseLock` member and no-ID release button are removed; recovery now accepts one
exact `{ pendingId, action, attestation? }` request.

The synthetic scenarios remain for test evidence only. Playwright builds a dedicated `fixtures`
entry for both shells, so the test world is not imported by either production Vite entry. The
pending/locked assertions now verify that only exact-row recovery is offered and that the old
shell release button no longer exists.

## 2026-12-23 — Slice 03 batch 1a plan read state

`Plan.svelte` accepts revisioned holder-shaped drafts and projected preview DTOs through an
injected `PlanReadBridge`. The fixture entry still uses `StubServices` for its synthetic world, but
`updateDraft` now follows the same `{selectionEpoch, revision, draft}` stale-edit contract. Plan
types, method-specific volume units, invalid text, preview states, checklist rows and chart inputs
render without domain calculations in the screen.

Production `AdapterServices` stays unavailable until a concrete Plan read bridge is registered, so
fixture data cannot reach desktop or web production. All Plan write members and Realign members
remain 03-owned and unwired; the plan record/details codec remains wholly owned by batch 1b.

## 2026-12-24 — Slice 03 batch 2 checked write foundation

The app now owns the reviewed direct and browser-journal Plan create/apply machinery, receipts,
verification and F4 recovery handler. The Plan screen does not route `createPlan` or `reviewReplace`
to that code yet: those production service members still deliberately return unavailable, as do
goal, ceiling and Realign. The fixture's write rows therefore remain test-only and cannot enter
the production adapter. Recovery's Plan panel consumes a checked exact-step challenge before
offering `sendAgain` or release.

## 2026-12-23 — Slice 04 B: Calendar read bridge

The production desktop and web `Services` now route the 04-owned `showMonth`, `selectFolder` and
`selectEntry` members to the real Calendar holder, with an internal `calendar_refresh` contribution
in 00's refresh fan-out. Holder snapshots carry folders/method labels, read notices, metre-based
month projections, opaque selection and revision scope; unavailable 03 records remain a typed plan
settings notice rather than fabricated data.

The Calendar Svelte screen still consumes its owned UI projection and fixture stub. Batch C will
map the real read snapshot into the visible grid/agenda/drawer, fix the duration/unit differences,
remove the Calendar read stub bodies, and add the Calendar read Playwright/screenshot assertions.
No Calendar write route changed: 05-owned move/delete/span members remain unavailable.

## 2026-12-24 — Slice 04 C: real Calendar read projection

The visible Calendar no longer consumes `calendarState` or `StubServices` read intents. Desktop
and web fixture entries now drive `CalendarStateV1` through `AdapterServices`'s real 04 bridge,
and `Calendar.svelte` projects only that read DTO. The old `StubServices` `showMonth`,
`selectFolder` and `selectEntry` members reject as unavailable; their compatibility state
remains fixture-only for unrelated screens.

Workout/span detail, grid and agenda use real-shaped keys, metres, nullable duration, status,
activity, structured-step and notice fields. Time rows appear only when a duration exists, and
duration-only workouts use time in the chip instead of a fabricated distance. Move, delete and
availability controls are disabled with an explicit “not available yet” explanation; the
screen does not invoke 05 routes.

Screenshot captures include `dark-1440-calendar-drawer`, `dark-960-calendar-overlay`,
`light-1440-calendar-offtarget`, duration, availability and the Svelte-only dark phone agenda.
Slice 10 must run `capture.mjs` with the complete Kotlin screenshot directory and retain the
comparison output; this checkout only contains the two older Calendar documentation images.

## 2026-12-24 — Slice 04 final: validated plan-record reads

Desktop and web now construct Calendar with 03's `SharedCalendarPlanReads`; the production read
path no longer falls back to an unavailable plan-record reader. Method labels, authoritative moved
links, complete deletions and prior-plan origin come only from records bound to the connected
owner, selected athlete and owner folder. Missing, foreign, malformed or unreadable records leave
live events visible and the plan settings unknown; an explicit no-plan selection is not reported as
unknown settings. Month changes rerun the scoped plan-record read for newly returned event IDs.

`FixtureCalendar` remains presentation-only. Its prior-origin marker is now derived from the
selected/applied folder relationship rather than always false; `SharedPlanRead` and production
composition are covered by Rust/native tests instead of treating the fixture as backend evidence.

**Coverage owed by 05.** 04 C removed four Playwright journeys that exercised stub writes, because
the read-only screen no longer offers those actions. 05 C–E must restore equivalent journeys
against the real routes (not stubs): "calendar swaps, deletes and restores a workout; navigates to
today" (restore the month/Today navigation part is already in `calendar-read.spec.ts`), "calendar
moves and deletes a loose workout and saves a time-off span from a day", "desktop pointer drags a
workout and marks a time-off range" and "phone agenda lifts a workout only after a touch hold".

## 2026-12-23 — Slice 03 batch 1b: record-aware read seams

The replacement plan-record/details codecs and `SharedPlanRead` are implemented without changing
the production UI route. The 1a Plan reader now receives validated applied-plan context when its
read bridge is installed, and 04 has an injectable `SharedCalendarPlanReads` adapter for method,
move/delete and prior-plan data.

`CalendarHolder::from_session` intentionally still uses `UnavailableCalendarPlanReads`; this batch
does not flip Calendar's visible plan wiring. Every Plan write and Realign member remains
unavailable, and no plan recovery handler, commissioning-enabled write or write command was added.

## 2026-12-23 — Slice 05 A: checked availability contract

`Services` now exposes one 05-owned `openSpanEditor` ticket issuer and typed `saveSpan`,
`deleteSpan` and `resolveSpan` refs/results. The shared fixture service consumes the same shape so
Calendar, Settings and Suggestions no longer pass a raw span mutation as the public production
contract. `AdapterServices` accepts an optional `AvailabilityBridge` for later composition, but
neither desktop nor web supplies one in batch A: all four routes emit `UNAVAILABLE`.

Calendar read span DTOs retain external identity, sport limits and strict fresh report state for the
later editor/recovery holders. The fixture paths are evidence only; no production mutation can fall
through to them, and the ticketed commands remain disabled until batch B registers the commissioning
probe and operation gates.

## 2026-12-24 — Slice 05 B: Calendar edit capability

Calendar now publishes one typed explicit-action capability:
`loading`, `ready`, `needsMethod`, `missingPlanContext` or `storageUnavailable`. Native and web
`prepareCalendarEdit` / `chooseCalendarMethod` routes are wired through the Calendar bridge and
narrow Tauri/Wasm commands. They bind to the committed entry/revision and athlete selection, use 03's
live record context and strict time-zone validation, and never mutate upstream data.

The browser owner store registers 05 A's availability commissioning probe as enabled and supplies
F6 readiness plus journal-conflict status to the gate. Missing/unreadable history refuses
eligibility; `chooseCalendarMethod` stores no history and is only an ephemeral server-owned choice
for a verified external owned folder. Move, swap, delete, save/delete/resolve span and all C–E UI
actions remain explicitly unavailable.

## 2026-12-23 — Slice 01 A1 API-key adapter boundary

Production Tauri and Wasm entry points now own API-key sign-in, offline restore, key replacement,
and logout keep/clear through the real `SignInHolder`; these three `Services` members are no
longer unavailable in production. The connected shell receives sanitized connection/auth fields and
advertises only Settings as available. Dashboard, Calendar, Plan and Suggestions remain explicit
unavailable states rather than falling through to fixture projections.

The Sign-in/logout/replace-key **fixture rows** remain usable only in the `fixtures` Vite entry
for the existing screenshot and UI suite. Athlete lookup/add/remove/switch and Athlete summaries
remain future 01 work; the Athletes row is still pending. The real Playwright build is separate again
(`wasm-test`) and uses generated Wasm plus the synthetic loopback provider rather than
`StubServices`.

## 2026-12-24 — Slice 01 A2: desktop OAuth is real

The desktop production `OAuth` form route now uses the trusted Rust loopback opener,
`SignInHolder::finish_oauth`, the real `IntervalsClient` exchange/profile calls and Tauri's
allowlisted start/cancel commands. The web OAuth route and remembered startup behavior remain
explicitly unavailable until A3. Fixture OAuth still exists only in the fixture Vite entry;
neither production entry can fall through to it.

## 2026-12-24 — Slice 01 A3: browser OAuth and Remember are real

The production web route now uses the versioned `rc.oauth-pending` redirect record and the
real Wasm `finish_oauth`; it scrubs provider callback fields before validation and refuses to
mount any UI if the core cannot load. Remember is persisted immediately through the real
01 bridge, including while signed out. The fixture sign-in rows are still test-only, while
athlete management and summaries remain future 01 work.

## 2026-12-24 — Slice 07 B1: real Settings display intent

Production desktop and web adapters now own the 07 `setPreferences` member through a typed
Settings bridge. `DisplayPreferencePatch` contains only units, theme and the Form display override;
the settings holder persists through `PreferencesServices`' display resource, derives effective
Form from the connected owner profile, and returns validated ceiling fields for presentation.

The new 07-owned `setCeiling` member and both platform command/export names are present, but remain
explicitly `UNAVAILABLE` until 03 batch 3 delegates it to the ceiling writer. `Settings.svelte`
keeps the Save ceiling control disabled with that reason and does not route the value through
display persistence. Account, athlete and logout controls remain 01-owned and fixture mutation
support for them is unchanged. `flows/settings.spec.ts` pins display-only saves, the disabled
ceiling route and retained account composition.

## 2026-12-24 — Slice 07 B2: shared time-off policy

The Settings list no longer uses the generic `projections.ts` time-off bucket. Its fixture path
projects deduplicated Calendar read spans into checked rows, groups them as current, past 90 days
and older, and carries row-level pending recovery from exact pending IDs. Legacy injury-tag text is
not interpreted as report ownership.

`SpanForm.svelte`, Settings deletion and Suggestions resolution now share `spanEditor.ts`:
opening always begins at 05's ticket issuer, while save/delete/resolve are produced only from that
ticket's intent or checked row ref. The holder preserves untouched cap seconds and custom names,
while touched caps use whole minutes from 1 to 600. 05 still owns all writes and production
availability routes remain `UNAVAILABLE`; fixture calls are evidence-only. The synthetic Settings
“Add away period” action is removed, leaving Calendar as the normal entry point.
## 2026-12-24 — Slice 02 B analysis and summary contract

Dashboard, Suggestions, sidebar flags and Form remain on their existing unavailable/fixture-only
boundaries. Batch B adds the real app-layer read context, fresh fingerprint recheck and one
per-athlete summary publisher, but intentionally exposes no Svelte service or public command yet.
No `// BACKEND:` Dashboard/Suggestions row is retired by B; batch C/D owns the visible Dashboard,
and 01/06 own their respective subscriber and page wiring.

## 2026-12-24 — Slice 02 C Dashboard projection and adapters

Dashboard no longer depends on fabricated paces, readiness, Form, fitness or suggestion summary in
the real desktop/Wasm adapter: both consume `DashboardStateV1` through the optional Dashboard
bridge and B's one summary publisher. Nested workout steps, current paces, split uncertainty,
elapsed/moving time and absolute/percent Form remain explicit in that DTO. The fixture entry keeps
the existing synthetic Dashboard solely for screenshots and local UI coverage.

Production still does not advertise the Dashboard tab: `availableTabs` is `["Calendar",
"Settings"]` (or `["Settings"]`) until 01 A1–A3 is integrated. That is the only intentional route
gate. Adding `"Dashboard"` alongside the authenticated tabs will enable the already-wired screen;
there is no stub fallback behind it.
