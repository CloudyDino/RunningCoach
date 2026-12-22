//! The shared weekly-volume progression rule — ProgressionRule.kt.
//!
//! Volumes are in the method unit (metres or seconds). `riseCapping` is a Kotlin `internal var` global toggled only
//! by tests that compare plans with main; it is a thread-local here, so a test that turns it off changes only the plans its own thread builds.

use std::cell::Cell;

use crate::constants::{METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::num::kotlin_round;
use crate::run_spike_guard::RunVolume;
use crate::volume_math::{self, VOLUME_EPSILON};
use crate::workout_model::{DistanceUnit, VolumeUnit};

/// The athlete volumes a plan's progression is built from (SPEC AC 40, 56, 65).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct ProgressionBasis {
    /// Null without recent runs.
    pub current_volume: Option<f64>,
    pub recent_longest_run: Option<f64>,
    /// A current volume the user typed, which floors the per-run baseline.
    pub current_volume_edited: bool,
    /// The biggest week of the past year (`Analytics.peakWeek12`), null without one.
    pub peak_week: Option<f64>,
    /// Dated, comparable runs in the 30 days before the plan request, in this basis's method unit.
    pub recent_runs: Vec<RunVolume>,
}

/// Weeks each build level is held before it rises (AC 47, 48).
pub const BUILD_HOLD_WEEKS: i32 = 4;

/// The shorter build hold a Daniels race plan may take when its 4-week holds fall short of the race's needs:
/// Daniels' Running Formula ch. 4 and ch. 13 hold a level "at least 3 or 4 weeks" before raising it.
pub const SHORT_BUILD_HOLD_WEEKS: i32 = 3;

/// Most per-session steps one build rise may add, however many runs a week (AC 47).
pub const MAX_BUILD_RISE_STEPS: i32 = 10;

/// The most a build rise may add, as a share of the week it rises from: 30% (user decision 2026-12-14). A rise is
/// the lesser of this and the per-session steps (`build_rise`); graded returns and recovery rebuilds are exempt.
pub const MAX_RISE_SHARE: f64 = 0.30;

thread_local! {
    /// Whether the generator applies `MAX_RISE_SHARE`; only a test that compares plans with main's turns it off.
    static RISE_CAPPING: Cell<bool> = const { Cell::new(true) };
}

pub fn rise_capping() -> bool {
    RISE_CAPPING.with(Cell::get)
}

pub fn set_rise_capping(value: bool) {
    RISE_CAPPING.with(|flag| flag.set(value));
}

/// Easy pace assumed for the Singles time step when no E band is known: an app default of 10:00/mi.
const DEFAULT_EASY_SEC_PER_MI: f64 = 600.0;

/// Whole rounding units (`rounding_unit`) a generated week may land under its target: each run is floored to whole
/// units, so a week falls short by under one unit, and the second unit is float headroom.
pub const ROUNDING_LOSS_UNITS: f64 = 2.0;

const TENTHS_PER_UNIT: f64 = 10.0;

/// Whole amount every generated run is sized in: a tenth of the plan's `distance_unit` for distance, a tenth of a
/// mile or of a kilometre (QA-6), a minute for time.
pub fn rounding_unit(unit: VolumeUnit, distance_unit: DistanceUnit) -> f64 {
    match unit {
        VolumeUnit::DistanceM => distance_unit.metres() / TENTHS_PER_UNIT,
        VolumeUnit::TimeSec => SECONDS_PER_MINUTE as f64,
    }
}

/// The rounding tolerance, 0.2 mi or 2 min: how far the generator's rounding may move a week from the volume the
/// progression rule gives it (`ROUNDING_LOSS_UNITS` × `rounding_unit`). It is the mile's, whatever the plan's unit:
/// a kilometre plan's tenths are smaller, so its rounding stays inside it too.
pub fn rounding_tolerance(unit: VolumeUnit) -> f64 {
    ROUNDING_LOSS_UNITS * rounding_unit(unit, DistanceUnit::MI)
}

/// `volume` in whole `rounding_unit`s of `unit`, floored, the floor a rule that caps a run to the unit takes
/// (SPEC AC 33, 34, 51, 124): a cap that is a whole unit in exact arithmetic stays it, not one unit short.
pub fn whole_units(volume: f64, unit: VolumeUnit, distance_unit: DistanceUnit) -> i32 {
    volume_math::whole_units(volume, rounding_unit(unit, distance_unit))
}

/// A limited day's `cap_sec` as the most a run that day may be, in whole `rounding_unit`s of `unit` (SPEC AC 51):
/// whole minutes, floored, or the distance at `e_slow_sec_per_mi`, the slow edge of the plan's E band, floored to
/// 0.1 of the plan's `distance_unit`.
pub fn cap_volume(
    cap_sec: i32,
    unit: VolumeUnit,
    e_slow_sec_per_mi: f64,
    distance_unit: DistanceUnit,
) -> i32 {
    match unit {
        VolumeUnit::TimeSec => whole_units(cap_sec as f64, unit, distance_unit),
        VolumeUnit::DistanceM => whole_units(
            cap_sec as f64 / e_slow_sec_per_mi * METERS_PER_MILE,
            unit,
            distance_unit,
        ),
    }
}

/// The unit's rounding step: one mile for distance, one minute for time.
pub fn volume_step(unit: VolumeUnit) -> f64 {
    match unit {
        VolumeUnit::DistanceM => METERS_PER_MILE,
        VolumeUnit::TimeSec => SECONDS_PER_MINUTE as f64,
    }
}

/// One run's share of a build rise: 1 mi for distance; for time, a mile at `easy_fast_sec_per_mi` (the E band's
/// fast bound) rounded to the nearest whole minute and at least one minute (AC 48).
pub fn per_session_step(unit: VolumeUnit, easy_fast_sec_per_mi: Option<f64>) -> f64 {
    match unit {
        VolumeUnit::DistanceM => METERS_PER_MILE,
        VolumeUnit::TimeSec => {
            let minutes = kotlin_round(
                easy_fast_sec_per_mi.unwrap_or(DEFAULT_EASY_SEC_PER_MI) / SECONDS_PER_MINUTE as f64,
            ) as i32;
            let minutes = minutes.max(1);
            (minutes * SECONDS_PER_MINUTE) as f64
        }
    }
}

/// Full-week levels for weeks 1..`build_weeks`, week 1 at `current`, with no ceiling or per-run guard: each level
/// is held `BUILD_HOLD_WEEKS` from the week it was first reached, then rises by the build step (AC 47, 48, 50; user
/// decision 2026-12-15, no regain toward a past volume). Empty when `build_weeks` is not positive.
///
/// Kotlin defaults: `build_hold_weeks = BUILD_HOLD_WEEKS`, `full_hold_above = null`, `rise_capped = true`.
pub fn levels(
    current: f64,
    runs_per_week: i32,
    per_session_step: f64,
    build_weeks: i32,
) -> Vec<f64> {
    levels_with(
        current,
        runs_per_week,
        per_session_step,
        build_weeks,
        BUILD_HOLD_WEEKS,
        None,
        true,
    )
}

/// `levels` with the Kotlin named parameters spelled out. A plan built with `build_hold_weeks` holds each build
/// level that long instead, but a level above `full_hold_above` (the past year's biggest week, `NewTerritory`) still
/// `BUILD_HOLD_WEEKS`. Each build rise is at most `MAX_RISE_SHARE` of the level it rises from, but in a Post-race
/// plan's rebuild, which is not `rise_capped`.
pub fn levels_with(
    current: f64,
    runs_per_week: i32,
    per_session_step: f64,
    build_weeks: i32,
    build_hold_weeks: i32,
    full_hold_above: Option<f64>,
    rise_capped: bool,
) -> Vec<f64> {
    let mut result: Vec<f64> = Vec::new();
    let mut level = current;
    let mut weeks_at_level = 0;
    for _ in 0..build_weeks {
        let hold = if full_hold_above.is_some_and(|above| level > above) {
            BUILD_HOLD_WEEKS
        } else {
            build_hold_weeks
        };
        let allowed = allowed_after_with(
            level,
            weeks_at_level,
            runs_per_week,
            per_session_step,
            hold,
            rise_capped,
        );
        if allowed != level {
            level = allowed;
            weeks_at_level = 0;
        }
        result.push(level);
        weeks_at_level += 1;
    }
    result
}

/// The most the next week may reach after `weeks_at_level` weeks at `level`: `level` itself until its
/// `build_hold_weeks` are done, then one build rise more (AC 47, 48). `levels` and rule 1 both step through it.
/// Kotlin defaults: `build_hold_weeks = BUILD_HOLD_WEEKS`, `rise_capped = true`.
pub fn allowed_after(
    level: f64,
    weeks_at_level: i32,
    runs_per_week: i32,
    per_session_step: f64,
) -> f64 {
    allowed_after_with(
        level,
        weeks_at_level,
        runs_per_week,
        per_session_step,
        BUILD_HOLD_WEEKS,
        true,
    )
}

/// `allowed_after` with the Kotlin named parameters spelled out.
pub fn allowed_after_with(
    level: f64,
    weeks_at_level: i32,
    runs_per_week: i32,
    per_session_step: f64,
    build_hold_weeks: i32,
    rise_capped: bool,
) -> f64 {
    if weeks_at_level >= build_hold_weeks {
        level
            + if rise_capped {
                build_rise_from(runs_per_week, per_session_step, level)
            } else {
                build_rise(runs_per_week, per_session_step)
            }
    } else {
        level
    }
}

/// The per-run cap plus one per-session step: no run may be longer than this (AC 56).
pub fn per_run_limit(
    recent_baseline: f64,
    earlier_plan_longest: f64,
    per_session_step: f64,
) -> f64 {
    recent_baseline.max(earlier_plan_longest) + per_session_step
}

/// The recent-run baseline: `recent_longest`, but when it is absent or `floor` is set (an edited current volume),
/// at least `current` ÷ `runs_per_week` rounded to `rounding_step` (AC 56); and always at least `minimum_run`, the
/// method's shortest run, so a low current volume or a short recent run still allows runs a plan can hold.
pub fn baseline_run(
    recent_longest: Option<f64>,
    current: f64,
    runs_per_week: i32,
    floor: bool,
    rounding_step: f64,
    minimum_run: f64,
) -> f64 {
    if let Some(longest) = recent_longest {
        if !floor {
            return longest.max(minimum_run);
        }
    }
    let share = (kotlin_round(current / runs_per_week as f64 / rounding_step) as i32) as f64
        * rounding_step;
    recent_longest.unwrap_or(0.0).max(share).max(minimum_run)
}

/// Whether a race of `race_volume` is left out of its week's volume where the ceiling is checked (the generator and
/// rule 1), and a race other than the goal race where the Daniels taper is (`shape_volume`, which always leaves the
/// goal race out): it is longer than the athlete's `current_volume` week, so the plan builds toward the race rather
/// than around it. False without a current volume.
pub fn race_left_out_of_volume(race_volume: f64, current_volume: Option<f64>) -> bool {
    current_volume.is_some_and(|current| race_volume > current)
}

/// The most a full week may hold after a full week of `previous` that it rises from by a build rise: `previous`
/// plus `MAX_RISE_SHARE` of it.
pub fn rise_cap(previous: f64) -> f64 {
    previous * (1.0 + MAX_RISE_SHARE)
}

/// One build rise: a `per_session_step` per weekly run, at most `MAX_BUILD_RISE_STEPS` of them (AC 47).
pub fn build_rise(runs_per_week: i32, per_session_step: f64) -> f64 {
    runs_per_week.min(MAX_BUILD_RISE_STEPS) as f64 * per_session_step
}

/// One build rise from a level of `from`: `build_rise`, but no more than `MAX_RISE_SHARE` of `from`. Steps that
/// come to that share but for float rounding stay the steps, so a plan whose rises never pass it is built as before
/// the cap.
pub fn build_rise_from(runs_per_week: i32, per_session_step: f64, from: f64) -> f64 {
    let steps = build_rise(runs_per_week, per_session_step);
    let share = rise_cap(from) - from;
    if steps <= share + VOLUME_EPSILON {
        steps
    } else {
        share
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rounding_unit_and_tolerance() {
        assert_eq!(
            rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI),
            160.9344
        );
        assert_eq!(
            rounding_unit(VolumeUnit::DistanceM, DistanceUnit::KM),
            100.0
        );
        assert_eq!(rounding_unit(VolumeUnit::TimeSec, DistanceUnit::MI), 60.0);
        // The tolerance is the mile's whatever the plan's unit.
        assert!((rounding_tolerance(VolumeUnit::DistanceM) - 321.8688).abs() < 1e-9);
        assert!((rounding_tolerance(VolumeUnit::TimeSec) - 120.0).abs() < 1e-9);
    }

    #[test]
    fn cap_volume_floors_to_whole_units() {
        // 3600 s capped on a distance plan at a 600 s/mi slow edge: 3600/600*1609.344 = 9656.064 m -> 60 tenths.
        assert_eq!(
            cap_volume(3600, VolumeUnit::DistanceM, 600.0, DistanceUnit::MI),
            60
        );
        // Time plan: whole minutes floored.
        assert_eq!(
            cap_volume(3600, VolumeUnit::TimeSec, 600.0, DistanceUnit::MI),
            60
        );
        assert_eq!(
            cap_volume(3599, VolumeUnit::TimeSec, 600.0, DistanceUnit::MI),
            59
        );
    }

    #[test]
    fn volume_step_matches_kotlin() {
        assert_eq!(volume_step(VolumeUnit::DistanceM), 1609.344);
        assert_eq!(volume_step(VolumeUnit::TimeSec), 60.0);
    }

    #[test]
    fn per_session_step_matches_kotlin() {
        assert_eq!(per_session_step(VolumeUnit::DistanceM, None), 1609.344);
        // 600 s/mi -> 10 min -> 600 s.
        assert_eq!(per_session_step(VolumeUnit::TimeSec, Some(600.0)), 600.0);
        // 570 s/mi -> 9.5 -> 10 (tie toward +inf) -> 600 s.
        assert_eq!(per_session_step(VolumeUnit::TimeSec, Some(570.0)), 600.0);
        // 540 s/mi -> 9 min -> 540 s.
        assert_eq!(per_session_step(VolumeUnit::TimeSec, Some(540.0)), 540.0);
        // Unknown easy pace defaults to 600 s/mi.
        assert_eq!(per_session_step(VolumeUnit::TimeSec, None), 600.0);
        // A fast edge under a minute still gives at least one minute.
        assert_eq!(per_session_step(VolumeUnit::TimeSec, Some(30.0)), 60.0);
    }

    #[test]
    fn levels_hold_then_rise() {
        // 4 runs at 1 mi steps from 10 mi, 8 build weeks, default hold 4:
        // weeks 1-4 at 10, then +4 per week (capped at 30% of level: 10*0.3=3 < 4 -> share wins).
        let result = levels(10.0, 4, 1609.344, 8);
        assert_eq!(result.len(), 8);
        assert_eq!(result[0], 10.0);
        assert_eq!(result[3], 10.0);
        // The rise is the lesser of 4 mi and 30% of 10 = 3 mi.
        assert!((result[4] - 13.0).abs() < 1e-9, "result[4]={}", result[4]);
        // Empty for a non-positive build.
        assert!(levels(10.0, 4, 1609.344, 0).is_empty());
        assert!(levels(10.0, 4, 1609.344, -1).is_empty());
    }

    #[test]
    fn levels_full_hold_above_forces_the_long_hold() {
        // current 15 is above full_hold_above 12, so it is held BUILD_HOLD_WEEKS (4) even though the plan's
        // build_hold_weeks is the short 3: weeks 1-4 stay at 15, then the rise (capped at 30% of 15 = 4.5) gives 19.5.
        let result = levels_with(
            15.0,
            4,
            1609.344,
            8,
            SHORT_BUILD_HOLD_WEEKS,
            Some(12.0),
            true,
        );
        assert_eq!(result[0], 15.0);
        assert_eq!(result[1], 15.0);
        assert_eq!(result[2], 15.0);
        assert_eq!(result[3], 15.0); // the 4th week is still held: the long hold applies above 12
        assert!((result[4] - 19.5).abs() < 1e-9, "result[4]={}", result[4]);
        // Below full_hold_above the short hold applies: weeks_at_level reaches 3 at index 3 and 3 >= 3, so index 3
        // is the first risen week: 10 + min(4 mi, 30% of 10 = 3) = 13.
        let short = levels_with(
            10.0,
            4,
            1609.344,
            8,
            SHORT_BUILD_HOLD_WEEKS,
            Some(12.0),
            true,
        );
        assert_eq!(short[0], 10.0);
        assert_eq!(short[1], 10.0);
        assert_eq!(short[2], 10.0);
        assert!((short[3] - 13.0).abs() < 1e-9, "short[3]={}", short[3]);
    }

    #[test]
    fn allowed_after_steps_past_the_hold() {
        assert_eq!(allowed_after(10.0, 3, 4, 1609.344), 10.0);
        let risen = allowed_after(10.0, 4, 4, 1609.344);
        assert!(risen > 10.0);
        // Uncapped rise: 4 steps of 1 mi.
        assert!(
            (allowed_after_with(10.0, 4, 4, 1609.344, 4, false) - 10.0 - 4.0 * 1609.344).abs()
                < 1e-9
        );
    }

    #[test]
    fn per_run_limit_and_baseline() {
        assert_eq!(per_run_limit(10.0, 12.0, 1.0), 13.0);
        assert_eq!(per_run_limit(12.0, 10.0, 1.0), 13.0);
        // Recent longest without a floor.
        assert_eq!(baseline_run(Some(8.0), 10.0, 4, false, 1.0, 2.0), 8.0);
        // Floor set: at least current/runs rounded to the step.
        assert_eq!(baseline_run(Some(8.0), 40.0, 4, true, 1.0, 2.0), 10.0);
        // No recent run: at least the share and the minimum.
        assert_eq!(baseline_run(None, 40.0, 4, false, 1.0, 2.0), 10.0);
        assert_eq!(baseline_run(None, 4.0, 4, false, 1.0, 2.0), 2.0);
    }

    #[test]
    fn race_left_out_and_rise_cap() {
        assert!(race_left_out_of_volume(12.0, Some(10.0)));
        assert!(!race_left_out_of_volume(10.0, Some(10.0)));
        assert!(!race_left_out_of_volume(12.0, None));
        assert!((rise_cap(10.0) - 13.0).abs() < 1e-9);
    }

    #[test]
    fn build_rise_caps_at_ten_steps_and_at_the_share() {
        assert_eq!(build_rise(4, 1.0), 4.0);
        assert_eq!(build_rise(20, 1.0), 10.0);
        // The share of 10 is 3: steps of 4 are capped to 3.
        assert!((build_rise_from(4, 1.0, 10.0) - 3.0).abs() < 1e-9);
        // Steps that come to the share but for float rounding stay the steps.
        let from = 10.0 / 3.0; // share = 1.0 exactly? 10/3*0.3 = 1.0 (float); steps of 1 <= share+eps -> steps.
        assert!((build_rise_from(1, 1.0, from) - 1.0).abs() < 1e-9);
    }
}
