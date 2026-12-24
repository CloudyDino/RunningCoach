//! Shared pure projections from `DashboardFigures.kt`.

use chrono::NaiveDate;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::num::KotlinSum;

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
