# Web test harness

Test-only support for the phase-3 write paths ([PLAN.md](PLAN.md), phase 3
item 6). Everything uses synthetic data; no test can reach the network or
needs credentials.

## Fake intervals.icu upstream

`src/commonTest/.../testing/upstream/` holds a stateful, in-memory
`FakeIntervalsUpstream` with the routes the client uses: athlete profile,
activities (with paging and intervals), wellness, events, training plan,
sport settings, folders, workouts, OAuth token exchange and disconnect. PUTs
change only the fields sent, and JSON null clears a field, as on the real API.
`SyntheticIntervals` seeds a coach, a coached runner with a plan applied, a
coached runner who has not allowed coach apps (OAuth gets 403), and an
uncoached athlete (403).

The fake records every request in `exchanges`, with three things for each:
the response the caller saw, what the stateful handler itself served, and
whether the write landed. `landedWrites()` lists the writes that changed
state, even when a fault hid the response from the caller.

`overlappingWrites` lists writes that were in flight together and conflict
the way `BrowserWriteGuard` locks them: the same athlete, or the same
credential owner (whose owner library every guarded write also locks).

`edit { }` changes state as another client would. `script(...)` places a
`Faults` behaviour in front of the matching requests. A script that answers
without proceeding hides the request from later scripts. The `skip`/`times`
arguments target the nth write, and `ANY_WRITE` matches every non-GET request.
The available faults are:

- status codes: 401/403/404/429 with `Retry-After`, 5xx, and Cloudflare HTML
- `delay`, `hang` and `pause`
- `transportFailure`
- writes that land and then lose their response: `landThenFail`,
  `landThenCloudflare` and `landThenDisconnect`
- `unreadableBody`
- `dropWrite`, which undoes only its own request
- `externalEditBefore` and `externalEditAfter`, for concurrent edits and
  read-back mismatches
- `rewriteJson`

The fake decodes and encodes through the production DTOs, so it checks routes,
authentication and state changes, not field names by itself. To catch a wrong
`@SerialName`, `WireFields` lists the intervals.icu field names literally. Write
body fields outside those lists are recorded in `unknownWriteFields()`, and
`FakeIntervalsUpstreamTest` pins response keys against the same lists.

Adapters:

- Desktop: `upstream.client(credential)` builds the production
  `IntervalsClient` on a `MockEngine` (`src/test/.../testing/UpstreamMockEngine.kt`).
  The adapter records the body's `Content-Type` too. `FakeUpstreamClientTest`
  drives every client route through it and checks the write fields.
- Browser: `upstream.serveFetch { }` replaces `globalThis.fetch` in Node and
  Chrome. Any other origin is refused with a `TypeError` and never reaches the
  real `fetch`. As with a real cross-origin response, the caller can read only
  CORS-safelisted response headers plus those passed in `exposedHeaders`. That
  defaults to none, because which headers intervals.icu exposes (for example
  `Retry-After`) has not been verified. `fetchUpstream(...)` calls the fake
  through `fetch`. `serveFetchWithClientEngine` supplies the production client
  with a browser engine bound to the captured fake fetch, never the live one.

## Write-path matrix

All browser write services must use `WriteReservations` for remote-resource
identities and reserve the preference partitions they read or change as well.
Folder and whole-plan reservations overlap every workout and linked calendar
event in that folder; a workout overlaps an event linked to it. Supply the
owner, folder and workout link when known: an unlinked event cannot imply a
plan association. Whole-plan and folder writes must also reserve every
affected event by its athlete and event ID, including any without a workout
link, before sending a request. Calendar event identity, create intent,
threshold settings and overlapping availability date ranges are athlete-scoped. The IndexedDB
journal checks this same overlap function atomically; opaque preference
partitions conflict by exact key. Existing availability and threshold keys
retain their encoding so pending records remain recoverable.

When further targets are discovered under the write guard, use
`BrowserWriteJournal.expand(previous, next)` before sending requests. Expansion
keeps the operation ID and every previous resource, and atomically refuses
conflicting reservations. It can replace intent details to record progress.
After cancellation or a crash, reload the journal: the old or the expanded
record may have committed; never assume which one without reading it back.

Use `PreferencesAccess.loadScoped(resources)` for safety-sensitive reads,
including every preference partition and remote plan or folder the caller
actually relies on. The unscoped `load()` remains exclusive. A scoped update
must declare the partitions it changes; its compare-and-set preserves unrelated
pending intents and refuses conflicting ones. A scoped update or journal step
whose compare-and-set loses only to unrelated changes is applied again to the
fresh record, for as long as that holds, so a run of unrelated saves cannot
fail it; one whose own partitions or intents moved is refused. Read-only views degrade to
unavailable history when their scope conflicts, rather than blocking the view.
Legacy unscoped pending writes remain exclusive.

Analysis and Accept's pre-write recheck reserve the athlete's full calendar
read window, including the lookback for spans starting earlier. An Accept
context without an analysis date conservatively covers all availability dates.
Shared plan reads include the selected athlete and any shared-plan or recorded
plan owner whose name they return.
Use the exact current intent in `BrowserPendingWriteContext` and to finish it.

`src/wasmJsTest/.../testing/` provides `withWriteHarness { }`. It gives each
scenario a fresh IndexedDB database, the fake served through `fetch`, and
`tab(name)` browsing contexts. All tabs share the origin's storage and Web
Locks, but each has its own `WriteCoordinator`, `BrowserWriteGuard` and
`BrowserPreferencesStore`. The harness refuses to start if an earlier test
leaked a write lock.

The available fault switches are `withQuotaExceeded`, `withStorageUnavailable`,
`corruptStoredRecord` and `withoutWebLocks`. In Chrome only,
`holdInOtherBrowsingContext` holds a real lock from a separate iframe document.

To add a write service:

1. Implement `WritePathUnderTest`: seed, review, a guarded write, an external
   edit that makes the review stale, `verifySucceeded`, and
   `verifyUncertainRecorded`.
2. Copy `WritePathMatrixTest`, with one `@Test` per scenario.

The adapter must map every expected failure to a `WriteOutcome`; an exception
that escapes fails the matrix.

Fault scenarios judge each outcome by what actually landed upstream:

- After any landed write, only SUCCEEDED (checked with `verifySucceeded`) or
  UNCERTAIN is allowed.
- With nothing landed, only FAILED, BLOCKED or UNCERTAIN is allowed.
- An UNCERTAIN outcome must be durably recorded. A fresh review in a new tab
  reconciles a matching landed change to SUCCEEDED without another POST. When
  nothing is found, it remains UNCERTAIN or BLOCKED: a GET cannot prove an
  abandoned POST is no longer in flight. Only explicit user reconciliation
  after checking intervals.icu can authorize a retry.
- A POST counts as clear only when the caller got a 2xx with a readable JSON
  object or array. After any other answer (an error status, a transport
  failure, cancellation, an unreadable body, or a response the caller never saw
  because its tab crashed), the next POST to that collection must follow a
  successful GET of the same collection. This is necessary but not sufficient
  for safe replay: a pending identical intent must also be resolved.
- Every write body may use only the fields `WireFields` lists.
- BUSY or STALE means the fault was never reached, so it fails. Each scenario
  also checks that its fault fired.

The scenarios are:

- success with read-back
- two tabs, and a lock held by another document
- stale review, and read-back mismatch
- each write rejected (5xx and 4xx)
- each write landing with its response lost: disconnect, 502, 504, Cloudflare
  524, or an unreadable body
- a crash after commit, and a crash before commit. Coroutine cancellation runs
  cleanup code that a real tab crash would not, so the record is checked while
  the write is still paused, before cancelling.
- quota failure, unavailable storage, corrupt or missing safety history, and
  missing Web Locks

Two test-only reference paths are built from the existing primitives; neither
is production code. `ReferenceSwapWrite` swaps two events with two PUTs, so
partial failure is real. `ReferenceCreateWrite` creates an away event with a
synthetic identity, persists its intent before the POST and refuses replay
while its outcome is unresolved. The cancellation scenario verifies lock
release, no second POST before the original lands, and reconciliation after
it lands. It also sends an unrelated synthetic athlete write, but does not yet
prove that a production operation using the preference store can proceed.
Separate reference tests require explicit confirmation before retrying a
missing result and refuse to treat an externally edited matching identity as
missing. This confirmation is a test stand-in, not a production UI.
`WritePathMatrixSelfTest` runs deliberately unsafe variants, including
premature replay while the first POST is paused, and checks that the scenario
meant to catch each one fails.
`BlindPostReplayCheckTest` tests the POST replay rule directly.

### Calendar edits

The production move, swap and workout deletion run the matrix through
`MoveWritePath` and `WorkoutDeleteWritePath` (`CalendarEditWritePaths.kt`),
using `runAll(createPath = false)`, which leaves out the POST-only scenario.
A fresh review that finds a pending operation reconciles it from GET requests
first; a deletion whose calendar event is found gone then takes the user's
Retry for its folder workout. Only a failure to enter the write guard maps to
BLOCKED; any other exception fails the scenario. `CalendarEditScenarios` adds
three scenarios for these paths: a crash during the last write, which lands,
must settle with no further request; a crash while each write is in flight
must keep the operation held, sending nothing, until that write lands; and
storage failing just after each write lands must leave it pending and later
reconcile. `assertNoUnsafeResend` allows a second PUT or DELETE to the same
path only when the first did not land and a later successful GET of its
collection returned a JSON array holding the object, a removal's object still
there or an update's fields not as sent; otherwise only after an explicit user
confirmation, which `BrowserCalendarEditsTest` exercises by checking, putting
a landed move back and moving it again. The recorded check requires the
pending record to cover every request already sent (a move's PUTs, a
deletion's phase), and success requires the exact moved dates and accepted
deviations.

`CalendarEditMutantTest` runs unsafe variants of the production services and
checks that each fails its scenario for the expected reason: desktop
semantics (FAILED after a write landed), the in-tab lock only (writes without
Web Locks), no cross-tab guard with progress in memory (a second tab's move
overlaps the first; a second deletion is already refused by the plan record),
progress kept only in memory, releasing an in-flight result without the
user, and recording the writes only after the first has landed.
`BrowserCalendarEditsTest` covers the explicit "I checked intervals.icu"
release, settling a landed move, mapping an event that lost its plan link,
Busy from another tab while a write is in flight, every athlete's pending
edits, previews and imported deletions unaffected by another athlete's or
plan's pending write, unrelated preference saves during an edit, a pending
deletion whose plan folder is gone, releasing a reservation that sent nothing, and the browser default that
refuses to send.

The production Accept runs the matrix through `AcceptWritePath`
(`AcceptWritePaths.kt`) with `runAll(createPath = false)`, and the three
`CalendarEditScenarios`; their checks use `assertNoUnsafeResend` unchanged, as
no matrix scenario writes one path twice. Its review is a real analysis and a
synthetic suggestion that shortens one workout of the applied plan. Index 0 of
the storage scenario shows an event PUT needs no journal write after the
workout's; the one journal write this path can make between them, recording an
event that already holds the edit, has its own storage scenario.
`AcceptScenarios` adds: the event changed elsewhere between the PUTs,
which puts the workout back; a crash while that restore is in flight (recorded,
held until it lands, then released with no write); a workout changed since,
which is not put back; a restore whose answer is lost (read, not resent); a
refused restore and an unreadable workout, both left pending; a workout PUT
answered with an error before it lands late, which stays pending throughout;
storage failing while the restore is recorded, after it lands, right after
the reservation, while a skipped event PUT is recorded and at release; and an event found through the plan record, reserved by its
workout. Each scenario keeps the workout's deviations unless the edit was
written. A spy notes for every write whether a restore was recorded when it was
sent, and `assertNoUnsafeAcceptResend` keeps `assertNoUnsafeResend`'s rule
(user confirmation included) with one exception: a second PUT to the workout's
path whose body is its text before the edit, recorded as a restore first, sent
once a successful GET showed the first PUT applied.
`AcceptMutantTest` checks that each unsafe variant fails for its pinned reason:
desktop semantics, a blind re-PUT (a test-only engine that resends a failed PUT
at once), a restore without its record, recording the writes only after the
first PUT, progress in memory only, auto-confirmation while a write is in
flight, a journal that records another event than the one written, releasing a
workout PUT that may still land, a restore that overwrites a workout changed
since, dropping deviations before the read-back, settling without reading,
releasing a restore in flight, not reserving an event found through the plan
record, and sending an event PUT once recording that it needs none fails. `BrowserAcceptServiceTest` covers another tab's review and
confirmation refused while a PUT is in flight, the user's confirmation, an
event that already holds the edit, a confirmation that keeps the deviations of
an Accept being undone, and the ready browser service.

### Plan writes

`PlanReplacePath` runs the production `PlanWriter` through `browserPlanWriting`: it replaces the runner's applied plan
with a three-workout folder in seven writes (folder, workouts, apply, two removals). `AwayRevisionPath` applies an Away
card through `RevisionService` in five. With a write pending, a fresh attempt resumes it, as **Check again** does. A
path's `SyntheticDay` moves the athlete's today on. Their `verifyUncertainRecorded` checks that every plan request
sent is recorded in the journal as done or as the one sent.

`PlanWritePathTest` runs every matrix scenario for both, one per test, and `BrowserOnlyPlanWritePathTest` the lock
held by another document; `RevisionService` reads the folders and today before taking the lock, as on desktop, so for
the revision that scenario checks only that no write is sent. The matrix's `cancelledWriteReleasesItsGuards` expects
a create to finish without another write, but a plan write sends its remaining steps once a cut-short one is found,
so `PlanWriteScenarios` adds, for both paths:

- each request in turn left unanswered by a crashed tab: an unrelated write proceeds, a fresh attempt sends nothing
  while it may still arrive, and once it lands the plan is finished without sending it again;
- paused at the folder POST, the first workout POST and the apply, the journal refuses operations on the replaced
  plan and the events its prompt counted and, once the folder exists, on the new folder and its record.

`PlanWriteFaultTest` covers what the matrix can't: the journal failing at each of its updates after a landed write;
the record failing to store after the apply; abandoning against a live write, a crashed tab's request in flight, a
write that changed, and a record that can't be stored; which folders and workouts Check again may adopt (another
start, several folders, the user's own folder with workouts, applied or recorded, another workout); removing only
confirmed workouts; each read-back mismatch; the applied plan changing before the apply; the time zone disappearing
after it; a resume on a later day or without the time zone, a removal sent again on a later day, and the removal
recheck failing to read the calendar or the safety history; Check again while another operation holds the athlete's
safety history; and a revision refused, or retried, on a new day. The journal-failure scenario counts a clean write's
journal updates first, so a new update is covered without editing the test. `BrowserPlanWriterTest` covers
sending again only once the user allows it, abandoning, clearing a write that sent nothing, and a pending plan write
leaving other athletes and plans readable and writable.

`PlanWritePathMutantTest` shows each scenario catches an unsafe variant, for its own reason: forgetting a request in
flight, recording progress only after each request, retrying without confirmation, reserving too little or reserving
the new folder late, adopting any folder or workout, removing unconfirmed workouts or removing without a time zone,
and an Away revision losing its
confirmed workouts or what it revises. The adoption and removal mutants replace the internal `PlanWriteMatching`;
production uses only `SafePlanWriteMatching`.

Wiring the browser plan screens: build the writers with `browserPlanWriting(session, databaseName)`, whose session uses
`BrowserWriteCoordinator` and `BrowserPreferencesAccess` on the same database. Show its pending writes after a reload,
and on a failure with `pendingWriteId` offer **Check again** (`resume`), **Send again** (`resume` with
`retryUnresolved`, after asking the user to check intervals.icu) and **Abandon** (`abandon`).

## Running

```sh
./gradlew build                                         # JVM + Wasm/Node; no Chrome needed
./gradlew wasmJsBrowserTest -PenableBrowserTests=true   # the same Wasm tests in ChromeHeadless
```

Node uses fake-indexeddb and an in-memory Web Locks stand-in. Chrome uses its
real IndexedDB and Web Locks. Test classes named `BrowserOnly*` need a second
real document: `wasmJsNodeTest` excludes them, and they fail rather than pass
when no browser is present, whichever task runs them.

`.github/workflows/browser-tests.yml` runs the Chrome tests on `ubuntu-latest`
for pushes to `main`, pull requests and manual runs. If Chrome's sandbox cannot
start on the runner, switch Karma to `useChromeHeadlessNoSandbox()` for CI
only.

Release checks of the built pages in Chromium, Firefox and WebKit (Pages
subpath, CSP, narrow screens, keyboard, accessibility) are separate and opt-in;
see [RELEASE_CHECKS.md](RELEASE_CHECKS.md).

Use `runHarnessTest` for harness tests, not plain `runTest`. Under `runTest`,
virtual time jumps ahead while the test waits on IndexedDB, Web Locks or
`fetch`, so a `withTimeout` or `delay` in the code under test can fire
spuriously. `runHarnessTest` runs the body in real time.

## Browser sign-in

`src/wasmJsTest/.../web/` tests sign-in with in-memory Web Storage
(`FakeStorage`) and address (`FakeLocation`), and the production client on the
fake upstream through `serveFetchWithClientEngine`. `BrowserSignInTest` runs
the shared holder end to end: API-key and OAuth sign-in, the redirect round
trip and its URL cleanup, replayed and mismatched callbacks, denial, an
exchange timeout (virtual time), revocation of an unusable or cancelled token,
401/403/404 wording, remembering off by default, opting in across tabs,
unticking in one tab and opening another, a reload that must not pair its own
signed-out account with another tab's remembered credential, disconnect
leaving no account identity remembered, ticking "Remember me" while signed
out, a key replace whose account save fails, and blocked storage. `BrowserOnlySignInWindowTest` checks the real
`sessionStorage`, `localStorage`, `location` and `history` glue in Chrome.

## Known gaps

- The fake does not parse workout descriptions into `workout_doc`. To test
  read-back verification that depends on it, pass
  `UpstreamOptions(workoutDoc = ...)`.
- Plan application adds one event per folder workout. The real server's
  handling of existing and past events is not modelled.
- The CORS-exposed response headers of intervals.icu are unverified. Code that
  depends on `Retry-After` must also work when it is absent.
- A real second tab cannot run Kotlin code. Tab-to-tab tests share one Wasm
  instance, and only lock ownership is checked across real documents.
- Tests cannot model external writers on other devices or desktop at the same
  time, beyond scripted edits.
- Sign-in against the real intervals.icu (redirect URI registration, token
  endpoint CORS, scopes granted, revocation and coach permissions) can only be
  checked on the deployed Pages URL with a disposable account.
