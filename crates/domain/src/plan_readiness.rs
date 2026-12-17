//! Port of `PlanReadiness.kt`.
//!
//! Deviation from the desktop: Kotlin's `suspend` functions with `yield()` between candidate plans
//! become plain synchronous functions. The yields exist so a cancellable coroutine leaves a
//! single-threaded UI room to draw; the Tauri command layer runs this on a worker thread instead,
//! so no cooperative scheduling is needed here.

use chrono::NaiveDate;

use crate::plan_goal::PlanGoalInput;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator;
use crate::progression_rule;
use crate::race_plan_fit::{self, PlanFit};

/// How the plan the builder generated for a race fits what finishing it needs
/// ([`race_plan_fit`]), and, when it falls short other than by a run cap
/// ([`PlanFit::cap_limited`]), what would close the gap, the first that does in this order (user
/// decisions 2026-12-08): `more_runs`, one more run a week whose plan meets the needs; else a
/// `later_race_date`, the earliest race date on the race's weekday whose plan meets them (None: none
/// within the longest plan), with, when a typed ceiling below the default is what holds the plan back
/// from a need, that `limiting_ceiling`.
#[derive(Debug, Clone, PartialEq)]
pub struct GeneratedPlanReadiness {
    pub fit: PlanFit,
    pub more_runs: Option<i32>,
    pub later_race_date: Option<NaiveDate>,
    pub limiting_ceiling: Option<f64>,
}

impl GeneratedPlanReadiness {
    pub fn new(fit: PlanFit) -> GeneratedPlanReadiness {
        GeneratedPlanReadiness {
            fit,
            more_runs: None,
            later_race_date: None,
            limiting_ceiling: None,
        }
    }
}

/// Whether the readiness note waits for a preview ([`PlanReadinessState::Pending`]) or reads its
/// plan's fit ([`PlanReadinessState::Assessed`]).
#[derive(Debug, Clone, PartialEq)]
pub enum PlanReadinessState {
    /// A preview for the inputs on screen is being built: no line may read an older plan.
    Pending,
    Assessed(GeneratedPlanReadiness),
}

/// `plan`, generated for `request` (its ceiling None when the field is blank, so each variant takes
/// its own default), against its race's needs; None for a plan without a race. One more run a week is
/// tried only within the run counts the form offers and the days the athlete has; a later race date
/// only up to the longest plan. Each variant's plan is generated once
/// ([`plan_request_validator::plan`]).
pub fn assess(
    request: &PlanRequest,
    plan: &crate::plan_generator::GeneratedPlan,
) -> Option<GeneratedPlanReadiness> {
    let fit = race_plan_fit::fit(plan)?;
    // A long run its run cap keeps short gains nothing from more runs, mileage or weeks.
    if fit.meets() || fit.cap_limited() {
        return Some(GeneratedPlanReadiness::new(fit));
    }
    let runs = request.runs_per_week + 1;
    let days = 7 - request.unavailable_days.len() as i32;
    if runs <= *plan_request_validator::runs_per_week().end() && runs <= days {
        if plan_request_validator::plan(&PlanRequest {
            runs_per_week: runs,
            ..request.clone()
        })
        .map(|plan| race_plan_fit::meets(&plan))
            == Some(true)
        {
            return Some(GeneratedPlanReadiness {
                more_runs: Some(runs),
                ..GeneratedPlanReadiness::new(fit)
            });
        }
    }
    Some(GeneratedPlanReadiness {
        later_race_date: later_race_date(request, plan),
        limiting_ceiling: limiting_ceiling(request, plan),
        ..GeneratedPlanReadiness::new(fit)
    })
}

/// The first race date a week or more after `plan`'s, on its weekday, whose plan meets the needs;
/// None within none.
fn later_race_date(
    request: &PlanRequest,
    plan: &crate::plan_generator::GeneratedPlan,
) -> Option<NaiveDate> {
    let race_date = plan.spec.race_date()?;
    let PlanGoalInput::Race { distance_m, .. } = &request.goal else {
        return None;
    };
    for weeks in 1..=(*plan_request_validator::plan_weeks_range().end() - plan.spec.weeks) {
        let date = race_date + chrono::Duration::weeks(weeks as i64);
        let later = plan_request_validator::plan(&PlanRequest {
            goal: PlanGoalInput::Race {
                date: Some(date),
                distance_m: *distance_m,
            },
            start_date: Some(plan.spec.start_date),
            ..request.clone()
        });
        if let Some(later) = later {
            if race_plan_fit::meets(&later) {
                return Some(date);
            }
        }
    }
    None
}

/// `request`'s typed ceiling when `plan` builds up to it and the plan a blank ceiling builds, at its
/// default (the safe-ramp peak, held to new territory), is built to more and builds further toward a
/// need `plan` misses; else None.
fn limiting_ceiling(
    request: &PlanRequest,
    plan: &crate::plan_generator::GeneratedPlan,
) -> Option<f64> {
    let ceiling = request.volume_ceiling?;
    let tolerance = progression_rule::rounding_tolerance(plan.spec.method.volume_unit());
    if race_plan_fit::peak(plan) < ceiling - tolerance {
        return None;
    }
    let raised = plan_request_validator::plan(&PlanRequest {
        volume_ceiling: None,
        ..request.clone()
    })?;
    if ceiling >= raised.spec.volume_ceiling - tolerance {
        return None;
    }
    race_plan_fit::builds_further(&raised, plan).then_some(ceiling)
}