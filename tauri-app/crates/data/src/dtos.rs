//! The intervals.icu wire DTOs (`Dtos.kt`).
//!
//! Kotlin configures one `Json` for every request and response body (`IntervalsJson`:
//! `ignoreUnknownKeys`, `encodeDefaults = true`, `explicitNulls = false`); the Rust mirror is the
//! serde attributes on these structs — unknown keys are serde's default to ignore, `null` fields
//! are left out with `skip_serializing_if = "Option::is_none"` (`explicitNulls = false`), and a
//! field with a Kotlin default is `#[serde(default)]` while still always being written
//! (`encodeDefaults = true`). `WellnessDto` is not `@Serializable` in Kotlin: it is built by
//! [`WellnessDto::from_json`], which drops every non-numeric field.

use serde::{Deserialize, Serialize, Serializer};
use serde_json::Value;

use crate::decode::ParseFailure;

fn serialize_finite<S>(value: &f64, serializer: S) -> Result<S::Ok, S::Error>
where
    S: Serializer,
{
    if value.is_finite() {
        serializer.serialize_f64(*value)
    } else {
        Err(serde::ser::Error::custom(
            "non-finite floating-point value cannot be encoded as JSON",
        ))
    }
}

fn serialize_optional_finite<S>(value: &Option<f64>, serializer: S) -> Result<S::Ok, S::Error>
where
    S: Serializer,
{
    match value {
        Some(value) => serialize_finite(value, serializer),
        None => serializer.serialize_none(),
    }
}

/// Athlete profile from `GET /athlete/{id}`; the server's `icu_api_key` field is deliberately
/// not modelled.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct AthleteDto {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(rename = "sportSettings", default)]
    pub sport_settings: Vec<SportSettingsDto>,
    /// `GET /athlete/{id}`'s Fitness-page Form display preference.
    #[serde(
        rename = "measurement_preference",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub measurement_preference: Option<String>,
    /// The athlete's standing availability per weekday; a weekday not listed is NORMAL.
    /// Nullable, as the API may send null, which must not fail the whole profile. Read only,
    /// never sent.
    #[serde(
        rename = "icu_form_as_percent",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub form_as_percent: Option<bool>,
    #[serde(
        rename = "training_availability",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_availability: Option<Vec<AthleteTrainingAvailabilityDto>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timezone: Option<String>,
}

/// One weekday of the OpenAPI `AthleteTrainingAvailability` schema.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct AthleteTrainingAvailabilityDto {
    #[serde(
        rename = "day_of_week",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub day_of_week: Option<i32>,
    /// NORMAL, LIMITED or UNAVAILABLE.
    #[serde(
        rename = "training_availability",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_availability: Option<String>,
    /// Seconds.
    #[serde(
        rename = "max_training_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub max_training_time: Option<i32>,
    #[serde(
        rename = "can_train_sports",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub can_train_sports: Option<Vec<String>>,
}

/// Per-sport settings of an athlete: one record, by numeric `id`, shared by every activity type
/// in `types`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SportSettingsDto {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<i64>,
    #[serde(default)]
    pub types: Vec<String>,
    /// Threshold pace in metres per second.
    #[serde(
        rename = "threshold_pace",
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub threshold_pace: Option<f64>,
    /// Each heart-rate zone's top in bpm, lowest zone first.
    #[serde(rename = "hr_zones", default, skip_serializing_if = "Option::is_none")]
    pub hr_zones: Option<Vec<i32>>,
    /// Each heart-rate zone's name, in `hrZones`' order.
    #[serde(
        rename = "hr_zone_names",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub hr_zone_names: Option<Vec<String>>,
}

/// Body of `PUT /athlete/{id}/sport-settings/{settingsId}`: only the fields sent are changed.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SportSettingsUpdateDto {
    /// Metres per second, whatever pace unit the athlete displays.
    #[serde(rename = "threshold_pace", serialize_with = "serialize_finite")]
    pub threshold_pace: f64,
}

/// Activity summary from `GET /athlete/{id}/activities`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ActivityDto {
    pub id: String,
    #[serde(rename = "start_date_local")]
    pub start_date_local: String,
    #[serde(rename = "type", default, skip_serializing_if = "Option::is_none")]
    pub r#type: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance: Option<f64>,
    #[serde(
        rename = "moving_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub moving_time: Option<i32>,
    #[serde(
        rename = "elapsed_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub elapsed_time: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub race: Option<bool>,
    #[serde(
        rename = "paired_event_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub paired_event_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(
        rename = "average_heartrate",
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub average_heartrate: Option<f64>,
    #[serde(
        rename = "icu_training_load",
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub icu_training_load: Option<f64>,
}

/// Activity with its recorded intervals, from
/// `GET /athlete/{id}/activities/{ids}?intervals=true`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ActivityDetailDto {
    pub id: String,
    #[serde(
        rename = "icu_intervals",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub icu_intervals: Option<Vec<IntervalDto>>,
}

/// One recorded interval of an activity.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct IntervalDto {
    #[serde(rename = "type", default, skip_serializing_if = "Option::is_none")]
    pub r#type: Option<String>,
    #[serde(
        rename = "elapsed_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub elapsed_time: Option<i32>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance: Option<f64>,
}

/// One day of wellness data: every numeric field of the record keyed by its JSON name. Not
/// `@Serializable` in Kotlin — built by [`WellnessDto::from_json`].
#[derive(Clone, Debug, PartialEq)]
pub struct WellnessDto {
    pub date: String,
    pub values: std::collections::BTreeMap<String, f64>,
}

impl WellnessDto {
    /// Builds a record from a wellness JSON object whose `id` is the date; non-numeric fields
    /// are dropped. A record without `id` is Kotlin's `NoSuchElementException` from
    /// `getValue("id")`, which `parseOrThrow` reports by name.
    pub fn from_json(json: &serde_json::Map<String, Value>) -> Result<Self, ParseFailure> {
        let date = match json.get("id") {
            None => return Err(ParseFailure::NoPath("NoSuchElementException")),
            Some(Value::String(text)) => text.clone(),
            // Kotlin reads the primitive's `content`: a number's or boolean's text form.
            Some(Value::Number(number)) => number.to_string(),
            Some(Value::Bool(value)) => value.to_string(),
            Some(Value::Null) => "null".to_string(),
            Some(Value::Array(_)) | Some(Value::Object(_)) => {
                return Err(ParseFailure::NoPath("IllegalArgumentException"))
            }
        };
        let values = json
            .iter()
            .filter(|(key, _)| key.as_str() != "id")
            .filter_map(|(key, value)| match value {
                // `value as? JsonPrimitive` then `isString`/`doubleOrNull`: only a non-string
                // primitive that reads as a number survives.
                Value::Number(number) => Some((key.clone(), number.as_f64().unwrap_or_default())),
                _ => None,
            })
            .collect();
        Ok(Self { date, values })
    }
}

/// Calendar event from `GET /athlete/{id}/events`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct EventDto {
    pub id: i64,
    pub category: String,
    #[serde(rename = "start_date_local")]
    pub start_date_local: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(
        rename = "plan_folder_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub plan_folder_id: Option<i64>,
    #[serde(
        rename = "plan_workout_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub plan_workout_id: Option<i64>,
    /// Exclusive end of a multi-day event; absent for a single-day event.
    #[serde(
        rename = "end_date_local",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub end_date_local: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    /// NORMAL, LIMITED or UNAVAILABLE on a SICK, INJURED or HOLIDAY event; written only through
    /// [`AvailabilityEventDto`].
    #[serde(
        rename = "training_availability",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_availability: Option<String>,
    /// Seconds.
    #[serde(
        rename = "max_training_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub max_training_time: Option<i32>,
    #[serde(
        rename = "can_train_sports",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub can_train_sports: Option<Vec<String>>,
    #[serde(rename = "type", default, skip_serializing_if = "Option::is_none")]
    pub r#type: Option<String>,
    /// Metres.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance: Option<f64>,
    /// Metres.
    #[serde(
        rename = "distance_target",
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance_target: Option<f64>,
    #[serde(
        rename = "external_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub external_id: Option<String>,
    /// A WORKOUT event's steps as intervals.icu parsed them from its description; absent when
    /// it parsed none.
    #[serde(
        rename = "workout_doc",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub workout_doc: Option<WorkoutDocDto>,
}

/// The plan currently applied to an athlete, from `GET|PUT /athlete/{id}/training-plan`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct TrainingPlanDto {
    #[serde(
        rename = "athlete_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub athlete_id: Option<String>,
    #[serde(
        rename = "training_plan_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_plan_id: Option<i64>,
    #[serde(
        rename = "training_plan_start_date",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_plan_start_date: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timezone: Option<String>,
    #[serde(
        rename = "training_plan",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub training_plan: Option<FolderDto>,
}

/// Workout library folder or plan.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct FolderDto {
    pub id: i64,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub r#type: Option<String>,
    #[serde(
        rename = "start_date_local",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub start_date_local: Option<String>,
    #[serde(
        rename = "athlete_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub athlete_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(
        rename = "starting_ctl",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub starting_ctl: Option<i32>,
    #[serde(
        rename = "starting_atl",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub starting_atl: Option<i32>,
}

/// Workout inside a folder; `day` is the offset from the folder's start date.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct WorkoutDto {
    pub id: i64,
    #[serde(rename = "folder_id", default, skip_serializing_if = "Option::is_none")]
    pub folder_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub day: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(rename = "type", default, skip_serializing_if = "Option::is_none")]
    pub r#type: Option<String>,
    #[serde(
        rename = "workout_doc",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub workout_doc: Option<WorkoutDocDto>,
}

/// Server-parsed structure of a workout description.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct WorkoutDocDto {
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance: Option<f64>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub duration: Option<f64>,
    #[serde(default)]
    pub steps: Vec<StepDto>,
}

/// A leaf step, or a repeat block when `reps` and `steps` are set.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct StepDto {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub distance: Option<f64>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub duration: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reps: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub steps: Option<Vec<StepDto>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub intensity: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pace: Option<PaceTargetDto>,
}

/// Pace target of a step: a range from `start` to `end`, or one pace, `value`, as a step written
/// with a single pace has.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PaceTargetDto {
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub start: Option<f64>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub end: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub units: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_optional_finite"
    )]
    pub value: Option<f64>,
}

/// Body of `POST /athlete/{id}/folders`; `start_date_local` has the form `YYYY-MM-DDT00:00:00`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct FolderCreateDto {
    #[serde(rename = "type", default = "default_plan_type")]
    pub r#type: String,
    pub name: String,
    #[serde(rename = "start_date_local")]
    pub start_date_local: String,
    #[serde(rename = "activity_types", default = "default_activity_types")]
    pub activity_types: Vec<String>,
    #[serde(rename = "workout_targets", default = "default_workout_targets")]
    pub workout_targets: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(
        rename = "starting_ctl",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub starting_ctl: Option<i32>,
    #[serde(
        rename = "starting_atl",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub starting_atl: Option<i32>,
}

fn default_plan_type() -> String {
    "PLAN".to_string()
}

fn default_activity_types() -> Vec<String> {
    vec!["Run".to_string()]
}

fn default_workout_targets() -> Vec<String> {
    vec!["PACE".to_string()]
}

/// Body of `POST /athlete/{id}/workouts`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct WorkoutCreateDto {
    #[serde(rename = "folder_id")]
    pub folder_id: i64,
    #[serde(rename = "type", default = "default_run_type")]
    pub r#type: String,
    pub day: i32,
    pub name: String,
    pub description: String,
}

fn default_run_type() -> String {
    "Run".to_string()
}

/// Body of `PUT /athlete/{id}/workouts/{workoutId}`: `day`, the offset from the folder start, is
/// sent only to move the workout, and a null `description` is left out, keeping the workout's own.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct WorkoutUpdateDto {
    pub name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub day: Option<i32>,
}

/// Body of `PUT /athlete/{id}/events/{eventId}`, which changes only the fields sent: a moved
/// event's start, and its end shifted alike when it has one, or a swapped event's name and
/// description; always with the event's own plan link, so it stays matched to its plan workout.
/// Availability fields are never modelled, so never sent.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct EventUpdateDto {
    #[serde(
        rename = "start_date_local",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub start_date_local: Option<String>,
    #[serde(
        rename = "end_date_local",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub end_date_local: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(rename = "plan_folder_id", skip_serializing_if = "Option::is_none")]
    pub plan_folder_id: Option<i64>,
    #[serde(rename = "plan_workout_id", skip_serializing_if = "Option::is_none")]
    pub plan_workout_id: Option<i64>,
}

/// The only event categories the app creates or changes in place: an illness, injury or holiday
/// span (availability SPEC AC 127).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum AvailabilityCategory {
    Sick,
    Injured,
    Holiday,
}

impl AvailabilityCategory {
    /// Kotlin's `body.category.name`: the variant's own name, as stored on the wire.
    pub fn name(self) -> &'static str {
        match self {
            Self::Sick => "SICK",
            Self::Injured => "INJURED",
            Self::Holiday => "HOLIDAY",
        }
    }
}

/// Body of `POST /athlete/{id}/events` and `PUT /athlete/{id}/events/{eventId}` for a span
/// event, encoded as the app reads it back (availability SPEC D2, D3): `start_date_local` is the
/// first covered day at midnight and `end_date_local` the day after the last at midnight, an
/// exclusive end; `training_availability` (NORMAL, LIMITED or UNAVAILABLE) is always sent. A null
/// `max_training_time` (seconds) or `description` is left out, and `JsonNull` sends JSON null,
/// which clears a cap. Sport limits and plan links are never modelled, so never sent.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct AvailabilityEventDto {
    pub category: AvailabilityCategory,
    #[serde(rename = "start_date_local")]
    pub start_date_local: String,
    #[serde(rename = "end_date_local")]
    pub end_date_local: String,
    pub name: String,
    #[serde(rename = "training_availability")]
    pub training_availability: String,
    /// `Some(Value::Null)` is Kotlin's `JsonNull`: sent as JSON null, which clears a cap.
    #[serde(
        rename = "max_training_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub max_training_time: Option<Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(
        rename = "external_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub external_id: Option<String>,
}

/// Body of `PUT /athlete/{id}/training-plan`; `training_plan_start_date` has the form
/// `YYYY-MM-DD`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ApplyPlanDto {
    #[serde(rename = "training_plan_id")]
    pub training_plan_id: i64,
    #[serde(rename = "training_plan_start_date")]
    pub training_plan_start_date: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode_intervals<T: Serialize>(value: &T) -> String {
        serde_json::to_string(value).unwrap()
    }

    #[test]
    fn activity_summary_reads_intervals_training_load_from_the_upstream_field() {
        // DtoCommonTest.`activitySummaryReadsIntervalsTrainingLoadFromTheUpstreamField`
        let activity: ActivityDto = serde_json::from_str(
            r#"{"id":"run","start_date_local":"2026-03-02T07:00:00","icu_training_load":42.5}"#,
        )
        .unwrap();
        assert_eq!(Some(42.5), activity.icu_training_load);
        let encoded: Value = serde_json::from_str(&encode_intervals(&activity)).unwrap();
        assert_eq!(Some(42.5), encoded["icu_training_load"].as_f64());
    }

    #[test]
    fn wellness_ids_reject_structured_json_values() {
        for id in [
            Value::Array(vec![Value::from("2026-03-02")]),
            Value::Object(serde_json::Map::new()),
        ] {
            let mut json = serde_json::Map::new();
            json.insert("id".to_string(), id);
            assert_eq!(
                ParseFailure::NoPath("IllegalArgumentException"),
                WellnessDto::from_json(&json).unwrap_err(),
            );
        }
    }

    #[test]
    fn non_finite_values_are_not_silently_encoded_as_null() {
        for value in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
            assert!(serde_json::to_string(&SportSettingsUpdateDto {
                threshold_pace: value
            })
            .is_err());
        }
    }

    #[test]
    fn event_update_keeps_plan_links_and_omits_unchanged_fields() {
        // DtoCommonTest.`eventUpdateKeepsPlanLinksAndOmitsUnchangedFields`
        let body = EventUpdateDto {
            start_date_local: Some("2026-03-02T00:00:00".to_string()),
            end_date_local: None,
            name: None,
            description: None,
            plan_folder_id: Some(12),
            plan_workout_id: Some(34),
        };
        let json: Value = serde_json::from_str(&encode_intervals(&body)).unwrap();
        assert_eq!(
            serde_json::json!({"start_date_local":"2026-03-02T00:00:00","plan_folder_id":12,"plan_workout_id":34}),
            json,
        );
        assert!(json.get("training_availability").is_none());
    }

    #[test]
    fn availability_can_clear_a_cap_without_sending_plan_links() {
        // DtoCommonTest.`availabilityCanClearACapWithoutSendingPlanLinks`
        let body = AvailabilityEventDto {
            category: AvailabilityCategory::Sick,
            start_date_local: "2026-03-02T00:00:00".to_string(),
            end_date_local: "2026-03-03T00:00:00".to_string(),
            name: "Sick".to_string(),
            training_availability: "UNAVAILABLE".to_string(),
            max_training_time: Some(Value::Null),
            description: None,
            external_id: None,
        };
        let json: Value = serde_json::from_str(&encode_intervals(&body)).unwrap();
        assert_eq!(Some(&Value::Null), json.get("max_training_time"));
        assert!(json.get("plan_folder_id").is_none());
        assert!(json.get("plan_workout_id").is_none());
    }

    #[test]
    fn wellness_drops_non_numeric_fields() {
        // DtoCommonTest.`wellnessDropsNonNumericFields`
        let input: Value =
            serde_json::from_str(r#"{"id":"2026-03-02","restingHR":48,"note":"48","empty":null}"#)
                .unwrap();
        let wellness = WellnessDto::from_json(input.as_object().unwrap()).unwrap();
        assert_eq!(
            WellnessDto {
                date: "2026-03-02".to_string(),
                values: [("restingHR".to_string(), 48.0)].into_iter().collect(),
            },
            wellness,
        );
    }

    #[test]
    fn workout_update_sends_day_only_when_moving_and_leaves_out_a_missing_description() {
        // IntervalsClientWriteTest.`move AC 77 a workout update sends its day only when moving it,
        // and leaves out a missing description` pins both bodies.
        assert_eq!(
            r#"{"name":"Easy","day":3}"#,
            encode_intervals(&WorkoutUpdateDto {
                name: "Easy".to_string(),
                description: None,
                day: Some(3),
            }),
        );
        assert_eq!(
            r#"{"name":"Easy","description":"- 5km Z2 Pace"}"#,
            encode_intervals(&WorkoutUpdateDto {
                name: "Easy".to_string(),
                description: Some("- 5km Z2 Pace".to_string()),
                day: None,
            }),
        );
    }

    #[test]
    fn availability_event_is_encoded_with_an_explicit_null_cap() {
        // IntervalsClientWriteTest.`availability AC 20 to 23 and 126 to 127 …` pins the exact
        // wire bodies, including `"max_training_time":null` sent as such (AC 37).
        let sick = AvailabilityEventDto {
            category: AvailabilityCategory::Sick,
            start_date_local: "2026-12-07T00:00:00".to_string(),
            end_date_local: "2026-12-10T00:00:00".to_string(),
            name: "Sick".to_string(),
            training_availability: "LIMITED".to_string(),
            max_training_time: Some(serde_json::json!(2700)),
            description: None,
            external_id: None,
        };
        assert_eq!(
            r#"{"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00","name":"Sick","training_availability":"LIMITED","max_training_time":2700}"#,
            encode_intervals(&sick),
        );
        let holiday = AvailabilityEventDto {
            category: AvailabilityCategory::Holiday,
            training_availability: "NORMAL".to_string(),
            max_training_time: Some(Value::Null),
            description: Some(String::new()),
            ..sick
        };
        assert_eq!(
            r#"{"category":"HOLIDAY","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00","name":"Sick","training_availability":"NORMAL","max_training_time":null,"description":""}"#,
            encode_intervals(&holiday),
        );
    }
}
