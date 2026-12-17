//! A completed activity as the domain sees it — RunActivity.kt.

use chrono::NaiveDateTime;

use crate::constants::METERS_PER_MILE;

/// `elapsed_time_sec` includes stopped time and is the anchor's time base, because recovery intervals only
/// carry elapsed time; `moving_time_sec` excludes stops and is what volume uses.
#[derive(Debug, Clone, PartialEq)]
pub struct RunActivity {
    pub id: String,
    pub start_date_local: NaiveDateTime,
    pub r#type: Option<String>,
    pub distance_m: Option<f64>,
    pub moving_time_sec: Option<i32>,
    pub elapsed_time_sec: Option<i32>,
    pub race: bool,
    pub paired_event_id: Option<i64>,
    pub intervals: Vec<ActivityInterval>,
    pub name: Option<String>,
    pub average_heartrate: Option<f64>,
    /// Intervals.icu's `icu_training_load` pace/heart-rate load when the activity summary includes it.
    pub icu_training_load: Option<f64>,
}

impl RunActivity {
    /// The run's average moving pace in seconds per mile, or None without a positive distance and a moving time.
    pub fn pace_sec_per_mi(&self) -> Option<f64> {
        let distance = self.distance_m.filter(|&d| d > 0.0)?;
        let time = self.moving_time_sec?;
        Some(time as f64 / (distance / METERS_PER_MILE))
    }
}

/// One interval intervals.icu detected inside an activity; `r#type` is e.g. `WORK` or `RECOVERY`;
/// `elapsed_time_sec` includes stops.
#[derive(Debug, Clone, PartialEq)]
pub struct ActivityInterval {
    pub r#type: String,
    pub elapsed_time_sec: i32,
    pub distance_m: f64,
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn activity(distance_m: Option<f64>, moving_time_sec: Option<i32>) -> RunActivity {
        RunActivity {
            id: "a1".to_string(),
            start_date_local: NaiveDate::from_ymd_opt(2026, 11, 20)
                .unwrap()
                .and_hms_opt(7, 0, 0)
                .unwrap(),
            r#type: Some("Run".to_string()),
            distance_m,
            moving_time_sec,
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
    fn pace_needs_positive_distance_and_moving_time() {
        // 1500 s over 5 km: 1500 / (5000/1609.344) = 482.8032 s/mi.
        let expected = 1500.0 / (5000.0 / 1609.344);
        assert_eq!(
            activity(Some(5000.0), Some(1500)).pace_sec_per_mi(),
            Some(expected)
        );
        assert!(activity(Some(0.0), Some(1500)).pace_sec_per_mi().is_none());
        assert!(activity(None, Some(1500)).pace_sec_per_mi().is_none());
        assert!(activity(Some(5000.0), None).pace_sec_per_mi().is_none());
    }
}
