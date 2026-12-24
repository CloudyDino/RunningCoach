//! Shared pure projections from `DashboardFigures.kt`.

use std::collections::HashMap;

use chrono::NaiveDate;
use runningcoach_domain::analytics;
use runningcoach_domain::calendar_math::{lead_in_weeks, monday_on_or_before};
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::classified_workout::ClassifiedWorkout;
use runningcoach_domain::hard_days::WorkoutKind;
use runningcoach_domain::num::KotlinSum;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::workout_model::Zone;

use crate::calendar_month::{DayEntry, EntryState};

/// One week's progress through the applied plan.
#[derive(Debug, Clone, PartialEq)]
pub struct WeekProgress {
    pub runs: usize,
    pub planned: usize,
    pub done: usize,
    pub missed: usize,
    pub to_go_m: f64,
    pub active_span: Option<CalendarSpan>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct WeekSplit {
    pub easy_m: f64,
    pub hard_m: f64,
}

impl WeekSplit {
    pub fn matched_m(self) -> f64 {
        self.easy_m + self.hard_m
    }
}

pub fn hard_share(workout: &ClassifiedWorkout) -> Option<f64> {
    let total = workout.zone_distance_m.values().kotlin_sum();
    if total <= 0.0 {
        return matches!(workout.kind, WorkoutKind::Easy | WorkoutKind::Long).then_some(0.0);
    }
    Some(
        workout
            .zone_distance_m
            .iter()
            .filter(|(zone, _)| matches!(zone, Zone::SubT | Zone::T | Zone::I | Zone::R))
            .map(|(_, distance)| *distance)
            .kotlin_sum()
            / total,
    )
}

pub fn week_splits(
    activities: &[RunActivity],
    matched: impl Fn(&RunActivity) -> Option<ClassifiedWorkout>,
) -> HashMap<NaiveDate, WeekSplit> {
    let mut weeks = HashMap::new();
    for activity in activities
        .iter()
        .filter(|activity| analytics::counts_for_volume(activity))
    {
        let Some(share) = matched(activity).as_ref().and_then(hard_share) else {
            continue;
        };
        let distance = activity.distance_m.unwrap_or(0.0);
        let split = weeks
            .entry(monday_on_or_before(activity.start_date_local.date()))
            .or_insert(WeekSplit::default());
        split.easy_m += distance * (1.0 - share);
        split.hard_m += distance * share;
    }
    weeks
}

/// The Kotlin/oracle week numbering, including a requested-start lead-in week.
pub fn plan_week(
    start: NaiveDate,
    last_day: i32,
    today: NaiveDate,
    requested_start: Option<NaiveDate>,
) -> Option<String> {
    if today < start {
        return None;
    }
    let index = (today - start).num_days() / 7;
    let weeks = (last_day as i64) / 7 + 1;
    if index >= weeks {
        return None;
    }
    let lead_in = i64::from(lead_in_weeks(start, requested_start));
    let full_week = index + 1 - lead_in;
    if full_week < 1 {
        Some("lead-in week".to_string())
    } else {
        Some(format!("week {full_week} of {}", weeks - lead_in))
    }
}

/// Project one week's Calendar entries as of `today`.
///
/// `week` is already the selected Monday-to-Sunday week. `run_count` is the number of qualifying
/// completed runs, independent of whether each run paired with a planned entry.
pub fn week_progress(
    week: &[DayEntry],
    today: Option<NaiveDate>,
    run_count: usize,
    active_span: Option<CalendarSpan>,
) -> WeekProgress {
    WeekProgress {
        runs: run_count,
        planned: week.iter().filter(|entry| entry.state.planned()).count(),
        done: week
            .iter()
            .filter(|entry| entry.state == EntryState::Completed)
            .count(),
        missed: week
            .iter()
            .filter(|entry| entry.state == EntryState::Missed)
            .count(),
        to_go_m: week
            .iter()
            .filter(|entry| {
                entry.state == EntryState::Planned && today.is_none_or(|today| entry.date >= today)
            })
            .map(|entry| entry.planned_distance_m.unwrap_or(0.0))
            .kotlin_sum(),
        active_span,
    }
}

#[cfg(test)]
mod tests {
    use runningcoach_domain::availability::Availability;
    use runningcoach_domain::span_kind::SpanKind;

    use super::*;

    fn d(day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, day).unwrap()
    }

    fn entry(day: u32, state: EntryState, planned_distance_m: Option<f64>) -> DayEntry {
        DayEntry {
            date: d(day),
            title: "Easy".to_string(),
            state,
            zone: None,
            race: false,
            planned_distance_m,
            planned_time_sec: None,
            event: None,
            workout: None,
            activity: None,
            de_emphasised: false,
            not_applied: false,
            from_applied_plan: false,
        }
    }

    #[test]
    fn counts_planned_outcomes_and_future_distance_only() {
        let today = d(3);
        let span = CalendarSpan::new(
            70,
            SpanKind::Injured,
            d(1),
            d(7),
            "Calf",
            None,
            Availability::Unavailable,
        );
        let week = vec![
            entry(1, EntryState::Completed, Some(8_000.0)),
            entry(2, EntryState::Missed, Some(6_000.0)),
            entry(3, EntryState::Planned, Some(10_000.0)),
            entry(5, EntryState::Planned, Some(5_000.0)),
            entry(3, EntryState::Note, None),
        ];

        assert_eq!(
            WeekProgress {
                runs: 1,
                planned: 4,
                done: 1,
                missed: 1,
                to_go_m: 15_000.0,
                active_span: Some(span.clone()),
            },
            week_progress(&week, Some(today), 1, Some(span))
        );
    }

    #[test]
    fn past_planned_entries_remain_planned_but_do_not_contribute_to_go_distance() {
        let week = vec![
            entry(1, EntryState::Planned, Some(8_000.0)),
            entry(7, EntryState::Planned, Some(5_000.0)),
        ];

        assert_eq!(5_000.0, week_progress(&week, Some(d(3)), 0, None).to_go_m);
        assert_eq!(13_000.0, week_progress(&week, None, 0, None).to_go_m);
    }
}
