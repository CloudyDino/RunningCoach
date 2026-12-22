//! Mirrors `BuildRiseCapTest.kt`: the weekly build-rise cap (DOMAIN "Weekly build-rise cap", user decision
//! 2026-12-14): no full week rises more than the lesser of a per-session step per weekly run and 30% of the full week
//! before it, as the generator builds a plan and as rule 1 judges one.
//!
//! Deviation: `before and after the cap…` builds its "before" plans under `ProgressionRule.riseCapping = false` only
//! to print them. `progression_rule::set_rise_capping` is a process-wide flag and cargo runs tests in parallel, so
//! turning it off here would let other tests' plans generate uncapped; the mirror skips the print-only "before"
//! plans and keeps every assertion, all of which are on the capped plans.

use chrono::{Duration, NaiveDate, Weekday};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::constants::{HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M};
use crate::hard_days::WorkoutKind;
use crate::plan_fixtures::{self, generate};
use crate::plan_generator::GeneratedPlan;
use crate::plan_grid::{self, Ceiling, Outcome};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_workout::PlanWorkout;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::rule::Rule;
use crate::rule_fixtures;
use crate::rules_engine;
use crate::suggestion::Suggestion;
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::workout_model::{step_labels, DistanceUnit, StepNode, VolumeUnit};

const MILE: f64 = METERS_PER_MILE;

// Half a rounding unit of slack, as a week's runs are whole units.
const TOLERANCE: f64 = 0.05 * MILE;

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn levels(plan: &GeneratedPlan) -> Vec<f64> {
    plan.intent.levels.as_ref().expect("levels").weeks.clone()
}

fn distinct(values: &[f64]) -> Vec<f64> {
    let mut out: Vec<f64> = Vec::new();
    for &v in values {
        if !out.contains(&v) {
            out.push(v);
        }
    }
    out
}

/// Full week `index`'s volume as the cap reads it: a down week as the week it replaced.
fn cap_volume(plan: &GeneratedPlan, index: i32) -> f64 {
    plan.intent
        .replaced_volumes
        .get(&index)
        .copied()
        .filter(|_| plan.weeks[index as usize].down_week)
        .unwrap_or(plan.weeks[index as usize].volume)
}

/// Each full week after full week 1 of `plan`, to its peak, at most 30% over the full week before it.
fn assert_rises_capped(plan: &GeneratedPlan) {
    let spec = &plan.spec;
    for full_week in 2..=spec.build_weeks() {
        let index = spec.week_index(full_week);
        let cap = progression_rule::rise_cap(cap_volume(plan, index - 1));
        assert!(
            cap_volume(plan, index) <= cap + TOLERANCE,
            "full week {full_week} {} over {cap}",
            cap_volume(plan, index)
        );
    }
}

/// Each week's volume, in the plan's unit per `unit`.
fn weeks(plan: &GeneratedPlan, unit: f64) -> String {
    plan.weeks
        .iter()
        .map(|it| {
            format!(
                "{:.1}{}",
                it.volume / unit,
                if it.down_week { "↓" } else { "" }
            )
        })
        .collect::<Vec<_>>()
        .join(", ")
}

fn ten_k_at_6_mi() -> PlanRequest {
    plan_fixtures::request_at_miles(&daniels(), 6, 12, 7, TEN_K_M, Weekday::Mon)
}

/// Rule 1's week cards in `plan`'s analysis that are about week `index`'s runs only.
fn card(p: &GeneratedPlan, index: i32) -> Option<Suggestion> {
    let dates: Vec<NaiveDate> = p
        .workouts
        .iter()
        .filter(|w| w.week_index == index)
        .map(|w| w.date)
        .collect();
    let cards: Vec<Suggestion> = analyse(p, &p.written())
        .into_iter()
        .filter(|it| it.rule_id == Rule::R1.id() && !it.week_edits.is_empty())
        .filter(|s| s.week_edits.iter().all(|it| dates.contains(&it.date)))
        .collect();
    // Kotlin's `singleOrNull`: null for none or more than one.
    (cards.len() == 1).then(|| cards[0].clone())
}

fn analyse(p: &GeneratedPlan, written: &[PlanWorkout]) -> Vec<Suggestion> {
    plan_fixtures::analyse(p, p.intent.clone(), p.spec.race_date(), &[], written)
}

fn without(plan: &GeneratedPlan, keep: impl Fn(&PlannedWorkout) -> bool) -> GeneratedPlan {
    GeneratedPlan {
        workouts: plan.workouts.iter().filter(|w| keep(w)).cloned().collect(),
        ..plan.clone()
    }
}

#[test]
fn six_mi_a_week_over_7_runs_rises_to_7_8_mi_not_13_and_holds_each_level() {
    let plan = generate(&ten_k_at_6_mi());

    let levels: Vec<f64> = levels(&plan).iter().map(|it| it / MILE).collect();
    assert_eq!(
        vec![6.0, 7.8],
        distinct(&levels)
            .iter()
            .take(2)
            .map(|it| (it * 100.0) as i32 as f64 / 100.0)
            .collect::<Vec<_>>(),
        "{levels:?}"
    );
    // Kotlin's `groupingBy { it }.eachCount().values.first()`: the count of the first level.
    let first_count = levels.iter().filter(|&&it| it == levels[0]).count() as i32;
    assert!(
        first_count >= progression_rule::SHORT_BUILD_HOLD_WEEKS,
        "{levels:?}"
    );
    assert_rises_capped(&plan);
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn a_singles_hour_a_week_over_6_runs_rises_18_minutes_not_six_steps() {
    let method = TrainingMethod::Singles(SinglesMethod::default());
    let request = super::non_race_plan_test::Req {
        weeks: 16,
        runs_per_week: 6,
        current_volume: Some(3600.0),
        ceiling: None,
        ..super::non_race_plan_test::Req::new(&method)
    }
    .build();
    let plan = plan_fixtures::plan_at(&request, plan_fixtures::GENEROUS_CEILING);

    let levels = levels(&plan);
    assert_eq!(
        vec![3600.0, 4680.0],
        distinct(&levels).into_iter().take(2).collect::<Vec<_>>(),
        "{levels:?}"
    );
    assert_rises_capped(&plan);
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn a_week_back_from_a_down_week_rises_from_the_week_the_down_week_replaced_so_it_is_not_held_back()
{
    let request = PlanRequest {
        down_week_every: Some(3),
        ..plan_fixtures::request_at_miles(&daniels(), 10, 18, 6, HALF_MARATHON_M, Weekday::Mon)
    };
    let plan = generate(&request);
    let downs: Vec<i32> = plan
        .weeks
        .iter()
        .filter(|it| it.down_week)
        .map(|it| it.index)
        .collect();

    assert!(!downs.is_empty(), "{}", weeks(&plan, MILE));
    let down = downs[0] as usize;
    // Each level rises 30% of the one before, under the 6 runs' 6 mi.
    let levels = levels(&plan);
    assert!(
        (13.0 - distinct(&levels)[1] / MILE).abs() <= 1e-9,
        "{levels:?}"
    );
    assert_rises_capped(&plan);
    // The week after the first down week rises from it by more than 30%, back to the level the down week paused.
    assert!(
        plan.weeks[down + 1].volume > progression_rule::rise_cap(plan.weeks[down].volume),
        "{}",
        weeks(&plan, MILE)
    );
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn rule_1_flags_a_hand_edited_week_that_rises_40_percent_and_its_card_cuts_it_back_within_the_cap()
{
    let plan = generate(&ten_k_at_6_mi());
    let spec = &plan.spec;
    let levels = levels(&plan);
    let first_rise = levels
        .iter()
        .position(|&it| it > levels[0])
        .map_or(-1, |i| i as i32);
    let rise = spec.week_index(first_rise + 1);
    let easy = |p: &GeneratedPlan, index: i32| -> PlannedWorkout {
        p.workouts
            .iter()
            .find(|it| it.week_index == index && it.kind == WorkoutKind::Easy)
            .expect("an easy run")
            .clone()
    };
    // The week of the first rise, from 6 mi, made 40% larger: within the 13 mi a rise of seven steps would allow.
    let run = easy(&plan, rise);
    let edited = plan_fixtures::with_run(
        &plan,
        run.date,
        run.volume + 1.4 * plan.week_volume(rise - 1) - plan.week_volume(rise),
    );

    let cut = card(&edited, rise).unwrap_or_else(|| panic!("no rule 1 card for week {rise}"));
    assert!(
        cut.reason.contains("30% over the week before it"),
        "{}",
        cut.reason
    );
    let cap = progression_rule::rise_cap(edited.week_volume(rise - 1));
    let cuts: f64 = cut.week_edits.iter().map(|it| it.cut).sum();
    assert!(
        edited.week_volume(rise) - cuts <= cap + TOLERANCE,
        "{:?}",
        cut.week_edits
    );

    // A week the level allows rises past 30% too once the week before it is cut by hand: rule 1 reads the weeks as
    // run.
    let hold = rise + 1;
    let skipped: Vec<PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|it| it.week_index == rise && it.kind == WorkoutKind::Easy)
        .take(3)
        .cloned()
        .collect();
    let cut_before = without(&plan, |w| !skipped.contains(w));
    let slack = progression_rule::rounding_tolerance(VolumeUnit::DistanceM);
    assert!(
        cut_before.week_volume(hold)
            > progression_rule::rise_cap(cut_before.week_volume(rise)) + slack
    );
    assert!(
        cut_before.week_volume(hold) <= levels[(hold - spec.lead_in_weeks()) as usize] + slack,
        "the level allows it"
    );
    assert!(
        card(&cut_before, hold).is_some(),
        "no rule 1 card for week {hold}: {}",
        weeks(&cut_before, MILE)
    );
}

/// A 6 mi, 7-run 10K plan, the week of its first rise, and the dates of the week after it, whose rule 1 week cards
/// `hold_cards` keeps.
fn rise_and_hold() -> (GeneratedPlan, i32, Vec<NaiveDate>) {
    let plan = generate(&ten_k_at_6_mi());
    let levels = levels(&plan);
    let first_rise = levels
        .iter()
        .position(|&it| it > levels[0])
        .map_or(-1, |i| i as i32);
    let rise = plan.spec.week_index(first_rise + 1);
    let dates = plan
        .workouts
        .iter()
        .filter(|it| it.week_index == rise + 1)
        .map(|it| it.date)
        .collect();
    (plan, rise, dates)
}

fn hold_cards(cards: Vec<Suggestion>, dates: &[NaiveDate]) -> Vec<String> {
    cards
        .into_iter()
        .filter(|s| {
            s.rule_id == Rule::R1.id()
                && !s.week_edits.is_empty()
                && s.week_edits.iter().all(|it| dates.contains(&it.date))
        })
        .map(|it| it.reason)
        .collect()
}

#[test]
fn an_empty_week_sets_no_build_rise_cap_so_the_week_after_it_is_not_cut() {
    let (plan, rise, dates) = rise_and_hold();
    // Every run of the week deleted, as in intervals.icu: a cap from it would be 0 and cut the next week whole.
    let gap = without(&plan, |w| w.week_index != rise);

    assert_eq!(
        Vec::<String>::new(),
        hold_cards(analyse(&gap, &gap.written()), &dates)
    );
}

#[test]
fn a_week_holding_an_unreadable_run_sets_no_build_rise_cap_so_the_week_after_it_is_not_cut() {
    let (plan, rise, dates) = rise_and_hold();
    // Three of the week's runs unreadable, so it reads as the 3-run cut that a hand edit is flagged after.
    let unread: Vec<i32> = plan
        .workouts
        .iter()
        .filter(|it| it.week_index == rise && it.kind == WorkoutKind::Easy)
        .take(3)
        .map(|it| it.day)
        .collect();
    let written: Vec<PlanWorkout> = plan
        .written()
        .into_iter()
        .map(|it| {
            if unread.contains(&it.day) {
                PlanWorkout { doc: None, ..it }
            } else {
                it
            }
        })
        .collect();

    assert_eq!(
        Vec::<String>::new(),
        hold_cards(analyse(&plan, &written), &dates)
    );
}

/// Weeks of five even easy runs each, Monday to Friday from `rule_fixtures::start`, `miles` a week.
fn even_weeks(miles: &[f64]) -> AnalysedPlan {
    let workouts: Vec<PlanWorkout> = miles
        .iter()
        .enumerate()
        .flat_map(|(w, &total)| {
            (0..5).map(move |d| {
                let id = 10 * w as i64 + d as i64;
                rule_fixtures::workout(
                    id,
                    7 * w as i32 + d,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        total / 5.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {id}"),
                )
            })
        })
        .collect();
    rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
}

/// Rule 1's suggestions on `input`'s plan.
fn rule1_cards(input: &AnalysisInput) -> Vec<Suggestion> {
    rules_engine::analyse(input)
        .into_iter()
        .filter(|it| it.rule_id == Rule::R1.id())
        .collect()
}

fn reasons(cards: &[Suggestion]) -> Vec<String> {
    cards.iter().map(|it| it.reason.clone()).collect()
}

#[test]
fn an_external_plans_cutback_week_is_read_as_a_down_week_so_the_week_back_is_held_to_its_level_not_30_percent_of_the_cutback(
) {
    // 10, 7, 10 mi with no down week recorded: from the 10 mi level, the week back is no rise at all, though it is
    // over 30% more than the 7 mi cutback.
    let walked = |plan: AnalysedPlan| AnalysisInput {
        athlete_basis: ProgressionBasis {
            current_volume: Some(10.0 * MILE),
            ..Default::default()
        },
        runs_per_week: 5,
        ..rule_fixtures::input(Some(plan), rule_fixtures::start())
    };

    assert_eq!(
        Vec::<String>::new(),
        reasons(&rule1_cards(&walked(even_weeks(&[10.0, 7.0, 10.0]))))
    );
    // A rise past 30% of the level is still held to it: 13 mi, under the five runs' 5 mi.
    let steep = rule1_cards(&walked(even_weeks(&[10.0, 10.0, 10.0, 10.0, 14.0])));
    assert_eq!(1, steep.len(), "{:?}", reasons(&steep));
    assert!(
        steep[0]
            .reason
            .contains("over the 13.0 mi the progression rule allows"),
        "{}",
        steep[0].reason
    );
}

#[test]
fn a_calendar_week_the_schedule_only_partly_covers_sets_no_build_rise_cap_for_the_week_after_it() {
    // Today is Thursday: the 15 mi left this week is not a week the checks judge, so next week's normal 40 mi is not
    // held to 1.3 times it.
    let thursday = rule_fixtures::start() + Duration::days(3);
    let run = |id: i64, day: i32, miles: f64| {
        rule_fixtures::workout(
            id,
            day,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                miles,
                step_labels::EASY,
            ))],
            &format!("Run {id}"),
        )
    };
    let workouts: Vec<PlanWorkout> = (3..6)
        .map(|d| run(d as i64, d, 5.0))
        .chain((0..5).map(|d| run(10 + d as i64, 7 + d, 8.0)))
        .collect();
    let plan = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);
    let input = AnalysisInput {
        athlete_basis: ProgressionBasis {
            current_volume: Some(40.0 * MILE),
            ..Default::default()
        },
        runs_per_week: 5,
        judged_weeks: Some([1].into()),
        ..rule_fixtures::input(Some(plan), thursday)
    };

    assert_eq!(Vec::<String>::new(), reasons(&rule1_cards(&input)));
}

#[test]
fn a_week_the_spike_guard_held_is_still_held_to_its_rise_by_rule_1_though_left_out_of_rule_5s_peak()
{
    let method = daniels();
    let volume = 15.0 * MILE;
    let request = super::non_race_plan_test::Req {
        weeks: 12,
        runs_per_week: 4,
        race_distance_m: MARATHON_M,
        current_volume: Some(volume),
        ceiling: Some(volume * 3.0),
        ..super::non_race_plan_test::Req::new(&method)
    }
    .build();
    let PlanValidation::Ok { spec } = plan_request_validator::validate(&request) else {
        panic!("not Ok");
    };
    let last =
        spec.folder_start() + Duration::weeks(spec.peak_week_index() as i64) - Duration::days(15);
    let plan = generate(&PlanRequest {
        availability: plan_fixtures::away(
            &[last - Duration::days(20)..=last],
            crate::availability::Availability::Unavailable,
            None,
        ),
        ..request.clone()
    });
    let held = *plan
        .intent
        .guard_held_weeks
        .first()
        .expect("a guard-held week");
    let level = levels(&plan)[(held - plan.spec.lead_in_weeks()) as usize];
    // The held week's long run lengthened by hand, the week 3 mi over its level, within the ceiling.
    let longs: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|it| it.week_index == held && it.kind == WorkoutKind::Long)
        .collect();
    assert_eq!(1, longs.len());
    let long = longs[0];
    let edited = plan_fixtures::with_run(
        &plan,
        long.date,
        long.volume + level + 3.0 * MILE - plan.week_volume(held),
    );

    let cards: Vec<Suggestion> = analyse(&edited, &edited.written())
        .into_iter()
        .filter(|it| it.rule_id == Rule::R1.id() && !it.week_edits.is_empty())
        .collect();
    assert!(
        cards
            .iter()
            .any(|card| card.week_edits.iter().any(|it| it.date == long.date)),
        "no rule 1 card for held week {held}"
    );
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn before_and_after_the_cap_for_the_users_half_a_6_mi_beginner_and_a_40_mi_runner() {
    let cases = [
        ("user's half", case(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8)),
        (
            "6 mi beginner, 7 runs",
            case(TEN_K_M, 7, 12, 6.0, 2.0, 33.8),
        ),
        ("40 mi runner", case(MARATHON_M, 5, 18, 40.0, 13.0, 45.0)),
    ];
    for (name, case) in cases {
        let Outcome::Plan { plan: with, .. } = plan_grid::outcome(&case) else {
            panic!("{name}: not a plan");
        };
        // Not mirrored: the uncapped "before" plan, printed only (see the module docs).
        println!(
            "{name}, weekly volume in mi:\n  after  {}",
            weeks(&with, MILE)
        );
        assert_rises_capped(&with);
        plan_fixtures::assert_intent_holds(&with);
    }
}

fn case(
    distance_m: f64,
    runs: i32,
    weeks: i32,
    miles: f64,
    longest_miles: f64,
    vdot: f64,
) -> plan_grid::Case {
    plan_grid::Case {
        method: daniels(),
        distance_m,
        runs,
        weeks,
        miles,
        ceiling: Ceiling::Blank,
        vdot,
        unit: DistanceUnit::MI,
        down_weeks: false,
        past_peak: false,
        longest_miles: Some(longest_miles),
    }
}
