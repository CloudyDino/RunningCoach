//! Dashboard figures computed from activities and wellness records — Analytics.kt.

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_span::CalendarSpan;
use crate::injury_report::InjuryReport;
use crate::progression_rule::ProgressionBasis;
use crate::recent_run_pattern::{self, RunPattern};
use crate::run_activity::RunActivity;
use crate::volume_history;
use crate::week_volume::{self, WeekVolume};
use crate::workout_model::VolumeUnit;

/// Completed weeks current volume and the recent longest run are taken from (AC 40, 56).
pub const CURRENT_VOLUME_WEEKS: i64 = volume_history::CURRENT_VOLUME_WEEKS;

/// Completed weeks race readiness takes the longest run from (SPEC AC 153): app default (no book
/// source).
pub const READINESS_LONGEST_RUN_WEEKS: i64 = 8;

/// Completed weeks the past year's biggest week is looked for in; a caller reads this much history
/// for it.
pub const PEAK_WEEK_LOOKBACK_WEEKS: i64 = volume_history::PEAK_WEEK_LOOKBACK_WEEKS;

/// Completed weeks the run pattern is read from, and the fewest usable ones it needs: app default (no
/// book source).
pub const RUN_PATTERN_WEEKS: i64 = recent_run_pattern::RUN_PATTERN_WEEKS;

/// Whether `a` adds to weekly volume: a running type with a positive distance (AC 1, 2).
pub fn counts_for_volume(a: &RunActivity) -> bool {
    week_volume::counts_for_volume(a)
}

/// Volume of each week from `from`'s Monday through `to`'s Monday, oldest first; a week without runs
/// is zero.
pub fn weekly_volumes(
    activities: &[RunActivity],
    from: NaiveDate,
    to: NaiveDate,
) -> Vec<WeekVolume> {
    week_volume::weekly_volumes(activities, from, to)
}

/// The ceiling rule 1 and the dashboard ceiling line hold the athlete to (AC 147): the athlete's
/// stored `override` for the unit, else, with an `applied_plan`, the `applied_plan_peak` its record
/// stores, else that plan's highest week (an external plan, or a record written before peaks were
/// stored); None with neither an override nor an applied plan. A plan that is not applied never sets
/// the ceiling, so pass None for it.
pub fn effective_ceiling(
    override_volume: Option<f64>,
    applied_plan: Option<&AnalysedPlan>,
    applied_plan_peak: Option<f64>,
) -> Option<f64> {
    if let Some(override_volume) = override_volume {
        return Some(override_volume);
    }
    let plan = applied_plan?;
    if let Some(peak) = applied_plan_peak {
        return Some(peak);
    }
    // Kotlin's maxOfOrNull keeps the first maximum: a strict `>` keeps the first.
    let mut best: Option<f64> = None;
    for i in 0..plan.week_count() {
        let volume = plan.week_volume(i);
        let better = match best {
            None => true,
            Some(m) => volume > m,
        };
        if better {
            best = Some(volume);
        }
    }
    best
}

/// The athlete's progression basis in `unit` as of `today`, from `activities` covering at least the
/// [`PEAK_WEEK_LOOKBACK_WEEKS`] weeks before it, the in-app injury `reports` and the calendar `spans`:
/// current volume, the longest recent run (AC 40, 56) and the biggest week of the past year. The plan
/// builder and the analysis both take it from here.
pub fn volume_basis(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
    reports: &[InjuryReport],
    spans: &[CalendarSpan],
) -> ProgressionBasis {
    volume_history::basis(activities, today, unit, reports, spans)
}

/// Current weekly volume in `unit`: the mean of the [`CURRENT_VOLUME_WEEKS`] completed weeks before
/// `today`'s week; see [`volume_history::current_volume`].
pub fn current_volume(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
    spans: &[CalendarSpan],
    reports: &[InjuryReport],
) -> Option<f64> {
    volume_history::current_volume(activities, today, unit, spans, reports)
}

/// Whether [`current_volume`] leaves `week` out as saying nothing of capacity; see
/// [`volume_history::left_out`].
pub fn left_out_of_current_volume(
    week: &WeekVolume,
    unit: VolumeUnit,
    spans: &[CalendarSpan],
    reports: &[InjuryReport],
    today: NaiveDate,
) -> bool {
    volume_history::left_out(week, unit, spans, reports, today)
}

/// The athlete's biggest week in `unit`: see [`volume_history::peak_week`].
pub fn peak_week12(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
) -> Option<f64> {
    volume_history::peak_week(activities, today, unit)
}

/// The longest single counted run in `unit` of the [`CURRENT_VOLUME_WEEKS`] completed weeks before
/// `today`'s week, or None when there is none.
pub fn recent_longest_run(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
) -> Option<f64> {
    volume_history::longest_run(
        activities,
        today,
        CURRENT_VOLUME_WEEKS as i32,
        unit,
    )
}

/// The longest single counted run in `unit` (distance or moving time) of the `weeks` completed weeks
/// before `today`'s week, or None when there is none: over [`CURRENT_VOLUME_WEEKS`] for the per-run
/// guard, [`READINESS_LONGEST_RUN_WEEKS`] for race readiness (SPEC AC 153).
pub fn longest_run(
    activities: &[RunActivity],
    today: NaiveDate,
    weeks: i64,
    unit: VolumeUnit,
) -> Option<f64> {
    let current_week = monday_on_or_before(today);
    let from = current_week - Duration::weeks(weeks);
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

/// How many of the `weeks` completed weeks before `today`'s week hold a counted run (SPEC AC 153,
/// 155).
pub fn weeks_with_runs(activities: &[RunActivity], today: NaiveDate, weeks: i64) -> i32 {
    let current_week = monday_on_or_before(today);
    week_volume::weekly_volumes(
        activities,
        current_week - Duration::weeks(weeks),
        current_week - Duration::weeks(1),
    )
    .iter()
    .filter(|w| w.run_count > 0)
    .count() as i32
}

/// The athlete's [`RunPattern`] from the [`RUN_PATTERN_WEEKS`] completed weeks before `today`'s week;
/// see [`recent_run_pattern::recent_run_pattern`].
pub fn recent_run_pattern(
    activities: &[RunActivity],
    today: NaiveDate,
    spans: &[CalendarSpan],
) -> Option<RunPattern> {
    recent_run_pattern::recent_run_pattern(activities, today, spans)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn run(id: &str, date: NaiveDate, distance: f64, moving: i32) -> RunActivity {
        RunActivity {
            id: id.to_string(),
            start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(distance),
            moving_time_sec: Some(moving),
            elapsed_time_sec: Some(moving),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    /// Mirrors `AnalyticsCommonTest.kt`.
    #[test]
    fn analytics_reads_completed_weeks_consistently() {
        let today = d(2028, 3, 6);
        let runs = vec![
            run("a", d(2028, 2, 29), 5000.0, 1800),
            run("b", d(2028, 3, 6), 9000.0, 3600),
        ];
        let weekly = weekly_volumes(&runs, d(2028, 2, 28), today);
        assert_eq!(
            vec![5000.0, 9000.0],
            weekly
                .iter()
                .map(|w| w.distance_m)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            5000.0,
            longest_run(&runs, today, 1, VolumeUnit::DistanceM).unwrap()
        );
        assert_eq!(1, weeks_with_runs(&runs, today, 1));
    }
}