//! Each event's state and its paired activity — EventStatus.kt.

use std::collections::HashMap;

use chrono::NaiveDate;

use crate::calendar_event::CalendarEvent;
use crate::run_activity::RunActivity;

/// Whether an event is done, missed or still ahead.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum EventState {
    Completed,
    Missed,
    Planned,
}

/// `event`'s state; `activity_id` is the paired activity when Completed.
#[derive(Debug, Clone, PartialEq)]
pub struct EventStatus {
    pub event: CalendarEvent,
    pub state: EventState,
    pub activity_id: Option<String>,
}

/// Each of `events`' state: Completed when an activity is paired with it (AC 7), Missed for an unpaired
/// WORKOUT dated before `today` (AC 8), else Planned.
pub fn event_statuses(
    events: &[CalendarEvent],
    activities: &[RunActivity],
    today: NaiveDate,
) -> Vec<EventStatus> {
    let paired: HashMap<i64, &RunActivity> = activities
        .iter()
        .filter_map(|a| a.paired_event_id.map(|id| (id, a)))
        .collect();
    events
        .iter()
        .map(|event| {
            let activity = paired.get(&event.id).copied();
            let (state, activity_id) = match activity {
                Some(a) => (EventState::Completed, Some(a.id.clone())),
                None if event.category == CalendarEvent::WORKOUT && event.date < today => {
                    (EventState::Missed, None)
                }
                None => (EventState::Planned, None),
            };
            EventStatus {
                event: event.clone(),
                state,
                activity_id,
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `EventStatusTest.kt`.
    #[test]
    fn paired_activities_take_priority_and_only_past_workouts_are_missed() {
        let past = d(2027, 3, 1);
        let today = d(2027, 3, 2);
        let events = vec![
            CalendarEvent::new(1, CalendarEvent::WORKOUT, past, "Run", None, None),
            CalendarEvent::new(2, CalendarEvent::WORKOUT, past, "Run", None, None),
            CalendarEvent::new(3, "NOTE", past, "Note", None, None),
            CalendarEvent::new(4, CalendarEvent::WORKOUT, today, "Run", None, None),
        ];
        let activity = RunActivity {
            id: "a".to_string(),
            start_date_local: d(2027, 3, 1).and_hms_opt(7, 0, 0).expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(5000.0),
            moving_time_sec: Some(1500),
            elapsed_time_sec: Some(1500),
            race: false,
            paired_event_id: Some(1),
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let statuses = event_statuses(&events, &[activity], today);
        assert_eq!(
            vec![
                EventState::Completed,
                EventState::Missed,
                EventState::Planned,
                EventState::Planned
            ],
            statuses.iter().map(|s| s.state).collect::<Vec<_>>()
        );
        assert_eq!(
            vec![Some("a".to_string()), None, None, None],
            statuses
                .iter()
                .map(|s| s.activity_id.clone())
                .collect::<Vec<_>>()
        );
    }
}
