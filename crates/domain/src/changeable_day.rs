//! A completed run today keeps today's planned workouts unchanged — ChangeableDay.kt.

use chrono::{Duration, NaiveDate};

use crate::constants::RUN_TYPES;
use crate::run_activity::RunActivity;

/// The first day a revised or realigned plan holds: `today`, or tomorrow once `activities` hold a run
/// dated today, whose planned workout then stays as it is (REQUEST 14). No day before today is ever
/// changed.
pub fn first_changeable_day(today: NaiveDate, activities: &[RunActivity]) -> NaiveDate {
    if activities.iter().any(|a| {
        a.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
            && a.start_date_local.date() == today
    }) {
        today + Duration::days(1)
    } else {
        today
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `ChangeableDayTest.kt`.
    #[test]
    fn only_a_run_today_moves_the_first_changeable_day_to_tomorrow() {
        let today = d(2028, 2, 29);
        let run = |r#type: &str, date: NaiveDate| RunActivity {
            id: "1".to_string(),
            start_date_local: date.and_hms_opt(8, 0, 0).expect("a real time"),
            r#type: Some(r#type.to_string()),
            distance_m: Some(0.0),
            moving_time_sec: None,
            elapsed_time_sec: None,
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        assert_eq!(today, first_changeable_day(today, &[]));
        assert_eq!(today, first_changeable_day(today, &[run("Ride", today)]));
        assert_eq!(
            today,
            first_changeable_day(today, &[run("Run", d(2028, 2, 28))])
        );
        assert_eq!(
            d(2028, 3, 1),
            first_changeable_day(today, &[run("Run", today)])
        );
    }
}
