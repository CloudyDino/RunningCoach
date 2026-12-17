//! The athlete's recent running pattern — RecentRunPattern.kt.
//!
//! The desktop infers the athlete's weekly running pattern from completed, unrestricted weeks.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, NaiveDate};

use crate::calendar_math;
use crate::calendar_span::CalendarSpan;
use crate::num;
use crate::plan_generator::DayNum;
use crate::run_activity::RunActivity;
use crate::volume_history;
use crate::week_volume;

/// How the athlete has been running: weekly frequency, usual run days and usual long-run day.
#[derive(Debug, Clone, PartialEq)]
pub struct RunPattern {
    pub runs_per_week: i32,
    pub run_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
}

/// The runs per week a plan may have (SPEC "Generator input limits and constraints").
///
/// Kotlin's `internal val PLAN_RUNS_PER_WEEK = 3..7`.
pub fn plan_runs_per_week() -> std::ops::RangeInclusive<i32> {
    3..=7
}

/// The weeks the pattern scan covers, as Kotlin's `internal const val RUN_PATTERN_WEEKS = 8L`.
pub const RUN_PATTERN_WEEKS: i64 = 8;

/// The fewest usable weeks the inference needs; below it there is nothing to read.
const RUN_PATTERN_MIN_WEEKS: usize = 3;

/// The share of the usable weeks a weekday run on in to count as a run day.
const RUN_DAY_SHARE: f64 = 0.25;

/// The athlete's [`RunPattern`] from the [`RUN_PATTERN_WEEKS`] completed weeks before `today`'s week,
/// counting at most one run a day. A week overlapping a LIMITED or UNAVAILABLE one of `spans` (AC 16),
/// or without a run, says nothing about the habit and is left out; None with fewer than
/// [`RUN_PATTERN_MIN_WEEKS`] weeks left. Runs per week is the median of their run days, rounded
/// half-up into the range a plan takes. A weekday run on in at least [`RUN_DAY_SHARE`] of the weeks is
/// a run day, as is the long-run day, the weekday that most often holds a week's longest run (the
/// latest of equal ones, in a week and between weekdays); too few run days for the runs a week are
/// topped up with the most-run other weekdays.
pub fn recent_run_pattern(
    activities: &[RunActivity],
    today: NaiveDate,
    spans: &[CalendarSpan],
) -> Option<RunPattern> {
    let current_week = calendar_math::monday_on_or_before(today);
    let from = current_week - chrono::Duration::weeks(RUN_PATTERN_WEEKS);
    // Each dated run's largest distance, in the window, at most one run a day.
    let mut days: BTreeMap<NaiveDate, f64> = BTreeMap::new();
    for activity in activities
        .iter()
        .filter(|a| week_volume::counts_for_volume(a))
    {
        let date = activity.start_date_local.date();
        if date >= from && date < current_week {
            let entry = days.entry(date).or_insert(0.0);
            *entry = entry.max(activity.distance_m.unwrap_or(0.0));
        }
    }
    // The weeks by their Monday, unrestricted ones only. Kotlin groups by first-seen Monday; a
    // BTreeMap reads them in calendar order, and nothing below depends on the week order.
    let mut by_week: BTreeMap<NaiveDate, Vec<(NaiveDate, f64)>> = BTreeMap::new();
    for (date, distance) in &days {
        by_week
            .entry(calendar_math::monday_on_or_before(*date))
            .or_default()
            .push((*date, *distance));
    }
    let weeks: Vec<Vec<(NaiveDate, f64)>> = by_week
        .into_iter()
        .filter(|(monday, _)| !volume_history::restricted(spans, *monday))
        .map(|(_, runs)| runs)
        .collect();
    if weeks.len() < RUN_PATTERN_MIN_WEEKS {
        return None;
    }
    let mut counts: Vec<usize> = weeks.iter().map(|week| week.len()).collect();
    counts.sort();
    let median =
        (counts[(counts.len() - 1) / 2] + counts[counts.len() / 2]) as f64 / 2.0;
    // Kotlin's roundToInt rounds ties toward positive infinity.
    let runs_per_week = (num::kotlin_round(median) as i32).clamp(
        *plan_runs_per_week().start(),
        *plan_runs_per_week().end(),
    );
    // Each week's longest run: the largest volume, the latest of equal ones.
    let long_runs: Vec<NaiveDate> = weeks
        .iter()
        .map(|week| {
            week.iter()
                .max_by(|a, b| {
                    a.1.partial_cmp(&b.1)
                        .unwrap_or(std::cmp::Ordering::Equal)
                        .then_with(|| a.0.cmp(&b.0))
                })
                .map(|(date, _)| *date)
                .expect("a week holds at least one run")
        })
        .collect();
    // The weekday that most often holds a week's longest run: the most frequent, the latest of equal
    // counts. Kotlin groups by first-seen weekday; a BTreeMap reads them in calendar order.
    let mut by_day: BTreeMap<DayNum, Vec<NaiveDate>> = BTreeMap::new();
    for date in &long_runs {
        by_day
            .entry(date.weekday().num_days_from_monday() as DayNum)
            .or_default()
            .push(*date);
    }
    let long_run_day = by_day
        .into_iter()
        .max_by(|a, b| {
            let a_latest = a.1.iter().max().expect("a group holds at least one date");
            let b_latest = b.1.iter().max().expect("a group holds at least one date");
            a.1.len().cmp(&b.1.len()).then_with(|| a_latest.cmp(b_latest))
        })
        .map(|(day, _)| day)
        .expect("there is at least one long run");
    let mut weeks_run_on: BTreeMap<DayNum, usize> = BTreeMap::new();
    for week in &weeks {
        for (date, _) in week {
            *weeks_run_on
                .entry(date.weekday().num_days_from_monday() as DayNum)
                .or_default() += 1;
        }
    }
    let share = RUN_DAY_SHARE * weeks.len() as f64;
    let mut usual: BTreeSet<DayNum> = (0..7)
        .filter(|&day| *weeks_run_on.get(&day).unwrap_or(&0) as f64 >= share)
        .collect();
    usual.insert(long_run_day);
    // The most-run other weekdays, calendar order on equal counts, as Kotlin's stable
    // sortedByDescending over DayOfWeek.entries is.
    let mut top_up: Vec<DayNum> = (0..7)
        .filter(|day| !usual.contains(day))
        .collect();
    top_up.sort_by(|a, b| {
        weeks_run_on
            .get(b)
            .unwrap_or(&0)
            .cmp(weeks_run_on.get(a).unwrap_or(&0))
    });
    let take = (runs_per_week - usual.len() as i32).max(0) as usize;
    let mut run_days: BTreeSet<DayNum> = usual.clone();
    run_days.extend(top_up.into_iter().take(take));
    Some(RunPattern {
        runs_per_week,
        run_days,
        long_run_day,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::availability::Availability;
    use crate::span_kind::SpanKind;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn run(day: i32, distance: f64) -> RunActivity {
        RunActivity {
            id: day.to_string(),
            start_date_local: d(2027, 3, day as u32)
                .and_hms_opt(7, 0, 0)
                .expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(distance),
            moving_time_sec: Some(1800),
            elapsed_time_sec: Some(1800),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    /// Mirrors `RecentRunPatternTest.kt`.
    #[test]
    fn infers_long_run_and_usual_days_from_completed_weeks() {
        let runs = vec![
            run(1, 5000.0),
            run(3, 5000.0),
            run(7, 10000.0),
            run(8, 5000.0),
            run(10, 5000.0),
            run(14, 10000.0),
            run(15, 5000.0),
            run(17, 5000.0),
            run(21, 10000.0),
            run(22, 20000.0),
        ];
        let today = d(2027, 3, 22);
        assert_eq!(
            Some(RunPattern {
                runs_per_week: 3,
                run_days: BTreeSet::from([0, 2, 6]),
                long_run_day: 6,
            }),
            recent_run_pattern(&runs, today, &[])
        );
        let sick = CalendarSpan::new(
            1,
            SpanKind::Sick,
            d(2027, 3, 8),
            d(2027, 3, 8),
            "Sick",
            None,
            Availability::Unavailable,
        );
        assert!(recent_run_pattern(&runs, today, std::slice::from_ref(&sick)).is_none());
    }
}