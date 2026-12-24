//! The new app's canonical plan-details block. This is deliberately unrelated to the removed
//! Kotlin `runningcoach:v1` format: Kotlin records are foreign text and are never decoded.

use chrono::NaiveDate;
use indexmap::IndexMap;
use serde::{Deserialize, Serialize};

use crate::preference_records::{
    DateRangeRecord, FitnessAnchorRecord, GoalBeforeLayoffRecord, PlanRecord,
    ProgressionBasisRecord, StretchRecord, WeekLevelsRecord,
};

pub const PLAN_DETAILS_SCHEMA_VERSION: u32 = 1;
pub const MAX_PLAN_DETAILS_BLOCK: usize = 262_144;
pub const PLAN_DETAILS_PREFIX: &str = "<!-- runningcoach:plan-details\n";
pub const PLAN_DETAILS_SUFFIX: &str = "\n-->";
pub const PLAN_DETAILS_NAMESPACE: &str = "<!-- runningcoach:";

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SharedPlanDetails {
    #[serde(rename = "schemaVersion")]
    pub schema_version: u32,
    pub folder_id: i64,
    pub owner_id: String,
    pub athlete_id: String,
    pub method: String,
    pub race_date: Option<NaiveDate>,
    #[serde(serialize_with = "crate::finite::option")]
    pub race_distance_meters: Option<f64>,
    pub requested_start_date: Option<NaiveDate>,
    pub runs_per_week: Option<i32>,
    #[serde(serialize_with = "crate::finite::option")]
    pub peak_ceiling: Option<f64>,
    pub basis: Option<ProgressionBasisRecord>,
    pub goal_time_sec: Option<i32>,
    pub goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    pub origin: String,
    pub plan_type: String,
    pub taper_weeks: Option<i32>,
    pub down_week_every: Option<i32>,
    pub down_week_indexes: Vec<i32>,
    #[serde(serialize_with = "crate::finite::map")]
    pub replaced_longest_runs: IndexMap<i64, f64>,
    #[serde(serialize_with = "crate::finite::map")]
    pub replaced_volumes: IndexMap<i64, f64>,
    pub stretches: Vec<StretchRecord>,
    pub limited_weekdays: IndexMap<String, Option<i32>>,
    #[serde(serialize_with = "crate::finite::option_map")]
    pub run_caps: Option<IndexMap<NaiveDate, f64>>,
    pub run_days: Option<Vec<String>>,
    pub long_run_day: Option<String>,
    pub levels: Option<WeekLevelsRecord>,
    pub revised_from: Option<i64>,
    pub realigned_layoff: Option<DateRangeRecord>,
    #[serde(serialize_with = "crate::finite::option")]
    pub post_race_volume: Option<f64>,
    #[serde(serialize_with = "crate::finite::option")]
    pub build_peak_week: Option<f64>,
    pub built_on: Option<NaiveDate>,
    pub paces_estimated: bool,
    pub distance_unit: Option<String>,
    pub walks_counted: Option<bool>,
    #[serde(serialize_with = "crate::finite::option")]
    pub daniels_max_run_meters: Option<f64>,
    pub guard_held_weeks: Vec<i32>,
    #[serde(serialize_with = "crate::finite::option")]
    pub volume_ceiling_meters: Option<f64>,
    #[serde(serialize_with = "crate::finite::option")]
    pub volume_ceiling_seconds: Option<f64>,
    pub volume_ceiling_meters_configured: bool,
    pub volume_ceiling_seconds_configured: bool,
    pub fitness_anchor: Option<FitnessAnchorRecord>,
}

impl SharedPlanDetails {
    pub fn from_record(record: &PlanRecord) -> Self {
        Self {
            schema_version: PLAN_DETAILS_SCHEMA_VERSION,
            folder_id: record.folder_id,
            owner_id: record.owner_id.clone(),
            athlete_id: record.athlete_id.clone(),
            method: record.method.clone(),
            race_date: record.race_date,
            race_distance_meters: record.race_distance_meters,
            requested_start_date: record.requested_start_date,
            runs_per_week: record.runs_per_week,
            peak_ceiling: record.peak_ceiling,
            basis: record.basis.clone(),
            goal_time_sec: record.goal_time_sec,
            goal_before_layoff: record.goal_before_layoff.clone(),
            origin: record.origin.clone(),
            plan_type: record.plan_type.clone(),
            taper_weeks: record.taper_weeks,
            down_week_every: record.down_week_every,
            down_week_indexes: record.down_week_indexes.clone(),
            replaced_longest_runs: record.replaced_longest_runs.clone(),
            replaced_volumes: record.replaced_volumes.clone(),
            stretches: record.stretches.clone(),
            limited_weekdays: record.limited_weekdays.clone(),
            run_caps: record.run_caps.clone(),
            run_days: record.run_days.clone(),
            long_run_day: record.long_run_day.clone(),
            levels: record.levels.clone(),
            revised_from: record.revised_from,
            realigned_layoff: record.realigned_layoff.clone(),
            post_race_volume: record.post_race_volume,
            build_peak_week: record.build_peak_week,
            built_on: record.built_on,
            paces_estimated: record.paces_estimated,
            distance_unit: record.distance_unit.clone(),
            walks_counted: record.walks_counted,
            daniels_max_run_meters: record.daniels_max_run_meters,
            guard_held_weeks: record.guard_held_weeks.clone(),
            volume_ceiling_meters: record.volume_ceiling_meters,
            volume_ceiling_seconds: record.volume_ceiling_seconds,
            volume_ceiling_meters_configured: record.volume_ceiling_meters_configured,
            volume_ceiling_seconds_configured: record.volume_ceiling_seconds_configured,
            fitness_anchor: record.fitness_anchor.clone(),
        }
    }

    pub fn to_record(&self) -> PlanRecord {
        PlanRecord {
            record_schema_version: PlanRecord::RECORD_SCHEMA_VERSION,
            folder_id: self.folder_id,
            owner_id: self.owner_id.clone(),
            athlete_id: self.athlete_id.clone(),
            method: self.method.clone(),
            race_date: self.race_date,
            race_distance_meters: self.race_distance_meters,
            requested_start_date: self.requested_start_date,
            runs_per_week: self.runs_per_week,
            peak_ceiling: self.peak_ceiling,
            basis: self.basis.clone(),
            goal_time_sec: self.goal_time_sec,
            goal_before_layoff: self.goal_before_layoff.clone(),
            origin: self.origin.clone(),
            plan_type: self.plan_type.clone(),
            taper_weeks: self.taper_weeks,
            down_week_every: self.down_week_every,
            down_week_indexes: self.down_week_indexes.clone(),
            replaced_longest_runs: self.replaced_longest_runs.clone(),
            replaced_volumes: self.replaced_volumes.clone(),
            stretches: self.stretches.clone(),
            limited_weekdays: self.limited_weekdays.clone(),
            run_caps: self.run_caps.clone(),
            run_days: self.run_days.clone(),
            long_run_day: self.long_run_day.clone(),
            levels: self.levels.clone(),
            revised_from: self.revised_from,
            realigned_layoff: self.realigned_layoff.clone(),
            post_race_volume: self.post_race_volume,
            moved_events: IndexMap::new(),
            moved_workouts: IndexMap::new(),
            accepted_deviations: Vec::new(),
            build_peak_week: self.build_peak_week,
            built_on: self.built_on,
            paces_estimated: self.paces_estimated,
            distance_unit: self.distance_unit.clone(),
            walks_counted: self.walks_counted,
            deleted_workouts: IndexMap::new(),
            daniels_max_run_meters: self.daniels_max_run_meters,
            guard_held_weeks: self.guard_held_weeks.clone(),
            volume_ceiling_meters: self.volume_ceiling_meters,
            volume_ceiling_seconds: self.volume_ceiling_seconds,
            volume_ceiling_meters_configured: self.volume_ceiling_meters_configured,
            volume_ceiling_seconds_configured: self.volume_ceiling_seconds_configured,
            fitness_anchor: self.fitness_anchor.clone(),
            ..PlanRecord::default()
        }
    }

    pub fn apply_to(&self, local: &PlanRecord) -> PlanRecord {
        let mut merged = self.to_record();
        merged.moved_events = local.moved_events.clone();
        merged.moved_workouts = local.moved_workouts.clone();
        merged.accepted_deviations = local.accepted_deviations.clone();
        merged.deleted_workouts = local.deleted_workouts.clone();
        merged.shared_details_pending = local.shared_details_pending.clone();
        merged.shared_details_baseline = local.shared_details_baseline.clone();
        merged.shared_details_notice = local.shared_details_notice;
        merged
    }

    pub fn validate_schema(&self) -> Result<(), PlanDetailsBlockError> {
        if self.schema_version != PLAN_DETAILS_SCHEMA_VERSION {
            return Err(PlanDetailsBlockError::Unsupported {
                found: self.schema_version,
                supported: PLAN_DETAILS_SCHEMA_VERSION,
            });
        }
        if self.folder_id <= 0
            || self.owner_id.trim().is_empty()
            || self.athlete_id.trim().is_empty()
            || !matches!(self.method.as_str(), "DANIELS" | "SINGLES")
            || !matches!(self.origin.as_str(), "GENERATED" | "EXTERNAL")
            || !matches!(
                self.plan_type.as_str(),
                "RACE" | "BASE" | "MAINTENANCE" | "POST_RACE"
            )
            || self
                .distance_unit
                .as_deref()
                .is_some_and(|unit| !matches!(unit, "MI" | "KM"))
        {
            return Err(PlanDetailsBlockError::invalid(
                "plan details identity is invalid",
            ));
        }
        let finite_nonnegative =
            |value: Option<f64>| value.is_none_or(|value| value.is_finite() && value >= 0.0);
        if !finite_nonnegative(self.race_distance_meters)
            || !finite_nonnegative(self.peak_ceiling)
            || !finite_nonnegative(self.volume_ceiling_meters)
            || !finite_nonnegative(self.volume_ceiling_seconds)
            || !finite_nonnegative(self.post_race_volume)
            || !finite_nonnegative(self.build_peak_week)
            || self
                .daniels_max_run_meters
                .is_some_and(|value| !value.is_finite() || value <= 0.0)
            || self.goal_time_sec.is_some_and(|value| value <= 0)
            || self.fitness_anchor.as_ref().is_some_and(|anchor| {
                !anchor.distance_meters.is_finite()
                    || anchor.distance_meters <= 0.0
                    || !anchor.time_seconds.is_finite()
                    || anchor.time_seconds <= 0.0
                    || !anchor.vdot.is_finite()
                    || anchor.vdot <= 0.0
            })
            || self.volume_ceiling_meters.is_some() && !self.volume_ceiling_meters_configured
            || self.volume_ceiling_seconds.is_some() && !self.volume_ceiling_seconds_configured
        {
            return Err(PlanDetailsBlockError::invalid(
                "plan details value is invalid",
            ));
        }
        if self.stretches.iter().any(|range| {
            range.first > range.last
                || !matches!(range.availability.as_str(), "LIMITED" | "UNAVAILABLE")
                || range.cap_sec.is_some_and(|cap| cap < 0)
        }) || self
            .realigned_layoff
            .as_ref()
            .is_some_and(|range| range.first > range.last)
            || self.goal_before_layoff.as_ref().is_some_and(|goal| {
                goal.layoff_last
                    .is_some_and(|last| last < goal.layoff_start)
                    || goal.goal_time_sec <= 0
            })
        {
            return Err(PlanDetailsBlockError::invalid(
                "plan details date range is invalid",
            ));
        }
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum PlanDetailsRead {
    Found(SharedPlanDetails),
    Absent,
    Foreign,
    Malformed(String),
    Unsupported { found: u32, supported: u32 },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlanDetailsBlockError {
    Foreign,
    Malformed(String),
    Unsupported { found: u32, supported: u32 },
    Encode(String),
}

impl PlanDetailsBlockError {
    fn invalid(message: impl Into<String>) -> Self {
        Self::Malformed(message.into())
    }
}

impl std::fmt::Display for PlanDetailsBlockError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Foreign => f.write_str("the folder details use a foreign or older marker"),
            Self::Malformed(message) => f.write_str(message),
            Self::Unsupported { found, supported } => write!(
                f,
                "plan details use schema version {found}; this build supports {supported}"
            ),
            Self::Encode(message) => write!(f, "plan details could not be encoded: {message}"),
        }
    }
}

impl std::error::Error for PlanDetailsBlockError {}

pub fn decode(description: Option<&str>) -> PlanDetailsRead {
    let Some(text) = description else {
        return PlanDetailsRead::Absent;
    };
    let Some(bounds) = locate(text) else {
        if text.contains(PLAN_DETAILS_NAMESPACE) {
            return if text.contains("<-- runningcoach:plan-details")
                || text.contains("<!- runningcoach:plan-details")
                || text.contains("<!-- runningcoach:plan-details")
            {
                PlanDetailsRead::Malformed("the plan-details block is malformed".to_string())
            } else {
                PlanDetailsRead::Foreign
            };
        }
        return PlanDetailsRead::Absent;
    };
    let bounds = match bounds {
        Located::Valid(bounds) => bounds,
        Located::Malformed(message) => return PlanDetailsRead::Malformed(message),
    };
    let payload = &text[bounds.payload_start..bounds.payload_end];
    if payload.len() > MAX_PLAN_DETAILS_BLOCK {
        return PlanDetailsRead::Malformed("the plan-details block is too large".to_string());
    }
    let value = match serde_json::from_str::<serde_json::Value>(payload) {
        Ok(value) => value,
        Err(_) => {
            return PlanDetailsRead::Malformed(
                "the plan-details payload does not parse".to_string(),
            )
        }
    };
    let Some(found) = value
        .get("schemaVersion")
        .and_then(serde_json::Value::as_u64)
        .and_then(|found| u32::try_from(found).ok())
    else {
        return PlanDetailsRead::Malformed(
            "the plan-details payload has no schema version".to_string(),
        );
    };
    if found != PLAN_DETAILS_SCHEMA_VERSION {
        return PlanDetailsRead::Unsupported {
            found,
            supported: PLAN_DETAILS_SCHEMA_VERSION,
        };
    }
    let details: SharedPlanDetails = match serde_json::from_value(value) {
        Ok(details) => details,
        Err(_) => {
            return PlanDetailsRead::Malformed(
                "the plan-details payload does not decode".to_string(),
            )
        }
    };
    if let Err(error) = details.validate_schema() {
        return match error {
            PlanDetailsBlockError::Unsupported { found, supported } => {
                PlanDetailsRead::Unsupported { found, supported }
            }
            _ => PlanDetailsRead::Malformed(error.to_string()),
        };
    }
    match serde_json::to_string(&details) {
        Ok(canonical) if canonical == payload => PlanDetailsRead::Found(details),
        Ok(_) => PlanDetailsRead::Malformed(
            "the plan-details payload is not in canonical form".to_string(),
        ),
        Err(_) => PlanDetailsRead::Malformed(
            "the plan-details payload could not be canonicalized".to_string(),
        ),
    }
}

pub fn encode(details: &SharedPlanDetails) -> Result<String, PlanDetailsBlockError> {
    details.validate_schema()?;
    let payload = serde_json::to_string(details)
        .map_err(|error| PlanDetailsBlockError::Encode(error.to_string()))?;
    if payload.len() > MAX_PLAN_DETAILS_BLOCK {
        return Err(PlanDetailsBlockError::invalid("plan details are too large"));
    }
    Ok(format!(
        "{PLAN_DETAILS_PREFIX}{payload}{PLAN_DETAILS_SUFFIX}"
    ))
}

pub fn replace(
    existing: Option<&str>,
    details: &SharedPlanDetails,
) -> Result<String, PlanDetailsBlockError> {
    let block = encode(details)?;
    let text = existing.unwrap_or_default();
    match locate(text) {
        Some(Located::Valid(bounds)) => {
            if !matches!(decode(existing), PlanDetailsRead::Found(_)) {
                return Err(PlanDetailsBlockError::invalid(
                    "the existing plan-details block is invalid",
                ));
            }
            Ok(format!(
                "{}{}{}",
                &text[..bounds.start],
                block,
                &text[bounds.end..]
            ))
        }
        Some(Located::Malformed(message)) => Err(PlanDetailsBlockError::Malformed(message)),
        None => match decode(existing) {
            PlanDetailsRead::Absent => {
                if text.is_empty() {
                    Ok(format!("Created by RunningCoach.\n{block}"))
                } else {
                    let separator = if text.ends_with('\n') { "" } else { "\n" };
                    Ok(format!("{text}{separator}{block}"))
                }
            }
            PlanDetailsRead::Foreign => Err(PlanDetailsBlockError::Foreign),
            PlanDetailsRead::Malformed(message) => Err(PlanDetailsBlockError::Malformed(message)),
            PlanDetailsRead::Unsupported { found, supported } => {
                Err(PlanDetailsBlockError::Unsupported { found, supported })
            }
            PlanDetailsRead::Found(_) => Err(PlanDetailsBlockError::Malformed(
                "the plan-details block could not be located".to_string(),
            )),
        },
    }
}

struct Bounds {
    start: usize,
    payload_start: usize,
    payload_end: usize,
    end: usize,
}

enum Located {
    Valid(Bounds),
    Malformed(String),
}

fn locate(text: &str) -> Option<Located> {
    let starts: Vec<_> = text.match_indices(PLAN_DETAILS_PREFIX).collect();
    let namespace_count = text.match_indices(PLAN_DETAILS_NAMESPACE).count();
    if starts.is_empty() {
        if text.contains("<!-- runningcoach:plan-details") {
            return Some(Located::Malformed(
                "the plan-details block is malformed".to_string(),
            ));
        }
        return None;
    }
    if starts.len() != 1 || namespace_count != 1 {
        return Some(Located::Malformed(
            "the description holds duplicate or mixed plan-details blocks".to_string(),
        ));
    }
    let start = starts[0].0;
    let payload_start = start + PLAN_DETAILS_PREFIX.len();
    let relative_end = text[payload_start..].find(PLAN_DETAILS_SUFFIX)?;
    let payload_end = payload_start + relative_end;
    let end = payload_end + PLAN_DETAILS_SUFFIX.len();
    Some(Located::Valid(Bounds {
        start,
        payload_start,
        payload_end,
        end,
    }))
}
