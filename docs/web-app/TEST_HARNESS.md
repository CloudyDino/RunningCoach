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

Every request is recorded in `exchanges` with its result.
`overlappingWrites` lists writes to the same athlete that were in flight
together. `edit { }` changes state as another client would. `script(...)`
places a `Faults` behaviour in front of the matching requests. The available
faults are status codes (401/403/404/429 with `Retry-After`, 5xx, Cloudflare
HTML), `delay`, `hang`, `pause`, `transportFailure`, `landThenFail`,
`landThenDisconnect`, `unreadableBody`, `dropWrite`,
`externalEditBefore/After` (for concurrent edits and read-back mismatches)
and `rewriteJson`. The `skip`/`times` arguments target the nth write (for
partial failure), and `ANY_WRITE` matches every non-GET request.

Adapters:

- Desktop: `upstream.client(credential)` builds the production
  `IntervalsClient` on a `MockEngine` (`src/test/.../testing/UpstreamMockEngine.kt`).
  `FakeUpstreamClientTest` uses it to check that the fake serves the shapes the
  client reads and writes.
- Browser: `upstream.serveFetch { }` replaces `globalThis.fetch` in Node and
  Chrome. Any other origin fails with a `TypeError`, as a network or CORS
  failure would. `fetchUpstream(...)` calls the fake through `fetch`.

## Write-path matrix

`src/wasmJsTest/.../testing/` provides `withWriteHarness { }`, which gives a
fresh IndexedDB database, the fake served through `fetch`, and `tab(name)`
browsing contexts. All tabs share the origin's storage and Web Locks, but each
has its own `WriteCoordinator`, `BrowserWriteGuard` and
`BrowserPreferencesStore`. The available fault switches are
`withQuotaExceeded`, `withStorageUnavailable`, `corruptStoredRecord`,
`withoutWebLocks` and, in Chrome only, `holdInOtherBrowsingContext`, which
holds a real lock from a separate iframe document.

To add a write service, implement `WritePathUnderTest` (seed, review, guarded
write, an external edit that makes the review stale, and success checks), then
copy `WritePathMatrixTest` with one `@Test` per scenario. The scenarios cover:
success with read-back, two tabs, a lock held by another document, stale
review, read-back mismatch, each write rejected, each write landing with its
response lost, quota failure, unavailable storage, corrupt or missing safety
history, missing Web Locks, and a cancelled (crashed) write. `ReferenceMoveWrite`
is a test-only example built from the existing primitives; it is not the
production move.

## Running

```sh
./gradlew build                                         # JVM + Wasm/Node; no Chrome needed
./gradlew wasmJsBrowserTest -PenableBrowserTests=true   # the same Wasm tests in ChromeHeadless
```

Node uses fake-indexeddb and an in-memory Web Locks stand-in. Chrome uses its
real IndexedDB and Web Locks and runs the separate-document lock scenario.

## Known gaps

- The fake does not parse workout descriptions into `workout_doc`. To test
  read-back verification that depends on it, pass
  `UpstreamOptions(workoutDoc = ...)`.
- Plan application adds one event per folder workout. The real server's
  handling of existing and past events is not modelled.
- Retry timing follows the client's fixed backoff; the fake only sends
  `Retry-After`.
- A real second tab cannot run Kotlin code. Tab-to-tab tests share one Wasm
  instance, and only lock ownership is checked across real documents.
- Tests cannot model external writers on other devices or desktop at the same
  time, beyond scripted edits.
