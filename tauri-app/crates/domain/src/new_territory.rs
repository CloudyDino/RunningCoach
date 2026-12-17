//! The plan builder's non-blocking new-territory notice and cap, ported from `NewTerritory.kt`.

use crate::decimal_format::format_decimal;
use crate::new_territory_math::{
    new_territory_cap, short_new_territory_hold_week, NEW_TERRITORY_CAP_FACTOR,
};
use crate::plan_generator::GeneratedPlan;
use crate::plan_spec::PlanSpec;
use crate::progression_rule;

/// The notice when `reached_peak` is above both `cap`, `CAP_FACTOR` × the athlete's biggest week of the past year,
/// `peak_week`, and `current_volume`. Volumes are in the method's unit; [`NewTerritoryWarning::message`] shows them
/// in the user's.
#[derive(Debug, Clone, PartialEq)]
pub struct NewTerritoryWarning {
    pub reached_peak: f64,
    pub peak_week: f64,
    pub cap: f64,
    pub current_volume: f64,
}

impl NewTerritoryWarning {
    /// The notice, each volume shown by `volume`.
    pub fn message(&self, volume: &dyn Fn(f64) -> String) -> String {
        let factor = format_decimal(NEW_TERRITORY_CAP_FACTOR)
            .unwrap_or_else(|_| NEW_TERRITORY_CAP_FACTOR.to_string());
        format!(
            "This plan peaks at {}, above {} × your biggest week in the past year ({} → cap {}) and your current volume ({}). Going well beyond your usual weekly distance adds injury risk even on a gradual ramp; the plan holds each new level {} weeks.",
            volume(self.reached_peak),
            factor,
            volume(self.peak_week),
            volume(self.cap),
            volume(self.current_volume),
            progression_rule::BUILD_HOLD_WEEKS,
        )
    }
}

/// Most a new cycle's peak may rise over the last one's: 50% (Hudson, Run Faster).
pub const CAP_FACTOR: f64 = NEW_TERRITORY_CAP_FACTOR;

/// The biggest week `spec`'s plan is held to; None without history or for a plan that builds to no ceiling.
pub fn peak_week(spec: &PlanSpec) -> Option<f64> {
    spec.basis
        .peak_week
        .filter(|_| spec.goal.r#type().builds_to_ceiling())
}

/// The ceiling a blank field stands for: `safe_ramp_peak`, held to `CAP_FACTOR` × `spec`'s [`peak_week`] but never
/// below its current volume, so the default never cuts the volume the athlete runs now.
pub fn default_ceiling(spec: &PlanSpec, safe_ramp_peak: f64) -> f64 {
    peak_week(spec)
        .map(|pw| safe_ramp_peak.min(cap(pw, spec.current_volume)))
        .unwrap_or(safe_ramp_peak)
}

/// The most new territory allows: `CAP_FACTOR` × `peak_week`, but never below `current_volume`.
pub fn cap(peak_week: f64, current_volume: f64) -> f64 {
    new_territory_cap(peak_week, current_volume)
}

/// The notice for `plan` when its actually reached peak is above both `CAP_FACTOR` × its [`peak_week`] and its
/// current volume by more than [`progression_rule::rounding_tolerance`]; else None. A typed ceiling alone does not
/// raise one.
pub fn warning(plan: &GeneratedPlan) -> Option<NewTerritoryWarning> {
    let spec = &plan.spec;
    let peak_week = peak_week(spec)?;
    let reached_peak = plan
        .weeks
        .iter()
        .map(|w| w.volume)
        .fold(None, |acc: Option<f64>, v| {
            Some(acc.map_or(v, |a: f64| a.max(v)))
        })?;
    if reached_peak
        <= cap(peak_week, spec.current_volume)
            + progression_rule::rounding_tolerance(spec.method.volume_unit())
    {
        return None;
    }
    Some(NewTerritoryWarning {
        reached_peak,
        peak_week,
        cap: peak_week * CAP_FACTOR,
        current_volume: spec.current_volume,
    })
}

/// The first full week of `plan`'s build that rises from a level above the biggest week before that level was held
/// [`progression_rule::BUILD_HOLD_WEEKS`] weeks; None when none does, or without a [`peak_week`]. Judged on the
/// levels its intent stores, capped by the ceiling: the weekly targets the plan builds to, as rule 1 holds it to
/// them.
pub fn short_hold_week(plan: &GeneratedPlan) -> Option<i32> {
    let spec = &plan.spec;
    let peak_week = peak_week(spec)?;
    let tolerance = progression_rule::rounding_tolerance(spec.method.volume_unit());
    let levels: Vec<f64> = plan
        .intent
        .levels
        .as_ref()
        .map(|l| l.weeks.clone())
        .unwrap_or_default();
    short_new_territory_hold_week(
        &levels,
        spec.build_weeks(),
        spec.volume_ceiling,
        peak_week,
        tolerance,
    )
}
