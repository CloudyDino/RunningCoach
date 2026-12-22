//! Daniels' limits on a generated Daniels plan's runs and his weekly-mileage bands — DanielsBands.kt.

use crate::constants::{METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::num::KotlinSum;
use crate::progression_rule;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_model::VolumeUnit;

pub const STARTER_BELOW_MILES: f64 = 25.0;
pub const UPPER_FROM_MILES: f64 = 40.0;
pub const STARTER_BELOW_M: f64 = STARTER_BELOW_MILES * METERS_PER_MILE;
pub const UPPER_FROM_M: f64 = UPPER_FROM_MILES * METERS_PER_MILE;
pub const UPPER_LONG_RUN_SHARE: f64 = 0.25;
pub const MAX_RUN_SEC: f64 = 150.0 * SECONDS_PER_MINUTE as f64;
pub const UPPER_SHARE_MIN_RUNS: i32 = 4;
pub const MIN_T_WORK_M: f64 = 3.0 * METERS_PER_MILE;

/// `MAX_RUN_SEC` at `easy_slow_sec_per_mi`, in metres: Daniels' longest run at the runner's easy pace.
pub fn pace_max_run(easy_slow_sec_per_mi: f64) -> f64 {
    MAX_RUN_SEC / easy_slow_sec_per_mi * METERS_PER_MILE
}

/// The longest run a plan of `runs_per_week` runs from a `current_volume` week holds, in metres: `pace_max_run`,
/// or, where that many runs of it fall short of the current volume, an even share of it, which the plan never builds
/// below.
pub fn max_run(easy_slow_sec_per_mi: f64, current_volume: f64, runs_per_week: i32) -> f64 {
    pace_max_run(easy_slow_sec_per_mi).max(current_volume / runs_per_week as f64)
}

/// Whether a long run of `run` keeps a Daniels plan's cap of `max_run` metres in its week of `week_runs` metres,
/// the run included, `capped_runs` of them held to a day's cap counting as runs fewer: never past `max_run`, and in
/// a week of `UPPER_FROM_M` or more with at least `UPPER_SHARE_MIN_RUNS` other runs, within `UPPER_LONG_RUN_SHARE`
/// of it, where `upper_share`: the generator leaves a race plan's taper and race weeks out when it weighs whether a
/// layout fits, as they shrink around a kept long run. True with no cap (a plan from before it was stored, or of
/// another method).
pub fn long_run_keeps_cap(
    run: f64,
    week_runs: &[f64],
    capped_runs: i32,
    max_run: Option<f64>,
    upper_share: bool,
) -> bool {
    let max_run = match max_run {
        Some(max_run) => max_run,
        None => return true,
    };
    if run > max_run + VOLUME_EPSILON {
        return false;
    }
    let week: f64 = week_runs.iter().kotlin_sum();
    if !upper_share || week < UPPER_FROM_M - VOLUME_EPSILON {
        return true;
    }
    week_runs.len() as i32 - capped_runs < UPPER_SHARE_MIN_RUNS
        || run
            <= UPPER_LONG_RUN_SHARE * week
                + progression_rule::rounding_tolerance(VolumeUnit::DistanceM)
                + VOLUME_EPSILON
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn constants_match_kotlin() {
        assert_eq!(STARTER_BELOW_MILES, 25.0);
        assert_eq!(UPPER_FROM_MILES, 40.0);
        assert!((STARTER_BELOW_M - 25.0 * 1609.344).abs() < 1e-9);
        assert!((UPPER_FROM_M - 40.0 * 1609.344).abs() < 1e-9);
        assert_eq!(UPPER_LONG_RUN_SHARE, 0.25);
        assert_eq!(MAX_RUN_SEC, 9000.0);
        assert_eq!(UPPER_SHARE_MIN_RUNS, 4);
        assert!((MIN_T_WORK_M - 3.0 * 1609.344).abs() < 1e-9);
    }

    #[test]
    fn pace_max_run_and_max_run() {
        // 9000 s at a 600 s/mi slow edge: 9000/600*1609.344 = 24140.16 m.
        assert!((pace_max_run(600.0) - 24140.16).abs() < 1e-6);
        // max_run never builds below the current volume's even share: with a 120 mi week and 4 runs, the even
        // share (30 mi) is above pace_max_run (15.02 mi), so it wins.
        assert!((max_run(600.0, 120.0 * 1609.344, 4) - 30.0 * 1609.344).abs() < 1e-6);
        // With a small current week, pace_max_run wins.
        assert!((max_run(600.0, 10.0 * 1609.344, 4) - 24140.16).abs() < 1e-6);
    }

    #[test]
    fn long_run_keeps_cap_matches_kotlin() {
        // No cap: always true.
        assert!(long_run_keeps_cap(100.0, &[100.0], 0, None, true));
        // Over the cap: false.
        assert!(!long_run_keeps_cap(
            25000.0,
            &[25000.0],
            0,
            Some(24140.16),
            true
        ));
        // Under the cap in a small week: true.
        assert!(long_run_keeps_cap(
            10000.0,
            &[10000.0, 8000.0],
            0,
            Some(24140.16),
            true
        ));
        // A 40+ mi week with 4+ runs: within 25% of the week (75 mi total -> 18.75 mi share).
        let week = vec![
            45.0 * 1609.344,
            10.0 * 1609.344,
            10.0 * 1609.344,
            10.0 * 1609.344,
        ];
        let cap = 45.0 * 1609.344;
        // 11.25 mi is under the 18.75 mi share: passes.
        assert!(long_run_keeps_cap(
            11.25 * 1609.344,
            &week,
            0,
            Some(cap),
            true
        ));
        // 20 mi is over the share + tolerance: fails.
        assert!(!long_run_keeps_cap(
            20.0 * 1609.344,
            &week,
            0,
            Some(cap),
            true
        ));
        // Fewer than 4 uncapped runs: the share does not apply.
        assert!(long_run_keeps_cap(
            20.0 * 1609.344,
            &week,
            2,
            Some(cap),
            true
        ));
        // upperShare false: the share does not apply.
        assert!(long_run_keeps_cap(
            20.0 * 1609.344,
            &week,
            0,
            Some(cap),
            false
        ));
    }
}
