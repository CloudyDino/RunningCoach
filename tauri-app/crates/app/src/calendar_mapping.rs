//! Maps calendar and wellness records using the date prefix of intervals.icu local timestamps —
//! CalendarMapping.kt.

use chrono::NaiveDate;
use runningcoach_data::dtos::{EventDto, FolderDto, WellnessDto};
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::wellness::WellnessRecord;

use crate::{workout_mapping, MappingError};

/// intervals.icu local timestamps are `YYYY-MM-DDT…`; the date is their first [`DATE_LENGTH`]
/// characters.
const DATE_LENGTH: usize = 10;

/// `LocalDate.parse(text.take(DATE_LENGTH))`.
fn date(text: &str) -> Result<NaiveDate, MappingError> {
    let prefix: String = text.chars().take(DATE_LENGTH).collect();
    prefix
        .parse::<NaiveDate>()
        .map_err(|_| MappingError::InvalidDate(prefix))
}

/// One day of wellness data, dated by the record's `id`.
pub(crate) fn wellness(dto: &WellnessDto) -> Result<WellnessRecord, MappingError> {
    Ok(WellnessRecord {
        date: date(&dto.date)?,
        values: dto
            .values
            .iter()
            .map(|(field, value)| (field.clone(), *value))
            .collect(),
    })
}

/// A calendar event dated by its `start_date_local` through its last covered day; a missing name is
/// empty.
pub(crate) fn event(dto: &EventDto) -> Result<CalendarEvent, MappingError> {
    let date = date(&dto.start_date_local)?;
    let event = CalendarEvent::new(
        dto.id,
        &dto.category,
        date,
        dto.name.as_deref().unwrap_or(""),
        dto.plan_folder_id,
        dto.plan_workout_id,
    );
    Ok(CalendarEvent {
        last_date: calendar_event_ranges::last_covered_day(date, dto.end_date_local.as_deref())
            .map_err(|error| MappingError::InvalidDate(error.0))?,
        description: dto.description.clone(),
        training_availability: dto.training_availability.clone(),
        max_training_time_sec: dto.max_training_time,
        can_train_sports: dto.can_train_sports.clone(),
        r#type: dto.r#type.clone(),
        distance_m: dto.distance,
        distance_target_m: dto.distance_target,
        doc: workout_mapping::doc(dto.workout_doc.as_ref(), true),
        external_id: dto.external_id.clone(),
        ..event
    })
}

/// A plan folder; its start date is null when intervals.icu stores none.
pub(crate) fn folder(dto: &FolderDto) -> Result<FolderSnapshot, MappingError> {
    Ok(FolderSnapshot {
        id: dto.id,
        name: dto.name.clone(),
        start_date: dto.start_date_local.as_deref().map(date).transpose()?,
        description: dto.description.clone(),
        athlete_id: dto.athlete_id.clone(),
        starting_ctl: dto.starting_ctl,
        starting_atl: dto.starting_atl,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn folder_dto(start_date_local: Option<&str>) -> FolderDto {
        FolderDto {
            id: 1,
            name: "Plan".to_string(),
            r#type: None,
            start_date_local: start_date_local.map(str::to_string),
            athlete_id: None,
            description: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    /// Mirrors `CalendarMappingTest.kt`.
    #[test]
    fn event_uses_exclusive_end_and_preserves_plan_links_and_availability() {
        let dto = EventDto {
            id: 9,
            category: "HOLIDAY".to_string(),
            start_date_local: "2026-02-27T00:00:00".to_string(),
            name: None,
            plan_folder_id: Some(12),
            plan_workout_id: Some(13),
            end_date_local: Some("2026-03-02T00:00:00".to_string()),
            description: None,
            training_availability: Some("LIMITED".to_string()),
            max_training_time: Some(1800),
            can_train_sports: Some(vec!["Run".to_string()]),
            r#type: None,
            distance: None,
            distance_target: None,
            external_id: None,
            workout_doc: None,
        };
        let event = event(&dto).expect("an event");
        assert_eq!(event.date, NaiveDate::from_ymd_opt(2026, 2, 27).unwrap());
        assert_eq!(
            event.last_date,
            NaiveDate::from_ymd_opt(2026, 3, 1).unwrap()
        );
        assert_eq!(event.name, "");
        assert_eq!(event.plan_folder_id, Some(12));
        assert_eq!(event.plan_workout_id, Some(13));
        assert_eq!(event.training_availability.as_deref(), Some("LIMITED"));
        assert_eq!(event.max_training_time_sec, Some(1800));
        assert_eq!(event.can_train_sports, Some(vec!["Run".to_string()]));
    }

    /// Mirrors `CalendarMappingTest.kt`.
    #[test]
    fn folder_and_wellness_dates_parse_and_invalid_dates_are_rejected() {
        assert_eq!(
            folder(&folder_dto(None)).expect("a folder").start_date,
            None
        );
        assert_eq!(
            folder(&folder_dto(Some("2024-02-29")))
                .expect("a folder")
                .start_date,
            Some(NaiveDate::from_ymd_opt(2024, 2, 29).unwrap())
        );
        assert_eq!(
            wellness(&WellnessDto {
                date: "2026-01-02".to_string(),
                values: BTreeMap::new(),
            })
            .expect("a record")
            .date,
            NaiveDate::from_ymd_opt(2026, 1, 2).unwrap()
        );
        assert!(wellness(&WellnessDto {
            date: "2026-02-29".to_string(),
            values: BTreeMap::new(),
        })
        .is_err());
    }
}
