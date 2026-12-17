//! Activity-based progression inputs shared by desktop and browser — VolumeHistory.kt.

use chrono::{Duration, NaiveDate};

use crate::calendar_math::monday_on_or_before;
use crate::calendar_span::CalendarSpan;
use crate::injury_report::InjuryReport;
use crate::progression_rule::ProgressionBasis;
use crate::run_activity::RunActivity;
use crate::run_spike_guard;
use crate::week_volume::{self, WeekVolume};
use crate::workout_model::VolumeUnit;

/// Completed weeks current volume and the recent longest run are taken from (AC 40, 56).
pub const CURRENT_VOLUME_WEEKS: i64 = 4;

/// Completed weeks the past year's biggest week is looked for in; a caller reads this much history
/// for it.
pub const PEAK_WEEK_LOOKBACK_WEEKS: i64 = 52;

/// The athlete's progression basis in `unit` as of `today`, from `activities` covering at least the
/// [`PEAK_WEEK_LOOKBACK_WEEKS`] weeks before it, the in-app injury `reports` and the calendar `spans`:
/// current volume, the longest recent run (AC 40, 56) and the biggest week of the past year. The plan
/// builder and the analysis both take it from here.
pub fn basis(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
    reports: &[InjuryReport],
    spans: &[CalendarSpan],
) -> ProgressionBasis {
    ProgressionBasis {
        current_volume: current_volume(activities, today, unit, spans, reports),
        recent_longest_run: longest_run(
            activities,
            today,
            CURRENT_VOLUME_WEEKS as i32,
            unit,
        ),
        peak_week: peak_week(activities, today, unit),
        recent_runs: run_spike_guard::history(activities, today, unit),
        ..Default::default()
    }
}

/// Current weekly volume in `unit`: the mean of the [`CURRENT_VOLUME_WEEKS`] completed weeks before
/// `today`'s week. A week overlapping any of `spans` that is LIMITED or UNAVAILABLE is left out
/// whatever its volume (AC 15), and a zero week overlapping a report's `start_date` through
/// `resolved_on` (or `today` while open) is left out (AC 40); any other week counts, a zero one under
/// only NORMAL spans included (AC 41). None when those weeks hold no run (AC 42) or all are left out.
pub fn current_volume(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
    spans: &[CalendarSpan],
    reports: &[InjuryReport],
) -> Option<f64> {
    let current_week = monday_on_or_before(today);
    let weeks = week_volume::weekly_volumes(
        activities,
        current_week - Duration::weeks(CURRENT_VOLUME_WEEKS),
        current_week - Duration::weeks(1),
    );
    if weeks.iter().all(|w| w.run_count == 0) {
        return None;
    }
    let volumes: Vec<f64> = weeks
        .iter()
        .filter(|w| !left_out(w, unit, spans, reports, today))
        .map(|w| w.volume(unit))
        .collect();
    if volumes.is_empty() {
        return None;
    }
    Some(volumes.iter().sum::<f64>() / volumes.len() as f64)
}

/// Whether [`current_volume`] leaves `week` out as saying nothing of capacity: it overlaps a LIMITED
/// or UNAVAILABLE one of `spans` (AC 15), or it is a zero week in `unit` overlapping a report's
/// `start_date` through `resolved_on` (or `today` while open, AC 40). The too-hard check leaves the
/// same weeks out of its plan-adherence comparisons (COR-3).
pub fn left_out(
    week: &WeekVolume,
    unit: VolumeUnit,
    spans: &[CalendarSpan],
    reports: &[InjuryReport],
    today: NaiveDate,
) -> bool {
    restricted(spans, week.week_start)
        || (week.volume(unit) == 0.0
            && reports.iter().any(|it| {
                overlaps_week(
                    it.start_date,
                    it.resolved_on.unwrap_or(today),
                    week.week_start,
                )
            }))
}

/// The athlete's biggest week in `unit`: the largest volume of the [`PEAK_WEEK_LOOKBACK_WEEKS`]
/// completed weeks before `today`'s week; None when none holds a run. Weeks under any span count like
/// the rest, as time away only lowers a week (DOMAIN "New territory").
pub fn peak_week(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
) -> Option<f64> {
    completed_weeks(activities, today, PEAK_WEEK_LOOKBACK_WEEKS as i32)
        .iter()
        .map(|w| w.volume(unit))
        .max_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal))
        .filter(|v| *v > 0.0)
}

/// The longest single counted run in `unit` (distance or moving time) of the `weeks` completed weeks
/// before `today`'s week, or None when there is none.
pub fn longest_run(
    activities: &[RunActivity],
    today: NaiveDate,
    weeks: i32,
    unit: VolumeUnit,
) -> Option<f64> {
    let current_week = monday_on_or_before(today);
    let from = current_week - Duration::weeks(weeks as i64);
    // Kotlin's maxOrNull keeps the first maximum: a strict `>` keeps the first.
    let mut best: Option<f64> = None;
    for activity in activities
        .iter()
        .filter(|a| week_volume::counts_for_volume(a))
        .filter(|a| {
            let day = a.start_date_local.date();
            day >= from && day < current_week
        })
    {
        let value = match unit {
            VolumeUnit::DistanceM => activity.distance_m,
            VolumeUnit::TimeSec => activity.moving_time_sec.map(|s| s as f64),
        };
        if let Some(value) = value {
            let better = match best {
                None => true,
                Some(m) => value > m,
            };
            if better {
                best = Some(value);
            }
        }
    }
    best
}

fn completed_weeks(
    activities: &[RunActivity],
    today: NaiveDate,
    weeks: i32,
) -> Vec<WeekVolume> {
    let current_week = monday_on_or_before(today);
    week_volume::weekly_volumes(
        activities,
        current_week - Duration::weeks(weeks as i64),
        current_week - Duration::weeks(1),
    )
}

/// Whether any of `spans` restricts training on a day of the week starting `week_start`.
pub fn restricted(spans: &[CalendarSpan], week_start: NaiveDate) -> bool {
    spans
        .iter()
        .any(|it| it.restricts() && overlaps_week(it.first, it.last, week_start))
}

fn overlaps_week(first: NaiveDate, last: NaiveDate, week_start: NaiveDate) -> bool {
    first < week_start + Duration::weeks(1) && last >= week_start
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::span_kind::SpanKind;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn run(id: &str, date: NaiveDate, distance: f64) -> RunActivity {
        RunActivity {
            id: id.to_string(),
            start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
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

    /// Mirrors `VolumeHistoryTest.kt`.
    #[test]
    fn basis_excludes_restricted_weeks_from_current_volume_but_retains_them_for_peak() {
        let today = d(2028, 3, 6);
        let runs = vec![
            run("a", d(2028, 2, 7), 4000.0),
            run("b", d(2028, 2, 14), 8000.0),
            run("c", d(2028, 2, 21), 12000.0),
            run("d", d(2028, 2, 29), 16000.0),
        ];
        let injury = CalendarSpan::new(
            1,
            SpanKind::Injured,
            d(2028, 2, 14),
            d(2028, 2, 15),
            "Knee",
            None,
            crate::availability::Availability::Unavailable,
        );
        let basis = basis(
            &runs,
            today,
            VolumeUnit::DistanceM,
            &[],
            std::slice::from_ref(&injury),
        );
        assert_eq!((4000.0 + 12000.0 + 16000.0) / 3.0, basis.current_volume.unwrap());
        assert_eq!(16000.0, basis.peak_week.unwrap());
        assert_eq!(16000.0, basis.recent_longest_run.unwrap());
    }

    #[test]
    fn zero_week_overlapping_injury_is_excluded_and_no_runs_yields_no_current_volume() {
        let today = d(2028, 3, 6);
        let report = InjuryReport::new(d(2028, 2, 20), "calf", Some(d(2028, 2, 21)));
        assert!(left_out(
            &WeekVolume {
                week_start: d(2028, 2, 21),
                distance_m: 0.0,
                moving_time_sec: 0,
                run_count: 0,
            },
            VolumeUnit::DistanceM,
            &[],
            std::slice::from_ref(&report),
            today,
        ));
        assert!(current_volume(
            &[],
            today,
            VolumeUnit::DistanceM,
            &[],
            std::slice::from_ref(&report)
        )
        .is_none());
    }
}