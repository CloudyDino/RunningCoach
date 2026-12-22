//! One Monday–Sunday week of running volume — WeekVolume.kt.

use crate::num::KotlinSum;
use chrono::{Duration, NaiveDate};

use crate::calendar_math::monday_on_or_before;
use crate::constants::RUN_TYPES;
use crate::run_activity::RunActivity;
use crate::workout_model::VolumeUnit;

#[derive(Debug, Clone, PartialEq)]
pub struct WeekVolume {
    pub week_start: NaiveDate,
    pub distance_m: f64,
    pub moving_time_sec: i64,
    pub run_count: usize,
}

impl WeekVolume {
    /// The week's volume in `unit`: its distance or its moving time.
    pub fn volume(&self, unit: VolumeUnit) -> f64 {
        match unit {
            VolumeUnit::DistanceM => self.distance_m,
            VolumeUnit::TimeSec => self.moving_time_sec as f64,
        }
    }
}

/// Whether `activity` adds to weekly volume: a running type with a positive distance.
pub fn counts_for_volume(activity: &RunActivity) -> bool {
    activity
        .r#type
        .as_deref()
        .is_some_and(|t| RUN_TYPES.contains(&t))
        && activity.distance_m.unwrap_or(0.0) > 0.0
}

/// Volume of each week from `from`'s Monday through `to`'s Monday, oldest first; a week without runs is zero.
pub fn weekly_volumes(
    activities: &[RunActivity],
    from: NaiveDate,
    to: NaiveDate,
) -> Vec<WeekVolume> {
    use std::collections::BTreeMap;
    let mut by_week: BTreeMap<NaiveDate, Vec<&RunActivity>> = BTreeMap::new();
    for activity in activities.iter().filter(|a| counts_for_volume(a)) {
        by_week
            .entry(monday_on_or_before(activity.start_date_local.date()))
            .or_default()
            .push(activity);
    }
    let mut out = Vec::new();
    let mut week = monday_on_or_before(from);
    let to_week = monday_on_or_before(to);
    while week <= to_week {
        let empty: Vec<&RunActivity> = Vec::new();
        let runs = by_week.get(&week).unwrap_or(&empty);
        out.push(WeekVolume {
            week_start: week,
            distance_m: runs
                .iter()
                .map(|a| a.distance_m.unwrap_or(0.0))
                .kotlin_sum(),
            moving_time_sec: runs
                .iter()
                .map(|a| a.moving_time_sec.unwrap_or(0) as i64)
                .sum(),
            run_count: runs.len(),
        });
        week += Duration::days(7);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn activity(
        date: NaiveDate,
        r#type: Option<&str>,
        distance_m: Option<f64>,
        moving: Option<i32>,
    ) -> RunActivity {
        RunActivity {
            id: format!("{date:?}-{distance_m:?}"),
            start_date_local: date.and_hms_opt(7, 0, 0).unwrap(),
            r#type: r#type.map(str::to_string),
            distance_m,
            moving_time_sec: moving,
            elapsed_time_sec: None,
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    #[test]
    fn counts_for_volume_matches_kotlin() {
        let d = NaiveDate::from_ymd_opt(2026, 11, 20).unwrap();
        assert!(counts_for_volume(&activity(
            d,
            Some("Run"),
            Some(5000.0),
            Some(1500)
        )));
        assert!(counts_for_volume(&activity(
            d,
            Some("TrailRun"),
            Some(5000.0),
            Some(1500)
        )));
        assert!(counts_for_volume(&activity(
            d,
            Some("VirtualRun"),
            Some(5000.0),
            Some(1500)
        )));
        assert!(!counts_for_volume(&activity(
            d,
            Some("Ride"),
            Some(5000.0),
            Some(1500)
        )));
        assert!(!counts_for_volume(&activity(
            d,
            None,
            Some(5000.0),
            Some(1500)
        )));
        assert!(!counts_for_volume(&activity(
            d,
            Some("Run"),
            Some(0.0),
            Some(1500)
        )));
        assert!(!counts_for_volume(&activity(
            d,
            Some("Run"),
            None,
            Some(1500)
        )));
    }

    #[test]
    fn weekly_volumes_groups_by_monday_and_fills_gaps() {
        let mon1 = NaiveDate::from_ymd_opt(2026, 11, 23).unwrap(); // Monday
        let wed = NaiveDate::from_ymd_opt(2026, 11, 25).unwrap();
        let mon2 = NaiveDate::from_ymd_opt(2026, 11, 30).unwrap();
        let activities = vec![
            activity(mon1, Some("Run"), Some(5000.0), Some(1500)),
            activity(wed, Some("Run"), Some(3000.0), Some(900)),
            activity(mon2, Some("Ride"), Some(20000.0), Some(3000)), // not counted
        ];
        let weeks = weekly_volumes(&activities, mon1, mon2 + Duration::days(7));
        assert_eq!(weeks.len(), 3);
        assert_eq!(weeks[0].week_start, mon1);
        assert_eq!(weeks[0].distance_m, 8000.0);
        assert_eq!(weeks[0].moving_time_sec, 2400);
        assert_eq!(weeks[0].run_count, 2);
        assert_eq!(weeks[1].distance_m, 0.0); // the Ride week is empty
        assert_eq!(weeks[1].run_count, 0);
        assert_eq!(weeks[2].week_start, mon2 + Duration::days(7));
        assert_eq!(weeks[2].run_count, 0);
    }

    #[test]
    fn weekly_volumes_empty_when_to_before_from() {
        let mon = NaiveDate::from_ymd_opt(2026, 11, 23).unwrap();
        let weeks = weekly_volumes(&[], mon, mon - Duration::days(7));
        assert!(weeks.is_empty());
    }
}
