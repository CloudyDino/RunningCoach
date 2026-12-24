use std::collections::{BTreeMap, HashMap, HashSet};

use chrono::NaiveDate;
use runningcoach_domain::anchor::{self, AnchorSource};
use runningcoach_domain::constants::{
    FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M,
};
use runningcoach_domain::hard_days::WorkoutKind;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::plan_generator::DayNum;
use runningcoach_domain::plan_request_validator;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::planned_week::PlanPhaseName;
use runningcoach_domain::time_format;
use runningcoach_domain::training_method::MethodId;
use runningcoach_domain::verification_report::CheckStatus;
use runningcoach_domain::workout_model::DistanceUnit;
use serde::{Deserialize, Serialize};

use crate::generator::state::{DraftEdit, GeneratorLoadError, GeneratorState, VolumeInput};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PlanDraftEdit {
    pub revision: u64,
    pub selection_epoch: i64,
    pub draft: PlanDraftDto,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PlanRaceResultDto {
    pub day: String,
    pub distance: String,
    pub time: String,
}

impl PlanRaceResultDto {
    pub fn to_domain(&self, today: NaiveDate) -> Result<ManualRaceResult, GeneratorLoadError> {
        let date = NaiveDate::parse_from_str(&self.day, "%Y-%m-%d").map_err(|_| {
            GeneratorLoadError::Read(
                "Choose a date and enter a finish time as h:mm:ss or m:ss.".to_string(),
            )
        })?;
        let distance_m = race_distance(&self.distance).ok_or_else(|| {
            GeneratorLoadError::Read("Choose a standard race distance.".to_string())
        })?;
        let time_sec = time_format::parse_race_time(&self.time).ok_or_else(|| {
            GeneratorLoadError::Read(
                "Choose a date and enter a finish time as h:mm:ss or m:ss.".to_string(),
            )
        })? as f64;
        if date > today || distance_m <= 0.0 || time_sec <= 0.0 {
            return Err(GeneratorLoadError::Read(
                "Choose a date and enter a finish time as h:mm:ss or m:ss.".to_string(),
            ));
        }
        Ok(ManualRaceResult {
            date,
            distance_m,
            time_sec,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PlanDraftDto {
    pub name: String,
    pub r#type: String,
    pub method: String,
    pub start: String,
    pub race: String,
    pub race_distance: String,
    pub goal: String,
    pub weeks: String,
    pub runs: i32,
    pub days: Vec<DayNum>,
    pub long_day: DayNum,
    pub start_volume: String,
    pub peak_volume: String,
    pub down_every: Option<i32>,
    pub hard_efforts: Vec<String>,
    pub race_result: Option<PlanRaceResultDto>,
    pub post_race_date: String,
    pub volume_unit: String,
}

impl PlanDraftDto {
    pub fn to_domain(
        &self,
        method: MethodId,
        display_unit: DistanceUnit,
    ) -> Result<DraftEdit, GeneratorLoadError> {
        let plan_type = match self.r#type.as_str() {
            "Race" => PlanType::Race,
            "Base building" => PlanType::Base,
            "Maintenance" => PlanType::Maintenance,
            "Post-race recovery" => PlanType::PostRace,
            other => {
                return Err(GeneratorLoadError::Read(format!(
                    "Unknown plan type: {other}"
                )))
            }
        };
        let per_unit = volume_per_unit(method, display_unit);
        let unavailable = (0..7).filter(|day| !self.days.contains(day)).collect();
        Ok(DraftEdit {
            method,
            plan_type,
            distance_unit: display_unit,
            name: self.name.clone(),
            start_date: optional_date(&self.start)?,
            race_date: optional_date(&self.race)?,
            race_distance_m: race_distance(&self.race_distance).unwrap_or(FIVE_K_M),
            goal_time: self.goal.clone(),
            runs_per_week: self.runs,
            unavailable_days: unavailable,
            long_run_day: self.long_day,
            current_volume: VolumeInput::typed(self.start_volume.clone(), per_unit),
            ceiling: VolumeInput::typed(self.peak_volume.clone(), per_unit),
            base_weeks: self.weeks.clone(),
            down_week_every: self.down_every,
            hard_effort_ids: self.hard_efforts.iter().cloned().collect(),
            manual_race: self.race_result.as_ref().map(|result| ManualRaceResult {
                date: NaiveDate::parse_from_str(&result.day, "%Y-%m-%d").unwrap_or_default(),
                distance_m: race_distance(&result.distance).unwrap_or(FIVE_K_M),
                time_sec: time_format::parse_race_time(&result.time).unwrap_or(0) as f64,
            }),
            post_race_date: optional_date(&self.post_race_date)?,
            post_race_distance_m: race_distance(&self.race_distance).unwrap_or(FIVE_K_M),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorAnchorDto {
    pub source: String,
    pub vdot: Option<f64>,
    pub typical_easy_pace: Option<f64>,
    pub projected: bool,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorWorkoutDto {
    pub id: String,
    pub day: String,
    pub title: String,
    pub kind: String,
    pub volume: f64,
    pub miles: f64,
    pub minutes: f64,
    pub load: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorWeekDto {
    pub start: String,
    pub volume: f64,
    pub miles: f64,
    pub phase: String,
    pub away: bool,
    pub down: bool,
    pub workouts: Vec<GeneratorWorkoutDto>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorFitnessPointDto {
    pub day: String,
    pub fitness: f64,
    pub fatigue: f64,
    pub form: f64,
    pub projected: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorChecklistDto {
    pub label: String,
    pub value: Option<String>,
    pub need: String,
    pub done: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorPreviewDto {
    pub name: String,
    pub weeks: Vec<GeneratorWeekDto>,
    pub vdot: f64,
    pub notices: Vec<String>,
    pub checks: GeneratorChecksDto,
    pub loads: HashMap<String, f64>,
    pub fitness: GeneratorFitnessDto,
    pub request_revision: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorChecksDto {
    pub passed: usize,
    pub total: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorFitnessDto {
    pub points: Vec<GeneratorFitnessPointDto>,
    pub percent: bool,
    pub zones: Vec<String>,
    pub floors: Vec<f64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorPreviewStateDto {
    pub status: String,
    pub value: Option<GeneratorPreviewDto>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GeneratorStateDto {
    pub draft_revision: u64,
    pub selection_epoch: i64,
    pub draft: PlanDraftDto,
    pub errors: BTreeMap<String, String>,
    pub anchor: GeneratorAnchorDto,
    pub history_weeks: i64,
    pub preview: GeneratorPreviewStateDto,
    pub loading: bool,
    pub checklist: Vec<GeneratorChecklistDto>,
    pub blocked_reason: Option<String>,
    pub calendar_note: Option<String>,
    pub volume_unit: String,
    pub writes_available: bool,
}

impl GeneratorStateDto {
    pub fn from_state(state: &GeneratorState) -> Self {
        let errors = state.shown_errors();
        let anchor = anchor(state);
        let draft = draft(state);
        let checklist = checklist(state, &anchor.label);
        let status = if state.loading {
            "building"
        } else if state.preview.is_some() {
            "ready"
        } else if state.error.is_some() {
            "error"
        } else {
            "waiting"
        };
        Self {
            draft_revision: state.draft_revision,
            selection_epoch: state.selection_epoch,
            draft,
            errors,
            anchor,
            history_weeks: runningcoach_domain::constants::LOOKBACK_WEEKS as i64,
            preview: GeneratorPreviewStateDto {
                status: status.to_string(),
                value: state
                    .preview
                    .as_ref()
                    .map(|preview| preview_dto(state, preview)),
                error: state.error.clone(),
            },
            loading: state.loading,
            checklist,
            blocked_reason: state.blocked_reason.clone(),
            calendar_note: state.calendar_note.clone(),
            volume_unit: volume_unit(state.draft.method, state.draft.distance_unit),
            writes_available: false,
        }
    }
}

fn draft(state: &GeneratorState) -> PlanDraftDto {
    let draft = &state.draft;
    let unit = volume_per_unit(draft.method, draft.distance_unit);
    PlanDraftDto {
        name: draft.name.clone(),
        r#type: match draft.plan_type {
            PlanType::Race => "Race",
            PlanType::Base => "Base building",
            PlanType::Maintenance => "Maintenance",
            PlanType::PostRace => "Post-race recovery",
        }
        .to_string(),
        method: match draft.method {
            MethodId::Daniels => "Daniels",
            MethodId::Singles => "Norwegian Singles",
        }
        .to_string(),
        start: date(draft.start_date),
        race: date(draft.race_date),
        race_distance: race_name(draft.race_distance_m),
        goal: draft.goal_time.clone(),
        weeks: draft.base_weeks.clone(),
        runs: draft.runs_per_week,
        days: (0..7)
            .filter(|day| !draft.unavailable_days.contains(day))
            .collect(),
        long_day: draft.long_run_day,
        start_volume: draft.current_volume.display(unit),
        peak_volume: draft.ceiling.display(unit),
        down_every: draft.down_week_every,
        hard_efforts: draft.hard_effort_ids.iter().cloned().collect(),
        race_result: draft.manual_race.as_ref().map(|result| PlanRaceResultDto {
            day: result.date.to_string(),
            distance: race_name(result.distance_m),
            time: time_format::format_duration(result.time_sec as i64),
        }),
        post_race_date: date(draft.post_race_date),
        volume_unit: volume_unit(draft.method, draft.distance_unit),
    }
}

fn anchor(state: &GeneratorState) -> GeneratorAnchorDto {
    let selected = state.selected_anchor.as_ref();
    let source = match selected.map(|candidate| candidate.source) {
        Some(AnchorSource::Race) => "race",
        Some(AnchorSource::HardEffort) => "effort",
        Some(AnchorSource::Manual) => "race",
        Some(AnchorSource::EasyRuns) => "easy",
        None => "none",
    };
    let label = selected.map_or("None yet".to_string(), |candidate| match candidate.source {
        AnchorSource::EasyRuns => "estimated from your easy runs".to_string(),
        AnchorSource::Manual => "Entered by hand".to_string(),
        AnchorSource::HardEffort => "Hard effort".to_string(),
        AnchorSource::Race => "Race".to_string(),
    });
    GeneratorAnchorDto {
        source: source.to_string(),
        vdot: selected.map(anchor::anchor_vdot),
        typical_easy_pace: anchor::typical_easy_pace(
            &state.recent_runs,
            &state
                .draft
                .hard_effort_ids
                .iter()
                .cloned()
                .collect::<HashSet<_>>(),
            state.loaded.today.unwrap_or_default(),
            state.threshold_hr_floor,
        ),
        projected: state.anchor_projected,
        label,
    }
}

fn preview_dto(
    state: &GeneratorState,
    preview: &crate::generator::state::GeneratorPreview,
) -> GeneratorPreviewDto {
    let threshold = preview
        .plan
        .bands
        .t
        .or(preview.plan.bands.sub_t6)
        .or(preview.plan.bands.sub_t3)
        .or(preview.plan.bands.sub_t10)
        .unwrap_or(preview.plan.bands.e)
        .mid_sec_per_mi();
    let weeks: Vec<GeneratorWeekDto> = preview
        .plan
        .weeks
        .iter()
        .map(|week| {
            let start =
                preview.plan.spec.folder_start() + chrono::Duration::weeks(week.index as i64);
            let workouts = preview
                .plan
                .workouts
                .iter()
                .enumerate()
                .filter(|(_, workout)| workout.week_index == week.index)
                .map(|(index, workout)| {
                    let id = (index + 1).to_string();
                    let load = preview
                        .workout_loads
                        .get(&(index as i64 + 1))
                        .map(|load| load.load)
                        .unwrap_or(0.0);
                    GeneratorWorkoutDto {
                        id: id.clone(),
                        day: workout.date.to_string(),
                        title: workout.name.clone(),
                        kind: workout_kind(workout.kind),
                        volume: workout.volume,
                        miles: if preview.plan.spec.method.volume_unit()
                            == runningcoach_domain::workout_model::VolumeUnit::DistanceM
                        {
                            workout.volume / METERS_PER_MILE
                        } else {
                            0.0
                        },
                        minutes: estimated_minutes(&workout.steps, threshold),
                        load,
                    }
                })
                .collect();
            GeneratorWeekDto {
                start: start.to_string(),
                volume: week.volume,
                miles: if preview.plan.spec.method.volume_unit()
                    == runningcoach_domain::workout_model::VolumeUnit::DistanceM
                {
                    week.volume / METERS_PER_MILE
                } else {
                    0.0
                },
                phase: week
                    .phase
                    .map(phase_name)
                    .unwrap_or_else(|| "Build".to_string()),
                away: preview
                    .plan
                    .spec
                    .availability
                    .days
                    .iter()
                    .any(|(day, value)| {
                        *day >= start
                            && *day < start + chrono::Duration::weeks(1)
                            && value.availability
                                == runningcoach_domain::availability::Availability::Unavailable
                    }),
                down: week.down_week,
                workouts,
            }
        })
        .collect();
    let loads = preview
        .workout_loads
        .iter()
        .map(|(id, load)| (id.to_string(), load.load))
        .collect();
    let notices = preview
        .warning
        .as_ref()
        .map(|warning| {
            vec![warning.message(&|value| {
                format!(
                    "{} {}",
                    runningcoach_domain::decimal_format::format_one_decimal(
                        value
                            / if preview.plan.spec.method.volume_unit()
                                == runningcoach_domain::workout_model::VolumeUnit::DistanceM
                            {
                                state.draft.distance_unit.metres()
                            } else {
                                60.0
                            }
                    ),
                    volume_unit(state.draft.method, state.draft.distance_unit)
                )
            })]
        })
        .unwrap_or_default();
    let passed = preview
        .checks
        .checks
        .iter()
        .filter(|check| check.status != CheckStatus::Fail)
        .count();
    GeneratorPreviewDto {
        name: preview.plan.spec.name.clone(),
        weeks,
        vdot: preview
            .request
            .anchor
            .as_ref()
            .map(anchor::anchor_vdot)
            .unwrap_or(0.0),
        notices,
        checks: GeneratorChecksDto {
            passed,
            total: preview.checks.checks.len(),
        },
        loads,
        fitness: GeneratorFitnessDto {
            points: preview
                .fitness_projection
                .iter()
                .map(|point| GeneratorFitnessPointDto {
                    day: point.date.to_string(),
                    fitness: point.fitness,
                    fatigue: point.fatigue,
                    form: point.form(),
                    projected: point.date > preview.request.today,
                })
                .collect(),
            percent: state.loaded.form_as_percent,
            zones: vec![
                "Fresh".to_string(),
                "Balanced".to_string(),
                "Tired".to_string(),
            ],
            floors: vec![-10.0, 0.0, 10.0],
        },
        request_revision: state.draft_revision,
    }
}

fn checklist(state: &GeneratorState, anchor: &str) -> Vec<GeneratorChecklistDto> {
    let mut items = vec![GeneratorChecklistDto {
        label: "Method".to_string(),
        value: Some(
            match state.draft.method {
                MethodId::Daniels => "Daniels",
                MethodId::Singles => "Norwegian Singles",
            }
            .to_string(),
        ),
        need: "a method".to_string(),
        done: true,
    }];
    if state.draft.plan_type == PlanType::Race {
        items.push(check(
            "Race distance",
            Some(race_name(state.draft.race_distance_m)),
            "a race distance",
        ));
        items.push(check(
            "Race date",
            state
                .draft
                .race_date
                .map(|date| date.format("%a %-d %b %Y").to_string()),
            "a race date",
        ));
    } else if state.draft.plan_type == PlanType::Base {
        items.push(check(
            "Weeks",
            (!state.draft.base_weeks.trim().is_empty())
                .then(|| state.draft.base_weeks.clone())
                .or(Some(plan_request_validator::DEFAULT_BASE_WEEKS.to_string())),
            "the number of weeks",
        ));
    } else if state.draft.plan_type == PlanType::PostRace {
        items.push(check(
            "Race day",
            state.draft.post_race_date.map(|date| date.to_string()),
            "a race day",
        ));
    }
    items.push(check(
        "Start",
        state.draft.start_date.map(|date| date.to_string()),
        "a start date",
    ));
    items.push(check(
        "Fitness anchor",
        Some(anchor.to_string()),
        "a fitness anchor",
    ));
    items
}

fn check(label: &str, value: Option<String>, need: &str) -> GeneratorChecklistDto {
    GeneratorChecklistDto {
        label: label.to_string(),
        done: value.is_some(),
        value,
        need: need.to_string(),
    }
}

fn optional_date(value: &str) -> Result<Option<NaiveDate>, GeneratorLoadError> {
    if value.trim().is_empty() {
        return Ok(None);
    }
    NaiveDate::parse_from_str(value, "%Y-%m-%d")
        .map(Some)
        .map_err(|_| GeneratorLoadError::Read("Enter a date as YYYY-MM-DD.".to_string()))
}

fn date(value: Option<NaiveDate>) -> String {
    value.map(|date| date.to_string()).unwrap_or_default()
}

fn race_distance(label: &str) -> Option<f64> {
    match label {
        "5K" => Some(FIVE_K_M),
        "10K" => Some(TEN_K_M),
        "Half marathon" => Some(HALF_MARATHON_M),
        "Marathon" => Some(MARATHON_M),
        _ => None,
    }
}

fn race_name(distance: f64) -> String {
    if (distance - FIVE_K_M).abs() < 1.0 {
        "5K"
    } else if (distance - TEN_K_M).abs() < 1.0 {
        "10K"
    } else if (distance - HALF_MARATHON_M).abs() < 1.0 {
        "Half marathon"
    } else if (distance - MARATHON_M).abs() < 1.0 {
        "Marathon"
    } else {
        "5K"
    }
    .to_string()
}

fn volume_per_unit(method: MethodId, unit: DistanceUnit) -> f64 {
    match method {
        MethodId::Daniels => unit.metres(),
        MethodId::Singles => 60.0,
    }
}

fn volume_unit(method: MethodId, unit: DistanceUnit) -> String {
    match method {
        MethodId::Daniels => unit.label().to_string(),
        MethodId::Singles => "min".to_string(),
    }
}

fn workout_kind(kind: WorkoutKind) -> String {
    match kind {
        WorkoutKind::Easy => "Easy",
        WorkoutKind::Long => "Long",
        WorkoutKind::Quality => "Threshold",
        WorkoutKind::Race => "Race",
    }
    .to_string()
}

fn phase_name(phase: PlanPhaseName) -> String {
    match phase {
        PlanPhaseName::Base => "Base",
        PlanPhaseName::Build => "Build",
        PlanPhaseName::Peak => "Peak",
        PlanPhaseName::Taper => "Taper",
    }
    .to_string()
}

fn estimated_minutes(
    steps: &[runningcoach_domain::workout_model::StepNode],
    _threshold: f64,
) -> f64 {
    steps
        .iter()
        .map(|step| match step {
            runningcoach_domain::workout_model::StepNode::Leaf(leaf) => leaf.volume(
                runningcoach_domain::workout_model::VolumeUnit::TimeSec,
                false,
            ),
            runningcoach_domain::workout_model::StepNode::Repeat(repeat) => {
                repeat.reps as f64
                    * repeat
                        .steps
                        .iter()
                        .map(|leaf| {
                            leaf.volume(
                                runningcoach_domain::workout_model::VolumeUnit::TimeSec,
                                false,
                            )
                        })
                        .sum::<f64>()
            }
        })
        .sum::<f64>()
        / 60.0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::generator::state::GeneratorState;

    #[test]
    fn target_neutral_state_has_versioned_draft_identity_and_display_unit() {
        let mut state = GeneratorState {
            selection_epoch: 4,
            draft_revision: 9,
            ..Default::default()
        };
        state.draft.current_volume = VolumeInput::typed("30.5", METERS_PER_MILE);
        let dto = GeneratorStateDto::from_state(&state);
        let value = serde_json::to_value(&dto).expect("DTO serializes");

        assert_eq!(value["selectionEpoch"], 4);
        assert_eq!(value["draftRevision"], 9);
        assert_eq!(value["draft"]["startVolume"], "30.5");
        assert_eq!(value["volumeUnit"], "mi");
    }
}
