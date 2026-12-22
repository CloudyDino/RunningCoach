//! The graded return after time away — GradedReturn.kt (with `ReturnWindow` and the `ReturnShares` constants).
//!
//! Shared by rule 0, the generator, the Away card and realignment so a layoff gets the same caps from each:
//! easy-only after 3–5 days, halves at 50% then 75% after 6–28 days, thirds at 33%, 50% then 75% after more
//! (Daniels' Running Formula ch. 9).
//!
//! Kotlin's two overloaded `cap` functions become `cap` (window + date) and `cap_from_share` (the pure share maths);
//! the `ReturnShares` object's two constants are inlined as `HALF_SHARE`/`THREE_QUARTER_SHARE`.

use chrono::{Duration, NaiveDate};
use std::collections::{BTreeMap, BTreeSet};

use crate::date_stretch::{days_between, DateStretch};
use crate::progression_rule;
use crate::workout_model::{DistanceUnit, VolumeUnit};

/// How the days after an away stretch or a layoff are run (SPEC D4, D5).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReturnKind {
    None,
    EasyOnly,
    Halves,
    Thirds,
}

/// The return window after `stretch`: as many days as the stretch, from the day after it.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ReturnWindow {
    pub stretch: DateStretch,
}

impl ReturnWindow {
    pub fn kind(&self) -> ReturnKind {
        kind(self.stretch.days())
    }

    pub fn first(&self) -> NaiveDate {
        self.stretch.last + Duration::days(1)
    }

    pub fn last(&self) -> NaiveDate {
        self.stretch.last + Duration::days(self.stretch.days() as i64)
    }

    pub fn covers(&self, date: NaiveDate) -> bool {
        date >= self.first() && date <= self.last()
    }

    /// `date`'s day of the window, 1 on `first`.
    pub fn day_number(&self, date: NaiveDate) -> i32 {
        days_between(self.first(), date) + 1
    }
}

/// The shortest stretch whose return is easy running only.
pub const EASY_ONLY_MIN_DAYS: i32 = 3;
/// The shortest stretch that is a layoff, with capped return runs.
pub const LAYOFF_MIN_DAYS: i32 = 6;
/// A stretch longer than this returns in thirds.
pub const THIRDS_AFTER_DAYS: i32 = 28;

/// A third of the pre-break week (`THIRD_SHARE`), and the `ReturnShares` half / three-quarters constants.
const THIRD_SHARE: f64 = 0.33;
pub(crate) const HALF_SHARE: f64 = 0.50;
const THREE_QUARTER_SHARE: f64 = 0.75;

const HALVES: i32 = 2;
const THIRDS: i32 = 3;

/// The return kind for a stretch of `stretch_days`.
pub fn kind(stretch_days: i32) -> ReturnKind {
    if stretch_days < EASY_ONLY_MIN_DAYS {
        ReturnKind::None
    } else if stretch_days < LAYOFF_MIN_DAYS {
        ReturnKind::EasyOnly
    } else if stretch_days <= THIRDS_AFTER_DAYS {
        ReturnKind::Halves
    } else {
        ReturnKind::Thirds
    }
}

/// The return window after `stretch`; None for a stretch too short to have one (1–2 days).
pub fn window(stretch: DateStretch) -> Option<ReturnWindow> {
    let w = ReturnWindow { stretch };
    if w.kind() != ReturnKind::None {
        Some(w)
    } else {
        None
    }
}

/// The share of the pre-break week a run on `date` may take: halves split at day ⌈d/2⌉, thirds at ⌈d/3⌉ and
/// ⌈2d/3⌉. None outside the window and in an easy-only window, whose runs keep their volume.
pub fn share(w: &ReturnWindow, date: NaiveDate) -> Option<f64> {
    if !w.covers(date) {
        return None;
    }
    let day = w.day_number(date);
    let d = w.stretch.days();
    Some(match w.kind() {
        ReturnKind::None | ReturnKind::EasyOnly => return None,
        ReturnKind::Halves => {
            if day <= ceil_div(d, HALVES) {
                HALF_SHARE
            } else {
                THREE_QUARTER_SHARE
            }
        }
        ReturnKind::Thirds => {
            if day <= ceil_div(d, THIRDS) {
                THIRD_SHARE
            } else if day <= ceil_div(2 * d, THIRDS) {
                HALF_SHARE
            } else {
                THREE_QUARTER_SHARE
            }
        }
    })
}

/// The most a run on `date` may be, in whole `rounding_unit`s of the plan's `distance_unit`: `v_pre` × its `share`
/// ÷ `runs_per_week`, floored; None with no share.
#[allow(clippy::too_many_arguments)]
pub fn cap(
    w: &ReturnWindow,
    date: NaiveDate,
    v_pre: f64,
    runs_per_week: i32,
    volume_unit: VolumeUnit,
    distance_unit: DistanceUnit,
) -> Option<i32> {
    share(w, date).map(|s| cap_from_share(s, v_pre, runs_per_week, volume_unit, distance_unit))
}

/// The most a run with `share` of the pre-break week may be, in whole units of the plan's `distance_unit`:
/// `v_pre` × `share` ÷ `runs_per_week`, floored.
pub fn cap_from_share(
    share: f64,
    v_pre: f64,
    runs_per_week: i32,
    volume_unit: VolumeUnit,
    distance_unit: DistanceUnit,
) -> i32 {
    progression_rule::whole_units(
        v_pre * share / runs_per_week as f64,
        volume_unit,
        distance_unit,
    )
}

/// V_pre for a stretch beginning in week `stretch_week` (SPEC AC 35): the volume, in `volumes` by week index, of
/// the last week before it that is not one of the `held_weeks`; None with none, for the caller's fallback.
pub fn v_pre(
    volumes: &BTreeMap<i32, f64>,
    stretch_week: i32,
    held_weeks: &BTreeSet<i32>,
) -> Option<f64> {
    volumes
        .iter()
        .filter(|(k, _)| **k < stretch_week && !held_weeks.contains(k))
        .max_by_key(|(k, _)| **k)
        .map(|(_, v)| *v)
}

/// Whether a run on `date` may carry strides: only in the last third of a thirds window.
pub fn strides_allowed(w: &ReturnWindow, date: NaiveDate) -> bool {
    w.kind() == ReturnKind::Thirds && share(w, date) == Some(THREE_QUARTER_SHARE)
}

fn ceil_div(value: i32, divisor: i32) -> i32 {
    value / divisor + if value % divisor > 0 { 1 } else { 0 }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::workout_model::{DistanceUnit, VolumeUnit};
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    fn stretch(first: NaiveDate, last: NaiveDate) -> DateStretch {
        DateStretch::new(first, last)
    }

    #[test]
    fn kind_boundaries() {
        assert_eq!(kind(1), ReturnKind::None);
        assert_eq!(kind(2), ReturnKind::None);
        assert_eq!(kind(3), ReturnKind::EasyOnly);
        assert_eq!(kind(5), ReturnKind::EasyOnly);
        assert_eq!(kind(6), ReturnKind::Halves);
        assert_eq!(kind(28), ReturnKind::Halves);
        assert_eq!(kind(29), ReturnKind::Thirds);
    }

    #[test]
    fn window_is_null_for_short_stretch() {
        assert!(window(stretch(d(2026, 11, 1), d(2026, 11, 2))).is_none());
        assert!(window(stretch(d(2026, 11, 1), d(2026, 11, 3))).is_some());
    }

    #[test]
    fn window_spans_stretch_length_from_day_after() {
        let w = window(stretch(d(2026, 11, 1), d(2026, 11, 6))).unwrap(); // 6 days
        assert_eq!(w.first(), d(2026, 11, 7));
        assert_eq!(w.last(), d(2026, 11, 12)); // last + 6 days
        assert_eq!(w.stretch.days(), 6);
    }

    #[test]
    fn halves_split_at_midpoint() {
        // 6-day stretch: halves, days 1-3 at 50%, days 4-6 at 75%.
        let w = window(stretch(d(2026, 11, 1), d(2026, 11, 6))).unwrap();
        assert_eq!(share(&w, d(2026, 11, 7)), Some(0.50)); // day 1
        assert_eq!(share(&w, d(2026, 11, 9)), Some(0.50)); // day 3 (ceil(6/2)=3)
        assert_eq!(share(&w, d(2026, 11, 10)), Some(0.75)); // day 4
        assert_eq!(share(&w, d(2026, 11, 12)), Some(0.75)); // day 6
    }

    #[test]
    fn thirds_split_at_thirds() {
        // 30-day stretch (> 28): thirds, days 1-10 at 33%, 11-20 at 50%, 21-30 at 75%.
        let w = window(stretch(d(2026, 11, 1), d(2026, 11, 30))).unwrap();
        assert_eq!(w.kind(), ReturnKind::Thirds);
        assert_eq!(share(&w, d(2026, 12, 1)), Some(0.33)); // day 1
        assert_eq!(share(&w, d(2026, 12, 10)), Some(0.33)); // day 10 (ceil(30/3)=10)
        assert_eq!(share(&w, d(2026, 12, 11)), Some(0.50)); // day 11
        assert_eq!(share(&w, d(2026, 12, 20)), Some(0.50)); // day 20 (ceil(60/3)=20)
        assert_eq!(share(&w, d(2026, 12, 21)), Some(0.75)); // day 21
        assert_eq!(share(&w, d(2026, 12, 30)), Some(0.75)); // day 30
    }

    #[test]
    fn easy_only_and_outside_window_have_no_share() {
        let easy = window(stretch(d(2026, 11, 1), d(2026, 11, 3))).unwrap(); // 3 days, easy-only
        assert_eq!(share(&easy, d(2026, 11, 4)), None);
        let halves = window(stretch(d(2026, 11, 1), d(2026, 11, 6))).unwrap();
        assert_eq!(share(&halves, d(2026, 11, 6)), None); // before window
        assert_eq!(share(&halves, d(2026, 11, 13)), None); // after window
    }

    #[test]
    fn cap_floors_share_times_vpre_over_runs() {
        // 7-day stretch; week = 20 mi. Last day share 0.75: 20*0.75/4 = 3.75 mi -> 3.7 mi = 37 units of 0.1 mi.
        let w = window(stretch(d(2027, 3, 1), d(2027, 3, 7))).unwrap();
        let week = 20.0 * crate::constants::METERS_PER_MILE;
        let last = cap(
            &w,
            w.last(),
            week,
            4,
            VolumeUnit::DistanceM,
            DistanceUnit::MI,
        );
        assert_eq!(last, Some(37));
        // First day share 0.50: 20*0.5/4 = 2.5 mi = 25 units.
        let first = cap(
            &w,
            w.first(),
            week,
            4,
            VolumeUnit::DistanceM,
            DistanceUnit::MI,
        );
        assert_eq!(first, Some(25));
        // Time: 200 min * 0.75 / 4 = 37.5 min -> 37 whole minutes (units of 60 s).
        let t = cap(
            &w,
            w.last(),
            200.0 * 60.0,
            4,
            VolumeUnit::TimeSec,
            DistanceUnit::MI,
        );
        assert_eq!(t, Some(37));
        // A day with no share (outside the window) caps to None.
        assert_eq!(
            cap(
                &w,
                w.first() - chrono::Duration::days(1),
                week,
                4,
                VolumeUnit::DistanceM,
                DistanceUnit::MI
            ),
            None
        );
    }

    #[test]
    fn v_pre_picks_last_unheld_week_before_stretch() {
        let mut volumes = BTreeMap::new();
        volumes.insert(1, 10.0);
        volumes.insert(2, 20.0);
        volumes.insert(3, 30.0);
        volumes.insert(4, 40.0);
        let held = BTreeSet::from([3]);
        // Last week < 4 that is not held: week 2 (week 3 is held).
        assert_eq!(v_pre(&volumes, 4, &held), Some(20.0));
        // No held weeks: week 3.
        assert_eq!(v_pre(&volumes, 4, &BTreeSet::new()), Some(30.0));
        // Nothing before: None.
        assert_eq!(v_pre(&volumes, 1, &BTreeSet::new()), None);
    }

    #[test]
    fn strides_allowed_only_in_last_third_of_thirds() {
        let w = window(stretch(d(2026, 11, 1), d(2026, 11, 30))).unwrap(); // 30 days, thirds
        assert!(!strides_allowed(&w, d(2026, 12, 1))); // day 1, 33%
        assert!(!strides_allowed(&w, d(2026, 12, 11))); // day 11, 50%
        assert!(strides_allowed(&w, d(2026, 12, 21))); // day 21, 75%
                                                       // An easy-only window never allows strides.
        let easy = window(stretch(d(2026, 11, 1), d(2026, 11, 3))).unwrap();
        assert!(!strides_allowed(&easy, d(2026, 11, 4)));
    }

    #[test]
    fn ceil_div_rounds_up() {
        assert_eq!(ceil_div(6, 2), 3);
        assert_eq!(ceil_div(7, 2), 4);
        assert_eq!(ceil_div(9, 3), 3);
        assert_eq!(ceil_div(10, 3), 4);
        assert_eq!(ceil_div(1, 3), 1);
    }
}
