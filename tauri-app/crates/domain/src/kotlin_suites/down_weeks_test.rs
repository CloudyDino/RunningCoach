//! Mirrors `DownWeeksTest.kt`: down weeks in the generator (SPEC AC 86–100), on the marathon-capable fixture athlete
//! unless a case says otherwise. [`down_week_checks`] mirrors the `DownWeekChecks` test fixture.

use std::cell::RefCell;
use std::collections::BTreeSet;

use chrono::{Datelike, Weekday};

use super::non_race_plan_test::Req;
use crate::constants::{FIVE_K_M, METERS_PER_MILE};
use crate::down_weeks;
use crate::hard_days::WorkoutKind;
use crate::plan_fixtures::{self, spec};
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation, ValidationError};
use crate::plan_spec::PlanSpec;
use crate::progression_rule;
use crate::training_method::{method_for, DanielsMethod, MethodId, SinglesMethod, TrainingMethod};
use crate::workout_model::{step_labels, DistanceUnit, VolumeUnit};

/// SPEC AC 88–100 on a generated plan, measured from its steps and never from the generator's own down-week code:
/// `DownWeekChecks.kt`.
pub(super) mod down_week_checks {
    use crate::hard_days::WorkoutKind;
    use crate::plan_fixtures;
    use crate::plan_generator::GeneratedPlan;
    use crate::plan_type::PlanType;
    use crate::planned_workout::PlannedWorkout;
    use crate::progression_rule;
    use crate::run_spike_guard::{self, RunVolume};
    use crate::training_method::MethodId;
    use crate::workout_model::{step_labels, DistanceUnit, StepNode, VolumeUnit};

    // A down week's volume and long run as a share of the full week before it (SPEC AC 91, 94).
    const SHARE: f64 = 0.8;

    // Plans this long or shorter, lead-in included, have no down week (SPEC AC 90).
    const MAX_WEEKS_WITHOUT: i32 = 8;

    // The last full week a down week may fall on is B − 2 (SPEC AC 88, 89), B − 1 in a Base plan.
    const WEEKS_BEFORE_PEAK: i32 = 2;
    const WEEKS_BEFORE_BASE_END: i32 = 1;

    const EPSILON: f64 = 1e-6;

    // The labels a down-week run may carry: its easy running and, in Daniels plans, strides (SPEC AC 93).
    const DOWN_WEEK_LABELS: [&str; 4] = [
        step_labels::EASY,
        step_labels::LONG,
        step_labels::STRIDES,
        step_labels::WALK_BACK,
    ];

    fn dated(
        p: &GeneratedPlan,
        keep: impl Fn(&PlannedWorkout) -> bool,
        unit: VolumeUnit,
    ) -> Vec<RunVolume> {
        p.workouts
            .iter()
            .filter(|w| w.kind != WorkoutKind::Race && keep(w))
            .map(|w| RunVolume {
                date: w.date,
                volume: plan_fixtures::step_volume(w, unit),
            })
            .collect()
    }

    /// Whether `off`'s week `index` would break the spike guard after `plan`'s runs before it, and `plan`'s week
    /// `index`, no larger, keeps it: the guard, not the down week, set it apart.
    fn spike_held(plan: &GeneratedPlan, off: &GeneratedPlan, index: i32, unit: VolumeUnit) -> bool {
        let mut before =
            run_spike_guard::with_post_race(&plan.spec.basis.recent_runs, &plan.intent, unit);
        before.extend(dated(plan, |w| w.week_index < index, unit));
        let held = !run_spike_guard::keeps(&dated(off, |w| w.week_index == index, unit), &before);
        assert!(
            !held
                || plan.weeks[index as usize].volume <= off.weeks[index as usize].volume + EPSILON,
            "AC 95 week {index} held above Off"
        );
        held
    }

    /// A week's workouts compared to the Off plan's: a hill-sprint run by its day and whole units, every other
    /// workout exactly (Kotlin's two `listOf` shapes).
    #[derive(Debug, PartialEq)]
    enum Same {
        Hills(i32, &'static str, i32),
        Plain(i32, String, String, f64),
    }

    fn hills(w: &PlannedWorkout) -> bool {
        plan_fixtures::leaves(w)
            .iter()
            .any(|l| l.has_label(step_labels::HILL_SPRINTS))
    }

    /// AC 88–100 on `plan` against `off`, the same spec with down weeks Off. `lower_bound` asserts AC 92, which
    /// holds for the marathon-capable fixture athlete (Kotlin's default `true`).
    pub fn assert_down_weeks(plan: &GeneratedPlan, off: &GeneratedPlan, lower_bound: bool) {
        let spec = &plan.spec;
        let method = &spec.method;
        let unit = method.volume_unit();
        let rounding = progression_rule::rounding_unit(unit, DistanceUnit::MI);
        let volume = |index: i32| plan_fixtures::planned_week_volume(plan, index, unit);
        let runs = |p: &GeneratedPlan, index: i32| -> Vec<PlannedWorkout> {
            p.workouts
                .iter()
                .filter(|w| w.week_index == index && w.kind != WorkoutKind::Race)
                .cloned()
                .collect()
        };
        let run = |w: &PlannedWorkout| plan_fixtures::step_volume(w, unit);
        let longest = |index: i32| {
            let long: Vec<PlannedWorkout> = runs(plan, index)
                .into_iter()
                .filter(|w| w.kind == WorkoutKind::Long)
                .collect();
            assert_eq!(1, long.len(), "single long run in week {index}");
            run(&long[0])
        };
        let flagged: Vec<_> = plan.weeks.iter().filter(|w| w.down_week).collect();

        assert!(
            off.weeks.iter().all(|w| !w.down_week),
            "AC 90 a plan with down weeks Off has none"
        );
        let every = spec.down_week_every;
        let last_down_week = spec.build_weeks()
            - if spec.goal.r#type() == PlanType::Base {
                WEEKS_BEFORE_BASE_END
            } else {
                WEEKS_BEFORE_PEAK
            };
        let expected: Vec<Option<i32>> = match every {
            Some(every) if spec.weeks > MAX_WEEKS_WITHOUT => (1..=last_down_week)
                .filter(|it| it % (every + 1) == 0)
                .filter(|&w| {
                    let previous = spec.week_index(w - 1);
                    floor_units(SHARE * volume(previous), rounding)
                        >= 2 * floor_units(method.easy_run_minimum(), rounding)
                        && floor_units(SHARE * longest(previous), rounding) as f64 * rounding
                            >= method.easy_run_minimum() - EPSILON
                })
                .map(Some)
                .collect(),
            _ => Vec::new(),
        };
        assert_eq!(
            expected,
            flagged.iter().map(|w| w.full_week).collect::<Vec<_>>(),
            "AC 88-90, 97, 100 down weeks"
        );
        assert_eq!(
            off.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
            plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
            "AC 100 phases"
        );

        let guards = plan_fixtures::per_run_guards(plan, off);

        for week in &flagged {
            let i = week.index;
            let previous = i - 1;
            let label = format!("down week {:?}", week.full_week);
            let down = runs(plan, i);
            assert!(
                volume(i) <= SHARE * volume(previous) + EPSILON,
                "AC 91 {label} {} vs {}",
                volume(i),
                volume(previous)
            );
            if lower_bound {
                let floor = SHARE * volume(previous) - progression_rule::rounding_tolerance(unit);
                let cap = floor_units(SHARE * longest(previous) + EPSILON * rounding, rounding)
                    as f64
                    * rounding;
                let full = plan.intent.daniels_max_run.is_some()
                    && down.iter().all(|w| {
                        run(w) >= cap - progression_rule::rounding_tolerance(unit) - EPSILON
                    });
                assert!(
                    volume(i) >= floor - EPSILON || full,
                    "AC 92 {label} {} under {floor}",
                    volume(i)
                );
            }
            assert!(
                down.iter()
                    .all(|w| w.kind == WorkoutKind::Easy || w.kind == WorkoutKind::Long),
                "AC 93 {label} kinds {down:?}"
            );
            for leaf in down.iter().flat_map(plan_fixtures::leaves) {
                assert!(
                    DOWN_WEEK_LABELS.iter().any(|l| leaf.has_label(l)),
                    "AC 93 {label} step {leaf:?}"
                );
            }
            let strides = down
                .iter()
                .filter(|w| {
                    plan_fixtures::leaves(w)
                        .iter()
                        .any(|l| l.has_label(step_labels::STRIDES))
                })
                .count();
            assert!(
                strides
                    <= if method.id() == MethodId::Daniels {
                        1
                    } else {
                        0
                    },
                "AC 93 {label} {strides} runs with strides"
            );
            let long_cap = floor_units(SHARE * longest(previous) + EPSILON * rounding, rounding)
                as f64
                * rounding;
            let down_max = down.iter().map(run).fold(f64::NEG_INFINITY, f64::max);
            assert!(
                down_max <= long_cap + EPSILON,
                "AC 94 {label} longest {down_max} over {long_cap}"
            );
            for w in &down {
                let StepNode::Leaf(first) = &w.steps[0] else {
                    panic!("AC 98 {label} first step is not a leaf: {w:?}");
                };
                assert!(
                    first.volume(unit, false) >= method.easy_run_minimum() - EPSILON,
                    "AC 98 {label} {w:?}"
                );
            }
            assert_eq!(
                1,
                down.iter().filter(|w| w.kind == WorkoutKind::Long).count(),
                "AC 98 {label} keeps its long run"
            );
            assert!(
                down.iter().any(|w| w.kind == WorkoutKind::Easy),
                "AC 98 {label} keeps an easy run"
            );
            for index in [i, i + 1] {
                for w in runs(plan, index) {
                    assert!(
                        run(&w) <= guards[index as usize] + EPSILON,
                        "AC 99 week {index} run {w:?}"
                    );
                }
            }
        }

        for week in plan
            .weeks
            .iter()
            .filter(|w| w.full_week.is_some() && !w.down_week)
        {
            let i = week.index;
            let same = |p: &GeneratedPlan| -> Vec<Same> {
                p.workouts
                    .iter()
                    .filter(|w| w.week_index == i)
                    .map(|w| {
                        if hills(w) {
                            Same::Hills(w.day, step_labels::HILL_SPRINTS, planned_units(w, unit))
                        } else {
                            Same::Plain(w.day, w.name.clone(), w.description.clone(), w.volume)
                        }
                    })
                    .collect()
            };
            // A week after a down week may be held lower by the spike guard, whose 30 days read the down week's
            // shorter runs: then `off`'s week, run after `plan`'s weeks, breaks the guard, and the plan's is no larger.
            if same(off) != same(plan) && spike_held(plan, off, i, unit) {
                continue;
            }
            assert_eq!(same(off), same(plan), "AC 95 week {i}");
            if !plan.workouts.iter().any(|w| w.week_index == i && hills(w)) {
                assert_eq!(
                    off.weeks[i as usize].volume, week.volume,
                    "AC 95 week {i} volume"
                );
            } else {
                let planned = |p: &GeneratedPlan| plan_fixtures::planned_week_volume(p, i, unit);
                assert!(
                    (planned(off) - planned(plan)).abs() <= EPSILON,
                    "AC 95 week {i} planned volume"
                );
            }
        }
    }

    /// The whole rounding units `run` was planned at, its hill-sprint reps riding inside them (AC 115).
    fn planned_units(run: &PlannedWorkout, unit: VolumeUnit) -> i32 {
        (plan_fixtures::step_volume(run, unit)
            / progression_rule::rounding_unit(unit, DistanceUnit::MI)
            - EPSILON)
            .ceil() as i32
    }

    fn floor_units(volume: f64, unit: f64) -> i32 {
        (volume / unit + EPSILON).floor() as i32
    }
}

fn request(
    method: &TrainingMethod,
    weeks: i32,
    every: Option<i32>,
    ceiling_factor: f64,
) -> PlanRequest {
    Req {
        weeks,
        current_volume: Some(plan_fixtures::athlete_volume(method)),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(method)),
        ceiling: Some(
            (ceiling_factor * plan_fixtures::athlete_volume(method))
                .min(plan_fixtures::GENEROUS_CEILING),
        ),
        down_week_every: every,
        ..Req::new(method)
    }
    .build()
}

fn with_off(spec: &PlanSpec) -> (GeneratedPlan, GeneratedPlan) {
    (
        plan_generator::generate(spec).expect("a plan"),
        plan_generator::generate(&PlanSpec {
            down_week_every: None,
            ..spec.clone()
        })
        .expect("a plan"),
    )
}

fn down_full_weeks(plan: &GeneratedPlan) -> Vec<Option<i32>> {
    plan.weeks
        .iter()
        .filter(|w| w.down_week)
        .map(|w| w.full_week)
        .collect()
}

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

#[test]
fn down_weeks_fall_on_full_weeks_m_n_plus_1_through_b_minus_2_ac_88() {
    // 10K plans: Daniels peaks 2 weeks before race week, Singles the week before.
    let placements: [(MethodId, i32, i32, Vec<i32>); 5] = [
        (MethodId::Daniels, 3, 18, vec![4, 8, 12]),
        (MethodId::Singles, 4, 18, vec![5, 10, 15]),
        (MethodId::Daniels, 3, 12, vec![4, 8]),
        (MethodId::Daniels, 5, 18, vec![6, 12]),
        (MethodId::Daniels, 3, 9, vec![4]),
    ];
    for (id, every, weeks, expected) in placements {
        let spec = spec(&request(
            &method_for(id),
            weeks,
            Some(every),
            plan_fixtures::GENEROUS_CEILING,
        ));
        let (plan, off) = with_off(&spec);

        assert_eq!(Weekday::Mon, spec.start_date.weekday());
        assert_eq!(
            expected,
            down_weeks::candidates(&spec),
            "{id:?} every {every}, {weeks} weeks"
        );
        assert_eq!(
            expected.iter().copied().map(Some).collect::<Vec<_>>(),
            down_full_weeks(&plan),
            "{id:?} every {every}, {weeks} weeks"
        );
        down_week_checks::assert_down_weeks(&plan, &off, true);
    }
}

#[test]
fn a_down_week_interval_other_than_3_4_5_or_off_is_a_field_error_before_any_plan_is_built_ac_86() {
    for every in [0, 1, 2, 6, 7] {
        // A ceiling no plan fits would add a ceiling error once a plan were built; the interval error stands alone.
        let request = PlanRequest {
            volume_ceiling: Some(1.0),
            ..request(&daniels(), 18, Some(every), plan_fixtures::GENEROUS_CEILING)
        };

        let PlanValidation::Invalid { errors } = plan_request_validator::validate(&request) else {
            panic!("every {every}: not Invalid");
        };

        assert_eq!(
            vec![ValidationError {
                field: plan_request_validator::FIELD_DOWN_WEEKS.to_string(),
                message: "Choose down weeks every 4th, 5th or 6th week, or Off.".to_string(),
            }],
            errors,
            "every {every}"
        );
    }
}

#[test]
fn each_interval_n_is_named_by_its_down_weeks_place_in_the_cycle_n_build_weeks_then_the_down_week()
{
    let mut intervals = plan_request_validator::down_week_intervals().to_vec();
    intervals.sort();
    assert_eq!(
        vec!["4th", "5th", "6th"],
        intervals
            .into_iter()
            .map(plan_request_validator::down_week_ordinal)
            .collect::<Vec<_>>()
    );
    assert_eq!(
        vec!["2nd", "3rd", "11th", "12th", "13th", "21st"],
        [1, 2, 10, 11, 12, 20]
            .into_iter()
            .map(plan_request_validator::down_week_ordinal)
            .collect::<Vec<_>>()
    );
}

#[test]
fn both_methods_default_to_off_in_the_domain_and_builder_ac_87() {
    for method in [daniels(), singles()] {
        let request = Req {
            weeks: 18,
            current_volume: Some(plan_fixtures::athlete_volume(&method)),
            ..Req::new(&method)
        }
        .build();
        let spec = spec(&request);

        assert_eq!(None, request.down_week_every, "{:?} request", method.id());
        assert_eq!(None, spec.down_week_every, "{:?} spec", method.id());
        assert!(
            plan_generator::generate(&spec)
                .expect("a plan")
                .weeks
                .iter()
                .all(|w| !w.down_week),
            "{:?} plan",
            method.id()
        );
        assert_eq!(
            None,
            method.default_down_week_every(),
            "{:?} builder default",
            method.id()
        );
    }
    assert_eq!(
        plan_request_validator::down_week_intervals()
            .into_iter()
            .collect::<BTreeSet<_>>(),
        BTreeSet::from([3, 4, 5])
    );
}

#[test]
fn a_plan_of_8_weeks_or_fewer_has_no_down_week_from_any_start_weekday_ac_90() {
    for method in plan_fixtures::methods() {
        for weeks in 6..=8 {
            plan_fixtures::for_each_start_weekday(
                &spec(&request(
                    &method,
                    weeks,
                    Some(3),
                    plan_fixtures::GENEROUS_CEILING,
                )),
                |spec| {
                    let from = spec.start_date.weekday();
                    assert_eq!(
                        Vec::<i32>::new(),
                        down_weeks::candidates(spec),
                        "{:?} {weeks} weeks from {from}",
                        method.id()
                    );
                    assert!(
                        plan_generator::generate(spec)
                            .expect("a plan")
                            .weeks
                            .iter()
                            .all(|w| !w.down_week),
                        "{:?} {weeks} weeks from {from}",
                        method.id()
                    );
                },
            );
        }
    }
}

#[test]
fn a_daniels_down_week_is_easy_running_at_0_8_of_the_week_before_its_hard_session_dropped_ac_91_93_94(
) {
    let (plan, off) = with_off(&spec(&request(&daniels(), 18, Some(3), 1.0)));
    let unit = VolumeUnit::DistanceM;
    // Full week 8 is an R week; weeks 1-4 are base weeks with no session.
    let week8 = plan.spec.week_index(8);
    let down: Vec<_> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == week8)
        .collect();
    let before: Vec<_> = off
        .workouts
        .iter()
        .filter(|w| w.week_index == week8 - 1)
        .collect();

    assert!(
        off.workouts
            .iter()
            .any(|w| w.week_index == week8 && w.kind == WorkoutKind::Quality),
        "the Off week has a session"
    );
    assert_eq!(
        BTreeSet::from(["Easy", "Long"]),
        down.iter()
            .map(|w| match w.kind {
                WorkoutKind::Easy => "Easy",
                WorkoutKind::Long => "Long",
                WorkoutKind::Quality => "Quality",
                WorkoutKind::Race => "Race",
            })
            .collect::<BTreeSet<_>>(),
        "{down:?}"
    );
    assert_eq!(
        1,
        down.iter()
            .filter(|w| plan_fixtures::leaves(w)
                .iter()
                .any(|l| l.has_label(step_labels::STRIDES)))
            .count(),
        "strides on one run"
    );
    let sum = |ws: &[&crate::planned_workout::PlannedWorkout]| {
        crate::num::KotlinSum::kotlin_sum(ws.iter().map(|w| plan_fixtures::step_volume(w, unit)))
    };
    let before_volume = sum(&before);
    assert!(sum(&down) <= 0.8 * before_volume + 1e-6);
    let long: Vec<_> = before
        .iter()
        .filter(|w| w.kind == WorkoutKind::Long)
        .collect();
    assert_eq!(1, long.len());
    let before_long = plan_fixtures::step_volume(long[0], unit);
    assert!(
        down.iter()
            .map(|w| plan_fixtures::step_volume(w, unit))
            .fold(f64::NEG_INFINITY, f64::max)
            <= 0.8 * before_long + 1e-6
    );
}

#[test]
fn a_singles_down_week_holds_no_sub_t_session_and_no_strides_ac_93() {
    let (plan, off) = with_off(&spec(&request(&singles(), 18, Some(4), 1.0)));
    let week5 = plan.spec.week_index(5);
    let down: Vec<_> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == week5)
        .collect();

    assert!(
        off.workouts
            .iter()
            .any(|w| w.week_index == week5 && w.kind == WorkoutKind::Quality),
        "the Off week has a session"
    );
    assert!(
        down.iter()
            .all(|w| w.kind == WorkoutKind::Easy || w.kind == WorkoutKind::Long),
        "{down:?}"
    );
    let sub_t: Vec<_> = [plan.bands.sub_t3, plan.bands.sub_t6, plan.bands.sub_t10]
        .into_iter()
        .flatten()
        .collect();
    let leaves: Vec<_> = down.iter().flat_map(|w| plan_fixtures::leaves(w)).collect();
    assert!(leaves
        .iter()
        .all(|l| !l.pace.is_some_and(|p| sub_t.contains(&p))));
    assert!(leaves.iter().all(|l| !l.has_label(step_labels::STRIDES)));
}

#[test]
fn every_week_but_the_down_weeks_equals_the_off_plans_whether_the_ceiling_or_the_guard_sets_the_ramp_ac_95_100(
) {
    for method in plan_fixtures::methods() {
        for ceiling_factor in [1.0, plan_fixtures::GENEROUS_CEILING] {
            plan_fixtures::for_each_start_weekday(
                &spec(&request(&method, 18, Some(3), ceiling_factor)),
                |spec| {
                    let (plan, off) = with_off(spec);
                    let down: Vec<i32> = plan
                        .weeks
                        .iter()
                        .filter(|w| w.down_week)
                        .map(|w| w.index)
                        .collect();
                    let same = |p: &GeneratedPlan| {
                        p.workouts
                            .iter()
                            .filter(|w| !down.contains(&w.week_index))
                            .map(|w| (w.day, w.name.clone(), w.description.clone(), w.volume))
                            .collect::<Vec<_>>()
                    };
                    let from = spec.start_date.weekday();

                    assert!(
                        !down.is_empty(),
                        "{:?} ×{ceiling_factor} {from}",
                        method.id()
                    );
                    assert_eq!(
                        same(&off),
                        same(&plan),
                        "{:?} ×{ceiling_factor} {from}",
                        method.id()
                    );
                    assert_eq!(
                        off.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
                        plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
                        "{:?} ×{ceiling_factor} {from}",
                        method.id()
                    );
                },
            );
        }
    }
}

#[test]
fn a_guard_bound_ramp_guards_the_weeks_after_a_down_week_by_the_week_it_replaced_with_no_rule_1_flag_ac_95_99_178(
) {
    for method in plan_fixtures::methods() {
        // A Daniels ramp held under 40 mi a week (30 mi, a 6 mi longest run): above it Daniels' Upper band caps every
        // run at 150 minutes, under the per-run guard, which then never binds (`DanielsBands`).
        let request = if method.id() == MethodId::Daniels {
            Req {
                weeks: 30,
                current_volume: Some(30.0 * METERS_PER_MILE),
                recent_longest_run: Some(6.0 * METERS_PER_MILE),
                ceiling: Some(39.0 * METERS_PER_MILE),
                down_week_every: Some(4),
                ..Req::new(&method)
            }
            .build()
        } else {
            request(&method, 30, Some(4), plan_fixtures::GENEROUS_CEILING)
        };
        plan_fixtures::for_each_start_weekday(&spec(&request), |spec| {
            let (plan, off) = with_off(spec);
            let unit = method.volume_unit();
            let intended = plan_fixtures::per_run_guards(&plan, &off);
            // The guard measured on the down weeks' own runs, lower than the intended one once a replaced week set
            // it.
            let as_built = plan_fixtures::per_run_guards(&plan, &plan);
            let longest = |index: i32| {
                plan.workouts
                    .iter()
                    .filter(|w| w.week_index == index)
                    .map(|w| plan_fixtures::step_volume(w, unit))
                    .fold(f64::NEG_INFINITY, f64::max)
            };
            let after: Vec<i32> = plan
                .weeks
                .iter()
                .filter(|w| w.down_week)
                .map(|w| w.index + 1)
                .collect();
            let from = spec.start_date.weekday();

            // The premise: the guard binds, so a week after a down week runs past the as-built guard, within the
            // intended one.
            assert!(
                after
                    .iter()
                    .any(|&it| longest(it) > as_built[it as usize] + 1e-6),
                "{:?} {from}: no week after a down week binds",
                method.id()
            );
            for &it in &after {
                assert!(
                    longest(it) <= intended[it as usize] + 1e-6,
                    "{:?} {from} week {it}",
                    method.id()
                );
            }
            down_week_checks::assert_down_weeks(&plan, &off, true);
            plan_fixtures::assert_intent_holds(&plan);
        });
    }
}

#[test]
fn a_down_week_is_sized_from_the_final_week_before_it_and_a_week_before_too_small_for_one_leaves_none_ac_97_cor_4(
) {
    // Daniels: 0.1 mi units, a 1 mi minimum. 0.8 of 2.6 mi holds a long run and an easy run at a mile; 2.4 mi does
    // not.
    let unit = progression_rule::rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI);
    let mile = METERS_PER_MILE;
    let size = down_weeks::size(2.6 * mile, Some(1.3 * mile), unit, 10).expect("a size");

    assert!((0.8 * 2.6 * mile - size.target).abs() <= 1e-6);
    assert_eq!(10, size.long_cap_units);
    assert_eq!(
        None,
        down_weeks::size(2.4 * mile, Some(1.3 * mile), unit, 10),
        "0.8 of the week is under two minima"
    );
    assert_eq!(
        None,
        down_weeks::size(2.6 * mile, Some(1.2 * mile), unit, 10),
        "0.8 of the long run is under a minimum"
    );
    assert_eq!(
        None,
        down_weeks::size(2.6 * mile, None, unit, 10),
        "a week with no long run"
    );
    // Placement reads each candidate's week before through the one function given, and places none it cannot size.
    let spec = spec(&request(
        &daniels(),
        18,
        Some(3),
        plan_fixtures::GENEROUS_CEILING,
    ));
    let asked = RefCell::new(Vec::new());
    let placed = down_weeks::placed(&spec, &BTreeSet::new(), &|previous| {
        asked.borrow_mut().push(previous);
        (previous != 7).then_some(size)
    });

    assert_eq!(vec![3, 7, 11], asked.into_inner());
    assert_eq!(vec![4, 12], placed.keys().copied().collect::<Vec<_>>());
}

#[test]
fn a_week_too_small_to_hold_a_long_run_and_an_easy_run_at_a_mile_each_stays_as_in_the_off_plan_ac_97(
) {
    // 2 mi a week over 5 runs holds 2 mi through full week 3: 0.8 of week 3 is under 2 mi. Each rise is at most 30%
    // (user decision 2026-12-14), so week 7's 3.3 mi is still too small for week 8; week 12 has grown.
    let request = plan_fixtures::request_at_miles(&daniels(), 2, 18, 5, FIVE_K_M, Weekday::Mon);
    let (plan, off) = with_off(&spec(&PlanRequest {
        down_week_every: Some(3),
        ..request
    }));
    let week4 = plan.spec.week_index(4);
    let workouts = |p: &GeneratedPlan| {
        p.workouts
            .iter()
            .filter(|w| w.week_index == week4)
            .cloned()
            .collect::<Vec<_>>()
    };

    assert!(
        0.8 * plan.week_volume(week4 - 1) < 2.0 * METERS_PER_MILE,
        "{}",
        plan.week_volume(week4 - 1)
    );
    assert_eq!(vec![Some(12)], down_full_weeks(&plan));
    assert_eq!(workouts(&off), workouts(&plan));
    down_week_checks::assert_down_weeks(&plan, &off, false);
}

#[test]
fn a_low_volume_down_week_drops_runs_keeping_its_long_run_and_an_easy_run_at_a_mile_or_more_ac_98()
{
    let request = plan_fixtures::request_at_miles(&daniels(), 5, 18, 5, FIVE_K_M, Weekday::Mon);
    let (plan, off) = with_off(&spec(&PlanRequest {
        down_week_every: Some(3),
        ..request
    }));
    let week4 = plan.spec.week_index(4);
    let down: Vec<_> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == week4)
        .collect();

    assert!(plan.weeks[week4 as usize].down_week);
    assert!(
        down.len()
            < off
                .workouts
                .iter()
                .filter(|w| w.week_index == week4)
                .count(),
        "{down:?}"
    );
    down_week_checks::assert_down_weeks(&plan, &off, false);
}
