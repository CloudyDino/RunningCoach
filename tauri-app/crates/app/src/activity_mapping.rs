//! Maps an activity and its recorded intervals without losing the local timestamp or event link —
//! ActivityMapping.kt.

use chrono::NaiveDateTime;
use runningcoach_data::dtos::{ActivityDetailDto, ActivityDto};
use runningcoach_domain::run_activity::{ActivityInterval, RunActivity};

use crate::MappingError;

/// [dto](ActivityDto) with the recorded intervals of [detail](ActivityDetailDto); an interval
/// without `elapsed_time` is dropped.
pub(crate) fn activity(
    dto: &ActivityDto,
    detail: Option<&ActivityDetailDto>,
) -> Result<RunActivity, MappingError> {
    let start_date_local = dto
        .start_date_local
        .parse::<NaiveDateTime>()
        .map_err(|_| MappingError::InvalidDate(dto.start_date_local.clone()))?;
    Ok(RunActivity {
        id: dto.id.clone(),
        start_date_local,
        r#type: dto.r#type.clone(),
        distance_m: dto.distance,
        moving_time_sec: dto.moving_time,
        elapsed_time_sec: dto.elapsed_time,
        race: dto.race.unwrap_or(false),
        paired_event_id: dto.paired_event_id,
        intervals: intervals(detail),
        name: dto.name.clone(),
        average_heartrate: dto.average_heartrate,
        icu_training_load: dto.icu_training_load,
    })
}

/// [detail](ActivityDetailDto)'s recorded intervals; an interval without `elapsed_time` is dropped.
pub(crate) fn intervals(detail: Option<&ActivityDetailDto>) -> Vec<ActivityInterval> {
    detail
        .and_then(|d| d.icu_intervals.as_ref())
        .map(|icu_intervals| {
            icu_intervals
                .iter()
                .filter_map(|interval| {
                    interval.elapsed_time.map(|elapsed| ActivityInterval {
                        r#type: interval.r#type.clone().unwrap_or_default(),
                        elapsed_time_sec: elapsed,
                        distance_m: interval.distance.unwrap_or(0.0),
                    })
                })
                .collect()
        })
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;
    use runningcoach_data::dtos::IntervalDto;

    /// Mirrors `ActivityMappingTest.kt`.
    #[test]
    fn activity_retains_local_timestamp_and_event_and_drops_intervals_without_a_duration() {
        let dto = ActivityDto {
            id: "run".to_string(),
            start_date_local: "2026-03-08T01:30:00".to_string(),
            r#type: Some("Run".to_string()),
            distance: None,
            moving_time: None,
            elapsed_time: None,
            race: None,
            paired_event_id: Some(12),
            name: None,
            average_heartrate: None,
            icu_training_load: Some(37.5),
        };
        let detail = ActivityDetailDto {
            id: "run".to_string(),
            icu_intervals: Some(vec![
                IntervalDto {
                    r#type: Some("work".to_string()),
                    elapsed_time: Some(60),
                    distance: Some(300.0),
                },
                IntervalDto {
                    r#type: None,
                    elapsed_time: None,
                    distance: None,
                },
                IntervalDto {
                    r#type: None,
                    elapsed_time: Some(30),
                    distance: None,
                },
            ]),
        };
        let result = activity(&dto, Some(&detail)).unwrap();
        assert_eq!(
            result.start_date_local,
            NaiveDate::from_ymd_opt(2026, 3, 8)
                .unwrap()
                .and_hms_opt(1, 30, 0)
                .unwrap()
        );
        assert_eq!(result.paired_event_id, Some(12));
        assert_eq!(result.icu_training_load, Some(37.5));
        assert!(!result.race);
        assert_eq!(
            result.intervals,
            vec![
                ActivityInterval {
                    r#type: "work".to_string(),
                    elapsed_time_sec: 60,
                    distance_m: 300.0,
                },
                ActivityInterval {
                    r#type: String::new(),
                    elapsed_time_sec: 30,
                    distance_m: 0.0,
                },
            ]
        );
    }

    /// Mirrors `ActivityMappingTest.kt`.
    #[test]
    fn invalid_local_timestamps_are_rejected() {
        let dto = ActivityDto {
            id: "run".to_string(),
            start_date_local: "not-a-date".to_string(),
            r#type: None,
            distance: None,
            moving_time: None,
            elapsed_time: None,
            race: None,
            paired_event_id: None,
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        assert!(activity(&dto, None).is_err());
    }
}
