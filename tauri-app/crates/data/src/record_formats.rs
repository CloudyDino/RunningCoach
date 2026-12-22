//! The strict record formats Kotlin writes with `Json { encodeDefaults = true }` and holds to an
//! exact re-encode on read:
//!
//! - [`browser`]: `BrowserPreferencesCodec` (`BrowserPreferencesStore.kt`), the browser's one
//!   preferences record;
//! - [`plan_details`]: the JSON payload of `PlanDetailsBlock`'s `runningcoach:v1` folder-description
//!   block (`PlanDetailsBlock.kt`), the plan details shared through the plan folder.
//!
//! Both are byte-exact: every field written, a null one as `null` (kotlinx's `explicitNulls`
//! default), maps and sets in insertion order, compact. A record in any other form is rejected,
//! never migrated, but for an older one exact but for the [`retired_basis_fields`] it holds.
//! The local preferences file keeps its plain form ([`local_file`]).

use std::fmt;

use serde_json::{Map, Value};

use crate::json_config::JsonConfig;
use crate::preference_records::{encode_plain, encode_strict, AppPreferences, PlanRecord};
use crate::retired_basis_fields;

/// Why a record could not be written or read in its format.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RecordFormatError {
    /// The record does not encode: a non-finite float, which Kotlin's encoder refuses too.
    Encode(String),
    /// The record or payload breaks the format; the message is Kotlin's `require` message.
    Invalid(&'static str),
}

impl fmt::Display for RecordFormatError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Encode(message) => f.write_str(message),
            Self::Invalid(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for RecordFormatError {}

fn encode_error(error: serde_json::Error) -> RecordFormatError {
    RecordFormatError::Encode(error.to_string())
}

fn compact(value: &Value) -> String {
    JsonConfig::Intervals.encode(value)
}

/// The local preferences file (`PreferencesStore.save`): `PreferencesJson`, pretty-printed,
/// defaults left out, with away-period ids applied as every write does.
pub mod local_file {
    use super::*;

    pub fn encode(preferences: &AppPreferences) -> Result<String, RecordFormatError> {
        let value = encode_plain(&preferences.with_away_period_ids()).map_err(encode_error)?;
        Ok(JsonConfig::Preferences.encode(&value))
    }
}

/// `BrowserPreferencesCodec`: version 1 stores only this encoder's exact output. Re-encoding
/// before use catches unknown or missing fields, dropped malformed entries, duplicate keys and
/// non-canonical input.
pub mod browser {
    use super::*;
    use crate::preference_platform::is_valid_stored_date;
    use crate::preference_records::{deletion_state, AcceptedDeviationRecord};

    pub fn encode(preferences: &AppPreferences) -> Result<String, RecordFormatError> {
        let normalized = preferences.with_away_period_ids();
        let owner = normalized
            .owner_athlete_id
            .clone()
            .ok_or(RecordFormatError::Invalid("Required value was null."))?;
        validate(&normalized, &owner)?;
        Ok(compact(&encode_strict(&normalized).map_err(encode_error)?))
    }

    pub fn decode(payload: &str, owner_id: &str) -> Result<AppPreferences, RecordFormatError> {
        let preferences: AppPreferences = serde_json::from_str(payload)
            .map_err(|_| RecordFormatError::Invalid("Browser preferences do not decode"))?;
        let canonical = encode_strict(&preferences).map_err(encode_error)?;
        if compact(&canonical) != payload
            && !retired_basis_fields::canonical_but_retired(
                &JsonConfig::Intervals,
                &canonical,
                payload,
            )
        {
            return Err(RecordFormatError::Invalid(
                "Browser preferences are not a canonical, lossless version 1 record",
            ));
        }
        validate(&preferences, owner_id)?;
        Ok(preferences)
    }

    fn check(condition: bool, message: &'static str) -> Result<(), RecordFormatError> {
        if condition {
            Ok(())
        } else {
            Err(RecordFormatError::Invalid(message))
        }
    }

    fn validate(preferences: &AppPreferences, owner_id: &str) -> Result<(), RecordFormatError> {
        check(
            !owner_id.trim().is_empty()
                && preferences.owner_athlete_id.as_deref() == Some(owner_id),
            "Browser preferences owner does not match",
        )?;
        for (athlete_id, settings) in &preferences.athletes {
            check(
                !athlete_id.trim().is_empty(),
                "Browser athlete identity is invalid",
            )?;
            let ids: Vec<Option<&str>> = settings
                .away_periods
                .iter()
                .map(|period| period.id.as_deref())
                .collect();
            let distinct: std::collections::HashSet<&Option<&str>> = ids.iter().collect();
            check(
                ids.iter()
                    .all(|id| id.is_some_and(|id| !id.trim().is_empty()))
                    && distinct.len() == ids.len(),
                "Browser away-period identifiers are invalid",
            )?;
            check(
                settings
                    .away_periods
                    .iter()
                    .all(|period| valid_range(&period.first, &period.last)),
                "Browser away-period dates are invalid",
            )?;
            check(
                settings
                    .manual_race_results
                    .iter()
                    .all(|race| is_valid_stored_date(&race.date)),
                "Browser race-result date is invalid",
            )?;
            check(
                settings.injury_reports.iter().all(|report| {
                    is_valid_stored_date(&report.start_date)
                        && report
                            .resolved_on
                            .as_deref()
                            .is_none_or(is_valid_stored_date)
                }),
                "Browser injury-report date is invalid",
            )?;
        }
        for (key, plan) in &preferences.plans {
            check(
                *key == plan.folder_id.to_string()
                    && plan.owner_id == owner_id
                    && !plan.athlete_id.trim().is_empty(),
                "Browser plan identity is invalid",
            )?;
            check(
                plan.moved_events
                    .values()
                    .all(|moved| !moved.athlete_id.trim().is_empty()),
                "Moved event has no athlete",
            )?;
            check(
                plan.moved_workouts
                    .values()
                    .all(|date| is_valid_stored_date(date)),
                "Moved workout has an invalid date",
            )?;
            check(
                plan.accepted_deviations.iter().all(valid_deviation),
                "Accepted deviation is invalid",
            )?;
            check(
                [&plan.race_date, &plan.requested_start_date, &plan.built_on]
                    .into_iter()
                    .flatten()
                    .all(|date| is_valid_stored_date(date)),
                "Browser plan date is invalid",
            )?;
            check(
                plan.browser_history_started_on
                    .as_deref()
                    .is_none_or(is_valid_stored_date),
                "Browser history start date is invalid",
            )?;
            check(
                plan.stretches
                    .iter()
                    .all(|stretch| valid_range(&stretch.first, &stretch.last)),
                "Browser plan stretch is invalid",
            )?;
            check(
                plan.run_caps
                    .as_ref()
                    .is_none_or(|caps| caps.keys().all(|date| is_valid_stored_date(date))),
                "Browser plan run-cap date is invalid",
            )?;
            check(
                plan.realigned_layoff
                    .as_ref()
                    .is_none_or(|range| valid_range(&range.first, &range.last)),
                "Browser realignment dates are invalid",
            )?;
            check(
                plan.goal_before_layoff.as_ref().is_none_or(|goal| {
                    valid_range(
                        &goal.layoff_start,
                        goal.layoff_last.as_deref().unwrap_or(&goal.layoff_start),
                    )
                }),
                "Browser goal layoff dates are invalid",
            )?;
            check(
                plan.deleted_workouts.values().all(|deleted| {
                    !deleted.athlete_id.trim().is_empty()
                        && is_valid_stored_date(&deleted.date)
                        && deletion_state::ALL.contains(&deleted.state.as_str())
                        && deleted.accepted.iter().all(valid_deviation)
                }),
                "Deleted workout is invalid",
            )?;
        }
        Ok(())
    }

    fn valid_deviation(deviation: &AcceptedDeviationRecord) -> bool {
        is_valid_stored_date(&deviation.date)
            && deviation
                .week_monday
                .as_deref()
                .is_none_or(is_valid_stored_date)
            && deviation
                .targets
                .values()
                .all(|date| is_valid_stored_date(date))
    }

    fn valid_range(first: &str, last: &str) -> bool {
        is_valid_stored_date(first)
            && is_valid_stored_date(last)
            && date_key(first) <= date_key(last)
    }

    /// A stored date's (year, month, day), for ordering dates whose year may be signed or longer
    /// than four digits, as `LocalDate` compares them.
    fn date_key(date: &str) -> Option<(i64, u32, u32)> {
        let (year, rest) = date.split_at(date.len().checked_sub(6)?);
        let month = rest.get(1..3)?.parse().ok()?;
        let day = rest.get(4..6)?.parse().ok()?;
        Some((year.trim_start_matches('+').parse().ok()?, month, day))
    }
}

/// The JSON payload of `PlanDetailsBlock`'s `runningcoach:v1` block: the shared plan details,
/// never the device-local history. This is its wire format only — `payload` and the format half
/// of `read`; the description framing, the record's `valid` checks and the shared-detail merge
/// are app logic not ported yet.
pub mod plan_details {
    use super::*;

    /// Kotlin `PlanDetailsBlock.MAX_BLOCK`, in UTF-16 code units as Kotlin's `String.length`.
    pub const MAX_BLOCK: usize = 262_144;

    const LOCAL_ONLY: [&str; 7] = [
        "movedEvents",
        "movedWorkouts",
        "acceptedDeviations",
        "deletedWorkouts",
        "sharedDetailsPending",
        "sharedDetailsBaseline",
        "sharedDetailsNotice",
    ];
    const OPTIONAL_LOCAL: [&str; 4] = [
        "browserHistoryStartedOn",
        "sharedDetailsPending",
        "sharedDetailsBaseline",
        "sharedDetailsNotice",
    ];
    const DETAILS: [&str; 39] = [
        "ownerId",
        "athleteId",
        "method",
        "raceDate",
        "raceDistanceMeters",
        "requestedStartDate",
        "runsPerWeek",
        "peakCeiling",
        "basis",
        "goalTimeSec",
        "goalBeforeLayoff",
        "origin",
        "planType",
        "taperWeeks",
        "downWeekEvery",
        "downWeekIndexes",
        "replacedLongestRuns",
        "replacedVolumes",
        "stretches",
        "limitedWeekdays",
        "runCaps",
        "runDays",
        "longRunDay",
        "levels",
        "revisedFrom",
        "realignedLayoff",
        "postRaceVolume",
        "buildPeakWeek",
        "builtOn",
        "pacesEstimated",
        "distanceUnit",
        "walksCounted",
        "danielsMaxRunMeters",
        "guardHeldWeeks",
        "volumeCeilingMeters",
        "volumeCeilingSeconds",
        "volumeCeilingMetersConfigured",
        "volumeCeilingSecondsConfigured",
        "fitnessAnchor",
    ];
    const OPTIONAL_SHARED: [&str; 7] = [
        "danielsMaxRunMeters",
        "guardHeldWeeks",
        "volumeCeilingMeters",
        "volumeCeilingSeconds",
        "volumeCeilingMetersConfigured",
        "volumeCeilingSecondsConfigured",
        "fitnessAnchor",
    ];

    fn object(value: Value) -> Map<String, Value> {
        match value {
            Value::Object(map) => map,
            _ => Map::new(),
        }
    }

    /// The block's payload for `record`: its shared fields as the strict encoder writes them, an
    /// optional shared field left out while null or, for a `...Configured` flag, false.
    pub fn payload(record: &PlanRecord) -> Result<String, RecordFormatError> {
        let fields = object(encode_strict(record).map_err(encode_error)?);
        let written: std::collections::BTreeSet<&str> = fields
            .keys()
            .map(String::as_str)
            .filter(|key| !OPTIONAL_LOCAL.contains(key) && !OPTIONAL_SHARED.contains(key))
            .collect();
        let expected: std::collections::BTreeSet<&str> = DETAILS
            .iter()
            .chain(LOCAL_ONLY.iter())
            .copied()
            .filter(|key| !OPTIONAL_LOCAL.contains(key) && !OPTIONAL_SHARED.contains(key))
            .chain(["folderId"])
            .collect();
        if written != expected {
            return Err(RecordFormatError::Invalid(
                "Plan record fields require an explicit sharing decision",
            ));
        }
        let shared: Map<String, Value> = fields
            .into_iter()
            .filter(|(key, value)| {
                DETAILS.contains(&key.as_str())
                    && !(OPTIONAL_SHARED.contains(&key.as_str())
                        && (value.is_null()
                            || key.ends_with("Configured") && *value == Value::Bool(false)))
            })
            .collect();
        Ok(compact(&Value::Object(shared)))
    }

    /// The record `encoded` holds for plan folder `folder_id`, its local history empty: `None`
    /// for a payload that is too large, holds an unknown field or lacks a required one, does not
    /// decode, or is neither [`payload`]'s exact output nor the previous default-filled encoding
    /// of the fields it holds (either one exact but for retired basis fields).
    pub fn parse(encoded: &str, folder_id: i64) -> Option<PlanRecord> {
        if encoded.encode_utf16().count() > MAX_BLOCK {
            return None;
        }
        let parsed = JsonConfig::Intervals.parse(encoded).ok()?;
        let Value::Object(fields) = retired_basis_fields::strip_all(&parsed) else {
            return None;
        };
        if fields.keys().any(|key| !DETAILS.contains(&key.as_str()))
            || DETAILS
                .iter()
                .any(|key| !fields.contains_key(*key) && !OPTIONAL_SHARED.contains(key))
        {
            return None;
        }
        let empty = object(
            encode_strict(&PlanRecord {
                folder_id: 1,
                owner_id: "owner".into(),
                athlete_id: "athlete".into(),
                method: "DANIELS".into(),
                ..PlanRecord::default()
            })
            .ok()?,
        );
        if folder_id <= 0 {
            return None;
        }
        let mut full = fields.clone();
        full.insert("folderId".into(), Value::from(folder_id));
        for (key, value) in empty {
            if LOCAL_ONLY.contains(&key.as_str()) {
                full.insert(key, value);
            }
        }
        let record: PlanRecord = serde_json::from_value(Value::Object(full)).ok()?;
        let canonical = payload(&record).ok()?;
        let legacy: Map<String, Value> = object(encode_strict(&record).ok()?)
            .into_iter()
            .filter(|(key, _)| fields.contains_key(key))
            .collect();
        let legacy = compact(&Value::Object(legacy));
        let exact = [canonical, legacy].iter().any(|candidate| {
            candidate == encoded
                || JsonConfig::Intervals.parse(candidate).is_ok_and(|tree| {
                    retired_basis_fields::canonical_but_retired(
                        &JsonConfig::Intervals,
                        &tree,
                        encoded,
                    )
                })
        });
        exact.then_some(record)
    }
}
