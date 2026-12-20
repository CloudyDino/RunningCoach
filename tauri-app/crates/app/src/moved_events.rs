//! The one way a plan record's moved-event map is read against an athlete's calendar.
//!
//! Mirrors Kotlin's `MovedEvents.kt` (`internal object MovedEvents`). Move SPEC AC 101, 129–134,
//! 155: by the move, the replace that deletes a plan's workouts, the analysis, the calendar and
//! the dashboard alike.

use std::collections::BTreeMap;

use runningcoach_data::preference_records::PlanRecord;
use runningcoach_domain::calendar_event::CalendarEvent;

/// `record`'s moved events among `events`, `athlete_id`'s own event read: event id to workout id.
/// Only a record kept for owner `owner_id`'s folder `folder_id`, the one it was looked up for,
/// maps anything (a record stored under one folder's key but naming another maps nothing), and
/// only an event with no plan link of its own: one naming no folder, or that folder with no
/// workout. An event linked to another folder is that folder's, and one linked to a workout is
/// that workout's, so a stale or edited map never moves, pairs, counts or deletes it.
pub fn of(
    record: Option<&PlanRecord>,
    folder_id: Option<i64>,
    owner_id: &str,
    athlete_id: &str,
    events: &[CalendarEvent],
) -> BTreeMap<i64, i64> {
    let own = match record {
        Some(record) if record.owner_id == owner_id && Some(record.folder_id) == folder_id => {
            record
        }
        _ => return BTreeMap::new(),
    };
    let unlinked: Vec<i64> = events
        .iter()
        .filter(|event| {
            event.plan_folder_id.is_none()
                || (event.plan_folder_id == Some(own.folder_id) && event.plan_workout_id.is_none())
        })
        .map(|event| event.id)
        .collect();
    own.moved_events_of(athlete_id, &unlinked)
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;

    use chrono::NaiveDate;
    use runningcoach_data::preference_records::{MovedEventRecord, PlanRecord};
    use runningcoach_domain::calendar_event::CalendarEvent;

    use super::*;

    // Mirrors MovedEventsTest.`only own athlete events without an authoritative plan link use
    // moved records`. Kotlin's named-argument `PlanRecord(...)` with defaults becomes a struct
    // update over `Default`; its local `fun event(id, folder, workout)` becomes a closure.
    #[test]
    fn only_own_athlete_events_without_an_authoritative_plan_link_use_moved_records() {
        let record = PlanRecord {
            folder_id: 10,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "synthetic".to_string(),
            moved_events: BTreeMap::from([
                (1, moved_event(101, "athlete")),
                (2, moved_event(102, "athlete")),
                (3, moved_event(103, "athlete")),
                (4, moved_event(104, "athlete")),
                (5, moved_event(105, "other")),
                (6, moved_event(106, "athlete")),
            ]),
            ..Default::default()
        };

        let event = |id: i64, folder: Option<i64>, workout: Option<i64>| {
            CalendarEvent::new(
                id,
                CalendarEvent::WORKOUT,
                NaiveDate::from_ymd_opt(2026, 1, 1).expect("a valid date"),
                "Run",
                folder,
                workout,
            )
        };
        let events = vec![
            event(1, None, None),
            event(2, Some(10), None),
            event(3, Some(10), Some(999)),
            event(4, Some(20), None),
            event(5, None, None),
        ];

        assert_eq!(
            of(Some(&record), Some(10), "owner", "athlete", &events),
            BTreeMap::from([(1, 101), (2, 102)])
        );
        assert_eq!(
            of(Some(&record), Some(11), "owner", "athlete", &events),
            BTreeMap::new()
        );
        assert_eq!(
            of(Some(&record), Some(10), "other", "athlete", &events),
            BTreeMap::new()
        );
        assert_eq!(
            of(None, Some(10), "owner", "athlete", &events),
            BTreeMap::new()
        );
    }

    fn moved_event(workout_id: i64, athlete_id: &str) -> MovedEventRecord {
        MovedEventRecord {
            workout_id,
            athlete_id: athlete_id.to_string(),
        }
    }
}
