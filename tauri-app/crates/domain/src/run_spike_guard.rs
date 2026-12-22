//! The rolling single-run limit shared by generation, analysis, verification, and move checks — RunSpikeGuard.kt.

use chrono::{Duration, NaiveDate};
use std::cell::Cell;

use crate::run_activity::RunActivity;
use crate::volume_math::VOLUME_EPSILON;
use crate::week_volume::counts_for_volume;
use crate::workout_model::VolumeUnit;

/// A completed or planned run measured in the plan's distance or duration unit.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RunVolume {
    pub date: NaiveDate,
    pub volume: f64,
}

pub const LOOKBACK_DAYS: i64 = 30;
pub const LIMIT: f64 = 1.3;

thread_local! {
    /// Whether the plan generator applies the guard. Only a test turns it off, to build the plans the app built before
    /// the guard and compare them with what it builds now. Thread-local, so that test changes only the plans its own
    /// thread builds while other tests run in parallel.
    static GENERATING: Cell<bool> = const { Cell::new(true) };
}

pub fn generating() -> bool {
    GENERATING.with(Cell::get)
}

pub fn set_generating(value: bool) {
    GENERATING.with(|flag| flag.set(value));
}

/// The largest comparable run in the 30 calendar days before `date`, None when that window has no run.
pub fn recent_longest(date: NaiveDate, runs: &[RunVolume]) -> Option<f64> {
    let from = date - Duration::days(LOOKBACK_DAYS);
    runs.iter()
        .filter(|r| r.date >= from && r.date < date && r.volume.is_finite() && r.volume > 0.0)
        .map(|r| r.volume)
        .max_by(|a, b| a.partial_cmp(b).expect("finite volumes"))
}

/// The maximum allowed `volume` on `date`, or None when the window has no reference run.
pub fn limit(date: NaiveDate, runs: &[RunVolume]) -> Option<f64> {
    recent_longest(date, runs).map(|v| v * LIMIT)
}

/// Whether `volume` is within the 1.3× limit, with only numerical slack.
pub fn passes(date: NaiveDate, volume: f64, runs: &[RunVolume]) -> bool {
    match limit(date, runs) {
        Some(limit) => volume <= limit + VOLUME_EPSILON,
        None => true,
    }
}

/// Whether each of `runs`, in date order, is within the limit after `history` and the runs of `runs` before it.
pub fn keeps(runs: &[RunVolume], history: &[RunVolume]) -> bool {
    first_over(runs, history).is_none()
}

/// The limit of the first of `runs`, in date order, that passes it after `history` and the runs of `runs` before
/// it; None when every run keeps its limit.
pub fn first_over(runs: &[RunVolume], history: &[RunVolume]) -> Option<f64> {
    let mut seen: Vec<RunVolume> = history.to_vec();
    let mut sorted: Vec<&RunVolume> = runs.iter().collect();
    sorted.sort_by_key(|r| r.date);
    for run in sorted {
        if let Some(limit) = limit(run.date, &seen) {
            if run.volume > limit + VOLUME_EPSILON {
                return Some(limit);
            }
        }
        seen.push(*run);
    }
    None
}

/// Completed history usable by a plan, in its method's unit, before `today`.
pub fn history(activities: &[RunActivity], today: NaiveDate, unit: VolumeUnit) -> Vec<RunVolume> {
    let from = today - Duration::days(LOOKBACK_DAYS);
    activities
        .iter()
        .filter_map(|activity| {
            let date = activity.start_date_local.date();
            if !counts_for_volume(activity) || date < from || date >= today {
                return None;
            }
            let volume = match unit {
                VolumeUnit::DistanceM => activity.distance_m,
                VolumeUnit::TimeSec => activity.moving_time_sec.map(|s| s as f64),
            };
            volume
                .filter(|v| v.is_finite() && *v > 0.0)
                .map(|v| RunVolume { date, volume: v })
        })
        .collect()
}

/// A Post-race plan's completed race is comparable in distance plans; Singles needs its moving duration.
pub fn with_post_race(
    runs: &[RunVolume],
    intent: &crate::plan_intent::PlanIntent,
    unit: VolumeUnit,
) -> Vec<RunVolume> {
    if unit == VolumeUnit::DistanceM {
        if let (Some(from), Some(distance)) = (intent.recovery_from, intent.recovery_distance_m) {
            let mut runs = runs.to_vec();
            runs.push(RunVolume {
                date: from,
                volume: distance,
            });
            return runs;
        }
    }
    runs.to_vec()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    fn run(date: NaiveDate, volume: f64) -> RunVolume {
        RunVolume { date, volume }
    }

    #[test]
    fn recent_longest_window_matches_kotlin() {
        let date = d(2026, 11, 20);
        let runs = vec![
            run(d(2026, 11, 19), 10.0),  // in window
            run(d(2026, 10, 21), 50.0),  // exactly `from` (30 days before): included (date >= from)
            run(d(2026, 10, 22), 20.0),  // in window
            run(d(2026, 11, 20), 100.0), // on date: excluded (date < date fails)
            run(d(2026, 9, 1), 200.0),   // outside: excluded
        ];
        assert_eq!(recent_longest(date, &runs), Some(50.0));
    }

    #[test]
    fn limit_and_passes() {
        let date = d(2026, 11, 20);
        let runs = vec![run(d(2026, 11, 19), 10.0)];
        assert_eq!(limit(date, &runs), Some(13.0));
        assert!(passes(date, 13.0, &runs));
        assert!(passes(date, 13.0 + VOLUME_EPSILON, &runs));
        assert!(!passes(date, 13.001, &runs));
        // No reference run: everything passes.
        assert!(passes(date, 100.0, &[]));
        assert_eq!(limit(date, &[]), None);
    }

    #[test]
    fn first_over_walks_runs_in_date_order() {
        let runs = vec![
            run(d(2026, 11, 10), 10.0),
            run(d(2026, 11, 12), 30.0), // over the 13 limit set by the 10th
            run(d(2026, 11, 14), 100.0),
        ];
        let over = first_over(&runs, &[]);
        assert_eq!(over, Some(13.0));
        assert!(!keeps(&runs, &[]));
        // History of a 100 mi run raises every limit to 130: all runs keep.
        let history = vec![run(d(2026, 11, 9), 100.0)];
        assert!(keeps(&runs, &history));
    }

    #[test]
    fn history_filters_by_unit_and_window() {
        let today = d(2026, 11, 20);
        let activity = RunActivity {
            id: "a1".to_string(),
            start_date_local: d(2026, 11, 19).and_hms_opt(7, 0, 0).unwrap(),
            r#type: Some("Run".to_string()),
            distance_m: Some(5000.0),
            moving_time_sec: Some(1500),
            elapsed_time_sec: None,
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let distance = history(
            std::slice::from_ref(&activity),
            today,
            VolumeUnit::DistanceM,
        );
        assert_eq!(distance.len(), 1);
        assert_eq!(distance[0].volume, 5000.0);
        let time = history(std::slice::from_ref(&activity), today, VolumeUnit::TimeSec);
        assert_eq!(time[0].volume, 1500.0);
        // An activity on today is excluded (date >= today).
        let on_today = RunActivity {
            start_date_local: today.and_hms_opt(7, 0, 0).unwrap(),
            ..activity.clone()
        };
        assert!(history(&[on_today], today, VolumeUnit::DistanceM).is_empty());
    }
}
