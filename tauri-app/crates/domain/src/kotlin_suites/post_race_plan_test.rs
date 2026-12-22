//! Mirrors `PostRacePlanTest.kt`: Post-race recovery plans (SPEC AC 110, 122–128), measured from their steps.
//!
//! Already mirrored at `post_race.rs`: `tests::recovery_days_match_kotlin`, `tests::share_matches_kotlin`,
//! `tests::max_runs_only_marathon` and `tests::last_recovery_day_adds_the_days` pin parts of
//! `recovery lasts 7, 14 or 35 days…`, which is still mirrored here in full against `PostRaceChecks`' tables.

use std::collections::BTreeMap;

use chrono::{Datelike, Duration, NaiveDate};

use super::non_race_plan_test::{post_race_request, post_race_request_at};
use crate::availability::Availability;
use crate::constants::{
    FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, SECONDS_PER_MINUTE,
    TEN_K_M,
};
use crate::graded_return;
use crate::plan_fixtures::{self, generate};
use crate::plan_generator::{self, DayNum, GeneratedPlan, SUN, THU, TUE};
use crate::plan_goal::{PlanGoal, PlanGoalInput, RecoveryRace};
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation, ValidationError};
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::planned_workout::PlannedWorkout;
use crate::post_race;
use crate::progression_rule::{self, ProgressionBasis};
use crate::rule::Rule;
use crate::rules_engine;
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::verification_report::{CheckNames, CheckStatus};
use crate::volume_math;
use crate::workout_model::{step_labels, DistanceUnit, VolumeUnit};

/// A port of `PostRaceChecks.kt`: SPEC AC 122–128 on a Post-race plan built without time away, from its steps and
/// the AC's own tables, never from the generator's recovery code.
pub(super) mod post_race_checks {
    use std::collections::BTreeMap;

    use chrono::{Datelike, Duration, NaiveDate};

    use crate::constants::{
        DAYS_PER_WEEK, FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M,
    };
    use crate::hard_days::WorkoutKind;
    use crate::plan_fixtures;
    use crate::plan_generator::{self, GeneratedPlan};
    use crate::plan_goal::PlanGoal;
    use crate::plan_type::PlanType;
    use crate::planned_week::PlanPhaseName;
    use crate::planned_workout::PlannedWorkout;
    use crate::progression_rule;
    use crate::training_method::MethodId;
    use crate::workout_model::{step_labels, DistanceUnit};

    const EPSILON: f64 = 1e-6;

    // Keeps an exact whole unit from flooring one short.
    const FLOOR_SLACK: f64 = 1e-9;

    /// Recovery length in days by race distance (SPEC AC 122).
    pub const RECOVERY_DAYS: [(f64, i32); 6] = [
        (METERS_PER_MILE, 7),
        (FIVE_K_M, 7),
        (TEN_K_M, 7),
        (FIFTEEN_K_M, 14),
        (HALF_MARATHON_M, 35),
        (MARATHON_M, 35),
    ];

    /// The marathon's most runs by recovery week (SPEC AC 125).
    pub const MARATHON_RUNS: [i32; 5] = [3, 3, 4, 4, 5];

    // The labels a recovery run may carry after its easy step: Daniels' strides (SPEC AC 126).
    const STRIDE_LABELS: [&str; 2] = [step_labels::STRIDES, step_labels::WALK_BACK];

    pub fn recovery_days(distance_m: f64) -> i32 {
        RECOVERY_DAYS
            .iter()
            .find(|(d, _)| *d == distance_m)
            .map(|(_, days)| *days)
            .expect("a recovery distance")
    }

    /// Recovery day `day`'s share of V_race after a `distance_m` race, None on a rest day (SPEC AC 123, 124).
    pub fn share(distance_m: f64, day: i32) -> Option<f64> {
        if distance_m == HALF_MARATHON_M {
            match day {
                1..=5 => None,
                6..=12 => Some(0.50),
                13..=19 => Some(0.75),
                _ => Some(1.00),
            }
        } else if distance_m == MARATHON_M {
            match day {
                1..=2 => None,
                3..=18 => Some(0.50),
                _ => Some(0.75),
            }
        } else if distance_m == FIFTEEN_K_M {
            Some(if day <= 7 { 0.50 } else { 0.75 })
        } else {
            Some(if day <= 4 { 0.50 } else { 0.75 })
        }
    }

    /// AC 122–128 on `plan`: every run an easy step on a scheduled, kept, non-rest recovery day from the start date
    /// through the last recovery day; each exactly share × V_race (the plan's current volume) ÷ the runs its recovery
    /// week keeps, floored to the unit, within the per-run guard, however it compares with its week's other runs, as
    /// none is a long run (AC 126); every such day whose run reaches the method minimum holding one; and Daniels'
    /// strides on exactly one run of the last 7 days.
    pub fn assert_recovery_plan(plan: &GeneratedPlan) {
        let spec = &plan.spec;
        let PlanGoal::PostRace { race: post_race } = spec.goal else {
            panic!("not a Post-race goal: {:?}", spec.goal);
        };
        let race_date = post_race.race_date;
        let method = &spec.method;
        let unit = method.volume_unit();
        let step = progression_rule::rounding_unit(unit, DistanceUnit::MI);
        let distance = post_race.race_distance_m;
        let v_race = spec.current_volume;
        let days = recovery_days(distance);
        let last_day = race_date + Duration::days(days as i64);
        let day_of = |w: &PlannedWorkout| (w.date - race_date).num_days() as i32;
        let run_days = plan_generator::schedule(spec).run_days;
        let guards = plan_fixtures::per_run_guards(plan, plan);
        let floor_to_step = |v: f64| (v / step + FLOOR_SLACK).floor() * step;
        let per_week = DAYS_PER_WEEK as i32;

        assert_eq!(PlanType::PostRace, plan.intent.plan_type);
        assert_eq!(None, plan.later_race_note, "AC 49");
        assert_eq!(last_day, spec.end_date(), "AC 122 end");
        assert!(
            plan.weeks.iter().all(|w| !w.down_week),
            "AC 126 no down week"
        );
        for it in &plan.weeks {
            assert_eq!(
                it.full_week.map(|_| PlanPhaseName::Base),
                it.phase,
                "AC 126 phase {it:?}"
            );
        }

        // Each recovery week's kept run days: its scheduled ones nearest its end, at most the marathon's count
        // (AC 125).
        let kept: BTreeMap<i32, Vec<i32>> = (1..=days / per_week)
            .map(|r| {
                let scheduled: Vec<i32> = (per_week * (r - 1) + 1..=per_week * r)
                    .filter(|&it| {
                        run_days.contains(
                            &(race_date + Duration::days(it as i64))
                                .weekday()
                                .num_days_from_monday(),
                        )
                    })
                    .collect();
                let n = if distance == MARATHON_M {
                    scheduled
                        .len()
                        .min(MARATHON_RUNS[(r - 1) as usize] as usize)
                } else {
                    scheduled.len()
                };
                (r, scheduled[scheduled.len() - n..].to_vec())
            })
            .collect();
        let expected: BTreeMap<NaiveDate, f64> = kept
            .values()
            .flat_map(|kept_days| kept_days.iter().map(move |&d| (d, kept_days.len())))
            .filter_map(|(day, runs)| {
                let date = race_date + Duration::days(day as i64);
                let share = share(distance, day)?;
                if date < spec.start_date {
                    return None;
                }
                let week = ((date - spec.folder_start()).num_days() / DAYS_PER_WEEK) as usize;
                let guard = floor_to_step(guards[week] + EPSILON);
                Some((date, floor_to_step(v_race * share / runs as f64).min(guard)))
            })
            .collect();

        if distance == MARATHON_M {
            for (r, kept_days) in &kept {
                let count = plan
                    .workouts
                    .iter()
                    .filter(|it| (day_of(it) + per_week - 1) / per_week == *r)
                    .count();
                assert!(
                    count as i32 <= MARATHON_RUNS[(r - 1) as usize].min(spec.runs_per_week)
                        && count <= kept_days.len(),
                    "AC 125 week {r}: {count}"
                );
            }
        }
        for workout in &plan.workouts {
            let leaves = plan_fixtures::leaves(workout);
            let day = day_of(workout);
            assert_eq!(WorkoutKind::Easy, workout.kind, "AC 126 {workout:?}");
            assert!(
                leaves[0].has_label(step_labels::EASY) && leaves[0].pace == Some(plan.bands.e),
                "AC 126 {workout:?}"
            );
            for leaf in &leaves[1..] {
                assert!(
                    STRIDE_LABELS.iter().any(|l| leaf.has_label(l)),
                    "AC 126 {leaf:?} in {workout:?}"
                );
            }
            assert!(
                workout.date >= spec.start_date && workout.date <= last_day,
                "AC 128 {workout:?}"
            );
            assert!(
                day >= 1 && share(distance, day).is_some(),
                "AC 123 day {day}: {workout:?}"
            );
            assert!(
                leaves[0].volume(unit, false) >= method.easy_run_minimum() - EPSILON,
                "AC 124 minimum {workout:?}"
            );

            let want = *expected.get(&workout.date).unwrap_or_else(|| {
                panic!("AC 125 run on a day its week does not keep: {workout:?}")
            });
            let actual = plan_fixtures::step_volume(workout, unit);
            assert!(
                actual <= want + EPSILON,
                "AC 124 {workout:?} {actual} over {want}"
            );
            // Strides ride inside their run's whole units, so a run with them may land under a unit short.
            if leaves.len() > 1 {
                assert!(
                    actual > want - step,
                    "AC 124 {workout:?} {actual} under {want}"
                );
            } else {
                assert!((want - actual).abs() <= EPSILON, "AC 124 {workout:?}");
            }
        }
        let planned: Vec<NaiveDate> = plan.workouts.iter().map(|w| w.date).collect();
        for (date, v) in &expected {
            if *v >= method.easy_run_minimum() - EPSILON {
                assert!(planned.contains(date), "AC 124 no run on {date}");
            }
        }

        let with_strides: Vec<_> = plan
            .workouts
            .iter()
            .filter(|w| plan_fixtures::leaves(w).len() > 1)
            .collect();
        match method.id() {
            MethodId::Daniels => {
                assert_eq!(1, with_strides.len(), "AC 126 strides on {with_strides:?}");
                assert!(
                    day_of(with_strides[0]) > days - per_week,
                    "AC 126 strides in the last 7 days"
                );
            }
            MethodId::Singles => assert!(with_strides.is_empty(), "AC 126 Singles strides"),
        }
    }
}

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

fn default_start() -> NaiveDate {
    plan_request_validator::default_start_date(plan_fixtures::today())
}

/// `postRaceRequest(method, distance, runsPerWeek = runs)`.
fn post_race_runs(method: &TrainingMethod, distance_m: f64, runs: i32) -> PlanRequest {
    let start = default_start();
    post_race_request_at(method, distance_m, start, runs, start - Duration::days(1))
}

/// `postRaceRequest(method, distance, raceDate = race)`.
fn post_race_on(method: &TrainingMethod, distance_m: f64, race: NaiveDate) -> PlanRequest {
    post_race_request_at(method, distance_m, default_start(), 5, race)
}

/// `request` with its Post-race goal's V_race replaced.
fn with_v_race(request: &PlanRequest, v_race: Option<f64>) -> PlanRequest {
    let PlanGoalInput::PostRace { race, .. } = request.goal else {
        panic!("not a Post-race goal");
    };
    PlanRequest {
        goal: PlanGoalInput::PostRace { race, v_race },
        ..request.clone()
    }
}

fn with_basis(
    request: &PlanRequest,
    f: impl Fn(&ProgressionBasis) -> ProgressionBasis,
) -> PlanRequest {
    plan_fixtures::request_with_basis(request, f)
}

fn errors(request: &PlanRequest) -> Vec<ValidationError> {
    match plan_request_validator::validate(request) {
        PlanValidation::Invalid { errors } => errors,
        other => panic!("not Invalid: {other:?}"),
    }
}

fn ok_spec(request: &PlanRequest) -> crate::plan_spec::PlanSpec {
    match plan_request_validator::validate(request) {
        PlanValidation::Ok { spec } => spec,
        other => panic!("not Ok: {other:?}"),
    }
}

fn day_num(date: NaiveDate) -> DayNum {
    date.weekday().num_days_from_monday()
}

fn single_on(plan: &GeneratedPlan, date: NaiveDate) -> &PlannedWorkout {
    let on: Vec<_> = plan.workouts.iter().filter(|w| w.date == date).collect();
    assert_eq!(1, on.len(), "one workout on {date}");
    on[0]
}

fn close(expected: f64, actual: f64, tol: f64) -> bool {
    (expected - actual).abs() <= tol
}

#[test]
fn recovery_lasts_7_14_or_35_days_by_distance_with_rest_days_only_after_a_half_or_a_marathon_ac_122_124(
) {
    let race = NaiveDate::from_ymd_opt(2027, 3, 7).unwrap();
    for (distance, days) in post_race_checks::RECOVERY_DAYS {
        assert_eq!(days, post_race::recovery_days(distance), "{distance}");
        assert_eq!(
            race + Duration::days(days as i64),
            post_race::last_recovery_day(race, distance),
            "{distance}"
        );
        for it in 1..=days {
            assert_eq!(
                post_race_checks::share(distance, it),
                post_race::share(distance, it),
                "{distance} day {it}"
            );
        }
        assert_eq!(
            None,
            post_race::share(distance, days + 1),
            "{distance} past the end"
        );
    }
    // Rest days are the days with no share: 5 after a half, 2 after a marathon, none after any other distance.
    assert_eq!(
        vec![0, 0, 0, 0, 5, 2],
        [
            METERS_PER_MILE,
            FIVE_K_M,
            TEN_K_M,
            FIFTEEN_K_M,
            HALF_MARATHON_M,
            MARATHON_M
        ]
        .iter()
        .map(|&d| (1..=post_race::recovery_days(d))
            .take_while(|&it| post_race::share(d, it).is_none())
            .count())
        .collect::<Vec<_>>()
    );
    assert_eq!(
        post_race_checks::MARATHON_RUNS
            .iter()
            .map(|&r| Some(r))
            .collect::<Vec<_>>(),
        (1..=5)
            .map(|it| post_race::max_runs(MARATHON_M, it))
            .collect::<Vec<_>>()
    );
    assert_eq!(None, post_race::max_runs(HALF_MARATHON_M, 1));
}

#[test]
fn every_distances_recovery_keeps_ac_122_128_at_7_and_3_runs_a_week_with_no_check_finding_or_fail()
{
    for method in plan_fixtures::methods() {
        for (distance, _) in post_race_checks::RECOVERY_DAYS {
            for runs in [7, 3] {
                let plan = generate(&post_race_runs(&method, distance, runs));
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    post_race_checks::assert_recovery_plan(&plan);
                    plan_fixtures::assert_intent_holds(&plan);
                }));
                if let Err(e) = result {
                    let message = e
                        .downcast_ref::<String>()
                        .cloned()
                        .or_else(|| e.downcast_ref::<&str>().map(|s| s.to_string()))
                        .unwrap_or_default();
                    panic!("{:?} {distance} m, {runs} runs: {message}", method.id());
                }
            }
        }
    }
}

#[test]
fn a_5ks_recovery_runs_a_half_then_three_quarters_of_v_race_over_5_runs_with_its_strides_in_the_last_week_ac_124_126(
) {
    // Race Sunday 7 Mar, 40 mi a week over 5 runs: days 1-4 (Mon-Thu) at 4.0 mi a run, days 5-7 (Fri-Sun) at 6.0 mi.
    let method = daniels();
    let request = post_race_request(&method, FIVE_K_M);
    let plan = generate(&with_v_race(&request, Some(40.0 * METERS_PER_MILE)));
    let miles: Vec<(DayNum, f64)> = plan
        .workouts
        .iter()
        .map(|it| {
            (
                day_num(it.date),
                plan_fixtures::step_volume(it, VolumeUnit::DistanceM) / METERS_PER_MILE,
            )
        })
        .collect();
    let run_days = plan_generator::schedule(&plan.spec).run_days;

    assert_eq!(run_days, miles.iter().map(|it| it.0).collect::<Vec<_>>());
    let last = miles.last().expect("a run").0;
    for &(day, volume) in &miles {
        let expected = if day <= THU { 4.0 } else { 6.0 };
        // Strides ride inside their run, so it lands up to a tenth of a mile short.
        assert!(
            close(expected, volume, if day == last { 0.1 } else { 1e-9 }),
            "{day}: {volume}"
        );
    }
    assert_eq!(
        1,
        plan.workouts
            .iter()
            .filter(|it| plan_fixtures::leaves(it)
                .iter()
                .any(|leaf| leaf.has_label(step_labels::STRIDES)))
            .count()
    );
}

#[test]
fn a_halfs_full_share_band_and_a_15ks_both_bands_are_exactly_share_x_v_race_over_5_runs_tied_runs_included_ac_124(
) {
    // Race Sunday 7 Mar, 60 mi a week, 5 runs Mon, Tue, Wed, Fri, Sun: every recovery week is a calendar week.
    let method = daniels();
    let miles = |distance: f64| -> BTreeMap<i32, f64> {
        generate(&post_race_request(&method, distance))
            .workouts
            .iter()
            .map(|it| {
                (
                    (it.date - (plan_fixtures::start() - Duration::days(1))).num_days() as i32,
                    plan_fixtures::step_volume(it, VolumeUnit::DistanceM) / METERS_PER_MILE,
                )
            })
            .collect()
    };
    let half = miles(HALF_MARATHON_M);
    let fifteen_k = miles(FIFTEEN_K_M);

    // Days 20-35 at 1.00 x 60 / 5; the last run carries strides inside its whole units.
    let full: BTreeMap<i32, f64> = half
        .iter()
        .filter(|(k, _)| **k >= 20)
        .map(|(k, v)| (*k, *v))
        .collect();
    assert_eq!(
        vec![21, 22, 23, 24, 26, 28, 29, 30, 31, 33, 35],
        full.keys().copied().collect::<Vec<_>>()
    );
    for (&day, &volume) in &full {
        assert!(
            close(12.0, volume, if day == 35 { 0.1 } else { 1e-9 }),
            "half day {day}: {volume}"
        );
    }
    // Days 1-7 at 0.50 x 60 / 5 and days 8-14 at 0.75 x 60 / 5, the last with strides.
    assert_eq!(
        vec![1, 2, 3, 5, 7, 8, 9, 10, 12, 14],
        fifteen_k.keys().copied().collect::<Vec<_>>()
    );
    for (&day, &volume) in &fifteen_k {
        assert!(
            close(
                if day <= 7 { 6.0 } else { 9.0 },
                volume,
                if day == 14 { 0.1 } else { 1e-9 }
            ),
            "15K day {day}: {volume}"
        );
    }
}

#[test]
fn three_runs_a_week_keep_ac_124s_runs_exactly_the_largest_past_the_long_run_share_with_no_rule_2_finding_ac_124_126(
) {
    // Race Sunday 7 Mar, 40 mi a week over Tue, Thu and Sun: 0.50, 0.75 and 1.00 x 40 / 3 are 6.6, 10.0 and 13.3 mi.
    let method = daniels();
    let plan = |distance: f64| {
        generate(&with_v_race(
            &post_race_runs(&method, distance, 3),
            Some(40.0 * METERS_PER_MILE),
        ))
    };
    let miles_on = |p: &GeneratedPlan, day: i64| {
        plan_fixtures::step_volume(
            single_on(p, plan_fixtures::start() + Duration::days(day - 1)),
            VolumeUnit::DistanceM,
        ) / METERS_PER_MILE
    };
    let half = plan(HALF_MARATHON_M);
    let five_k = plan(FIVE_K_M);
    let marathon = plan(MARATHON_M);

    assert_eq!(
        vec![TUE, THU, SUN],
        plan_generator::schedule(&half.spec).run_days
    );
    let expected = [
        (9, 6.6),
        (11, 6.6),
        (14, 10.0),
        (16, 10.0),
        (18, 10.0),
        (21, 13.3),
    ];
    for (day, miles) in expected {
        assert!(close(miles, miles_on(&half, day), 1e-9), "half day {day}");
    }
    assert!(close(10.0, miles_on(&five_k, 7), 0.1), "the strides run");
    for it in [2, 4] {
        assert!(close(6.6, miles_on(&five_k, it), 1e-9), "5K day {it}");
    }
    assert!(close(10.0, miles_on(&marathon, 21), 1e-9));
    for p in [&half, &five_k, &marathon] {
        post_race_checks::assert_recovery_plan(p);
        plan_fixtures::assert_intent_holds(p);
    }
    // The half's weeks 2 and 3 hold a run past 35% of their week: a Race plan's checks would flag one of them. (Its
    // suggestions would not show rule 2's card: as a Race plan, its recovery weeks also rise past the build-rise cap,
    // and rule 1's week card cuts the long run instead.)
    let as_race = GeneratedPlan {
        intent: PlanIntent {
            plan_type: PlanType::Race,
            ..half.intent.clone()
        },
        ..half.clone()
    };
    let r2: Vec<_> = rules_engine::plan_checks_generated(&as_race, plan_fixtures::today())
        .into_iter()
        .filter(|it| it.rule == Rule::R2)
        .collect();
    assert_eq!(1, r2.len());
    assert!(r2[0].finding.is_some());
    assert!(plan_fixtures::analyse(
        &half,
        half.intent.clone(),
        half.spec.race_date(),
        &[],
        &half.written()
    )
    .iter()
    .all(|it| it.rule_id != Rule::R2.id()));
}

#[test]
fn away_days_that_hold_no_recovery_run_take_nothing_from_the_runs_around_them_ac_29_49_123() {
    let method = daniels();
    let v_race = 40.0 * METERS_PER_MILE;
    let assert_unchanged = |request: &PlanRequest,
                            away: std::ops::RangeInclusive<NaiveDate>,
                            expected: Vec<(NaiveDate, f64)>| {
        let (plan, off) = plan_fixtures::plans(&PlanRequest {
            availability: plan_fixtures::away(
                std::slice::from_ref(&away),
                Availability::Unavailable,
                None,
            ),
            ..request.clone()
        });
        assert_eq!(
            off.workouts
                .iter()
                .map(|it| (it.date, it.description.clone()))
                .collect::<Vec<_>>(),
            plan.workouts
                .iter()
                .map(|it| (it.date, it.description.clone()))
                .collect::<Vec<_>>(),
            "{away:?}"
        );
        for (date, miles) in expected {
            assert!(
                close(miles, single_on(&plan, date).volume / METERS_PER_MILE, 1e-9),
                "{date}"
            );
        }
    };
    // A marathon on Sunday 7 Mar: Monday and Tuesday are its rest days, so week 1's Wed, Fri and Sun keep 6.6 mi.
    let marathon = post_race_request(&method, MARATHON_M);
    let start = plan_fixtures::start();
    assert_unchanged(
        &with_v_race(&marathon, Some(v_race)),
        start..=start + Duration::days(1),
        [2, 4, 6]
            .into_iter()
            .map(|it| (start + Duration::days(it), 6.6))
            .collect(),
    );
    // A 10K on Wednesday 3 Mar from Thursday: away Thursday 11 to Sunday 14, after recovery ends on Wednesday 10.
    let today = plan_fixtures::today();
    let ten_k = post_race_request_at(&method, TEN_K_M, today + Duration::days(1), 5, today);
    assert_unchanged(
        &with_v_race(&ten_k, Some(v_race)),
        start + Duration::days(3)..=start + Duration::days(6),
        [0, 1]
            .into_iter()
            .map(|it| (start + Duration::days(it), 6.0))
            .collect(),
    );
}

#[test]
fn a_run_limit_on_an_exact_multiple_of_the_unit_keeps_every_unit_so_a_half_share_of_40_mi_over_7_runs_is_2_point_8_mi_ac_124(
) {
    for unit in [VolumeUnit::DistanceM, VolumeUnit::TimeSec] {
        let whole = progression_rule::rounding_unit(unit, DistanceUnit::MI);
        for k in 1..=1000 {
            assert_eq!(
                k,
                volume_math::whole_units(k as f64 * whole, whole),
                "{unit:?} {k} units"
            );
        }
    }
    let request = post_race_runs(&daniels(), HALF_MARATHON_M, 7);
    let plan = generate(&with_v_race(&request, Some(40.0 * METERS_PER_MILE)));
    let cap = graded_return::cap_from_share(
        0.5,
        40.0 * METERS_PER_MILE,
        7,
        VolumeUnit::DistanceM,
        DistanceUnit::MI,
    ) as f64
        * progression_rule::rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI);

    assert!(close(2.8, cap / METERS_PER_MILE, 1e-9));
    // Days 6-12, Saturday 13 to Friday 19 Mar, at 0.50.
    for it in 5..=11 {
        assert!(close(
            cap,
            single_on(&plan, plan_fixtures::start() + Duration::days(it)).volume,
            1e-6
        ));
    }
}

#[test]
fn a_marathons_recovery_weeks_hold_3_3_4_4_and_5_runs_never_more_than_the_runs_per_week_ac_125() {
    for method in plan_fixtures::methods() {
        let counts = |runs: i32| -> Vec<usize> {
            let plan = generate(&post_race_runs(&method, MARATHON_M, runs));
            let PlanGoal::PostRace { race } = plan.spec.goal else {
                panic!("not a Post-race goal");
            };
            (1..=5)
                .map(|r| {
                    plan.workouts
                        .iter()
                        .filter(|it| {
                            let days = (it.date - race.race_date).num_days();
                            -((-days).div_euclid(7)) == r
                        })
                        .count()
                })
                .collect()
        };

        assert_eq!(vec![3, 3, 4, 4, 5], counts(7), "{:?}", method.id());
        // Three runs a week: week 1 loses a run day to the 2 rest days (Monday), the rest keep all 3.
        assert_eq!(vec![2, 3, 3, 3, 3], counts(3), "{:?}", method.id());
    }
}

#[test]
fn v_race_blocks_without_a_race_day_volume_until_the_user_types_one_which_the_plan_then_uses_ac_127(
) {
    let method = singles();
    let request = post_race_request(&method, TEN_K_M);
    let typed = 300.0 * SECONDS_PER_MINUTE as f64;
    let no_v_race = with_basis(&with_v_race(&request, None), |b| ProgressionBasis {
        current_volume: Some(typed),
        ..b.clone()
    });

    assert_eq!(
        PlanValidation::Blocked {
            message: plan_request_validator::NO_CURRENT_VOLUME_MESSAGE.to_string(),
        },
        plan_request_validator::validate(&no_v_race)
    );
    let typed_spec = ok_spec(&with_basis(&no_v_race, |b| ProgressionBasis {
        current_volume_edited: true,
        ..b.clone()
    }));
    assert_eq!(typed, typed_spec.current_volume);
    let PlanGoalInput::PostRace { race, .. } = request.goal else {
        panic!("not a Post-race goal");
    };
    let race_date = race.expect("a race").race_date;
    assert_eq!(
        PlanGoal::PostRace {
            race: RecoveryRace {
                race_date,
                race_distance_m: TEN_K_M,
            },
        },
        typed_spec.goal
    );
    let v_race_spec = ok_spec(&with_basis(&request, |b| ProgressionBasis {
        current_volume: Some(typed),
        current_volume_edited: true,
        ..b.clone()
    }));
    assert_eq!(
        plan_fixtures::athlete_volume(&method),
        v_race_spec.current_volume,
        "V_race wins over a typed volume"
    );
    assert!(!v_race_spec.basis.current_volume_edited);
}

#[test]
fn a_start_days_after_the_race_leaves_the_recovery_days_before_it_empty_and_ends_on_the_last_recovery_day_ac_128(
) {
    for method in plan_fixtures::methods() {
        let start = default_start() + Duration::days(3);
        let race = start - Duration::days(5);
        let plan = generate(&post_race_request_at(&method, FIFTEEN_K_M, start, 7, race));

        assert_eq!(start, plan.workouts.first().expect("a run").date);
        assert_eq!(
            race + Duration::days(14),
            plan.workouts.last().expect("a run").date
        );
        post_race_checks::assert_recovery_plan(&plan);
    }
}

#[test]
fn a_race_day_after_the_start_a_start_after_the_last_recovery_day_and_no_race_day_are_field_errors_ac_110(
) {
    let method = daniels();
    let start = default_start();
    let error = |field: &str, message: &str| {
        vec![ValidationError {
            field: field.to_string(),
            message: message.to_string(),
        }]
    };

    assert_eq!(
        error(
            plan_request_validator::FIELD_RACE_DAY,
            "The race day is after the start date."
        ),
        errors(&post_race_request_at(
            &method,
            FIVE_K_M,
            start,
            5,
            start + Duration::days(1)
        ))
    );
    assert_eq!(
        error(
            plan_request_validator::FIELD_START_DATE,
            "Recovery from this race is over"
        ),
        errors(&post_race_request_at(
            &method,
            FIVE_K_M,
            start,
            5,
            start - Duration::days(8)
        ))
    );
    assert_eq!(
        error(plan_request_validator::FIELD_RACE_DAY, "Choose a race day."),
        errors(&with_basis(
            &PlanRequest {
                goal: PlanGoalInput::PostRace {
                    race: None,
                    v_race: None,
                },
                ..post_race_request(&method, FIVE_K_M)
            },
            |b| ProgressionBasis {
                current_volume_edited: true,
                ..b.clone()
            }
        ))
    );
    // The last recovery day itself may start the plan, and the race day itself too.
    ok_spec(&post_race_on(&method, FIVE_K_M, start - Duration::days(7)));
    ok_spec(&post_race_on(&method, FIVE_K_M, start));
}

#[test]
fn a_post_race_plan_needs_no_ceiling_and_ignores_the_down_week_setting_ac_108_126() {
    let method = daniels();
    let request = PlanRequest {
        volume_ceiling: None,
        down_week_every: Some(9),
        ..post_race_request(&method, HALF_MARATHON_M)
    };
    let spec = ok_spec(&request);

    assert_eq!(None, spec.down_week_every);
    assert_eq!(None, spec.race_date());
    assert_eq!(spec.current_volume, spec.volume_ceiling);
}

#[test]
fn a_v_race_too_low_for_any_run_at_the_method_minimum_is_a_valid_empty_plan_the_verifier_passes() {
    let request = post_race_request(&daniels(), MARATHON_M);
    let plan = generate(&with_v_race(&request, Some(5.0 * METERS_PER_MILE)));
    let report = PlanVerifier::pre_write_generated(&plan, plan_fixtures::today());
    let status = |name: &str| {
        let checks: Vec<_> = report.checks.iter().filter(|it| it.name == name).collect();
        assert_eq!(1, checks.len(), "one {name} check");
        checks[0].status
    };

    assert!(plan.workouts.is_empty());
    assert_eq!(CheckStatus::Pass, status(CheckNames::WORKOUT_COUNT));
    assert_eq!(CheckStatus::Skipped, status(CheckNames::RACE_DATE));
    assert!(report.passed());
}
