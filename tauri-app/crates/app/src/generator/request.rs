use std::collections::BTreeMap;

use chrono::Duration;
use runningcoach_domain::plan_goal::{PlanGoalInput, RecoveryRace};
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::{
    self, ValidationError, FIELD_RACE_DATE, FIELD_RACE_DAY, FIELD_WEEKS,
};
use runningcoach_domain::plan_spec::PlanSpec;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::time_format;
use runningcoach_domain::training_method::method_for;

use crate::generator::state::{
    DraftEdit, GeneratorLoadError, GeneratorState, LoadedInputs, FIELD_CURRENT_VOLUME,
    FIELD_GOAL_TIME,
};

pub const WEEKS_NUMBER_MESSAGE: &str = "Enter the weeks as a whole number.";
pub const GOAL_TIME_MESSAGE: &str = "Enter the goal time as h:mm:ss or m:ss.";
pub const GOAL_TOO_LONG_MESSAGE: &str = "Enter a goal time of at most 24:00:00.";

pub fn goal(
    draft: &DraftEdit,
    errors: &mut BTreeMap<String, String>,
    v_race: impl FnOnce(RecoveryRace) -> Option<f64>,
) -> Option<PlanGoalInput> {
    match draft.plan_type {
        PlanType::Race => {
            if !draft.goal_time.trim().is_empty()
                && time_format::parse_race_time(&draft.goal_time).is_none()
            {
                errors.insert(FIELD_GOAL_TIME.to_string(), GOAL_TIME_MESSAGE.to_string());
            } else if time_format::parse_goal_time(&draft.goal_time).is_none()
                && !draft.goal_time.trim().is_empty()
            {
                errors.insert(
                    FIELD_GOAL_TIME.to_string(),
                    GOAL_TOO_LONG_MESSAGE.to_string(),
                );
            }
            if draft.race_date.is_none() {
                errors.insert(
                    FIELD_RACE_DATE.to_string(),
                    plan_request_validator::RACE_DATE_MISSING.to_string(),
                );
            }
            draft.race_date.map(|date| PlanGoalInput::Race {
                date: Some(date),
                distance_m: draft.race_distance_m,
            })
        }
        PlanType::Base => {
            let text = draft.base_weeks.trim();
            let weeks = if text.is_empty() {
                Some(plan_request_validator::DEFAULT_BASE_WEEKS)
            } else if is_whole_number(text) {
                text.parse::<i32>().ok().or(Some(i32::MAX))
            } else {
                errors.insert(FIELD_WEEKS.to_string(), WEEKS_NUMBER_MESSAGE.to_string());
                None
            };
            match weeks {
                Some(value) if plan_request_validator::base_weeks().contains(&value) => {
                    Some(PlanGoalInput::Base { weeks: value })
                }
                Some(_) => {
                    errors.insert(
                        FIELD_WEEKS.to_string(),
                        plan_request_validator::base_weeks_message(),
                    );
                    None
                }
                None => None,
            }
        }
        PlanType::Maintenance => Some(PlanGoalInput::Maintenance),
        PlanType::PostRace => {
            if draft.post_race_date.is_none() {
                errors.insert(
                    FIELD_RACE_DAY.to_string(),
                    plan_request_validator::RACE_DAY_MISSING.to_string(),
                );
            }
            let race = draft.post_race_date.map(|race_date| RecoveryRace {
                race_date,
                race_distance_m: draft.post_race_distance_m,
            });
            race.map(|race| PlanGoalInput::PostRace {
                race: Some(race),
                v_race: v_race(race),
            })
        }
    }
}

pub fn read(
    state: &GeneratorState,
    loaded: &LoadedInputs,
) -> (Option<PlanRequest>, BTreeMap<String, String>) {
    let mut errors = BTreeMap::new();
    let draft = &state.draft;
    let method = method_for(draft.method);
    let goal = goal(draft, &mut errors, |_| {
        state
            .computed_current_volume
            .or_else(|| draft.current_volume.number())
    });
    let today = loaded.today;
    let has_ceiling = draft.plan_type != PlanType::PostRace;
    let ceiling = if has_ceiling {
        positive_input(
            &draft.ceiling,
            runningcoach_domain::plan_request_validator::FIELD_VOLUME_CEILING,
            "weekly volume ceiling",
            &mut errors,
        )
    } else {
        None
    };
    positive_input(
        &draft.current_volume,
        FIELD_CURRENT_VOLUME,
        "starting weekly volume",
        &mut errors,
    );
    let current_volume = state.current_volume_value();
    if has_ceiling && draft.current_volume.text.trim().is_empty() && current_volume.is_none() {
        errors.insert(
            FIELD_CURRENT_VOLUME.to_string(),
            plan_request_validator::NO_CURRENT_VOLUME_MESSAGE.to_string(),
        );
        if draft.ceiling.text.trim().is_empty() {
            errors.insert(
                plan_request_validator::FIELD_VOLUME_CEILING.to_string(),
                plan_request_validator::NO_CEILING_MESSAGE.to_string(),
            );
        }
    }
    let (Some(goal), Some(today)) = (goal, today) else {
        return (None, errors);
    };
    let start = draft
        .start_date
        .unwrap_or_else(|| plan_request_validator::default_start_date(today));
    let basis = state
        .projected_figures
        .as_ref()
        .map(|figures| figures.basis.clone())
        .or_else(|| loaded.basis(method.volume_unit()).cloned())
        .unwrap_or_default();
    let availability = crate::generator::defaults::availability(&goal, start, loaded);
    let request = PlanRequest {
        name: draft.name.trim().to_string(),
        method,
        anchor: state.selected_anchor.clone(),
        goal,
        start_date: draft.start_date,
        runs_per_week: draft.runs_per_week,
        unavailable_days: draft.unavailable_days.clone(),
        long_run_day: draft.long_run_day,
        volume_ceiling: ceiling,
        today,
        basis: ProgressionBasis {
            current_volume,
            recent_longest_run: state.computed_recent_longest_run,
            current_volume_edited: !draft.current_volume.text.trim().is_empty(),
            ..basis
        },
        goal_time_sec: if matches!(draft.plan_type, PlanType::Race) {
            time_format::parse_goal_time(&draft.goal_time)
        } else {
            None
        },
        down_week_every: draft
            .down_week_every
            .filter(|_| draft.plan_type.has_down_weeks()),
        availability,
        limited_weekdays: state
            .limited_weekdays
            .iter()
            .map(|(day, cap)| (*day, *cap))
            .collect(),
        distance_unit: draft.distance_unit,
        anchor_projected: state.anchor_projected,
    };
    (Some(request), errors)
}

pub fn validate(request: &PlanRequest) -> Result<PlanSpec, Vec<ValidationError>> {
    match plan_request_validator::validate(request) {
        runningcoach_domain::plan_request_validator::PlanValidation::Ok { spec } => Ok(spec),
        runningcoach_domain::plan_request_validator::PlanValidation::Invalid { errors } => {
            Err(errors)
        }
        runningcoach_domain::plan_request_validator::PlanValidation::Blocked { message } => {
            Err(vec![ValidationError {
                field: "preview".to_string(),
                message,
            }])
        }
    }
}

fn positive_input(
    input: &crate::generator::state::VolumeInput,
    field: &str,
    label: &str,
    errors: &mut BTreeMap<String, String>,
) -> Option<f64> {
    let value = input.number();
    if value.is_none() && !input.text.trim().is_empty() {
        errors.insert(
            field.to_string(),
            format!("Enter the {label} as a positive number."),
        );
    }
    value
}

fn is_whole_number(text: &str) -> bool {
    let digits = text.strip_prefix('-').unwrap_or(text);
    !digits.is_empty() && digits.bytes().all(|byte| byte.is_ascii_digit())
}

pub fn read_error(errors: &BTreeMap<String, String>) -> Option<GeneratorLoadError> {
    errors
        .values()
        .next()
        .cloned()
        .map(GeneratorLoadError::Read)
}

pub fn plan_last_day(
    state: &GeneratorState,
    today: chrono::NaiveDate,
) -> Option<chrono::NaiveDate> {
    let start = state
        .draft
        .start_date
        .unwrap_or_else(|| plan_request_validator::default_start_date(today));
    goal(&state.draft, &mut BTreeMap::new(), |_| None)?
        .goal()
        .map(|goal| goal.last_day(start))
}

pub fn events_through(
    day: chrono::NaiveDate,
    last_day: Option<chrono::NaiveDate>,
) -> chrono::NaiveDate {
    let default = plan_request_validator::default_start_date(day)
        + Duration::weeks(plan_request_validator::LONGEST_PLAN_WEEKS as i64);
    last_day.map_or(default, |last_day| last_day.max(default))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::generator::state::VolumeInput;

    fn d(value: &str) -> chrono::NaiveDate {
        chrono::NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn race_request_reports_exact_missing_and_volume_errors_together() {
        let mut state = GeneratorState::default();
        state.draft.start_date = Some(d("2026-12-16"));
        state.draft.current_volume = VolumeInput::default();
        state.draft.ceiling = VolumeInput::default();
        let loaded = LoadedInputs {
            today: Some(d("2026-12-09")),
            ..Default::default()
        };

        let (request, errors) = read(&state, &loaded);

        assert!(request.is_none());
        assert_eq!(
            errors.keys().cloned().collect::<Vec<_>>(),
            [
                FIELD_CURRENT_VOLUME.to_string(),
                FIELD_RACE_DATE.to_string(),
                plan_request_validator::FIELD_VOLUME_CEILING.to_string(),
            ]
        );
    }

    #[test]
    fn base_weeks_keep_whole_number_and_range_distinct() {
        let mut draft = DraftEdit {
            plan_type: PlanType::Base,
            base_weeks: "abc".to_string(),
            ..Default::default()
        };
        let mut errors = BTreeMap::new();
        assert!(goal(&draft, &mut errors, |_| None).is_none());
        assert_eq!(errors[FIELD_WEEKS], WEEKS_NUMBER_MESSAGE);

        errors.clear();
        draft.base_weeks = "31".to_string();
        assert!(goal(&draft, &mut errors, |_| None).is_none());
        assert_eq!(errors[FIELD_WEEKS], "Choose 6 to 30 weeks.");
    }

    #[test]
    fn typed_current_volume_survives_a_missing_computed_basis() {
        let loaded = LoadedInputs::default();
        let mut state = GeneratorState::default();
        state.draft.current_volume = VolumeInput::typed("32.5", 1_609.344);

        assert_eq!(state.current_volume_value(), Some(52_303.68));
        assert_eq!(state.draft.current_volume.display(1_609.344), "32.5");
        assert!(loaded.distance_basis.is_none());
    }
}
