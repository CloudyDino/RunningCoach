# Web app feasibility and specification

Status: research and proposed design, 6 December 2026. No implementation or live
credentialed API tests have been performed. Estimates are engineering estimates,
not commitments.

## Decision in brief

**Feasible, but not a target-switch-only change.** Recommend a Compose
Multiplatform `wasmJs` UI and shared Kotlin core, backed by a small, same-origin
Kotlin/JVM service (a backend for frontend, or BFF). Use intervals.icu OAuth,
not a pasted API key, for a hosted multi-user product. The BFF owns OAuth
tokens, durable safety records and write coordination. The browser owns
presentation and read-only state; the BFF runs the existing write services
and talks to intervals.icu.

Budget **15–25 developer-days to a limited read-only Dashboard and Calendar**
and **32–52 developer-days total to a production-ready first release with
writes**, assuming one experienced Kotlin developer, existing desktop behavior
as the baseline, a managed database and a small deployment. Calendar time is
longer if OAuth approval, user decisions or external API validation are
delayed. Full parity, external security review, legal/privacy review, mobile
polish and the operating cost of a public service may add work. See
[PLAN.md](PLAN.md) for phase ranges and gates.

### Goals

- Preserve the desktop app and its existing users, safety rules, file format,
  installers and supported platforms.
- Provide Dashboard and Calendar in a browser first, genuinely read-only.
- Add the plan builder, Suggestions and calendar writes only after safety,
  state recovery and cross-session coordination are proven.
- Support an athlete and an authorized coach selecting among athletes,
  subject to intervals.icu's actual OAuth sharing permissions.
- Reuse domain rules and as much Compose presentation as practical without
  treating code-sharing percentage as an acceptance criterion.
- Keep credentials out of the public repository, browser bundle, URLs,
  browser storage, logs and analytics.

### Non-goals

- A native mobile app, offline writes, replacing intervals.icu, or importing
  activity data from sources that the intervals.icu API does not expose.
- Automatic changes without an explicit user review/confirmation.
- Claiming synchronization with an existing desktop installation without an
  explicit state migration and conflict policy.
- A general-purpose open HTTP proxy or a hosted API-key collection service.

## Current system and portability audit

Baseline: commit `503ccbb`; repository snapshot `src/main/kotlin`, 147 Kotlin
files and approximately 39,000 lines. These are **matching-line counts**, not
unique call sites, compilation errors, or measures of required rewrites.
Searches included imports, comments and string matches where indicated.

| Area | Snapshot | Likely common code after adaptation | Platform-specific / concerns |
|---|---:|---|---|
| `domain/` | 54 files, 13,867 lines | Roughly 80–95% of logic; not directly compilable today | `java.time` throughout; numeric formatting, identity maps and fingerprint hashing require careful ports. No domain clock reads: maintain that invariant. |
| `app/` | 17 files, 4,717 lines | Roughly 60–80% of logic, after boundaries for I/O and coordination | `AthleteSession`, filesystem errors, dispatcher, atomic state and the JVM coordinator need adapters. Production write execution remains on JVM BFF. |
| `data/` | 4 files, 1,391 lines | Roughly 40–70% of DTOs, serialization and API behavior | File storage, keyring, Basic auth, JVM exceptions and reflective serialization; BFF retains server HTTP client. |
| `ui/` | 71 files, 18,979 lines | Roughly 60–85% of presentation and state holders after ports | Desktop window, platform keys, font loading, file paths, input/focus, touch and responsive behavior. Actual reuse must be established by the M1/M2 spike. |

Percentages are **judgmental ranges by functionality**, not measured common
source lines; substantial edits may be needed inside even reusable files.

| Pattern searched | Matching lines | Examples and disposition |
|---|---:|---|
| `java.time` | 138: domain 66, app 20, data 2, UI 49, `Main.kt` 1 | `domain/PlanGenerator.kt`, `domain/Format.kt`, `app/AthleteSession.kt`, `ui/CalendarMonth.kt`. Evaluate `kotlinx-datetime` plus Kotlin time and explicit formatting/clock adapters. Preserve local dates, week boundaries, DST, athlete zone and serialization; not a mechanical import rename. |
| `java.io` / `java.nio` | 10 | `data/Preferences.kt` atomic file operations, `IntervalsClient.kt` error types, `app/AppServices.kt`, `AthleteSession.kt`, `ui/ReplaceWrite.kt`, `SettingsScreen.kt`. Keep filesystem implementation on JVM; use async store interfaces for browser/server. Translate transport failures without hiding uncertain writes. |
| `java.util` | 13 | `UUID` in `Preferences.kt` and `DtoMapping.kt`; `Base64` in `IntervalsClient.kt`; `Locale`/formatting in `Format.kt`, `ThresholdWriter.kt`; `IdentityHashMap` in `rules/RuleDraft.kt`; `HexFormat` in `Suggestion.kt`; `AtomicLong`, `Collections`. Replace case by case, preserving stable IDs, hash bytes and decimal output. |
| `java.math.BigDecimal` | 2 import lines | `domain/Format.kt`, `domain/rules/RuleDraft.kt`; examine actual rounding modes and tie cases. Evaluate a maintained multiplatform decimal library or integer/fixed-point rounding; golden tests against JVM before choosing. |
| Reflection / class references | 12 lines for `java.lang.reflect`, `kotlin.reflect`, `::class`, `Class.forName`; most are annotations or error names, not reflection | Additionally `IntervalsClient.kt` uses `serializer(body.javaClass)`, and `ui/theme/Theme.kt` loads fonts via classloader. Replace reflective DTO lookup with explicit typed serializers; use Compose resources for fonts. |
| `Dispatchers.IO` | 1 | Default in `app/AppServices.kt`; inject dispatchers and avoid blocking calls on the browser event loop. `kotlinx-coroutines-swing` is desktop-only. |
| Keyring | 14 textual lines | `data/SecretStore.kt`, wiring in `Main.kt`. JVM OS keyring remains; web uses server session and server-side token vault. |
| Logging | 2 `System.err.println` lines, 15 `logger(...)` call lines | `Main.kt`, `IntervalsClient.kt`, services and UI holders. Keep an injected, redacting logger; do not infer 23 logging sites from a broad search that also matched `loggingOut`. |
| Desktop/input | 24 lines matching window imports, key handlers, pointer/drag and menu tokens | `Main.kt` uses `Window`, `application` and AWT; `ui/Shortcuts.kt` detects OS; `ui/CalendarScreen.kt` handles pointer gestures; `ui/App.kt` routes keys; `ui/theme/Theme.kt` uses classloader fonts. Some Compose dialog, keyboard and pointer APIs are multiplatform: compile and test rather than assuming every match is JVM-only. No `MenuBar`/`MenuItem` match in that search. |
| HTTP engine | 4 CIO/`HttpClient` lines | `Main.kt` supplies CIO; `data/IntervalsClient.kt` injects the engine. Ktor 3.6.2 lists **CIO for WasmJs**, while its `Js` engine is listed for JS, not WasmJs. Test the specific engine and browser constraints; on the BFF keep a JVM engine. Browser scripts cannot set `User-Agent` as the desktop client does. |
| Synchronization and other JVM | 4 `synchronized` lines in `app/WriteCoordinator.kt`; `@Synchronized` store methods; `java.security.MessageDigest` in `domain/Suggestion.kt` | Inject lock/storage/crypto behavior as appropriate; retain fingerprint compatibility. A coroutine `Mutex` only protects a single process, not tabs, devices or server replicas. |
| Packaging | `proguard-rules.pro`, `build.gradle.kts` | Enum `values()`/`valueOf()` preservation is desktop release-only; retain it and the JVM jlink modules, platform icon tasks, JDK 21, DMG/MSI/DEB and release workflow. Wasm has its own distribution, not ProGuard. |

The test tree contains 140 Kotlin files and 1,825 matching `@Test`,
`@ParameterizedTest`, `@RepeatedTest` or `@TestFactory` annotation lines in
this snapshot. **This is not an executed test count**: parameterized and
dynamic cases can expand it, so the supplied “~6,000 tests” is unverified.
Record actual baseline execution counts from reports in M0. In particular,
`WriteSafetyTest.kt` scans the literal `src/main/kotlin/com/runningcoach`
path. It must scan every relevant new source root, including BFF and web,
and prove the scan still detects deliberately introduced violations; merely
moving the files would otherwise weaken it.

## Options and recommendation

Estimates are rough total developer-days for a comparable secure, hosted
first release; all include safety, testing and operations. They overlap and
are not incremental. Ranges widen if experiments disprove portability.

| Option | Benefits | Costs / limitations | Range |
|---|---|---|---:|
| A. Compose Wasm, direct browser-to-intervals | Reuses UI and core; static hosting; public OAuth PKCE is documented | No private token store; browser data eviction; hard cross-device safety; direct token exchange CORS not established; cannot use single-browser lock as global lock | 25–45 for a **single-device constrained** product; not equivalent to multi-user write-safe parity |
| B. Kotlin/JS with different HTML UI | Native DOM, mature browser tooling and HTML accessibility options | Rebuild UI and interaction tests; port domain and storage anyway; Kotlin/JS is not Compose Wasm UI | 35–60 plus backend if safe multi-device writes are required |
| C. JVM Ktor backend + separate web UI | Retains JVM domain and established write services; centralized safety state and locking | Two UI implementations and full backend operations; larger API/security surface | 30–50, depending on UI choice |
| D. **Compose Wasm + BFF (recommended)** | Shares the Compose presentation and rules; token never enters browser; centralized durable state and serialized BFF writes | More moving parts than static hosting, new HTTP contract and operations; still requires a KMP port and does not lock external clients | **32–52** |
| E. Compose Wasm + narrow CORS/OAuth proxy | Small server if all state and writes remain in browser | A proxy does not solve token exposure, durable safety state or multiple devices; public OAuth may not need one for auth if verified | 26–46 for constrained local-only product; not full safe parity |

Static deployment is a plausible later option for a **read-only, explicitly
local** product, but is not the recommended public write-enabled product.
Avoid a generic proxy: a malicious caller must never choose arbitrary upstream
hosts or forward arbitrary credentials. Implementation choice remains subject
to M0/M1 measurements.

## Architecture and data flow

```mermaid
flowchart LR
  B["Browser: Compose Wasm UI"] -->|"HTTPS, same-origin session"| S["Ktor BFF: auth + scoped API"]
  S -->|"Bearer token, approved operations"| I["intervals.icu API"]
  S --> D["Encrypted token vault + durable database"]
  S --> C["Shared domain and JVM write services"]
  X["Existing desktop app"] -->|"existing API key"| I
  X --> P["Existing local JSON + OS keyring"]
```

In the recommended design browser reads/writes go through explicit BFF
operations; no browser endpoint receives a bearer token. Move reusable,
network-independent UI and domain into `commonMain`, with `desktopMain` and
`wasmJsMain` adapters and a separate JVM server module consuming shared core.
Retain JVM-side existing `IntervalsClient` and write services initially;
introduce an explicit API contract for the Wasm UI rather than placing
server-only secrets in a shared module. No need to migrate every service to
common merely to run it on the server.

### Authentication and API evidence

| Finding | Evidence and confidence |
|---|---|
| Personal API key uses HTTP Basic `API_KEY:<key>`; multi-person apps should use OAuth. | [intervals.icu API access guide](https://forum.intervals.icu/t/api-access-to-intervals-icu/609), verified documentation. |
| OAuth supports approval, registered redirects, bearer tokens, scopes, PKCE S256 and public clients that omit the secret with PKCE. | [OAuth documentation](https://forum.intervals.icu/t/intervals-icu-oauth-support/2759), verified documentation; approval is needed before the flow works. A BFF confidential client can keep the secret server-side and should also use PKCE and state. |
| `/api/v1` supports CORS; non-versioned internal API does not. | [2023 forum response by intervals.icu](https://forum.intervals.icu/t/solved-add-access-control-allow-origin-header/30152). |
| Browser access is **plausible**, not proven for a full authenticated session. | On 2026-12-06 credential-free OPTIONS to `/api/v1/athlete/0/events` for GET/POST and `/events/1` for PUT/DELETE returned HTTP 200, echoed `https://example.com`, allowed `authorization,content-type` and those methods. An unauthenticated GET `/api/v1/athlete/0` returned 401 with the same allow-origin. This is a point-in-time HTTP probe, not a browser or credentialed test; no credentials or user data were used. |
| OAuth token exchange CORS is **unverified and a specific risk**. | OPTIONS to `/api/oauth/token`, requesting POST with `content-type` (also with `authorization,content-type`), returned 200 **without** access-control allow headers. An unauthenticated GET returned 405 with allow-origin; that does not prove a token POST. A form-encoded simple POST may behave differently. Do not claim all OAuth or API routes are browser-accessible from this probe. |
| Coach access may require athlete opt-in. | [OAuth coaching section](https://forum.intervals.icu/t/intervals-icu-oauth-support/2759) says followed/coached athletes explicitly opt in to apps authorized by others. Verify scopes and each required operation using test accounts. |

Use the BFF irrespective of whether CORS later works: the reason is token and
write-safety management, not an assertion that all API CORS is blocked.
Before launch, test the actual deployed origin, OAuth exchange, errors,
read/write endpoints, preflights, authorization scopes, coach opt-ins, rate
limits and Cloudflare behavior with synthetic accounts and no production
athlete data. The [API guide](https://forum.intervals.icu/t/api-access-to-intervals-icu/609)
documents shared OAuth app quotas and a per-IP limit; BFF traffic concentrates
requests and needs bounded concurrency, 429/Retry-After handling and quota
monitoring. Strava-sourced data is not available via the API; Garmin access
may change as described in the same guide.

### Security and privacy

- The operator registers the OAuth client and exact HTTPS callback, requests
  least-privilege scopes based on verified endpoint needs, and keeps any client
  secret in managed server secrets. Reject mismatched, expired or reused
  state; use PKCE S256 and one-time auth transactions. Handle declined,
  partial or revoked grants explicitly. Validate athlete authorization on
  **every** BFF operation, including coach access; never trust an athlete ID
  alone.
- Issue an opaque, rotated, short-lived, `Secure`, `HttpOnly`, `SameSite`
  cookie. Keep access tokens server-side encrypted with managed keys; apply
  explicit retention and deletion. Protect cookie-authenticated mutations
  with CSRF tokens and Origin checking, and use restrictive CSP, XSS-safe
  rendering, HTTPS, dependency pinning, rate limits and authorization tests.
  Avoid tokens in URLs, referrers, traces, exception messages and logs.
- Account disconnect revokes the token using the documented endpoint and
  invalidates local sessions. If upstream revocation fails, report it and
  offer retry; distinguish local logout from confirmed upstream revocation.
  Define deletion and backup retention before launch.
- Browser code and bundles in a public repo are public; build-time environment
  variables embedded in static files are not secrets. Same-origin XSS can
  still act as the user even with an HttpOnly cookie. Do not claim encryption
  in browser storage protects secrets from a compromised page.
- Training and wellness data are sensitive. Minimize retained data; isolate
  principals and athletes; use encrypted transport and storage, backup access
  control, redacted operational logs and an incident/revocation procedure.
  Decide privacy policy, access/retention, provider terms and applicable
  obligations before a public launch. No third-party telemetry by default.

### Durable state and migration

`Preferences.kt` stores `AppPreferences`, including plan intent, moved events,
moved workouts, accepted deviations, deletion progress, away periods and
coach-specific settings. Its JVM implementation writes a temp file and
atomically replaces the JSON; its update lock only covers one store instance.
This is not disposable UI cache: loss can cause a previously moved or deleted
workout to be re-applied or a partially completed delete to be misunderstood.

- Use a transactional server database as the authoritative web store. Scope
  records by authenticated principal and athlete and stable plan/folder IDs,
  with unique constraints, schema versioning, optimistic revisions and
  explicit cross-principal collision handling for shared coached athletes.
  Never replace unknown or corrupt records with empty defaults when deciding a
  write. Browser cache, if needed, is non-authoritative; avoid caching health
  data by default. `localStorage` is synchronous and not transactional;
  IndexedDB is transactional but origin-local and can be evicted or cleared
  ([MDN](https://developer.mozilla.org/en-US/docs/Web/API/Storage_API/Storage_quotas_and_eviction_criteria)).
  Neither is a safe cross-device authoritative store.
- Before enabling writes to an existing plan, require complete known safety
  history from an explicitly imported desktop export or a proven safe
  reconstruction. If missing, stale, incompatible, ambiguous, or conflicting,
  remain read-only for that plan and explain recovery. A newly created web
  plan gains a complete record as part of its verified creation flow.
- Design an explicit, versioned, user-initiated export/import for desktop
  records; validate owner, athlete, plan identity and schema, show a preview,
  reject conflicts, and never import keys. Do not claim automatic desktop/web
  sync. Subsequent independent edits on desktop can invalidate imported state;
  require a fresh reconciliation before web writes, with the limitations
  below. Protect exports as sensitive files.
- The database and intervals.icu do not share a transaction. Record write
  intent and a durable per-operation journal before any upstream side effect;
  persist each confirmed/uncertain result, read back and reconcile after
  crashes. Never blindly replay a POST or DELETE on timeout. A persistence
  failure before sending means no write; after sending, mark uncertain and
  block further dependent writes until checked.

### Concurrency and write safety

The current `WriteCoordinator` provides a **process-local**, immediate busy
result for one athlete through the entire write and read-back; it does not
coordinate desktop processes or browser tabs. Coroutine suspension still
interleaves work on a browser event loop: single-threaded execution does not
make a multi-step operation atomic. A `Mutex` is local to one runtime.
[Web Locks](https://developer.mozilla.org/en-US/docs/Web/API/Web_Locks_API)
can coordinate tabs on one origin, but not other origins, devices or the
desktop app.

For web writes, use a database-backed per-resource exclusion mechanism across
all BFF replicas and sessions, covering both the owner library and affected
athlete calendar where applicable, through read-back and durable outcome
recording. Acquire multiple keys in deterministic order. Define ownership,
lease expiry and fencing; a stale worker must be unable to continue writing
after a replacement takes ownership. If fencing cannot be enforced against
intervals.icu, do **not** rely on expiring leases for automatic takeover:
block and reconcile uncertain in-flight operations before resuming. Return
busy rather than queueing silently, and allow unrelated athletes only when
they do not share a locked owner resource.

No application-controlled lock prevents the desktop, intervals.icu UI or
another integration from writing concurrently. Re-read all affected objects
immediately before a mutation, compare the reviewed snapshot, fail closed on
unexpected changes, read back after mutation and report uncertainty.
Without upstream conditional writes/versions this cannot guarantee absence of
a race between the check and remote write. **Full multi-client safety is an
unresolved release decision**: obtain an upstream conditional-write or
cooperative-lock solution, or restrict write-enabled beta to a clearly
communicated single-writer operating mode with explicit risk acceptance.
The existing desktop should not be represented as globally coordinated.

## Feature parity and milestones

| Capability | Desktop today | M2 browser read-only | M3/M4 target |
|---|---|---|---|
| OAuth/account | API key + OS keyring | OAuth, connect/disconnect and scoped read | OAuth, verified write grants; no web API-key entry |
| Athlete selector, units, theme | Yes | Yes, for authorized athletes; units/theme saved per web account | Yes |
| Dashboard | Yes | Data/readiness, season and workout views; explicit unavailable state for missing local plan context | Parity, verified against synthetic fixtures |
| Calendar | View, move/swap/delete, time off | Month navigation, event details and view-only spans; all mutation controls absent/disabled with explanation | Move/swap/delete and availability edit with exact preview, confirmation, read-back and uncertainty handling |
| Plan builder | Four plan types and two methods; preview/apply | Not offered as interactive write feature | Preview, create/apply/replace, original review and safety checks |
| Suggestions | Review, accept/reject, Realign and Away | Not in M2 | Review and equivalent actionable/advisory behavior; per-change confirmation |
| Safety records | Local JSON, per-process locks | Server read model; no assumed desktop sync | Transactional state, import/reconcile and cross-server coordination; explicit external-client limitations |
| Shortcuts and accessibility | Desktop shortcuts, focus, narrow windows | Browser-safe keyboard/focus, responsive layout and accessibility checks | Same, with accessible non-drag alternatives |
| Install/release | DMG, MSI, DEB | Separately deployed web preview | Web release plus unchanged desktop installers |

M2 must not silently produce fake plan context when desktop-only records are
absent. Public release does not imply parity with every platform/browser
until the support matrix and manual checks are approved.

## Acceptance criteria

1. **Desktop preservation:** existing preferences, OS keyring, `./gradlew
   test` equivalent, release packaging and workflows continue working. Tests
   use mock services and synthetic data; no real user secrets are read.
2. **Read-only M2:** authenticated supported browser can select an authorized
   athlete, view Dashboard and navigate Calendar with fixture-equivalent
   content, units and clear loading/error states. A network audit and
   server-side allow-list prove no upstream training-data mutation can occur
   in M2; OAuth token exchange and disconnect remain permitted.
3. **Consent and isolation:** OAuth validates state/PKCE, rejects tampering
   and denied/missing scopes, expires sessions and restricts each athlete
   request. Tests prove one user cannot access another's records or tokens,
   including a coach without athlete opt-in.
4. **No browser credentials:** no API key, access token or client secret is
   sent to the browser or written into bundles, storage, URLs or logs. Logout,
   revoke, failure and retry behavior is observable and tested.
5. **Safety data:** record migration preserves all fields and stable IDs,
   rejects owner/schema/conflict mismatch, and never enables a write when
   safety history is missing, corrupt, stale or uncertain. Quota, DB outage
   and backup restore tests show errors without silent state loss.
6. **Mutation review:** every web change preserves the desktop review,
   athlete/date/affected-object details, consent and read-back behavior,
   including plan replacement, away, realign, move/swap, delete and retries.
   Stale review or changed upstream data causes zero writes and a new review.
7. **Concurrent/crash cases:** two BFF instances or sessions targeting the
   same locked resource cannot both start; independent resources can proceed.
   Process death and uncertain network outcomes are journaled and block unsafe
   replay until reconciliation. External-writer limitations and the chosen
   release policy are explicitly accepted before enablement.
8. **Tests remain meaningful:** safety allow-list scans all production source
   sets and server code; a controlled seeded violation fails it. Common core
   tests execute on JVM and Wasm where portable; JVM-only source scans and
   filesystem/keyring/packaging tests remain on JVM. Browser and BFF tests
   exercise real boundaries with fake upstream responses.
9. **Usability:** supported desktop and mobile browsers render readable
   layouts, keyboard/focus and screen-reader labels; all drag actions have
   accessible alternatives. Unsupported browsers see an actionable message.
10. **Deployment:** TLS, secure cookies, secrets management, migrations,
    monitoring without sensitive content, backups, restore, rollback and
    versioned deployment are verified before public access.

## Deployment, operating cost and release

Build and publish static Wasm assets through CI, with hashed files, CSP and
SPA route fallback. GitHub Pages can serve static assets but not Ktor, OAuth
secrets or a database; use a reverse proxy/custom domain or serve assets from
the BFF to maintain one origin. Configure correct Wasm MIME type, caching and
subpath handling. Host BFF and a managed transactional database separately or
together behind HTTPS; secrets must live in the host's secret manager. Avoid
committing deployment credentials.

For a small beta, expect **order-of-magnitude $10–$50/month** for a small app
service and managed database/backups, plus domain and egress; free tiers may
reduce this and redundancy, traffic, compliance or observability can raise
it substantially. This is an assumption, not a vendor quote or SLA. Measure
payload size, cold start, browser loading and API usage before choosing a
provider. Public operation requires a named owner for incidents, upgrades,
data requests and billing.

## Risks and questions for the owner

1. **Safety and migration:** Is the initial write release restricted to a
   single writer, with desktop and other integrations inactive during edits?
   Is explicit export/import acceptable, or is robust desktop/web sync a
   required feature? Upstream conditional-write capability is unverified.
2. **Product and privacy:** Is a managed hosted service storing encrypted
   OAuth tokens and sensitive plan state acceptable, and who operates/pays
   for it? Alternatively, is a read-only/local-only web app sufficient?
3. **OAuth and scope:** Can the owner obtain approval and test accounts,
   including a coach and opted-in athlete? Which browsers/devices and
   accessibility level are required for launch?

Other risks: calendar gestures and Compose accessibility differences,
browser support and initial bundle size, Kotlin/date/decimal port regressions,
upstream quota changes, and uncertainty during multi-step remote writes.

## References

- [Kotlin/Wasm browser requirements](https://kotlinlang.org/docs/wasm-overview.html)
  and [Compose compatibility](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html).
- [Ktor client engine platform matrix](https://ktor.io/docs/client-engines.html).
- [Compose web resources and font loading](https://kotlinlang.org/docs/multiplatform/compose-web-resources.html).
- [MDN CORS](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/CORS),
  [browser storage and eviction](https://developer.mozilla.org/en-US/docs/Web/API/Storage_API/Storage_quotas_and_eviction_criteria),
  and [Web Locks](https://developer.mozilla.org/en-US/docs/Web/API/Web_Locks_API).
- Repository: `README.md`, `docs/DOMAIN.md`, `docs/DESIGN.md`,
  `build.gradle.kts`, `gradle/libs.versions.toml`, `proguard-rules.pro`,
  `src/main/kotlin/com/runningcoach/` and `src/test/kotlin/`.
