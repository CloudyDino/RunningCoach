use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};
use runningcoach_domain::anchor::{self, AnchorCandidate, AnchorSource};
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_span::READ_LOOKBACK_DAYS;
use runningcoach_domain::constants::FIVE_K_M;
use runningcoach_domain::plan_availability;
use runningcoach_domain::plan_goal::{PlanGoalInput, RecoveryRace};
use runningcoach_domain::plan_request_validator;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::recent_run_pattern::RunPattern;
use runningcoach_domain::training_method::method_for;

use crate::generator::state::{AppliedPlanRead, DraftEdit, GeneratorState, LoadedInputs, Prefill};

pub const HAND_OFF_DAYS: i64 = 7;
pub const EVENTS_LOOKBACK_WEEKS: i64 = 12;

pub fn apply(mut state: GeneratorState, loaded: &LoadedInputs) -> GeneratorState {
    let Some(today) = loaded.today else {
        return state;
    };
    if state.draft.start_date.is_none() && !state.touched.contains(&Prefill::PlanType) {
        state.draft.start_date = Some(plan_request_validator::default_start_date(today));
    }
    refresh(&mut state, loaded, today);
    state
}

pub fn refresh(state: &mut GeneratorState, loaded: &LoadedInputs, today: NaiveDate) {
    let touched = state.touched.clone();
    with_run_pattern(state, loaded, &touched);
    with_recent_race(state, loaded, &touched, today);
    with_race_fields(state, loaded, &touched);
    if !touched.contains(&Prefill::DownWeeks) {
        state.draft.down_week_every = method_for(state.draft.method).default_down_week_every();
    }
    with_anchor(state, loaded);
    with_projected_figures(state, loaded);
    with_computed_volume(state, loaded);
    with_goal_note(state);
    with_default_name(state, loaded, &touched);
    state.calendar_note =
        (!loaded.calendar_readable).then(|| super::state::CALENDAR_UNREAD_NOTE.to_string());
}

pub fn availability(
    goal: &PlanGoalInput,
    start: NaiveDate,
    loaded: &LoadedInputs,
) -> plan_availability::PlanAvailability {
    let Some(goal) = goal.goal() else {
        return plan_availability::PlanAvailability::none();
    };
    let last = goal.last_day(start);
    let from = start - Duration::days(READ_LOOKBACK_DAYS);
    plan_availability::around(&loaded.spans, from, start, last, &[])
}

pub fn with_run_pattern(
    state: &mut GeneratorState,
    loaded: &LoadedInputs,
    touched: &BTreeSet<Prefill>,
) {
    if touched.contains(&Prefill::RunPattern) {
        return;
    }
    let availability = loaded.weekdays.as_ref().map(|weekdays| {
        weekdays
            .iter()
            .filter(|(_, day)| day.availability != Availability::Normal)
            .map(|(day, value)| (*day, value.availability, value.cap_sec))
            .collect::<Vec<_>>()
    });
    let has_profile = availability.as_ref().is_some_and(|days| !days.is_empty());
    let pattern = if has_profile {
        pattern_from_availability(loaded.weekdays.as_ref().unwrap(), loaded.pattern.as_ref())
    } else {
        loaded.pattern.clone()
    };
    if let Some(pattern) = pattern {
        state.draft.runs_per_week = pattern.runs_per_week;
        state.draft.long_run_day = pattern.long_run_day;
        state.prefilled.insert(Prefill::RunPattern);
    }
    state.limited_weekdays = loaded
        .weekdays
        .as_ref()
        .map(|days| {
            days.iter()
                .filter(|(_, value)| value.availability == Availability::Limited)
                .map(|(day, value)| (*day, value.cap_sec))
                .collect()
        })
        .unwrap_or_default();
    state.draft.unavailable_days = loaded
        .weekdays
        .iter()
        .flatten()
        .filter(|(_, value)| value.availability == Availability::Unavailable)
        .map(|(day, _)| *day)
        .collect();
}

fn pattern_from_availability(
    weekdays: &BTreeMap<u32, runningcoach_domain::availability::DayAvailability>,
    fallback: Option<&RunPattern>,
) -> Option<RunPattern> {
    let available: BTreeSet<u32> = weekdays
        .iter()
        .filter(|(_, day)| day.availability != Availability::Unavailable)
        .map(|(day, _)| *day)
        .collect();
    if available.is_empty() {
        return fallback.cloned();
    }
    let runs_per_week = fallback
        .map(|pattern| pattern.runs_per_week)
        .unwrap_or(5)
        .min(available.len() as i32)
        .max(3.min(available.len() as i32));
    let mut run_days = fallback
        .map(|pattern| {
            pattern
                .run_days
                .iter()
                .filter(|day| available.contains(day))
                .copied()
                .collect::<BTreeSet<_>>()
        })
        .unwrap_or_default();
    for day in available.iter().copied() {
        if run_days.len() >= runs_per_week as usize {
            break;
        }
        run_days.insert(day);
    }
    let long_run_day = fallback
        .map(|pattern| pattern.long_run_day)
        .filter(|day| available.contains(day))
        .or_else(|| run_days.last().copied())
        .unwrap_or(6);
    Some(RunPattern {
        runs_per_week,
        run_days,
        long_run_day,
    })
}

fn with_recent_race(
    state: &mut GeneratorState,
    loaded: &LoadedInputs,
    touched: &BTreeSet<Prefill>,
    today: NaiveDate,
) {
    let Some(race) = loaded.applied.as_ref().and_then(passed_race) else {
        return;
    };
    let recovery_end = race.last_recovery_day();
    if today >= race.race_date && today <= recovery_end && !touched.contains(&Prefill::PlanType) {
        state.draft.plan_type = PlanType::PostRace;
        state.draft.post_race_date = Some(race.race_date);
        state.draft.post_race_distance_m = race.race_distance_m;
        state.draft.start_date = Some(day_after(race.race_date, today));
        state.prefilled.insert(Prefill::PlanType);
    }
}

fn with_race_fields(
    state: &mut GeneratorState,
    loaded: &LoadedInputs,
    touched: &BTreeSet<Prefill>,
) {
    let Some(race) = loaded.upcoming_race.as_ref() else {
        return;
    };
    if state.draft.race_date.is_none() && !touched.contains(&Prefill::RaceDate) {
        state.draft.race_date = Some(race.date);
        state.prefilled.insert(Prefill::RaceDate);
    }
    if !touched.contains(&Prefill::RaceDistance) {
        if let Some(distance) = race.distance_m.filter(|distance| *distance > 0.0) {
            state.draft.race_distance_m = distance;
            state.prefilled.insert(Prefill::RaceDistance);
        }
    }
}

fn with_anchor(state: &mut GeneratorState, loaded: &LoadedInputs) {
    let Some(today) = loaded.today else {
        return;
    };
    let hard: std::collections::HashSet<String> =
        state.draft.hard_effort_ids.iter().cloned().collect();
    let mut candidates = anchor::candidates(&loaded.history_runs, &hard, &[], today);
    candidates.extend(state.draft.manual_race.iter().map(|race| AnchorCandidate {
        source: AnchorSource::Manual,
        date: race.date,
        distance_m: race.distance_m,
        time_sec: race.time_sec,
        activity_id: None,
    }));
    candidates.sort_by_key(|candidate| std::cmp::Reverse(candidate.date));
    state.candidates = candidates.clone();
    state.recent_runs = loaded.history_runs.clone();
    let previous = state.selected_anchor.clone();
    let selected = state
        .selected_anchor
        .as_ref()
        .and_then(|selected| {
            candidates
                .iter()
                .find(|candidate| candidate == &selected)
                .cloned()
        })
        .or_else(|| anchor::default_anchor(&candidates, today))
        .or_else(|| {
            anchor::easy_run_estimate(&loaded.history_runs, &hard, today, state.threshold_hr_floor)
        })
        .or(previous);
    state.base_anchor = selected
        .clone()
        .filter(|candidate| candidate.source != AnchorSource::EasyRuns);
    state.selected_anchor = selected;
}

fn with_projected_figures(state: &mut GeneratorState, loaded: &LoadedInputs) {
    state.projected_figures = super::projection::starting_figures(state, loaded);
    if let Some(projected) = state
        .projected_figures
        .as_ref()
        .and_then(|figures| figures.projected_anchor.clone())
    {
        let replace = !state.anchor_edited
            || state
                .selected_anchor
                .as_ref()
                .is_some_and(|selected| selected.source == AnchorSource::EasyRuns);
        if replace {
            state.selected_anchor = Some(projected);
            state.anchor_projected = true;
        }
    } else if state.anchor_projected {
        state.selected_anchor = state.base_anchor.clone();
        state.anchor_projected = false;
    }
}

fn with_computed_volume(state: &mut GeneratorState, loaded: &LoadedInputs) {
    let method = method_for(state.draft.method);
    let basis = state
        .projected_figures
        .as_ref()
        .map(|figures| &figures.basis)
        .or_else(|| loaded.basis(method.volume_unit()))
        .cloned()
        .unwrap_or_default();
    state.computed_current_volume = basis.current_volume;
    state.computed_recent_longest_run = basis.recent_longest_run;
}

fn with_goal_note(state: &mut GeneratorState) {
    state.goal_note = match (
        state.draft.plan_type,
        state.draft.goal_time.trim().is_empty(),
        state.selected_anchor.as_ref(),
    ) {
        (PlanType::Race, true, Some(anchor)) if anchor.source == AnchorSource::EasyRuns => {
            Some(super::state::GOAL_NEEDS_EFFORT.to_string())
        }
        (PlanType::Race, true, None) => Some(super::state::GOAL_NEEDS_EFFORT.to_string()),
        (PlanType::Race, true, Some(_)) => None,
        _ => None,
    };
}

fn with_default_name(
    state: &mut GeneratorState,
    loaded: &LoadedInputs,
    touched: &BTreeSet<Prefill>,
) {
    if touched.contains(&Prefill::Name) || !state.draft.name.trim().is_empty() {
        return;
    }
    let Some(name) = default_name(&state.draft, loaded) else {
        return;
    };
    let name = loaded
        .athlete_first_name
        .as_deref()
        .filter(|_| loaded.applied.as_ref().is_some())
        .map(|first| format!("{first} · {name}"))
        .unwrap_or(name);
    state.draft.name = free_name(&name, &loaded.taken_names);
    state.auto_named = true;
    state.prefilled.insert(Prefill::Name);
}

pub fn default_name(draft: &DraftEdit, loaded: &LoadedInputs) -> Option<String> {
    let label = match draft.plan_type {
        PlanType::Race => {
            let distance = draft.race_distance_m;
            if (distance - FIVE_K_M).abs() < 1.0 {
                "5K".to_string()
            } else if distance >= runningcoach_domain::constants::MARATHON_M - 1.0 {
                "Marathon".to_string()
            } else if distance >= runningcoach_domain::constants::HALF_MARATHON_M - 1.0 {
                "Half marathon".to_string()
            } else if distance >= runningcoach_domain::constants::TEN_K_M - 1.0 {
                "10K".to_string()
            } else {
                "Race".to_string()
            }
        }
        PlanType::Base => "Base building".to_string(),
        PlanType::Maintenance => "Maintenance".to_string(),
        PlanType::PostRace => "Post-race recovery".to_string(),
    };
    let date = match draft.plan_type {
        PlanType::Race => draft.race_date,
        _ => draft
            .start_date
            .or(loaded.today.map(plan_request_validator::default_start_date)),
    }?;
    Some(format!("{label} · {}", date.format("%b %Y")))
}

pub fn free_name(name: &str, taken: &BTreeSet<String>) -> String {
    if !taken.contains(name) {
        return name.to_string();
    }
    for number in 2.. {
        let candidate = format!("{name} ({number})");
        if !taken.contains(&candidate) {
            return candidate;
        }
    }
    unreachable!()
}

pub fn events_from(today: NaiveDate) -> NaiveDate {
    today - Duration::weeks(EVENTS_LOOKBACK_WEEKS)
}

pub fn day_after(date: NaiveDate, today: NaiveDate) -> NaiveDate {
    date.max(today) + Duration::days(1)
}

fn passed_race(applied: &AppliedPlanRead) -> Option<RecoveryRace> {
    let record = applied.record.as_ref()?;
    let plan_type = record.plan_type.as_str();
    if plan_type != "RACE" && plan_type != "POST_RACE" {
        return None;
    }
    Some(RecoveryRace {
        race_date: record.race_date?,
        race_distance_m: record.race_distance_meters?,
    })
}
