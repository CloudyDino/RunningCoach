# Full static web app specification

Status: proposed implementation, 6 December 2026. This replaces the earlier
hosted-backend recommendation: the chosen product is a full-parity static
site, with data on one browser/device and no application server.

## Goals and release

The read-only web release intentionally requests the full OAuth scopes so
editing can be enabled later without another sign-in. This accepts the risk
that a leaked token can write even though the read-only app cannot.

Deliver the full RunningCoach experience in a browser using Compose
Multiplatform Wasm and direct intervals.icu API access. The RunningCoach web
app and desktop app are equal ways to use the product: the web app must look
and behave like desktop. Preserve desktop behavior, existing files, keyring,
tests and installers.

Publish incrementally at the existing GitHub Pages URL, without a separate beta
site. The first release is read-only Dashboard and Calendar, after local
verification and review; disable all editing and direct users to the desktop
app. Add features to that same site only when their relevant safety and
verification gates pass. Work can be tested locally and in CI before release.

Non-goals: a backend, cloud sync, automatic sharing between devices,
concurrent editing from multiple browsers/devices or offline writes. The
single-device constraint and the need to export safety records must be visible.
No app can guarantee exclusion of edits by intervals.icu itself, another
integration or a separate desktop process.

## Architecture

```mermaid
flowchart LR
  W["Browser: Compose Wasm UI + shared rules and services"]
  I["intervals.icu /api/v1"]
  D["IndexedDB: preferences + safety records"]
  S["Browser credential storage"]
  W -->|"HTTPS Basic or Bearer"| I
  W --> D
  W --> S
  X["Desktop: Compose JVM"] -->|"HTTPS Basic or Bearer"| I
  X --> P["Local JSON + OS keyring"]
```

Port the domain, application services, DTOs and shared UI to KMP source sets
incrementally; inject platform storage, time, networking, dispatchers, locking
and logging. Desktop-specific implementations and native packaging remain JVM.
Use a browser-compatible Ktor Wasm engine or adapter, established by an
actual build: [Ktor 3.6.2 lists CIO for WasmJs](https://ktor.io/docs/client-engines.html);
the `Js` engine is listed for JS, not WasmJs. Do not send the JVM `User-Agent`
header from browser code. Use same DTOs and preserve error/retry semantics.

## Authentication and API access

- Offer intervals.icu OAuth sign-in using a public client with PKCE and no
  client secret, alongside API-key sign-in using Basic `API_KEY:<key>`.
  Reuse the shared OAuth flow when it lands, with a browser redirect and
  Bearer access to the API. The redirect URI, token endpoint CORS and the
  complete flow must be verified before release;
  do not infer a working flow from preflight responses.
- Use unpredictable per-attempt state and PKCE verifier values, reject
  mismatched callbacks and remove callback parameters from browser history
  promptly. Never put tokens, API keys or the verifier into URLs, logs,
  exports or the public bundle. Credentials are session-only by default;
  "Remember me on this device" is an opt-in checkbox, off by default, with no
  warning. Disconnect, sign-out or unticking removes the saved copy.
- A browser has no OS keyring. Same-origin scripts can access application
 data and credentials in memory or storage. Persistent browser credentials
 are weaker than desktop keychain storage. A compromised deployment, XSS,
 malicious extension or shared device
  can expose credentials and training/health data. Use a restrictive CSP,
  dependency pinning, HTTPS, no third-party scripts or telemetry by default,
  explicit forget controls and documented residual risk; browser-side encryption
  with a locally available key is not a substitute for a keychain.
- GitHub Pages project sites share an origin. CSP `'self'` and browser storage
  are origin-wide, and a service worker may control paths within its permitted
  scope. Other scripts on that origin can access saved credentials and IndexedDB
  safety records and potentially interact with an open app session. Review
  all content served on the origin before deployment. The app
  refuses to start under a service worker (it registers none), but a hostile
  worker serving the page can bypass that check. A dedicated origin reduces
  shared-origin exposure; it does not eliminate XSS or compromised-deployment risk.
- [API documentation](https://forum.intervals.icu/t/api-access-to-intervals-icu/609)
  documents Basic auth and provider guidance for multi-user apps.
  The provider [states `/api/v1` supports CORS](https://forum.intervals.icu/t/solved-add-access-control-allow-origin-header/30152).
  Credential-free OPTIONS tests on 6 December allowed the tested origin,
  Authorization and GET/POST/PUT/DELETE for event routes; a 401 GET also
  carried allow-origin. A successful credentialed browser session and all
  required endpoints and coach permissions remain release tests, not
  conclusions from preflight alone. Never test with real credentials in
  automated tests.
- Implemented sign-in (not yet wired into a web shell): the desktop and
  browser share `SignInHolder` (`ui/ConnectHolder.kt`) and the connect form,
  so the token exchange (client id, code and verifier only, 30 s timeout),
  scope check, revocation of an unusable or late token, disconnect and the
  401/403 wording are one implementation. The browser keeps a single-use
  state and verifier in `sessionStorage`, redirects to this page's directory
  (`https://cloudydino.github.io/RunningCoach/` on Pages), removes the
  callback with `history.replaceState` before checking state, age (10
  minutes) and page, and only then exchanges the code. The credential and
  the account's ids are one record, kept in `sessionStorage` by default. The
  opt-in "Remember me on this device" checkbox (off by default, for API-key
  and OAuth sign-in) also copies that record to `localStorage`. A tab reads
  its own session record, or the remembered one when it has none, never a
  mix of both; a credential is bound to the owner it was confirmed for, and
  a mismatch reads as signed out. A new credential replaces the working one
  only once its account is saved, so a failed save keeps the current sign-in.
  Ticking the box while signed out remembers only coached athletes' names.
  Unticking removes the remembered record at once. Disconnect or log out revokes OAuth best-effort and removes the
  credential everywhere. With "Keep athletes" the remembered record keeps only
  the coached athletes' names, and the "Remember me" choice stays ticked for
  the next sign-in; the signed-out tab still prefills its own form from
  `sessionStorage`. Removing local data also removes the names and the
  choice, and everything else this browser keeps: plan history,
  unfinished-write recovery records and display settings (theme, units and Form display),
  which return to their defaults (decision 2026-12-08; the desktop's log out
  resets its preferences file the same way).
- All GitHub Pages project sites of one account share a single origin and so
  share browser storage; a remembered credential is readable by any script
  served from that origin. The owner accepts this risk, so the option carries
  no in-app warning.
- Handle 429 and `Retry-After`, Cloudflare errors and unavailable data
  explicitly. The API does not expose Strava-sourced data and its Garmin
  policy can change; see the provider's API guide.

## Storage, safety and concurrency

Desktop `PreferencesStore` atomically replaces a JSON file and contains
load-bearing plan records, moved and deleted workouts, accepted deviations,
away periods and injury reports. Keep IDs stable. Local data an older build
stored is not migrated: after an incompatible change, clear the desktop
preferences file and browser storage. For the browser, use a versioned
IndexedDB store behind a platform interface/expect-actual boundary with
transactional read-modify-write. Persist updates before reporting success;
surface denied storage, quota and corruption without overwriting existing
state.
Browser storage may be cleared or evicted. Ask for persistent storage where
supported; do not promise it cannot be lost.

Display preferences are per device. Settings → Display offers **Form shown as**:
**Follow intervals.icu** (the default), **Percent of fitness**, and **Absolute**.
Follow uses the owner's `icu_form_as_percent` athlete-profile field; an explicit
choice overrides it locally. Percent mode calculates `(ctl − atl) / ctl × 100`,
shows `—` and skips plotting when `ctl ≤ 0`, and uses the percentage Form zones
documented in `DOMAIN.md`. The Dashboard and plan-builder projection must apply
the same choice to values, zone bands/colors, legends, labels and accessible
descriptions. Absolute remains `ctl − atl` with the existing display and zones.
This preference must be persisted in the desktop preferences file and browser
local storage; browser and desktop behavior is otherwise equivalent.

The shared format is the `runningcoach:v1` block in the intervals.icu plan
folder description. It contains plan intent, goal time, a plan-specific volume
ceiling override, and the selected generated-plan fitness anchor and VDOT.
New optional fields remain in v1. Readers accept the original default-filled
v1 blocks and compact blocks with optional default-valued fields omitted.
Strict older readers reject unknown keys and therefore will not overwrite a
newer block they cannot understand. An older desktop Realign that creates a
replacement block without the newer fields can drop that plan's shared ceiling
override and fitness anchor. This data is visible to anyone who can read the
folder; it is not a secret store.
Moved-workout dates, accepted deviations, dropped-link event mappings, deletion
bookkeeping and the write journal remain device-local; warnings accepted on
another device may recur. Validate the block and its owner and athlete identities; its
folder is the folder containing it, so a copied folder may carry the same
details. Preserve all description text outside the block. Shared fields from a
valid block are authoritative on both desktop and web, except a differing
local goal without an old pending marker is treated as an unsynced local edit
and takes precedence on that device. Shared ceiling values otherwise remain
authoritative. Older records without the new fields retain their existing
fallback behavior.
On web, when complete valid shared details are unavailable for an owned folder,
the user may choose its method and start browser-local history as an external
plan. Move and delete use the desktop external-plan checks, with their hard
blocks intact and intent-dependent checks advisory or omitted. The interface
explains that a new plan, revision or realign on desktop can enable full checks.
Away periods and legacy local injury reports remain local and are not migrated
automatically; the external-plan card and previews disclose this difference.
New Suggestions injury or illness reports are shared SICK/INJURED calendar
events with external IDs exactly `runningcoach:injury:v1:active:<id>` while
unresolved and `runningcoach:injury:v1:resolved:<yyyy-mm-dd>:<id>` after
resolution. They cover the start date through the day reported, default to
NORMAL training availability, and stay active across devices by their marker,
not by their event end date. No automatic extensions or background writes are
made. If the user chooses UNAVAILABLE, that applies only over the reported
span. Resolving on date D sets the inclusive last day to max(start date, D
minus one day) and records D in the marker. Deleting the intervals.icu event
deletes the shared report. Marked reports are read back ten years; older
unresolved reports are outside that shared history window.
Hard-effort ticks and manual race results remain local to plan building;
generated-plan anchors and ceiling overrides are shared in plan details. The
shared anchor supplies plan-pace bands, not current threshold or realign
fitness. With no applied generated plan, ceiling edits remain a local fallback;
legacy local ceilings are not migrated automatically. When complete valid generated details later appear, the
browser adopts them on load while preserving its local history. A failed
upgrade leaves the already-read local record visible and is retried later.

Do not backfill automatically: a plan gets a block on a later supported plan
write. Folder description writes must follow the existing reservation,
journaling, read-back and recovery rules. A mismatched read-back or lost
response is uncertain, not success. Cover failures before, during and after
the folder update in the recovery matrix. A missing local history is not proof
that a dropped-link event can be identified; never guess its identity from
date or name. Each dependent check must be conservative or refuse the
operation. These guarantees are prerequisites for shipping browser edits.

The public [intervals.icu OpenAPI schema](https://intervals.icu/api/v1/docs)
declares `Folder.description` as a string and folder POST, GET and PUT routes,
but does not state an exact size limit, byte-preservation guarantee, or whether
a folder PUT preserves omitted fields. Planned detail edits send only `id`, `name` and the updated
`description`, then compare all fields on read-back. In a user-run disposable-folder check, the narrow PUT preserved
the other fields and both workouts, with an exact description read-back; the full-document PUT changed `rollout_weeks`
from zero to null. A null description did not clear the existing description. This check does not establish a size
limit or byte preservation for every description. Do not use real credentials in automated tests.

Loss of the journal is a residual risk: a request sent before browser data was
cleared can still arrive after a later fresh read. Persistent storage reduces
eviction risk but does not prevent clearing or guarantee retention. Never claim
that a missing journal or a fresh read proves an earlier request cannot arrive.

Keep the current process/tab per-athlete immediate-busy coordinator, including
read-back and `ReplaceToken` stale-review checks, and use Web Locks for a
same-origin cross-tab guard where supported. Fail closed for writes if the
cross-tab guard is unavailable; do not silently downgrade. Also coordinate
shared owner-library operations across athletes as necessary. Hold the guard
for fresh reads, the entire multi-step write, durable recording and read-back.
Coroutines can interleave across suspensions even on one browser thread; an
in-tab mutex does not protect another tab. Web Locks protect only one origin
on one browser profile, not separate devices, desktop or upstream UI. A tab
crash can leave an uncertain upstream write: record progress durably, check
the remote state before retrying and never blindly replay an uncertain POST or
DELETE. Browser data writes and remote writes are not one transaction.

For an unresolved create, releasing the tab and cross-tab locks must not
permit the same intent to send another POST: the first request can still land
after a fresh read finds nothing. Preserve the durable intent, allow unrelated
writes to proceed, and reconcile a matching result without a new POST. If no
result is found, only an explicit user reconciliation, clearly asking them to
check intervals.icu, may authorize a retry. Never infer that a missing result
proves that an abandoned request cannot still arrive.

The provider's [event upload guide](https://forum.intervals.icu/t/uploading-planned-workouts-to-intervals-icu/63624)
and [OpenAPI](https://intervals.icu/api/v1/docs) document bulk event upserts:
`upsert=true` matches `external_id` and the same OAuth application;
`upsertOnUid` matches `uid` and is ignored when `upsert=true`. The event schema
contains both fields. The documentation does not establish API-key
`external_id` scope, atomic deduplication of overlapping in-flight requests,
or protection against overwriting external edits. Folder and library-workout
creation have no documented idempotency key. A keyed event create should use
a stable client-generated identity recorded in the intent where supported,
but the upsert documentation alone is not evidence that replaying a still
in-flight request is safe. Verify authentication, writeability and read-back
of the selected identity and its concurrency behavior before relying on it;
retain the fail-closed and explicit reconciliation policy meanwhile.

The browser availability-create path reserves both a stable editor intent ID
and its athlete/date target before sending, and retains them across cancellation.
The web editor must retain its intent ID across edits and expose stored pending
intents after reload. It sends a generated `external_id` as a best-effort match
key, not as permission to retry; if the provider does not return that identity,
the result stays unresolved. The explicit missing-result action must warn that
the original request can still land and a later retry can create a duplicate.
Other write services and the user-facing recovery flow must be wired and tested
before the web app can be released. Availability edits and deletions reserve
their event and affected date targets; an unresolved request remains blocked
even if a read appears to show its result. Only an explicit user reconciliation
after checking intervals.icu may release it, with a warning that the original
request could still arrive later.
The web shell wires availability writes in Settings → Time off and injuries and on the calendar, with the desktop
editor, list grouping, drawer and receipts. Pending creates, edits and deletions are listed on load and on Refresh,
each with Check again and an explicit release after checking intervals. Away periods remain in the browser's own
record; the list says that desktop-only away periods are not known there. Legacy local injury reports remain readable
and editable. Suggestions also offers the desktop's "Report injury or illness" header action and active injury row,
including "Mark resolved". New reports create a SICK or INJURED calendar event through the journaled span path,
refuse stale athlete selections, and cover the start date through the day reported. The event's external ID is
`runningcoach:injury:v1:active:<id>` while active and
`runningcoach:injury:v1:resolved:<yyyy-mm-dd>:<id>` after resolution. NORMAL availability is the default; an explicit
UNAVAILABLE choice applies only over the reported span. The marker keeps a report active after the event's covered
days end, without automatic extensions or background writes. Mark resolved ends the event before the resolution day,
clamped to a one-day event when resolved on its start date, and records the resolution date in the marker. Deleting
the event in intervals.icu deletes the report. Marked reports are read back ten years so older active reports remain
visible and resolvable. Resolving an unmarked SICK/INJURED event from intervals.icu on its start date opens the standard
delete confirmation instead of deleting it; resolving it on a later date shortens it to the day before resolution.
The old local report records remain readable but are not migrated automatically. Analysis refreshes after a report is
saved or resolved.
Threshold-pace writes likewise reserve their athlete and sport-settings record.
They also reserve the athlete's preference partition before checking the
anchor, allowing unrelated pending preference partitions to proceed.
After an uncertain threshold PUT, the same record remains blocked until explicit
reconciliation; a fresh read alone cannot establish that the earlier request has
finished. The UI must warn that it can arrive after reconciliation. Suggestions lists pending threshold changes the same way,
with checks and releases for the selected athlete only. The browser threshold card calls `WebThreshold.write` only
after the shared confirmation. Browser Suggestions can also accept single-workout plan edits and goal-adjustment
cards, and edit a race goal manually. Goal edits reserve the local plan record and folder, save locally first, and
verify the full folder after the update. An uncertain update remains pending until explicitly released after the user checks
intervals.icu; the panel warns that the request could still arrive. Browser
Suggestions also offers Away revisions with the desktop review of the
replacement and the Plan header's Realign action. Both use the journaled
multi-request plan writer, include plan details in the new folder, and refresh
Suggestions after a result. Their reservations cover the reviewed plan,
confirmed workout events and affected dates, plus the plan and athlete
preference records; the journal rejects conflicts symmetrically with moves,
loose edits, Accept, time off, threshold and plan-details writes. Partial or
uncertain revisions remain pending with Check again and explicit release
actions, which warn that a request could still arrive. Desktop-only away
periods remain unknown to the browser. Suggestions also supports browser Accept
for week cards and unplanned calendar workouts. Batch targets are durably
journaled before any PUT; unresolved or partial batches remain pending for
read-only Check again or explicit release after the user checks intervals.icu.
Browser Accept never sends compensating writes. Other writable suggestions
remain desktop-only.
A single-run spike card (rule 9) uses the same journaled week-card Accept and
recovery path, one week per card, never batched with rule 1's week cards:
Accept trims each editable easy or long run over the guard and moves what fits
to that week's easy runs; sessions, races, and runs with no easy run to take
any of the cut remain advisory without Accept.
The browser Suggestions page uses the desktop's layout and composables: the header's analysis time, plan picker and
Analyse again; the write rule; the method question as an attention
notice, whose choice starts the browser's record with that method; the To review and For information filters; and the
grouped rows, each opening to its card, with the Realign card standing in for its suggestion. A picked non-applied
plan can be analysed and edited in the browser: Accept updates its folder workout, goal edits update its local
record and shared folder details, and Calendar moves update only its folder workout. Each uses the browser's
journaled recovery and scoped reservations; none re-applies the plan or writes calendar events. Away revisions and
Realign remain limited to the applied plan, as on desktop. As on desktop, a picked plan with no record in this browser
shows its workout with Move to… refused until the plan's method is chosen. A pending or uncertain write stays visible for Check
again or explicit release, with a warning that an earlier request could still arrive.
Reject and Dismiss are stored in the browser's athlete settings, not shared across devices. A pending write keeps
Analyse again available and checking or releasing an Accept refreshes setup and analysis.
The shared plan writer records browser plan writes step by step, finishes an
interrupted one from fresh reads, and needs explicit user reconciliation before
sending a request that was not found again. New plan, Away revision and
Realign screens are wired to that recovery.
Accepting a suggestion has durable browser recovery too (see DOMAIN.md, the
`day` trap). The browser service refuses to send unless built with
`browserAcceptService`, which the web shell must give the session's
`BrowserWriteCoordinator` and `BrowserPreferencesAccess` on the same journal
database; Suggestions must reconcile every athlete's pending Accepts when they
load, and offer the user's confirmation for any that stay pending.
Moves, swaps and workout deletions have durable browser recovery: each
reserves its plan slots, linked events and plan record before its first read,
records each request before sending it, and keeps an uncertain outcome until a
fresh read settles it or the user confirms after checking intervals.icu (see
DOMAIN.md). The browser services refuse to send unless built with
`BrowserCalendarEdits`, which the web shell wires with the session's
`BrowserWriteCoordinator` and `BrowserPreferencesAccess` on the same journal
database; the calendar keeps both actions disabled until then. The shell must
reconcile every athlete's pending moves and deletions when the calendar loads.
Their previews read preferences scoped to the athlete and plan, so a pending
write blocks only previews of the plan it holds. An eligible plan workout can
also be dragged to a day to open the same review; only plan workouts pair in a
swap. Cancel restores the original placement, and a verified save keeps its move
or swap placement visible until the calendar is read again.

Before any destructive action re-read relevant data under the guard, compare
the reviewed snapshot and refuse stale changes; retain the desktop preview,
consent, precise counts, rollback/reconciliation, receipts, known deletion
and move semantics. Without upstream conditional writes, a concurrent external
change between check and write remains possible. Release only with clear
single-writer instructions and documented risk; this limitation is not solved
by the lock.

## Parity matrix

| Capability | Desktop | Required web release |
|---|---|---|
| Dashboard | Fitness, Form, race, weekly volume, workout, readiness, suggestions | Same information, units, Form display choice and failure/empty states |
| Calendar | Month navigation, details, move/swap/delete, sick/injured/holiday spans | Same decisions and reviews; mouse, touch and keyboard-accessible alternatives, including drag-to-move plan workouts |
| Plan | Daniels/Singles; Race, Base, Maintenance, Recovery; preview/apply/replace | Same inputs, plan output, safety checks, review and receipt; automatically calculated starting CTL/ATL, estimate-only workout load, and Fitness/Fatigue/Form preview with solid estimated lines, evenly spaced Monday ticks and no Start/Estimated chart callouts |
| Suggestions | Rule-based review, reject/accept, Away, Limited and Realign | Same content, selection, stale-review safeguards and write behavior |
| Settings | Athlete/coach, units, theme, Form shown as, time off, account | Equivalent behavior and browser-specific credential/storage disclosure |
| Persistence | File and OS keyring | IndexedDB safety records, optional saved credentials, export/import and failure recovery |
| Access | API key and OAuth; coached athletes | API key and OAuth; authorized coached athletes |
| Platform | JVM windows, shortcuts and installers | WasmGC-capable browsers, responsive and accessible controls; no app keyboard shortcuts (see below) |

Planned figures (decision 2026-12-08): without a browser record for the
applied plan, the Dashboard and Calendar show planned distances, paces, plan
week and season derived from the plan's workouts as the desktop does without a
record, with one muted note that some plan settings are only known to the
desktop app (DOMAIN "Shared plan details and browser editing requirements").
Parity includes the desktop's visual design, behavior and safety. Browser
platform differences, including reserved keyboard shortcuts, require equivalent
accessible alternatives rather than a different product experience.

Keyboard shortcuts (decision 2026-12-08): a deliberate difference. The web app
has no app keyboard shortcuts, so it shows neither the desktop's shortcuts
header hint nor the J/K/A/R key hints in the Suggestions write-rule banner.
Browsers reserve many of the desktop's keys (such as tab switching and reload),
and every action stays reachable by pointer, touch and standard keyboard focus.
`README.md`, `docs/DOMAIN.md` and
`docs/DESIGN.md` are the behavioral baseline, including manual checks M4/M5.

### Calendar workouts

Calendar workouts not part of a plan can be moved, swapped or deleted on the
web using the same preview and safety checks as desktop. Browser edits require
durable history and a valid athlete time zone. If an applied plan's browser
history is missing, unlinked events are refused rather than guessed to be
loose; without an applied plan, the athlete confirms starting browser history.

The browser reserves the events, affected dates and relevant history before
sending and journals the intended writes. After a lost response or interruption,
Check again only reads intervals.icu; it never resends or compensates. A
partially completed swap remains pending until verified or explicitly released
after the user checks the calendar. A released request could still arrive later.

## Portability inventory

After rebasing onto `7893e88`: 142 matching `java.time` lines across domain,
app, data and UI; 10 `java.io`/`java.nio` lines; 13 `java.util` lines;
2 `BigDecimal` imports. `domain/Format.kt` and `domain/rules/RuleDraft.kt`
need exact rounding and locale compatibility; `domain/Suggestion.kt` uses
`MessageDigest`/`HexFormat`, whose output must stay stable. `Preferences.kt`
uses file operations and UUID; `IntervalsClient.kt` uses JVM exceptions,
Base64 and reflective `serializer(body.javaClass)`. `AppServices.kt` uses
`Dispatchers.IO`; `WriteCoordinator.kt` uses `synchronized`; `Main.kt` uses
AWT, desktop windows, CIO and keyring; `ui/theme/Theme.kt` loads fonts from
the classloader. Calendar pointer gestures and shortcut routing need actual
browser tests rather than assuming all Compose input APIs are desktop-only.
Replace dates with compatible multiplatform APIs and explicit zone/clock
adapters; replace reflection with typed serializers; preserve stable numeric,
hash, UUID and formatting output with golden tests.

`proguard-rules.pro`, jlink modules, platform icon tasks and DMG/MSI/DEB
packaging remain desktop-only. Existing `WriteSafetyTest` scans a literal
`src/main` root; update it to cover all new production source sets before
moving write code, and prove a seeded forbidden call is detected. There are
1,838 source test-annotation matches on this baseline, not an actual runtime
count; parameterized cases can expand to ~6,000. Record the test report
baseline, retain all desktop cases and run portable cases on both JVM and
Wasm.

## Acceptance criteria

1. Desktop build, full existing test suite, preferences/keyring behavior and
   native release configuration continue to work after each phase.
2. The web release exposes every feature in the parity matrix with equivalent
   plan outputs, reviews, write ordering, read-back and explicit error states.
   Never write simply because a screen loaded.
3. API keys, OAuth tokens and PKCE verifiers are never in source, URLs, logs,
   exported files or build artifacts. Credentials are not persisted by default;
   opting in saves them, and Disconnect, sign-out or unticking removes the saved
   copy. OAuth callbacks reject invalid state and are cleaned from browser history.
4. Durable safety records survive refresh and browser restart, import/export
   round trips preserve all safety fields, and storage failure or ambiguous
   history blocks dependent writes. Tests use synthetic data.
5. Same-athlete/owner conflicting writes in two tabs cannot overlap; unsupported
   cross-tab locking blocks writes. Fresh reads, `ReplaceToken`, post-write
   verification and crash/uncertain-response recovery are tested. External
   concurrency limitations are clearly presented.
6. Tests cover every authorized mutation and reject unapproved write paths;
   static scans cover common, desktop and browser production sources, and a
   controlled violation demonstrates they still work.
7. Supported browsers pass responsive, touch, keyboard and accessibility
   checks; unsupported browsers get an actionable message. Coach permissions,
   401/403/429 and network/CORS failures are explicit. OAuth sign-in, its
   redirect and token exchange work with the approved public client.
8. The first reviewed web release provides working read-only Dashboard and
   Calendar at the existing Pages URL, with all editing disabled and a desktop
   download link. Later releases add verified features at the same URL.
   The Wasm distribution works at the Pages repository subpath, with correct
   resource loading, CSP and cache behavior.
9. Browser and desktop screens match visually and behave equivalently across
   the parity matrix. At release the README presents the web app and desktop
   app as equal choices; before parity, accurately identify the web app's
   available features and limitations.
10. Form defaults to the owner's intervals.icu `icu_form_as_percent` preference
    until overridden per device. Both display modes cover the Dashboard and
    plan preview, including non-positive CTL, percentage zone boundaries,
    legends, labels, accessible text and persistence.
11. New plan folders send the builder's starting CTL/ATL through intervals.icu's
    integer `starting_ctl`/`starting_atl` fields, omitting unavailable values.
    Revisions and replacements recompute them from wellness at the new
    start and fall back to the source folder's values. The plan preview keeps its
    estimated lines solid and its Monday ticks at one fitting cadence of 1, 2,
    or a multiple of 4 weeks.

## Estimate and risks

Rough estimate **25–45 developer-days** to full static parity, contingent on
successful Compose/UI port and agreed single-writer semantics; use phase
results to revise it. The estimate predates the OAuth scope change and must be
revised after the shared OAuth work and browser integration are assessed. No
infrastructure cost beyond GitHub Pages/domain is assumed. This estimate
excludes external security review.

Major risks: a broad `java.time` and UI portability migration; browser
credential exposure and eviction of safety records; lost/uncertain remote
writes and other clients outside Web Locks; performance/accessibility of the
Wasm UI; upstream CORS or permission changes. Cross-device sync and globally safe
multi-client editing would require a materially different architecture.
When the training-plan response has a null or blank time zone, the shared client uses the athlete profile's time zone.
If the profile read fails, or the resulting zone is missing or invalid, web operations that require the athlete's day
continue to refuse rather than use the browser's zone. Desktop fallback to the system zone remains available where it
was already used.
The browser does not use the platform time-zone database: the bundled js-joda
timezone package supplies it (IANA 2026f as of December 2026), and it must be
refreshed and re-verified before each web release. The JVM desktop app uses the
bundled JDK's database instead.
