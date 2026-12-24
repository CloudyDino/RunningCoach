# Kotlin/Rust domain parity

The Kotlin app at the repository root (`..` from `tauri-app/`) is the behavioural oracle. The parity corpus
is generated from its real `PlanGrid`, `PlanRequestValidator`, `PlanGenerator`, `WeekSpreads`,
`LayoffRule`, and `QualityRules` code; no Rust output is used to produce it.

## Regenerate

From `tauri-app`:

```bash
scripts/parity/regenerate-plan-fixtures.sh
```

The script injects `scripts/parity/ParityFixtureExporter.kt` into the oracle's JVM test source set
for that invocation, runs only `ParityFixtureExporter.exportParityFixtures`, and leaves the Kotlin sources
unchanged. `RC_ORACLE_REPO` may select another local oracle checkout. It records the exact Git
source-tree revision (`HEAD:src`) in `crates/domain/tests/fixtures/parity/.source-revision`, so
migration-only commits do not invalidate otherwise unchanged Kotlin fixtures.

Current fixtures:

- oracle `src/` tree revision: `e86bb002d90aed53f72c130d7a8ac986c491bde5`
- `plan-corpus.tsv.gz` (gzipped, 2.7 MB; 18.9 MB inflated): 3,165 rows.
  - All 2,700 `PlanGrid.cases`: both methods, five race distances, 3–7 runs, 8/12/19 weeks, six
    volume bases, three ceiling states, rotating VDOT, unit, down-week and past-peak axes.
  - 465 extra requests (review D2):
    - Base (8/12/19 weeks), Maintenance and Post-race goals for both methods at 3–7 runs, three
      volumes and three recovery distances;
    - the 4-run Base hill-sprint guard case (Daniels, 6 mi, Saturday long run, 3–5 runs);
    - away stretches, dated LIMITED days and limited weekdays (held weeks and their rise-cap
      exemptions);
    - multi-run recent histories for the 1.3× 30-day spike guard (164 plans hold a guard week);
    - the edited-current-volume flag on and off;
    - 24 requests the validator rejects (INVALID) or blocks (BLOCKED).
- `rule-corpus.tsv`: differential scenarios for `WeekSpread`, `LayoffRule`, `QualityRules`
  (including the three-zone rule 3 case), `AwayRule` and `VolumeRules`
- `write-path-corpus.tsv.gz` (from `WritePathExporter.kt`): 84 plans — every 37th plan-corpus
  case that validates — each with the full request and Kotlin's answers on the write path:
  `RulesEngine.planChecks` (rule, name, fingerprint), `PlanVerifier.preWrite` (check, status,
  detail), `RulesEngine.analyse` suggestions (every field), two `MoveCheck`s (+1 day and −2 days),
  a `DeleteCheck`, and a `Realigner` proposal judged 25 days in, after a 10-day layoff (`REBUILT`
  58, `NONE` 24, non-realignable 2). Text compares by SHA-256 prefix, doubles by raw bits and
  every list in the order Kotlin returns it. Read by
  `cargo test -p runningcoach-app --test write_path_parity`, since the realign input goes through
  the app's `DtoMapping.planRecord` and `PlanRecordAnalysis.realignInput`.

Calendar read batch A has a separate, pinned corpus:

```bash
RC_ORACLE_REPO=.. scripts/parity/regenerate-calendar-read-fixtures.sh
```

The script injects `CalendarReadExporter.kt` into the isolated oracle's JVM tests and requires
exactly one passing `com.runningcoach.domain.CalendarReadExporter.exportCalendarReadFixtures`
test. `crates/app/tests/fixtures/calendar_read/.source-revision` pins full oracle commit
`38fc347a08dde52492a99f695039fefd9d0ecc89`; the checked `calendar-read-corpus.tsv` covers
4/5/6-week grids, leap February, ordered entries, raw `f64` bits for weekly planned/done volume,
status counts, cross-window pairing, an early-starting upstream span, agenda span/rest rows,
applied/unapplied selection, aligned/misaligned folders and midnight versus timed exclusive ends.
The Rust integration target regenerates the identical rows from `calendar_month`/`calendar_agenda`
and requires a byte-for-byte match:

```bash
cargo test -p runningcoach-app --test calendar_read_parity
```

The 2026-12-24 final wiring adds record-aware, non-differential contract evidence around that
corpus: the native production constructor reads an owner/selected-athlete/folder-bound
`PlanRecord`, validates method, moved-link and complete-deletion behavior, and reruns mapping after
a month-only event read. Foreign, malformed, unreadable and absent records remain unowned; those
paths are contract tests rather than regenerated Kotlin golden rows.

Slice 05 batch B adds no Kotlin differential corpus. Its six Calendar edit-gate oracle cases are
adapted as F6/read-status contracts: current-app live records, explicit external method choice,
missing/foreign/malformed/unreadable context, no-plan loose eligibility, strict athlete zone and
native/browser busy/storage refusal. Every preparation and method-choice test asserts no upstream
mutation route is exposed.

## Comparison contract

The Rust integration tests reconstruct the original request and run the Rust validator/generator.
Each plan row carries the full `PlanRequest` the oracle validated, encoded field by field, and the
Rust test decodes it rather than rebuilding the Kotlin fixtures' defaults. They compare:

- validation outcome (plan, INVALID or BLOCKED), with every INVALID error's field and message and a
  BLOCKED message byte-for-byte;
- every workout's day, date, week, kind and `f64` bits field-by-field;
- 64-bit SHA-256 prefixes of exact workout name, description and canonical step tree;
- every planned week's index/full-week/phase/down-week and `f64` bits;
- a SHA-256 hash of canonical plan-intent fields;
- `f64` default-ceiling and week-1 guard values by raw bits.

Discrete values and byte strings are byte-exact. Plan arithmetic is compared as raw IEEE-754 bits,
not rounded: this intentionally catches a different cross-language calculation or summation order.
The focused rule scenarios use the same rules for scalar fields and canonical step hashes.

## Run

```bash
cargo test -p runningcoach-domain --test plan_parity
cargo test -p runningcoach-domain --test rule_parity
cargo test -p runningcoach-app --test calendar_read_parity
```

At oracle source-tree revision `e86bb002...`, all 3,165 plan rows and all six focused rule scenarios
pass. The plan test also asserts the corpus still covers every goal type, held weeks, limited
weekdays, the spike guard, the edited flag and both rejection kinds. The domain crate is built at
`opt-level = 2` in dev, so `plan_parity` takes under a minute in a debug `cargo test`. The test intentionally fails any non-exact difference rather than weakening the
oracle or adding a tolerance.

## 2026-12-23 — K2 storage cleanup

K2 changes only the new app's stored-preference representation. Local Away fixtures that reached
domain tests now supply equivalent `CalendarSpan`s directly and preserve the same behavioural
outputs; no parity row or behavioural golden is changed or regenerated. The shared stored-state v1
golden is intentionally updated to remove the deleted local Away/injury fields. Persisted dates use
typed `NaiveDate` values with the same canonical JSON spelling, while external DTO dates remain
strings. There is no Kotlin storage-byte compatibility contract.

## 2026-12-23 — Slice 02 A Dashboard read inputs

Dashboard batch A adds no generated differential corpus: it ports the read boundaries and the
pure `DashboardFigures.weekProgress` calculation. Two Rust unit cases mirror the planned/completed/
missed/to-go and `today` semantics from `DashboardFiguresTest`. The app integration target runs the
real client and native transport through F5b and checks the oracle's selected-athlete 12-week and
wellness windows, owner-library scope, widened event range, stale selection token and zero writes.
Kotlin sources and existing parity fixtures remain unchanged at oracle `38fc347a`.

## 2026-12-23 — Slice 03 plan-builder read corpus

From `tauri-app`, regenerate batch 1a behavior with:

```bash
RC_ORACLE_REPO=/path/to/oracle scripts/parity/regenerate-generator-fixtures.sh
```

The script injects `scripts/parity/GeneratorFixtureExporter.kt`, runs one exporter test twice and
requires byte-identical output. `crates/app/tests/fixtures/generator/generator-corpus.tsv` covers
next-Monday defaults, weekday availability, touched fields, exact request error keys, generated
weeks/workouts and raw ceiling/VDOT bits. `.source-revision` pins the oracle `HEAD:src`.

```bash
cargo test -p runningcoach-app --test generator_parity
```

The corpus is read-only. It intentionally excludes plan/history imports, the 1b codec and every
Create, Apply, Goal and Realign path.

## 2026-12-23 — Slice 03 batch 1b storage goldens

The new-app storage contract has no Kotlin byte parity:

- `crates/data/tests/fixtures/stored_state/v2.json` is the current outer state golden;
  `v1.json` remains the input for the tested v1→v2 migration;
- `crates/data/tests/fixtures/plan_record/v1.json` pins the independently versioned local
  `PlanRecord`;
- `crates/data/tests/fixtures/plan_details/v1.json` pins the canonical shared payload; the block
  framing, replacement and foreign/malformed/unsupported cases are covered in
  `crates/data/tests/plan_details.rs`.

`cargo test -p runningcoach-data --test plan_details` and
`cargo test -p runningcoach-data --test stored_state` must pass without fixture regeneration.
Read-only shared-detail merging is exercised in `runningcoach-app`; no Kotlin storage encoder is
used to regenerate these fixtures, and no legacy Kotlin marker participates in parity.

## 2026-12-23 — Slice 05 A availability write paths

Batch A does not change or regenerate `write-path-corpus.tsv.gz`. The existing 84 generated-plan
write checks remain authoritative for `MoveCheck`/`DeleteCheck`, while
`crates/app/tests/availability_write_paths.rs` adds separate synthetic HTTP evidence for the
availability service:

- create and change paths run through the shared F5b/F6b `WriteMatrix`;
- the exact ticket/create and checked-row/change baselines each run 100 times with zero failures;
- read-only `check` and attested release perform no upstream write;
- the shared `legacy_injury_tags_are_ordinary_calendar_events` fixture proves old tags carry no
  report or resolution authority.

Kotlin remains the behavior source at `38fc347a`; no JVM, Kotlin, stored-state or differential corpus
fixture is regenerated by this batch.

## 2026-12-24 — Slice 02 B analysis read contracts

Batch B does not regenerate or replace the existing plan/write parity corpora. Its read behavior
is held by `crates/app/tests/analysis_read.rs` (scoped GET windows, owner/athlete identity, fresh
injury marker, record-aware merge, method-hint non-write and stale fresh-recheck evidence) and
`suggestions_summary.rs` (the six summary behaviors plus stale and retained-count cases). The
Kotlin behavioral source remains `38fc347a`; the live fixtures are synthetic and contain no
Kotlin storage bytes. A compact Kotlin Dashboard/analysis read exporter remains owed by slice 02
when the full projection parity is implemented.

## 2026-12-24 — Slice 02 C Dashboard projections

Batch C adds synthetic golden assertions for the versioned Dashboard DTO (canonical elapsed/moving
time, future Form, classified kind, applied-plan provenance and nested repeat steps), plus a
real-adapter projection test and the `dashboard-read` browser flow on both app targets. The
historical week split deliberately carries an unknown state before paired plan/event coverage
instead of manufacturing a classification. The compact Kotlin Dashboard/read exporter described
by the slice remains unimplemented, so this batch does not claim numeric Kotlin differential
parity beyond the existing ported domain cases.
