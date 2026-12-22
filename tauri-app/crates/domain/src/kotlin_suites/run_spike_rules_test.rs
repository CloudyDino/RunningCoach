//! Mirrors `RunSpikeRulesTest.kt`: rule 9's run-spike cards, as the rules engine raises them and the verifier
//! reads them.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::calendar_math::monday_on_or_before;
use crate::constants::METERS_PER_MILE;
use crate::plan_intent::PlanIntent;
use crate::plan_type::PlanType;
use crate::plan_verifier::{PlanVerifier, VerificationInput, VerificationScope};
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::ProgressionBasis;
use crate::rule::Rule;
use crate::rule_fixtures::{d_bands, easy_mi, input, long_mi, plan, session, start, t_rep};
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_spike_guard::{self, RunVolume};
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::verification_report::{CheckNames, CheckStatus};
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, RepeatBlock, StepIntensity, StepNode,
};

fn prior_date() -> NaiveDate {
    start() - Duration::days(1)
}

fn five_mile_history() -> Vec<RunVolume> {
    vec![RunVolume {
        date: prior_date(),
        volume: 5.0 * METERS_PER_MILE,
    }]
}

/// Kotlin's `RuleFixtures.workout` with its default name, `Run $id`.
fn workout(id: i64, day: i32, steps: Vec<StepNode>) -> PlanWorkout {
    crate::rule_fixtures::workout(id, day, steps, &format!("Run {id}"))
}

fn easy(miles: f64) -> Vec<StepNode> {
    vec![StepNode::Leaf(easy_mi(miles, step_labels::EASY))]
}

fn long(miles: f64) -> Vec<StepNode> {
    vec![StepNode::Leaf(long_mi(miles))]
}

/// Kotlin's `RuleFixtures.plan(workouts)`: Daniels, no race date.
fn daniels_plan(workouts: Vec<PlanWorkout>) -> AnalysedPlan {
    plan(&workouts, crate::rule_fixtures::danjels(), None)
}

/// Four 4 mi easy runs and an 8 mi long run on Sunday.
fn spiking_week() -> Vec<PlanWorkout> {
    vec![
        workout(1, 0, easy(4.0)),
        workout(2, 2, easy(4.0)),
        workout(3, 4, easy(4.0)),
        workout(4, 5, easy(4.0)),
        workout(5, 6, long(8.0)),
    ]
}

fn basis(current_volume_mi: f64) -> ProgressionBasis {
    ProgressionBasis {
        current_volume: Some(current_volume_mi * METERS_PER_MILE),
        recent_longest_run: Some(5.0 * METERS_PER_MILE),
        recent_runs: five_mile_history(),
        ..Default::default()
    }
}

fn with_basis(plan: &AnalysedPlan, basis: ProgressionBasis, runs_per_week: i32) -> AnalysisInput {
    AnalysisInput {
        athlete_basis: basis,
        runs_per_week,
        ..input(Some(plan.clone()), start())
    }
}

fn rule(n: i32) -> String {
    RuleIds::rule(n)
}

fn count(suggestions: &[Suggestion], n: i32) -> usize {
    suggestions
        .iter()
        .filter(|it| it.rule_id == rule(n))
        .count()
}

fn single(suggestions: Vec<Suggestion>, keep: impl Fn(&Suggestion) -> bool) -> Suggestion {
    let found: Vec<Suggestion> = suggestions.into_iter().filter(|it| keep(it)).collect();
    assert_eq!(
        1,
        found.len(),
        "{:?}",
        found.iter().map(|it| &it.reason).collect::<Vec<_>>()
    );
    found.into_iter().next().unwrap()
}

/// `plan` with each workout `card` edits rewritten to its `after` steps.
fn accepted(plan: &AnalysedPlan, card: &Suggestion) -> AnalysedPlan {
    daniels_plan(
        plan.workouts
            .iter()
            .map(|run| {
                let edits: Vec<_> = card
                    .week_edits
                    .iter()
                    .filter(|it| it.workout_id == run.workout.id)
                    .collect();
                match edits.as_slice() {
                    [edit] => workout(
                        run.workout.id,
                        run.workout.day,
                        edit.after.steps.clone().expect("after steps"),
                    ),
                    _ => run.workout.clone(),
                }
            })
            .collect(),
    )
}

fn verification_input(plan: &AnalysedPlan, race_date: Option<NaiveDate>) -> VerificationInput {
    VerificationInput {
        folder: plan.folder.clone(),
        workouts: plan.workouts.iter().map(|it| it.workout.clone()).collect(),
        expected_workout_count: plan.workouts.len() as i32,
        method: Some(plan.method.clone()),
        applied_plan: None,
        requested_start_date: plan.requested_start_date,
        race_date,
        future_events: None,
        today: start(),
        scope: VerificationScope::AfterCreate,
        bands: None,
        external: false,
        intent: PlanIntent::NONE,
        moved_workout_ids: BTreeSet::new(),
        moved_events: BTreeMap::new(),
        accepted_deviations: Vec::new(),
        distance_unit: DistanceUnit::MI,
        walks_counted: false,
        deleted_workout_ids: BTreeSet::new(),
        run_history: five_mile_history(),
    }
}

#[test]
fn accept_trims_a_spike_and_redistributes_its_excess_to_an_easy_run_within_limits() {
    let plan = daniels_plan(spiking_week());
    let input = with_basis(&plan, basis(100.0), 5);

    let suggestions = rules_engine::analyse(&input);
    let card = single(suggestions.clone(), |it| it.rule_id == rule(9));

    assert_eq!(Some(SuggestionAction::TrimWeek), card.action);
    assert!(card.writable);
    assert_eq!(1, count(&suggestions, 9));
    assert_eq!(0, count(&suggestions, 1), "no duplicate per-run card");
    assert_eq!(
        BTreeSet::from([1, 5]),
        card.week_edits
            .iter()
            .map(|it| it.workout_id)
            .collect::<BTreeSet<_>>()
    );
    let long = card
        .week_edits
        .iter()
        .find(|it| it.workout_id == 5)
        .unwrap();
    let easy = card
        .week_edits
        .iter()
        .find(|it| it.workout_id == 1)
        .unwrap();
    assert!((6.0 * METERS_PER_MILE - long.volume_after).abs() <= 0.11 * METERS_PER_MILE);
    assert!(
        easy.cut < 0.0,
        "easy run should receive the long-run excess"
    );
    assert!(easy.volume_after > 4.0 * METERS_PER_MILE);
    let cuts: f64 = card.week_edits.iter().map(|it| it.cut).sum();
    assert!(cuts.abs() <= 0.11 * METERS_PER_MILE);
    // Accepted, every run of the week keeps the guard and none passes the trimmed long run.
    let after: Vec<RunVolume> = plan
        .workouts
        .iter()
        .map(|run| RunVolume {
            date: run.date,
            volume: card
                .week_edits
                .iter()
                .find(|it| it.workout_id == run.workout.id)
                .map_or(run.volume, |it| it.volume_after),
        })
        .collect();
    assert!(
        run_spike_guard::keeps(&after, &five_mile_history()),
        "{after:?}"
    );
    assert!(
        after.iter().all(|it| it.volume <= long.volume_after + 1e-6),
        "{after:?}"
    );
}

#[test]
fn a_rule_1_week_card_changing_the_spiking_run_stands_in_for_the_rule_9_card_until_dismissed() {
    let plan = daniels_plan(spiking_week());
    // 24 mi against a 10 mi current volume: rule 1's week card cuts the week, the 8 mi long run among it.
    let input = with_basis(&plan, basis(10.0), 5);

    let suggestions = rules_engine::analyse(&input);
    let week_card = single(suggestions.clone(), |it| {
        it.rule_id == rule(1) && !it.week_edits.is_empty()
    });

    assert!(
        week_card.week_edits.iter().any(|it| it.workout_id == 5),
        "{:?}",
        week_card.week_edits
    );
    assert_eq!(
        0,
        count(&suggestions, 9),
        "no second card changes the same runs"
    );
    let dismissed = rules_engine::analyse(&AnalysisInput {
        rejected_fingerprints: BTreeSet::from([week_card.fingerprint.clone()]),
        ..input
    });
    assert_eq!(
        Some(SuggestionAction::TrimWeek),
        single(dismissed, |it| it.rule_id == rule(9)).action
    );
}

#[test]
fn an_easy_run_with_strides_takes_the_excess_measured_with_its_strides_so_the_week_keeps_its_volume(
) {
    let bands = d_bands();
    let strides = StepNode::Repeat(RepeatBlock {
        reps: 6,
        steps: vec![
            LeafStep::new(
                Some(step_labels::STRIDES),
                Some(20),
                None,
                None,
                bands.r,
                StepIntensity::Active,
            ),
            LeafStep::new(
                Some(step_labels::WALK_BACK),
                Some(60),
                None,
                None,
                Some(bands.rest),
                StepIntensity::Rest,
            ),
        ],
    });
    let mut first = easy(4.0);
    first.push(strides);
    let mut workouts = spiking_week();
    workouts[0] = workout(1, 0, first);
    let plan = daniels_plan(workouts);
    let input = with_basis(&plan, basis(100.0), 5);

    let card = single(rules_engine::analyse(&input), |it| it.rule_id == rule(9));
    // Accepted as written: each edited workout's steps, read back as the analysis reads them.
    let written = accepted(&plan, &card);

    assert!(
        card.week_edits
            .iter()
            .any(|it| it.workout_id == 1 && it.cut < 0.0),
        "{:?}",
        card.week_edits
    );
    let total = |p: &AnalysedPlan| p.workouts.iter().map(|it| it.volume).sum::<f64>();
    assert!((total(&plan) - total(&written)).abs() <= 0.11 * METERS_PER_MILE);
    for edit in &card.week_edits {
        let run = written
            .workouts
            .iter()
            .find(|it| it.workout.id == edit.workout_id)
            .unwrap();
        assert!((edit.volume_after - run.volume).abs() <= 1e-6, "{edit:?}");
    }
    let runs: Vec<RunVolume> = written
        .workouts
        .iter()
        .map(|it| RunVolume {
            date: it.date,
            volume: it.volume,
        })
        .collect();
    assert!(run_spike_guard::keeps(&runs, &five_mile_history()));
}

#[test]
fn an_accepted_spike_card_leaves_its_week_within_the_guard_and_raises_no_card_in_a_later_week() {
    // Mon's 8 mi easy run is over 1.3 times the 5 mi run before the plan; trimmed to 6.5 mi, it sets Fri's limit at
    // 8.45 mi, so Fri's 11 mi long run is cut to that, not to the 10.4 mi the untrimmed 8 mi would allow.
    let plan = daniels_plan(vec![
        workout(1, 0, easy(8.0)),
        workout(2, 2, easy(4.0)),
        workout(3, 4, long(11.0)),
        workout(4, 5, easy(4.0)),
        workout(5, 6, easy(4.0)),
        workout(6, 7, easy(4.0)),
        workout(7, 9, easy(4.0)),
        workout(8, 11, long(10.0)),
        workout(9, 12, easy(4.0)),
        workout(10, 13, easy(4.0)),
    ]);
    let input = with_basis(&plan, basis(100.0), 5);
    let cards = |p: &AnalysedPlan| -> Vec<Suggestion> {
        rules_engine::analyse(&AnalysisInput {
            plan: Some(p.clone()),
            ..input.clone()
        })
        .into_iter()
        .filter(|it| it.rule_id == rule(9))
        .collect()
    };
    let week = |s: &Suggestion| -> Option<NaiveDate> {
        s.week_edits
            .first()
            .map(|it| it.date)
            .or(s.target_date)
            .map(monday_on_or_before)
    };
    let card = single(cards(&plan), |it| {
        it.week_edits.iter().any(|edit| edit.workout_id == 1)
    });
    let trimmed = card
        .week_edits
        .iter()
        .find(|it| it.workout_id == 3)
        .unwrap();
    assert!(
        trimmed.volume_after <= 8.45 * METERS_PER_MILE + 1e-6,
        "{:?}",
        card.week_edits
    );

    let accepted = accepted(&plan, &card);

    let week0: Vec<RunVolume> = accepted
        .week(0)
        .iter()
        .map(|it| RunVolume {
            date: it.date,
            volume: it.volume,
        })
        .collect();
    assert_eq!(
        None,
        run_spike_guard::first_over(&week0, &five_mile_history())
    );
    // Kotlin's `it !== card`: every card but the accepted one, by identity; the cards differ in fingerprint.
    let later_before: BTreeSet<Option<NaiveDate>> = cards(&plan)
        .iter()
        .filter(|it| it.fingerprint != card.fingerprint)
        .map(week)
        .collect();
    let later_after: BTreeSet<Option<NaiveDate>> = cards(&accepted).iter().map(week).collect();
    assert!(
        later_after.is_subset(&later_before),
        "before {later_before:?}, after {later_after:?}"
    );
}

#[test]
fn a_spike_card_whose_trimmed_run_cant_be_rewritten_has_no_accept_so_it_never_writes_the_additions_alone(
) {
    // The long run's blank description can't be rewritten exactly; the easy runs taking its cut could be.
    let mut workouts = spiking_week();
    workouts[4] = PlanWorkout {
        description: Some("  ".to_string()),
        ..workouts[4].clone()
    };
    let plan = daniels_plan(workouts);
    let input = with_basis(&plan, basis(100.0), 5);

    let card = single(rules_engine::analyse(&input), |it| it.rule_id == rule(9));

    assert!(
        !card
            .week_edits
            .iter()
            .find(|it| it.workout_id == 5)
            .unwrap()
            .writable
    );
    assert!(
        card.week_edits
            .iter()
            .any(|it| it.workout_id != 5 && it.writable),
        "{:?}",
        card.week_edits
    );
    assert!(!card.writable);
    assert!(
        card.notes
            .iter()
            .any(|it| it.contains("make every change in the table yourself")),
        "{:?}",
        card.notes
    );
    assert!(
        !card
            .notes
            .iter()
            .any(|it| it.contains("short of the full cut")),
        "{:?}",
        card.notes
    );
}

#[test]
fn a_post_race_plans_run_over_the_guard_gets_a_rule_9_card_and_fails_its_checks_row_as_the_verifier_fails_it(
) {
    let plan = daniels_plan(vec![
        workout(1, 0, easy(4.0)),
        workout(2, 2, easy(4.0)),
        workout(3, 4, easy(4.0)),
        workout(4, 6, long(8.0)),
    ]);
    let post_race = PlanIntent {
        plan_type: PlanType::PostRace,
        ..PlanIntent::NONE
    };
    let basis = basis(100.0);
    let input = AnalysisInput {
        athlete_basis: basis.clone(),
        plan_basis: Some(basis.clone()),
        plan_intent: post_race.clone(),
        runs_per_week: 4,
        ..input(Some(plan.clone()), start())
    };

    assert_eq!(1, count(&rules_engine::analyse(&input), 9));
    let rows: Vec<_> =
        rules_engine::plan_checks(&plan, input.today, 4, None, None, &basis, &post_race)
            .into_iter()
            .filter(|it| it.rule == Rule::R9)
            .collect();
    assert_eq!(1, rows.len());
    assert!(rows[0].finding.is_some());
    assert!(PlanVerifier::pre_write_analysed(
        &plan,
        None,
        &post_race,
        input.today,
        &five_mile_history()
    )
    .failing()
    .iter()
    .any(|it| it.name == CheckNames::RUN_SPIKES));
}

#[test]
fn a_run_only_advised_on_is_judged_as_written_so_a_later_run_within_its_limit_gets_no_card() {
    // Monday's 8 mi is over 1.3 times the 5 mi run before the plan, but no easy run that week can take its cut: advice
    // only (Wednesday's session takes none). As written it sets next Tuesday's limit at 10.4 mi, so the 10 mi long
    // run is within it, as the verifier reads it; judged as if Monday were cut to 6.5 mi, it would be over 8.45 mi.
    let plan = daniels_plan(vec![
        workout(1, 0, easy(8.0)),
        workout(5, 2, session(4, t_rep(1.0))),
        workout(2, 8, long(10.0)),
        workout(3, 10, easy(4.0)),
        workout(4, 12, easy(4.0)),
    ]);
    let input = with_basis(&plan, basis(100.0), 3);

    let spikes: Vec<Suggestion> = rules_engine::analyse(&input)
        .into_iter()
        .filter(|it| it.rule_id == rule(9))
        .collect();

    let advice = single(spikes, |_| true);
    assert!(advice.reason.starts_with("Run 1 on"), "{}", advice.reason);
    assert!(!advice.writable);
    let verified = PlanVerifier::pre_write_analysed(
        &plan,
        None,
        &PlanIntent::NONE,
        input.today,
        &five_mile_history(),
    );
    let rows: Vec<_> = verified
        .checks
        .iter()
        .filter(|it| it.name == CheckNames::RUN_SPIKES)
        .collect();
    assert_eq!(1, rows.len());
    assert!(!rows[0].detail.contains("Run 2"));
}

#[test]
fn quality_session_spike_is_advisory_and_has_no_accept_action() {
    let plan = daniels_plan(vec![workout(1, 0, session(1, t_rep(2.0)))]);
    let input = AnalysisInput {
        athlete_basis: ProgressionBasis {
            recent_runs: vec![RunVolume {
                date: prior_date(),
                volume: 2.0 * METERS_PER_MILE,
            }],
            ..Default::default()
        },
        ..input(Some(plan), start())
    };

    let spike = single(rules_engine::analyse(&input), |it| it.rule_id == rule(9));

    assert!(!spike.writable);
    assert_eq!(None, spike.action);
    assert!(spike
        .reason
        .contains("Quality sessions and races are advisory only"));
}

#[test]
fn a_spike_with_no_receiving_easy_run_is_advisory_without_accept() {
    let plan = daniels_plan(vec![workout(1, 2, long(8.0))]);
    let input = AnalysisInput {
        athlete_basis: ProgressionBasis {
            recent_runs: five_mile_history(),
            ..Default::default()
        },
        ..input(Some(plan), start())
    };

    let spike = single(rules_engine::analyse(&input), |it| it.rule_id == rule(9));

    assert!(!spike.writable);
    assert_eq!(None, spike.action);
    assert!(spike.reason.contains("No other easy run"));
}

#[test]
fn loose_calendar_spikes_use_the_existing_writable_week_card_action() {
    let plan = daniels_plan(spiking_week());
    let input = AnalysisInput {
        athlete_basis: ProgressionBasis {
            recent_runs: five_mile_history(),
            ..Default::default()
        },
        runs_per_week: 5,
        ..input(Some(plan), start())
    };

    let card = single(rules_engine::analyse_calendar(&input, false), |it| {
        it.rule_id == rule(9)
    });

    assert!(card.calendar_workout);
    assert_eq!(Some(SuggestionAction::TrimWeek), card.action);
    assert!(card.writable);
    assert!(card.week_edits.iter().any(|it| it.cut < 0.0));
}

#[test]
fn race_spike_is_advisory_and_plan_verifier_reports_it_as_information() {
    let race_date = start() + Duration::days(2);
    let race = crate::rule_fixtures::workout(
        1,
        2,
        vec![StepNode::Leaf(LeafStep::new(
            Some(step_labels::RACE),
            None,
            Some(8.0 * METERS_PER_MILE),
            Some(DistanceUnit::MI),
            d_bands().t,
            StepIntensity::Interval,
        ))],
        "Race 8 mi",
    );
    let plan = plan(&[race], crate::rule_fixtures::danjels(), Some(race_date));
    let input = AnalysisInput {
        athlete_basis: ProgressionBasis {
            recent_runs: five_mile_history(),
            ..Default::default()
        },
        ..input(Some(plan.clone()), start())
    };

    let spike = single(rules_engine::analyse(&input), |it| it.rule_id == rule(9));
    let report = PlanVerifier::verify(&verification_input(&plan, Some(race_date)));

    assert!(!spike.writable);
    assert_eq!(None, spike.action);
    let rows: Vec<_> = report
        .checks
        .iter()
        .filter(|it| it.name == CheckNames::RUN_SPIKES)
        .collect();
    assert_eq!(1, rows.len());
    assert_eq!(CheckStatus::Info, rows[0].status);
}

#[test]
fn checks_card_and_plan_verifier_both_flag_a_spike() {
    let plan = daniels_plan(vec![workout(1, 0, easy(4.0)), workout(2, 2, long(8.0))]);
    let history = ProgressionBasis {
        recent_runs: five_mile_history(),
        ..Default::default()
    };
    let input = AnalysisInput {
        athlete_basis: history.clone(),
        plan_basis: Some(history),
        ..input(Some(plan.clone()), start())
    };
    let findings = rules_engine::plan_checks(
        &plan,
        start(),
        2,
        None,
        None,
        &input.athlete_basis,
        &PlanIntent::NONE,
    );

    let rows: Vec<_> = findings
        .iter()
        .filter(|it| Some(it.name.as_str()) == Rule::R9.check_name())
        .collect();
    assert_eq!(1, rows.len());
    assert!(rows[0].finding.is_some());
    let report = PlanVerifier::verify(&verification_input(&plan, None));

    let spikes: Vec<_> = report
        .checks
        .iter()
        .filter(|it| it.name == CheckNames::RUN_SPIKES)
        .collect();
    assert_eq!(1, spikes.len());
    assert_eq!(CheckStatus::Fail, spikes[0].status);
}
