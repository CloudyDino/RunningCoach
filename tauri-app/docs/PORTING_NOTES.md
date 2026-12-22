# Porting notes — bugs found and improvement opportunities

A running mark-down, per the owner's instruction: every porting bug found (and how it was caught), every
place the Kotlin-parity port is more complicated than a Rust-native solution would be, and the standing
instruction for the not-yet-ported network layers.

## Bugs found while porting (all fixed)

Caught by the generator's JVM fingerprint test (`plan_generator.rs`), unless noted otherwise. The
legacy `kotlin_hash` expectations are frozen; the original Java harness is not in the repository.
For current differential coverage, regenerate the [Kotlin parity corpus](PARITY.md) with the exporter.

1. **`HeldDays::weekday_hold` used the raw cap** (batch 5). The limited-weekday cap is in **seconds**; it
   must go through `cap_units` like a dated LIMITED day's `cap_sec`, otherwise weeks with limited weekdays
   were held at the wrong volume.
2. **`PlanContext::shape()` omitted `roles.held.skip`** (batch 5). Kotlin subtracts `roles.held.skip` from
   the scheduled run days; the Rust filter was missing it, so held days scheduled runs they should not.
3. **Post-race strides day used `find` where Kotlin uses `lastOrNull`** (batch 5). `find` takes the *first*
   match, Kotlin's `lastOrNull` the *last*; fixed with `.filter(..).last()`. (Same first/last tie-break rule
   as DECISIONS batch 5.)
4. **`kotlin_double_to_string` double-applied the sign** (batch 6, caught by its own unit test before any
   Kotlin consumer existed). ryu's `format_finite` writes the `-` into its string; the parser then also
   prepended the sign, producing `--.1E8` for `-1e7`. The 3,000-value random differential corpus missed it
   because `Random.nextDouble()` is non-negative — the hand-written edge cases caught it.
5. **Marathon taper shares compounded the previous taper week** (caught by the complete Kotlin
   `PlanGrid` corpus). `runningFold(peak) { previous, share -> share * peak.unscaled.volume }` in Kotlin
   keeps each share relative to peak; Rust used `share * previous.unscaled.volume`, turning the 88%/76%
   Daniels marathon shares into 88%/66.88%. The second and later taper bounds now read the peak.
6. **A Singles race week treated “no fitting session” as “abandon normal-week shaping”** (caught by the
   same corpus). Kotlin's `sessionsWithin(...).orEmpty()` turns unavailable race-week sessions into
   easy days; Rust's `?` returned `None` into the fallback shared-week allocator, dropping a pre-race
   easy run or retaining the wrong session/easy kind. The Rust path now also uses an empty session list.
7. **The rule-parity harness built workouts without descriptions** (batch 25, caught by the new away
   scenario). Kotlin's `RuleFixtures.workout` sets `description` to the encoded steps whenever the doc
   is fully encodable; the Rust `workout()` helper hardcoded `None`, so any oracle output reading a
   workout's text (an Away card's `encodable`/`written`, a suggestion preview) diverged on the Rust
   side. The helper now mirrors the Kotlin fixture.
8. **The away scenario's week range was one week short** (batch 25). The Kotlin exporter builds a
   steady plan over `(0..3)` — four weeks — while the Rust scenario was first written as `(0..3i32)`
   — three — so the return window's last three workouts did not exist in the Rust plan and the
   change-set comparison failed with "5 changes vs 8". The `AwayRule` port itself was faithful
   throughout (verified by instrumenting `revision`/`returned` against the oracle's values); the
   range now matches and the scenario passes.
9. **`plan_fixtures::athlete_request` had no fitness anchor** (RealignerTest suite port). The Kotlin
   `athleteRequest` leaves `request`'s `anchor` at its default `FIVE_K_ANCHOR`; the Rust fixture
   passed `None`, so every Race-plan request it built was Blocked by the validator ("Mark an activity
   as a hard effort…"). The fixture now passes `Some(five_k_anchor())`, as the Kotlin does.

## Improvement opportunities (Kotlin-parity complexity that Rust can drop later)

1. **The fingerprint test's `kotlin_hash`** exists only to compare against the JVM oracle's text dump
   (31·h + UTF-16 unit, wrapping i32). A Rust-native port needs no Kotlin hash: golden fixture files of the
   plan text (or any stable content hash) would do. Keep `kotlin_hash` until the Kotlin app is retired
   (owner: "I will remove the kotlin app once we reach full parity"), then replace the test with golden
   fixtures and delete the hash.
2. **`PlanContext`'s `Rc<RefCell<>>` scratch state** mirrors Kotlin's mutable fields. A functional
   restructuring (threading the scratch maps through the build as parameters) would remove the interior
   mutability entirely; the current form was chosen to keep the port readable side-by-side with the Kotlin.
   Revisit only if the generator is ever refactored for other reasons.
3. **`Box<dyn MethodPlanBuilder>`** dynamic dispatch mirrors Kotlin's interface. An enum dispatch would be
   marginally faster and allocation-free, but the trait keeps future method builders (and the port itself)
   symmetrical with the Kotlin. Not worth changing.
4. **`kotlin_double_to_string`'s denormal deviation** (DECISIONS batch 6): exact JVM parity for denormals
   would require porting the JDK's `FloatingDecimal` digit selection. Denormal race distances are
   unreachable from the form, so this is recorded, not fixed.
5. **`plan_readiness` lost Kotlin's `suspend`/`yield`** (DECISIONS batch 6). If the readiness search ever
   becomes heavy enough to matter, the cancellation belongs at the Tauri command boundary (spawn a blocking
   task), not back in the domain.
6. **`GoalBeforeLayoff`/`GoalUpdate` were defined in two modules** (`goal_move.rs` and
   `goal_before_layoff.rs`) with different derives and constructor shapes — a latent duplication from
   the GoalMove port that only surfaced when a third module (LayoffRule) met both at `for_stretch`.
   Fixed in batch 20 by keeping the canonical `goal_before_layoff.rs` definitions. Lesson: when a
   Kotlin file is split across two Rust modules, check that shared types live in exactly one.
7. **`RealignedPlan` and `SuggestionAction` carry a size difference between variants** (clippy's
   `large_enum_variant`, allowed with a comment). Kotlin holds each variant as an object; boxing the
   large ones in Rust would simplify every match for a memory saving that only matters if these enums
   are stored in bulk. Revisit if the rules engine ever collects thousands of them.

## Standing instruction — network and OAuth layers

Per the owner (batch 6 turn): the intervals.icu client and OAuth will be written with **Rust best
practices rather than a perfect Kotlin migration** — e.g. `reqwest`/`ureq` + `serde` DTOs, `thiserror`-style
errors, async/await or `spawn_blocking` instead of Kotlin's manual threading and coroutines. The concrete
choices will be recorded in DECISIONS.md when that batch is ported; the Kotlin `data/` and `oauth/` layers
remain the behavioural oracle for *what* the client does (endpoints, retry semantics, field names), not for
*how* the Rust is shaped.