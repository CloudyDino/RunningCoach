# Migration inventory — what is ported and what is pending

The Kotlin app in `../app` is the behavioural oracle. This file tracks the port's progress against it.
"Ported" means the calculation logic is in Rust with tests mirroring the Kotlin `commonTest` cases; it does
**not** mean the feature is user-facing yet (the UI is deliberately minimal — see `DECISIONS.md`).

## Ported (domain calculation core)

| Kotlin file | Rust module | Notes |
|---|---|---|
| `Vdot.kt` | `vdot.rs` | VDOT, VO₂, pace zones, bisection solver |
| `VolumeMath.kt` | `volume_math.rs` | unit slack, floor/whole/ceil units |
| `DecimalFormat.kt` + `Format.kt` (JVM) + `WasmDecimalFormat.kt` | `decimal_format.rs` | shortest-decimal rounding; **Java differential oracle, 10,072 doubles, bit-exact** |
| `TimeFormat.kt` | `time_format.rs` | duration, pace, goal-time parsing |
| `VolumeFormat.kt` | `volume_format.rs` | volume presentation |
| `DistanceBand.kt` | `distance_band.rs` | standard race distance bands |
| `CalendarMath.kt` | `calendar_math.rs` | Monday maths, week indexing, plan weeks |
| `DateStretch.kt` | `date_stretch.rs` | consecutive-day stretches |
| `EnglishDateFormat.kt` | `english_date_format.rs` | `d MMM yyyy` presentation |
| `WorkoutModel.kt` + `WorkoutVolume.kt` | `workout_model.rs` | steps, repeats, zones, volume |
| `RunActivity.kt` | `run_activity.rs` | completed activity, pace |
| `WeekVolume.kt` | `week_volume.rs` | weekly volume grouping |
| `TaperShape.kt` | `taper_shape.rs` | taper weeks, race-week shapes, sharpener |
| `TrainingMethod.kt` | `training_method.rs` | Daniels + Singles methods, bands, caps |
| `DanielsBands.kt` | `daniels_bands.rs` | Daniels weekly-mileage bands, long-run cap |
| `ProgressionRule.kt` | `progression_rule.rs` | build levels, rise caps, baseline run |
| `PlanType.kt` | `plan_type.rs` | RACE/BASE/MAINTENANCE/POST_RACE answers |
| `PlanGoal.kt` | `plan_goal.rs` | goal types, weeks, last day |
| `PostRace.kt` | `post_race.rs` | recovery days, shares, max runs |
| `GoalPrediction.kt` | `goal_prediction.rs` | predicted goal time, away adjustment |
| `RunSpikeGuard.kt` | `run_spike_guard.rs` | rolling single-run limit (**`withPostRace` pending** — needs `PlanIntent`) |
| `Anchor.kt` + `ManualRaceResult.kt` | `anchor.rs` | fitness anchor selection, normalisation, easy-run estimate |
| `DayAvailability.kt` | `availability.rs` | availability enum + day cap |
| `AvailabilityRules.kt` | `availability_rules.rs` | parse/effective/day rules |
| `HardDays.kt` + `WorkoutKind.kt` | `hard_days.rs` | race windows, hard-day classification |
| `PlanAvailability.kt` | `plan_availability.rs` | resolved availability (**core only** — `around` pending, needs `CalendarSpan`/`Availabilities`) |
| `GradedReturn.kt` + `ReturnWindow` + `ReturnShares` | `graded_return.rs` | graded return after time away (kinds, window, shares, caps, strides) |
| `GoalMove.kt` + `GoalBeforeLayoff.kt` + `GoalUpdate` | `goal_move.rs` | how time away moves a race goal |
| `DisplayDateParse.kt` | `display_date_parse.rs` | java.time-compatible `d MMM yyyy` / ISO date parser (**year-range deviation**, see DECISIONS) |
| `WeekLevels.kt` | `week_levels.rs` | plan week levels (build/peak/taper ladder) |
| `DownWeekMath.kt` | `down_week_math.rs` | down-week share + candidate selection (**`DownWeeks` object pending** — needs `PlanSpec`) |
| `NewTerritoryMath.kt` | `new_territory_math.rs` | new-territory cap + hold week (**`NewTerritory` object pending** — needs `PlanSpec`) |
| `LaterRaceDate.kt` | `later_race_date.rs` | later-race date shift |
| `LaterRaceNote.kt` | `later_race_note.rs` | later-race note message |
| `WorkoutEncodability.kt` | `workout_encodability.rs` | whether a workout can be written back out (amount + pace, stride/hill exempt) |
| `WorkoutEncoder.kt` | `workout_encoder.rs` | steps → intervals.icu workout text (**`Result`-returning**, see DECISIONS) |
| `TitleDeriver.kt` | `title_deriver.rs` | workout title from parsed steps (**`Result`-returning**, see DECISIONS) |
| `PlanIntent.kt` | `plan_intent.rs` | what a plan meant its weeks to be: return windows, run caps, exempt/held week indexes |

**Tests:** 162 unit tests mirroring the Kotlin `commonTest` cases, plus 1 Java differential-oracle integration
test (10,072 doubles). All pass.

## Pending

### Domain — calculation
- **`PlanGenerator.kt`** (2,126 lines) + `DanielsPlanBuilder.kt` + `SinglesPlanBuilder.kt` + `PlanContext` +
  `Layout` — the plan-building pipeline. **The largest remaining piece.** Its reading-side helpers are now
  ported (`WeekLevels`, `DownWeekMath`, `NewTerritoryMath`, `LaterRaceDate`, `LaterRaceNote`,
  `WorkoutEncodability`, `WorkoutEncoder`, `TitleDeriver`, `PlanIntent`); what remains is `PlanSpec`/`HeldDays`,
  the `DownWeeks`/`NewTerritory` objects, and the generator + method builders themselves.
- `PlanRequest.kt`, `PlanSpec.kt`, `PlanRequestValidator.kt` — request modelling and validation.
- `RulesEngine.kt`, `PlanVerifier.kt`, `Realigner.kt`, `RaceReadiness.kt` — rules, verification, realignment.
- `MoveCheck.kt`, `DeleteCheck.kt` — write-safety checks.
- `Availabilities.kt` (`resolve`/`resolveRange`) — needs `CalendarSpan`.
- `PlanAvailability.around` — the companion that resolves availability from `CalendarSpan`s; the struct and its
  query methods are ported (`plan_availability.rs`).
- `RunSpikeGuard.withPostRace` — needs `PlanIntent` (now ported).

### Domain — calendar
- `CalendarEvent.kt`, `CalendarSpan.kt`, `FolderCalendar.kt`, `CalendarWorkouts.kt`, `CalendarWorkoutEdits.kt`,
  `CalendarEventRanges.kt`, `CalendarPlanNotes.kt`, `CalendarConstants.kt` — the calendar domain.

### Data / I/O
- intervals.icu API client (`data/` layer: `Dtos.kt`, `PreferenceRecords.kt`, download/export).
- OAuth (`oauth/`).

### App / UI
- The 138 `ui/` files — screens, navigation, presentation. **Deliberately last**; the owner asked for logic
  first.
- The Tauri command surface grows as each domain piece lands.

### Parity harness (issue #22)
- `crates/wasm-core` and `apps/web` prove one Rust domain call through `wasm-bindgen` and a Svelte/Vite build.
- Golden fixtures (`tests/golden`), proptest suites, Playwright end-to-end tests.

## How to extend

1. Port the Kotlin file to a Rust module; map names one-to-one.
2. Mirror its `commonTest` cases as `#[cfg(test)]` tests; add a differential oracle where floats are involved.
3. Record any deviation in `DECISIONS.md`.
4. Add the Tauri command(s) that expose it, and note them here.
5. Add or extend the shared Wasm export when the web app needs the operation.