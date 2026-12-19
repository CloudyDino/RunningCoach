//! The athlete's upcoming goal race on the intervals.icu calendar — UpcomingRace.kt.
//!
//! Using only running or untyped RACE_A events, then RACE_B, and never RACE_C, is an app default
//! (no book source).

use chrono::NaiveDate;

use crate::anchor;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math;
use crate::constants::RUN_TYPES;

/// The earliest RACE_A event that is a run (its `type` null or a running type) and whose date makes a
/// plan of PLAN_WEEKS from the default start after `today` ([calendar_math::default_plan_start]);
/// else the earliest such RACE_B; else null. Such a date is always after `today`.
pub fn find(events: &[CalendarEvent], today: NaiveDate) -> Option<&CalendarEvent> {
    let default_start = calendar_math::default_plan_start(today);
    let mut races: Vec<&CalendarEvent> = events
        .iter()
        .filter(|e| {
            e.r#type.is_none() || e.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
        })
        .filter(|e| {
            calendar_math::plan_weeks_allowed(calendar_math::plan_weeks(default_start, e.date))
        })
        .collect();
    races.sort_by_key(|e| e.date);
    races
        .iter()
        .find(|e| e.category == CalendarEvent::RACE_A)
        .or_else(|| races.iter().find(|e| e.category == CalendarEvent::RACE_B))
        .copied()
}

/// `event`'s race distance: its `distance` when positive, else its `distance_target` when positive,
/// snapped to the standard distance within 5% of it ([anchor::standard_distance]); null when neither
/// is usable.
pub fn distance_m(event: &CalendarEvent) -> Option<f64> {
    let distance = event
        .distance_m
        .filter(|&d| d > 0.0)
        .or_else(|| event.distance_target_m.filter(|&d| d > 0.0))?;
    anchor::standard_distance(distance)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::{FIVE_K_M, HALF_MARATHON_M, MARATHON_M, TEN_K_M};
    use chrono::Duration;

    // intervals.icu's lowest race priority, which the plan builder never reads.
    const RACE_C: &str = "RACE_C";

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a valid date")
    }

    fn event(
        id: i64,
        category: &str,
        date: NaiveDate,
        r#type: Option<&str>,
        distance_m: Option<f64>,
        distance_target_m: Option<f64>,
    ) -> CalendarEvent {
        let mut e = CalendarEvent::new(id, category, date, &format!("Race {id}"), None, None);
        e.r#type = r#type.map(str::to_string);
        e.distance_m = distance_m;
        e.distance_target_m = distance_target_m;
        e
    }

    /// The upcoming calendar race and its distance (SPEC AC 150, 151). Kotlin shares the event objects
    /// between the input list and the expectation; Rust moves them, so each input list is built from
    /// clones and the expectation borrows the untouched local.
    #[test]
    fn the_earliest_in_range_running_race_a_after_today_wins_else_race_b_never_race_c() {
        let today = d(2027, 3, 3);
        let default_start = calendar_math::default_plan_start(today);
        let in_range = default_start + Duration::weeks(12);
        let race_a_today = event(1, CalendarEvent::RACE_A, today, Some("Run"), None, None);
        let race_a_soon = event(
            2,
            CalendarEvent::RACE_A,
            today + Duration::days(3),
            Some("Run"),
            None,
            None,
        );
        let race_a_far = event(
            3,
            CalendarEvent::RACE_A,
            default_start + Duration::weeks(40),
            Some("Run"),
            None,
            None,
        );
        let race_a_ride = event(4, CalendarEvent::RACE_A, in_range, Some("Ride"), None, None);
        let race_c = event(
            5,
            RACE_C,
            in_range - Duration::weeks(2),
            Some("Run"),
            None,
            None,
        );
        let race_b = event(
            6,
            CalendarEvent::RACE_B,
            in_range - Duration::weeks(1),
            Some("Run"),
            None,
            None,
        );
        let race_a = event(
            7,
            CalendarEvent::RACE_A,
            in_range + Duration::weeks(1),
            None,
            None,
            None,
        );

        assert_eq!(
            find(
                &[
                    race_a_today.clone(),
                    race_a_soon.clone(),
                    race_a_far.clone(),
                    race_a_ride.clone(),
                    race_c.clone(),
                    race_b.clone(),
                    race_a.clone(),
                ],
                today
            ),
            Some(&race_a)
        );
        assert_eq!(
            find(
                &[
                    race_a_today.clone(),
                    race_a_soon.clone(),
                    race_a_far.clone(),
                    race_a_ride.clone(),
                    race_c.clone(),
                    race_b.clone(),
                ],
                today
            ),
            Some(&race_b)
        );
        assert_eq!(
            find(
                &[
                    race_a_today.clone(),
                    race_a_soon.clone(),
                    race_a_far.clone(),
                    race_a_ride.clone(),
                    race_c.clone(),
                ],
                today
            ),
            None
        );
        // Of two in-range RACE_A events the earlier wins, and a trail run counts.
        let trail = event(
            8,
            CalendarEvent::RACE_A,
            in_range,
            Some("TrailRun"),
            None,
            None,
        );
        assert_eq!(find(&[race_a.clone(), trail.clone()], today), Some(&trail));
        // The first and last dates of the 6-30 week range are in it.
        let first = event(
            9,
            CalendarEvent::RACE_A,
            default_start + Duration::weeks(5),
            Some("Run"),
            None,
            None,
        );
        let last = event(
            10,
            CalendarEvent::RACE_A,
            default_start + Duration::weeks(29),
            Some("Run"),
            None,
            None,
        );
        assert_eq!(find(std::slice::from_ref(&first), today), Some(&first));
        assert_eq!(find(std::slice::from_ref(&last), today), Some(&last));
        assert_eq!(
            find(
                &[event(
                    11,
                    CalendarEvent::RACE_A,
                    default_start + Duration::weeks(4),
                    Some("Run"),
                    None,
                    None
                )],
                today
            ),
            None
        );
    }

    #[test]
    fn the_distance_is_distance_else_distance_target_snapped_to_a_standard_distance() {
        let today = d(2027, 3, 3);
        let default_start = calendar_math::default_plan_start(today);
        let date = default_start + Duration::weeks(12);
        let distance = |d_m: Option<f64>, target: Option<f64>| {
            distance_m(&event(
                1,
                CalendarEvent::RACE_A,
                date,
                Some("Run"),
                d_m,
                target,
            ))
        };

        assert_eq!(distance(Some(0.0), Some(21100.0)), Some(HALF_MARATHON_M));
        assert_eq!(distance(Some(0.0), Some(30000.0)), None);
        assert_eq!(distance(Some(TEN_K_M), Some(21100.0)), Some(TEN_K_M));
        assert_eq!(distance(Some(5200.0), None), Some(FIVE_K_M));
        assert_eq!(distance(None, Some(42000.0)), Some(MARATHON_M));
        assert_eq!(distance(None, None), None);
        assert_eq!(distance(Some(0.0), Some(0.0)), None);
    }
}
