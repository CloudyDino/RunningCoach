# Web app implementation plan

Companion to [SPEC.md](SPEC.md). This is a proposed sequence, not an
authorization to implement or deploy. One developer-day is one focused
engineering day; ranges exclude waiting for external OAuth approval and assume
one experienced developer, managed infrastructure and synthetic test data.
Each numbered task is intended to be independently committable, with passing
affected checks and desktop behavior preserved. A task may be split further
without weakening a release gate.

| Phase / milestone | Effort | Cumulative | Outcome |
|---|---:|---:|---|
| M0: decisions and experiments | 2–4 days | 2–4 | Compatibility and API evidence, baseline, release decision |
| M1: shared core builds on desktop and Wasm | 6–10 days | 8–14 | KMP layout, portable core and meaningful tests |
| M2: read-only web | 7–11 days | **15–25** | Private preview of Dashboard and Calendar |
| M3: safe write-enabled feature parity | 12–19 days | 27–44 | Review/confirmation, persistent journal and write gates |
| M4: production hosting and release | 5–8 days | **32–52** | Operational, monitored release after approvals |

These are ranges for the whole phase, not task-level promises. Full parity
assumes existing feature behavior, but cross-client synchronization beyond
the agreed safety model, a major UI redesign, compliance certification and
external audit are excluded. M2 does not depend on M3. M3 cannot be publicly
enabled without the M4 operational controls and the multi-client decision.

## M0 — Establish facts and make decisions (2–4 days)

**Desktop effect:** none. No application behavior changes.

1. Capture the current `./gradlew test` report's actual executed, skipped and
   failed counts, and desktop build/packaging baseline. Keep the 1,825 source
   annotation matches separate from executed parameterized/dynamic cases.
2. Create a throwaway KMP/Wasm compatibility spike outside production paths:
   compile the pinned Kotlin, Compose, Material3, serialization, coroutines,
   relevant Ktor engine and resources. Measure initial bundle and load times
   on candidate browsers. Discard or isolate the spike; do not claim that a
   Hello World proves the full UI ports.
3. With owner-provided **test** accounts and a registered OAuth client, check
   approval, registered callbacks, PKCE, token exchange and scope mapping for
   each API operation; test coached-athlete opt-in and 429/error responses.
   No production credentials or real athlete data. If unavailable, keep
   OAuth/CORS assumptions open; use a fake upstream for subsequent work.
4. Verify browser-origin CORS for real successful read and error responses,
   and token POST from the intended origin. The credential-free observations
   in SPEC are not proof for authenticated requests. Document results without
   copying tokens or personal payloads.
5. Agree on supported browsers, hosting/operator, privacy and retention,
   read-only rollout, export/import, external-writer policy and whether
   upstream conditional writes are available. If no acceptable concurrent
   write policy exists, M2 may proceed but M3 must remain disabled.

**Gate:** reproducible desktop baseline and documented decision/risks; known
compatibility blockers resolved or time-boxed. No live write tests without
explicit approval and a disposable test account.

## M1 — Restructure and share core (6–10 days)

**Desktop effect:** same UI, keyring, preferences and installers; only build
and internal boundaries change. Keep the desktop build green after each
commit, including the release configuration.

1. Introduce the Kotlin Multiplatform plugin with a JVM desktop target and
   `wasmJs` browser target, `commonMain`, `desktopMain`, `wasmJsMain`,
   `commonTest` and desktop JVM test source sets. Preserve dependencies,
   desktop entry point, JDK 21, Compose packaging, jlink and ProGuard rules.
   Add a minimal Wasm entry point without exposing a product feature.
2. Update repository/source-scanning helpers and `WriteSafetyTest` to enumerate
   all production roots and server modules; retain equivalent allow-lists.
   Prove the check fails on a controlled fixture violating the rule. Do this
   **before** moving any covered write path.
3. Define narrow clock, storage, transport, logging, identity/hash and
   dispatcher boundaries where needed. Keep the existing file store and
   keyring implementations on desktop; don't change JSON behavior.
4. Port date/time models and arithmetic in small cohesive batches using
   `kotlinx-datetime`/Kotlin time and explicit adapters as proven by the
   spike. Cover leap days, week boundaries, athlete time zones, DST, date
   parsing/formatting and existing serialized records with golden tests.
5. Port numerical and deterministic helpers: preserve rounding modes and
   halfway/negative cases; preserve hashes, UUID/ID generation, locale output
   and stable suggestion/deviation fingerprints. Choose fixed-point or a
   multiplatform decimal dependency only after comparison tests.
6. Move pure domain, shared DTOs and portable UI primitives into common
   sources in batches. Replace `serializer(body.javaClass)` with explicit
   typed serialization where common code needs it; move classloader fonts to
   Compose resources. Preserve the desktop client's API/error behavior.
7. Port test fixtures and genuinely portable rule tests to `commonTest`;
   retain JUnit, filesystem, keyring, source scans, screenshots and packaging
   checks in desktop JVM tests. Ensure the JVM runner still executes the
   common tests. Configure a Wasm browser test runner, compile shared core
   and run a representative portable set on both targets.
8. Keep desktop shortcut OS detection, window/AWT wiring, native engine and
   secrets in desktop code. Add Wasm adapters without presenting mutation
   entry points. Record files and capabilities that fail to port.

**Gate:** desktop tests and relevant release packaging remain green; Wasm
builds and shared tests run on both targets. Compare baseline test execution
counts, explain intentional differences, and verify no write-safety scan has
lost coverage. Confirm actual Gradle task names after the restructure rather
than assuming existing `test` mappings.

## M2 — Read-only web preview (7–11 days)

**Desktop effect:** unchanged user-facing behavior and storage. Any shared UI
changes must be regression-tested on desktop.

1. Add a separate Ktor JVM BFF module and same-origin versioned read API.
   Implement strict endpoint/method allow-lists; no public generic proxy and
   no mutation operation exists in this milestone. Use a fake upstream and
   synthetic data for automated tests.
2. Add OAuth login with registered redirect, state and PKCE; store client
   secret and encrypted bearer token server-side. Implement opaque secure
   session cookies, CSRF/Origin protections and per-request authorization.
   Mock denied, revoked and partial grants; do not enable real OAuth until
   approval is obtained.
3. Provide account/athlete selection, including coach opt-in errors; verify
   that a principal cannot select or query an unauthorized athlete even by
   manipulating IDs. Use least privilege as established in M0.
4. Add a minimal durable server store for account configuration and
   authorization/session metadata, with migration, encryption and deletion
   policies. Treat plan context imported from desktop as absent until a
   separately reviewed import exists; do not synthesize safety records.
5. Port Dashboard screen, holder and data mapping to shared UI/BFF contract.
   Show fixtures, loading, empty, missing plan context, upstream errors and
   rate limits; persist units/theme per account.
6. Port read-only Calendar month navigation and event detail, including
   away spans. Remove or disable all mutation affordances with an explanation;
   verify no underlying UI callback or BFF request can trigger writes.
7. Adapt browser font/resources, route and same-origin session handling.
   Test narrow layouts, supported browsers, touch, keyboard, focus,
   screen-reader semantics and browser shortcut conflicts.
8. Add browser end-to-end tests backed by a fake BFF/upstream, including
   login, logout, coach isolation, no token exposure and a network assertion
   that no upstream training-data mutation is possible; OAuth token exchange
   and disconnect are separately allowed. Add a private preview deployment
   with TLS, managed secrets and sanitized logs.

**Gate:** real or explicitly deferred OAuth validation; readable supported
Dashboard and Calendar with synthetic fixture parity; hard server-side
read-only enforcement; no cross-user leakage or secret in browser output.
If OAuth approval is pending, the fake-auth preview is not a public release.

## M3 — Writes and durable safety (12–19 days)

**Desktop effect:** existing writes and keyring remain unchanged. Export adds
an explicit user-triggered flow only if the owner approves migration; no
automatic desktop data transfer or implied global lock.

1. Define versioned server models for plans, away records, moved/deleted
   workouts, deviations and operation journals. Add constraints, optimistic
   revisions, backup/restore and transactional updates. Failure to load
   safety state blocks writes rather than substituting an empty plan.
2. Implement opt-in desktop export and BFF import with schema, owner, athlete
   and folder validation; show conflicts and reject ambiguous/stale data.
   Never export keys. Add compatibility fixtures for historical JSON and
   restore/re-import; document that subsequent desktop changes require
   reconciliation.
3. Implement cross-replica owner-library and athlete-calendar lock
   acquisition with deterministic ordering, immediate busy response and
   durable operation ownership. Model crash recovery, uncertain upstream
   calls and fencing limits explicitly; never auto-take over an unsafe
   expired lease. Test concurrent sessions, replicas and unrelated resources.
4. Persist an intent/journal before each write sequence; persist intermediate
   results and outcome, perform read-back and expose clear recovery after
   timeout, disconnect or crash. Do not blindly retry non-idempotent
   operations. Simulate DB failure both before and after the upstream call.
5. Adapt existing JVM write services behind narrowly authorized BFF endpoints.
   Keep the `WriteSafetyTest` matrix effective across all new source roots;
   add contract tests for every allowed write and forbidden call path.
6. Add calendar move/swap, delete and availability create/edit/delete behind
   the safety gate. Preserve exact previews, blocked dates, reasoned
   deviations, confirmation, read-back and unfinished-delete recovery.
7. Add plan builder preview for both methods and all four plan types; add
   create/apply/replace with existing verification, explicit review, counts,
   stale-preview rejection and precise receipts.
8. Add Suggestions, reject/accept, Away, Limited and Realign flows, preserving
   each desktop review and write semantics. Cover changed calendars,
   previously moved/deleted workouts, unavailable time zones and incomplete
   safety records with no-write assertions.
9. Verify multi-client policy: test external changes before/after review;
   obtain upstream conditional-write support or implement an owner-approved,
   clearly communicated single-writer beta restriction and recovery process.
   Because upstream operations are not transactional, do not claim that
   local checks eliminate external races. Leave writes disabled if this gate
   is unresolved.

**Gate:** all SPEC write acceptance criteria, safety allow-list and
cross-replica/crash/concurrency tests pass; review and recovery are exercised
with synthetic data and disposable test accounts. Feature flag defaults off.

## M4 — Hosting and release (5–8 days)

**Desktop effect:** keep tag-triggered desktop release matrix and installers;
add separate web build/deployment jobs without publishing secrets or changing
desktop credentials. Web rollout and rollback are independent.

1. Provision HTTPS same-origin deployment, managed database, encryption
   keys, secrets and least-privilege identities. Configure Wasm MIME, CSP,
   asset caching, callback URLs and routing; document costs and ownership.
2. Add CI for desktop JVM tests, safety scans, shared Wasm tests, browser
   end-to-end tests, BFF integration/security checks and web distribution.
   Retain `release.yml` desktop tests and per-OS packaging; pin deployment
   actions and avoid exposing secrets to untrusted pull requests.
3. Add structured, redacted logs, uptime/error/quota monitoring, alerting,
   incident response, credential rotation and a tested database restore.
   Verify migrations and rollback across mixed versions; do not log wellness
   data, auth headers or sensitive query parameters.
4. Document privacy, retention, support, revocation, deletion, accessibility
   and upstream data limitations. Obtain required OAuth approval, operational
   ownership and user sign-off on the external-writer risk.
5. Run staged smoke tests with synthetic accounts for login, read-only views,
   authorized coaching, safe writes and recovery. Roll out read-only first;
   enable writes only behind an explicit flag after M3 and operational gates.

**Gate:** signed-off security/privacy and safety decisions, successful
restore/rollback and supported browser checks, working OAuth approval,
desktop release path still intact, and named operator. If any gate fails,
keep the web product read-only or private.

## Ongoing validation strategy

- Never connect automated tests to the live intervals.icu API. Exercise
  network failure, 429, malformed data, ambiguous write results, retries,
  cancellation and partial writes with fake engines and server fixtures.
- Maintain desktop baseline and compare portable rule output on JVM and Wasm
  for representative synthetic plans, formatting and historic records.
- Test browser and BFF as separate trust boundaries: authorization, CSRF,
  storage isolation, malicious IDs, no upstream training-data writes in M2,
  and no secret leakage in built artifacts or logs.
- Preserve `docs/DOMAIN.md` manual checks M4/M5 as explicit release risks;
  a successful web build does not prove upstream display or date behavior.
