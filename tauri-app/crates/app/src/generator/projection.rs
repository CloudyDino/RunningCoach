use std::collections::{BTreeMap, HashMap};

use chrono::NaiveDate;
use runningcoach_domain::analytics;
use runningcoach_domain::anchor;
use runningcoach_domain::plan_generator;
use runningcoach_domain::plan_readiness;
use runningcoach_domain::plan_request_validator;
use runningcoach_domain::plan_verifier::PlanVerifier;
use runningcoach_domain::projected_history;
use runningcoach_domain::race_readiness::{self, ReadinessSignals};
use runningcoach_domain::training_load;
use runningcoach_domain::training_method::method_for;
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::{VolumeUnit, Zone};

use crate::generator::state::{
    GeneratorPreview, GeneratorState, LoadedInputs, ProjectedStartingFigures,
};

pub fn starting_figures(
    state: &GeneratorState,
    loaded: &LoadedInputs,
) -> Option<ProjectedStartingFigures> {
    let today = loaded.today?;
    let start = state
        .draft
        .start_date
        .unwrap_or_else(|| plan_request_validator::default_start_date(today));
    if !projected_history::is_future_start(today, start) {
        return None;
    }
    let base_anchor = state.base_anchor.clone().or_else(|| {
        (!state.anchor_projected)
            .then(|| state.selected_anchor.clone())
            .flatten()
    });
    let method = method_for(state.draft.method);
    let bands = base_anchor
        .as_ref()
        .and_then(|candidate| method.bands(anchor::anchor_vdot(candidate)).ok());
    let history = projected_history::build(
        &loaded.history_runs,
        &loaded.calendar_events,
        today,
        start,
        &method,
        bands.as_ref(),
        &loaded.spans,
    )?;
    let uses_projection = history.has_future_coverage();
    let distance_basis = if uses_projection {
        analytics::volume_basis(
            &history.activities,
            history.as_of,
            VolumeUnit::DistanceM,
            &loaded.reports,
            &loaded.spans,
        )
    } else {
        loaded.distance_basis.clone().unwrap_or_default()
    };
    let time_basis = if uses_projection {
        analytics::volume_basis(
            &history.activities,
            history.as_of,
            VolumeUnit::TimeSec,
            &loaded.reports,
            &loaded.spans,
        )
    } else {
        loaded.time_basis.clone().unwrap_or_default()
    };
    let basis = match method.volume_unit() {
        VolumeUnit::DistanceM => distance_basis.clone(),
        VolumeUnit::TimeSec => time_basis.clone(),
    };
    let pattern = if uses_projection {
        analytics::recent_run_pattern(&history.activities, history.as_of, &loaded.spans)
    } else {
        loaded.pattern.clone()
    };
    let readiness = if uses_projection {
        Some(ReadinessSignals {
            weekly_distance_m: distance_basis.current_volume,
            longest_run_m: analytics::longest_run(
                &history.activities,
                history.as_of,
                analytics::READINESS_LONGEST_RUN_WEEKS,
                VolumeUnit::DistanceM,
            ),
            runs_per_week: pattern.as_ref().map(|pattern| pattern.runs_per_week),
            weekly_time_sec: time_basis.current_volume,
            weeks_with_runs: analytics::weeks_with_runs(
                &history.activities,
                history.as_of,
                race_readiness::HISTORY_WEEKS as i64,
            ),
        })
    } else {
        loaded.readiness.clone()
    };
    let fitness_loads = if uses_projection {
        projected_loads(&history, base_anchor.as_ref(), bands.as_ref(), loaded)
    } else {
        None
    };
    Some(ProjectedStartingFigures {
        quality_weeks: history.quality_weeks,
        covered_future_weeks: history.covered_future_weeks,
        uses_projection,
        as_of: history.as_of,
        basis,
        pattern,
        readiness,
        projected_anchor: uses_projection
            .then(|| {
                projected_history::projected_anchor(base_anchor.as_ref(), history.quality_weeks)
            })
            .flatten(),
        fitness_loads,
    })
}

fn projected_loads(
    history: &projected_history::ProjectedHistory,
    base: Option<&anchor::AnchorCandidate>,
    bands: Option<&runningcoach_domain::training_method::MethodBands>,
    loaded: &LoadedInputs,
) -> Option<HashMap<NaiveDate, f64>> {
    let threshold = runningcoach_domain::vdot::zones(base.map(anchor::anchor_vdot)?)
        .t
        .mid_sec_per_mi();
    let scale = training_load::calibrate(&loaded.history_runs, threshold).scale;
    let bands = bands?;
    let mut by_day: HashMap<NaiveDate, f64> = HashMap::new();
    for (date, workout) in history
        .planned_workouts
        .iter()
        .filter(|(date, _)| *date < history.as_of)
    {
        let Some(doc) = workout.doc.as_ref() else {
            continue;
        };
        let leaves = doc
            .leaves()
            .into_iter()
            .map(|leaf| {
                let mut leaf = leaf;
                if leaf.pace.is_none() && leaf.stated_pace.is_none() {
                    let zone = workout_classifier::stated_zone(&leaf).unwrap_or_else(|| {
                        workout_classifier::leaf_zone_with_bands(&leaf, Some(bands))
                    });
                    leaf.pace = Some(projected_load_band(zone, bands));
                }
                leaf
            })
            .map(runningcoach_domain::workout_model::StepNode::Leaf)
            .collect::<Vec<_>>();
        *by_day.entry(*date).or_default() +=
            training_load::estimate(&leaves, threshold, scale).load;
    }
    Some(by_day)
}

fn projected_load_band(
    zone: Zone,
    bands: &runningcoach_domain::training_method::MethodBands,
) -> runningcoach_domain::workout_model::PaceBand {
    match zone {
        Zone::E => Some(bands.e),
        Zone::M => bands.m,
        Zone::T => bands.t,
        Zone::I => bands.i,
        Zone::R | Zone::Stride | Zone::Hill => bands.r,
        Zone::SubT => bands.sub_t6.or(bands.sub_t3).or(bands.sub_t10),
        Zone::Rest => Some(bands.rest),
    }
    .unwrap_or(bands.e)
}

pub fn build_preview(state: &mut GeneratorState) {
    let loaded = state.loaded.clone();
    let (request, errors) = super::request::read(state, &loaded);
    if request.is_none() {
        state.field_errors.extend(errors);
        state.blocked_reason = first_blocked(&state.field_errors);
        return;
    }
    let request = request.expect("checked above");
    state.field_errors.clear();
    state.field_errors.extend(errors.clone());
    if !errors.is_empty() {
        state.blocked_reason = first_blocked(&errors);
        return;
    }
    if state.draft.ceiling.text.trim().is_empty() && request.volume_ceiling.is_none() {
        state.default_ceiling = plan_request_validator::default_ceiling(&request);
    }
    let validation = plan_request_validator::validate(&request);
    let plan_request_validator::PlanValidation::Ok { spec } = &validation else {
        state.field_errors.extend(validation_errors(&validation));
        state.blocked_reason = validation_message(&validation);
        return;
    };
    let plan = match plan_generator::generate(spec) {
        Ok(plan) => plan,
        Err(error) => {
            state.error = Some(error.to_string());
            state.blocked_reason = Some(error.to_string());
            return;
        }
    };
    let warning = plan_request_validator::safe_build_warning(&plan, spec.volume_ceiling);
    let checks = PlanVerifier::pre_write_generated(&plan, request.today);
    let readiness =
        plan_readiness::assess(&request, &plan).map(plan_readiness::PlanReadinessState::Assessed);
    let threshold = plan
        .bands
        .t
        .or(plan.bands.sub_t6)
        .or(plan.bands.sub_t3)
        .or(plan.bands.sub_t10)
        .unwrap_or(plan.bands.e)
        .mid_sec_per_mi();
    let load_scale = training_load::calibrate(&state.loaded.history_runs, threshold).scale;
    let mut workout_loads = HashMap::new();
    let mut daily_loads: HashMap<NaiveDate, f64> = HashMap::new();
    for (index, workout) in plan.workouts.iter().enumerate() {
        let estimate = training_load::estimate(&workout.steps, threshold, load_scale);
        *daily_loads.entry(workout.date).or_default() += estimate.load;
        workout_loads.insert(index as i64 + 1, estimate);
    }
    let start = spec.start_date;
    let starting = training_load::starting_values(
        &state.loaded.wellness_records,
        request.today,
        start,
        state.loaded.wellness_available,
        state
            .projected_figures
            .as_ref()
            .and_then(|figures| figures.fitness_loads.as_ref()),
    );
    let projection_end = plan
        .workouts
        .last()
        .map(|workout| workout.date)
        .unwrap_or(start);
    let fitness_projection = training_load::project(
        start,
        projection_end,
        starting.date,
        starting.fitness,
        starting.fatigue,
        &daily_loads,
    );
    state.starting_fitness = Some(starting.fitness);
    state.starting_fatigue = Some(starting.fatigue);
    state.starting_fitness_source = Some(starting.source);
    state.starting_fitness_date = Some(starting.date);
    state.blocked_reason = None;
    state.preview_revision = state.preview_revision.wrapping_add(1);
    state.preview = Some(GeneratorPreview {
        request,
        spec: spec.clone(),
        plan,
        validation,
        warning,
        checks,
        readiness,
        workout_loads,
        fitness_projection,
    });
}

fn validation_errors(
    validation: &plan_request_validator::PlanValidation,
) -> BTreeMap<String, String> {
    match validation {
        plan_request_validator::PlanValidation::Invalid { errors } => errors
            .iter()
            .map(|error| (error.field.clone(), error.message.clone()))
            .collect(),
        _ => BTreeMap::new(),
    }
}

fn validation_message(validation: &plan_request_validator::PlanValidation) -> Option<String> {
    match validation {
        plan_request_validator::PlanValidation::Blocked { message } => Some(message.clone()),
        plan_request_validator::PlanValidation::Invalid { errors } => {
            errors.first().map(|error| error.message.clone())
        }
        _ => None,
    }
}

fn first_blocked(errors: &BTreeMap<String, String>) -> Option<String> {
    errors.values().next().cloned()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Duration;
    use runningcoach_domain::anchor::{AnchorCandidate, AnchorSource};
    use runningcoach_domain::calendar_event::CalendarEvent;
    use runningcoach_domain::constants::{FIVE_K_M, METERS_PER_MILE};
    use runningcoach_domain::workout_model::{DistanceUnit, LeafStep, StepIntensity, WorkoutDoc};

    fn date(value: &str) -> NaiveDate {
        NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
    }

    fn quality_event(id: i64, day: NaiveDate) -> CalendarEvent {
        let mut event = CalendarEvent::new(
            id,
            CalendarEvent::WORKOUT,
            day,
            "Threshold",
            Some(7),
            Some(id),
        );
        event.r#type = Some("Run".to_string());
        event.doc = Some(WorkoutDoc {
            steps: vec![runningcoach_domain::workout_model::StepNode::Leaf(
                LeafStep::new(
                    Some("T"),
                    None,
                    Some(3.0 * METERS_PER_MILE),
                    Some(DistanceUnit::MI),
                    None,
                    StepIntensity::Active,
                ),
            )],
        });
        event
    }

    fn base_state(start: NaiveDate) -> GeneratorState {
        let anchor = AnchorCandidate {
            source: AnchorSource::Race,
            date: date("2025-11-20"),
            distance_m: FIVE_K_M,
            time_sec: 1_500.0,
            activity_id: Some("race".to_string()),
        };
        let mut state = GeneratorState::default();
        state.draft.start_date = Some(start);
        state.selected_anchor = Some(anchor.clone());
        state.base_anchor = Some(anchor);
        state
    }

    #[test]
    fn six_quality_weeks_project_the_anchor_by_at_most_one_point() {
        let loaded = LoadedInputs {
            today: Some(date("2026-01-05")),
            calendar_events: (0..6)
                .map(|week: i64| quality_event(week, date("2026-01-07") + Duration::weeks(week)))
                .collect(),
            distance_basis: Some(Default::default()),
            time_basis: Some(Default::default()),
            ..Default::default()
        };
        let state = base_state(date("2026-02-23"));

        let figures = starting_figures(&state, &loaded).expect("future projection");

        assert!(figures.uses_projection);
        assert_eq!(6, figures.quality_weeks);
        let projected = figures.projected_anchor.expect("projected VDOT");
        assert!(
            anchor::anchor_vdot(&projected)
                - anchor::anchor_vdot(state.base_anchor.as_ref().unwrap())
                <= 1.001
        );
    }

    #[test]
    fn a_start_in_the_current_week_does_not_get_future_figures() {
        let loaded = LoadedInputs {
            today: Some(date("2026-01-05")),
            ..Default::default()
        };
        assert!(starting_figures(&base_state(date("2026-01-08")), &loaded).is_none());
    }
}
