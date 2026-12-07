# Full static web app specification

Status: proposed implementation, 6 December 2026. This replaces the earlier
hosted-backend recommendation: the chosen product is a full-parity static
site, with data on one browser/device and no application server.

## Goals and release

Deliver the full RunningCoach experience in a browser using Compose
Multiplatform Wasm and direct intervals.icu API access. The RunningCoach web
app and desktop app are equal ways to use the product: the web app must look
and behave like desktop. Preserve desktop behavior, existing files, keyring,
tests and installers.

The current site is a landing page, not the finished web app. It remains at
[cloudydino.github.io/RunningCoach/](https://cloudydino.github.io/RunningCoach/)
until full parity and the safety gates below are met. At release, publish the
full web app at that URL. Work can be tested locally and in CI before release.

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
  Bearer access to the API. Provider registration, approval, redirect URI,
  token endpoint CORS and the complete flow must be verified before release;
  do not infer a working flow from preflight responses.
- Use unpredictable per-attempt state and PKCE verifier values, reject
  mismatched callbacks and remove callback parameters from browser history
  promptly. Never put tokens, API keys or the verifier into URLs, logs,
  exports or the public bundle. Default browser credential storage to the
  tab/session; persistent remembering must be opt-in.
- A browser has no OS keyring. Browser storage and memory are accessible to
  same-origin scripts; persistent browser credentials are weaker than desktop keychain
  storage. A compromised deployment, XSS, malicious extension or shared device
  can expose credentials and training/health data. Use a restrictive CSP,
  dependency pinning, HTTPS, no third-party scripts or telemetry by default,
  explicit forget controls and clear risk disclosure; browser-side encryption
  with a locally available key is not a substitute for a keychain.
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
  choice.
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
away periods and injury reports. Preserve serialized compatibility and stable
IDs. For the browser, use a versioned IndexedDB store behind a platform
interface/expect-actual boundary with transactional read-modify-write.
Persist updates before reporting success; surface denied storage, quota,
corruption and failed migrations without overwriting existing state.
Browser storage may be cleared or evicted. Ask for persistent storage where
supported; do not promise it cannot be lost.

Provide explicit import/export of plan records and associated safety state,
without credentials. Validate schema, owner, athlete and plan identity; show
the import and reject ambiguous or conflicting records instead of merging
silently. A missing, corrupt, stale or uncertain safety record must not be
treated as an empty one for writes. Fail closed with an actionable recovery
message. Document that exporting is sensitive, that desktop and browser do
not sync automatically, and that later edits on another device can make an
export stale. Safe handling of existing plans with incomplete history is a
release gate, not a reconstruction assumption.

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
before the web app can be released.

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
| Dashboard | Fitness, Form, race, weekly volume, workout, readiness, suggestions | Same information, units and failure/empty states |
| Calendar | Month navigation, details, move/swap/delete, sick/injured/holiday spans | Same decisions and reviews; mouse, touch and keyboard-accessible alternatives |
| Plan | Daniels/Singles; Race, Base, Maintenance, Recovery; preview/apply/replace | Same inputs, plan output, safety checks, review and receipt |
| Suggestions | Rule-based review, reject/accept, Away, Limited and Realign | Same content, selection, stale-review safeguards and write behavior |
| Settings | Athlete/coach, units, theme, time off, account | Equivalent behavior and browser-specific credential/storage disclosure |
| Persistence | File and OS keyring | IndexedDB plus explicitly chosen credential storage, export/import and failure recovery |
| Access | API key and OAuth; coached athletes | API key and OAuth; authorized coached athletes |
| Platform | JVM windows, shortcuts and installers | WasmGC-capable browsers, responsive and accessible controls; platform-appropriate shortcuts |

Parity includes the desktop's visual design, behavior and safety. Browser
platform differences, including reserved keyboard shortcuts, require equivalent
accessible alternatives rather than a different product experience.
`README.md`, `docs/DOMAIN.md` and
`docs/DESIGN.md` are the behavioral baseline, including manual checks M4/M5.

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
   exported files or build artifacts; persistent storage is opt-in. Forget removes browser copies. OAuth callbacks reject invalid
   state and are cleaned from browser history.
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
8. GitHub Pages publishes the existing landing page until full parity and
   manual release approval. The released web app replaces it at the existing
   URL. The Wasm
   distribution works at the Pages repository subpath, with correct resource
   loading, CSP and cache behavior.
9. Browser and desktop screens match visually and behave equivalently across
   the parity matrix. At release the README presents the web app and desktop
   app as equal choices, without implying the current landing page already
   provides the web app.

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
The Wasm timezone package currently contains IANA data 2025b and must be
updated and checked for affected zones before release; newer timezone package
versions require a newer js-joda core than the one pinned by kotlinx-datetime.
