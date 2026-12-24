use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::fmt;

use chrono::NaiveDate;
use runningcoach_data::preference_records::{AthleteSettings, PlanRecord};
use runningcoach_domain::anchor::AnchorCandidate;
use runningcoach_domain::availability::DayAvailability;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::injury_report::InjuryReport;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::plan_generator::DayNum;
use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::plan_goal::PlanGoalInput;
use runningcoach_domain::plan_readiness::PlanReadinessState;
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::PlanValidation;
use runningcoach_domain::plan_spec::PlanSpec;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::race_readiness::ReadinessSignals;
use runningcoach_domain::recent_run_pattern::RunPattern;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::safe_build_warning::SafeBuildWarning;
use runningcoach_domain::training_load::{
    FitnessProjectionDay, FitnessStartSource, WorkoutLoadEstimate,
};
use runningcoach_domain::training_method::MethodId;
use runningcoach_domain::verification_report::VerificationReport;
use runningcoach_domain::wellness::WellnessRecord;
use runningcoach_domain::workout_model::{DistanceUnit, VolumeUnit};

pub const CALENDAR_UNREAD_NOTE: &str = "Your intervals.icu calendar could not be read, so sick, holiday and injury days are not taken into account.";
pub const GOAL_NEEDS_EFFORT: &str = "No goal predicted without a race or hard effort.";
pub const GOAL_NEEDS_BASE: &str = "No goal predicted until you have the base to race for time.";
pub const FIELD_NAME: &str = "name";
pub const FIELD_CURRENT_VOLUME: &str = "currentVolume";
pub const FIELD_GOAL_TIME: &str = "goalTime";

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Prefill {
    RunPattern,
    PlanType,
    DownWeeks,
    RaceDistance,
    RaceDate,
    Name,
    Goal,
}

impl Prefill {
    pub const ALL: [Prefill; 7] = [
        Prefill::RunPattern,
        Prefill::PlanType,
        Prefill::DownWeeks,
        Prefill::RaceDistance,
        Prefill::RaceDate,
        Prefill::Name,
        Prefill::Goal,
    ];

    pub fn fields(self) -> &'static [&'static str] {
        match self {
            Prefill::RunPattern => &["runsPerWeek", "longRunDay"],
            Prefill::PlanType => &["raceDay", "startDate"],
            Prefill::DownWeeks => &["downWeeks"],
            Prefill::RaceDistance => &["raceDistanceM"],
            Prefill::RaceDate => &["raceDate"],
            Prefill::Name => &[FIELD_NAME],
            Prefill::Goal => &[FIELD_GOAL_TIME],
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct TypedVolume {
    pub text: String,
    pub per_unit: f64,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct VolumeInput {
    pub text: String,
    pub typed: Option<TypedVolume>,
}

impl VolumeInput {
    pub fn typed(text: impl Into<String>, per_unit: f64) -> Self {
        let text = text.into();
        let canonical = text
            .trim()
            .parse::<f64>()
            .ok()
            .filter(|value| value.is_finite())
            .map(|value| decimal(value * per_unit))
            .unwrap_or_else(|| text.clone());
        Self {
            text: canonical,
            typed: Some(TypedVolume { text, per_unit }),
        }
    }

    pub fn number(&self) -> Option<f64> {
        self.text
            .trim()
            .parse::<f64>()
            .ok()
            .filter(|value| value.is_finite() && *value > 0.0)
    }

    pub fn display(&self, per_unit: f64) -> String {
        if let Some(typed) = self
            .typed
            .as_ref()
            .filter(|typed| typed.per_unit == per_unit)
        {
            return typed.text.clone();
        }
        self.number()
            .map(|value| decimal_one(value / per_unit))
            .unwrap_or_else(|| self.text.clone())
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct LoadedInputs {
    pub today: Option<NaiveDate>,
    pub settings: AthleteSettings,
    pub distance_basis: Option<ProgressionBasis>,
    pub time_basis: Option<ProgressionBasis>,
    pub spans: Vec<CalendarSpan>,
    pub calendar_events: Vec<CalendarEvent>,
    pub events_through: Option<NaiveDate>,
    pub history_runs: Vec<RunActivity>,
    pub reports: Vec<InjuryReport>,
    pub applied: Option<AppliedPlanRead>,
    pub upcoming_race: Option<CalendarEvent>,
    pub readiness: Option<ReadinessSignals>,
    pub weekdays: Option<BTreeMap<DayNum, DayAvailability>>,
    pub pattern: Option<RunPattern>,
    pub athlete_first_name: Option<String>,
    pub taken_names: BTreeSet<String>,
    pub wellness_records: Vec<WellnessRecord>,
    pub wellness_available: bool,
    pub wellness_through: Option<NaiveDate>,
    pub calendar_readable: bool,
    pub form_as_percent: bool,
}

impl Default for LoadedInputs {
    fn default() -> Self {
        Self {
            today: None,
            settings: AthleteSettings::default(),
            distance_basis: None,
            time_basis: None,
            spans: Vec::new(),
            calendar_events: Vec::new(),
            events_through: None,
            history_runs: Vec::new(),
            reports: Vec::new(),
            applied: None,
            upcoming_race: None,
            readiness: None,
            weekdays: None,
            pattern: None,
            athlete_first_name: None,
            taken_names: BTreeSet::new(),
            wellness_records: Vec::new(),
            wellness_available: true,
            wellness_through: None,
            calendar_readable: true,
            form_as_percent: false,
        }
    }
}

impl LoadedInputs {
    pub fn basis(&self, unit: VolumeUnit) -> Option<&ProgressionBasis> {
        match unit {
            VolumeUnit::DistanceM => self.distance_basis.as_ref(),
            VolumeUnit::TimeSec => self.time_basis.as_ref(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct AppliedPlanRead {
    pub record: Option<PlanRecord>,
    pub folder_id: Option<i64>,
    pub moved_events: BTreeMap<i64, i64>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ProjectedStartingFigures {
    pub quality_weeks: i32,
    pub covered_future_weeks: i32,
    pub uses_projection: bool,
    pub as_of: NaiveDate,
    pub basis: ProgressionBasis,
    pub pattern: Option<RunPattern>,
    pub readiness: Option<ReadinessSignals>,
    pub projected_anchor: Option<AnchorCandidate>,
    pub fitness_loads: Option<HashMap<NaiveDate, f64>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct HandOffNotice {
    pub last_recovery_day: NaiveDate,
    pub start_date: NaiveDate,
    pub v_race: Option<f64>,
    pub method: MethodId,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct FormErrors {
    pub left: BTreeSet<String>,
    pub submitted: bool,
}

impl FormErrors {
    pub fn shown<'a>(
        &'a self,
        errors: &'a BTreeMap<String, String>,
        prefilled: &'a BTreeSet<Prefill>,
    ) -> BTreeMap<String, String> {
        if self.submitted {
            return errors.clone();
        }
        let prefilled_fields: BTreeSet<&str> = prefilled
            .iter()
            .flat_map(|item| item.fields().iter().copied())
            .collect();
        errors
            .iter()
            .filter(|(field, _)| {
                self.left.contains(field.as_str()) || prefilled_fields.contains(field.as_str())
            })
            .map(|(field, message)| (field.clone(), message.clone()))
            .collect()
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct DraftEdit {
    pub method: MethodId,
    pub plan_type: PlanType,
    pub distance_unit: DistanceUnit,
    pub name: String,
    pub start_date: Option<NaiveDate>,
    pub race_date: Option<NaiveDate>,
    pub race_distance_m: f64,
    pub goal_time: String,
    pub runs_per_week: i32,
    pub unavailable_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
    pub current_volume: VolumeInput,
    pub ceiling: VolumeInput,
    pub base_weeks: String,
    pub down_week_every: Option<i32>,
    pub hard_effort_ids: BTreeSet<String>,
    pub manual_race: Option<ManualRaceResult>,
    pub post_race_date: Option<NaiveDate>,
    pub post_race_distance_m: f64,
}

impl Default for DraftEdit {
    fn default() -> Self {
        Self {
            method: MethodId::Daniels,
            plan_type: PlanType::Race,
            distance_unit: DistanceUnit::MI,
            name: String::new(),
            start_date: None,
            race_date: None,
            race_distance_m: runningcoach_domain::constants::FIVE_K_M,
            goal_time: String::new(),
            runs_per_week: 5,
            unavailable_days: BTreeSet::new(),
            long_run_day: 6,
            current_volume: VolumeInput::default(),
            ceiling: VolumeInput::default(),
            base_weeks: String::new(),
            down_week_every: None,
            hard_effort_ids: BTreeSet::new(),
            manual_race: None,
            post_race_date: None,
            post_race_distance_m: runningcoach_domain::constants::FIVE_K_M,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct GeneratorPreview {
    pub request: PlanRequest,
    pub spec: PlanSpec,
    pub plan: GeneratedPlan,
    pub validation: PlanValidation,
    pub warning: Option<SafeBuildWarning>,
    pub checks: VerificationReport,
    pub readiness: Option<PlanReadinessState>,
    pub workout_loads: HashMap<i64, WorkoutLoadEstimate>,
    pub fitness_projection: Vec<FitnessProjectionDay>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct GeneratorState {
    pub loading: bool,
    pub error: Option<String>,
    pub selection_epoch: i64,
    pub load_revision: u64,
    pub draft_revision: u64,
    pub preview_revision: u64,
    pub draft: DraftEdit,
    pub loaded: LoadedInputs,
    pub touched: BTreeSet<Prefill>,
    pub prefilled: BTreeSet<Prefill>,
    pub auto_named: bool,
    pub form_errors: FormErrors,
    pub selected_anchor: Option<AnchorCandidate>,
    pub base_anchor: Option<AnchorCandidate>,
    pub anchor_edited: bool,
    pub anchor_projected: bool,
    pub candidates: Vec<AnchorCandidate>,
    pub recent_runs: Vec<RunActivity>,
    pub threshold_hr_floor: Option<f64>,
    pub limited_weekdays: BTreeMap<DayNum, Option<i32>>,
    pub computed_current_volume: Option<f64>,
    pub computed_recent_longest_run: Option<f64>,
    pub default_ceiling: Option<f64>,
    pub projected_figures: Option<ProjectedStartingFigures>,
    pub field_errors: BTreeMap<String, String>,
    pub preview: Option<GeneratorPreview>,
    pub blocked_reason: Option<String>,
    pub calendar_note: Option<String>,
    pub goal_note: Option<String>,
    pub race_day_note: Option<String>,
    pub hand_off: Option<HandOffNotice>,
    pub starting_fitness: Option<f64>,
    pub starting_fatigue: Option<f64>,
    pub starting_fitness_source: Option<FitnessStartSource>,
    pub starting_fitness_date: Option<NaiveDate>,
}

impl Default for GeneratorState {
    fn default() -> Self {
        Self {
            loading: false,
            error: None,
            selection_epoch: 0,
            load_revision: 0,
            draft_revision: 0,
            preview_revision: 0,
            draft: DraftEdit::default(),
            loaded: LoadedInputs::default(),
            touched: BTreeSet::new(),
            prefilled: BTreeSet::new(),
            auto_named: false,
            form_errors: FormErrors::default(),
            selected_anchor: None,
            base_anchor: None,
            anchor_edited: false,
            anchor_projected: false,
            candidates: Vec::new(),
            recent_runs: Vec::new(),
            threshold_hr_floor: None,
            limited_weekdays: BTreeMap::new(),
            computed_current_volume: None,
            computed_recent_longest_run: None,
            default_ceiling: None,
            projected_figures: None,
            field_errors: BTreeMap::new(),
            preview: None,
            blocked_reason: Some("Reading the athlete's runs from intervals.icu…".to_string()),
            calendar_note: None,
            goal_note: None,
            race_day_note: None,
            hand_off: None,
            starting_fitness: None,
            starting_fatigue: None,
            starting_fitness_source: None,
            starting_fitness_date: None,
        }
    }
}

impl GeneratorState {
    pub fn shown_errors(&self) -> BTreeMap<String, String> {
        self.form_errors.shown(&self.field_errors, &self.prefilled)
    }

    pub fn current_volume_value(&self) -> Option<f64> {
        if self.draft.current_volume.text.trim().is_empty() {
            self.computed_current_volume
        } else {
            self.draft.current_volume.number()
        }
    }

    pub fn available_goal(&self) -> Option<PlanGoalInput> {
        request::goal(&self.draft, &mut BTreeMap::new(), |_| None)
    }

    pub fn clear_derived(&mut self) {
        self.preview = None;
        self.preview_revision = self.preview_revision.wrapping_add(1);
        self.projected_figures = None;
        self.default_ceiling = None;
        self.blocked_reason = Some("The preview is building.".to_string());
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GeneratorLoadError {
    Read(String),
    StaleSelection,
}

impl fmt::Display for GeneratorLoadError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Read(message) => f.write_str(message),
            Self::StaleSelection => f.write_str("The selected athlete changed while loading."),
        }
    }
}

impl std::error::Error for GeneratorLoadError {}

use crate::generator::request;

fn decimal(value: f64) -> String {
    runningcoach_domain::decimal_format::format_decimal(value).unwrap_or_else(|_| value.to_string())
}

fn decimal_one(value: f64) -> String {
    runningcoach_domain::decimal_format::format_one_decimal(value)
        .trim_end_matches(".0")
        .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_volume_preserves_clear_and_display_text() {
        let typed = VolumeInput::typed("32.5", 1_609.344);
        assert_eq!(typed.text, "52303.68");
        assert_eq!(typed.display(1_609.344), "32.5");
        assert_eq!(VolumeInput::default().display(1_609.344), "");
    }

    #[test]
    fn prefilled_errors_are_shown_but_new_field_errors_wait_for_leave() {
        let errors = BTreeMap::from([
            ("name".to_string(), "name error".to_string()),
            ("raceDate".to_string(), "date error".to_string()),
        ]);
        let form = FormErrors {
            left: BTreeSet::new(),
            submitted: false,
        };
        assert_eq!(
            form.shown(&errors, &BTreeSet::from([Prefill::RaceDate])),
            BTreeMap::from([("raceDate".to_string(), "date error".to_string())])
        );
    }
}
