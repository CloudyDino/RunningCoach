//! Maps an athlete's standing availability and run sport settings — AthleteMapping.kt.

use std::collections::BTreeMap;

use chrono::NaiveDate;
use runningcoach_data::dtos::{AthleteDto, SportSettingsDto};
use runningcoach_data::preference_records::{InjuryReportRecord, ManualRaceRecord};
use runningcoach_domain::availability::DayAvailability;
use runningcoach_domain::availability_rules;
use runningcoach_domain::constants::METERS_PER_MILE;
use runningcoach_domain::injury_report::InjuryReport;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::plan_generator::{self, DayNum};

use crate::MappingError;

/// The athlete's standing availability on each of the 7 weekdays, resolved as a span's is (AC 10,
/// 12, 13); a weekday the list leaves out, or a null list, is NORMAL. [log](the session's
/// diagnostic log) gets one line for any entries ignored for a missing or unknown weekday.
///
/// The keys are [`DayNum`]s (Mon=0..Sun=6), the same representation `plan_generator` and
/// `PlanIntent::limited_weekdays` use; Kotlin keys this by `DayOfWeek`, whose ordinal is the same
/// number.
pub(crate) fn weekday_availability(
    athlete: &AthleteDto,
    log: &dyn Fn(&str),
) -> BTreeMap<DayNum, DayAvailability> {
    let entries = athlete.training_availability.as_deref().unwrap_or(&[]);
    let mut listed: BTreeMap<DayNum, DayAvailability> = BTreeMap::new();
    for entry in entries {
        if let Some(day) = weekday(entry.day_of_week) {
            let availability = availability_rules::effective(
                availability_rules::parse(entry.training_availability.as_deref()),
                entry.can_train_sports.as_deref(),
            );
            listed.insert(
                day,
                availability_rules::day(availability, entry.max_training_time),
            );
        }
    }
    let ignored: Vec<Option<i32>> = entries
        .iter()
        .filter(|entry| weekday(entry.day_of_week).is_none())
        .map(|entry| entry.day_of_week)
        .collect();
    if !ignored.is_empty() {
        log(&format!(
            "training_availability: ignored day_of_week {}, not 0 to 7",
            kotlin_opt_list(&ignored)
        ));
    }
    (plan_generator::MON..=plan_generator::SUN)
        .map(|day| {
            (
                day,
                listed.get(&day).copied().unwrap_or(DayAvailability::NORMAL),
            )
        })
        .collect()
}

/// The athlete's `day_of_week` as a [`DayNum`]: 0 is Sunday as well as 7, 1..7 are Monday..Sunday,
/// and any other day (or a missing one) is ignored.
fn weekday(day_of_week: Option<i32>) -> Option<DayNum> {
    match day_of_week {
        Some(0) => Some(plan_generator::SUN),
        Some(day) if (1..=7).contains(&day) => Some((day - 1) as DayNum),
        _ => None,
    }
}

/// Kotlin's `List<Int?>.toString()`: `[8, -1, null]`, a missing day spelled `null`.
fn kotlin_opt_list(items: &[Option<i32>]) -> String {
    let parts: Vec<String> = items
        .iter()
        .map(|it| match it {
            Some(day) => day.to_string(),
            None => "null".to_string(),
        })
        .collect();
    format!("[{}]", parts.join(", "))
}

/// The first of [records](the athlete's `sportSettings`, or `GET /sport-settings`) that covers
/// `Run`, as `GET /sport-settings` or the athlete's profile lists them.
pub(crate) fn run_sport_settings(records: &[SportSettingsDto]) -> Option<&SportSettingsDto> {
    records
        .iter()
        .find(|record| record.types.iter().any(|r#type| r#type == "Run"))
}

/// [record]'s threshold pace in sec/mi; null when it has none.
pub(crate) fn threshold_pace_sec_per_mi(record: &SportSettingsDto) -> Option<f64> {
    record
        .threshold_pace
        .filter(|pace| *pace > 0.0)
        .map(|pace| METERS_PER_MILE / pace)
}

/// The floor in bpm of the first of [record]'s heart-rate zones named for threshold (intervals.icu's
/// `SubThreshold` by default): one above the top of the zone below it. Null without zones, names or
/// such a zone above the lowest.
pub(crate) fn threshold_hr_floor(record: &SportSettingsDto) -> Option<f64> {
    let tops = record.hr_zones.as_ref()?;
    let zone = record
        .hr_zone_names
        .as_ref()?
        .iter()
        .position(|name| name.to_ascii_lowercase().contains("threshold"))?;
    // Kotlin reads `tops.getOrNull(zone - 1)`: a threshold zone at index 0 has no zone below it.
    tops.get(zone.checked_sub(1)?).map(|&top| top as f64 + 1.0)
}

/// A race result the user entered, as stored in the preferences.
pub(crate) fn manual_race(record: &ManualRaceRecord) -> Result<ManualRaceResult, MappingError> {
    let date = record
        .date
        .parse::<NaiveDate>()
        .map_err(|_| MappingError::InvalidDate(record.date.clone()))?;
    Ok(ManualRaceResult {
        date,
        distance_m: record.distance_meters,
        time_sec: record.time_seconds,
    })
}

/// An injury report as stored in the preferences; it is active while `resolved_on` is unset.
pub(crate) fn injury_report(record: &InjuryReportRecord) -> Result<InjuryReport, MappingError> {
    let start_date = record
        .start_date
        .parse::<NaiveDate>()
        .map_err(|_| MappingError::InvalidDate(record.start_date.clone()))?;
    let resolved_on = record
        .resolved_on
        .as_deref()
        .map(|text| {
            text.parse::<NaiveDate>()
                .map_err(|_| MappingError::InvalidDate(text.to_string()))
        })
        .transpose()?;
    Ok(InjuryReport::new(start_date, &record.note, resolved_on))
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_data::dtos::AthleteTrainingAvailabilityDto;
    use runningcoach_domain::availability::Availability;
    use std::cell::RefCell;

    /// Mirrors `AthleteMappingTest.kt`.
    #[test]
    fn weekday_availability_recognizes_both_sunday_values_and_logs_invalid_days() {
        let athlete = AthleteDto {
            id: "synthetic".to_string(),
            name: None,
            sport_settings: Vec::new(),
            measurement_preference: None,
            form_as_percent: None,
            training_availability: Some(vec![
                AthleteTrainingAvailabilityDto {
                    day_of_week: Some(0),
                    training_availability: Some("UNAVAILABLE".to_string()),
                    max_training_time: None,
                    can_train_sports: None,
                },
                AthleteTrainingAvailabilityDto {
                    day_of_week: Some(1),
                    training_availability: Some("LIMITED".to_string()),
                    max_training_time: Some(1800),
                    can_train_sports: None,
                },
                AthleteTrainingAvailabilityDto {
                    day_of_week: Some(8),
                    training_availability: Some("UNAVAILABLE".to_string()),
                    max_training_time: None,
                    can_train_sports: None,
                },
            ]),
            timezone: None,
        };
        let logs = RefCell::new(Vec::new());
        let result = weekday_availability(&athlete, &|line: &str| {
            logs.borrow_mut().push(line.to_string())
        });
        assert_eq!(
            result[&plan_generator::SUN].availability,
            Availability::Unavailable
        );
        assert_eq!(
            result[&plan_generator::MON].availability,
            Availability::Limited
        );
        assert_eq!(result[&plan_generator::MON].cap_sec, Some(1800));
        assert_eq!(
            result[&plan_generator::TUE].availability,
            Availability::Normal
        );
        assert_eq!(
            *logs.borrow(),
            vec!["training_availability: ignored day_of_week [8], not 0 to 7".to_string()]
        );
    }

    /// Mirrors `AthleteMappingTest.kt`.
    #[test]
    fn run_threshold_settings_use_the_first_run_record_and_its_threshold_zone() {
        let settings = SportSettingsDto {
            id: Some(2),
            types: vec!["Run".to_string()],
            threshold_pace: Some(4.0),
            hr_zones: Some(vec![120, 150]),
            hr_zone_names: Some(vec!["easy".to_string(), "SubThreshold".to_string()]),
        };
        let ride = SportSettingsDto {
            id: Some(1),
            types: vec!["Ride".to_string()],
            threshold_pace: None,
            hr_zones: None,
            hr_zone_names: None,
        };
        let records = vec![ride, settings.clone()];
        assert_eq!(run_sport_settings(&records), Some(&records[1]));
        assert_eq!(
            threshold_pace_sec_per_mi(&settings),
            Some(METERS_PER_MILE / 4.0)
        );
        assert_eq!(threshold_hr_floor(&settings), Some(121.0));
        let no_pace = SportSettingsDto {
            threshold_pace: Some(0.0),
            ..settings.clone()
        };
        assert_eq!(threshold_pace_sec_per_mi(&no_pace), None);
        let threshold_first = SportSettingsDto {
            hr_zone_names: Some(vec!["threshold".to_string()]),
            ..settings.clone()
        };
        assert_eq!(threshold_hr_floor(&threshold_first), None);
    }

    /// Mirrors `AthleteMappingTest.kt`.
    #[test]
    fn stored_injury_and_manual_race_dates_survive_mapping() {
        let injury_record = InjuryReportRecord {
            start_date: "2026-03-01".to_string(),
            note: "rest".to_string(),
            resolved_on: Some("2026-03-04".to_string()),
        };
        let injury = injury_report(&injury_record).unwrap();
        assert_eq!(
            injury.start_date,
            NaiveDate::from_ymd_opt(2026, 3, 1).unwrap()
        );
        assert_eq!(
            injury.resolved_on,
            Some(NaiveDate::from_ymd_opt(2026, 3, 4).unwrap())
        );
        let race_record = ManualRaceRecord {
            date: "2024-02-29".to_string(),
            distance_meters: 5000.0,
            time_seconds: 1200.0,
        };
        assert_eq!(
            manual_race(&race_record).unwrap().date,
            NaiveDate::from_ymd_opt(2024, 2, 29).unwrap()
        );
    }
}
