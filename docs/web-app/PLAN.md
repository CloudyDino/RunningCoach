# Static web app implementation plan

This plan follows [SPEC.md](SPEC.md). Deliver one independently reviewable
phase at a time; keep the current Pages landing page in place until the
RunningCoach web app reaches full visual and behavioral parity. The finished
web app and desktop app are equal ways to use RunningCoach. Estimates are
developer-days, not elapsed calendar time; update them after the first actual
Wasm builds. Report commits after each phase and rebase subsequent phases on
the reviewed main branch.

| Milestone | Effort | Deliverable |
|---|---:|---|
| 1. KMP foundation | 5–9 days | JVM desktop and Wasm targets build; desktop suite stays green |
| 2. Shared core and storage | 7–12 days | Domain/services ported with durable browser safety records |
| 3. Full web features and writes | 9–16 days | Full UI parity, direct API access and guarded writes |
| 4. Release hardening | 4–8 days | Browser verification and Pages release only after parity |
| **Total** | **25–45 days** | Full static web app |

This estimate predates the OAuth scope change and needs revision after the
shared OAuth work lands and browser integration is assessed.

Each phase: send a short plan; implement in small, independently committable
steps; run `./gradlew build`, the Wasm build and relevant tests; self-review
write safety; commit and report IDs. No production credentials or real user
data in tests. No Pages cutover until phase 4.

## Phase 1 — KMP foundation

Desktop effect: build configuration and source boundaries only; no intentional
behavior changes. Preserve JDK 21, existing packaging, ProGuard, release
tasks, desktop `./gradlew build` and test execution.

1. Record desktop build/test baseline and actual executed test counts from
   reports. Identify source-scan assumptions and desktop release task names.
2. Add Kotlin Multiplatform JVM desktop and Wasm browser targets and minimal
   Wasm entry point. Keep the existing JVM source roots initially if this
   allows unchanged source scans; configure dependencies by platform.
3. Preserve existing JVM tests and `./gradlew test`/`build` behavior (or
   provide compatible aliases), including JUnit 5, input declarations and
   packaging. Do not silently drop parameterized/dynamic tests.
4. Extend the write-safety/source-scan test infrastructure to enumerate every
   production root before moving any write-bearing source. Prove a seeded
   prohibited write fails the scan. Adapt other path-sensitive tests without
   weakening assertions.
5. Add a small portable common module/source and meaningful common test on
   JVM and Wasm; include browser test runner and static distribution task.
   Wasm placeholder is not a public product or a parity claim.
6. Self-review all source-set/test mapping, safety scan roots, dependencies
   and packaging. Run full desktop build plus Wasm distribution and tests;
   compare desktop executed counts to baseline. Commit and report for review.

Gate: desktop suite and Wasm checks pass; no code silently escapes a scan;
current Pages workflow still publishes only `site/`.

## Phase 2 — Shared core and durable browser state

Desktop effect: same preferences format and keyring, with platform adapters.

1. Introduce injectable date/clock, dispatchers, credential, storage, network,
   logging and lock boundaries; retain desktop implementations and behavior.
2. Port date arithmetic and formatting incrementally with golden tests for
   zones, DST, leap days, week boundaries and persisted dates. Port stable
   hashes, IDs and decimal rounding with exact cross-target fixtures.
3. Move portable domain and DTOs to common; use explicit typed serializers
   instead of JVM reflection. Port services in cohesive batches; keep all
   existing desktop tests and move only portable tests to common.
4. Implement browser IndexedDB storage with versioned transactional updates;
   prove refresh/restart, migration, quota failure and corruption behavior.
5. Implement explicit sensitive-data export/import without credentials;
   validate ownership and history, reject conflicting/ambiguous state, and
   block writes if safety history cannot be trusted.
6. Add in-tab coordinator and same-origin Web Locks guard, failing closed when
   unavailable; cover owner-library and athlete resources. Persist individual
   operation intents before requests; keep an unresolved create blocked while
   allowing unrelated writes. Reconcile a matching result without another
   POST; require explicit user reconciliation after checking intervals.icu
   before retrying a missing result. Test two tabs, cancellation before and
   after a request lands, stale reviews, crash recovery and uncertain outcomes.
   See SPEC for documented event upsert identities and their unverified
   concurrency and authentication guarantees; do not treat a fresh GET or
   undocumented atomicity as proof that an in-flight POST cannot land later.

Gate: common tests run on JVM and Wasm, storage and locks fail safely, desktop
behavior and safety scans are preserved. No public Pages cutover.

## Phase 3 — Full browser parity

Desktop effect: shared UI changes must remain equivalent on desktop.

1. Add direct browser HTTP with API-key Basic and OAuth Bearer sign-in.
   Reuse the shared public-client PKCE flow when available, adapting its
   redirect callback for the browser and validating state. Default credentials
   to session-only, with a "Remember me on this device" opt-in checkbox,
   off by default and with no warning.
   Use fake upstream responses in automated tests; retain status/error and
   retry semantics.
2. Port Compose resources, shell, navigation, settings, athlete/coach selection
   and Dashboard, including the Fitness card added on main.
3. Port Calendar view, touch/keyboard alternatives, move/swap, delete and
   availability flows with exact preview, confirmation and read-back.
4. Port plan builder, all four plan types and both methods, preview,
   application/replacement and `ReplaceToken` stale review behavior.
5. Port Suggestions, Away, Limited, Realign, rejection and acceptance;
   preserve moved/deleted/deviation protections and receipts.
6. Exercise every write path with synthetic data, stale snapshots, partial
   failure, two tabs and persistence failure. Record external-writer limits
   and single-device/single-writer guidance in the UI and documentation.
   Use the fake upstream and write-path matrix in
   [TEST_HARNESS.md](TEST_HARNESS.md).

Gate: full feature matrix, visual parity and safety acceptance criteria pass;
Pages remains the landing page pending phase 4.

## Phase 4 — Release hardening

1. Test supported browsers, accessibility, touch, focus, shortcuts, narrow
   screens, load time and Wasm resource paths under the Pages subpath.
   Refresh the bundled time-zone data and verify the changed zones before
   release.
2. Review CSP, dependency and credential handling; validate no secrets or
   personal data enter logs, exports, artifacts or public commits.
3. Verify API-key and OAuth access, provider approval, redirect and token
   endpoint CORS, and coach permissions with disposable test accounts where
   available, without using real credentials in automated tests.
4. Document storage eviction, backup/restore, single-writer limits, account
   removal and the risk of browser-stored credentials.
5. Only after parity and explicit release approval, publish the full Wasm
   distribution at https://cloudydino.github.io/RunningCoach/. Replace the
   landing page, preserve the desktop release workflow, and verify deployed
   artifacts and a rollback procedure.
6. Update the README and user-facing documentation to present the released
   web app and desktop app as equal options.

Gate: desktop build/tests, Wasm build/tests, browser parity and safety
verification all pass, and the owner approves release.

### Phase 4 status (7 December 2026)

Done; details in [RELEASE_CHECKS.md](RELEASE_CHECKS.md):

- Time zones: `@js-joda/timezone` 3.2.1 (IANA 2026f, the latest) with
  `@js-joda/core` 6.3.2. `TimeZoneDataTest` covers every change to future
  timestamps since 2025b and fails on the old data. The full database costs
  35 KB gzipped (about 1% of the page) and is kept for correct historical
  offsets.
- Pages subpath: both Wasm builds load every resource, including the Wasm
  modules, Skiko and the `composeResources` fonts, from `/RunningCoach/` with
  no request outside it. The only absolute path was the browser's default
  `/favicon.ico`; the page now links its icon relatively.
- CSP: the production page has a strict meta policy with no
  `'unsafe-inline'` or `'unsafe-eval'`. Compose's injected stylesheet is
  allowed by hash, and `'wasm-unsafe-eval'` is shown to be required.
- Startup guards: `main()` refuses to start inside a frame, because Pages
  cannot send `frame-ancestors`. It also refuses under a service worker
  (RunningCoach registers none), which catches only stale or unrelated
  workers.
- Opt-in Playwright checks (`web-tests/`, CI `web-checks.yml`) in Chromium,
  Firefox and WebKit cover the subpath, the CSP, narrow screens (320, 375 and
  768 px), keyboard focus and shortcuts, and axe-core accessibility with
  known gaps listed.

Remaining for item 1, before release:

- Retarget the Compose checks from the development preview to the
  production page once it draws the app, and extend them to real screens:
  Calendar move/swap by keyboard and touch, dialogs, and all shortcuts.
- Close the RunningCoach accessibility gaps: field labels as accessible
  names, `heading()` semantics, the progress bar name, the selected
  `Segmented` option exposed as disabled, chart and table descriptions,
  focus indicator contrast, and a `<main>` landmark in `index.html`.
  Track the Compose framework gaps (focus not mirrored to assistive
  technology, radio and tab ARIA) and re-test after Compose upgrades.
- Manual checks with VoiceOver and NVDA, desktop Safari (not only
  Playwright WebKit), mobile Safari and Chrome on real touch devices, and an
  unsupported browser without WasmGC, which needs an actionable message.
- Measure load time on a throttled connection. The page is about 3.3 MB
  gzipped, mostly Skiko, plus 2.7 MB of uncompressed fonts. Decide on
  caching: Pages sets its own cache headers, and only webpack's Wasm names
  are content-hashed.
- Configure `ComposeViewport`'s `fontFallbackUrl`, which defaults to Google
  Fonts and is blocked by the CSP, and add any OAuth hosts beyond
  intervals.icu to `connect-src`.

Item 2's CSP review is done, including the shared-origin risk (SEC-1, see
SPEC). The Pages origin is shared by all of the account's Pages sites. The
mitigation:

- Pages is off for the account's other project sites, and the user site,
  the only other site on the origin, is kept script-free and trusted.
- Credentials are session-only unless the user ticks "Remember me on this
  device", a plain opt-in checkbox that is off by default.
- The app refuses to start in a frame. It also refuses under a service
  worker, which only catches a stale or unrelated worker; a hostile worker
  can bypass it, so the script-free origin is the actual protection.

The residual risk is that anything on the origin can read opt-in credentials
and IndexedDB safety state; a custom domain would remove it. The checkbox
and session-only default belong to the sign-in work. Dependency,
credential and log/export review remain, along with items 3–6.
