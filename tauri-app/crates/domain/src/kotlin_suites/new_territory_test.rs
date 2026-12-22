//! Mirrors `NewTerritoryTest.kt`: the new-territory cap and holds above the athlete's biggest week of the past year
//! (DOMAIN "New territory").

use std::collections::BTreeSet;

use super::non_race_plan_test::{post_race_request, Req};
use crate::constants::{METERS_PER_MILE, TEN_K_M};
use crate::new_territory;
use crate::plan_fixtures::{self, spec};
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator;
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::progression_rule::{ProgressionBasis, BUILD_HOLD_WEEKS};
use crate::rule::Rule;
use crate::rules_engine;
use crate::training_method::{DanielsMethod, TrainingMethod};
use crate::volume_format::format_volume;
use crate::week_levels::WeekLevels;
use crate::workout_model::DistanceUnit;

const BASE_WEEKS: i32 = 16;
const CURRENT_MILES: f64 = 15.0;
const PEAK_WEEK_MILES: f64 = 18.0;
const LONGEST_RUN_MILES: f64 = 6.0;
const MILE: f64 = METERS_PER_MILE;

fn method() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

/// The user's case: never more than 18 mi a week in the past year, now 15 mi, a 16-week Base plan at
/// `ceiling_miles`.
fn base(
    ceiling_miles: Option<f64>,
    peak_week_miles: Option<f64>,
    plan_type: PlanType,
    weeks: i32,
) -> PlanRequest {
    let request = Req {
        weeks,
        ceiling: ceiling_miles.map(|c| c * MILE),
        current_volume: Some(CURRENT_MILES * MILE),
        recent_longest_run: Some(LONGEST_RUN_MILES * MILE),
        plan_type,
        base_weeks: Some(weeks),
        ..Req::new(&method())
    }
    .build();
    plan_fixtures::request_with_basis(&request, |b| ProgressionBasis {
        peak_week: peak_week_miles.map(|p| p * MILE),
        ..b.clone()
    })
}

fn base_default() -> PlanRequest {
    base(None, Some(PEAK_WEEK_MILES), PlanType::Base, BASE_WEEKS)
}

fn plan_at(request: &PlanRequest) -> GeneratedPlan {
    let default = plan_request_validator::default_ceiling(request).expect("a default ceiling");
    plan_fixtures::generate(&PlanRequest {
        volume_ceiling: Some(request.volume_ceiling.unwrap_or(default)),
        ..request.clone()
    })
}

fn reached_peak(plan: &GeneratedPlan) -> f64 {
    plan.weeks
        .iter()
        .map(|w| w.volume)
        .fold(f64::NEG_INFINITY, f64::max)
}

fn fmt(v: f64) -> String {
    format_volume(&method(), v, DistanceUnit::MI)
}

#[test]
fn the_default_target_stops_at_1_5_x_the_biggest_week_of_the_past_year_18_mi_to_27_mi() {
    let request = base_default();
    let safe_ramp_peak = plan_generator::safe_ramp_peak(&spec(&PlanRequest {
        volume_ceiling: Some(plan_fixtures::GENEROUS_CEILING),
        ..request.clone()
    }));

    assert!(
        safe_ramp_peak > 29.0 * MILE,
        "the safe ramp alone would go past the cap: {} mi",
        safe_ramp_peak / MILE
    );
    let default = plan_request_validator::default_ceiling(&request).expect("a default ceiling");
    assert!((27.0 * MILE - default).abs() <= 1e-6, "{default}");
}

#[test]
fn without_history_the_default_target_is_todays_for_every_plan_type() {
    for plan_type in [
        PlanType::Race,
        PlanType::Base,
        PlanType::Maintenance,
        PlanType::PostRace,
    ] {
        let request = if plan_type == PlanType::PostRace {
            post_race_request(&method(), TEN_K_M)
        } else {
            base(None, None, plan_type, BASE_WEEKS)
        };
        let spec = spec(&PlanRequest {
            volume_ceiling: Some(
                request
                    .volume_ceiling
                    .unwrap_or(plan_fixtures::GENEROUS_CEILING),
            ),
            ..request.clone()
        });

        assert_eq!(
            Some(plan_generator::safe_ramp_peak(&spec)),
            plan_request_validator::default_ceiling(&request),
            "{plan_type:?}"
        );
    }
}

#[test]
fn a_maintenance_plans_default_stays_the_current_volume_and_a_typed_current_volume_past_the_cap_is_never_cut(
) {
    let maintenance = base(
        None,
        Some(PEAK_WEEK_MILES),
        PlanType::Maintenance,
        BASE_WEEKS,
    );
    let typed = plan_fixtures::request_with_basis(
        &base(None, Some(8.0), PlanType::Base, BASE_WEEKS),
        |b| ProgressionBasis {
            current_volume_edited: true,
            ..b.clone()
        },
    );

    assert_eq!(
        Some(CURRENT_MILES * MILE),
        plan_request_validator::default_ceiling(&maintenance)
    );
    assert_eq!(
        Some(CURRENT_MILES * MILE),
        plan_request_validator::default_ceiling(&typed)
    );
}

#[test]
fn a_target_the_user_raises_past_the_cap_builds_with_a_non_blocking_warning_naming_the_cap() {
    let at_default = plan_at(&base(None, Some(PEAK_WEEK_MILES), PlanType::Base, 30));
    let raised = plan_at(&base(Some(34.2), Some(PEAK_WEEK_MILES), PlanType::Base, 30));
    let within_rounding = plan_at(&base(
        Some(27.1),
        Some(PEAK_WEEK_MILES),
        PlanType::Base,
        BASE_WEEKS,
    ));

    assert_eq!(None, new_territory::warning(&at_default));
    assert_eq!(None, new_territory::warning(&within_rounding));
    let warning = new_territory::warning(&raised).expect("a warning");
    assert_eq!(reached_peak(&raised), warning.reached_peak);
    assert_eq!(
        format!(
            "This plan peaks at {}, above 1.5 × your biggest week in the past year \
             (18.0 mi → cap 27.0 mi) and your current volume (15.0 mi). Going well beyond your usual weekly distance adds \
             injury risk even on a gradual ramp; the plan holds each new level 4 weeks.",
            fmt(warning.reached_peak)
        ),
        warning.message(&fmt),
    );
    assert_eq!(
        None,
        new_territory::warning(&plan_at(&base(
            Some(34.2),
            Some(PEAK_WEEK_MILES),
            PlanType::Maintenance,
            BASE_WEEKS
        )))
    );
    assert_eq!(
        None,
        new_territory::warning(&plan_at(&base(
            Some(34.2),
            None,
            PlanType::Base,
            BASE_WEEKS
        )))
    );
}

#[test]
fn a_target_above_the_cap_does_not_warn_when_the_generated_plan_peaks_below_the_cap() {
    let request = plan_fixtures::request_with_basis(
        &Req {
            weeks: 8,
            runs_per_week: 4,
            ceiling: Some(30.0 * MILE),
            current_volume: Some(15.0 * MILE),
            recent_longest_run: Some(6.0 * MILE),
            ..Req::new(&method())
        }
        .build(),
        |b| ProgressionBasis {
            peak_week: Some(18.0 * MILE),
            ..b.clone()
        },
    );
    let plan = plan_at(&request);

    assert!(plan.spec.volume_ceiling > 1.5 * 18.0 * MILE);
    assert!(plan_generator::safe_ramp_peak(&plan.spec) < 1.5 * 18.0 * MILE);
    assert!(reached_peak(&plan) <= 1.5 * 18.0 * MILE);
    assert_eq!(None, new_territory::warning(&plan));
}

#[test]
fn a_default_held_to_current_volume_above_the_cap_does_not_warn() {
    let plan = plan_at(&base(None, Some(8.0), PlanType::Base, BASE_WEEKS));
    let raised = plan_at(&base(Some(22.0), Some(8.0), PlanType::Base, 30));

    assert!((15.0 * MILE - plan.spec.volume_ceiling).abs() <= 1e-6);
    assert!(plan.spec.current_volume > 1.5 * 8.0 * MILE);
    assert!(reached_peak(&plan) <= plan.spec.current_volume);
    assert_eq!(None, new_territory::warning(&plan));
    assert!(reached_peak(&raised) > raised.spec.current_volume);
    assert!(new_territory::warning(&raised).is_some());
}

#[test]
fn each_level_above_the_biggest_week_is_held_4_weeks_and_the_levels_below_keep_their_holds() {
    let plan = plan_at(&base(
        Some(34.2),
        Some(PEAK_WEEK_MILES),
        PlanType::Base,
        BASE_WEEKS,
    ));
    let levels: Vec<f64> = plan
        .intent
        .levels
        .as_ref()
        .expect("levels")
        .weeks
        .iter()
        .map(|l| l.min(plan.spec.volume_ceiling))
        .collect();
    // The levels never fall, so each one's count is how long it is held; Kotlin's `groupingBy` keeps first-seen
    // order.
    let mut holds: Vec<(f64, i32)> = Vec::new();
    for level in &levels {
        match holds.iter_mut().find(|(l, _)| l == level) {
            Some((_, count)) => *count += 1,
            None => holds.push((*level, 1)),
        }
    }

    assert!(
        holds.iter().any(|(l, _)| *l > PEAK_WEEK_MILES * MILE),
        "{levels:?}"
    );
    // Every level but the last, which the plan ends on, is held 4 weeks, above the biggest week and below it.
    for (_, count) in &holds[..holds.len() - 1] {
        assert_eq!(BUILD_HOLD_WEEKS, *count, "{levels:?}");
    }
    assert_eq!(None, new_territory::short_hold_week(&plan));
}

#[test]
fn a_rise_from_a_level_above_the_biggest_week_held_under_4_weeks_fails_the_hold_one_below_it_does_not(
) {
    let plan = plan_at(&base(
        Some(34.2),
        Some(PEAK_WEEK_MILES),
        PlanType::Base,
        BASE_WEEKS,
    ));
    let held = |miles: &[f64]| GeneratedPlan {
        intent: PlanIntent {
            levels: Some(WeekLevels::new(
                CURRENT_MILES * MILE,
                miles.iter().map(|m| m * MILE).collect(),
            )),
            ..plan.intent.clone()
        },
        ..plan.clone()
    };

    assert_eq!(
        Some(4),
        new_territory::short_hold_week(&held(&[15.0, 20.0, 20.0, 25.0, 25.0, 25.0, 25.0]))
    );
    assert_eq!(
        None,
        new_territory::short_hold_week(&held(&[15.0, 15.0, 17.0, 20.0, 20.0, 20.0, 20.0, 25.0]))
    );
    assert_eq!(
        None,
        new_territory::short_hold_week(&held(&[20.0, 20.0, 20.0, 20.0, 25.0, 25.0]))
    );
}

#[test]
fn generated_plans_at_the_cap_and_past_it_raise_no_rule_1_or_other_plan_check_finding() {
    plan_fixtures::assert_intent_holds(&plan_at(&base_default()));
    plan_fixtures::assert_intent_holds(&plan_at(&base(
        Some(34.2),
        Some(PEAK_WEEK_MILES),
        PlanType::Base,
        BASE_WEEKS,
    )));
    plan_fixtures::assert_intent_holds(&plan_at(&base(
        None,
        Some(PEAK_WEEK_MILES),
        PlanType::Race,
        BASE_WEEKS,
    )));
}

#[test]
fn the_biggest_week_changes_no_generated_plan_so_plans_without_history_are_byte_identical() {
    let spec: PlanSpec = spec(&base(Some(34.2), None, PlanType::Base, BASE_WEEKS));
    let without = plan_generator::generate(&spec).expect("a plan");
    let with = plan_generator::generate(&plan_fixtures::spec_with_basis(&spec, |b| {
        ProgressionBasis {
            peak_week: Some(PEAK_WEEK_MILES * MILE),
            ..b.clone()
        }
    }))
    .expect("a plan");

    assert_eq!(without.written(), with.written());
    assert_eq!(without.weeks, with.weeks);
    assert_eq!(without.intent, with.intent);
}

#[test]
fn base_maintenance_and_post_race_plans_show_no_race_only_check_a_race_plan_shows_both() {
    let race_only: BTreeSet<Rule> = [Rule::R4, Rule::R5].into_iter().collect();
    let rules = |request: &PlanRequest| -> BTreeSet<Rule> {
        rules_engine::plan_checks_generated(&plan_at(request), plan_fixtures::today())
            .iter()
            .map(|c| c.rule)
            .collect()
    };
    let common = |request: &PlanRequest| -> BTreeSet<Rule> {
        race_only.intersection(&rules(request)).copied().collect()
    };

    assert_eq!(
        race_only,
        common(&base(
            None,
            Some(PEAK_WEEK_MILES),
            PlanType::Race,
            BASE_WEEKS
        ))
    );
    assert_eq!(BTreeSet::new(), common(&base_default()));
    assert_eq!(
        BTreeSet::new(),
        common(&base(
            None,
            Some(PEAK_WEEK_MILES),
            PlanType::Maintenance,
            BASE_WEEKS
        ))
    );
    assert_eq!(
        BTreeSet::new(),
        common(&post_race_request(&method(), TEN_K_M))
    );
}
