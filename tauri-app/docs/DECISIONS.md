# Decisions — Tauri + Svelte migration (issue #22)

Every decision made during this migration, with the date and the reason. The Kotlin app in `../app` is the
behavioural oracle; nothing here drifts from it without being written down.

---

## 2026-12-16 — Workspace and language

- **Domain core is Rust.** Issue #22 recommends Option C (full Rust/TypeScript rewrite, pure-Rust domain
  compiled natively for Tauri and to Wasm for the web). Chosen over a TypeScript-only domain because: typed
  invariants (the Kotlin domain leans on sealed interfaces and exhaustive `when`s that TS lacks), one
  implementation across desktop and web instead of two, native speed for the generator's search loops, and
  deterministic float behaviour that can be differentially tested against the JVM. The cost — a second
  language and a FFI boundary — is accepted; the TypeScript side stays thin (presentation + commands).
- **Workspace lives at `tauri-app/`**, a sibling of `app/`, named per the repo owner's instruction. All
  migration changes happen here; `app/` is untouched.
- **`git init` inside `tauri-app/`** (local only, no remote) so the new workspace has its own history. Stated
  as an assumption; the owner can re-point the remote later.
- **Port order:** constants → VDOT → volume maths → decimal formatting → time/volume/date formatting →
  training methods & taper → plan model types → anchors / spike guard / availability → (later) generator,
  validator, rules, verifier. Logic first, UI later, per the owner's instruction.

## 2026-12-16 — Domain modelling

- **`TrainingMethod` is a closed enum, not a trait.** Kotlin's `TrainingMethod` interface has exactly two
  implementations (`DanielsMethod`, `SinglesMethod`); the other hits are function parameters. A Rust enum
  (`TrainingMethod::Daniels(..) | Singles(..)`) keeps a method a value, avoids `Box<dyn>`/generics, and makes
  exhaustive matching compile-checked like Kotlin's `when`. The overridable constructor fields stay as public
  struct fields with `Default`.
- **Kotlin `internal var` globals (`ProgressionRule.riseCapping`, `RunSpikeGuard.generating`) become
  `static AtomicBool`** with the same get/set semantics. They are test-only toggles in Kotlin; the atomic keeps
  them safe across threads without changing behaviour.
- **Kotlin types map as:** `Long`→`i64`, `Int`→`i32`, `Double`→`f64`, `String?`→`Option<String>`,
  `List<T>`→`Vec<T>`, `Set<T>`→`HashSet<T>`/slice, `Map<K,V>`→`HashMap<K,V>`, sealed interface→enum,
  data class→struct, `object`→module free functions.
- **Dates:** kotlinx-datetime `LocalDate`→chrono `NaiveDate`, `LocalDateTime`→`NaiveDateTime`,
  `DayOfWeek.ordinal`→`Weekday::num_days_from_monday()`. Both are proleptic Gregorian, so day counts, weekday
  ordinals and arithmetic agree. Kotlin's truncating `Long / Int` is kept where it matters
  (`plan_weeks_between`), and floor division where Kotlin floors (`week_index_from`).
- **Date-range deviation (chrono vs kotlinx):** kotlinx-datetime's `LocalDate` spans years ±999999999; chrono's
  `NaiveDate` only spans ±262143. Realistic running dates (1900–2100) are unaffected, but an extreme year that
  java.time accepts reads as `None` here — visible in `display_date_parse.rs` (`1 Jan +999999999`). This is a
  known, accepted limit of the date library, not a logic difference.
- **`PlanAvailability` is ported core-only.** The struct and its four query methods (`at`, `awayStretches`,
  `limitedStretches`, `limitedSpans`) are self-contained and land in `plan_availability.rs`. Its `around`
  companion is deferred because it needs `CalendarSpan`, `Availabilities.resolveRange` and `GradedReturn.window`,
  none of which are ported yet. `limitedSpans`' Kotlin `groupBy` + `sortedBy { first }` is reproduced with a
  `HashMap` group then a sort by first day; that sort is a total order because two stretches can never share a
  first day, so the result is deterministic despite the hash iteration.

## 2026-12-16 — Float and rounding semantics

- **Kotlin `roundToInt`/`roundToLong` (ties toward positive infinity) → `num::kotlin_round`.** This is *not*
  Rust's `f64::round` (ties away from zero) and *not* `floor(x + 0.5)`: the addition misrounds the double one
  ulp below a tie (`0.49999999999999994 + 0.5 == 1.0`, while Java's `Math.round` — which Kotlin/JVM delegates
  to — correctly gives 0). The floor-then-remainder form matches the documented Kotlin contract on every
  platform. Verified against the JVM.
- **Decimal formatting rounds the shortest decimal representation, not the binary value.** The common
  `roundedDecimal` algorithm is ported verbatim (notation-agnostic: it parses mantissa and exponent), using
  `ryu` for the shortest round-trip representation. `formatDecimal(1.005) == "1.01"` and
  `formatOneDecimal(9.95) == "10.0"` — both confirmed against a Java 21 oracle. Java's `String.format("%.1f")`
  empirically rounds the shortest representation too (not the exact binary value), so one algorithm covers both
  the JVM and Wasm actuals.
- **Non-finite handling:** `formatDecimal`/`roundIntegralDecimal`/`ceilingOneDecimal` return `Err` where Kotlin
  throws `IllegalArgumentException` (`require(isFinite)`); `formatOneDecimal`/`formatThreeDecimal` render
  `NaN`/`±Infinity` as strings, as Kotlin does. `distanceFigure` errors for non-finite metres in the KM branch
  (as both platforms do) and renders `±Infinity` in the MI branch.
- **Differential oracle:** `crates/domain/tests/oracle/Oracle.java` replicates the JVM actuals from `Format.kt`
  exactly and emits a 10,072-double corpus (curated edges + 5,000 from `Random(4893)` + 5,000 from
  `Random(9348)`). `decimal_oracle.rs` asserts the Rust port matches bit-for-bit. Kotlin's `Random` is not
  reproducible in Rust (different PRNG), so `java.util.Random` with the same seeds is used instead; the corpus
  is committed as a fixture.

## 2026-12-16 — Kotlin idioms with no direct Rust equivalent

- **`require`/`requireNotNull` throws → `Result`** with per-module error types (`DecimalError`, `VdotError`,
  `DateStretchError`). Error messages mirror the Kotlin text where practical.
- **`maxWithOrNull(compareBy(...))` keeps the *first* maximum;** Rust's `max_by` keeps the *last*. `anchor::default_anchor`
  folds with a strict comparison to match Kotlin.
- **Anchor name-hint regexes use look-ahead** (`\b\d+\s?x(?=\d|\b)`), which the `regex` crate does not support.
  Switched to `fancy-regex` so the patterns stay **verbatim** from `Anchor.kt` (auditability over a tiny
  matching cost; the patterns are simple and fixed).
- **`List(n) { x }` with a possibly-negative `n`** → `vec![x; n.max(0)]` or a guarded loop, matching Kotlin's
  empty-list behaviour.

## 2026-12-16 — Dependencies

- **Domain crate:** `chrono` (dates), `ryu` (shortest decimal), `fancy-regex` (name hints). Otherwise
  stdlib-only — no heavy scientific stack — matching the Kotlin repo's "keep builders/verifiers stdlib-only"
  rule so the core works regardless of the environment.
- **No ML/statistics models.** Issue #22 and the Kotlin `AGENTS.md` both record that the ML analysis fails
  validation and must not inform training decisions; nothing here ports it.

## 2026-12-16 — Desktop shell

- **Tauri 2 + Svelte 5 + Vite 6 + TypeScript**, hand-written scaffolding (no interactive `npm create`).
- **Bundling was initially disabled** until icon assets were available; superseded by the 2026-12-22
  desktop packaging entry below.
- **Command surface is a narrow, honest slice** of the domain — `vdot_from_race`, `pace_zones`,
  `format_decimal`, `distance_figure`, `race_distance_band`, `plan_weeks`, `format_pace`, `format_duration`.
  More commands land as the generator, rules engine and verifier are ported. The UI is deliberately minimal;
  the priority is feature and behavior parity of the domain.

## 2026-12-16 — Review hardening: CSP, validation and Web/Wasm proof

- **Production and development CSPs are explicit.** Tauri production allows its own assets and IPC only.
  Development additionally permits the local Vite HMR WebSocket and inline development styles/scripts.
  `freezePrototype` is enabled to reduce renderer tampering risk.
- **Frontend values are validated at both boundaries.** Svelte rejects missing, non-finite and non-positive
  race values; Tauri commands repeat the validation and return stable `INVALID_INPUT` errors. Invalid values
  never reach domain operations that could create non-finite IPC values.
- **Pace presentation stays in Rust.** The native and Wasm DTOs include the domain's `format_pace` output, so
  JavaScript cannot accidentally render rollover values such as `5:60`.
- **The first web vertical slice proved the Wasm bridge.** `crates/wasm-core` exports the same domain
  evaluation used by the native app through `wasm-bindgen`. CI still tests the bridge with
  `wasm-pack test --node` and builds both frontends. The stubbed web app no longer loads the bridge (see
  the 2026-12-22 Native DOM replacements entry below).

## 2026-12-16 — Graded return and goal move (incremental port)

- **Kotlin enum variants are converted from SCREAMING_CASE to Rust UpperCamelCase** (`NORMAL`→`Normal`,
  `EASY_ONLY`→`EasyOnly`), matching the existing `Availability`/`PlanType`/`StepIntensity` ports and Rust's
  naming lint. `ReturnKind` follows: `None`, `EasyOnly`, `Halves`, `Thirds`.
- **`GradedReturn`'s two overloaded `cap` functions** become `cap` (window + date, returns `Option<i32>`) and
  `cap_from_share` (the pure share maths, returns `i32`); Rust has no overloading. The `ReturnShares` object's
  two constants are inlined as `HALF_SHARE`/`THREE_QUARTER_SHARE`.
- **`cap` returns whole `rounding_unit`s** (0.1 mi, or a minute), not metres/seconds — the Kotlin tests multiply
  by `ProgressionRule.roundingUnit` to read them back. Tests here assert the raw unit count.
- **`GoalBeforeLayoff`'s defaulted `layoffLast`** becomes `GoalBeforeLayoff::new(start, goal_sec,
  Option<last>)`, passing `None` for the Kotlin default.
- **`GoalMove` lands with `GoalBeforeLayoff` + `GoalUpdate`** (one Kotlin test file covers all three) and is a
  clean fit: it needs only the already-ported `format_duration`, `DAYS_PER_WEEK`, `DateStretch` and
  `GradedReturn.LAYOFF_MIN_DAYS`.

## 2026-12-16 — Plan-generator reading helpers (generator port, batches 1–2)

First slices of the `PlanGenerator.kt` dependency chain, ported reading-side first so the generator itself
(the largest remaining piece) lands on a stable base. No behaviour changes to existing modules.

- **`WeekLevels`, `DownWeekMath`, `NewTerritoryMath`, `LaterRaceDate`, `LaterRaceNote`** are direct ports. The
  `DownWeeks` and `NewTerritory` *objects* that wrap the math are **not** ported yet — they need `PlanSpec`, so
  they land with the generator. `DownWeekSize`/`NewTerritoryCap` return the raw shares/caps the Kotlin tests
  read back.
- **Kotlin `object` builders become unit structs / free functions.** `WorkoutEncoder`, `WorkoutEncodability` and
  `TitleDeriver` are Kotlin `object`s; in Rust they are free functions in their own modules (no instance state).
- **Defaulted parameters become explicit or `Option`.** Kotlin's `encode(steps, paceUnit = MI)` and
  `encodeLeaf(step, amount = amount(step), paceUnit = MI)` defaults are explicit: `encode(steps, pace_unit)`,
  `encode_leaf(step, pace_unit)` (computes the amount) and `encode_leaf_with_amount(step, amount, pace_unit)`
  (an edit keeps a step's original amount text). `TitleDeriver.derive(doc, current_name, style, unit)` likewise.
- **Throwing becomes `Result`.** Kotlin's `WorkoutEncoder` throws `IllegalArgumentException` (no pace target on
  a step that needs one; no duration or distance) and its decimal helpers can throw `NumberFormatException`. The
  Rust encoder returns `Result<_, EncodeError>` (a newtype over the message, mirroring the exception text) and
  `TitleDeriver::derive` returns `Result<_, DecimalError>`. The generator will `.expect()` these — generated and
  parsed workouts always carry finite amounts and paces, so the error paths are unreachable in practice, matching
  Kotlin where they are also unreachable.
- **Reference-identity exclusion becomes index exclusion.** `TitleDeriver`'s `easyDistance(doc, exclude)` drops
  the threshold-touch step by Kotlin reference identity (`it !== exclude`); Rust passes that step's position in
  the top-level leaf list (`Option<usize>`) instead, which excludes exactly the same step.
- **`kotlin.math.round` reuses `num::kotlin_round`** (nearest, ties toward +∞) in `rep_amount`; the values there
  (rep distances / 100) never land on a tie, so the tie policy is moot.
- **Case-insensitive label matching** uses `to_lowercase().contains(...)` for the stride/hill zone sniff, which
  is equivalent to Kotlin's `contains(ignoreCase = true)` for the ASCII labels involved.

## 2026-12-16 — PlanIntent (generator port, batch 3)

`PlanIntent.kt` is a Kotlin `data class` with 18 defaulted fields and a `companion object`. Ported as:

- **A `pub struct` with `Default` and a `const NONE`.** All fields are `pub`, so the generator's
  `intent.copy(...)` becomes struct-update syntax (`PlanIntent { field: x, ..intent.clone() }`) over `Clone`;
  there is no separate `copy` method. `PlanIntent::NONE` is a `const` (every field is const-constructible) and
  `Default` delegates to it.
- **`Set<Int>`/`Map<..>` become `BTreeSet`/`BTreeMap`**, not hash sets/maps: they are `Ord`-keyed, give
  deterministic iteration (the exempt/held week-index sets are compared and unioned), and their `new()` is
  `const`, which `NONE` needs. Set/membership semantics are unchanged.
- **`limitedWeekdays: Map<DayOfWeek, Int?>` is keyed by `u32`** (the ISO weekday number, Mon=0..Sun=6, from
  `Weekday::num_days_from_monday`). chrono's `Weekday` implements `PartialOrd` but not `Ord`, so it cannot key a
  `BTreeMap`; the number key preserves the membership behaviour exactly. `caps_run`/`capped_on` look the day up
  by `date.weekday().num_days_from_monday()`.
- **The `companion object`'s private `weekIndexes`/`inLeadIn` become module-private free functions** (they use
  no instance state). `peakWeeksBeforeRace` (a Kotlin computed `val`) becomes a method.
- **`graded_return::window` takes `DateStretch` by value** (it is `Copy`), so `return_windows` passes `*s`.

## 2026-12-16 — Plan generator (batch 5): the generator cluster

`PlanGenerator.kt` (2,126 lines), `PlanSpec.kt`, `HeldDays.kt`, `DownWeeks.kt`, `NewTerritory.kt`,
`DanielsPlanBuilder.kt` and `SinglesPlanBuilder.kt` are ported as `plan_generator.rs`, `plan_spec.rs`,
`held_days.rs`, `down_weeks.rs`, `new_territory.rs`, `daniels_plan_builder.rs` and `singles_plan_builder.rs`.
The fingerprint test (8 plans — both methods × all four goal types — hashed exactly as the Kotlin test hashes
them) passes against the JVM oracle's values, so the port is behaviour-verified end to end. Deviations:

- **Kotlin's `MethodPlanBuilder` interface becomes a Rust trait** (`MethodPlanBuilder`) with `DanielsPlanBuilder`
  and `SinglesPlanBuilder` as unit structs. `PlanContext` holds it as `Box<dyn MethodPlanBuilder>`; Kotlin holds
  it as a reference. Method dispatch happens once per context, never in a hot loop.
- **Kotlin's mutable `PlanContext` state becomes interior mutability** (`RefCell`/`Cell`): the pass scratch maps
  (`progressRuns`/`progressPlanned`/`progressHistory` — Kotlin locals of `progressionWeeks`), `builtVolumes`
  (shared with `HeldDays` via `Rc`), `builtLongestRuns`, `spikeHeldWeeks`, `bandVolumes`, `guardLowered`/
  `guarding`. The build closures capture `&self` instead of mutating `this`; single-threaded `Rc`/`RefCell` (not
  `Arc`/`Mutex`) because the domain crate is single-threaded by design.
- **A weekday is `DayNum = u32`** (`Weekday::num_days_from_monday()`, Mon=0..Sun=6, equal to Kotlin's
  `DayOfWeek.ordinal`). chrono's `Weekday` is not `Ord`, so the generator's sets, sorts and comparisons run on
  the number; the one place a real `Weekday` is needed (`TaperShape::for_race_on`) gets `date.weekday()`.
- **Kotlin's `PlanContext.layout()` and its two `taper` overloads are renamed** `layout()` and `tapered_week`
  (the 3-argument one): Rust has no overloads, and `taper` (the taper shape getter) keeps its name.
- **Kotlin's `taper`/`taperBasis` are `by lazy`; here they recompute per call.** Correct (the recursion
  terminates because the `taper_load = 0.0` copy short-circuits `taper_basis`) but slower for a load-following
  taper; accepted because the taper is read a handful of times per plan, not per workout.
- **Kotlin's `Week` identity (`week === week.unscaled`) becomes `before_away.is_none()`.** `unscaled()` is a
  one-level deref; the identity checks in `scaled`/`tapered_week` compare the box presence. In `build_weeks`
  Kotlin shares one `Week` between `build` and `ramp`; Rust clones it (a `Week` is never mutated after
  construction, so the clone is value-identical).
- **Kotlin's first-max/min tie-breaks are kept.** `maxByOrNull` keeps the *last* maximum in Kotlin but the
  *first* in Rust's `max_by`, so first-max sites (`pick_spaced`, `week_under`, the RaceWeek sharpener day, the
  quality rep selection, the post-race strides day — Kotlin's `lastOrNull` there) use `min_by_key(Reverse(..))`,
  a strict `>` scan, or `.last()`. Each site is commented.
- **Kotlin's `PlanGenerator.generate` throws on a spec whose start, race date and length disagree; here
  `generate`/`generate_if_fits` return `Result<_, GenerateError>`** (a newtype over the message). The
  validator is the real gate; the error mirrors the `require` text.
- **`LeafStep::new`** mirrors Kotlin's positional constructor (label, duration, distance, unit, pace band,
  intensity; `unread_pace_units`/`stated_pace` None) so the builder files read like the Kotlin.

## 2026-12-17 — Request validation (batch 6): PlanRequest, RacePlanFit, SafeBuildWarning, PlanRequestValidator, PlanReadiness

- **Kotlin `suspend` functions with `yield()` become plain synchronous functions** (`plan_readiness.rs`). The
  yields exist so a cancellable coroutine leaves a single-threaded UI room to draw and can be cancelled
  between candidate plans; the Tauri command layer runs the assessment on a worker thread instead, so no
  cooperative scheduling is needed in the domain. Cancellation, if the UI ever wants it, belongs at the
  command boundary.
- **Kotlin `internal` visibility becomes `pub`.** `PLAN_RUNS_PER_WEEK`, `spikeBlockedMessage`,
  `ceilingMessage` and `minimumCeiling` were `internal` in Kotlin (module-wide); the Rust domain crate is a
  library whose whole surface is `pub`, and narrowing to `pub(crate)` would block the wasm/tauri layers that
  legitimately reuse them.
- **Kotlin range `val`s become functions returning `RangeInclusive`** (`plan_runs_per_week()`,
  `runs_per_week()`, `plan_weeks_range()`, `base_weeks()`): Rust has no `const` range, and the validator's
  membership checks and `.first`/`.last` message interpolations read the same. Kotlin's `PLAN_WEEKS` val is
  `plan_weeks_range()` here because `plan_weeks(start, raceDate)` is already the delegating function's name.
- **Kotlin sealed interfaces become enums** (`PlanValidation::{Ok, Invalid, Blocked}`,
  `PlanReadinessState::{Pending, Assessed}`), with named fields on the variants as in Kotlin.
- **Kotlin's `object`s become free functions** (`RacePlanFit.needs/peak/longest/fit/meets/buildsFurther`,
  `PlanReadiness.assess`, `PlanRequestValidator.validate/...`), consistent with batches 1–5.
- **Kotlin's `ceilingFor: (PlanSpec) -> Double` parameter becomes `&dyn Fn(&PlanSpec) -> f64`** in `with_hold`;
  `resolve` builds it as a `Box<dyn Fn>` because the three branches capture different things.
- **The generator's consistency error is unreachable inside the validator, so `fitted`/`with_hold` use
  `expect`**: Kotlin throws `IllegalArgumentException` from `checkedLayout` on a spec whose start, race date
  and length disagree; a spec from `check` always has `weeks = goal.weeks(start)`, which for a Race goal is
  `plan_weeks(start, race)` by definition, so the two can never disagree there. A panic stands in for the
  throw on that impossible path (the same trade-off DECISIONS batch 5 made for `generate` returning `Result`
  everywhere else — the validator is the real gate).
- **`kotlin_double_to_string` (decimal_format.rs)** reproduces the JVM's `Double.toString` for Kotlin string
  interpolation (`"not ${race.distanceM} m"`): shortest digits, plain notation for 10⁻³ ≤ |v| < 10⁷,
  scientific (`1.0E7`, `1.0E-4`) outside, `NaN`/`±Infinity`, signed `-0.0`. Verified against a 3,000-value
  random differential corpus (Java `Double.toString` vs this function): **zero mismatches on every finite
  normal value**, including the 10⁷/10⁻³ notation switches. **Recorded deviation:** for *denormals* ryu's
  digit choice can differ from the JVM's while identifying the same double (`5.0E-324` here vs `4.9E-324`
  on the JVM; 7 of 500 random denormals). Denormal race distances are unreachable from the form; a test
  pins the behaviour.
- **Kotlin data-class defaults become `new()` + public fields** (`PlanRequest::new` takes the ten required
  fields, `SafeBuildWarning::new` the six; defaulted fields are set through struct update in callers and
  tests, mirroring Kotlin's named arguments).
- **`RacePlanFitTest.kt` is not mirrored**: it is a JVM-only test (`src/test`, not `commonTest`) built on the
  `PlanGrid`/`PlanFixtures` test infrastructure, which is not ported. Its `commonTest` siblings are. Noted in
  MIGRATION.md pending.
- **First-maximum folds are written explicitly** (`first_max` in race_plan_fit.rs, the `built_peak` loop in
  `safe_build_warning`): Kotlin's `maxOfOrNull` keeps the *first* maximum, Rust's `Iterator::max` keeps the
  *last*, so the scans use strict `>` (same rule as batch 5's tie-break decision).

## 2026-12-17 — Race readiness (batch 7): RaceReadiness.kt

- **Kotlin's `object RaceReadiness` becomes the module's free functions** (`note`, `base_note`, `suggest`,
  `failures`, `completion_weeks`, `minimum_weeks`), consistent with earlier batches. Kotlin's default argument
  `method = MethodId.DANIELS` on `suggest` has no Rust equivalent: callers pass the method explicitly.
- **`ReadinessNote.lines`' two overloads become `lines` and `lines_with_plan`** (Rust has no overloads), the
  four-argument one taking `plan: Option<&PlanReadinessState>`.
- **The figure/threshold/race-name closures become `&dyn Fn(ReadinessSignal, f64) -> String` /
  `&dyn Fn(f64) -> String` parameters**, mirroring Kotlin's function-typed arguments.
- **`Map<ReadinessSignal, Double>` becomes `BTreeMap`**: Kotlin's `.entries.sortedBy { it.key }` sorts by enum
  declaration order, which a derived `Ord` on `ReadinessSignal` gives for free; the map union
  (`entry(band).thresholds + methodThresholds(...)`) is `extend`, which overwrites duplicates as `Map.plus`
  does.
- **`joinWeek`'s `runningReduce { … }.takeWhile { … }.size` becomes an explicit loop** carrying the running
  maxima and counting the leading within-reach weeks; Kotlin's `runningReduce` starts from the first element,
  which the `Option` seed reproduces.
- **`DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE` (Kotlin Int division, 150) is rendered through
  `cap_minutes()`** as `(MAX_RUN_SEC / SECONDS_PER_MINUTE as f64) as i32`: the Rust constant is `f64`, and the
  message names the integer 150, not `150.0`.
- **`RaceReadinessTest.kt` (JVM, 24 tests, plain values) is now mirrored** in `race_readiness.rs` (23 of 24;
  the first, `shared date presentation matches desktop for each month and extended years`, is a
  java.time-vs-Kotlin formatter cross-check with no Rust counterpart, covered instead by
  `readiness_date_matches_desktop_english_presentation`). All 23 passed on the first run, confirming the
  `note` arithmetic (join points, completion/performance weeks, earliest later race dates preserving the
  weekday, and every message string) against the desktop oracle.

## 2026-12-17 — Calendar foundations (batch 8): SpanKind, CalendarEvent, CalendarSpan, FolderCalendar, Availabilities, EventStatus, CalendarEventRanges, CalendarPlanNotes

- **Kotlin's `object`s become unit-struct namespaces** (`EventSpans`, `InjuryCalendarReport`) or free
  functions (`Availabilities::resolve`/`resolve_range`, `CalendarEventRanges::last_covered_day`/`overlapping`,
  `CalendarPlanNotes::*`, `event_statuses`, `folder_calendar`); sealed interfaces become enums
  (`FolderCalendar::{Aligned,Misaligned}`, `EventState::{Completed,Missed,Planned}`).
- **Data-class defaults become `new()` + pub fields + struct update** (`CalendarEvent`, `CalendarSpan`):
  Kotlin's named arguments (`lastDate = date`, `availability = UNAVAILABLE`) have no Rust equivalent, so the
  required fields go in `new()` and the rest are set by struct update, as the tests do.
- **`EventSpans::covering` and `CalendarEventRanges::overlapping` return `Vec<&T>`, not owned `Vec<T>`**:
  Kotlin's filtered lists hold the same objects, and borrowing avoids cloning; a noted deviation from the
  owned `List<T>` the Kotlin signatures show.
- **`CalendarEvent`'s companion constants (`WORKOUT`, `RACE_A/B/C`) become associated constants**, so they
  read `CalendarEvent::WORKOUT` as `CalendarEvent.WORKOUT` does.
- **`CalendarSpan`'s computed properties become methods** (`effective_availability()`, `stops_training()`,
  `restricts()`, `label_name()`, `dims_planned_work()`, `note_name()`, `active_injury_report()`,
  `injury_report_event()`, `injury_resolved_on()`).
- **The misaligned-folder message's `${start.dayOfWeek}` needs the uppercase full weekday name**
  ("TUESDAY"), which kotlinx-datetime's `DayOfWeek.toString` gives and chrono's `Weekday` Display ("Tue")
  does not; a small `weekday_name` helper maps it.
- **`InjuryCalendarReport::resolved_on`'s `runCatching { LocalDate.parse }.getOrNull` becomes
  `NaiveDate::parse_from_str(...).ok()`**, and `last_covered_day` returns
  `Result<_, CalendarEventRangesError>` because its test asserts the `IllegalArgumentException` on an
  unparseable end ("2024-02-30"); chrono rejects that date too.
- **`CalendarWorkouts.kt` and `CalendarWorkoutEdits.kt` are NOT in this batch** — they depend on the rules
  cluster (`AnalysedPlan`, `AnalysisInput`, `WorkoutClassifier`, `Revisable`), all pending; the eight
  foundational modules above are their prerequisites and are ported and tested here.
- **Mirrored tests:** `CalendarSpanTest`, `EventStatusTest`, `FolderCalendarTest` (2),
  `CalendarEventRangesTest` (2), `CalendarPlanNotesTest` (2) — all pass. `Availabilities` and
  `InjuryCalendarReport` have no `commonTest`, so they carry small hand-written tests instead.

## 2026-12-17 — Rules-cluster leaf types (batch 9): Revisable, RuleIds, ThresholdBasis, RevisionOp, MoveLabels, ReturnShares, DateFormat, ManualRaceResult, GoalBeforeLayoff, RealignInput, AcceptedDeviation

- **The self-contained leaf types the rules cluster needs, ported ahead of it.** Each is a small enum,
  data class or constant object with no dependency beyond already-ported modules, so they land first and
  unblock the cluster.
- **`WorkoutKind` is NOT a new module** — it is already ported inside `hard_days.rs` (whose header maps
  both `WorkoutKind.kt` and `HardDays.kt`); `WorkoutKindClassifier` waits on the analytics cluster.
- **Kotlin `object`s with only constants become unit-struct namespaces** (`RuleIds`, `MoveLabels`,
  `ReturnShares`); `Revisable`'s constructor `val reason` becomes `reason()`, and `entries` becomes an
  `ALL` const slice.
- **Sealed interfaces become enums** (`RevisionOp::{Remove,Replace}`), each variant carrying the shared
  `workout_id` field, with a `workout_id()` accessor for the interface's property.
- **`RealignInput.runDays: Set<DayOfWeek>` becomes `BTreeSet<DayNum>`, not `BTreeSet<Weekday>`:**
  chrono's `Weekday` does not implement `Ord`, so the set holds the weekday number (`DayNum`,
  `Mon = 0 .. Sun = 6`, = Kotlin's `DayOfWeek.ordinal`), the same representation `plan_generator.rs`
  already uses for its run-day sets.
- **`GoalBeforeLayoff`'s defaulted `layoffLast` becomes `new()` + pub fields + struct update**, as the
  other data classes do.
- **`AcceptedDeviation.involved`/`covered` become methods** returning `BTreeMap`/`BTreeSet`;
  `AcceptedDeviations.live` filters by "every involved workout still on its stored date".
- **`DateFormat`'s two functions are thin delegations** to the already-ported
  `format_english_short_date` / `format_english_weekday_date`.
- **Mirrored tests:** `GoalBeforeLayoffTest`, `RealignInputTest`, `AcceptedDeviationsTest` — all pass.
  `Revisable`, `RuleIds` and `DateFormat` carry small hand-written tests; the pure data/constant modules
  (`ThresholdBasis`, `RevisionOp`, `MoveLabels`, `ReturnShares`, `ManualRaceResult`) have no `commonTest`
  and no logic to pin.

## 2026-12-17 — WorkoutZones (batch 10)

- **`WorkoutZones.kt` ported** (analytics prerequisite): `labelledPaces`'s
  `groupingBy { it }.eachCount().maxBy { it.value }` is a hand-written count fold with a strict `>` so
  the first-seen pace wins a tie, as Kotlin's `maxBy` does; `labelled_paces` returns a `HashMap` because
  `Zone` has no `Ord` and nothing reads the map in order. Kotlin's second `leafZone(leaf, bands)`
  overload becomes `leaf_zone_with_bands`; `minBy`'s first-minimum tie-break matches Rust's `min_by`.
  `WorkoutZonesTest.kt` (3 tests) mirrored, all passing.

## 2026-12-17 — Plan analysis (batch 11): WorkoutKindClassifier, ClassifiedWorkout, AnalysedPlan, WorkoutClassifier

- **The plan-analysis layer, ported ahead of the rules cluster** (which reads `AnalysedPlan` and
  `AnalysisInput` everywhere): the kind classifier, the classified-workout and analysed-plan data
  classes, and the classifier object that builds them.
- **Kotlin's `zoneOf: (LeafStep) -> Zone` parameter becomes `&dyn Fn(&LeafStep) -> Zone`**; the three
  public entries (`classify`, `classify_with_bands`, `classify_calendar`) pass their own closures, as
  Kotlin's `::leafZone` / lambda arguments do. The two `classify` overloads become `classify` and
  `classify_with_bands`.
- **Kotlin's default arguments stay defaults in the doc comment, explicit at the call site** (Rust has no
  default args): `classify` takes all nine parameters; the Kotlin call `classify(folder, workouts,
  method, raceDate)` becomes the nine-argument form.
- **`AnalysedPlan`'s body vals `weekCount`/`leadInWeeks` become methods**, and its private `byWeek` map
  is not stored: `week(i)` filters on demand. Kotlin's data-class equality covers constructor
  properties only, which a derived `PartialEq` on the struct reproduces exactly.
- **`classifyWorkout`'s week index keeps Kotlin's truncating division** (`day / 7 − (day % 7 < 0)`):
  Rust's integer division truncates toward zero and keeps the remainder's sign, so day −1 reads week −1
  as the mirrored test asserts.
- **`strictlyLargestEasy`'s `maxOfOrNull` is a hand-written fold with a strict `>`** (Kotlin replaces
  only on a strictly larger value, so a first NaN would stay the max), and its `singleOrNull` returns
  None on a tie, as Kotlin's does.
- **`bandPaces`'s `distinctBy { it.first }.toMap()` is `entry().or_insert()`** — first band per zone;
  the result is a `HashMap` because `Zone` has no `Ord` and nothing reads the map in order.
- **The early return for a folder with no start date keeps Kotlin's quirk** of leaving `distanceUnit`
  at its miles default (the `.copy(distanceUnit = …)` never runs on that path).
- **Mirrored tests:** `WorkoutKindClassifierTest` (2) and `WorkoutClassifierCommonTest` (2) — all pass.

## 2026-12-17 — Volume and analytics (batch 12): InjuryReport, Wellness, VolumeHistory, Analytics, RecentRunPattern completed

- **The volume/analytics layer, ported ahead of the rules cluster** (which reads `AnalysisInput`, whose
  fields come from these): the injury report, the wellness records, the volume history, the analytics
  facade, and the completed run-pattern inference.
- **Kotlin's `object`s become module free functions** (`VolumeHistory`, `Analytics`); `internal`
  top-level functions (`mergeInjuryReports`, `calendarInjuryReports`) become `pub`, as the repo's
  standing convention does.
- **`ProgressionBasis`'s defaulted fields use `..Default::default()`** in `VolumeHistory.basis`, as
  Kotlin's named arguments do; the four it sets are the only ones it writes.
- **`maxOfOrNull`/`maxOrNull` are hand-written folds with a strict `>`** (Kotlin keeps the first
  maximum), in `longestRun` (both copies) and `effectiveCeiling`; `peakWeek`'s `maxOfOrNull` is
  `max_by` on `partial_cmp` because `f64` is not `Ord` and ties carry equal values.
- **`recentRunPattern`'s median rounding goes through `num::kotlin_round`** (Kotlin's `roundToInt`
  rounds ties toward positive infinity), per the workspace rule; the run-day share comparison promotes
  the Kotlin `Int >= Double` to `f64 >= f64`.
- **`recentRunPattern`'s `groupBy` first-seen orders become `BTreeMap`s** (calendar order): the week
  order and the weekday-group order only feed order-insensitive reads (a sorted median, per-week maxima,
  counts), except the long-run-day group tie-break, where Kotlin's own order depends on activity order
  and the BTreeMap makes it deterministic; recorded as a deviation.
- **`AnalysisInput` and `PlanRevision` are NOT in this batch** — they are the last domain prerequisites
  before the rules cluster and land next; `CalendarWorkouts`/`CalendarWorkoutEdits` still wait on
  `AnalysisInput`.
- **Mirrored tests:** `VolumeHistoryTest` (2), `AnalyticsCommonTest` (1), `WellnessTest` (1),
  `RecentRunPatternTest` (1) — all pass. `InjuryReport` has no `commonTest` and carries two
  hand-written tests (merge order, tagged-span reports).

## 2026-12-17 — The revision layer (batch 13): FolderWorkout, ChangeableDay, RebaseLevels, ChangedLongestRuns, RevisionNames, PlanLevelsCore, PlanLevels, PlanRevision

- **The revision/analysis-input layer, the last domain prerequisites before the rules cluster:** the
  folder-workout shape, the first changeable day, the level rebasing, the changed-longest-runs fold,
  the revised folder's name, the two `planLevels` overloads, and the `PlanRevision` object with
  `RebasedWeeks` and `rebase`.
- **Kotlin's `PlanRevision` object becomes a module whose functions delegate** to the top-level
  functions they wrap (`firstChangeableDay`, `workouts`, `withChangedLongestRuns`, `rebaseLevels`), as
  the Kotlin facade delegates to the same-named top-level functions; `planLevels`' two overloads are
  `plan_levels` (the four-argument one) and `plan_levels_core` (the seven-argument one).
- **`rebaseLevels` takes `&WeekLevels`** — Kotlin passes its data class by reference, so the Rust
  signature borrows rather than takes ownership; the same reasoning keeps `rebase`'s `levels` closure
  reading `levels.weeks` after passing it on.
- **`rebase`'s `shiftDays` is `i64`** (Kotlin's `DateTimeUnit.DAY` count), and `lead_in_weeks`'s
  second argument is `Some(requested_start)` — Kotlin's non-null `LocalDate` coerces to its `LocalDate?`
  parameter.
- **`RebasedWeeks`'s `Set<Int>`/`Map<Int, Double>` become `BTreeSet`/`BTreeMap`**: week indexes are
  read back in order and the rebased maps compare equal in tests, where Kotlin's `setOf`/`mapOf`
  insertion order would be unspecified; the derived `PartialEq` on the struct covers the constructor
  properties only, as Kotlin's data-class equality does.
- **`RevisionNames.name`'s `generateSequence(FIRST_SUFFIX) { it + 1 }` becomes `(2..)`**: the iterator
  is lazy, so a huge `taken` set cannot exhaust it; `.first { it !in taken }` is `.find` with the
  unreachable case as an `expect`.
- **`changedLongestRuns`'s `mapKeys { week(it.key) }.filterKeys { it >= 0 }` becomes a
  `filter_map` over entries** computing the shifted index once; `maxOf` is a hand-written strict-`>`
  fold (Kotlin keeps the first maximum); `rebased.keys + longest.keys` is a `BTreeSet` union.
- **Mirrored tests:** `RevisionWorkoutsTest` (1), `ChangeableDayTest` (1), `RebaseLevelsTest` (2),
  `ChangedLongestRunsTest` (1), `RevisionNamesTest` (1), `PlanLevelsCoreTest` (3, split across
  `plan_levels_core.rs` and `plan_levels.rs`), `PlanRevisionCommonTest` (1) — all pass.
- **`AnalysisInput` is the one remaining prerequisite**; it depends only on now-ported modules
  (`AnalysedPlan`, `CalendarSpan`, `InjuryReport`, `ProgressionBasis`, `AnchorCandidate`, `PlanIntent`,
  `Revisable`, `RealignInput`, `AcceptedDeviation`, `WellnessRecord`, `GoalBeforeLayoff`,
  `CompletedWorkout`, `RunActivity`, `PlanRevision.firstChangeableDay`).

## 2026-12-17 — AnalysisInput (batch 14): the last domain prerequisite

- **`AnalysisInput` ported**, completing the rules cluster's prerequisites: the data class with its
  `judgesWeek` and `firstChangeableDay` members.
- **Every Kotlin defaulted field stays a pub field**; the struct has no constructor beyond literal
  initialization, as the Kotlin data class's named arguments have no Rust equivalent.
- **`rejectedFingerprints: Set<String>` becomes `BTreeSet<String>`** — the fingerprints are compared
  for membership only, and the ordered set gives deterministic equality in tests.
- **`judgedWeeks: Set<Int>?` becomes `Option<BTreeSet<i32>>`**; `judgesWeek`'s
  `?: true` is `is_none_or`.
- **The rules cluster is the next and largest remaining chunk** (~8.5K Kotlin lines: the `rules/`
  package, `RulesEngine`, `PlanVerifier`, `Realigner`, `MoveCheck`, `DeleteCheck`).

## 2026-12-17 — Rules-cluster foundations (batch 15): SuggestionDiff, Rule, WeekEdit, RealignDiff

- **The first sub-batch of the rules cluster: its leaf types**, ported ahead of the `rules/` package
  and the engines that read them.
- **`diffLines` is a faithful LCS port**: the `common[i][j]` table is `vec![vec![0; b.len()+1];
  a.len()+1]`, filled in reverse; the walk and the span pairing follow the Kotlin exactly. The
  encoder-noise strip uses `fancy-regex` (already a dependency) with the two patterns verbatim
  (`\s*intensity=active\b`, the escaped incomplete-step marker). Prefix/suffix lengths are computed
  in **char space** (Kotlin's `commonPrefixWith`/`commonSuffixWith` index by char), and spans are
  `RangeInclusive<usize>` to match Kotlin's inclusive `IntRange`.
- **`Rule` becomes a Rust enum** with the nine Kotlin fields as methods (`id`, `category`, `change`,
  `check_name`, `methods`, `plan_types`, `advisory_notice`, `label`, `violation`) and the two intent-
  dependent ones as `check_name_for`/`violation_for`; `entries` is `Rule::ALL`, `of`/`names_peak_check`/
  `problem_of` are associated fns. The `§6 rule N` ids are hardcoded to match `RuleIds::rule(N)` (noted
  in a comment); the `×` (U+00D7) and the middle-dot-free rule strings are verbatim.
- **`RealignDiff`'s `generateSequence(first) { it.plus(1, WEEK) }.takeWhile { it <= last }` is a
  `while monday <= last` loop**; `maxOfOrNull { it.date }` is a hand-written strict-`>` fold (Kotlin
  keeps the first); the volume formatter is `&dyn Fn(f64) -> String`, and the `·` separator (U+00B7) is
  verbatim.
- **`WeekEdit`'s defaulted `shownCut` becomes `new()` + pub fields**, as the other data classes do.
- **Mirrored tests:** `SuggestionDiffPortableTest` (2), `RuleTest` (2), `RealignDiffTest` (2) — all
  pass. `WeekEdit` has no `commonTest` and no logic to pin.

## 2026-12-17 — Suggestion/proposal/deviation types (batch 16)

- **The rules cluster's mid-layer: the types the engines and the cards read**, ported in dependency
  order (`RealignProposal` → `SuggestionAction` → `Suggestion` → `RuleTable`, then the deviation trio).
- **`RealignProposal.new()` computes `basis`** from the rebuilt plan's spec (`(realigned as?
  RealignedPlan.Rebuilt)?.plan?.spec?.basis ?: ProgressionBasis()`), the Kotlin defaulted parameter,
  since a struct update cannot recompute a field. `plan()`/`shifted()`/`acceptable()` are methods, not
  fields, as in Kotlin's computed properties.
- **`carryDeviations` keeps Kotlin's `claimed.getOrPut` memoisation** as a closure that stores the
  computed `Option<usize>` (including `None`) in `claimed`, so each workout id computes its session
  index at most once; `taken` is a `BTreeSet<usize>`. The safe-map read `indexes[d.workoutId]` is
  `indexes.get(&d.workout_id).copied().flatten()`, not indexing — a missing key would panic.
- **`acknowledgesDeviation`'s two `when`s** are an `if/else if/else` chain inside `any`; the label
  comparisons use `rule.check_name() == Some(d.label.as_str())` so a `None` check name never equals a
  label (Kotlin's `String == null?` is false, not a crash).
- **`PlanDeviations`' two `live` overloads** are `live` (plan) and `live_in_dates` (map); `carry`'s
  defaulted `keepsPlanCheck = { true }` is an explicit closure plus `carry_default` for the default.
- **`storedReason`'s `take(200)` is `chars().take(200)`** — Kotlin's `String.take` counts UTF-16 code
  units, Rust counts code points; for BMP text (the only realistic deviation reasons) they agree.
- **The two em-dashes (U+2014) in the note strings are verbatim** (hexdump-verified).
- **`#[allow(clippy::large_enum_variant)]` on `RealignedPlan` and `SuggestionAction`** — boxing the
  large variants would complicate every match for no behavioural gain; recorded in PORTING_NOTES.
- **Mirrored tests:** `DeviationCarryTest` (3 of 4 — the plan-facade case lives in `plan_deviations.rs`),
  `DeviationAcknowledgementTest` (3), and `PlanDeviationTest`'s three pure-function cases. The five
  `PlanDeviationTest` cases that build plans through `RuleFixtures` move with the rules-engine batch.

## 2026-12-17 — WorkoutTextEditor (batch 17)

- **`Located` owns its `StepNode`** instead of holding a reference: Kotlin's `RepeatBlock.steps` is a
  `List<LeafStep>` passed where a `List<StepNode>` is expected (Kotlin lists are covariant), and Rust
  wraps each leaf at the two sites that need it.
- **`edit` keeps the Kotlin default** as `edit` (pace unit MI) plus `edit_in_unit` for the explicit
  argument, as the other defaulted parameters do.
- **`repeatReps`' `toInt()` is `parse().ok()`**: Kotlin throws `NumberFormatException` on an absurd
  count and the exception escapes `edit`; Rust returns `None`, which `locate` reads as "no repeat
  header" and the edit refuses. Both fail; Rust fails as a refused edit rather than a crash.
- **Encoder `Result`s are `.ok()`-ed**: `encodedInPlace`/`rewriteLeaf`/`encodeNewLeaf` guard every call
  with `isFullyEncodable`/`writesPace` first, so a `Result` failure means a Kotlin exception that could
  not occur; Rust turns it into the same `null` the guard would have returned.
- **`kotlin_round` is cast `as i32`** where Kotlin's `roundToInt()` is an `Int`.
- **`match.value.indexOf(digits)` is relative to the match**, not the line — a first-attempt bug the
  `changingRepeatCountPreservesTheRestOfTheHeader` mirror caught.
- **Mirrored tests:** `WorkoutTextEditorTest` (12 of 14; the two `DtoMapping`/`IcuText` read-back cases
  move with the `data/` layer) and `WorkoutWritingCommonTest`'s two editor cases. 14 new tests, all pass.

## 2026-12-17 — RuleDraft (batch 18)

- **`writtenForms`' identity (`===`) lookup becomes an index lookup**: Kotlin's closure finds a leaf
  among the doc's steps by reference; every caller of `shortened` passes the doc's own steps, so the
  port looks the written form up by the step's index. The one behavioural corner — a repeated
  reference (the same leaf object twice) — gives every occurrence the same computed cut either way,
  which `SharedWrittenCutTest`'s second case pins.
- **`easyLeaves` returns indices** (`easy_leaf_indices`) for the same reason; `easy_volume` sums the
  volumes of the leaves at those indices, exactly as Kotlin sums the leaves themselves.
- **`ceilingOneDecimal`/`roundIntegralDecimal`'s `Result` is `.expect`-ed**: Kotlin's `expect`
  functions cannot fail on a finite input and throw on a non-finite one; the Rust port panics on the
  same input (the only failure is `require_finite`), so the failure modes match.
- **`easyLeaf`'s defaulted pace** is `easy_leaf` (reads `plan.paces[Zone.E]`) plus `easy_leaf_at_pace`
  for the explicit argument, as the other defaulted parameters do.
- **`indices.reversed().maxBy` is a strict-`>` fold over reversed indices** — the last of equals in
  forward order, as Kotlin keeps the first maximum in its iteration order.
- **`classify` is called with the Kotlin defaults spelled out** (`None`, `false`, `MI`, `false`), the
  one overload the fixture uses.
- **Mirrored tests:** `SharedWrittenCutTest` (4), all pass on the first arithmetic run.

## 2026-12-17 — WeekSpread (batch 19)

- **`SpreadLimits.mustCut` is `&'a dyn Fn(&ClassifiedWorkout) -> f64`** with `new(must_cut,
  chain_need)` for the Kotlin two-argument form; the closure field has no `Debug` derive, so
  `SpreadLimits` derives `Clone` only.
- **`WeekSpread`'s local closures become a private `Spread` struct** whose methods re-evaluate at each
  call site, exactly as the Kotlin closures do; the `chainBlocked` flag is a field. Kotlin's
  `it === lane.run` identity comparisons become workout-id comparisons — a plan's ids are unique, so
  the two agree.
- **The per-lane memo is dropped**: `at(k)` is pure (`shortened` + `workoutVolume`), so recomputing
  changes nothing observable and removes interior mutability.
- **`first` is a `BTreeSet<FirstCut>`** with `PerRun` declared before `Share`: the Kotlin `LinkedHashSet`
  insertion order is always per-run-then-share (the must-cut loop precedes the share-first loop), which
  declaration order reproduces. `overShare`'s id set is likewise ordered (Kotlin's insertion order is
  the lanes' order; ids ascend in practice).
- **Sort keys use `total_cmp`**: Kotlin's `compareBy`/`thenByDescending` compare doubles Java-style
  (NaN greatest), which `f64::total_cmp` reproduces.
- **The share-cut loop calls Kotlin's `down` twice** (once in `takeIf`, once for the value); the port
  calls it once — `down` is deterministic given the lane state, and the `chainBlocked` side effect is
  idempotent.
- **`RuleDraft.edits` is `Vec<WeekCut>`**, not `Vec<WeekEdit>` — the Kotlin type is `List<WeekCut>`
  (WeekSpread.kt); batch 18's placeholder was corrected here.
- **No test mirror**: `WeekSpread` has no test of its own; `WeekTrimTest`/`PlanRulesTest` cover it and
  move with the rules-engine batch.

## 2026-12-17 — LayoffRule (batch 20)

- **`GoalBeforeLayoff`/`GoalUpdate` were defined twice** — once in `goal_move.rs` (with `Copy` and a
  three-argument `new`) and once in `goal_before_layoff.rs` (the canonical GoalBeforeLayoff.kt port
  with tests). The Away rule's port surfaced the clash when the two types met at `for_stretch`. Fixed
  by deleting the `goal_move.rs` copies and importing the canonical ones; `stored` is now read through
  references (it is no longer `Copy`). Recorded in PORTING_NOTES.
- **`prescribedRest`'s `binarySearch`** is `binary_search`, whose `Err(insertion)` is Kotlin's
  `-(insertion point) - 1` unwrapped; `getOrNull(insertion - 1)` is `checked_sub(1)`, so a stretch at
  the window start keeps its "no workout before it" reading.
- **`generateSequence(...).takeWhile(...).filter(...)`** loops are `while day <= yesterday` loops.
- **`goalDraft`'s destructured `(line, update)`** is a `let Some(update) = update else` — Kotlin's
  `update == null` early return.
- **Mirrored tests:** `LayoffRuleCommonTest` (1), passes first run. `LayoffRuleTest.kt` (JVM, 701
  lines) moves with the rules-engine batch.

## 2026-12-17 — QualityRules (batch 21)

- **`zone_name` helper**: rule text interpolates zones (`"zone $zone work is …"`), and Kotlin's enum
  `toString` spells them `SUB_T`/`STRIDE`/`HILL`/`REST`; the Rust enum variants are `SubT`/`Stride`/…,
  so a private match reproduces the Kotlin spelling.
- **`zones_over_cap` sorts the over-cap zones by declaration order.** Kotlin's `sessionZoneCaps` is a
  `mapOf(T, I, R)`, whose `filter{}.keys.toList()` keeps that source order — the order the rule's
  problem and cap lists quote in. A Rust `HashMap` does not, so the collected zones are sorted by enum
  declaration order, which reproduces `T, I, R` for the caps the two methods define (Singles' map is
  empty). Without the sort the joined strings would be nondeterministic.
- **`fewerReps`'s local recursive `visit` became a module-private `RepSearch` struct** with `fit`,
  `with_reps` and `visit` methods: a Rust closure cannot call itself, and the search state (best
  candidate, best volume) has to outlive one call. `steps` is cloned in so the DFS can compare a
  candidate against the original.
- **The combination count keeps Kotlin's per-step `minOf(…, MAX+1)` cap** rather than a single
  `.product().min(…)`: the product of many blocks' rep counts could overflow `i64` before a final
  clamp, and Kotlin never lets it get there.
- **`weekStart.toString()` reads `"null"`** for a folder without a start date — Kotlin's `null`
  `toString` — and the port reproduces that literally.
- **`drop(allowed)` became `skip(allowed.max(0) as usize)`**: Kotlin's `drop` with a negative count
  drops nothing.
- **`replaceFirstChar(Char::uppercase)` became `uppercase_first`**, using `char::to_uppercase` so a
  multi-char uppercase (ß → SS, as Kotlin's `Char.uppercase` does) is preserved.
- **`t?.let { … }` became `t.map(|_| …)`**: the `repaced` closure captures `t` from the environment
  (it is `Copy`), so the `map` parameter itself is unused.
- **`formatDecimal` is `.expect`-ed** behind its finite inputs, per the repo's standing convention;
  `abs` and `roundToInt` map to `f64::abs` and `.round() as i32` (both round ties away from zero, as
  Kotlin does).
- **`WRITABLE_ANCHOR_SOURCES`** is a `const` array checked with `contains`, mirroring the Kotlin set.
- **Mirrored test:** `QualityRulesCommonTest` (1), passes first run. The rules-3/4/6 coverage in
  `PlanRulesTest.kt` (JVM) moves with the rules-engine batch.

## 2026-12-17 — InjuryRules (batch 22)

- **`maxByOrNull` folds**: Kotlin's `maxByOrNull`/`maxWithOrNull` keep the *first* maximum, so both
  the confirm-window fold and rule 7's trigger fold use a strict `>` replacement over
  `min_by_key`-style logic; the first draft of the fold dropped the only element when `best` was
  `None` (caught by the mirrored test on its first run) — the fold now seeds with `None => Some(r)`.
- **`month.name.lowercase()`**: chrono's `NaiveDate::month()` is a `u32`, so `cut_label` names the
  month from a local `MONTH_NAMES` table and indexes `DAY_ORDINALS` with `day() - 1` (Kotlin's
  `dayOfMonth - 1`).
- **`long_cut_advisory` returns `RuleDraft`, not `Option`**: Kotlin's `?:` elvis on the unread-doc
  path returns `listOfNotNull(advisory-or-null)`; the port keeps the function total and lets the
  caller decide with `is_first_long`.
- **`with_cut_marker`'s `indexOfLast` + `getOrNull` + `as?`** is one `rposition` with a `matches!`
  guard; the `let ... else` covers both the no-easy-step and the (unreachable) non-leaf cases.
- **`withoutHills`'s `takeUnless(::isHill)`** is a `filter_map` arm per node kind; an all-hill
  block's `kept.all { zone == REST }` on an empty `kept` is `true` in Rust exactly as in Kotlin, so
  the block drops.
- **`map(...).flatten()` became `flat_map`** (clippy) — the per-workout closure returns a `Vec`.
- **Mirrored test:** `InjuryRulesCommonTest` (1), passes after the fold fix above. `InjuryRulesTest.kt`
  (JVM, 445 lines) moves with the rules-engine batch.

## 2026-12-17 — LimitedRule (batch 23)

- **`it !== workout` identity** is a workout-id comparison (ids are unique within a plan), per the
  repo's standing convention.
- **`maxOfOrNull { it.volume }`** is a strict-`>` fold: Kotlin keeps the first maximum.
- **`listOfNotNull(a, b, c).min()`** is a `fold(f64::INFINITY, f64::min)`; the list is never empty
  because `workout.volume` is always `Some`, so Kotlin's empty-list exception has no counterpart.
- **`cap?.toString()`** in `comparedValues` is the JVM `Double.toString`, reproduced with the repo's
  `kotlin_double_to_string`.
- **`capVolume(...) * roundingUnit(...)`** keeps Kotlin's `Int * Double` promotion via `as f64 *`.
- **Mirrored test:** `LimitedRuleCommonTest` (1), minus the `RulesEngine.analyse` assertions, which
  move with the rules-engine batch; passes first run.

## 2026-12-17 — CalendarRules (batch 24)

- **No test mirror**: `CalendarRules.kt` has no `commonTest` or JVM test file in the oracle; its
  coverage arrives with the rules-engine batch if `PlanRulesTest.kt` reaches it.
- **`Hard` identity (`target === h`)**: the pair is held as `[&Hard; 2]` (h first, before second, as
  Kotlin's `listOf(h, before)`), and `target === h` is index 0; the kept member is always `h`, so the
  loop moves `h` into `kept` rather than indexing the array.
- **`repaced` map keyed by `LeafStep`**: Kotlin's `associate` keys by data-class equality; the port
  keeps `Vec<(LeafStep, LeafStep)>` pairs and looks each step up by `PartialEq` — the schedule's steps
  are few, and `LeafStep` is not `Hash`.
- **`minBy { fastest(leaf) - band.fastSecPerMi }`** (first minimum) is a strict-`<` fold, as is the
  sub-T `minByOrNull` over the three bands.
- **`"${l.pace}>${b.fastSecPerMi}"`** quotes a Kotlin data-class `toString`; the port has a private
  `pace_band_to_string` reproducing `PaceBand(fastSecPerMi=…, slowSecPerMi=…)` with
  `kotlin_double_to_string` for both edges.
- **`spans.first { … }`** in `unavailableDays` is `find(...).expect(...)`: the resolved-UNAVAILABLE
  check above guarantees a covering span, exactly as Kotlin's `first` relies on.
- **`plan.method.bands(vdot)`** is a `Result` in Rust and a plain return in Kotlin; the port
  `.expect`s it, as `plan_generator.rs` already does for the same call.
- **`sortedWith(compareBy(date, id))`** is `sort_by_key` on the same tuple; Rust's sort is stable like
  Kotlin's, and race `Hard`s carry `i64::MIN` ids exactly as Kotlin's `Long.MIN_VALUE`.

## 2026-12-17 — AwayRule (batch 25)

- **Kotlin's generic private `cards` is split**: the port has `resolve` (shared stretch resolution,
  returning the stretches with their `Away`) plus the two public entry points mapping a card or a
  revision over it; behaviour is identical.
- **`changes` is a `BTreeMap<i64, AwayChange>`** where Kotlin uses a `LinkedHashMap` keyed by workout
  id: insertion order never mattered because `revision` ends with an explicit
  `sortedWith(compareBy(date, id))`, which the port reproduces with `sort_by` on the same tuple
  (Rust's sort is stable, as Kotlin's).
- **The graded-return cap stays whole-unit**: Kotlin's `GradedReturn.cap` returns `Int?` and is
  multiplied by `ProgressionRule.roundingUnit`; the port keeps the same shape (whole units via
  `wholeUnits`, then `* rounding_unit` as `f64`), so `returned`'s `minOf`/`min` and the EASY
  early-return epsilon compare the same numbers.
- **`ownEasyPace` moved to `rule_draft.rs`** with the rest of the rule-draft helpers, shared with
  `LayoffRule`/`LimitedRule` as in Kotlin (`RuleDraft.kt` owns it there too).
- **Parity coverage**: the away scenario serialises every draft (`ruleId:sha(reason):encodable`)
  and every change (`id:sha(name):sha(description):sha(written)`) so the port is held to the same
  workouts, edits and encodability as the JVM oracle — see PORTING_NOTES items 7–8 for the two
  harness bugs this scenario exposed.

## 2026-12-17 — VolumeRules (batch 26)

- **Kotlin's two overloaded `rule1`/`spikeRules` entry points** become `rule1`/`calendar_rule1`
  (both delegating to a private `rule1_with(input, per_run)`) and `spike_rules`/`spike_rules_with`;
  Rust has no overloads, so the private arity differences get distinct names.
- **`WeekTrims`' closures are `Box<dyn Fn>`** (`must_cut`, `chain_need`) because they capture the
  per-run-limit map and the chain/input/plan/step by reference; `SpreadLimits::must_cut` is
  `&dyn Fn`, taken from the box with `.as_ref()`.
- **`spike_week_edits` keeps Kotlin's insertion order** for the edited-run set: the accepted targets
  first (in violation order), then the week's own order for the rest. Kotlin's `associate`/`associateBy`
  are `LinkedHashMap`s, so a `BTreeMap` keyed by workout id would reorder the edits; the port keeps a
  `week_order: Vec<i64>` and builds the union in that order.
- **`volumes.indices.maxBy { volumes[it] }`** (rule 5's `highest`) is a strict-`>` fold, taking the
  *first* maximum as Kotlin's `maxBy` does (Rust's `Iterator::max_by` takes the last).
- **`SpikeViolation`/`PerRunChain`/`Rise`/`RiseCap`/`Bound`/`LongRunLimit`/`SpikeWeekEdits`/
  `SpikeWeekDrafts`** are module-private structs mirroring Kotlin's private classes;
  `SHORTENED_KINDS` is a `const [WorkoutKind; 2]` and the kind check is `.contains(&run.kind)`.
- **`RunSpikeGuard.withPostRace`** is ported into `run_spike_guard.rs` (it was the last unported
  member); `spike_history` uses it and keeps `distinctBy { date to volume }` with a `Vec` of seen
  pairs, since `f64` is not `Ord` for a `BTreeSet` key.
- **Parity coverage**: a new `volume-ceiling` scenario (steady two-week plan, weekly ceiling, long run
  over the method's share) serialises rule 1's weekly cuts, per-run/spike advisories and rule 2's
  long-run cuts — each draft's identity fields, reason, finding, problem, title, action, date,
  compared values, uncovered runs, notes and edits — and passes against the JVM oracle.

## 2026-12-18 — PlanVerifier + PlanAvailability.around (batch 27)

- **`PlanAvailability.around`** is ported into `plan_availability.rs` now that `CalendarSpan`,
  `Availabilities.resolveRange` and `GradedReturn.window` exist. The `(before + planDays)` filter keeps
  only the UNAVAILABLE keys; `stretches_of` sorts and dedups, so the union order with the recorded away
  days does not matter.
- **`PlanVerifier`'s two public `preWrite` overloads** become `pre_write_generated` and
  `pre_write_analysed`, both delegating to a private `pre_write` (Rust has no overloads). Kotlin's
  `preWrite(plan, today)` passes `spec.startDate` as the `requestedStartDate`; the Rust `PlanSpec`
  field is a non-null `NaiveDate`, so it is boxed with `Some`.
- **The `bands != null` classify branch** maps to `classify_with_bands(…, Some(bands), …)`; the
  no-bands branch maps to `classify(…, labelled_paces(&workouts), …)` — Kotlin's no-bands overload
  zones by label (`leafZone`) over `labelledPaces`, which is exactly Rust's `classify` with the
  labelled paces passed in. `classify_with_bands(None)` would *not* match (it zones E without bands),
  so the two branches are kept distinct rather than collapsed onto the `Option`.
- **`Rule.R2.checkName`** (a Kotlin property) is `Rule::R2.check_name()`; the `acknowledged` filter
  compares `Some(d.label.as_str()) == label` so a null label matches nothing, as Kotlin's `==` does.
- **`weekday_name`** in `folder_calendar.rs` is now `pub` and reused for the misaligned-start message,
  which needs kotlinx-datetime's `DayOfWeek` spelling ("MONDAY"), not chrono's ("Mon").
- **Kotlin `List.toString()`** (`$violations`, `$flagged`) is a private `kotlin_list_to_string`
  (`[a, b, c]`, `[]` when empty); the `joinToString()` cases use Rust's `.join(", ")`.
- **`PlanType`'s enum name** in the no-long-run message is a private `plan_type_name` ("POST_RACE").
- **The calendar check's `(expected.keys + actual.keys).sortedBy { it.first }`** is a
  `BTreeSet<(NaiveDate, String)>`: Kotlin's set-union iteration order is not specified, and a stable
  date-only sort would depend on it; sorting by (date, name) is the deterministic reading. Noted here
  as the one place the port could diverge from the JVM if a same-date/different-name pair ever occurs.
- **`duplicateEvent`'s group order** (first-appearance of workout ids, then encounter order of event
  ids within each) is kept with a `Vec` of groups and a seen-pair set for the `distinct()`, since
  Kotlin's `groupBy` is a `LinkedHashMap`.
- **`CheckResult`** gains `with_status`/`with_detail`/`with_status_and_detail` for Kotlin's
  `copy(status = …, detail = …)`.
- **Parity coverage**: none yet — `PlanVerifier` is covered by two unit smoke tests in
  `plan_verifier.rs` (an empty Monday folder reads back as a passing create with the checks in report
  order; a doc-less workout fails the duration check). A JVM-fixture comparison is a follow-up.

## 2026-12-18 — Fingerprint (batch 28)

- **`Fingerprint.kt`** is ported as `fingerprint.rs`: `fingerprint` (rule, target, SHA-256 of the text
  plus the pipe-joined compared values) and `sha256Hex`. It is a prerequisite the rules-engine cycle
  (`RealignRule`, `RulesEngine`) and the move preview (`MoveService`) both call, ported ahead of them.
- **SHA-256 is hand-rolled**, mirroring the implementation the parity harness already uses
  (`rule_parity.rs`), rather than adding a `sha2` dependency — the domain crate stays lean
  (chrono/ryu/fancy-regex), matching the repo's existing choice. The same code is now unit-tested
  against the published FIPS 180-4 vectors for `""` and `"abc"`, and the parity scenarios already
  validate it against the JVM.
- **`desktopCompatibleUtf8` needs no port**: it only rewrites unpaired UTF-16 surrogates to `'?'`, and
  a Rust `String` is always valid UTF-8 and cannot hold a surrogate, so `text.as_bytes()` is the exact
  encoding for every string this crate can represent.
- **A shared-helper note**: the parity harness keeps its own `sha256` copy; `fingerprint.rs` is now the
  crate's canonical one. Refactoring the test onto it is a safe follow-up but was left untouched here
  to avoid disturbing a validated harness.

## 2026-12-18 — RulesEngine cycle-free cluster (batch 29)

- **The injury-reports cluster** (`activeInjury`, `injuryReports`, `calendarReports`), `calendarDrafts`
  and `planWeekLimits` are ported into `rules_engine.rs` ahead of the mutually-dependent
  analysis/suggestion/planChecks layer and the Realigner/RealignRule cycle. They depend only on the
  ported rule modules and `CalendarSpan`/`InjuryReport`, so they land as a safe, self-contained
  building block.
- **`activeInjury`'s `maxByOrNull { it.startDate }`** keeps the FIRST maximum (Kotlin), so it is a
  strict-`>` fold, not Rust's `max_by` (which keeps the last).
- **`calendarDrafts`' function list** is a `[fn(&AnalysisInput) -> Vec<RuleDraft>; 9]` array — Kotlin
  flattens a `listOf` of rule-draft function references over the input; every one has the same
  signature, so they coerce to one fn-pointer type.
- **Calendar injury reports** are built with a struct literal (`from_calendar: true`,
  `calendar_event_id`), as Kotlin's named-argument constructor does; `InjuryReport::new` defaults those
  two for local reports. `mergeInjuryReports` was already ported (`injury_report.rs`).
- **Visibility**: `activeInjury`/`calendarDrafts`/`planWeekLimits` are `pub` (Kotlin `activeInjury` and
  `planWeekLimits` are public; `calendarDrafts` is private but is the calendar entry point and would be
  dead code otherwise); `injuryReports`/`calendarReports` stay module-private, as in Kotlin.
- **Tests**: two unit tests cover the cluster (an open calendar report is the active injury and a
  resolved one is not; a stops-training SICK span covering today is active without a report marker).
  The cluster's primitives (`CalendarSpan` injury methods, `mergeInjuryReports`) are already tested.

## 2026-12-18 — CalendarWorkouts (batch 30)

- **`CalendarWorkouts.kt` is ported** (`calendar_workouts.rs`) ahead of the mutually-dependent
  rules-engine cycle. It depends only on the ported `AnalysisInput`/`AnalysedPlan`/`WorkoutClassifier`/
  `Revisable`/calendar-event stack, so it lands as a safe, self-contained building block.
  `CalendarWorkoutEdits.kt` still waits: it needs `MoveCheck.kt`'s `MoveChange`/`MoveViolation` types
  and check constants, which wait on `RulesEngine.planFindingTargets` (the cycle).
- **`CalendarSchedule`** is a struct with the six Kotlin fields plus `fixed()` (the computed
  `plan.workouts - loose`) and `analysis_input()` (Kotlin's `history.copy(...)` → `history.clone()`
  with the named fields overwritten). `judgedWeeks = wholeWeeks` is always a non-null set, so the Rust
  `Option<BTreeSet<i32>>` field is set to `Some(whole_weeks)`.
- **Kotlin `..` is inclusive, `until` is exclusive.** `runsPerWeek` ranges `(0 until weekCount)`
  (exclusive → `0..week_count()`); `whole` ranges `(0..weekIndexFrom(start, last))` (inclusive →
  `0..=last_week`). The `whole` filter also requires the week's Monday to be ≥ the span's first day and
  its Sunday ≤ the span's last, and the week not to be unread.
- **`runsPerWeek`** is `(0..week_count()).map(week(i).len()).max().unwrap_or(1).max(1)` — Kotlin's
  `maxOfOrNull { … }?.coerceAtLeast(1) ?: 1`; `Vec::len()` is `usize`, cast to `i32`.
- **`schedule`'s race map** is built by inserting into a `BTreeMap` in event order, so a duplicate
  date keeps the last name, matching Kotlin's `associate`. `race_days` for `classify_calendar` is the
  map's keys as a `BTreeSet`.
- **`span`** keeps Kotlin's `takeIf { it >= today } ?: first` as an `if`; `periods` is
  `days_between_long / DAYS_PER_WEEK + 1` and the stretch ends `periods * DAYS_PER_WEEK - 1` days after
  the start. `DateStretch::new`/`days` were already ported.
- **Visibility**: `FOLDER_ID`, `is_loose`, `is_readable`, `schedule`, `span` are `pub`; `FOLDER_NAME`,
  `RACE_CATEGORIES`, `is_run` stay module-private, as in Kotlin.
- **Tests**: two unit tests pin `span` from a Thursday (opens mid-week, starts at the Thursday) and
  from a Monday (starts at the Monday). The full `schedule` path is exercised once the rules-engine
  cycle lands the JVM fixture parity for it.

## 2026-12-18 — The rules-engine cycle (batch 31): RulesEngine analysis layer, Realigner, RealignRule

- **The mutually-dependent cycle lands as one batch.** The `rules_engine.rs`
  analysis/suggestion/planChecks layer, `realigner.rs` and `realign_rule.rs` call each other
  (`drafts` → `RealignRule.drafts` → `Realigner.propose` → `RulesEngine.planChecks` → `analyse` →
  `drafts`) and only compile as one unit, so there is no compiling sub-increment. `lib.rs` registers
  all three; the cycle-free clusters of batch 29 (`rules_engine.rs` helpers, injury reports,
  `calendarDrafts`, `planWeekLimits`) stay as they were.
- **`FindingDetail` ordering deviation.** Kotlin's `linkedMapOf`/`linkedSetOf` preserve insertion
  order; the port holds `problems: BTreeSet<String>` and `workouts: BTreeMap<i64, NaiveDate>` in
  sorted order instead. Accepted — no Rust consumer reads the order yet; the MoveCheck batch revisits
  it when it consumes `planFindingTargets`. *Superseded 2026-12-22 (batch 44): `problems` is now an
  insertion-ordered `IndexSet`.*
- **Kotlin collection semantics, kept exactly**: stable `sortedWith`/`sortBy` == `sort_by`;
  `maxByOrNull` keeps the *first* maximum (strict-`>` fold); `associate` keeps the *last* (BTreeMap
  insert); `groupBy` preserves encounter order within groups (`BTreeMap<String, Vec<_>>` push);
  `null in set` is false.
- **Kotlin idioms**: `about?.date ?: draft.date` is `about.map(|a| a.date).or(draft.date)`
  (`ClassifiedWorkout.date` is non-null); `checkNotNull` becomes `.expect` with Kotlin's message;
  Kotlin default arguments are spelled out at the call site (`classify` with
  `paces = labelled_paces(written)`, `external = false`, `walks_counted = false`; `planInput` with
  `down_weeks_exempt = true`, `fully_labelled = true`, `revisable = NotBuiltHere`, plan intent
  overridden).
- **Unicode verbatim**: U+2212 MINUS SIGN in `signed()`, U+00B7 MIDDLE DOT in the row label.
- **`Rule.of`'s ordinal** for `displayOrder` is the position in `Rule::ALL` (declaration order ==
  Kotlin's enum ordinal).
- **`#[allow(clippy::too_many_arguments)]`** on the long private helpers (`plan_checks`,
  `plan_findings`, `plan_finding_targets`, `plan_input`, `rebuild`, `shifted_intent`), matching the
  codebase's defensive pattern for Kotlin's long parameter lists.
- **No new unit tests in this batch**: the cycle's behaviour is held by the existing 290-test suite
  (all pass) plus the two Wasm tests; the JVM parity scenario for the engine/realignment cycle is
  the follow-up recorded in MIGRATION.md.

## 2026-12-18 — The write-safety cluster (batch 32): MoveViolationLine, MoveCheck, DeleteCheck, CalendarWorkoutEdits

- **The four write-safety files land as one batch.** `MoveViolationLine.kt` (`move_violation_line.rs`),
  `MoveCheck.kt` (`move_check.rs`), `DeleteCheck.kt` (`delete_check.rs`) and `CalendarWorkoutEdits.kt`
  (`calendar_workout_edits.rs`) compile as one unit: `MoveCheck.violationLine` calls
  `moveViolationLine`; `DeleteCheck` calls `MoveCheck.reclassify`/`newFindings`/`volumeInWeekOf` and its
  constants; `CalendarWorkoutEdits` reuses `MoveCheck.NO_TIME_ZONE`, the `MoveChange` type and the
  hard-block constants. `MoveCheck.newFindings` is the first consumer of `RulesEngine.planFindingTargets`
  (batch 31).
- **`CalendarWorkoutEdits.kt`'s object is named `LooseEdits`, not `CalendarWorkoutEdits`.** The file keeps
  its name (`calendar_workout_edits.rs`); the object's name is kept (`LooseEdits` → this module's free
  functions, per the repo's `object` → free-functions convention). Its private `BACK_TO_BACK` and
  `RACE_CATEGORIES` stay module-private; `LABEL`/`NOT_LOOSE`/`SAME_DAY`/`OCCUPIED`/`PLAN_SWAP`/
  `NO_TIME_ZONE_DELETE` are `pub`.
- **Kotlin `internal` members are `pub`** (the crate is a library), per the standing convention:
  `MoveCheck.NOT_IN_PLAN`, `violationLine`, `reclassify`, `newFindings`, `RuleTableInput`,
  `volumeInWeekOf` (a Kotlin `AnalysedPlan` extension → the free fn `volume_in_week_of`).
- **The batch-31 `FindingDetail` ordering deviation is accepted for move-violation text.** Kotlin's
  `linkedMapOf`/`linkedSetOf` preserve insertion order; the port holds `problems: BTreeSet<String>` and
  `workouts: BTreeMap<i64, NaiveDate>` sorted. `newFindings` reads `detail.workouts` (as `targets`) and
  `detail.problems` (as `problem`); no test pins insertion order, and the sorted order is acceptable for
  the move-violation text, so the ruling is: keep the sorted `BTreeSet`/`BTreeMap`. *Superseded
  2026-12-22 (batch 44): the joined problem text is user-visible ("Weekly volume above the ceiling; run
  above the safe build rate"), so `problems` is an `IndexSet` in Kotlin's first-named order; `workouts`
  stays a `BTreeMap` id lookup.*
- **Reference identity (`===`/`!==`) becomes a workout-id comparison.** Kotlin's `it === source`
  (`MoveCheck.laidOut`), `it !== target` (`DeleteCheck`) and `it === partner` compare object identity;
  workout ids are unique in a plan, so the id comparison excludes/selects exactly the same workout (the
  repo's standing convention, DECISIONS batch 23). `MoveCheck.check`'s `sessions` are nevertheless
  **borrowed references** (`Vec<&ClassifiedWorkout>`) into `moved.workouts`, so
  `hard_days_spacing::hard_days_next_to`'s `ptr::eq` reference-identity test still sees the same object
  (a clone would be equivalent — self-pairs are excluded by the date check — but references are more
  faithful).
- **`plan_finding_targets` sorting**: Kotlin sorts `after.keys` with
  `compareBy<PlanFinding> { it.rule.ordinal }.thenBy(nullsFirst()) { it.weekMonday }`. Rust's `PlanFinding`
  derives `Ord` as `(rule declaration order, Option<NaiveDate> with None < Some)`, which is exactly that
  ordering, so `newFindings` does a plain `sort_by(|a, b| a.0.cmp(&b.0))` on the derived `Ord`.
- **`MoveViolation`'s Kotlin named default arguments** (`weekMonday = null`, `workoutIds = emptySet()`,
  `targets = emptyMap()`, `problem = label`) become a `MoveViolation::new(label, reason)` constructor;
  callers set the rest with struct update, as the Kotlin named arguments do.
- **`checkNotNull` → `.expect`** with Kotlin's message (repo convention): `newFindings`'
  `checkNotNull(finding.rule.checkName(input.intent))` / `checkNotNull(finding.rule.violation(input.intent))`
  and `CalendarWorkoutEdits.finding`'s `checkNotNull(Rule.R1.violation)` / `checkNotNull(Rule.R2.violation)`.
- **`substringBefore(": ")` → `split_once(": ")` + `unwrap_or` the original** in `move_violation_line.rs`
  (Kotlin keeps the whole string when the separator is absent; `split` + `first` would not).
- **First-char-lowercase** is a per-module private `first_char_lowercase` helper (the pattern from
  `realign_rule.rs`), using `char::to_lowercase` so a multi-char lowercase (ß → ss, as Kotlin's
  `Char.lowercase` does) is preserved. It appears in both `move_check.rs` and `move_violation_line.rs`.
- **`planRange`'s `minOf`/`maxOf`** over dates: dates are unique in a plan, so the first-minimum /
  last-maximum tie-break is moot; the port uses `.min()`/`.max()` with `.expect("a plan has workouts")`.
- **`blocked(block)`** returns the null-result shape `MoveCheckResult { resulting_plan: None, changes: [],
  hard_blocks: [block], violations: [], week_volumes: [] }`, used by every hard block.
- **Kotlin's 4-argument `WorkoutClassifier.classify(folder, workouts, method, null)`** in
  `MoveCheckCommonTest` spells out its defaults in Rust:
  `classify(&folder, &workouts, &method, None, &labelled_paces(&workouts), None, false, DistanceUnit::MI,
  false)`.
- **`CalendarWorkoutEditsTest.kt`'s `syntheticSuggestion`/`PlanFixtures` test infrastructure is
  hand-built** in the Rust test module (the Kotlin `testing/` helpers are not ported): a `synthetic`
  helper mirroring `syntheticSuggestion`'s defaults and a `today`/`friday`/`loose`/`run`/`run_linked`
  set mirroring the fixtures. All 8 JVM-only cases are mirrored with their exact expected strings; none
  needed unported infrastructure beyond these helpers. The test's `problem` string
  `"Weekly volume above the safe build rate"` is deliberately *different* from `RUN_ABOVE_RISE`
  (`"Run above the safe build rate"`), so it routes through the plain-R1 branch and the two trims group
  by week — mirrored exactly, not loosened.
- **`newFindings`' `groupBy`** is a LinkedHashMap (groups in first-encounter order, suggestions in
  encounter order within each); the port holds `Vec<(Finding, Vec<&Suggestion>)>` and pushes, matching
  that order. `Finding` derives `Ord` (harmless; grouping uses `PartialEq`).
- **`concerns` is a `&dyn Fn(&PlanFinding, &FindingDetail) -> BTreeSet<i64>`** closure, as Kotlin's
  `(PlanFinding, FindingDetail) -> Set<Long>` parameter. `MoveCheck.ruleTable` and `DeleteCheck.check`
  each supply their own.
- **No Wasm/web/desktop change**: this batch is pure domain, so the Wasm and web gates are unchanged.

## 2026-12-19 — The small untracked domain files, part 1 (batch 33): GeneratedFolderWorkouts, UpcomingRace, PlanNotes

Three of the six "small untracked files" `MIGRATION.md` listed, ported smallest-first. `WellnessReadiness`,
`ProjectedHistory` and `TrainingLoad` remain pending.

- **`GeneratedFolderWorkouts.kt` → `GeneratedPlan::folder_workouts`** (in `plan_generator.rs`). Kotlin's
  extension `fun GeneratedPlan.folderWorkouts()` becomes an inherent method (Rust has no extension
  functions; the repo maps them to inherent methods or free functions). This *fixes* the batch-31
  deviation: `realigner.rs`'s `dropped_notes` had inlined the `FolderWorkout` construction for the
  `Rebuilt` branch; it now calls `plan.folder_workouts()`, so the one-to-one module mapping holds.
- **`UpcomingRace.kt` → `upcoming_race.rs`** (`find`, `distance_m`). The `object` becomes free functions.
  - `find` returns `Option<&CalendarEvent>` (a borrow into the input slice), mirroring Kotlin's
    `CalendarEvent?`. Kotlin's `sortedBy { it.date }` is a stable sort → Rust `sort_by_key` (also stable),
    so among equal dates the first-encountered event wins, as in Kotlin.
  - `planWeeks(defaultStart, it.date) in PLAN_WEEKS` (`PLAN_WEEKS = 6..30`) →
    `calendar_math::plan_weeks_allowed(calendar_math::plan_weeks(default_start, e.date))`; the constant is
    imported, not restated.
  - `it.type == null || it.type in RUN_TYPES` → `e.r#type.is_none() || e.r#type.as_deref().is_some_and(|t|
    RUN_TYPES.contains(&t))`.
  - `distanceM`: `distanceM?.takeIf { it > 0.0 } ?: distanceTargetM?.takeIf { it > 0.0 } ?: return null`
    → `distance_m.filter(|&d| d > 0.0).or_else(|| distance_target_m.filter(|&d| d > 0.0))?`;
    `AnchorSelector.standardDistance` → `anchor::standard_distance`.
  - **Test mirroring**: Kotlin shares the event objects between the input list and the expectation
    (`assertEquals(raceA, find(listOf(..., raceA, ...)))`); Rust moves them into the slice, so each input
    list is built from `.clone()`s and the expectation borrows the untouched local (`Some(&race_a)`).
    Single-element slices use `std::slice::from_ref` (clippy's `cloned_ref_to_slice_refs`). The events are
    distinguished by `id`, so the value comparison is exact, not loosened.
- **`PlanNotes.kt` → `plan_notes.rs`** (`race_day_inside`, `race_day_note`, `long_run_start`, `hand_off`).
  - The `object` facade becomes free functions; `race_day_inside`/`race_day_note`/`hand_off` delegate to
    `calendar_plan_notes` (already ported), so only `long_run_start` is new logic.
  - `long_run_start(plan, format)`: Kotlin's `format: (Double) -> String` parameter →
    `format: &dyn Fn(f64) -> String`. `plan.weeks.firstOrNull { it.fullWeek == 1 }?.index` →
    `plan.weeks.iter().find(|w| w.full_week == Some(1))?.index`. `maxOfOrNull { it.volume }` over the
    week-1 non-race workouts → a `reduce(|a, b| if b > a { b } else { a })` (strict `>`, so the first
    maximum wins, matching Kotlin's `max < element` fold); empty → `None` via `?`, as Kotlin's
    `?: return null`.
  - **Test mirroring** (`SharedPlanNotesTest`): Kotlin's `plan.copy(intent = ...)` /
    `plan.copy(spec = ...)` become `plan.clone()` plus a field mutation (`GeneratedPlan: Clone`, fields
    `pub`). The test's 2-arg `formatVolume(spec.method, volume)` (defaulting the unit to MI) becomes
    `format_volume(&spec.method, volume, DistanceUnit::MI)`. The synthetic spec is built with
    `PlanSpec::new(...)` + a `ProgressionBasis { ..ProgressionBasis::default() }` struct update, mirroring
    the Kotlin named arguments.
- **No Wasm/web/desktop change**: pure domain batch. `realigner.rs`'s only change is calling the new
  method; its behaviour is unchanged, so the Wasm and web gates are unaffected.

## 2026-12-19 — WellnessReadiness (batch 34)

`WellnessReadiness.kt` → `wellness_readiness.rs`. Pure domain; all 7 `WellnessReadinessTest` cases
mirrored with their exact expected values.

- **The `object` and its enum become a module + enums.** `WellnessMetric`, `RangePosition` and
  `ReadinessVerdict` are Rust enums (variants `Hrv`/`RestingHr`/`Sleep`, `Below`/`Within`/`Above`,
  `Ready`/`Easier`/`Unknown`). Kotlin's per-enum-constant fields (`key`, `lowerIsBetter`, `minSpread`)
  become `const fn` accessors `key()`/`lower_is_better()`/`min_spread()`. Kotlin's `WellnessMetric.entries`
  (declaration order, which `assess` maps readings in) becomes the `ALL: [WellnessMetric; 3]` const.
- **`data class` computed properties become methods.** `MetricReading.position` and `.worse` are
  `position()`/`worse()` methods; `position()` returns `Option<RangePosition>` (null unless both
  `recent` and `range` are known), and `worse()` compares it to the metric's worse side, so a null
  position yields `false`, as Kotlin's `null == ABOVE`/`null == BELOW` does.
- **`average()`** is a private helper (`sum / count`, in order), matching Kotlin's `Iterable<Double>.average()`
  for the non-empty lists both call sites guarantee.
- **`normalRange`'s sample sd** is `sqrt(Σ(x−mean)² / (n−1))` with `spread = sd.max(min_spread)`;
  `maxOf(sd, minSpread)` → `sd.max(min_spread)` (same NaN-is-ignored semantics).
- **Windows**: `recentFrom = today − (RECENT_DAYS − 1)`, `baselineFrom = recentFrom − BASELINE_DAYS`;
  recent is `recentFrom..today` inclusive (`d >= recent_from && d <= today`), baseline is
  `[baselineFrom, recentFrom)` (`d >= baseline_from && d < recent_from`). Values after `today` are
  excluded by the recent filter's `<= today`, mirroring Kotlin's `d in recentFrom..today`.
- **`assess`** holds `series` as a slice and borrows each field's `points` (no clone); a missing field
  reads as an empty slice via `map_or(&[], …)`, as Kotlin's `?.points.orEmpty()` does.
- **Test mirroring**: Kotlin's `steady`/`series`/`days` helpers become private Rust fns. The exact-equality
  `NormalRange` assertions (48±2, 60±3, 27000±1200) are bit-exact because those baselines are constant
  (sd 0, spread = the `minSpread` floor) and the means are integers; the two spread assertions use a
  1e-9 tolerance, as Kotlin's `assertEquals(…, 1e-9)` does. `baseline.takeLast(13/14)` becomes
  `baseline[15..]`/`baseline[14..]` (28 − 13 = 15, 28 − 14 = 14).
- **No Wasm/web/desktop change**: pure domain batch; its consumers (`ui/DashboardFigures`,
  `ui/DashboardReadiness`) are not yet ported.

## 2026-12-19 — ProjectedHistory (batch 35)

`ProjectedHistory.kt` → `projected_history.rs`. Pure domain; all 15 `ProjectedHistoryCommonTest`
cases mirrored with their exact expected values.

- **`data class` + `object` → struct + free functions.** `ProjectedHistory` is a struct with a
  `has_future_coverage()` method; `ProjectedHistoryBuilder`'s members become `is_future_start`,
  `history_as_of`, `build` and `projected_anchor` free functions. The private `PROJECTED_FOLDER_ID = -2`
  stays a module-private const.
- **`spans` is a required parameter.** Kotlin defaults `spans: List<CalendarSpan> = emptyList()`; Rust
  has no default arguments, so callers pass `&[]` explicitly (test 11's two calls pass `&[]`).
- **`raceDays` is passed explicitly.** `classifyCalendar`'s Kotlin signature has a `raceDays` default
  (`emptySet()`); the Rust `classify_calendar` takes it as a 6th argument, so `build` passes
  `&BTreeSet::new()` — matching the Kotlin default.
- **`distinct().size` → `collect::<BTreeSet<NaiveDate>>().len() as i32`** for `qualityWeeks`, the
  repo's established idiom; the `as i32` cast is the Kotlin `Int` narrowing.
- **`minOfOrNull { it.date }?.let(::mondayOnOrBefore)`** becomes
  `planned.iter().map(|e| e.date).min().map(calendar_math::monday_on_or_before)` — the same pattern
  as `calendar_workouts.rs:166`.
- **The doc fallback chain** `it.doc?.takeIf(isReadable) ?: fallbackDoc(it) ?: it.doc` becomes
  `e.doc.clone().filter(|d| CalendarWorkouts::is_readable(Some(d))).or_else(|| fallback_doc(e)).or_else(|| e.doc.clone())`.
- **`Double.asSeconds()`** (`takeIf { finite && > 0 && <= Int.MAX_VALUE }?.roundToInt()`) is
  `as_seconds`: `kotlin_round(x) as i32` behind the same guard, keeping ties-toward-positive-infinity.
- **`restricted_week`** maps `it.first < monday.plus(1, DateTimeUnit.WEEK) && it.last >= monday`
  directly (`Duration::weeks(1)`); `s.restricts` is the method call `s.restricts()`.
- **Test mirroring**: Kotlin's `calendarRun`/`restrictedSpan` helpers become private Rust fns; its
  default `doc` argument becomes `doc: Option<WorkoutDoc>` with the single-easy-step default built in
  the helper when `None`. The class-level `today`/`start`/`method` fields become per-test locals
  (Rust has no per-class shared fixture without shared state). Kotlin's `!!` becomes
  `.expect("a projection")`, `?.` chains become `.map`/`is_none()`, and delta asserts
  (`0.001`/`0.02`) become `assert!((a - b).abs() < tol)` with the Kotlin messages kept.
- **`&[completed.clone()]` → `std::slice::from_ref(&completed)`** where the local is reused after the
  call (clippy's slice-clone rule), matching the repo's single-element-slice convention.
- **No Wasm/web/desktop change**: pure domain batch; its consumer (`ui/GeneratorDefaults`) is not
  yet ported.

## 2026-12-19 — TrainingLoad + FitnessProjection (batch 36)

`TrainingLoad.kt` → `training_load.rs`. Pure domain; all 3 `TrainingLoadTest` and 8
`FitnessProjectionTest` cases mirrored with their exact expected values. This empties the
"Domain — small untracked files" list.

- **Both Kotlin objects become one module's free functions.** `TrainingLoad.estimate/calibrate` →
  `estimate`/`calibrate`; `FitnessProjection.startingValues/project` → `starting_values`/`project`.
  `TrainingLoadCalibration.MIN_CALIBRATION_RUNS` becomes an associated const; `CTL_DAYS`/`ATL_DAYS`
  and the private `PACE_LOAD_SCALE` stay module constants. `FitnessProjectionDay.form` and
  `FitnessStartValues`/`FitnessStartSource` become a method and a struct + enum.
- **Kotlin default arguments become required parameters**: `estimate`'s `scale = 1.0` and
  `startingValues`' `wellnessAvailable = true` / `projectedLoads = null` are passed explicitly
  (`1.0`, `true`, `None`).
- **`mapNotNull { … return@mapNotNull null }`** in `calibrate` becomes a `for` loop with `let-else`
  guards; **`maxByOrNull { it.first }`** in `starting_values` becomes a `reduce` with strict `>` (keeps
  the *first* max on ties, per the repo convention); **`.lastOrNull()`** becomes `.next_back()`.
- **`values(record)`** is a private helper reading `values["ctl"]`/`values["atl"]` with the same
  finite-and-≥0 guards; Kotlin's inner `fun values` inside `startingValues` becomes a module-level fn.
- **`kotlin.math.exp` → `f64::exp`**, `pow(2)` → `powi(2)` (exact squaring), `sorted()` on doubles →
  `sort_by(total_cmp)` (values are finite here, so NaN order is moot).
- **`project(...).last()`** in `starting_values` becomes `.pop().expect(...)`; the window always holds
  at least the anchor day because the projection-day record branch returns first and the fallback
  anchor is strictly before the projection date.
- **Test mirroring**: Kotlin's `run`/`record` helpers become private Rust fns; Kotlin's
  `mapOf(… to …)` becomes `HashMap::from([...])`; delta asserts keep Kotlin's tolerances (0.001 for
  load, 0.0001 for projection math) via `assert!((a - b).abs() < tol)`; the decay test computes
  `42.0 * (-2.0/42.0).exp()` inline exactly as the Kotlin test does.
- **No Wasm/web/desktop change**: pure domain batch; its consumers (`ui/GeneratorDefaults`,
  `app/ActivityMapping`, `data/Dtos`) are not yet ported.

## 2026-12-19 — The Data / I/O layer (batch 37): a new `crates/data` crate

This is the first batch to leave the pure domain. It ports the whole `data/` and `oauth/` Kotlin
support layer into `crates/data` (`runningcoach-data`): DTOs, credential/auth types, OAuth
PKCE/protocol helpers, wire/JSON support, platform crypto/encoding seams, the records layer
(`PreferenceRecords`, `RetiredBasisFields`), the scoped preference access seam, and
`IntervalsClient` with its full mirrored test suite. `crates/domain` remains pure (no I/O, no
serde). Decisions, in the order they were made:

- **New crate, not a domain extension.** The initial support types are independent of
  `runningcoach-domain`; the app layer will compose the data and domain crates after the mappings
  exist. The data crate adds `serde`/`serde_json` and a platform CSPRNG. It is a workspace member
  alongside `domain`, `wasm-core`, and the desktop shell.
- **The HTTP engine is a trait, not a concrete client.** Kotlin's `IntervalsClient` takes a Ktor
  `HttpClientEngine` the caller supplies (tests use a `MockEngine`). Rust has no Ktor, so the data
  crate defines a `Transport` trait (`send(request) -> Future<Result<Response, TransportFailure>>`) that the
  client is injectable over; the desktop (Tauri/reqwest) and web (wasm `fetch`) implementations live
  in their app layers, not here. `Transport::send` returns a future rather than blocking, because
  browser `fetch` cannot be driven synchronously. The method returns a **boxed future**
  (`Pin<Box<dyn Future<…>>>`): an RPITIT method is not dyn-compatible (rustc E0038, verified by a
  probe), so `dyn Transport` requires the boxed shape; the client is still fully async.
- **Kotlin `expect`/`actual` platform seams become traits with per-target impls.** `TransportPlatform`
  (`oauthEncode`, `outgoingUserAgent`, `replayUncertainWrites`, `transportFailure`) and
  `PreferencePlatform` (`nameBasedUuid`, `newAwayPeriodId`) and OAuth's `secureRandomBytes` are
  `expect` in Kotlin and `actual` per target. The two per-target transport constants use a `Platform`
  trait for the eventual app implementations; the data crate itself ships no target implementation.
  Several seams collapse to pure functions because their actuals are byte-identical across targets
  (pinned by the common tests): `oauthEncode` (form-encoding — the
  `authorizeUrlIsFormEncodedIdenticallyOnEveryTarget` test proves desktop's `URLEncoder` and the
  web's `encodeURIComponent`+patch produce the same string) and `isValidStoredDate` (ISO-date parse).
  `nameBasedUuid` is MD5-based UUID v3 on both targets, so it is a pure function too. The random
  sources use `getrandom` directly, with its browser JS backend enabled only for
  `wasm32-unknown-unknown`. These are deviations from a literal expect/actual-to-trait mapping.
- **Crypto and encoding are hand-rolled, matching the domain's lean-crypto rule.** SHA-256 (PKCE),
  MD5 (`nameBasedUuid`) and base64 (PKCE challenge, Basic-auth header) are small, standard, and
  tested against their published vectors rather than pulled as crates, keeping the data crate's
  dependency surface to `serde` + `serde_json` + `getrandom` (the one genuine CSPRNG source). The
  domain crate's hand-rolled SHA-256 is left untouched.
- **serde mirrors kotlinx.serialization's two JSON configs.** `IntervalsJson`
  (`ignoreUnknownKeys`, `encodeDefaults`, `explicitNulls = false`) and `PreferencesJson`
  (`ignoreUnknownKeys`, `prettyPrint`) map to serde attributes: unknown keys are ignored by serde's
  default; `encodeDefaults`/`explicitNulls = false` mean a `None` field is omitted on write
  (`skip_serializing_if`), and `EncodeDefault(NEVER)` fields are omitted when equal to their default
  while `EncodeDefault(ALWAYS)` (`origin`) is always written. Kotlin's `@SerialName` becomes
  `#[serde(rename)]`; a defaulted `val x: T? = null` becomes `Option<T>` with `#[serde(default)]`; a
  non-null defaulted `val` becomes a required field whose default callers set explicitly.
- **`StoredPlanRecordSerializer` is a manual `Deserialize`.** Kotlin's `JsonTransformingSerializer`
  drops malformed `basis`/`movedEvents`/`movedWorkouts`/`acceptedDeviations`/`deletedWorkouts` entries
  before decoding so one bad entry never blocks the file. Rust implements `Deserialize for PlanRecord`
  by transforming the raw `serde_json::Value` (the same field filters, ported field-for-field) and
  then decoding via a private derived mirror struct, so a stored `AppPreferences` reads back with the
  malformed entries already gone.
- **Security.** No intervals.icu credential, key or token is ever committed or printed; the repo's
  own AGENTS.md forbids secrets in docs/code. `Secret`, `ApiCredentials`, `OAuthAuthorization` and
  `OAuthTokenResponse` hide their secret in `Debug`/`toString` exactly as Kotlin's `toString`
  overrides do, so a derived-`Debug` struct holding one never logs it. `TransportRequest`,
  `TransportBody`, and `TransportResponse` implement redacting `Debug` because they can contain
  authorization headers, OAuth form fields, or token responses. Outbound non-finite floats are
  rejected rather than serialized as `null`. Tests use synthetic fakes only.
- **Test-mirroring scope.** Mirrored: `OAuthPkceTest` (commonTest), the pure `OAuthTest`
  cases (state/code validation, PKCE challenge, authorize URL), DTO primitives, transport encoding,
  the credential/crypto/platform helper cases, all 40 `IntervalsClientTest` and 14
  `IntervalsClientWriteTest` cases over a hand-built `FakeServer` (the Kotlin `FakeIntervalsServer`
  oracle, including its route-queue semantics), the 17 `PreferenceRecords`/`StoredPlanRecordSerializer`
  record cases, the `RetiredBasisFields` cases, and 5 `preferences_access` seam tests pinning the
  trait shape the deferred app-layer fakes use. **Deferred to later batches and recorded in
  MIGRATION.md**: `DtoMappingTest` (it exercises
  `app/DtoMapping`, whose delegates —
  `ActivityMapping`, `CalendarMapping`, `AthleteMapping`, `WorkoutMapping`, `PlanIntentMapping`,
  `AwayPeriodMapping` — are app-layer and not yet ported), `FakeUpstreamClientTest` (needs the
  1,869-line `SyntheticIntervals` stateful fake), and the `OAuthTest` loopback cases (desktop
  `OAuthLoopback` is `src/main` infra, not a data-layer file). None is loosened; each moves with the
  batch that owns its subject.

### The four remaining files (second half of batch 37)

- **`IntervalsClient.kt` → `intervals_client.rs`.** Kotlin `suspend fun`s become `async fn`s; the
  engine, the retry `delay`, the logger and the two per-target platform constants are injected
  (Kotlin reads the `expect val`s directly), so the constructor gains a `platform` parameter.
  Deviations, each forced by a probe or a language gap:
  - **The duplicate check is a trait object.** Kotlin's `findExisting` is a suspend closure passed
    to `withRetry`; a Rust async closure cannot return a future that outlives the captured client
    (three probes fail), so it is a `DuplicateCheck<R>` trait with three impls
    (`FolderCheck`/`WorkoutCheck`/`AvailabilityCheck`). `with_retry` takes `Option<&dyn …>`.
  - **`segment` panics.** Kotlin's `require(id.isNotBlank() && …)` throws
    `IllegalArgumentException`; the mirror uses `assert!` (the `preferences_access` precedent) and
    the mirrored test wraps the call in `catch_unwind`, asserting the payload names the id and that
    no request was sent. *Superseded 2026-12-22 (batch 44): an `IntervalsApiException`, no panic.*
  - **Write bodies are encoded eagerly** (`serde_json::to_string`); a non-finite threshold pace
    would panic where Kotlin throws a `SerializationException`. No test exercises that. *Superseded
    2026-12-22 (batch 44): an `IntervalsApiException` before anything is sent.*
  - **Dates are ISO `&str`s**, not a date type: the data crate adds no date dependency, and Kotlin
    only calls `toString()` on the wire. `create_availability_event` slices the first 10 characters
    without Kotlin's `LocalDate.parse` validation (untested edge).
  - **Kotlin's default arguments are explicit parameters** (`page_limit`, `categories`, `existing`;
    the `ApiCredentials::new` precedent), and `ACTIVITY_PAGE_LIMIT` is `pub` so callers can pass it.
  - **The status is an `Rc<Cell<ConnectionStatus>>`** with a `status()` reader (Kotlin's
    `StateFlow`); the `statusClient` test's `lateinit`-capturing delay closure becomes a shared cell
    passed to a private `with_status` constructor. *Superseded 2026-12-22 (batch 44): an
    `Arc<Mutex<ConnectionStatus>>`, so the client is `Send + Sync`.*
  - **The fake server's path matcher is a hand-written tokenizer** covering the literal/`[^/]+`/`.+`
    subset the tests use; the data crate adds no regex dependency.
  - **`jsonLocation`'s message parsing has no counterpart:** `decode.rs`'s path tracker already owns
    path extraction (its tests pin `$[0].id`, `$.id`, `IllegalArgumentException`,
    `JsonDecodingException`), so the client consumes `ParseFailure` and the `JSON input:` marker and
    `at path:` regex are not mirrored.
  - Everything else mirrors the oracle exactly: retry statuses and linear backoff
    (`[2000,4000,6000,8000]`, and `[2000,…,10000]` for a create's re-list loop), activity paging
    with first-seen dedup and the min-`start_date_local` cursor, 40-id detail chunks, the
    coached-athlete 403 message, the OAuth form encoding and `/v1`-stripped token URL, the
    `icu_api_key` strip, the uncertain-write rules (a browser never replays; a whole-document PUT
    never replays), and the 11 log lines of the key-secrecy test. The write test's exact bodies are
    byte-identical: the Kotlin DTO field order matches `dtos.rs`, so `serde_json` reproduces
    `IntervalsJson.encodeToString` string-for-string, including `"max_training_time":null`.
- **`PreferenceRecords.kt` → `preference_records.rs`.** `Map`→`BTreeMap`, `Set`→`BTreeSet`,
  nullable→`Option`; every record carries `#[serde(rename_all = "camelCase")]` (the wire-name bug
  fixed: 18 structs were missing it, the count is now 20). `AppPreferences`' `Default` is derived —
  every Kotlin data-class default is exactly the field type's own default (clippy's
  `derivable_impls` says the manual copy was redundant); `DisplayPrefs` and `PlanRecord` keep manual
  `Default`s because their Kotlin defaults are not the field types' (`"SYSTEM"`,
  `"FOLLOW_INTERVALS"`, `GENERATED`, the race-plan type); `AthleteSettings` derives `Default`.
- **`PreferencesAccess.kt` → `preferences_access.rs`.** Kotlin `suspend fun`s that may throw map to
  `Result<_, PreferencesAccessException>`; `require(id.isNotBlank())` maps to an `assert!` panic;
  `PreferenceResources` is a unit struct with associated items (call sites use `::`). Five seam
  tests pin the shape: resource names, two blank-id `#[should_panic]` cases, the exception fields,
  and the fallback+override semantics.
- **`RetiredBasisFields.kt` → `retired_basis_fields.rs`.** The canonicalization of retired basis
  fields, mirrored case-for-case.

## 2026-12-20 — The tier-1 app mappings (batch 38): a new `crates/app` crate

The `app/` layer splits into two tiers: 9 pure mapping files (this batch) and ~63 stateful services
built on coroutines/`StateFlow`/`suspend` (later batches). Every tier-2 service imports `DtoMapping`,
so the mappings are the prerequisite. The new crate `crates/app` (`runningcoach-app`) composes
`runningcoach-domain` and `runningcoach-data` with `chrono` and `regex`; it is pure computation and
gets a `wasm32-unknown-unknown` check in the gate list alongside domain and data. Decisions, in the
order they were made:

- **Kotlin `object`s become free functions**, the `WorkoutEncoder`/`TitleDeriver` precedent.
  `dto_mapping.rs` is the crate's public facade — one `pub` wrapper per `DtoMapping` member, each
  delegating to its delegate module; the eight delegate modules are private with `pub(crate)`
  functions, as their Kotlin `internal` objects are. The two `internal` facade members
  (`stretchRecord`, `stretch`) stay `pub(crate)` wrappers and carry `#[allow(dead_code)]`: nothing
  in this crate calls them yet, exactly as in Kotlin, where they wait on a tier-2 service.
- **Throwing becomes `Result`.** Each Kotlin `throw`/`require` path (`LocalDate.parse`,
  `PlanType.valueOf`, `DayOfWeek.valueOf`, `requireNotNull(dto.folderId)`, `DateStretch.dates`'
  `require`) returns `Result<_, MappingError>` with five self-describing variants
  (`InvalidDate`, `MissingFolderId`, `InvalidPlanType`, `InvalidWeekday`, `InvalidStretch`); the
  mirrored tests assert `is_err()` with the identical inputs, never loosening an expectation. The
  two lenient `runCatching` paths (`progressionBasis`'s recent runs, `acceptedDeviations`' entries)
  stay infallible and drop what they cannot read, as Kotlin does.
- **Kotlin overloads have no Rust counterpart**, so the two overloaded pairs split into distinct
  facade names — `athlete_run_sport_settings`/`run_sport_settings` and
  `athlete_threshold_pace_sec_per_mi`/`threshold_pace_sec_per_mi`. Kotlin default arguments do not
  exist in Rust either, so `doc`'s `single_paces` and `plan_record`'s `revised_from` are explicit
  parameters. The `PlanRecord.withIntent`/`withGoal` extension functions become free functions taking
  the record first. Kotlin's `log: (String) -> Unit` parameter becomes `&dyn Fn(&str)`.
- **The enum↔wire-name conversions live in a Rust-only `names.rs`.** Kotlin's enums spell themselves
  with `.name` and read back with `valueOf`; the ported domain enums (`PlanType`, `MethodId`,
  `AnchorSource`, `DistanceUnit`, `Availability`) carry no such methods and the verified domain is
  not modified to grow them. The weekday names are not restated: `weekday_name` answers from
  `folder_calendar::weekday_name`, the one place the seven names live. `MethodId` lookup is lenient
  (`Option`, as `entries.firstOrNull` yields); `PlanType`/`DayOfWeek` lookups throw.
- **Record↔intent key types bridge explicitly.** The record keys replaced volumes/longest runs by
  week index as `i64` and limited weekdays by full weekday name; the intent keys them as `i32` and
  `u32` (`DayNum`, Mon=0..Sun=6, the same numbers `plan_generator` uses). The conversions are
  `as i64`/`as i32` and the `names` helpers, recorded here as a deviation because the two maps agree
  only by construction.
- **`ManualRaceResult` is the canonical one.** The app's `manual_race` returns
  `manual_race_result::ManualRaceResult`, not `anchor::ManualRaceResult` — the same type the
  verifier and the rules read.
- **`progression_basis` leaves `peak_week` null**, as Kotlin's `ProgressionBasis(...)` does: the
  record stores no peak week and it only caps the default target.
- **The pace-unit pattern needs no look-ahead**, so the plain `regex` crate carries
  `WorkoutMapping`'s `PACE_UNITS` verbatim (the domain's name-hint regexes need `fancy-regex`; this
  is a new workspace dependency, recorded). Kotlin's `roundToInt` on a read-back duration is
  `num::kotlin_round`.
- **`IcuText` is test-only**, `#[cfg(test)] mod testing` in the app crate, as in the Kotlin (its
  object lives in the test source set). `docDto`/`doc` are ported; `readBack` (a plan's workouts as
  intervals.icu lists them once written) is portable — `GeneratedPlan::written()` exists — but no
  batch-38 test uses it and porting it would be dead code under `-D warnings`, so it moves with
  tier 2.
- **Test mirroring.** All 37 cases mirror their Kotlin with the same inputs and expected values: the
  15 `commonTest` mapping cases, all 20 JVM `DtoMappingTest` cases, and the two
  `WorkoutTextEditorTest` read-back cases that waited on this layer. Kotlin's
  `IntervalsJson.decodeFromString` becomes `serde_json::from_str` (the data crate's serde attributes
  stand in for the kotlinx config); its 3/4-argument `assertEquals` becomes
  `assert!((actual - expected).abs() <= delta)` keeping Kotlin's tolerance; `.single()` becomes a
  slice match; `List<Int?>.toString()` (`[8, -1, null]`) becomes a private formatter. The crate adds
  `serde_json` as a dev-dependency only.

## 2026-12-20 — The pure app helpers (batch 39): the rest of the app crate's tier-1 surface

The 9 pure app helper files and the 2 shape types the tier-1 surface still needed, plus the
test-only `syntheticSuggestion` helper. `AthleteClock` is deferred: its IANA timezone dependency
is unavailable offline. Decisions, in the order they were made:

- **Kotlin `internal` top-level declarations become `pub`.** The Kotlin app is one module, so
  `internal` is crate-wide; in this layout the Tauri command surface and the web export consume the
  app crate from other crates, so `pub(crate)` would be dead code until the tier-2 services land.
  The faithful mapping of "the app layer's API" is `pub`.
- **`WrittenObject` is extracted from `WriteCoordinator.kt`** (stateful, tier 2) into its own
  `written_object.rs` — a deviation from one-file-one-module, recorded because the shape type is
  pure and the stateful coordinator is not.
- **Kotlin extension properties become free functions.** `IntervalsApiException.answeredSuccess`
  and `.mayHaveLanded` are `val IntervalsApiException.x` extensions; the orphan rule forbids an
  inherent impl across crates, so they are free functions in the app crate.
- **Computed properties become methods or functions.** `PlanRecord.external`/`goalRaceDate`/
  `recordedDeletions` are methods (`external()`, `goal_race_date()`, `recorded_deletions()`);
  nullable-receiver extensions (`PlanRecord?.planUnit`, `?.trainingMethod`, `?.walksCountedIn`)
  become functions taking `Option<&PlanRecord>`; `realignInput` splits into `realign_input(record)`
  (the property) and `realign_input_for(generated, applied, athlete_id, owner_id)` (the function),
  both `Result`-returning because the weekday `valueOf` throws.
- **`DeletionState`/`PlanOrigin` are string-constant modules** (`plan_origin::EXTERNAL`,
  `deletion_state::EVENT_REMOVED`), mirroring Kotlin's constant objects.
- **`syntheticSuggestion` is test-only**, `#[cfg(test)] mod synthetic_suggestion`, as its Kotlin
  counterpart lives in the test source set (`testing/SyntheticSuggestion.kt`).
- **`WriteReservations` needs a JSON round-trip**, so `serde_json` is promoted from dev-dependency
  to regular dependency. Kotlin `require` throws map to `assert!` panics; the read-path library
  throws (`Json.decodeFromString`, `toLong`, `LocalDate.parse` inside `parse`) map to `None`
  (total, `conflicts=false`) — a documented deviation, since Kotlin lets those escape. *Superseded
  2026-12-22 (batch 44): that failed open; read-path throws are now `ReservationError`s.*
- **Kotlin default arguments become explicit parameters**: `history_basis` takes `injury_reports`,
  `classify_plan` takes `method`, `plan_ceiling` takes `as_built`.
- **Throwing paths return `Result<_, MappingError>`**: `anchor_candidates`, `current_anchor`,
  `shared_injury_reports`, `history_basis`, `realign_input`, `classify_plan` (Kotlin's
  `LocalDate.parse`/`DayOfWeek.valueOf` throws).
- **`names.rs` grows two reverse conversions** (`anchor_source_from_name`,
  `distance_unit_from_name`) for `to_candidate_or_null` and `plan_unit`.
- **The domain carries two field-identical `ManualRaceResult` structs** (`anchor::` and
  `manual_race_result::` — `Anchor.kt` and `ManualRaceResult.kt` were ported into the one
  `anchor.rs`); the app bridge copies field-for-field in `anchor_candidates`. Recorded as a
  pre-existing duplication, not a batch-39 change.
- **`EncodedStepsTest`'s parameterized case is deferred** (it needs tier-2
  `AcceptService.restorable` + `PlanFixtures` + `IcuText.readBack`); the 5 plain JVM cases and both
  `commonTest` cases are mirrored. Kotlin's two `close()` overloads split into `close_block` and
  `close` (Rust has no overloads); the `same(x.steps, y.steps)` recursion over `List<LeafStep>`
  becomes `same_leaves` (Kotlin lists are covariant, Rust's are not).
- **Test mirroring:** 22 new — the 16 `commonTest` cases and the 6 JVM cases portable now, with
  identical inputs and expected values. All pass; the crate holds 59 tests and is
  `wasm32-unknown-unknown`-clean.

## 2026-12-21 — The `RuleFixtures` fixture batch (batch 40): sub-batch A

The last domain item in MIGRATION.md §1: the JVM-only fixture infrastructure and the seven JVM-only rule
tests that wait on it (~142 cases), decomposed with the owner into **A** (this commit), **B** (batch 41,
`PlanFixtures` → `PlanRulesTest`, 42) and **C** (batch 42, `AwayChecks`/`PlanGrid` → `RacePlanFitTest`,
16). `PlanGrid` stays a JVM-side corpus generator for `plan_parity.rs`; `rule_parity.rs`/`plan_parity.rs`
and their TSV corpora are untouched.

- **Fixtures are `#[cfg(test)]` modules in `crates/domain/src/`**, not `tests/` helpers:
  `rule_fixtures.rs` (the `RuleFixtures` object) and `week_cards.rs` (`WeekCards.kt`). Precedent: the app
  crate's `#[cfg(test)] mod testing;` / `synthetic_suggestion` (batches 38–39); integration tests cannot
  see `cfg(test)` items, but every mirror below is a unit test, so nothing is lost.
- **`RuleFixtures` is an `object` inside `RulesEngineTest.kt`**, not a standalone Kotlin file — it gets
  its own `cfg(test)` module named after the object. Deviation from "one Rust module per Kotlin file".
- **Mirrors land in the `#[cfg(test)] mod tests` of the module under test**: `LayoffRuleTest` (34) →
  `layoff_rule.rs`, `InjuryRulesTest` (18 + 1 parameterized × 4 rows) → `injury_rules.rs`,
  `LimitedRuleTest` (5) + the deferred `LimitedRuleCommonTest` `RulesEngine.analyse` assertions →
  `limited_rule.rs`, `WeekTrimTest` (21) → `week_spread.rs`, `PlanDeviationTest`'s five plan-building
  cases → `plan_deviations.rs`. Kotlin's `single()` / `single { … }` assertions become `single`,
  `single_by` and `single_leaf` helpers that assert exactly one match; `checkNotNull` → `.expect("…")`.
- **Kotlin `object` vals → module functions** (`start()`, `danjels()`, `singles()`, `d_bands()`,
  `s_bands()`); `FOLDER_ID`/`VDOT` stay consts. `NaiveDate` cannot be a `const`, so `START` is a
  function. `bands()` returns `Result` in Rust (VDOT 40.0 is valid) → `.expect(...)`.
- **Default arguments → explicit parameters**, defaults documented per parameter — the
  `synthetic_suggestion` precedent. Affects `easy_mi`/`easy_min` (label), `t_rep`/`i_rep`/`r_rep`
  (distance), `workout` (name, whose Kotlin default is the computed `"Run $id"`), `plan` (method, race
  date), `input` (today), `limited_days` (last, miles), the fixture's `WorkoutClassifier.classify` call
  (`paces = labelled_paces(workouts)`, `requested_start_date = None`, `external = false`,
  `distance_unit = MI`, `walks_counted = false` — Kotlin's own defaults), and the test-local helpers
  (`LayoffRuleTest.analyse`, `InjuryRulesTest.rule7`).
- **`afterLeaves` name collision** — `RuleFixtures.afterLeaves(Suggestion)` vs
  `WeekCards.afterLeaves(WeekEdit)`: `rule_fixtures::after_leaves` and
  `week_cards::week_edit_after_leaves`.
- **`RuleFixtures.input()`** sets every `AnalysisInput` field (Rust has no `Default`); the extra fields
  take Kotlin's data-class defaults (`plan_intent = NONE`, `revisable = NOT_BUILT_HERE`,
  `down_weeks_exempt = true`, …). The `athlete_basis` spike baseline is computed as Kotlin does
  (`per_session_step(volume_unit, E.fast_sec_per_mi)`, `100 * unit`).
- **`@ParameterizedTest` + `@CsvSource`** (InjuryRulesTest, 4 rows: INJURED/SICK × 1/15 days) mirror as
  one `#[test]` looping the four rows with the same assertions. The `associate { … }` map equality in
  `rule 8 names its change…` becomes a sort-by-id `Vec` comparison (map equality ignores order).
- **`limited_rule.rs`'s existing mirror aligned to the Kotlin default**: its `revisable` field moved
  `Revisable::Yes` → `Revisable::NotBuiltHere` when the deferred `RulesEngine.analyse` assertions landed
  (the existing assertions do not read the field).
- **Six fixture fns carry `#[allow(dead_code)]`** (`i_rep`, `r_rep`, `limited_days` in `rule_fixtures.rs`;
  `week_cards`, `week_edits`, `week_edit_ids` in `week_cards.rs`): sub-batch A is committed before B/C
  consume them, and the `clippy --all-targets -D warnings` gate cannot pass with dead code. The owner
  chose this over deferring the commit (2026-12-21); the allows come off in batches 41/42.
- **Test mirroring:** 84 new — the five JVM-only rule test classes above, with identical inputs and
  expected values. All pass; the domain crate holds 422 unit tests + 3 integration and is
  `wasm32-unknown-unknown`-clean; the workspace holds 602.

## 2026-12-21 — The `PlanFixtures` fixture batch (batch 41): sub-batch B

Sub-batch B of the fixture batch (see the batch-40 entry above): `PlanFixtures.kt` (657 lines, the
JVM-only plan-request and plan-measurement helpers) → `#[cfg(test)] mod plan_fixtures` in
`crates/domain/src/`, registered in `lib.rs`; and mirrors of all 42 `PlanRulesTest` cases with
identical inputs and expected values. The split follows the rule each test exercises: tests 1–25 and
39 (rules 1/2/5) → a new `#[cfg(test)] mod tests` in `volume_rules.rs` (26 mirrors); tests 26–38 and
40–42 (rules 3/4/6/threshold) → appended to `quality_rules.rs`'s existing test mod (16 mirrors).

- **Kotlin `object` vals → module functions**: `TODAY`/`START`/`FIVE_K_ANCHOR` → `today()`/`start()`/
  `five_k_anchor()` (`NaiveDate` cannot be `const`, as in batch 40); `GENEROUS_CEILING` stays a const.
- **The two Kotlin `DayOfWeek` types collapse to `chrono::Weekday`**; the fixture's stored weekday
  fields are `DayNum = u32`. Deviation from a literal one-to-one mapping, recorded here.
- **Top-level extension fns → free fns** `request_with_basis`/`spec_with_basis`/`with_long_recent_run`;
  `request()` takes 18 explicit parameters in Kotlin's order (default arguments → explicit parameters,
  the batch-40 precedent).
- **`request()`'s Kotlin default `anchor = FIVE_K_ANCHOR` had to be passed explicitly** by the Rust
  wrappers `request_at_miles` and `ramp_spec` (`Some(five_k_anchor())`). Passing `None` made the
  validator reject every request ("…so the plan has a fitness anchor") — a real mirroring bug the
  tests caught, fixed before the mirrors were committed.
- **`RuleFixtures.workout`'s default `name = "Run $id"`** becomes an explicit required `&str`
  argument; mirrors pass e.g. `"Run 1"`. Kotlin default args passed at call sites: `ramp_input(…, 15.0)`,
  `t_rep(1.0)`, `i_rep(1.0)`, `r_rep(0.4)` for Kotlin's `tRep()`/`iRep()`/`rRep()` defaults.
- **`assertTimeoutPreemptively(10 s)`** (test 32) mirrors as a spawned thread whose result arrives over
  `mpsc::recv_timeout(10 s)` — Rust has no preemptive timeout, and the 10-block search must not be
  given an out-of-band kill.
- **Small type mappings:** Kotlin `List<RepeatBlock>` covariance → build `Vec<StepNode>` with
  `StepNode::Repeat` wrappers (direct children of a step list are wrapped; `RepeatBlock.steps` holds
  bare `LeafStep`s); `setOf(rejected)` → `BTreeSet::from([rejected])`; `assertEquals(a, b, 1e-6)` →
  `(a - b).abs() <= 1e-6`; `.copy(durationSec = …)` → struct-update syntax; Kotlin's
  `contains(x, ignoreCase = true)` → `.to_lowercase().contains(…)`.
- **Batch 40's six `#[allow(dead_code)]` fixture fns:** four come off — `i_rep`, `r_rep`
  (`rule_fixtures.rs`) and `week_cards`, `week_edits` (`week_cards.rs`) are consumed by this batch's
  mirrors. `limited_days` and `week_edit_ids` keep theirs: their only Kotlin consumers
  (`SuggestionsHolderTest`, `SuggestionTitleTest`) are tier-2 UI tests, out of scope, so no mirror will
  ever consume them; the comments now say so.
- **`plan_fixtures.rs` carries 30 `#[allow(dead_code)]` fns** — Kotlin helpers the 42 mirrors do not
  touch, ported for API completeness (the mirrors use `request`, `request_at_miles`, `ramp_spec`,
  `ramp_input`, `spec_with_basis`, `for_each_start_weekday`, `at_wire_paces`, `athlete_volume`,
  `athlete_longest_run`, `GENEROUS_CEILING` and friends). Same owner rationale as batch 40.
- **Test mirroring:** 42 new, all passing. The domain crate holds 464 unit tests + 3 integration and is
  `wasm32-unknown-unknown`-clean; the workspace holds 644.

## 2026-12-21 — The `AwayChecks`/`PlanGrid` batch (batch 42): sub-batch C

Sub-batch C of the fixture batch (see the batch-40 and batch-41 entries above): `AwayChecks.kt` (386
lines) → `#[cfg(test)] mod away_checks` in `crates/domain/src/`, and the `RacePlanFitTest`-facing surface
of `PlanGrid.kt` → `#[cfg(test)] mod plan_grid`, both registered in `lib.rs`; and mirrors of 15 of
`RacePlanFitTest`'s 16 cases with identical inputs and expected values → a new `#[cfg(test)] mod tests`
in `race_plan_fit.rs`.

- **`PlanGrid` is a partial port, by scope.** It is a JVM-side corpus generator for `plan_parity.rs`
  (fingerprints, shape hashes, pinned lines, the `main`-b131b522 differential); those stay in Kotlin.
  Only the surface `RacePlanFitTest` consumes is ported: `MILE_M`, `Ceiling`, `Case`, `mile`, `anchor`,
  `request`, `Outcome`, `outcome`. `Ceiling::Times13`/`Sixty` and `Outcome`'s `default`/`validation`
  fields are kept for the faithful shape but carry `#[allow(dead_code)]` — the mirrors only construct
  `Ceiling::Blank` and only read `Outcome::Plan`'s `plan`.
- **Test 16 is not mirrored** (`the search for a fix yields between plans, so a single-threaded UI draws
  and the next input change cancels it`): it launches a kotlinx-coroutine ticker and cancels an in-flight
  `assess`, asserting cooperative `yield()`/cancellation. `plan_readiness::assess` is deliberately
  synchronous here (Tauri runs it on a worker thread), a deviation already recorded in that module's
  docstring. The other 15 mirror with identical inputs and expected values.
- **The Kotlin `desktopSchedule` test adapter is the identity in Rust.** `DesktopScheduleTestAdapter.kt`
  only maps kotlinx↔java `DayOfWeek`; `away_checks` calls `plan_generator::schedule` directly. Recorded
  in the file docstring.
- **`Outcome::Plan`'s `plan` is `Box<GeneratedPlan>`.** The variant would otherwise dwarf `NotOk`
  (clippy `large_enum_variant`); boxing mirrors the JVM holding the plan by reference. The mirror's
  `plan` helper derefs (`*plan`).
- **Kotlin range semantics caught a real mirroring bug.** Kotlin `(0..3)` is inclusive of 3 (four away
  weeks, matching the test's "weeks 0 to 3" comment); a literal Rust `(0..3)` is exclusive (three weeks)
  and made `keeps_away_share` return the wrong answer. Fixed to `(0..=3)` before the mirrors were
  committed — the test caught it, as the oracle demands.
- **Batch 41's nine `#[allow(dead_code)]` fixture fns come off** (`plan_fixtures.rs`): `away`, `day`,
  `leaves`, `step_volume`, `planned_week_volume`, `week_step_volume`, `per_run_guards`,
  `assert_intent_holds` and transitively `assert_no_run_spikes` are consumed by this batch's mirrors and
  `away_checks`. The remaining ~22 keeps theirs for the same owner rationale as batch 41 (Kotlin helpers
  no mirror touches, ported for API completeness).
- **Test mirroring:** 15 new, all passing. The domain crate holds 479 unit tests + 3 integration and is
  `wasm32-unknown-unknown`-clean; the workspace holds 659.

## 2026-12-21 — The rules-engine test batch (batch 43): sub-batch D

Sub-batch D of the fixture batch (see the batch-40 entry above): mirrors of all 34 `RulesEngineTest.kt`
cases with identical inputs and expected values → the existing `#[cfg(test)] mod tests` in
`rules_engine.rs`, and `VolumeRulesCommonTest.kt`'s single case ("only current and future weeks receive
ceiling cuts") → appended to `volume_rules.rs`'s existing test mod (not a new module — the plan's
instruction). The `RuleFixtures` object inside `RulesEngineTest.kt` was already ported in batch 40.

- **`@ParameterizedTest @EnumSource` cases → one `#[test]` looping their rows**: the HOLIDAY/AWAY span
  case (§0b AC 38 / SPEC AC 61) and AC 17's kinds/availabilities each mirror as a loop, the batch-40
  precedent for parameterized tests.
- **The local `shown()` diff regex** (`(?<= )(\d+)(mi|km)(?= )` → `$1.0$2`) ports through `fancy_regex`
  (a domain dep, already used for the name-hint regexes) with a closure replacer
  `format!("{}.0{}", &caps[1], &caps[2])` mirroring Kotlin's `"$1.0$2"`; each line has at most one
  match, so first-vs-all replacement semantics are irrelevant. Held in a `LazyLock` static, the
  `suggestion_diff.rs`/`title_deriver.rs` precedent.
- **`INCOMPLETE_STEP` is imported** from `suggestion_diff` (same value; never restated, per the
  repo rule). The Kotlin test restates `CALENDAR_SOURCE` itself, so the Rust test mod does too
  (`injury_rules::CALENDAR_SOURCE` is private; mirroring Kotlin is faithful).
- **Kotlin test-class members → Rust helpers** in the test mod, per the plan's table: `mixed`/
  `mixed_input`, `keys`, `span`, `without_calendar_source`, `sprint`, `read_back`, `read_back_mi`,
  `hill_steps`, `long_steps`, `injured`, `threshold_card`, `race`, `selected_race`, `write_settings_id`,
  `accepted`, `accepted_for`, `targets`, `week_edit_ids_with`. The `targets`/`week_edit_ids_with`
  helpers take `input: &AnalysisInput` (the param name shadows the mod's existing `fn input(today,
  calendar_spans)` — legal, and the plan's names are kept).
- **`hillDescription`/`longDescription`** (trimIndent raw strings) → `const HILL_DESCRIPTION`/
  `LONG_DESCRIPTION` copied byte-for-byte (trimIndent semantics: no trailing newline).
- **The volume mirror uses a full `AnalysisInput` literal**, not a struct update over
  `rule_fixtures::input`, because the Kotlin test builds its input with data-class defaults (empty
  `athleteBasis`, `activitiesFrom = start`, `runsPerWeek = 3`) that the fixture's `input` does not
  reproduce; recorded in the test's doc comment.
- **Batch 41's claim that `limited_days` and `week_edit_ids` would never be consumed is wrong**: this
  batch's mirrors consume both (AC 29/AC 64 use `limited_days`; AC 62 and `week_edit_ids_with` use
  `week_edit_ids`), so their `#[allow(dead_code)]` and the stale comments come off.
- **The plan's "Verified Rust APIs" table had `AnchorSource` variants in SCREAMING_CASE**
  (`RACE`/`HARD_EFFORT`/`MANUAL`); the actual enum is `Race`/`HardEffort`/`Manual`/`EasyRuns`. Fixed in
  the mirrors; the plan file is corrected.
- **Kotlin range semantics again**: `(0..4)` in the AC 120/125/126, COR-2 and COR-3 tests is
  five weeks → Rust `(0..=4)`. `first - first[1]` (List minus) → `enumerate().filter(|(i, _)| *i != 1)`;
  `mapOf`/`associate` equality → `BTreeMap` comparison; `.roundToInt()` → `num::kotlin_round(x) as i32`;
  `.toInt()` → `x as i32`; Kotlin `single()`/`single { }` → the `single`/`single_by` helpers;
  `associateBy` + `getValue(1L)` → `BTreeMap<Option<i64>, Suggestion>` + `.get(&Some(1))`.
- **AC 29's expected ids are `Vec<Option<i64>>`**: Kotlin's `listOf(6L, 7L)` compared against a
  `List<Long?>` unifies to nullable; the Rust actual is `Vec<Option<i64>>`, so the expected is
  `vec![Some(6), Some(7)]` — same values, not a loosened expectation.
- **AC 29's layoff `generateSequence`** → a `while` loop from `start() - Duration::weeks(LOOKBACK_WEEKS
  as i64)` while `< start() - Duration::days(11)` over `[Mon, Wed, Fri, Sun]`, one `RunActivity` per run
  day (`id: format!("a{date}")` matches Kotlin's `"a$it"` — both render ISO dates).
- **clippy `cloned_ref_to_slice_refs`**: the AC 145/146 mirror's `&[taper.clone()]` became
  `std::slice::from_ref(&taper)` — a borrow, matching Kotlin's non-moving semantics.
- **Test mirroring:** 35 new, all passing. The domain crate holds 514 unit tests + 3 integration and is
  `wasm32-unknown-unknown`-clean; the workspace holds 694.

## 2026-12-22 — Native DOM replacements

| Compose-specific implementation not ported | Svelte/Tauri replacement |
|---|---|
| Skiko WebGL canvas, closed shadow root, accessibility mirror | Semantic DOM, HTML forms and controls, ARIA, inline SVG for charts |
| iOS animation-frame shim, Wasm GC and Skiko/WebGL probes, viewport-mount overlay | Vite entry point with no runtime probe or Wasm requirement while services are stubbed |
| Browser startup security guards | Plain TypeScript ports of Kotlin `StartupGuards` (frame refusal with an "Open RunningCoach in its own tab" `target=_top` link, foreign service-worker refusal) and Kotlin's CSP and `no-referrer` policy |
| Bundled fonts, font preload and Compose subsetting steps | Local WOFF2 CSS from Fontsource; keep Roboto and JetBrains Mono from the oracle |
| `WithTooltip` / `TooltipWeb` | Titles for supplementary hover text; persist the accessible name separately |
| Compose pointer kind and canvas gestures | Pointer events and DOM hit testing, with a keyboard/button alternative |
| `LocalTextFocus`, sheet focus traps and open-dialog plumbing | Native modal dialogs, `focus-visible`, and standard editable elements |
| `PickerLocale` workaround | A text field that reads and writes the app's own date form ("Mon 14 Dec 2026") with a small accessible month grid in a native modal dialog; no native `type="date"`, whose display follows the browser locale |
| Platform-specific window-class implementations | CSS breakpoints; chrome/capabilities declare platform differences |
| Firefox graphics startup in CI | Playwright browser engines without Xvfb or WebGL |

## 2026-12-22 — Desktop packaging and resolved migration questions

- **#1, domain language:** Keep the deterministic domain in Rust, native on Tauri and available to the
  browser through the Wasm bridge; Svelte/TypeScript handles presentation (rewrite plan §1.2).
- **#2, web target:** The native/WebAssembly spike is complete. Test the bridge under Node independently
  of the stubbed Svelte web app; wiring real browser services is a separate implementation task.
- **#3 and #8, port order and parity harness:** The generator and the Kotlin fixture exporter are in place,
  with a [2,700-case JVM corpus](PARITY.md). The Svelte frontends have Playwright coverage. Remaining
  verification work is tracked in [MIGRATION.md](MIGRATION.md).
- **#4, Kotlin retirement:** Keep Kotlin as the executable oracle until the parity, platform, safety,
  rollback and release gates are met and the owner approves retirement. Archive the tests and fixtures
  and retain the final exporter on a protected ref through the rollback window (rewrite plan §2.4).
- **#5, branding and bundle:** The bundle identifier is `com.cloudydino.runningcoach`; icon assets and
  branding are committed, and `bundle.active = true` in
  [`tauri.conf.json`](../apps/desktop/src-tauri/tauri.conf.json).
- **#6, intervals.icu:** Use live API access and OAuth, not an export-only app. Use browser `fetch` on web
  and capability-restricted native transport and OS credential storage in Tauri; keep HTTP out of the
  domain (rewrite plan §1.5).
- **#7, command surface:** Grow a narrow, versioned use-case boundary as features land. Use typed,
  JSON-compatible DTOs and stable domain errors rather than exposing Rust internals or UI-shaped commands
  (rewrite plan §1.4).

## 2026-12-22 — No demo mode for the stubbed frontend

The owner decided against a demo mode (QUESTIONS #9). `StubServices` is the development backend only:
Playwright, Vitest and local development use it, and it is deleted from `apps/desktop` and `apps/web`
when the real Rust services are wired. Nothing exposes the synthetic athletes to end users.

## 2026-12-22 — Kotlin parity pass for the Svelte UI

Closing the visual and behavioural gaps against the Kotlin renders led to these choices:

- **Only Kotlin's entry points.** The Calendar's Add workout and Add time off buttons, the loose-workout
  editor, Undo after a delete, the Plan details tab and applying an existing folder were removed because
  Kotlin has none of them. Time off opens from a day's "Mark time off" button, a click on empty day space, or a
  range drag. Goal editing stays on Suggestions, where Kotlin puts it.
- **Checks inline, not in modals.** Move to…, the move or swap check and the delete check render inside the
  workout drawer, and Realign is an inline card on Plan and Suggestions, as in Kotlin. Native `<dialog>`
  remains for the replace review, the date picker and forms Kotlin shows as sheets.
- **Segmented controls are radio groups.** Plan type and the span editor's type and availability use a
  native radio fieldset styled as a segmented control, so arrow keys and screen readers work without script.
- **Realign and Away revisions rewrite the applied plan in place** from tomorrow, keeping its name and
  past workouts, as Kotlin's "Applying rewrites "Spring Half"" describes.
- **Accessible chip names keep their visible text.** Calendar chips put the date, kind and status in
  visually hidden text around the visible title and distance rather than an `aria-label`, so the accessible
  name contains the label users see (axe `label-content-name-mismatch`).
- **Phone details.** The bottom sheet's scrim pins its colour against hover styles, and the page reserves
  scroll padding for the tab bar so focused or scrolled-to content isn't hidden behind it.

## 2026-12-22 — Review fixes (batch 44)

Fixes for the 2026-12-22 migration review's Rust findings.

- **Zone maps are `IndexMap`s (review D1).** `ClassifiedWorkout.zone_distance_m`/`zone_time_sec` were
  `HashMap`s, so summing their values added in a per-map random order and rule 3's week distance (which
  feeds `comparedValues` and the suggestion fingerprint) could change in its last bit from launch to
  launch, letting a rejected suggestion reappear. Kotlin's `groupBy` keeps the order the steps first reach
  each zone; the port fills an `IndexMap` in step order. `rule_parity`'s `three-zones` scenario pins the
  zone order and the week sum's bits against the JVM.
- **`FindingDetail.problems` is an `IndexSet` (review D2-minor).** The joined move-violation problem text
  now reads in Kotlin's `linkedSetOf` order; the batch-31/32 sorted-order deviation is withdrawn.
- **`num::kotlin_sum` / `KotlinSum` for every `f64` sum.** Rust's `Sum for f64` starts at `-0.0`, so an
  empty sum (an empty planned week, an analysed week with no runs) was `-0.0` and could print "-0.0 mi".
  Kotlin's `sum()`/`sumOf` fold from `0.0`. Every `f64` `.sum()` in the domain and app crates goes through
  `kotlin_sum`, which is bit-identical for any non-empty sum.
- **`[profile.dev.package.runningcoach-domain] opt-level = 2`.** Debug parity runs the full plan corpus;
  optimising the domain crate cuts `plan_parity` from ~157 s to under a minute. Rust never applies
  fast-math, so float results are unchanged.
- **The plan parity corpus carries each request (review D2).** `plan-corpus.tsv.gz` rows encode every
  `PlanRequest` field, so the Rust test decodes the oracle's exact request instead of re-deriving
  `PlanGrid`/`PlanFixtures` defaults; this is what lets the corpus hold Base, Maintenance and Post-race
  goals, availability, limited weekdays, multi-run histories and the edited flag. INVALID rows compare each
  error's field and message, BLOCKED rows their message. Per-field hashes are truncated to 64 bits and the
  file is gzipped (39 MB → 2.7 MB); `flate2` is a domain dev-dependency only. Widening the grid caught a
  harness bug, not a port bug: the test rendered `PlanType::PostRace` as `POSTRACE` in the intent text
  where Kotlin writes `POST_RACE`.
- **`WriteReservations` fails closed (review A3).** `conflicts` returns `Result<bool, ReservationError>`
  and `parse` `Result<Option<Resource>, _>`: every place Kotlin's `parse`/`require` throws on stored text
  (blank value, corrupt JSON, wrong part count, non-canonical or non-positive id, bad or unordered span
  date) is an error rather than a panic or a quiet `false`. `validate` is Kotlin's `conflicts(it, it)`
  check and `conflicts_or_fail_closed` treats an unreadable reservation as conflicting with everything.
  The constructors keep their `assert!`s: they guard ids and dates the app builds itself, not stored
  input. A value with no `:` or an unknown kind still reads as "not a reservation", as in Kotlin.
- **The intervals.icu client is `Send + Sync` on native targets (review A2).** Tauri's async commands
  and managed `State` need it. A new `maybe_send` module (no Kotlin counterpart) defines `MaybeSend`/
  `MaybeSync` (blanket `Send`/`Sync` natively, empty on `wasm32`, where JS-backed futures are not
  `Send`), `BoxFuture` and `SharedFn`. `Transport`, `Platform` and `DuplicateCheck` take them as
  supertraits; `RetryDelay` (and its future), the new `Logger` alias and the transport future are
  `Send`/`Sync` natively; the status cell is `Arc<Mutex<_>>`. Every error cause is `DynError`
  (`Box<dyn Error + Send + Sync>`) on all targets. A native-only test asserts the client, its errors and
  its request futures are `Send`/`Sync`. `PreferencesAccess`'s RPITIT futures are unchanged: they take a
  borrowed `&dyn Fn` transform, and no Tauri command holds one yet.
- **The client no longer panics on bad input (review A9).** `segment` returns an
  `IntervalsApiException` (empty method and path: no request was built) for an empty or dot-only id,
  and a body the DTOs refuse to encode (a non-finite number, which Kotlin's encoder rejects) is an
  `IntervalsApiException` ("… not sent: SerializationException: …") before anything is sent. On Wasm a
  panic would abort the module.
- **The strict record formats (review A1).** Kotlin writes the browser preferences record
  (`BrowserPreferencesCodec`) and the `runningcoach:v1` plan-details payload (`PlanDetailsBlock`) with
  `Json { encodeDefaults = true }`: every field, a null one as `null` (kotlinx's `explicitNulls` default is
  `true`; the module doc that said otherwise is corrected), maps and sets in insertion order, and both
  readers demand an exact re-encode. The records' maps and sets are now `IndexMap`/`IndexSet` (the app
  crate's `moved_events::of` returns one too), and one set of serde attributes yields both shapes: a plain
  defaulted field's `skip_serializing_if` is a `lenient_*` predicate that holds only outside a strict
  encode, `encode_strict` sets a thread-local strict flag (restored by a guard, so nested or panicking
  encodes cannot leak it) and `encode_plain` clears it; `@EncodeDefault(Mode.NEVER)` fields keep their
  plain predicates in both. The thread-local is chosen over a second copy of every struct, which would
  drift. A new `record_formats` module holds `browser::{encode, decode}` (with the codec's validation
  ported), `plan_details::{payload, parse}` (the payload format and canonical/legacy/retired-field
  checks; the description framing, `PlanDetailsBlock.valid` and the shared-detail merge are app logic
  not ported yet) and `local_file::encode`. Kotlin accepts a map in any key order and re-encodes it in
  that order, so the port must keep insertion order, not sort.
  `scripts/parity/RecordFormatExporter.kt` writes `record-formats.tsv` from Kotlin's own encoders and
  readers (23 rows: browser records and plan-details payloads Kotlin accepts with the canonical bytes it
  re-encodes them to, and ones it rejects); `crates/data/tests/record_formats.rs` holds Rust to every row
  and to Kotlin's bytes for records it builds itself, including the retired `establishedVolume`/
  `recentInjury` forms. One row Kotlin rejects only through `valid` (an anchor VDOT that no longer
  matches its race) is asserted canonical in form.
- **Record floats refuse to encode when non-finite (review A8).** `serde_json` writes NaN and the
  infinities as `null`, which a required field can never read back; kotlinx throws. A shared
  `finite` module (`value`, `option`, `seq`, `map`, `option_map`) is now the `serialize_with` of every
  `f64` in the stored records and the DTOs, so an encode fails instead.

## 2026-12-22 — Write-path parity (review batch 2)

- **Violations list their workouts in Kotlin's order.** `MoveViolation.workout_ids`/`targets` and
  `FindingDetail.workouts` are `IndexSet`/`IndexMap`, kept in first-named order as Kotlin's
  `setOf`/`mutableMapOf` are; they were `BTreeSet`/`BTreeMap`. The write-path corpus caught a
  back-to-back pair listed as `16,17` where Kotlin lists the moved session first (`17,16`, 8 rows);
  and a delete stores a finding for its detail's *first* workout, which a sorted map made the lowest
  id instead.
- **Write-path differential parity lives in the app crate** (`crates/app/tests/write_path_parity.rs`),
  as the realign input needs the app's record mappings; it shares the plan corpus's request codec
  through `crates/domain/tests/support/codec.rs`.
- **Two test fixtures now default as Kotlin's do.** `plan_fixtures::athlete_request` and
  `post_race_request` passed no fitness anchor (and `post_race_request` no current volume), where
  Kotlin's `athleteRequest`/`postRaceRequest` leave `FIVE_K_ANCHOR` and `GENEROUS_CEILING` at their
  defaults; the validator blocked every plan they built. Found by the RealignerTest and
  PlanVerifierTest ports; fixture-only, no domain source changed.
- **The test-only generator switches are thread-local.** `run_spike_guard::set_generating` and
  `progression_rule::set_rise_capping` (Kotlin `internal var`s only tests set) were process-wide
  atomics, so a mirrored RunSpikeExamplesTest that builds the guard-off plan would have changed other
  tests' plans under cargo's parallel runner. Thread-local, they mirror both Kotlin tests whole, with no
  `#[ignore]`.
- **Mirrored Kotlin suites live in `crates/domain/src/kotlin_suites/`**, one `#[cfg(test)]` module
  per Kotlin test class, so a suite's count reads off one file and the fixtures stay crate-private.

## 2026-12-22 — Migration review fixes for the Svelte UI

- **A holder-shaped, all-async `Services` boundary.** Every call is a Promise and state is pushed as
  Kotlin-shaped holder state (`DashboardState`, `CalendarState`, `GeneratorState`, `SuggestionsState`,
  `RealignState`, `TimeOffState`), so wiring Tauri `invoke` needs no screen rewrites. Screens show
  loading and error states for reads and checks. Holder state is kept per athlete in the service, above
  the tab switch, as Kotlin's `ConnectedShell` scopes its holders.
- **No domain logic in screens.** Validation, week counts, season phases, suggestion grouping, Fitness
  zones and percent, calendar done/missed and week volumes, Dashboard aggregates, the replace review and
  readiness moved behind the boundary (`services/projections.ts`, `services/generator.ts`). The deleted
  TypeScript readiness rule is replaced by a fixture snapshot, since `WellnessReadiness` is ported to Rust.
- **The clock is service state.** `AppState.today` stands in for Kotlin's `AthleteClock`; components read it
  through a Svelte context (`clock.ts`).
- **Realign by proposal.** The card previews with `previewRealign` and applies the proposal's token, so
  what is written is exactly what was shown. It mounts only for a Realign suggestion or the header button,
  as Kotlin's `SuggestionsScreen` does, and rebuilds only when the plan or race date changes.
- **Native touch scrolling on the phone agenda.** Chips keep `touch-action: auto`; a non-passive window
  `touchmove` listener calls `preventDefault` only after the 350 ms hold has lifted a workout.
- **Loose workout moves only warn**, with Kotlin's `LOOSE_WARNINGS_NOTE`; plan workouts still need an
  accepted deviation.
- **Kotlin's web page policy.** `default-src 'none'` with Kotlin's directives and `no-referrer`.
  `frame-ancestors` can't be set from a meta tag, so the frame refusal stays the web's clickjacking defence;
  the desktop CSP keeps `frame-ancestors 'none'`. Vite's `assetsInlineLimit: 0` keeps fonts as files, since
  `font-src 'self'` refuses `data:` URLs. Playwright fails any test that reports a CSP violation.
- **Short (landscape phone) layout.** Below 480 px tall in landscape, a 64 px icon rail replaces the tab
  bar, as Kotlin's short window class does; Settings is reached through the athlete switcher.
- **Desktop window minimum** of 640 × 600, and ⌘/ toggles the shortcut list as Kotlin's `Shortcuts` does.

## 2026-12-23 — Slice 00 F1: the native intervals.icu transport

The first vertical slice ([`slices/00-foundation.md`](slices/00-foundation.md) F1): a target-gated
async `Transport` and the native `Platform` in `crates/data`, behind the `native-transport`
feature. Decisions, in the order they were made:

- **reqwest over `ureq`**, per the slice brief: `ureq`'s smaller blocking API is viable with a
  bounded worker pool, but cancellation and many concurrent holder reads would contend for blocking
  threads; reqwest fits native async Tauri and preserves per-attempt cancellation. reqwest 0.13 and
  tokio were already pinned in the workspace lock via Tauri, but their TLS features were not
  enabled, so the feature pull added the rustls stack to `Cargo.lock` (committed with the slice).
- **reqwest 0.13's `rustls` feature is its "rustls with system trust roots"**: there is no
  `rustls-tls-native-roots` feature name in 0.13; `rustls` bundles `rustls-platform-verifier`
  (system roots) with the aws-lc-rs crypto provider, giving normal certificate and hostname
  verification with no insecure fallback. `default-features = false` keeps the proxy and HTTP/2
  extras out; intervals.icu works over HTTP/1.1.
- **The deadlines are new bounds, not Ktor parity constants**: 10 s connect, 15 s idle-body/read
  and a 30 s per-attempt total — reqwest connect/read timeouts plus a `tokio::time::timeout` around
  the whole attempt, so response consumption is bounded by the same total. An expired deadline is a
  typed `TransportFailure` ("Timeout"); a cancelled or dropped future is the caller's concern
  (slice 00 F3) and is never proof that a mutation did not land.
- **The transport sends the request exactly once**: it appends the ordered query pairs with the
  crate's `oauth_encode` (form encoding, space as `+`) after the client's already-encoded path,
  sets the content type from the `TransportBody` variant, passes headers and body through, and
  returns the status and body — an HTTP error status is an `Ok(response)` for the client's retry
  policy, never a transport failure. `Policy::none()` disables redirect following and the transport
  adds no HTTP-library retries; `intervals_client.rs` keeps the five-attempt/status/backoff policy.
  The query encoder is re-verified against live intervals.icu when F3/F4 enable real routes.
- **Errors are sanitised**: a typed cause (`Timeout`/`Connection`/`Request`/`Io`) with UI-safe
  wording; the raw reqwest error (which can carry the URL, headers or body) is never surfaced.
- **The body is cloned into an owned `String`**: reqwest's `Body` from a borrowed `&str` must
  outlive the call, and these payloads are small.
- **`NativePlatform` mirrors Kotlin's desktop actual** (`TransportPlatform.desktop.kt`):
  `AppInfo::USER_AGENT` and `replay_uncertain_writes() == true`. The test-only `DesktopPlatform` in
  `intervals_client.rs` stays; the Wasm platform (F4) sends no User-Agent and never replays.
- **The golden tests use a hand-rolled loopback HTTP/1.1 server** (std `TcpListener`, one request
  per connection, synthetic credentials only) — test infrastructure, not the F5 fake upstream.
  They run under `#[tokio::test]` because reqwest futures need a real runtime; the hand-rolled
  `block_on` in `intervals_client.rs` only drives immediately-ready fakes. A private
  `with_timeouts` constructor lets the deadline test compose short bounds; it is a test-composition
  seam, not an IPC setting.
- **Compression (gzip/deflate/brotli) is skipped**: intervals.icu's JSON responses are small and
  uncompressed; revisit if a large payload ever matters.
- **The Wasm gate is unchanged**: the dependencies live under
  `[target.'cfg(not(target_arch = "wasm32"))']` and the module is gated on both the feature and
  `not(target_arch = "wasm32")`, so the feature is a no-op on Wasm and the existing
  `wasm32-unknown-unknown` checks are unaffected.
- **Test mirroring:** 9 new golden tests (loopback wire encoding, content types, auth, redaction,
  deadline, redirects, status pass-through, network failure), all passing; the data crate holds 125
  unit tests with the feature (116 without) + 7 integration.

## 2026-12-23 — Slice 11 K1: Kotlin-compat cleanup — the stored state

The first batch of slice 11 ([`slices/11-kotlin-compat-cleanup.md`](slices/11-kotlin-compat-cleanup.md)):
the stored-record layer stops mirroring the Kotlin app's strict JSON codec. This supersedes the
2026-12-15 "strict record formats (review A1)" and "RetiredBasisFields" entries above, which are kept
as dated records. Decisions, in the order they were made:

- **A versioned `StoredState` envelope replaces the record-format codec.** Everything the app
  persists is one `StoredState<T>` with a `schemaVersion` (now `1`) and an ordered `MIGRATIONS`
  table — empty for v1, the first schema this app writes, so there is nothing to migrate from. A
  file from a newer build is refused (`StoreError::NewerSchema`), so an older build never writes
  over state it cannot read. `load` does not run `validate` (the caller composes them), and
  `load_with(text, migrations)` is the seam a test supplies its own migration table through to prove
  the hook runs.
- **`deny_unknown_fields` is on the envelope only.** Unknown *nested* fields (the retired basis
  fields, say) are still decode-ignored per serde's default, so a record holding them loads as
  before; only unknown *top-level* fields are refused, so a state from a different build is never
  read as this one's.
- **Strict encoding is stripped.** `preference_records` loses `skip_serializing_if`, `lenient_*`,
  `STRICT`, `StrictGuard`, `encode_strict`, `encode_plain`, the manual `Deserialize for PlanRecord`
  and `transform_stored`: every field is always written, and the derived decoder refuses malformed
  input instead of silently dropping entries. A record that does not decode — including one whose
  nested safety entries are malformed — is `Corrupt`, never silently repaired.
- **Five lenient-reading tests flip (C8).** The tests that asserted a malformed moved event, moved
  workout, accepted deviation, deletion or rule target was "left out and the rest of the file loads"
  now assert the whole record is refused. The `assert_contains_all` helper recurses into equal-length
  arrays, so a saved record that writes a field the legacy one left out (a `null` the new policy
  always writes) still counts as containing every field the legacy one had.
- **`encode(pretty)` refuses a non-finite float** with `StoreError::Encode`, as the stored records
  always have (`crate::finite`). Finite floats are an encode-side guarantee, not a `validate` check:
  JSON holds none, and the encoder refuses them.
- **`validate`'s messages are reworded** from "Browser …" to "stored …"; every check is ported
  one-for-one from the browser codec (owner match and non-blank, athlete identity, away-period id
  presence/distinctness and date order, race-result and injury-report dates, plan key == folder id /
  owner / athlete, moved-event athlete, moved-workout / deviation / stretch / run-cap /
  realigned-layoff / goal-layoff dates, deleted-workout state in `deletion_state::ALL`). The
  away-period checks stay until K2 removes the Away path, and `encode` does not apply
  `with_away_period_ids` (K2).
- **The golden is `crates/data/tests/fixtures/stored_state/v1.json`** (compact, no trailing
  newline): a synthetic, fully representative state that round-trips byte-for-byte through `load` +
  `encode(false)`, with the pretty re-encode parsing to an equal state. Eight integration tests cover
  the golden round trip, the test-only v0→v1 hook, newer-schema refusal, corrupt input, a malformed
  nested entry, every semantic check, and the non-finite float.
- **Deleted:** `record_formats.rs`, `json_config.rs`, `retired_basis_fields.rs`, their integration
  test and the `record-formats.tsv` fixture, and `RecordFormatExporter.kt`; `ParityFixtureExporter.kt`
  no longer calls the record-format exporter. Regenerating the corpus is a no-op except for the
  removed fixture (the oracle `src/` is unchanged). The `plan_details` legacy codec had no app or
  domain callers, so losing its only consumer is safe.
- **Test counts:** workspace 1,121 → 1,118 (data unit 116 → 112; −7 `record_formats`, −3
  `retired_basis`, −1 `json_config`, +8 `stored_state`). The parity suites (`plan_parity`,
  `rule_parity`, `write_path_parity`, `decimal_oracle`) pass unchanged.

## 2026-12-23 — Slice 11 K4: Kotlin-compat cleanup — typed write reservations

The reservation batch of slice 11 ([`slices/11-kotlin-compat-cleanup.md`](slices/11-kotlin-compat-cleanup.md),
C13): the write reservations stop being `kind:JSON-parts` strings that every reader re-parses and
become one typed data model with one conflict implementation. This replaces the string encoding
described in the 2026-12-22 "Review fixes (batch 44)" entry's `WriteReservations` bullet above; the
fail-closed reading it describes is kept, and that entry stays as a dated record. Decisions, in the
order they were made:

- **The shared data types live in `runningcoach-data` (`reservation.rs`).** `enum Resource` names
  every kind Kotlin's `WriteReservations` object and `PreferenceResources` object built — the three
  local partitions (`AthletePrefs`, `PlanPrefs`, `DisplayPrefs`), the eight remote kinds (`Event`,
  `LinkedEvent`, `EventIntent`, `Folder`, `Workout`, `Plan`, `Threshold`, `AvailabilitySpan`) and
  the `Exclusive` wildcard — plus a `ResourceSet` for the scoped reads and writes. There is
  deliberately no dependency from `runningcoach-data` to `runningcoach-app`.
- **The persisted form is the serde representation.** `deny_unknown_fields` is on the enum, so an
  unknown *variant* or an unknown *field* fails to decode rather than being dropped or read as "no
  conflict"; the caller fails closed. The old Kotlin `kind:JSON-parts` string is not this build's
  form either, so a stray one is corrupt the same way.
- **The one conflict implementation stays in `runningcoach-app` (`write_reservations::conflicts`).**
  The matrix is unchanged: `*` and identity, the `(athlete, event)` match, the same-athlete span
  overlap, the `(owner, folder)` scope with `WHOLE_FOLDER` (`Folder`/`Plan`) covering everything in
  it, and the workout match. `conflicts` is total over typed resources; `conflicts_or_fail_closed`
  and `validate` read the persisted form and treat an unreadable reservation as conflicting with
  everything, so a corrupt stored write blocks overlapping work.
- **The scoped seam has no unscoped fallback.** `PreferencesAccess::{load_scoped, update_scoped}`
  are now required methods taking `&ResourceSet`; the default that fell back to `load`/`update` is
  gone, and `PreferenceResources` returns typed `Resource`s. A scoped call always reaches a scoped
  implementation and can never silently become a whole-state read or write.
- **The conflict oracle is exported to Wasm** (`reservations_conflict` in `crates/wasm-core`) for
  the IDB transaction (slice 00 F6b): it takes two `Resource`s in their persisted (serde) form and
  returns the overlap. An argument that cannot be decoded is an `Err`, which the caller must treat
  as a conflict — the fail-closed reading, across the bridge.
- **The availability span carries `chrono::NaiveDate`** (Kotlin's `LocalDate`), with the workspace
  chrono's `serde` feature so it round-trips as a canonical `YYYY-MM-DD` string; the constructors
  keep Kotlin's `require`s as `assert!`s (positive ids, not-blank parts, span order).
- **Test counts:** workspace 1,118 → 1,122 (data unit 112 → 115: +3 `reservation`; app 60 → 61: +1
  local/remote overlap). The Wasm bridge gains 2 `wasm-pack` tests (typed conflict, fail-closed on
  an unreadable reservation), 2 → 4. The parity suites (`plan_parity`, `rule_parity`,
  `write_path_parity`, `decimal_oracle`) pass unchanged and fixture regeneration is a no-op.

## 2026-12-23 — Slice 00 F2: the keyring-backed `SecretStore`

The credential-port piece of slice 00
([`slices/00-foundation.md`](slices/00-foundation.md) F2): the OS secret store. `credentials.rs`
already carried the `SecretStore` seam, `Secret`, `SecretStoreException` and the account constants
(ported from `Credentials.kt`); this adds the one implementation that talks to the OS —
`secret_store.rs`, mirroring `main/data/SecretStore.kt` — behind a new native-only `secret-store`
feature. Decisions, in the order they were made:

- **The module lives in `runningcoach-data` behind `secret-store`,** the same shape as F1's
  `native-transport`: native-only, off by default, doubly gated (feature + `not(target_arch =
  "wasm32")`), so the keyring dependency never reaches the Wasm build. The desktop backend turns the
  feature on when it wires the store into a command (a later slice); this batch owns the store, not
  the executor.
- **The keychain service is the Tauri bundle identifier `com.cloudydino.runningcoach`,** not Kotlin's
  `RunningCoach`, so the two apps never share or overwrite entries (slice 00: "a new keychain
  service equal to the Tauri bundle identifier"). The accounts stay the existing named constants
  `intervals-api-key` / `intervals-oauth-token`, and no Kotlin keychain entry is imported.
- **keyring is pinned to the 3.x line (`3.6`, resolved 3.6.3),** declared once per platform with
  exactly one real backend — `apple-native` on macOS/iOS, `windows-native` on Windows, the
  synchronous Secret Service with `crypto-rust` on Linux/FreeBSD/OpenBSD. keyring has no default
  features and uses an in-memory mock store whenever no backend feature applies to the target, so
  the per-platform single-backend declaration is what keeps the mock from ever being the fallback.
  **Future upgrade — the 4.x line is a different, store-based API** (the `keyring` crate became a
  facade over `keyring-core` plus per-platform store crates), so moving off 3.x is a deliberate
  re-port, not a version bump; track it as a follow-up slice. The 3.x maintenance risk is low
  because keyring is thin FFI glue over the OS vendors' own keychain APIs, and the spec names the
  3.x feature set explicitly. Adding the dependency re-resolved `Cargo.lock`: it grew keyring's tree
  and bumped the Windows-only `windows-targets`/`windows_*` crates a minor version (keyring's
  `windows-native` shares that ecosystem); cargo resolved it without error, the whole suite — including
  F1's `native-transport` goldens — passes, and the F7 Windows smoke will confirm on a real runner.
- **A missing entry is classified by keyring's typed `Error::NoEntry`,** not by matching the
  backend's message text: java-keyring threw one `PasswordAccessException` for both a missing entry
  and a denied access, so Kotlin's `isMissingEntry` matched five message regexes; keyring's error
  enum names the case directly. `read` gives `Ok(None)` and `delete` is a no-op for a missing entry;
  denied, locked, unavailable and ambiguous entries are `SecretStoreException`s.
- **The error message never contains the secret and the cause is dropped.** keyring's `BadEncoding`
  (stored bytes) and `Ambiguous` (matching credentials) variants expose secret material through
  their `Debug`, so chaining the cause could put a secret into a log or an IPC result. The Kotlin
  oracle chains its cause safely only because its platform exception never carries the secret; that
  guarantee does not transfer to keyring's error type.
- **Operations are serialized** against one store with a mutex: the OS secret stores (especially the
  dbus-based Secret Service) are not reliable under concurrent access from several threads (keyring's
  own caveat, and the F2 brief's "serialize same-store operations"). The mutex payload is unit, so a
  poisoned lock is recovered rather than failed. Synchronous keyring I/O is the caller's to bound
  (run it on a blocking task); the "bounded blocking I/O" and IPC wiring are consumer-side and land
  with the slice that adds the Tauri commands.
- **Test counts:** data unit 115 → 119 with the feature on (+4 `secret_store`: the OS-store naming,
  the service is the bundle identifier, only `NoEntry` is a normal result, and the redacted error
  names no secret). The workspace stays 1,122 by default because `secret-store` is off by default;
  with the feature on the data crate is 119 unit + 8 integration. The parity suites pass unchanged
  and fixture regeneration is a no-op.

## 2026-12-23 — Slice 00 F6a: browser store commissioning and pending inspection

The F6a browser foundation adds the versioned owner store, the multi-tab lock, scoped preference
CAS and the read-only journal surface. It deliberately stops before every journal mutation, recovery
and network-write behavior; `pending` is available to the sign-in clear flow now, while F6b owns
`begin`/`advance`/`expand`/`finish`/`with_pending`.

- **The owner database is `rc.owner.<ownerId>`, schema version 1.** It has separate `meta`, `state`
  and `intents` IndexedDB stores. `meta` contains the commissioned marker, revision and the
  `unverifiedStart` history plus its typed attestation. `state` contains the compact K1
  `StoredState<AppPreferences>` string. Every read decodes through `StoredState::load` and calls
  `validate(owner)` in Rust; JavaScript never validates, parses or re-encodes a stored record.
- **Status is a pure, shared precedence decision.** A valid commissioned state is `Ready`, even if
  a probe or marker also reports a trace. Otherwise a DB trace, marker, unavailable/corrupt/newer
  storage or positive probe is `LostOrUnreadable`; only a missing DB, missing marker and all-negative
  probes are `Uninitialized`. Status treats marker/probe/storage failure as a lost trace rather
  than returning success-shaped absence.
- **Commissioning is the only creator.** `commission` first acquires
  `rc:owner-library:<ownerId>`, verifies all enabled operations have registered probes, re-runs
  each probe and refuses a positive result. It requires the typed `StartNewSafetyHistory`
  attestation, then writes `rc.owner-seen.<ownerId>` before deleting/recreating the database.
  A blocked or failed DB commit therefore leaves the marker behind and fails closed on the next
  status read. A ready database cannot be recommissioned or erased.
- **`PreferencesAccess` remains scoped-only.** F2 removed unscoped methods from the trait;
  `BrowserOwnerStore` implements only `load_scoped`/`update_scoped` with boxed, target-aware
  futures and shared transforms. Scoped reads reject overlapping pending resources; scoped writes
  take the owner and typed-athlete locks, revalidate K1 state, verify the transform changed only
  declared partitions, perform all reads/conflict checks/revision comparison/write in one
  readwrite transaction and commit only on `transaction.oncomplete`. An unrelated stale save is
  rebased and transformed again; movement of a reserved partition is a refusal.
- **Pending intent types are Rust-owned.** `PendingIntent` is version 1 with typed `ResourceSet`
  and a versioned `details` object. Duplicate encoded resources, unknown fields/variants, blank
  identities, unsupported schemas, overlapping resources within an intent and overlapping stored
  intents fail closed. `pending(scope)` returns only typed overlap with the requested scope.
- **Web Locks are fail-closed and non-waiting.** Stable sorted lock names are acquired with
  `ifAvailable`; a missing manager or held lock executes no critical section. The implementation
  keeps the JS lock callback pending while a Rust `LockLease` owns it, so cancellation and dropped
  futures release every acquired lock. One immediate microtask retry handles the browser releasing
  a just-returned lease; a genuinely held lock still returns busy.
- **Real-browser evidence, not a JS fake:** the `browser-tests` feature runs 7 F6a Wasm cases in
  headless Chrome alongside the 4 existing Wasm exports (11 total). They cover cross-frame lock
  exclusion/release, marker-before-blocked-reset ordering, probe/missing-probe refusal, durable
  scoped reload, typed pending filtering, independent scoped updates and exact IDB CAS plus
  corrupt/newer metadata. The regular Node Wasm suite remains 4 cases because browser primitives
  are intentionally not mocked there.
- **Tests:** data is 115 → 122 unit (`CommissioningRegistry`, status precedence, pending intent and
  duplicate resources); workspace is 1,122 → 1,129 by default. The browser feature adds 7 F6a
  cases. No TypeScript, Svelte, Tauri, desktop storage or Kotlin oracle source changed.

The F6a test baseline composes with F2's 13 native/feature tests: the merged workspace is 1,142
passing with 1 ignored cross-process helper, and the desktop feature enables 135 data unit tests
before any separate native-transport tests.

## 2026-12-23 — Slice 00 F2: versioned desktop and browser stores

The remainder of slice 00 ([`slices/00-foundation.md`](slices/00-foundation.md) F2) completes the
two platform stores around the landed keyring backend. Decisions:

- **`state.json` is resolved only in Rust.** `PreferencesStore::from_app_config_dir` receives
  Tauri's `app.path().app_config_dir()` and appends `state.json`; no path enters from IPC. The file
  uses K1's `StoredState<AppPreferences>` envelope, current schema v1 and its registered
  `MIGRATIONS`. Missing state reads as defaults without creating `state.json`; a lower version is
  migrated and atomically rewritten; corrupt and newer state are typed errors and the original bytes
  remain untouched.
- **Every native read/modify/replace has two serialization layers.** One `Mutex` serializes store
  instances' work in the process and an adjacent `state.json.lock` held through the operation
  serializes independent instances and processes. File and keyring operations run through Tokio's
  bounded blocking pool. The 0600 lock and state temporary file stay private on Unix.
- **Replacement is same-directory and durable.** A unique private temporary file is flushed and
  `fsync`ed, then atomically persisted over the target; the containing directory is synced on Unix,
  and the temporary file is removed after failure. A failed save never truncates the old target.
  `fs2` supplies the advisory file lock; `tempfile` supplies safe same-directory creation.
- **The write-capable trait is scoped-only.** `PreferencesAccess` exposes only
  `load_scoped`/`update_scoped` with K4's typed `ResourceSet`. `PreferencesStartupSnapshot` is a
  separate read-only whole-state seam, and `AccountPreferencesAccess` is the narrow account-metadata
  seam. `Arc<SharedFn>` keeps transforms target-aware: `Send + Sync` on native, local on Wasm.
- **Credential composition is explicit.** `DesktopCredentialPorts` holds one
  `DesktopPreferencesAccess` plus the bounded `DesktopSecretStore` adapter around `KeyringSecretStore`.
  Account ids, names and sign-in kind can update the state, but no record can hold a secret; secrets
  stay in the OS store. The desktop shell manages these ports without adding commands.
- **Web account persistence uses three new keys only.** `rc.account` is one v1 record containing
  `{schemaVersion, ownerId, coachedIds, names, oauth, secret?, pending?}`; `rc.remember` is the
  opt-in flag and `rc.display` is one v1 display object. A tab with its own record never merges it
  with local storage. A staged secret has no owner and stays in session storage; only account commit
  binds it to the verified owner. Unknown or corrupt account data reads signed out and is replaced
  on a successful sign-in.
- **Storage failures remain visible.** Reads and writes wrap browser denial in one redacted
  `BrowserStorageError`. Multi-key account changes snapshot both areas and roll back completed
  writes before reporting failure; a rollback failure is also explicit. Remember-off removes the
  persistent copy without disconnecting the tab, logout preserves tab prefill while remembered
  data becomes coached names only, and display denial does not silently return defaults.
- **Same-origin residual risk is documented at the port boundary.** Browser storage remains
  JS-readable and therefore weaker than the native OS secret store; no old Kotlin key is read.
  The existing HTTPS, no-referrer, CSP and same-origin protections still apply, with the known
  shared-origin/XSS risk left for the release and security gates.
- **Verification:** 9 native store tests bring the desktop-feature data crate to 128 unit tests
  (plus the ignored child helper, invoked by the parent cross-process test); all workspace Rust
  targets total 1,135 passing and 1 ignored after the desktop dependency enables the landed secret
  store feature. The browser adapter adds 18 unit cases for 33 total; Svelte checks and both builds
  pass, and Playwright reports 100 passed/10 skipped. No commands, IndexedDB, locks, status,
  commissioning, or pending-intent behavior were added.

## 2026-12-23 — Slice 00 F5a: the native synthetic upstream and auth fixture

The F5a batch adds the single loopback fake and the shared test-profile contract described by
[`slices/00-foundation.md`](slices/00-foundation.md). Decisions:

- **`runningcoach-test-upstream` is a `publish = false` workspace crate with only a native
  dev-dependency edge from `runningcoach-data`.** Its public API is compiled out on `wasm32`, it
  has no production dependants, and neither Tauri nor the Wasm bridge enables it as a runtime
  feature. The workspace member is test infrastructure only, which keeps `cargo test --workspace`
  authoritative without allowing an app build to import it.
- **One `FakeIntervalsUpstream` owns all F5a state.** Direct tests and the loopback HTTP adapter
  share the same mutex-protected state and request log. Per-server state is isolated, all
  credentials/athletes/dates are synthetic, and the adapter binds only `127.0.0.1`; it performs no
  outbound I/O.
- **The seed preserves the oracle's owner/coached/private/stranger policy and applied plan.**
  Profile responses carry the literal independent `WireFields` names and the synthetic echoed key,
  so `IntervalsClient` proves it strips the key before decoding. Training-plan GET/PUT and the
  synthetic folder/workout seed are present; activities, wellness, calendar, library endpoints and
  faults stay for F5b.
- **The authorize/approve HTTP wrapper is new F5a infrastructure around the Kotlin grant model.**
  GET `/oauth/authorize` validates the S256 request and serves a test-only approval form; POST
  `/oauth/approve` is one-use and returns the callback `Location` with `code` and `state`. The
  wrapper has a restrictive CSP and loopback-only CORS allowance. Production authorize URL and
  callback configuration are not exposed or overridden.
- **Exchange now validates RFC 7636 S256 exactly, per the F5a brief rather than the Kotlin fake's
  exact-verifier shortcut.** The grant is removed before validation, so a bad verifier consumes
  it; a successful exchange creates only an OAuth Bearer credential. Token exchange sends no
  Authorization header, and revoke removes the exact credential. The real `oauth_pkce` helper and
  `IntervalsClient` are used by integration tests rather than reimplementing client behavior.
- **`TestProfile` is test-support-only and contains exactly the shared composition fields:**
  `config_dir`, `keychain_service`, `fake_base_url`, and a fixed `clock`. Its service name is a
  distinct synthetic test value, while the default clock/date match `SyntheticIntervals`
  (`2026-12-07`). Future slices consume the type through test composition only.
- **Tests:** 9 support-crate tests cover auth, CORS, wire fields, plan application, authorize/approve,
  S256 consumption, revoke and the profile clock; 3 data integration tests drive the real
  `IntervalsClient` and F1 `NativeTransport` over loopback HTTP. The documented workspace total is
  1,122 → 1,131 by default and 1,143 with F1's native transport enabled.

## 2026-12-23 — Slice 04 A: pure Calendar read projections

The independent Calendar read batch ports `CalendarMonth.kt` and the pure agenda portion of
`CalendarAgenda.kt` into `crates/app`, leaving holders, adapters, Svelte and every write path to later
batches. Decisions:

- **`MonthInput` is an in-memory normalized-read contract.** `build_month` deduplicates events by
  ID, keeps only events overlapping the widened pairing window, caps activities at athlete-local
  `today`, and emits `MonthReadWindows` plus `Vec<CalendarWeek>`. The wider window is seven days either
  side of the Monday–Sunday visible grid; the older-span window starts 365 days before the visible
  grid and ends the day before the widened start. This batch has no I/O and accepts no device-local
  Away collection; upstream `SICK`/`INJURED`/`HOLIDAY` events become spans through the existing
  domain `EventSpans`.
- **Shared projections stay domain-shaped.** `entries(events, activities, matched_workouts,
  context)` is the producer 02 A consumes. `DayEntry` carries the original `CalendarEvent`,
  `PlanWorkout` and `RunActivity`, status, zone, race flag, metre/second figures, de-emphasis and
  applied/not-applied origin. Week figures derive from the same projected planned entries, while
  `done_distance_m` counts every run-typed activity on the grid days. `CalendarWeek` day order and
  `CalendarAgenda` row order are stable input-order projections.
- **Selection keys are tagged and opaque across JS.** `SelectionKey` emits `event:<id>`,
  `activity:<id>`, `workout:<id>:<YYYY-MM-DD>` for not-applied preview workouts, and `span:<id>`.
  `CalendarSelection` is the chip-or-span envelope; `reproject` matches those stable upstream
  identities and returns the rebuilt object, retaining the previous object only when no match exists.
  The later adapter may round-trip `opaque()` strings but must not parse caller metadata to recover a
  writable ID.
- **`CalendarRevision` is carried, never advanced by the projector.** Its four values are
  `selection_epoch`, `month_request`, `folder_request` and `source_revision`. A holder commits a
  revision only after its scoped read snapshot is complete; 05 uses the committed `source_revision`
  as the stale-write input. A→B→A and month/folder response races remain request-revision checks in
  the later holder, not identity collisions in `SelectionKey`.
- **The Kotlin differential fixture is authoritative for order and numbers.** Calendar read
  regeneration is isolated from the implementation worktree, runs exactly one exporter test at
  `38fc347a`, and emits raw `f64` bits plus stable text/identity rows. Thirteen pure Rust tests and the
  three-test `calendar_read_parity` target cover the shared projection; fixture regeneration is
  deterministic on a second run.


## 2026-12-23 — Slice 00 F7: decouple merge checks from macOS runner capacity

- **Merge-blocking Rust and parity work runs on Ubuntu.** Runs 51451964498 (twice) and 51208366198
  were cancelled after GitHub could not acquire `macos-latest` within 15 minutes; the one acquired
  run, 51444174268, completed the `rust` job in 28 minutes. Moving format, clippy, the workspace
  suite, the `wasm32-unknown-unknown` check and Kotlin fixture staleness check off the macOS queue
  removes the scarce runner from the critical path. The Ubuntu job installs Tauri's Linux native
  dependencies before compiling the desktop crate and keeps the pinned Node, Java, Gradle, Rust,
  wasm-pack and cache inputs.
- **The packaged macOS app is checked only on pushes, with a 45-minute timeout.** Pull requests keep
  the complete merge gate on Ubuntu; successful pushes to `main` or `tauri-migration` still get
  Tauri packaging evidence. This is a non-blocking-before-merge policy rather than pretending a
  macOS bundle is verified when the hosted runner is unavailable. Manual workflow dispatches do
  not request the scarce bundle by default; the command remains directly reproducible on a Mac.

## 2026-12-23 — Slice 11 K2: storage-only cleanup (C9–C11)

- **C9 leaves calendar events as the only persisted Away source.** The runtime local-Away
  record/UUID mapping path is removed, including its stable-id MD5 implementation. Slice 05 writes
  Away spans as calendar events, and slice 07 provides no local Away holder, so this K2 batch does
  not port another adapter. Tests that need Away behaviour now pass `CalendarSpan`s directly; their
  behavioural outputs, including a LIMITED span's seconds cap, are unchanged.
- **C9 also removes persisted device-local injury reports.** Slice 07 has no holder for them.
  Domain `InjuryReport` values and calendar-derived injury reports remain, and the old calendar
  marker interpretation remains solely for slice 05/C15; K2 does not change C15 or the tag codec.
- **C10 makes exactly four wire fields required:** `PlanRecord`'s and
  `SharedPlanDetailsBaseline`'s `volumeCeilingMetersConfigured` and
  `volumeCeilingSecondsConfigured`. Their presence distinguishes an explicit clear from an
  unspecified shared setting, so a missing boolean must fail decode. `fitness_anchor` remains
  `Option` because older and external plans legitimately have none; `guard_held_weeks` remains a
  concrete `Vec<i32>` with an empty default because the current domain always represents the set
  (including the empty set), and absence carries no separate product meaning.
- **C11 makes every persisted date a `chrono::NaiveDate`.** This applies to manual races, plan
  dates, run-cap keys, moved dates, history starts, anchors, deviations and targets, deletions,
  ranges and stretches, layoff goals, and retained run volumes. Serde still emits the same canonical
  ISO `YYYY-MM-DD` wire strings, and external API DTO dates remain strings. Mappings copy dates
  rather than parse or format them.
- **Date syntax is now a load-time invariant.** A malformed persisted date fails serde and becomes
  `StoreError::Corrupt`; `StoredState::validate` keeps only semantic checks, notably `first <= last`.
  The hand-written stored-date parser and its Kotlin/parser tests are removed.

## 2026-12-23 — Slice 00 F7: installed runner and measured sweeps

- **macOS uses accessibility automation for the installed-app smoke, not WebDriver.** Tauri
  WebDriver (`tauri-driver`) supports Windows and Linux, not macOS/WKWebView, so there is no
  successful WebDriver path to provision for a macOS job. The fallback runner builds the actual
  `.app`, launches it, waits for the first Dashboard heading in the System Events accessibility
  tree, checks the installed binary for test/automation hooks and quits it. This is the single
  installed-app runner macOS slot for future 01/10 journeys; it does not add a production IPC,
  transport override, fixture selector or automation plugin. Its current coverage is deliberately
  one visible element, not a complete installed journey.
- **CI placement is push-only macOS plus merge-time Linux.** The macOS `.app` build and accessibility
  smoke run in the push-only `macos-bundle` job; Rust, Wasm and Playwright gates remain on Ubuntu.
  Windows/Linux `tauri-driver` journeys and the native keyring/file smoke stay TODO until the 00
  fake profile and those runners are provisioned. F5/F6 lock/IDB fault suites stay TODO hooks rather
  than passing placeholder steps. F5/F6 do not need to add another runner or fake.
- **The current domain optimization profile stays at opt level 2.** The 27
  `plan_generator_properties_test` tests all passed with identical assertions at package-only
  opt level 3, but it did not improve execution. On the same Apple Silicon host, test / wall times
  were 324.32 / 366.54 s cold and 351.82 / 352.01 s warm at level 2, versus 372.97 / 422.28 s cold
  and 370.24 / 510.95 s warm at level 3. The level-3 warm wall time includes observed host contention;
  it is still not evidence for a profile change. No case was shortened, disabled or duplicated.
- **The complete heavy sweep is partitioned, not weakened.** A pinned `cargo-nextest` 0.9.154 job
  uses four hash partitions over the same 27-test selector, with per-test slow/termination timing
  in the `ci` profile. This reduces the wall-time impact of four >60 s cases while preserving every
  assertion and the unchanged workspace and doctest runs. The optimized override remains an
  experiment, not repository configuration.

## 2026-12-23 — Slice 00 F3: session core and athlete-local time

- **`chrono-tz` 0.10.4 is the IANA clock dependency.** It is pinned in `Cargo.lock` with its
  compiled timezone data, so `athlete_clock` neither consults operating-system timezone files nor
  depends on JavaScript `Intl` data. `athlete_date_at` accepts a zone and one instant;
  `athlete_date_at_or_fallback` receives the device date resolved for that same instant, rather
  than deriving a fixed offset from the current date. Missing, blank, fixed-offset and unknown
  names are refused by the athlete-zone path; display dates may fall back, while a strict
  `SessionPolicy` returns the stable zone-required error.
- **Selection is pullable Rust state plus a bounded transition stream.** `AthleteSelection`
  retains the owner-first roster, monotonic epoch and a replay-one subscription with the same
  sixteen-transition overflow behavior Kotlin's `SharedFlow` uses. The async commit boundary is
  the immutable `(athleteId, epoch, connectionGeneration)` token, so A→B→A never aliases the
  original selection.
- **Reads expose explicit athlete identity.** `AthleteReads` has no hidden selected-athlete
  default for athlete-scoped I/O. Library folder/workout reads use the connected owner. Mapping
  or HTTP errors stay typed errors rather than becoming empty data. `AppSession` keeps the
  convenient selected-athlete facade that screens call, while lower-level consumers can pass the
  exact athlete from a captured token.
- **Session close is a two-phase, fail-open-to-rollback transition.** It first closes the write
  coordinator. An active permit makes that fail without closing the lifecycle, so the same
  session remains valid and may retry its transition. Success then invalidates the generation and
  drains every `SessionWork` guard; no post-close commit token is current. In-flight remote work
  cancellation remains cooperative and never proves that a write did not land.
- **`WriteAccess` is object-safe at the permit boundary.** `try_acquire` returns an owned RAII
  `WritePermit`; `run_or_busy` is a concrete convenience around it. The state watch replays the
  current in-flight set and finished count, then emits only actual acquire/finish transitions.
  Busy and closed attempts do not increment the finished counter. Distinct athletes can hold
  permits concurrently; one coordinator is owned by one session.
- **The F3 graph stops at typed slots.** `SessionGraph` owns the session, one event bus and one
  write coordinator. Its generic service slots are `None` until 02/03/05/06/07 register concrete
  types; there is no fake `AnalysisService`, writer or recovery implementation. Tauri/Wasm
  composition and every public IPC route remain F4.
- **Preference orchestration stays scoped.** `PreferencesServices` wraps only F2's
  scoped `load_scoped`/`update_scoped` trait. `PreferenceReadResources` builds typed
  `ResourceSet`s, including the fail-closed `Exclusive` reservation when a plan read lacks a
  validated owner. `OwnerProfile` is a separate connected-owner read and distinguishes a
  successfully absent field from a transport failure, preventing a coached athlete's opposite
  flag from affecting Dashboard or Plan.
- **F3 adds 35 app-crate unit tests.** The pre-F3 executable count was 72 unit + 5 integration;
  the landed app crate has 107 unit + 5 integration. The tests cover clock DST/invalid zones,
  roster validation and overflow/epoch behavior, explicit owner/selected read identity, scoped
  preference reads and patches, owner-profile status, event subscription order, per-athlete
  concurrency/cancellation/close, write-state watching and strict/fallback dates.
  Two additional `wasm-pack` cases execute the athlete clock in the Wasm runtime: DST conversion
  and invalid-zone refusal from bundled data, with no timezone service or network lookup.

## 2026-12-23 — Slice 00 F5b: full state, write accounting and fault scripts

- **F5a's one `FakeIntervalsUpstream` remains the owner.** F5b adds activities/intervals, raw
  wellness, overlapping calendar events, sport-setting writes, owner folders/workouts, deterministic
  IDs, linked plan materialization and partial PUT semantics to its mutex-protected state. There is
  no second in-memory fake or HTTP-only behavior: direct handlers and `LoopbackUpstream` share the
  same state, request log, scripts and options.
- **Caller-visible and landed outcomes are separate.** Every request is logged before scripts run.
  Exchanges retain the request, final status/body or failure, the stateful handler's served status,
  committed/landed state, completion and unknown write fields. `dropWrite` rolls back only its own
  mutation, while land-then-error/disconnect/HTML/unreadable faults preserve it. A successful OAuth
  approval is landed because it creates the one-use grant; approval, exchange and revoke therefore
  still produce three landed writes.
- **Fault composition mirrors the Kotlin chain.** Rules snapshot at request arrival, whole-match a
  route, count `matched`/`applied` and expose `applied_to`. `Faults` includes status and rate limits,
  transport failures, delay/pause/hang, landed failure variants, readable-body faults,
  rollback, external edits and response-only rewrites. Write overlap uses the athlete plus
  credential owner resource keys, and `edit` remains an external unlogged state change.
- **Raw upstream documents are not a typed-response codec.** Typed DTO optionals still omit JSON
  nulls, while raw wellness and folder extras retain explicit null values exactly. The fake records
  unknown field names independently, so stricter consumers can inspect fields rather than having the
  fake silently regenerate or repair a document.
- **Loopback connection handling is explicitly bounded and synchronous per accepted socket.**
  Accepted sockets are forced out of the listener's nonblocking mode, apply a five-second read and
  handler deadline, cancel against server shutdown, and join their tracked worker. Responses retain
  `Connection: close`; these details fix platform-dependent early `read()` failures exposed by
  stress runs. `start_with_options` / `start_with_state_and_options` expose only test composition.
- **The real-client boundary is covered, not mocked.** `IntervalsClient` plus `NativeTransport` has
  4 new integration cases (7 total) for every F5b endpoint group, stateful writes, duplicate
  read-back, retryable status/landed-loss/HTML/unreadable/disconnect/drop/external-edit failures and
  uncertain full-folder writes. The support crate has 35 tests (9 before F5b); its integration
  binary passed 200 parallel and 50 `--test-threads=1` runs with zero failures.

## 2026-12-23 — Slice 00 F4: browser transport and narrow platform adapters

- **The browser transport is a Rust `IntervalsClient` transport, not a second client.**
  `BrowserTransport` uses `web-sys` fetch once with CORS mode, omitted credentials, redirect
  refusal and no-referrer. Its `AbortController` starts before request construction and remains
  active through `Response::text`; one 30-second total timer therefore bounds both response arrival
  and body consumption. A status is always returned to `IntervalsClient`, while fetch
  `TypeError` is named `NetworkOrCors` because the browser does not reveal which cause occurred.
- **Authorization placement is fail-closed at the browser boundary.** Caller-supplied
  Authorization is accepted only on `/api/v1`; OAuth exchange remains a simple form POST to
  `/api/oauth/token` with no Authorization header, and revoke is the authenticated v1 DELETE.
  Forbidden browser-controlled headers are refused before fetch. `BrowserPlatform` exposes no
  User-Agent and disables uncertain-write replay.
- **CORS evidence is intentionally offline.** Node and headless-Chrome Wasm tests pin the fetch
  request policy, simple form shape, exposed HTTP status behavior and CORS/network ambiguity with
  synthetic loopback URLs. They do not make a live provider request. The earlier provider probe in
  the F4 plan remains descriptive evidence rather than proof of successful browser OAuth or
  authenticated writes.
- **The Tauri runtime is managed Rust state.** It composes F1 `NativeTransport`, F2
  `DesktopCredentialPorts` and one F3 `SessionGraph`/`AppEvents` graph when persisted identity is
  available. A failed transport/store/secret read is sanitized to an unavailable snapshot; no
  client URL, path, credential or identity is accepted over IPC.
- **The only F4 IPC intents are `session_snapshot` and `recover`.** The state event is scoped to
  `main` as `runningcoach:session-state`. The adapter installs event listening before taking the
  snapshot and accepts only increasing `(generation, revision)` pairs. The recovery route accepts
  no operation/resources; it resolves the exact pending ID through the journal, derives those
  fields from the stored intent, and dispatches to a registered operation handler. Missing
  registration is `UNSUPPORTED`; send-again/release require the typed attestation.
- **ACL is generated from the registered command list.** `tauri_build::AppManifest::commands`
  produces the `allow-*` permissions consumed by `capabilities/main.json`. The main capability has
  no remote window and grants only listen/unlisten for events, never emit. Tests pin command,
  manifest and capability alignment and prove an unprivileged window cannot invoke the snapshot.
- **The Wasm exports match the adapter contract exactly.** `session_snapshot`,
  `session_subscribe` and `session_recover` expose the same versioned DTOs and safe errors. The
  process-local handle owns synchronous disposal and the callback-based module export returns a
  synchronous disposer for TypeScript, so no event subscription outlives the shell.
- **F4 replaces production stubs at the composition edge, not with another fixture.** Checked
  `Record<keyof Services, SliceId>` ownership makes missing or double ownership a type error.
  `subscribe`/`refresh`/`recover` are wired; every other member rejects with typed `UNAVAILABLE`.
  `releaseLock` is deleted. Stub-backed scenarios are in separate fixture Vite entries and are
  not imported by production.
- **Verification counts:** desktop 3 → 8, `wasm-core` Node 6 → 19 and browser 13 → 27, web unit
  33 → 37, Playwright 100 passed/10 skipped. The 25 ms abort/body-consumption test passed 100
  consecutive runs. CORS, ACL and production builds add no live network evidence.

## 2026-12-23 — Slice 02 A: captured Dashboard reads and shared week progress

- **Dashboard read identity is captured once.** `DashboardReadScope` holds the connected owner,
  selected athlete and selection epoch from F3 before the first request. Core and plan-context
  phases accept that scope explicitly; all athlete reads use its athlete ID, while library
  folders/workouts continue through `AthleteReads`' owner-only methods. The final selection-token
  comparison rejects A→B→A responses without deriving a replacement identity mid-request.
- **The oracle's staged failures remain distinct.** Training plan, activity and wellness failures
  make the initial read phase fail. For the later plan phase, owner-folder failure is an explicit
  `Some(Err(...))` that permits the holder's matching-local fallback, but workout or event failure
  returns a plan-context error. The read layer does not synthesize empty data for any failed call.
- **The pure week-progress contract is shared, not reimplemented by 01.**
  `week_progress(&[DayEntry], Option<NaiveDate>, usize, Option<CalendarSpan>)` consumes 04 A's
  `EntryState::planned()` semantics and returns `runs`, `planned`, `done`, `missed`, `to_go_m`
  and `active_span`. Kotlin's planned/outcome counting and `today` filter remain intact; the
  Kotlin-ordered `f64` additions use `kotlin_sum`.
- **The integration evidence uses F5b's one fake and the real client/transport.** The new target
  asserts exact owner-versus-athlete GET traces, the 12-week and two-week-ahead ranges, the
  five-week calendar window with span lookback, zero writes, stale selection rejection and the
  owner-folder partial-read path. No public bridge, adapter, Svelte state or write endpoint is
  added.

## 2026-12-24 — Slice 03 batch 2: checked Plan writer and browser recovery

- **Folder creation and shared details are two durable requests.** 03's replacement schema does
  not permit omitting the folder's real athlete-local folder id. The writer first POSTs the
  folder with no invalid description, atomically expands the journal reservation and adopts the
  returned id, then PUTs the full folder document with the validated shared details block and
  proves the exact description through an immediate GET read-back. Only then may it POST a workout.
- **One seven-step progress state owns create/apply.** `Folder`, `FolderDetails`, `Workout`,
  `Apply`, `Record`, `Remove` and `Verify` are separate typed checkpoints. Every remote step is
  marked sent before the request; every completed or reconciled step is checkpointed before a
  later mutation. Record, Verify and already-proven stages may continue without replay, while an
  uncertain request remains pending unless its unique exact shape is adopted.
- **Recovery confirmation is bound to the current exact row.** A failed Check returns a challenge
  containing the unresolved step, whole-pending fingerprint and late-arrival warning. Plan's
  `sendAgain` and `release` handlers require the confirmed challenge to equal the current decoded
  journal value; `sendAgain` additionally requires an actually sent step. Release preserves
  landed work and records a fully landed pre-Record plan when needed.
- **Fresh removal checks retain both date and review identity.** On resume, confirmed event ids are
  accepted only when the current workout event still belongs to the reviewed applied plan, its
  date equals the reviewed date, and it remains on/after today's completed-event cutoff and
  replacement week. A moved, completed, foreign or passed event is retained rather than silently
  deleted.
- **Production remains fail-closed and disabled.** The browser session registers only the Plan
  recovery handler, so old pending rows can be checked; no public Plan write service/command is
  composed or exposed. The direct native writer remains an injected service seam for this batch.
  Tests use only the synthetic loopback and owner-local memory/IndexedDB stores.
- **Evidence:** 100-loop shared write matrix, direct receipt and duplicate/stale zero-mutation
  tests, hard-effort/manual-race preference persistence, exact state/matching unit tests, 43
  headless-Chrome Wasm tests and the existing 84-row Kotlin write-path corpus pass.

## 2026-12-23 — Slice 00 F6b: exact journal mutations, recovery dispatch and write matrix

- **The browser journal is a Rust-authorized IndexedDB transaction.** `BrowserOwnerStore` publishes
  `begin(intent) -> PendingIntent`, `advance(exact_intent, progress) -> PendingIntent`,
  `expand(previous, next) -> PendingIntent`, `finish(exact_intent)` and
  `with_pending(scope, exact_intent, f)`. IndexedDB only performs the atomic put/delete; Rust
  callbacks decode every intent, validate typed reservations and metadata, compare the exact
  pending value, and decide `committed`, `stale` or `conflict`. Progress is stored in the
  operation-owned details object's `progress` field. Expansion keeps the same id, operation and
  details, and may only add resources. All calls require `Ready`.
- **`with_pending` is the only guarded preference seam for an in-flight write.** It acquires the
  stable owner/athlete Web Locks once, rechecks that the exact intent is still stored, and supplies
  `PendingWriteContext::{load, update}`. The context permits that exact reservation in preference
  CAS but rejects every other overlapping intent. A caller must use the context methods rather
  than reacquiring `PreferencesAccess` while the guard is held.
- **F4 remains the single recovery dispatcher.** `BrowserOwnerStore` implements F4's
  `PendingIntentLookup::find(pending_id)` by reading and validating the owner-local stored intent;
  a missing/foreign id returns `None`, while unavailable safety history returns a port failure.
  F4's `RecoveryRouter` still owns registration, operation lookup and the
  `check`/`sendAgain`/`release` attestation contract. Operation slices register F4's
  `RecoveryHandler` and use the journal ABI to reconcile or finish the exact intent.
- **The write matrix has one reusable owner in `runningcoach-test-upstream`.** Operation slices
  implement the async `MatrixWritePath::{upstream, execute, recover}` futures and call the same
  `WriteMatrix` for a clean baseline, per-write `MatrixFault` (`land_then_fail`,
  `land_then_disconnect`, `drop_write`, `transport_failure`), attempted-versus-landed assertions,
  no-write recovery, and `BlindPostReplayCheck`. The F5b fake remains the only upstream
  state/fault implementation.
  F6b's reference-create row exercises the driver; 03/05/06 add operation rows only.
- **Clear fails closed.** `clear_safety_history` is possible only while ready and journal-empty, or
  before any trace exists. A durable pending intent blocks clear from another tab. If eviction or
  another ambiguous failure leaves a marker without a valid database, status is
  `LostOrUnreadable` and clear refuses; it does not silently reset the history.
- **Tests:** `runningcoach-test-upstream` is 35 → 39 native tests; after F4, the real-browser
  `runningcoach-wasm-core` suite is 27 → 34 (19 Node cases remain unchanged). The new browser
  evidence covers exact begin/advance/expand/finish, guarded scoped patches, F4-router
  attestation/unsupported/foreign-id behavior, exact settlement through a registered handler,
  pending clear refusal, eviction and empty destructive clear. The merged `cargo test --workspace`
  run reports 1,247 passing tests and 1 ignored helper.

## 2026-12-23 — Slice 03 batch 1a: read-only plan builder state

- **The plan holder lives in `runningcoach-app`, not in Svelte.** The new `generator/` modules own
  the draft's typed/canonical `VolumeInput`s, touched and prefilled fields, domain request/error
  mapping, `ProjectedHistory` starting figures, anchor selection, generated-plan checks, per-workout
  loads and independent fitness projection. `Plan.svelte` renders holder DTOs and presentation-only
  totals; no TypeScript generator calculation remains on the production adapter path.
- **Draft identity is explicit.** `PlanDraftEdit` carries the selected epoch and draft revision.
  Load revisions, draft revisions and preview revisions reject obsolete results independently.
  A blank volume remains blank and carries the computed value only as a hint/default; a typed or
  cleared field is never silently replaced.
- **The real read port starts from F3 reads.** `AppSessionGeneratorReads` composes athlete settings,
  profile weekdays, activities, owner-profile-independent clock state, wellness and calendar
  availability through `AppSession`/`AthleteReads`. Calendar and wellness failures remain distinct
  from empty successful results. The missing 1b applied-plan semantic read is represented by an
  absent `AppliedPlanRead`; the unavailable 02 effective-Form source has one explicit injected
  seam and a test fake. Neither producer is inferred from an old marker or foreign plan.
- **Production remains switched off.** `AdapterServices` accepts an optional `PlanReadBridge` for
  target-neutral `updateDraft` and `addRaceResult`; without one, the exact `UNAVAILABLE` route is
  preserved. No Tauri command or Wasm export enables Create, Apply, Goal or Realign and no 1b
  record/details codec is present.
- **The Kotlin oracle generates a read-only corpus.** `generator-corpus.tsv` is produced by an
  injected `GeneratorFixtureExporter` and the regeneration script requires two byte-identical
  passes. Floating defaults and VDOT are compared as raw IEEE-754 bits; the fixture records its
  oracle `src` revision rather than Kotlin storage bytes.

## 2026-12-23 — Slice 04 B: Calendar read holder and bridges

- **The holder owns read generations and one committed source revision.** Separate refresh,
  month and folder counters travel with the F3 connection/selection token. A result commits only
  when that complete tuple is still current, so an old A→B→A response or month/folder response
  cannot overwrite later data. State locks cover only snapshots and commits; every network and
  preference read happens without a holder lock.
- **Production reads are exactly F3 `AthleteReads`.** A month uses two event GET windows (the
  365-day older-span range and the visible grid plus seven days), deduplicates them, caps activity
  reads at athlete-local today and asks for intervals only for activities paired to returned
  `WORKOUT` events. A detail failure retains the basic grid and becomes a notice.
- **The 03 record codec remains unavailable.** The holder has an explicit
  `CalendarPlanReads` seam, but production supplies no record/details reader until 03 1b. Direct
  event/workout identities, activities and upstream spans remain readable; method, moved/deletion,
  prior-origin and unapplied-record behavior cannot be inferred from titles or local fallback.
  Scoped missing or unreadable preference state is a notice and does not hide the live month.
- **Calendar has a Calendar-only snapshot, not a fabricated `AppState`.** Desktop and Wasm append
  the versioned holder state to the F4 session snapshot. Commands publish `StateRevisionV1`;
  `showMonth`, `selectFolder` and `selectEntry` remain the 04-owned Services members. The fourth
  `calendar_refresh` route is internal to the 00 refresh contribution.
- **Opaque keys and revisions are the 05 boundary.** Returned `SelectionKey` strings are parsed
  only in their canonical tagged forms and resolved against the committed projection. Unknown
  or stale keys are no-ops. `CalendarRevision` remains attached to the month projection and bridge
  state for later stale-write checks.
- **Verification:** 14 read-contract mirrors plus request, detail-failure and A→B→A generation
  cases landed; the real `IntervalsClient` plus F1 native transport against F5b proves scoped GETs
  and zero writes. The native loopback and both stale-guard selectors pass 100 consecutive loops
  each. Calendar rendering, screenshot assertions and read-stub retirement remain batch C.

## 2026-12-24 — Slice 04 C: read-only Calendar surface

- **The screen consumes the versioned read DTO, not a Svelte domain model.**
  `calendarRead.ts` is presentation-only conversion from `CalendarStateV1` (metres, tagged
  selection, nullable details and status strings) into Svelte row inputs. Selection stays opaque
  on the round trip; the UI never reconstructs event/workout identities for a write.
- **Production and fixture routes now share the adapter semantics.** Both fixture `test-main`
  entry points subscribe through `AdapterServices`, and the 04-owned Calendar intents use a
  real-shaped fixture `CalendarBridge`. `StubServices` rejects direct Calendar read intents.
  05/07 mutation controls remain disabled and no production write route is enabled.
- **Read detail is intentionally partial.** Method, moved/deleted and prior-origin details still
  belong to the unavailable `CalendarPlanReads` seam. They render only from fields actually
  present in the read snapshot; unavailable data is never inferred from titles or local state.
- **Parity evidence:** the new `calendar-read.spec.ts` covers grid/agenda, folder and month
  navigation, default/explicit detail, workout and span detail, loading/error/notice, metric
  figures, unavailable actions and axe. It passed 60 times at `--repeat-each=5` (25
  project-inapplicable skips), and the full matrix passed 112 with 10 skips. The old Calendar
  move/delete/drag assertions were removed or replaced by explicit read-only disabled-state
  assertions because those behaviours are owned by 05.
- **Screenshot boundary:** `capture.mjs` captures the required 04 C states, but only two older
  Calendar reference PNGs are present in this checkout. Slice 10 must run comparisons against
  the archived complete Kotlin screenshot corpus.

## 2026-12-23 — Slice 03 batch 1b: fresh plan records, shared details and commissioning

- **The local and shared schemas are independently versioned.** `PlanRecord` now writes
  `recordSchemaVersion: 1` inside the owner store and rejects a missing, unknown or unsupported
  record version. The outer `StoredState` advances to v2; its ordered v1→v2 migration stamps each
  plan record and removes the never-consumed browser-history marker. A future plan-record change
  advances the nested version without changing the local record's operational fields by accident.
- **The folder block is canonical new-app data only.** `SharedPlanDetails` is encoded as one
  `<!-- runningcoach:plan-details` block containing `schemaVersion: 1` and only shared plan intent,
  dates, units, goal, ceiling, anchor and basis. Local move/delete/deviation state, pending detail
  edits and baselines are never copied into a folder description. Unknown fields, duplicate or mixed
  markers, unsupported versions and noncanonical payloads are refused. The old `runningcoach:v1`
  marker is foreign text, never a fallback decoder and never ownership evidence.
- **Description replacement is exact outside the owned block.** The data codec adds the first
  block or replaces one validated canonical block while preserving every byte of unrelated text.
  The app layer additionally verifies the connected owner, selected athlete, current owner folder,
  folder id and semantic plan values before returning replacement text. No writer or command calls
  this path in batch 1b.
- **`SharedPlanRead` is the cross-slice read contract.** It returns `Found`, `ProvenAbsent`,
  `Foreign`, `Malformed` or `Unreadable`; `Found` carries the effective in-memory `PlanRecord`,
  optional validated shared details, local-history availability and applied status. Pending local
  goal/ceiling edits are merged read-only and can report a remote conflict, but the durable
  `SharedDetailsBaseline` is not updated by a read.
- **Consumers receive explicit adapters, not automatic UI enablement.**
  `SharedCalendarPlanReads` implements the 04 B seam from owner-folder descriptions and local
  operational records, and the 1a generator now backs its applied-plan slot through the same read.
  `CalendarHolder::from_session` deliberately stays on `UnavailableCalendarPlanReads`, so no
  Calendar screen or production route flips in this batch. The concrete adapter is available for
  04's final wiring.
- **Plan-details commissioning is registered behind the browser owner store.** The read-only
  probe lists owner folders and reports valid, malformed or unsupported new-app plan blocks as
  prior artifacts; old Kotlin blocks remain negative. The named
  `plan-details` operation can be registered enabled or disabled. Browser commissioning refuses an
  enabled operation without this probe and reaches `Ready` only after the registered no-artifact
  probe runs. Plan writes remain disabled.
## 2026-12-23 — Slice 01 A1: API-key connection lifecycle

- **`SignInHolder` is the only A1 state machine.** Its injected `ConnectPlatform` supplies F2
  credentials/account metadata, the existing `IntervalsClient`, F3 sessions, cancellation/drain,
  and an opaque clear-inspection permit. `ApiKeyInput` and every published error/state shape keep
  credential material out of `Debug`, snapshots and messages. API-key connect verifies the owner
  profile before writing a secret, persists the account after the secret and rolls that secret back
  when the account commit fails. Restore never performs a network read.
- **Replace and logout retain the existing gate on failure.** Active writes refuse both transitions;
  replacement reopens the unchanged session after a failed profile/store/session handoff, retains a
  still-readable selected athlete and otherwise falls back to the owner. Logout closes the gate,
  then either keeps the account/history or uses a platform clear inspection before any deletion.
- **Clear is a lock-held composite on web.** `inspect_for_clear` takes the non-waiting
  owner-library Web Lock, reads `status` and every pending intent, and returns an opaque permit only
  for `Ready` or `Uninitialized` with no pending work. Busy, pending and `LostOrUnreadable` all
  reopen the gate and offer logout-and-keep. The permit remains alive through owner DB/marker
  deletion; account, remember and display data are cleared only on the successful clear path.
  Desktop has no journal, so its corresponding inspection is ready and the normal F2 account
  replacement clears `state.json`.
- **The production UI receives a truthful unavailable shell.** The F4 flat session DTO is mapped by
  `AdapterServices` into account/auth state plus explicit unavailable read services. Only Settings
  is advertised as a real tab in this batch; later screens do not receive fixture data. Tauri
  exposes `auth_connect_key`, `auth_logout` and `auth_replace_key`; Wasm exports matching intents
  and both adapters publish sanitized auth state through the existing subscription.
- **The real-browser flow uses the one test upstream.** A test-only `browser-tests` Wasm export
  compiles in a validated loopback `/api/v1` URL; production Wasm exposes only the normal
  production composition. Playwright owns the existing `SyntheticIntervals` loopback process, not
  a second fake or request interception, and a dedicated Vite CSP widens `connect-src` only in
  that test build. The selected Chromium spec ran 6 cases and all 6 passed 100 repetitions (600
  cases); after the final clear-rollback hardening, its three logout/clear cases passed another
  100 repetitions each (300 cases). The existing A5 combined OAuth/remember/athlete-switch
  journey is untouched.
- **Counts:** app unit tests 107 → 123 (+16 A1 holder cases), desktop-store data gained one
  whole-state clear case, desktop 8 → 11, Wasm Node 19 → 21 and browser 27 → 31. The A1
  Playwright file adds 6 selected Chromium cases; the full suite is 106 passed / 28 skipped
  because the real-Wasm file intentionally selects Chromium.

## 2026-12-24 — Slice 01 A1: isolated loopback browser evidence

- **The browser-test Wasm is not a production public artifact.** The `browser-tests` build writes
  only to `public-wasm-test/wasm`, and the wasm-test Vite mode is the only mode that selects that
  public directory. The production web build scans every emitted file and fails on the test
  initializer, test URL environment marker or a loopback URL, so a previous test build cannot be
  shipped by a later production build.
- **One global build/preview serves every worker, while every A1 test owns the upstream state.**
  Playwright global setup starts the one SyntheticIntervals runner, compiles/builds the isolated
  Wasm preview once, and tears both down once. A cross-process test lock serializes each A1 test's
  use of the shared control endpoint, and `/reset` restores the synthetic state, scripts and
  counters before that test. Control requests retry the loopback server's harmless closed-probe
  race.
- **CI has the same prerequisites as the local evidence.** The frontend-tests job installs the
  pinned Rust toolchain, uses the repository rust-cache boundary and installs wasm-pack 0.15.2
  before running Playwright. The default four-worker A1 selector passed 60/60 with
  `--repeat-each=10`, and the full matrix passed twice at 122/28.

## 2026-12-23 — Slice 05 A: shared availability write foundation

- **There is one server-owned editor boundary.** `openSpanEditor` issues opaque create/report
  intent refs and checked row refs from a live read. Save, delete and resolve accept only those
  refs; the caller never promotes an event ID or marker string into write authority. The one-time
  ticket binds the current account/owner roster, selected athlete and selection epoch.
- **Fresh markers are one strict domain codec.** `rc:injury:v1:active:<uuid>`,
  `rc:injury:v1:resolved:<date>:<uuid>` and `rc:span:v1:<uuid>` parse completely and require a
  canonical lowercase UUID. Report meaning exists only on SICK/INJURED events. The old
  `runningcoach:injury:v1:*` namespace is deliberately absent from the codec and remains an
  ordinary live span, with no resolution or resolve eligibility.
- **Browser intent durability uses F6b, not a second journal.** Availability create/change reserve
  exact typed ranges and event/intention resources, advance durable progress before sending and
  finish through the lock-held pending context after checked read-back. `check` and attested
  `release` are GET-only; `sendAgain` is refused.
- **Batch A does not enable a write.** The read-only commissioning probe and recovery handler
  registration capability are implemented, but the probe is not registered with F6 and no
  production `AvailabilityBridge` is composed. The four Tauri/Wasm names are in the contract and
  ACL yet return `UNAVAILABLE`; batch B owns operation enablement.
- **Fault evidence is operation-specific.** F5b/F6b's shared matrix drives create and edit rows at
  each write index, separating attempted from landed writes and proving recovery sends no write.
  The shared legacy-tag state lives in the synthetic upstream fixture for later 06/07 reuse.

## 2026-12-24 — Slice 09 A: static Pages candidate and nondeploying release gate

- **The candidate is a built artifact, not a deployment configuration.** `apps/web/dist` is the
  reviewed output for `/RunningCoach/`; this batch does not edit `pages.yml`, call the Pages
  deployment action, upload a Pages artifact, dispatch a workflow, add a secret or switch live
  traffic. The migration workflow's `pages-candidate` job uploads ordinary GitHub Actions
  artifacts for inspection only.
- **Production assets are content-addressed end to end.** Vite hashes CSS and its initial
  JavaScript, while the post-build step hashes the Wasm binary, the generated glue, and the
  updated entry module in dependency order. The build removes unhashed generated Wasm package
  metadata and then validates every resulting reference, MIME type and 12-hex digest. Rebuilding
  the same sources produced the same artifact-tree digest.
- **The privacy and PWA surfaces are single-source-preserved.** The former site's privacy HTML,
  stylesheet and favicon are copied without a landing-page index or screenshot. The packaged
  policy discloses session/default browser credential storage, direct intervals.icu access,
  deletion, revocation and the absence of background update checks/offline cache. The manifest
  remains `/RunningCoach/`-scoped with `minimal-ui`, stable icons and a 180 px Apple icon; the
  page adds media-specific light and dark theme colors and no mobile web-app-capable override.
- **The release checks serve production bytes, not fixture behavior.** A separate static server
  and Playwright config own ports 5901/5902. The exact release spec covers Chromium, Firefox and
  WebKit resource/CSP/privacy/PWA/framing/worker/startup/404 assertions, and runs outside the
  standard fixture-flow discovery. Test-only worker instrumentation lives only in the harness;
  the production scan forbids it and every preview/test/service-worker artifact.
- **A3's callback route is permitted without implementing OAuth.** The static origin answers the
  exact trailing-slash `/RunningCoach/` document for a callback query, and the CSP retains
  same-origin scripts/Wasm plus the intervals.icu connection source. No callback parser, client
  ID, secret, token exchange or real storage behavior is added here; 01 A2/A3 own that flow.
- **Pending release evidence remains explicit.** Batch B still owns installed/real-browser
  Safari and live approved-staging OAuth evidence plus performance; batch C owns the rehearsed
  promotion/redeployment runbook. Slice 10 must consume the candidate evidence, obtain the
  owner-approved HTTPS staging origin and separately registered OAuth client/callback, then
  perform the post-switch production smoke. None of that is claimed complete by this batch.

## 2026-12-24 — Slice 08 A: unsigned macOS bundles and measurement boundary

- **Batch A keeps Tauri release packaging local and unsigned.** The root
  `bundle:macos` script calls the pinned desktop CLI with `--no-sign --bundles
  app,dmg` and no target override, so one command produces host-native arm64
  artifacts on Apple Silicon. The existing Tauri bundle identity remains
  `com.cloudydino.runningcoach`; the Kotlin publication workflow, updater, signing
  secrets and public release paths are unchanged.
- **Canonical artwork comes from `icons/icon.svg`.** The Tauri icon command
  regenerates the complete committed platform inventory; only the generated PNG,
  ICNS and ICO bytes are replaced, not the desktop configuration paths. The
  release ICNS expands from 16×16 through 1024×1024 and matches the source
  inventory hash inside the bundle.
- **F7 remains the one installed macOS runner.** Its smoke script reads the
  executable and bundle ID from the installed `Info.plist`, verifies a named
  Accessibility marker, and retains the hook scan. `fresh` is now the production
  default; `dashboard` remains available for a later synthetic cached-state
  profile rather than silently relying on a browser fixture or real account.
- **Batch-A launch evidence uses the release DMG copies themselves.** The
  measurement harness mounts/copies each DMG, records file totals/checksums,
  interleaves 20 process-cold launches per selected scenario, samples resident
  RSS after readiness and writes no identifying paths, credentials or raw AX
  trees. Build-heavy Gradle and Tauri commands were serialized on the shared Mac.
- **The local size/startup gates pass, but the evidence is not release readiness.**
  The 2026-12-24 run recorded Tauri at 9.9% of Kotlin DMG bytes, 12.5% of installed
  app bytes, 53.4% of Kotlin Sign-in p95 and 33.9% of Kotlin median idle RSS.
  This is local unsigned evidence; cached Dashboard, signing/notarization,
  updater/rollback and the Windows/Linux matrix remain blocked or owned by later
  batches. Full commands and hashes are in `docs/RELEASE_MEASUREMENTS.md`.

  ## 2026-12-24 — Slice 01 A2: OAuth core and trusted desktop redirect

  - **OAuth entropy is fallible.** `new_oauth_secret` now returns the platform CSPRNG error rather
    than panicking or selecting a weak fallback. The state and verifier are generated independently.
  - **The holder owns the cancellation boundary.** `begin_oauth` is transport-neutral, but
    cancellation/API-key takeover clears the claim only before `begin_durable_commit`. Once the
    credential/account commit starts, every await settles and stale attempts cannot publish. A token
    delivered before handoff is revoked once on failure, cancellation or insufficient scope.
  - **Desktop callback ownership stays in Rust.** The one-shot Tokio listener binds only IPv4
    loopback, accepts only the registered `/` path with a multi-map query, bounds overall/read/request
    size, and serves static no-referrer/CSP responses. `open` is called only from the trusted Tauri
    process; no webview shell/opener capability is granted.
  - **Attempt identity is adapter-owned.** Tauri compares the UI attempt ID before cancel. A stale
    cancel is a no-op, while a current pre-commit cancel closes the listener and invalidates the
    holder claim. A token arriving after that boundary is still revoked by the holder.
  - **Evidence:** 22 focused sign-in holder cases pass, including six new OAuth state-machine cases;
    four desktop loopback cases pass, including the real synthetic authorize/approve/exchange/profile/
    revoke path. The complete four-case loopback selector passed 100 consecutive runs (400 tests).

## 2026-12-24 — Slice 01 A3: browser redirect, guarded boot and Remember

    - **`rc.oauth-pending` is a new v1 record, never a Kotlin key migration.** It stores only
      `{schemaVersion,state,verifier,redirectUri,issuedAtMillis}` in this tab's session storage.
      `BrowserOAuthRedirect` consumes and removes the record after scrubbing provider fields in the
      current history entry, even on refusal.
    - **Provider parameters remain a multi-map.** Duplicate state/code/error values are refused;
      malformed form encoding, an age outside `0..600000` ms, and a different page-directory URI
      are never passed to Rust. Unrelated query fields and the fragment survive byte-for-byte at the
      same history depth.
    - **The boot is callback-first, holder-second.** Startup guards run before storage/core, then the
      thin browser port consumes the callback and the Wasm session is fully initialized before Svelte
      mounts. Exchange/refusal errors become holder state; import/configuration failure replaces the
      page with a visible alert and mounts no fixture fallback.
    - **Remember is an explicit 01 bridge.** The checkbox calls `set_remember_credentials`
      immediately, not only at sign-in. The browser port preserves the existing tab/local F2 storage
      semantics and never stores the pending verifier in persistent storage.
    - **Wasm time is browser time.** The browser session opener uses `js_sys::Date::now()` rather
      than `std::time::SystemTime`, avoiding `SystemTime::now` panics in production Wasm release code.
- **Evidence:** 14 redirect/startup unit cases, 11 Chromium Playwright journeys and all required
  failure paths pass. The OAuth spec passed 110/110 at `--repeat-each=10` with four workers
  (330 project-inapplicable skips).

## 2026-12-24 — Slice 07 B1: display preferences and deferred ceiling writes

- **Settings patches are display-only by contract.** `DisplayPreferencePatch` has only units,
  theme and the Form override. The transform reserves and writes `DisplayPrefs`, so an unrelated
  athlete/plan/account field cannot be changed through `setPreferences`. The bridge returns a
  holder-shaped Settings snapshot, and the target adapter emits that state without inventing a
  read through `StubServices`.
- **Effective Form is derived at read time.** A stored explicit percent/absolute override wins;
  `FOLLOW_INTERVALS` follows only the connected owner's profile. Missing and failed profile
  reads stay visible as `missing` / `error` rather than borrowing a coached athlete's flag or
  turning a failed read into a false value.
- **Ceiling edits fail closed before 03 batch 3.** The typed edit supports metres or seconds and
  `null` for a clear, but `settings_set_ceiling`/`settingsSetCeiling` always return `UNAVAILABLE`
  in B1 with an explicit reason. The selected athlete's validated local ceiling fields remain
  readable in the Settings snapshot.
- **The UI keeps a fixture-only legacy ceiling.** `Preferences.ceiling` remains for unrelated
  fixture flows because those are not the production Settings authority; production adapter state
  carries the B1 `SettingsSnapshot.ceiling` fields. When 03 batch 3 enables writes, the fixture
  compatibility field can be removed as part of its owning inventory change.

## 2026-12-24 — Slice 07 B2: checked shared span policy

- **Ticket authority remains 05-owned end to end.** The shared Rust and TypeScript holder policy
  accepts `SpanEditorTicket` and emits only `SpanSaveOperation` plus checked row refs. It exposes
  no constructor from an event ID or row index. Settings, Calendar and Suggestions all call the
  same opening and validation path.
- **Time off is projected from Calendar rows, not local Away/injury records.** The checked-row
  list deduplicates read spans and groups by athlete-local `today`: ending today or later is
  current, the inclusive 90-day boundary is recent, and earlier rows are older. Strict 05 marker
  decoding is consumed as row state; legacy `runningcoach:injury:v1:*` remains ordinary.
- **Recovery is row-scoped and read-only.** A pending row carries its exact pending ID and exposes
  only Check again and attested release. There is no send-again action, automatic retry or local
  recreation of an uncertain span. A removed row and a stale changed row remain explicit states.
- **The B2 policy is write-free.** It prepares and validates 05 DTOs but does not call
  `IntervalsClient`, begin an intent, reserve resources or register a write/recovery route. This
  lets Calendar and Suggestions consume the same policy while 05 continues to own and keep the
  production write gate disabled.
## 2026-12-24 — Slice 04 final: validated record-aware Calendar reads

- **Production Calendar composes 03's reader once, at `CalendarHolder::from_session`.** Desktop
  and Wasm already construct through that method, so both targets consume the same
  `SharedCalendarPlanReads` without target-specific ownership inference or a second adapter.
- **Record state remains fail-closed and read-additive.** Only a validated `Found` record supplies
  a method, moved-event identity, recorded complete deletion or prior/applied origin. A foreign,
  absent, malformed or unreadable record contributes no owned state and never hides readable
  upstream events.
- **Month navigation refreshes the plan record against that month’s event IDs.** A month-only
  load now repeats scoped preference and workout reads before projection; otherwise moved-event
  evidence first visible in the new month could remain unresolved.
- **No-plan is not unknown plan settings.** The notice is emitted only when a selected owner
  folder lacks trustworthy settings. This keeps the explicit no-plan state distinct while
  preserving unknown/missing record visibility for a selected folder.
- **Tests use the real 03 reader.** Holder tests now inject `SharedCalendarPlanReads`; the native
  F1/F5b integration seeds a scoped plan record through the production constructor and verifies
  the method label. The TypeScript fixture is presentation evidence only.

## 2026-12-24 — Slice 05 B: Calendar edit eligibility and commissioning

- **Capability is a read-only preparation result, not write authority.** The server issues an
  entry/revision-bound reference only for `ready` or `needsMethod`; C–E must re-read and acquire
  the actual write gate before sending. Loading, missing context and storage refusal are typed
  states rather than thrown success-shaped fallbacks.
- **Method choice is ephemeral and constrained.** A verified owner folder with absent current-app
  details may ask for `DANIELS` or `SINGLES`. The choice is retained only in the committed
  Calendar snapshot and expires on every source/selection/month/folder change; no plan record or
  safety history is written by the choice.
- **Native and browser readiness intentionally differ at the persistence boundary.** Native
  checks the per-athlete in-flight gate and strict zone/live record. Browser additionally checks
  F6 status and any pending intent under the exclusive reservation scope. `Uninitialized` and
  `LostOrUnreadable` refuse; B does not commission automatically.
- **The availability probe is registered as an enabled operation in browser production.**
  Commissioning now requires the probe and refuses on fresh app span/report markers; old Kotlin
  markers remain negative. Probe registration does not compose `AvailabilityBridge` or enable
  any span mutation route.
- **C–E keep explicit unavailable boundaries.** Move, swap, loose edits, delete, span save/delete/
  resolve and gesture/UI wiring are outside B. The new preparation routes publish eligibility
  only and cannot carry a mutation payload.
## 2026-12-24 — Slice 02 B: read-only analysis and one summary publisher

- **`AnalysisSession` is a captured read scope, not a write-capable service.** It contains one
  owner, selected athlete and selection epoch plus a narrow source trait with GET/read methods
  only. Mutable selection is consulted solely at the start and commit boundary. The live
  `AppSession` implementation delegates to `AthleteReads`, `PreferencesServices` and the existing
  athlete clock; a method hint cannot call a preference patch or acquire write authority.
- **Freshness covers the exact live evidence, not the parsed suggestion string.** The review
  fingerprint includes ordered folder/workouts (notes included), record, scoped settings after
  `forAccept`, activities, wellness, injury spans/reports, events and the rule-input anchors/basis.
  `recheck_fingerprint` rebuilds that evidence under the caller-held permit and rejects stale
  selection or changed evidence. 06 still owns `AcceptContext`; 03/06 remain responsible for the
  consumer-side write verification.
- **One publisher separates visibility from writability.** `SuggestionsSummaryPublisher` stores
  per-athlete completed context and actionable counts independently. Failed reads keep the last
  successful count and visible card while surfacing an error; a successful empty result is
  explicitly known. Page and load generations are monotonic per scope, and stale A→B→A results
  fail before publication. This is the only count source 01 and Dashboard consume later.
- **The B tests are synthetic contract evidence, not a second Kotlin corpus.** The 21 new app
  tests pin owner/athlete GET scopes, 28-day/366-day/report windows, fresh marker use, no method
  write, foreign scope, changed evidence, retained counts, page supersession, pruning and all
  stale-generation variants. No JVM analysis fixture is regenerated by this batch.

## 2026-12-24 — Slice 02 C live Dashboard projection

- **One holder and one versioned DTO serve desktop and Wasm.** `DashboardHolder` performs the
  staged reads and owns publication; Tauri and Wasm command exports only call `refresh`, subscribe
  to the holder and serialize the same `DashboardStateV1`. The bridge keeps canonical metres,
  seconds and dates; TypeScript converts display units once at the projection boundary.
- **Historical classification is truth-preserving.** A week before reliable plan/event pairing
  has `null` easy/hard/unplanned fields and `splitKnown: false` in the UI. It charts the total as
  unclassified instead of inventing a zero category or silently treating every run as easy.
- **Dashboard workout projection carries structure, not inferred UI defaults.** The DTO includes
  the classified workout kind, applied-plan provenance and nested repeat/leaf step data. Svelte
  derives the visual `Easy`/`Long`/`Threshold`/`Intervals`/`Race` label and profile from those
  fields; it does not reclassify by title alone.
- **Route enablement remains a ledger decision, not a successful-read side effect.** C registers
  the holder and adapters but deliberately leaves `Dashboard` out of production `availableTabs`
  until 01 A1–A3 is present. The exact later flip is to add `"Dashboard"` when composing the
  connected tabs after that integration; no command or route should be left absent.
- **The B publisher remains authoritative.** Dashboard rows, its writable count and the sidebar
  badge all consume the composed `DashboardAnalysisV1`; C does not recalculate actionability from
  raw suggestions in TypeScript.

