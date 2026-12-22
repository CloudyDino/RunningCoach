//! Mirrors `PlanVerifierTest.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate, Weekday};

use crate::accepted_deviation::AcceptedDeviation;
use crate::calendar_event::CalendarEvent;
use crate::constants::{MARATHON_M, METERS_PER_MILE, TEN_K_M};
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_type::PlanType;
use crate::plan_verifier::{
    AppliedPlanRef, MoveExpectedEvent, MoveExpectedSlot, MoveVerificationInput, PlanVerifier,
    VerificationInput, VerificationScope,
};
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::ProgressionBasis;
use crate::rule::Rule;
use crate::title_deriver;
use crate::training_method::{DanielsMethod, MethodBands, TrainingMethod};
use crate::verification_report::{CheckNames, CheckResult, CheckStatus, VerificationReport};
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, RepeatBlock, StepIntensity, StepNode, TitleStyle,
    WorkoutDoc,
};

const VDOT: f64 = 50.0;
const FOLDER_ID: i64 = 42;
const RACE_DAY: i32 = 19;
const ALL_CHECKS: [&str; 10] = [
    "workout-count",
    "start-alignment",
    "id-order",
    "title",
    "duration",
    "pace-target",
    "long-run",
    "run-spikes",
    "race-date",
    "calendar",
];
const MOVE_CHECKS: [&str; 4] = [
    "move-workout",
    "move-event",
    "event-link",
    "duplicate-event",
];

fn method() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn bands() -> MethodBands {
    method().bands(VDOT).expect("a real VDOT")
}

fn start() -> NaiveDate {
    NaiveDate::from_ymd_opt(2027, 3, 1).expect("a real date")
}

fn plus_days(date: NaiveDate, days: i64) -> NaiveDate {
    date + Duration::days(days)
}

fn plus_weeks(date: NaiveDate, weeks: i64) -> NaiveDate {
    date + Duration::days(weeks * 7)
}

fn today() -> NaiveDate {
    plus_days(start(), 1)
}

fn day_of(day: i32) -> NaiveDate {
    plus_days(start(), day as i64)
}

fn folder() -> FolderSnapshot {
    FolderSnapshot {
        id: FOLDER_ID,
        name: "Spring".to_string(),
        start_date: Some(start()),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    }
}

fn easy(miles: f64) -> LeafStep {
    LeafStep::new(
        Some(step_labels::EASY),
        None,
        Some(miles * METERS_PER_MILE),
        Some(DistanceUnit::MI),
        Some(bands().e),
        StepIntensity::Active,
    )
}

fn long(miles: f64) -> LeafStep {
    LeafStep {
        label: Some(step_labels::LONG.to_string()),
        ..easy(miles)
    }
}

fn race() -> LeafStep {
    LeafStep::new(
        Some(step_labels::RACE),
        None,
        Some(TEN_K_M),
        Some(DistanceUnit::KM),
        Some(method().race_band(VDOT, TEN_K_M).expect("a real race")),
        StepIntensity::Interval,
    )
}

fn doc(step: LeafStep) -> WorkoutDoc {
    WorkoutDoc {
        steps: vec![StepNode::Leaf(step)],
    }
}

fn title(doc: &WorkoutDoc) -> String {
    title_deriver::derive(doc, None, TitleStyle::Distance, DistanceUnit::MI).expect("a title")
}

/// Three 4 mi easy runs and a `long_miles` long run on Sunday: 5 mi is 29% of the week, 6 mi 33%, 7 mi 37%.
fn training_week(index: i32, long_miles: f64) -> Vec<(i32, LeafStep)> {
    vec![
        (0, easy(4.0)),
        (1, easy(4.0)),
        (3, easy(4.0)),
        (6, long(long_miles)),
    ]
    .into_iter()
    .map(|(day, step)| (index * 7 + day, step))
    .collect()
}

fn weeks_of(long_miles: &[f64]) -> Vec<(i32, LeafStep)> {
    long_miles
        .iter()
        .enumerate()
        .flat_map(|(i, miles)| training_week(i as i32, *miles))
        .collect()
}

/// Single-step workouts titled from their steps, ids ascending with day.
fn workouts(mut steps: Vec<(i32, LeafStep)>) -> Vec<PlanWorkout> {
    steps.sort_by_key(|(day, _)| *day);
    steps
        .into_iter()
        .enumerate()
        .map(|(i, (day, step))| {
            let doc = doc(step);
            PlanWorkout {
                id: i as i64 + 1,
                folder_id: FOLDER_ID,
                day,
                name: title(&doc),
                description: None,
                doc: Some(doc),
            }
        })
        .collect()
}

fn plan_steps(long_miles: f64) -> Vec<(i32, LeafStep)> {
    let mut steps = training_week(0, long_miles);
    steps.extend(training_week(1, long_miles));
    steps.push((14, easy(3.0)));
    steps.push((RACE_DAY, race()));
    steps
}

fn plan() -> Vec<PlanWorkout> {
    workouts(plan_steps(5.0))
}

fn events_for(workouts: &[PlanWorkout]) -> Vec<CalendarEvent> {
    workouts
        .iter()
        .filter(|w| day_of(w.day) >= today())
        .map(|w| {
            CalendarEvent::new(
                100 + w.id,
                CalendarEvent::WORKOUT,
                day_of(w.day),
                &w.name,
                Some(FOLDER_ID),
                Some(w.id),
            )
        })
        .collect()
}

fn input_of(workouts: Vec<PlanWorkout>) -> VerificationInput {
    let future_events = events_for(&workouts);
    VerificationInput {
        folder: folder(),
        expected_workout_count: workouts.len() as i32,
        workouts,
        method: Some(method()),
        applied_plan: Some(AppliedPlanRef {
            training_plan_id: Some(FOLDER_ID),
            start_date: Some(start()),
        }),
        requested_start_date: Some(start()),
        race_date: Some(day_of(RACE_DAY)),
        future_events: Some(future_events),
        today: today(),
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
        run_history: Vec::new(),
    }
}

fn input() -> VerificationInput {
    input_of(plan())
}

fn after_accept(
    written: BTreeSet<i64>,
    pre_edit_long_run_flagged: i32,
    pre_edit_start_date: NaiveDate,
) -> VerificationScope {
    VerificationScope::AfterAccept {
        written_workout_ids: written,
        pre_edit_long_run_flagged,
        pre_edit_start_date: Some(pre_edit_start_date),
    }
}

fn accept(written_workout_id: i64, pre_edit_long_run_flagged: i32) -> VerificationScope {
    after_accept(
        BTreeSet::from([written_workout_id]),
        pre_edit_long_run_flagged,
        start(),
    )
}

fn after_move(pre_move_long_run_flagged: i32, from: NaiveDate, to: NaiveDate) -> VerificationScope {
    VerificationScope::AfterMove {
        pre_move_long_run_flagged,
        event_dates: (from, to),
        moved_dates: BTreeSet::new(),
    }
}

fn names(checks: &[CheckResult]) -> Vec<&str> {
    checks.iter().map(|c| c.name.as_str()).collect()
}

fn check(input: &VerificationInput, name: &str) -> CheckResult {
    let report = PlanVerifier::verify(input);
    assert_eq!(names(&report.checks), ALL_CHECKS.to_vec());
    let matching: Vec<&CheckResult> = report.checks.iter().filter(|c| c.name == name).collect();
    assert_eq!(matching.len(), 1, "{name}");
    matching[0].clone()
}

fn single<'a>(report: &'a VerificationReport, name: &str) -> &'a CheckResult {
    let matching: Vec<&CheckResult> = report.checks.iter().filter(|c| c.name == name).collect();
    assert_eq!(matching.len(), 1, "{name}");
    matching[0]
}

fn renamed(workouts: &[PlanWorkout], id: i64) -> Vec<PlanWorkout> {
    workouts
        .iter()
        .map(|w| {
            if w.id == id {
                PlanWorkout {
                    name: "Tempo Tuesday".to_string(),
                    ..w.clone()
                }
            } else {
                w.clone()
            }
        })
        .collect()
}

/// `workouts` with workout `id` changed by `change`.
fn with(
    workouts: &[PlanWorkout],
    id: i64,
    change: impl Fn(&PlanWorkout) -> PlanWorkout,
) -> Vec<PlanWorkout> {
    workouts
        .iter()
        .map(|w| if w.id == id { change(w) } else { w.clone() })
        .collect()
}

/// `workouts` with the ids `a` and `b` swapped.
fn swapped(workouts: &[PlanWorkout], a: i64, b: i64) -> Vec<PlanWorkout> {
    workouts
        .iter()
        .map(|w| {
            if w.id == a {
                PlanWorkout { id: b, ..w.clone() }
            } else if w.id == b {
                PlanWorkout { id: a, ..w.clone() }
            } else {
                w.clone()
            }
        })
        .collect()
}

#[test]
fn availability_ac_112_a_recorded_deleted_workout_its_folder_still_holds_fails_no_workout_count_id_order_or_calendar_check(
) {
    // Thursday of week 2, an easy run: its event is gone, its folder workout is not.
    let plan = plan();
    let deleted = plan.iter().find(|w| w.day == 8).expect("day 8").clone();
    let kept: Vec<PlanWorkout> = plan.iter().filter(|w| **w != deleted).cloned().collect();
    let folder_still = VerificationInput {
        expected_workout_count: kept.len() as i32,
        future_events: Some(events_for(&kept)),
        deleted_workout_ids: BTreeSet::from([deleted.id]),
        ..input()
    };
    let unrecorded = VerificationInput {
        deleted_workout_ids: BTreeSet::new(),
        ..folder_still.clone()
    };

    for name in [
        CheckNames::WORKOUT_COUNT,
        CheckNames::ID_ORDER,
        CheckNames::CALENDAR,
    ] {
        assert_eq!(
            CheckStatus::Pass,
            check(&folder_still, name).status,
            "{name}"
        );
    }
    assert_eq!(
        CheckStatus::Fail,
        check(&unrecorded, CheckNames::WORKOUT_COUNT).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&unrecorded, CheckNames::CALENDAR).status
    );
}

#[test]
fn the_report_lists_nine_named_checks_in_order_with_non_empty_details_and_passes_a_sound_plan_ac_13(
) {
    let report = PlanVerifier::verify(&input());

    assert_eq!(names(&report.checks), ALL_CHECKS.to_vec());
    assert!(report.checks.iter().all(|c| !c.detail.is_empty()));
    assert!(report.passed(), "{:?}", report.failing());
    assert!(report.checks.iter().all(|c| c.status == CheckStatus::Pass));
}

#[test]
fn workout_count_fails_when_the_folders_workout_count_differs_from_the_expected_count_ac_14() {
    let plan = plan();
    let other_folder = PlanWorkout {
        id: 99,
        folder_id: FOLDER_ID + 1,
        ..plan[0].clone()
    };
    let mut with_other = plan.clone();
    with_other.push(other_folder);

    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                expected_workout_count: plan.len() as i32,
                ..input_of(with_other)
            },
            CheckNames::WORKOUT_COUNT
        )
        .status,
    );
    let failed = PlanVerifier::verify(&VerificationInput {
        expected_workout_count: plan.len() as i32 + 1,
        ..input()
    });
    assert_eq!(vec![CheckNames::WORKOUT_COUNT], names(&failed.failing()));
    assert!(!failed.passed());
}

#[test]
fn start_alignment_compares_with_the_applied_plan_requested_or_pre_edit_start_and_names_which_ac_15(
) {
    let later = plus_weeks(start(), 1);
    let applied = check(
        &VerificationInput {
            applied_plan: Some(AppliedPlanRef {
                training_plan_id: Some(FOLDER_ID),
                start_date: Some(later),
            }),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );
    let requested = check(
        &VerificationInput {
            applied_plan: Some(AppliedPlanRef {
                training_plan_id: Some(FOLDER_ID + 1),
                start_date: Some(start()),
            }),
            requested_start_date: Some(later),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );
    let pre_edit = check(
        &VerificationInput {
            applied_plan: None,
            requested_start_date: Some(start()),
            scope: after_accept(BTreeSet::from([1]), 0, later),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );

    assert_eq!(CheckStatus::Fail, applied.status);
    assert!(
        applied.detail.contains("training_plan_start_date"),
        "{}",
        applied.detail
    );
    assert_eq!(CheckStatus::Fail, requested.status);
    assert!(
        requested.detail.contains("requested start date"),
        "{}",
        requested.detail
    );
    assert_eq!(CheckStatus::Fail, pre_edit.status);
    assert!(
        pre_edit.detail.contains("pre-edit start date"),
        "{}",
        pre_edit.detail
    );

    let applied_over_pre_edit = check(
        &VerificationInput {
            scope: after_accept(BTreeSet::from([1]), 0, later),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );
    assert_eq!(
        CheckStatus::Pass,
        applied_over_pre_edit.status,
        "{}",
        applied_over_pre_edit.detail
    );
    assert!(
        applied_over_pre_edit
            .detail
            .contains("training_plan_start_date"),
        "{}",
        applied_over_pre_edit.detail
    );
}

#[test]
fn start_alignment_passes_on_the_monday_on_or_before_the_stored_start_date_and_fails_on_any_other_ac_136_137(
) {
    let thursday = plus_days(start(), 3);
    let next_thursday = plus_weeks(thursday, 1);

    let same_week = check(
        &VerificationInput {
            requested_start_date: Some(thursday),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );
    let next_week = check(
        &VerificationInput {
            requested_start_date: Some(next_thursday),
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );
    let none_stored = check(
        &VerificationInput {
            requested_start_date: None,
            applied_plan: None,
            ..input()
        },
        CheckNames::START_ALIGNMENT,
    );

    assert_eq!(CheckStatus::Pass, same_week.status, "{}", same_week.detail);
    assert_eq!(CheckStatus::Fail, next_week.status, "{}", next_week.detail);
    assert!(
        next_week.detail.contains(&next_thursday.to_string()),
        "{}",
        next_week.detail
    );
    assert_eq!(
        CheckStatus::Pass,
        none_stored.status,
        "{}",
        none_stored.detail
    );
}

#[test]
fn calendar_never_reports_a_plan_day_before_the_stored_start_date_as_missing_ac_138() {
    let wednesday = plus_days(start(), 2);
    // Monday and Tuesday are plan days from today on, but the athlete starts on Wednesday: no events before it.
    let from_wednesday: Vec<CalendarEvent> = events_for(&plan())
        .into_iter()
        .filter(|e| e.date >= wednesday)
        .collect();
    let partial = VerificationInput {
        today: start(),
        requested_start_date: Some(wednesday),
        future_events: Some(from_wednesday),
        ..input()
    };

    let skipped = check(&partial, CheckNames::CALENDAR);
    let from_monday = check(
        &VerificationInput {
            requested_start_date: Some(start()),
            ..partial.clone()
        },
        CheckNames::CALENDAR,
    );

    assert_eq!(CheckStatus::Pass, skipped.status, "{}", skipped.detail);
    assert_eq!(
        CheckStatus::Fail,
        from_monday.status,
        "{}",
        from_monday.detail
    );
    assert!(
        from_monday.detail.contains("missing"),
        "{}",
        from_monday.detail
    );
}

#[test]
fn start_alignment_fails_when_the_folder_start_is_not_a_monday_or_is_absent_ac_16() {
    let tuesday_start = plus_days(start(), 1);
    let tuesday = VerificationInput {
        folder: FolderSnapshot {
            start_date: Some(tuesday_start),
            ..folder()
        },
        applied_plan: Some(AppliedPlanRef {
            training_plan_id: Some(FOLDER_ID),
            start_date: Some(tuesday_start),
        }),
        ..input()
    };
    let tuesday_result = check(&tuesday, CheckNames::START_ALIGNMENT);

    assert_eq!(CheckStatus::Fail, tuesday_result.status);
    assert!(
        tuesday_result.detail.contains("not a Monday"),
        "{}",
        tuesday_result.detail
    );
    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                folder: FolderSnapshot {
                    start_date: None,
                    ..folder()
                },
                ..input()
            },
            CheckNames::START_ALIGNMENT
        )
        .status
    );
}

#[test]
fn id_order_fails_when_a_later_workout_has_a_smaller_id_than_an_earlier_one_ac_17() {
    let swapped = swapped(&plan(), 2, 3);

    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(swapped), CheckNames::ID_ORDER).status
    );
}

#[test]
fn title_fails_when_a_workouts_derived_title_differs_from_its_name_ac_18() {
    let result = check(&input_of(renamed(&plan(), 3)), CheckNames::TITLE);

    assert_eq!(CheckStatus::Fail, result.status);
    assert!(result.detail.contains("Tempo Tuesday"), "{}", result.detail);
}

#[test]
fn title_fails_a_rep_session_named_in_metres_from_1_km_stating_the_title_its_steps_derive() {
    let reps = RepeatBlock {
        reps: 5,
        steps: vec![LeafStep::new(
            Some(step_labels::I),
            Some(240),
            Some(1000.0),
            Some(DistanceUnit::KM),
            bands().i,
            StepIntensity::Interval,
        )],
    };

    let named = |name: &str| {
        with(&plan(), 2, |w| PlanWorkout {
            name: name.to_string(),
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Repeat(reps.clone())],
            }),
            ..w.clone()
        })
    };

    assert_eq!(
        CheckStatus::Pass,
        check(&input_of(named("5 x 1 km @ Interval")), CheckNames::TITLE).status
    );
    for name in ["5 x 1000 m @ Interval", "5 x 800 m @ Interval"] {
        let wrong = check(&input_of(named(name)), CheckNames::TITLE);
        assert_eq!(CheckStatus::Fail, wrong.status, "{name}");
        assert!(
            wrong.detail.contains("derives '5 x 1 km @ Interval'"),
            "{}",
            wrong.detail
        );
    }
}

#[test]
fn duration_fails_on_a_step_with_neither_duration_nor_distance_and_on_a_workout_with_no_doc_ac_19()
{
    let no_amount = with(&plan(), 2, |w| PlanWorkout {
        doc: Some(doc(LeafStep {
            distance_m: None,
            ..easy(4.0)
        })),
        ..w.clone()
    });
    let no_doc = with(&plan(), 2, |w| PlanWorkout {
        doc: None,
        ..w.clone()
    });

    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(no_amount), CheckNames::DURATION).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(no_doc), CheckNames::DURATION).status
    );
}

#[test]
fn duration_and_pace_target_fail_a_workout_whose_doc_has_no_steps() {
    let no_steps = input_of(with(&plan(), 2, |w| PlanWorkout {
        doc: Some(WorkoutDoc { steps: Vec::new() }),
        ..w.clone()
    }));

    assert_eq!(
        CheckStatus::Fail,
        check(&no_steps, CheckNames::DURATION).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&no_steps, CheckNames::PACE_TARGET).status
    );
}

#[test]
fn pace_target_fails_on_a_step_with_no_pace_and_on_a_workout_with_no_doc_ac_20() {
    let no_pace = with(&plan(), 2, |w| PlanWorkout {
        doc: Some(doc(LeafStep {
            pace: None,
            ..easy(4.0)
        })),
        ..w.clone()
    });
    let no_doc = with(&plan(), 2, |w| PlanWorkout {
        doc: None,
        ..w.clone()
    });

    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(no_pace), CheckNames::PACE_TARGET).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(no_doc), CheckNames::PACE_TARGET).status
    );
}

#[test]
fn pace_target_needs_a_zone_label_without_bands_but_only_a_pace_when_the_bands_are_supplied() {
    let unlabelled = with(&plan(), 2, |w| PlanWorkout {
        doc: Some(doc(LeafStep {
            label: None,
            ..easy(4.0)
        })),
        ..w.clone()
    });

    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(unlabelled.clone()), CheckNames::PACE_TARGET).status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                bands: Some(bands()),
                ..input_of(unlabelled)
            },
            CheckNames::PACE_TARGET
        )
        .status
    );
}

#[test]
fn an_external_plans_long_run_title_and_pace_target_breaches_are_info_never_fail_ac_3() {
    let breaching = with(&renamed(&workouts(plan_steps(7.0)), 3), 2, |w| {
        PlanWorkout {
            doc: Some(doc(LeafStep {
                pace: None,
                ..easy(4.0)
            })),
            ..w.clone()
        }
    });
    let rule_checks: BTreeSet<&str> = [
        CheckNames::TITLE,
        CheckNames::PACE_TARGET,
        CheckNames::LONG_RUN,
        CheckNames::RUN_SPIKES,
    ]
    .into_iter()
    .collect();

    let own = PlanVerifier::verify(&input_of(breaching.clone()));
    let external = PlanVerifier::verify(&VerificationInput {
        external: true,
        ..input_of(breaching)
    });

    let own_failing = own.failing();
    assert_eq!(
        rule_checks,
        names(&own_failing).into_iter().collect::<BTreeSet<_>>()
    );
    assert!(external.passed(), "{:?}", external.failing());
    assert_eq!(
        rule_checks,
        external
            .checks
            .iter()
            .filter(|c| c.status == CheckStatus::Info)
            .map(|c| c.name.as_str())
            .collect::<BTreeSet<_>>()
    );
    assert_eq!(
        own.checks.iter().map(|c| &c.detail).collect::<Vec<_>>(),
        external
            .checks
            .iter()
            .map(|c| &c.detail)
            .collect::<Vec<_>>()
    );
}

#[test]
fn an_external_folder_starting_on_a_wednesday_still_fails_start_alignment_ac_4() {
    let wednesday = plus_days(start(), 2);
    let external = VerificationInput {
        folder: FolderSnapshot {
            start_date: Some(wednesday),
            ..folder()
        },
        applied_plan: Some(AppliedPlanRef {
            training_plan_id: Some(FOLDER_ID),
            start_date: Some(wednesday),
        }),
        external: true,
        ..input()
    };

    assert_eq!(
        CheckStatus::Fail,
        check(&external, CheckNames::START_ALIGNMENT).status
    );
    assert!(
        names(&PlanVerifier::verify(&external).failing()).contains(&CheckNames::START_ALIGNMENT)
    );
}

#[test]
fn after_create_long_run_allows_two_non_consecutive_exceptions_earliest_first_and_skips_an_unknown_method_ac_21(
) {
    let long_run = |long_miles: &[f64]| {
        check(
            &input_of(workouts(weeks_of(long_miles))),
            CheckNames::LONG_RUN,
        )
    };

    assert_eq!(CheckStatus::Pass, long_run(&[7.0, 5.0, 7.0, 5.0]).status);
    assert_eq!(CheckStatus::Fail, long_run(&[7.0, 7.0, 5.0, 5.0]).status);
    assert_eq!(
        CheckStatus::Fail,
        long_run(&[7.0, 5.0, 7.0, 5.0, 7.0]).status
    );
    let unknown = check(
        &VerificationInput {
            method: None,
            ..input()
        },
        CheckNames::LONG_RUN,
    );
    assert_eq!(CheckStatus::Skipped, unknown.status);
    assert!(!unknown.detail.is_empty());
}

#[test]
fn race_date_fails_when_the_race_is_off_the_goal_date_and_skips_without_a_goal_date_ac_22() {
    let plan = plan();
    let on_race_day = |change: &dyn Fn(&PlanWorkout) -> PlanWorkout| -> Vec<PlanWorkout> {
        plan.iter()
            .map(|w| {
                if w.day == RACE_DAY {
                    change(w)
                } else {
                    w.clone()
                }
            })
            .collect()
    };
    let moved = on_race_day(&|w| PlanWorkout {
        day: RACE_DAY - 1,
        ..w.clone()
    });
    let no_goal = check(
        &VerificationInput {
            race_date: None,
            ..input()
        },
        CheckNames::RACE_DATE,
    );

    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                future_events: Some(events_for(&plan)),
                ..input_of(moved)
            },
            CheckNames::RACE_DATE
        )
        .status
    );
    assert_eq!(CheckStatus::Skipped, no_goal.status);
    assert!(!no_goal.detail.is_empty());

    let easy_doc = doc(easy(3.0));
    let replaced = on_race_day(&|w| PlanWorkout {
        name: title(&easy_doc),
        doc: Some(easy_doc.clone()),
        ..w.clone()
    });
    assert_eq!(
        CheckStatus::Fail,
        check(&input_of(replaced), CheckNames::RACE_DATE).status
    );

    let zoned_doc = doc(LeafStep {
        label: Some(step_labels::T.to_string()),
        ..race()
    });
    let zoned = on_race_day(&|w| PlanWorkout {
        name: "Spring 10K".to_string(),
        doc: Some(zoned_doc.clone()),
        ..w.clone()
    });
    let zoned_result = check(&input_of(zoned), CheckNames::RACE_DATE);
    assert_eq!(
        CheckStatus::Pass,
        zoned_result.status,
        "{}",
        zoned_result.detail
    );
}

#[test]
fn calendar_lists_missing_stale_and_duplicate_future_events_and_skips_a_plan_not_applied_ac_23() {
    let events = events_for(&plan());
    let past_event = CalendarEvent::new(
        1,
        CalendarEvent::WORKOUT,
        start(),
        "Old name",
        Some(FOLDER_ID),
        Some(1),
    );
    let other_folder = CalendarEvent::new(
        2,
        CalendarEvent::WORKOUT,
        today(),
        "Elsewhere",
        Some(FOLDER_ID + 1),
        None,
    );
    let mut changed: Vec<CalendarEvent> = events[1..].to_vec();
    changed.push(CalendarEvent {
        id: 500,
        ..events[1].clone()
    });
    changed.push(CalendarEvent::new(
        501,
        CalendarEvent::WORKOUT,
        today(),
        "Stale run",
        Some(FOLDER_ID),
        None,
    ));
    changed.push(past_event.clone());
    changed.push(other_folder.clone());

    let result = check(
        &VerificationInput {
            future_events: Some(changed),
            ..input()
        },
        CheckNames::CALENDAR,
    );
    let not_applied = check(
        &VerificationInput {
            applied_plan: Some(AppliedPlanRef {
                training_plan_id: Some(FOLDER_ID + 1),
                start_date: Some(start()),
            }),
            ..input()
        },
        CheckNames::CALENDAR,
    );

    let mut sound = events.clone();
    sound.push(past_event);
    sound.push(other_folder);
    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                future_events: Some(sound),
                ..input()
            },
            CheckNames::CALENDAR
        )
        .status
    );
    assert_eq!(CheckStatus::Fail, result.status);
    assert!(
        [
            format!("missing '{}'", events[0].name),
            "stale 'Stale run'".to_string(),
            format!("duplicate '{}'", events[1].name),
        ]
        .iter()
        .all(|it| result.detail.contains(it.as_str())),
        "{}",
        result.detail
    );
    assert_eq!(
        CheckResult {
            name: CheckNames::CALENDAR.to_string(),
            status: CheckStatus::Skipped,
            detail: "plan not applied".to_string(),
        },
        not_applied
    );
}

#[test]
fn three_non_consecutive_33_percent_long_runs_pass_at_35_percent_and_fail_at_30_percent_ac_24() {
    let weeks = workouts(weeks_of(&[6.0, 5.0, 6.0, 5.0, 6.0]));

    assert_eq!(
        CheckStatus::Pass,
        check(&input_of(weeks.clone()), CheckNames::LONG_RUN).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                method: Some(TrainingMethod::Daniels(DanielsMethod {
                    long_run_max_share: 0.30,
                    ..DanielsMethod::default()
                })),
                ..input_of(weeks)
            },
            CheckNames::LONG_RUN
        )
        .status
    );
}

#[test]
fn after_accept_title_duration_and_pace_target_check_only_the_written_workout_ac_25() {
    let untouched_renamed = VerificationInput {
        scope: accept(2, 0),
        ..input_of(renamed(&plan(), 3))
    };
    let written_renamed = VerificationInput {
        scope: accept(3, 0),
        ..input_of(renamed(&plan(), 3))
    };
    let untouched_no_doc = VerificationInput {
        scope: accept(2, 0),
        ..input_of(with(&plan(), 3, |w| PlanWorkout {
            doc: None,
            ..w.clone()
        }))
    };

    assert_eq!(
        CheckStatus::Pass,
        check(&untouched_renamed, CheckNames::TITLE).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&written_renamed, CheckNames::TITLE).status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(&untouched_no_doc, CheckNames::DURATION).status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(&untouched_no_doc, CheckNames::PACE_TARGET).status
    );
    let written_no_doc = VerificationInput {
        scope: accept(3, 0),
        ..untouched_no_doc
    };
    assert_eq!(
        CheckStatus::Fail,
        check(&written_no_doc, CheckNames::DURATION).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&written_no_doc, CheckNames::PACE_TARGET).status
    );
}

#[test]
fn after_accept_of_several_workouts_fails_title_duration_and_pace_target_naming_only_a_written_workout_missing_from_the_folder(
) {
    let both = after_accept(BTreeSet::from([2, 3]), 0, start());
    let missing = VerificationInput {
        scope: both.clone(),
        ..input_of(plan().into_iter().filter(|w| w.id != 3).collect())
    };

    for name in [
        CheckNames::TITLE,
        CheckNames::DURATION,
        CheckNames::PACE_TARGET,
    ] {
        let result = check(&missing, name);
        assert_eq!(CheckStatus::Fail, result.status, "{name}");
        assert_eq!(
            "written workout 3 not in the folder", result.detail,
            "{name}"
        );
        assert_eq!(
            CheckStatus::Pass,
            check(
                &VerificationInput {
                    scope: both.clone(),
                    ..input()
                },
                name
            )
            .status,
            "{name}"
        );
    }
}

#[test]
fn after_accept_long_run_fails_only_above_the_larger_of_the_pre_edit_flagged_count_and_the_allowance_ac_26(
) {
    let three_violations = input_of(workouts(weeks_of(&[7.0, 5.0, 7.0, 5.0, 7.0])));

    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                scope: accept(1, 1),
                ..three_violations.clone()
            },
            CheckNames::LONG_RUN
        )
        .status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                scope: accept(1, 3),
                ..three_violations
            },
            CheckNames::LONG_RUN
        )
        .status
    );

    // Two adjacent violations fail AfterCreate (one is flagged) but sit within the allowance after an accept.
    let two_adjacent = input_of(workouts(weeks_of(&[7.0, 7.0, 5.0])));
    assert_eq!(
        CheckStatus::Fail,
        check(&two_adjacent, CheckNames::LONG_RUN).status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                scope: accept(1, 0),
                ..two_adjacent
            },
            CheckNames::LONG_RUN
        )
        .status
    );
}

#[test]
fn every_skipped_check_has_a_reason_and_folder_wide_checks_run_in_both_scopes_ac_27() {
    let bare = VerificationInput {
        folder: FolderSnapshot {
            start_date: None,
            ..folder()
        },
        method: None,
        race_date: None,
        applied_plan: None,
        scope: accept(1, 0),
        ..input()
    };
    let report = PlanVerifier::verify(&bare);
    let skipped: Vec<CheckResult> = report
        .checks
        .iter()
        .filter(|c| c.status == CheckStatus::Skipped)
        .cloned()
        .collect();

    assert_eq!(
        vec![
            CheckNames::TITLE,
            CheckNames::LONG_RUN,
            CheckNames::RACE_DATE,
            CheckNames::CALENDAR
        ],
        names(&skipped)
    );
    assert!(skipped.iter().all(|c| !c.detail.trim().is_empty()));

    let swapped = swapped(&plan(), 4, 5);
    let mut fewer = events_for(&plan());
    fewer.pop();
    let missing_event = VerificationInput {
        future_events: Some(fewer),
        ..input()
    };
    for scope in [VerificationScope::AfterCreate, accept(1, 0)] {
        assert_eq!(
            CheckStatus::Fail,
            check(
                &VerificationInput {
                    expected_workout_count: 1,
                    scope: scope.clone(),
                    ..input()
                },
                CheckNames::WORKOUT_COUNT
            )
            .status
        );
        assert_eq!(
            CheckStatus::Fail,
            check(
                &VerificationInput {
                    scope: scope.clone(),
                    ..input_of(swapped.clone())
                },
                CheckNames::ID_ORDER
            )
            .status
        );
        assert_eq!(
            CheckStatus::Fail,
            check(
                &VerificationInput {
                    requested_start_date: None,
                    applied_plan: Some(AppliedPlanRef {
                        training_plan_id: Some(FOLDER_ID),
                        start_date: Some(today()),
                    }),
                    scope: scope.clone(),
                    ..input()
                },
                CheckNames::START_ALIGNMENT,
            )
            .status
        );
        assert_eq!(
            CheckStatus::Fail,
            check(
                &VerificationInput {
                    scope: scope.clone(),
                    ..missing_event.clone()
                },
                CheckNames::CALENDAR
            )
            .status
        );
        assert_eq!(
            CheckStatus::Pass,
            check(
                &VerificationInput {
                    scope: scope.clone(),
                    ..input()
                },
                CheckNames::CALENDAR
            )
            .status
        );
    }
}

/// `PlanFixtures.request(method, …)` with the Kotlin defaults but `down_week_every`, `plan_type` and `base_weeks`.
fn fixture_request(
    method: &TrainingMethod,
    down_week_every: Option<i32>,
    plan_type: PlanType,
    base_weeks: Option<i32>,
) -> PlanRequest {
    plan_fixtures::request(
        method,
        12,
        5,
        &BTreeSet::new(),
        Weekday::Sun,
        TEN_K_M,
        Weekday::Sat,
        Some(plan_fixtures::GENEROUS_CEILING),
        Some(plan_fixtures::five_k_anchor()),
        Some(plan_fixtures::GENEROUS_CEILING),
        None,
        down_week_every,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        plan_type,
        base_weeks,
        None,
        None,
    )
}

#[test]
fn pre_write_verifies_a_generated_plan_as_created_and_fails_one_whose_race_left_race_day_ac_179() {
    let method = method();
    let generated = plan_fixtures::plan(
        &fixture_request(&method, Some(3), PlanType::Race, None),
        1.5,
    );
    let races: Vec<usize> = generated
        .workouts
        .iter()
        .enumerate()
        .filter(|(_, w)| w.kind == WorkoutKind::Race)
        .map(|(i, _)| i)
        .collect();
    assert_eq!(races.len(), 1);
    let mut moved = generated.clone();
    moved.workouts[races[0]].day -= 1;

    let report = PlanVerifier::pre_write_generated(&generated, plan_fixtures::today());

    assert_eq!(names(&report.checks), ALL_CHECKS.to_vec());
    assert_eq!(
        vec![CheckNames::RUN_SPIKES, CheckNames::CALENDAR],
        report
            .checks
            .iter()
            .filter(|c| c.status != CheckStatus::Pass)
            .map(|c| c.name.as_str())
            .collect::<Vec<_>>()
    );
    assert_eq!(
        vec![CheckNames::RACE_DATE],
        names(&PlanVerifier::pre_write_generated(&moved, plan_fixtures::today()).failing())
    );
}

#[test]
fn a_written_base_maintenance_or_post_race_plan_skips_the_race_date_check_passes_the_workout_count_and_fails_nothing_ac_132(
) {
    let method = method();
    let athlete = |request: PlanRequest| {
        plan_fixtures::request_with_basis(&request, |basis| ProgressionBasis {
            current_volume: Some(plan_fixtures::athlete_volume(&method)),
            recent_longest_run: Some(plan_fixtures::athlete_longest_run(&method)),
            ..basis.clone()
        })
    };
    let requests = vec![
        athlete(fixture_request(&method, None, PlanType::Base, Some(10))),
        athlete(fixture_request(&method, None, PlanType::Maintenance, None)),
        plan_fixtures::post_race_request(
            &method,
            MARATHON_M,
            plan_fixtures::start(),
            5,
            plan_fixtures::start() - Duration::days(1),
        ),
    ];
    for request in requests {
        let plan = plan_fixtures::generate(&request);
        let written: Vec<PlanWorkout> = plan
            .written()
            .into_iter()
            .map(|w| PlanWorkout {
                folder_id: FOLDER_ID,
                ..w
            })
            .collect();
        // As read back after the create: zoned by labels, with the record's null race date.
        let report = PlanVerifier::verify(&VerificationInput {
            folder: FolderSnapshot {
                id: FOLDER_ID,
                name: plan.spec.name.clone(),
                start_date: Some(plan.spec.folder_start()),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            expected_workout_count: written.len() as i32,
            workouts: written,
            method: Some(method.clone()),
            applied_plan: None,
            requested_start_date: Some(plan.spec.start_date),
            race_date: None,
            future_events: None,
            today: plan_fixtures::today(),
            scope: VerificationScope::AfterCreate,
            ..input()
        });
        let status: BTreeMap<&str, CheckStatus> = report
            .checks
            .iter()
            .map(|c| (c.name.as_str(), c.status))
            .collect();

        let goal = format!("{:?}", request.goal);
        assert_eq!(
            Some(&CheckStatus::Skipped),
            status.get(CheckNames::RACE_DATE),
            "{goal}"
        );
        assert_eq!(
            Some(&CheckStatus::Pass),
            status.get(CheckNames::WORKOUT_COUNT),
            "{goal}"
        );
        assert_eq!(Vec::<CheckResult>::new(), report.failing(), "{goal}");
    }
}

/// [`plan`] with workout `id` on `day` instead.
fn moved_to(id: i64, day: i32) -> Vec<PlanWorkout> {
    with(&plan(), id, |w| PlanWorkout { day, ..w.clone() })
}

#[test]
fn move_ac_106_to_108_id_order_leaves_out_only_the_workouts_the_record_lists_as_moved() {
    // Workout 2 moved from Tuesday of week 0 to Tuesday of week 1, after workout 6.
    let moved = VerificationInput {
        future_events: None,
        ..input_of(moved_to(2, 8))
    };

    let listed = check(
        &VerificationInput {
            moved_workout_ids: BTreeSet::from([2]),
            ..moved.clone()
        },
        CheckNames::ID_ORDER,
    );
    assert_eq!(CheckStatus::Pass, listed.status);
    assert!(
        listed.detail.contains("moved workouts 2 left out"),
        "{}",
        listed.detail
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&moved, CheckNames::ID_ORDER).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                moved_workout_ids: BTreeSet::from([9]),
                ..moved
            },
            CheckNames::ID_ORDER
        )
        .status
    );
}

fn deviation(
    workout_id: i64,
    date: NaiveDate,
    label: &str,
    week_monday: Option<NaiveDate>,
    reason: &str,
    targets: BTreeMap<i64, NaiveDate>,
) -> AcceptedDeviation {
    AcceptedDeviation {
        workout_id,
        date,
        label: label.to_string(),
        week_monday,
        reason: reason.to_string(),
        targets,
    }
}

#[test]
fn move_ac_118_and_119_each_stored_deviation_is_one_info_check_with_its_date_label_and_reason_none_without(
) {
    let deviations = vec![
        deviation(
            2,
            day_of(1),
            "Limited day",
            None,
            "Short lunch run",
            BTreeMap::new(),
        ),
        deviation(
            5,
            day_of(2),
            "Unavailable day",
            None,
            "Moved since",
            BTreeMap::new(),
        ),
    ];

    let report = PlanVerifier::verify(&VerificationInput {
        accepted_deviations: deviations,
        ..input()
    });

    let accepted: Vec<&CheckResult> = report
        .checks
        .iter()
        .filter(|c| c.name == CheckNames::ACCEPTED_DEVIATION)
        .collect();
    assert_eq!(
        vec![CheckStatus::Info, CheckStatus::Info],
        accepted.iter().map(|c| c.status).collect::<Vec<_>>()
    );
    assert_eq!(
        format!("workout 2 on {}: Limited day — Short lunch run", day_of(1)),
        accepted[0].detail
    );
    // Workout 5 is on day 7, not the day it was accepted for.
    assert!(
        accepted[1]
            .detail
            .contains("Unavailable day — Moved since (lapsed"),
        "{}",
        accepted[1].detail
    );
    assert!(report.passed());
    assert_eq!(
        names(&PlanVerifier::verify(&input()).checks),
        ALL_CHECKS.to_vec()
    );
}

#[test]
fn move_ac_127_and_128_the_long_run_check_is_info_with_the_reason_only_when_every_failing_week_has_an_accepted_deviation(
) {
    let weeks = workouts(weeks_of(&[7.0, 7.0, 5.0]));
    let long_runs: Vec<PlanWorkout> = weeks.iter().filter(|w| w.day % 7 == 6).cloned().collect();
    let share = Rule::R2.check_name().expect("R2 names a check");
    let accepted_for = |w: &PlanWorkout, label: &str, day: i32| {
        deviation(
            w.id,
            day_of(day),
            label,
            None,
            "Trail race week",
            BTreeMap::new(),
        )
    };
    let failing = VerificationInput {
        future_events: None,
        ..input_of(weeks.clone())
    };
    let long_run = |deviations: Vec<AcceptedDeviation>| {
        single(
            &PlanVerifier::verify(&VerificationInput {
                accepted_deviations: deviations,
                ..failing.clone()
            }),
            CheckNames::LONG_RUN,
        )
        .clone()
    };
    assert_eq!(CheckStatus::Fail, long_run(Vec::new()).status);

    let waived = long_run(
        long_runs
            .iter()
            .take(2)
            .map(|w| accepted_for(w, share, w.day))
            .collect(),
    );
    assert_eq!(CheckStatus::Info, waived.status);
    assert!(
        waived.detail.contains("Trail race week"),
        "{}",
        waived.detail
    );

    // Another week's, another rule's, or one whose workout has left its date waives nothing.
    let third = &long_runs[2];
    for none in [
        vec![accepted_for(third, share, third.day)],
        long_runs
            .iter()
            .take(2)
            .map(|w| accepted_for(w, "Limited day", w.day))
            .collect(),
        long_runs
            .iter()
            .take(2)
            .map(|w| accepted_for(w, share, w.day - 1))
            .collect(),
    ] {
        let label = format!("{none:?}");
        assert_eq!(CheckStatus::Fail, long_run(none).status, "{label}");
    }
}

#[test]
fn move_c_cor_1_and_cor_2_after_a_move_or_accept_a_deviation_for_the_week_the_write_made_fail_turns_the_long_run_fail_to_info(
) {
    // Long runs of 7 mi in weeks 0, 2 and 4 are over their share: weeks 0 and 2 are the method's two exceptions.
    let weeks = workouts(weeks_of(&[7.0, 5.0, 7.0, 5.0, 7.0]));
    let share = Rule::R2.check_name().expect("R2 names a check");
    // Week i's easy runs are 4i+1 to 4i+3 on days 7i, 7i+1 and 7i+3, its long run 4i+4 on day 7i+6.
    let long_of = |week: i64| (4 * week + 4, day_of(7 * week as i32 + 6));
    // Accepted for the move of easy run 15 onto day 24, in week 3, after which week 4's long run 20 was over its share.
    let for_move = deviation(
        15,
        day_of(24),
        share,
        Some(day_of(28)),
        "Race-week shuffle",
        BTreeMap::from([long_of(4)]),
    );
    let scopes = [
        after_move(2, day_of(24), day_of(24)),
        after_accept(BTreeSet::from([20]), 2, start()),
    ];
    for scope in scopes {
        let written = VerificationInput {
            future_events: None,
            scope: scope.clone(),
            ..input_of(weeks.clone())
        };
        let long_run = |deviations: Vec<AcceptedDeviation>| {
            single(
                &PlanVerifier::verify(&VerificationInput {
                    accepted_deviations: deviations,
                    ..written.clone()
                }),
                CheckNames::LONG_RUN,
            )
            .clone()
        };
        assert_eq!(CheckStatus::Fail, long_run(Vec::new()).status, "{scope:?}");

        let waived = long_run(vec![for_move.clone()]);
        assert_eq!(CheckStatus::Info, waived.status, "{scope:?}");
        assert!(
            waived.detail.contains("Race-week shuffle"),
            "{}",
            waived.detail
        );
        // On week 4's long run itself too.
        let (id, date) = long_of(4);
        assert_eq!(
            CheckStatus::Info,
            long_run(vec![deviation(
                id,
                date,
                share,
                None,
                "Long day",
                BTreeMap::new()
            )])
            .status,
            "{scope:?}"
        );
        // Another rule's, or one whose target left its date, waives nothing.
        for none in [
            AcceptedDeviation {
                label: "Limited day".to_string(),
                ..for_move.clone()
            },
            AcceptedDeviation {
                targets: BTreeMap::from([(id, date - Duration::days(1))]),
                ..for_move.clone()
            },
        ] {
            let label = format!("{scope:?} {none:?}");
            assert_eq!(CheckStatus::Fail, long_run(vec![none]).status, "{label}");
        }
    }
}

#[test]
fn move_ac_134_the_calendar_counts_an_event_the_record_maps_to_a_plan_workout_as_the_folders() {
    let unlinked: Vec<CalendarEvent> = events_for(&plan())
        .into_iter()
        .map(|e| {
            if e.plan_workout_id == Some(5) {
                CalendarEvent {
                    plan_folder_id: None,
                    plan_workout_id: None,
                    ..e
                }
            } else {
                e
            }
        })
        .collect();

    assert_eq!(
        CheckStatus::Fail,
        check(
            &VerificationInput {
                future_events: Some(unlinked.clone()),
                ..input()
            },
            CheckNames::CALENDAR
        )
        .status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(
            &VerificationInput {
                future_events: Some(unlinked),
                moved_events: BTreeMap::from([(105, 5)]),
                ..input()
            },
            CheckNames::CALENDAR
        )
        .status
    );
}

/// Workout 2 moved from day 1 to day 2, read back as `events` say, with what was sent.
fn move_input(
    events: Vec<CalendarEvent>,
    applied: bool,
    workouts: Vec<PlanWorkout>,
    moved_events: BTreeMap<i64, i64>,
) -> MoveVerificationInput {
    let plan = plan();
    let workout = plan.iter().find(|w| w.id == 2).expect("workout 2");
    MoveVerificationInput {
        base: VerificationInput {
            future_events: Some(events),
            applied_plan: Some(AppliedPlanRef {
                training_plan_id: if applied { Some(FOLDER_ID) } else { None },
                start_date: Some(start()),
            }),
            scope: after_move(0, day_of(1), day_of(2)),
            ..input_of(workouts)
        },
        expected_slots: vec![MoveExpectedSlot {
            workout_id: 2,
            expected_day: 2,
            name: workout.name.clone(),
            description: workout.description.clone(),
            doc: None,
        }],
        expected_events: vec![MoveExpectedEvent {
            event_id: 102,
            workout_id: 2,
            expected_folder_id: Some(FOLDER_ID),
            expected_plan_workout_id: Some(2),
            date: day_of(2),
            name: workout.name.clone(),
            description: workout.description.clone(),
        }],
        applied,
        moved_workout_ids: BTreeSet::from([2]),
        moved_events,
        before_workouts: None,
        before_events: None,
    }
}

/// [`move_input`] with its defaults but `events`.
fn move_input_with(events: Vec<CalendarEvent>) -> MoveVerificationInput {
    move_input(events, true, moved_to(2, 2), BTreeMap::new())
}

fn moved_events() -> Vec<CalendarEvent> {
    events_for(&moved_to(2, 2))
}

fn statuses(input: &MoveVerificationInput) -> BTreeMap<String, CheckStatus> {
    PlanVerifier::verify_move(input)
        .checks
        .into_iter()
        .map(|c| (c.name, c.status))
        .collect()
}

#[test]
fn move_ac_98_to_100_and_106_a_move_read_back_as_written_passes_its_own_checks_and_the_folders() {
    let report = PlanVerifier::verify_move(&move_input_with(moved_events()));

    let mut all = ALL_CHECKS.to_vec();
    all.extend(MOVE_CHECKS);
    assert_eq!(all, names(&report.checks));
    assert!(report.passed(), "{:?}", report.failing());
    assert_eq!(
        vec![
            CheckNames::TITLE,
            CheckNames::DURATION,
            CheckNames::PACE_TARGET
        ],
        report
            .checks
            .iter()
            .filter(|c| c.status == CheckStatus::Skipped)
            .map(|c| c.name.as_str())
            .collect::<Vec<_>>()
    );
}

#[test]
fn move_ac_104_an_unapplied_plans_event_checks_are_skipped_with_plan_not_applied() {
    let checks: Vec<CheckResult> = PlanVerifier::verify_move(&move_input(
        Vec::new(),
        false,
        moved_to(2, 2),
        BTreeMap::new(),
    ))
    .checks
    .into_iter()
    .filter(|c| MOVE_CHECKS.contains(&c.name.as_str()))
    .collect();

    assert_eq!(CheckStatus::Pass, checks[0].status);
    assert_eq!(
        [
            CheckNames::MOVE_EVENT,
            CheckNames::EVENT_LINK,
            CheckNames::DUPLICATE_EVENT
        ]
        .iter()
        .map(|name| CheckResult {
            name: name.to_string(),
            status: CheckStatus::Skipped,
            detail: "plan not applied".to_string(),
        })
        .collect::<Vec<_>>(),
        checks[1..].to_vec()
    );
}

#[test]
fn move_ac_101_and_102_a_dropped_link_is_info_matched_by_id_a_link_elsewhere_fails_and_a_deviation_waives_neither(
) {
    let moved = moved_events();
    let dropped: Vec<CalendarEvent> = moved
        .iter()
        .map(|e| {
            if e.id == 102 {
                CalendarEvent {
                    plan_folder_id: None,
                    plan_workout_id: None,
                    ..e.clone()
                }
            } else {
                e.clone()
            }
        })
        .collect();
    let elsewhere: Vec<CalendarEvent> = moved
        .iter()
        .map(|e| {
            if e.id == 102 {
                CalendarEvent {
                    plan_workout_id: Some(3),
                    ..e.clone()
                }
            } else {
                e.clone()
            }
        })
        .collect();

    let dropped_report = PlanVerifier::verify_move(&move_input_with(dropped));
    let link = single(&dropped_report, CheckNames::EVENT_LINK);
    assert_eq!(
        &CheckResult {
            name: CheckNames::EVENT_LINK.to_string(),
            status: CheckStatus::Info,
            detail: "plan link dropped; matched by event id".to_string(),
        },
        link
    );
    assert!(dropped_report.passed(), "{:?}", dropped_report.failing());
    let deviation = deviation(
        2,
        day_of(2),
        "Limited day",
        None,
        "Short lunch run",
        BTreeMap::new(),
    );
    let with_deviation = |input: MoveVerificationInput| MoveVerificationInput {
        base: VerificationInput {
            accepted_deviations: vec![deviation.clone()],
            ..input.base.clone()
        },
        ..input
    };
    let relinked = with_deviation(move_input_with(elsewhere));
    assert_eq!(
        Some(&CheckStatus::Fail),
        statuses(&relinked).get(CheckNames::EVENT_LINK)
    );
    let misplaced = with_deviation(move_input(
        moved_events(),
        true,
        moved_to(2, 3),
        BTreeMap::new(),
    ));
    assert_eq!(
        Some(&CheckStatus::Fail),
        statuses(&misplaced).get(CheckNames::MOVE_WORKOUT)
    );
}

#[test]
fn move_ac_103_two_events_of_one_plan_workout_fail_duplicate_event_one_found_by_its_link_and_the_map_counts_once(
) {
    let moved = moved_events();
    let second = CalendarEvent::new(900, CalendarEvent::WORKOUT, day_of(2), "Again", None, None);

    assert_eq!(
        Some(&CheckStatus::Pass),
        statuses(&move_input(
            moved.clone(),
            true,
            moved_to(2, 2),
            BTreeMap::from([(102, 2)])
        ))
        .get(CheckNames::DUPLICATE_EVENT)
    );
    let mut both = moved;
    both.push(second);
    let duplicate = PlanVerifier::verify_move(&move_input(
        both,
        true,
        moved_to(2, 2),
        BTreeMap::from([(900, 2)]),
    ));
    let check = single(&duplicate, CheckNames::DUPLICATE_EVENT);
    assert_eq!(CheckStatus::Fail, check.status);
    assert!(
        check.detail.contains("workout 2 has events 102, 900"),
        "{}",
        check.detail
    );
}

#[test]
fn move_c_cor_5_a_check_failing_only_on_what_failed_before_the_move_is_info_one_with_a_new_problem_still_fails(
) {
    let stale = CalendarEvent::new(
        900,
        CalendarEvent::WORKOUT,
        day_of(2),
        "Old session",
        Some(FOLDER_ID),
        Some(99),
    );
    let moved = moved_events();
    let before = |input: MoveVerificationInput| {
        let mut before_events = events_for(&plan());
        before_events.push(stale.clone());
        MoveVerificationInput {
            before_workouts: Some(plan()),
            before_events: Some(before_events),
            ..input
        }
    };
    let plus_stale = |events: Vec<CalendarEvent>| {
        let mut events = events;
        events.push(stale.clone());
        events
    };

    let kept = PlanVerifier::verify_move(&before(move_input_with(plus_stale(moved.clone()))));
    let calendar = single(&kept, CheckNames::CALENDAR);
    assert_eq!(CheckStatus::Info, calendar.status);
    assert_eq!(
        format!("pre-existing: stale 'Old session' on {}", day_of(2)),
        calendar.detail
    );
    assert!(kept.passed(), "{:?}", kept.failing());

    // The moved event read back elsewhere adds a problem the plan did not have before.
    let lost = plus_stale(moved.iter().filter(|e| e.id != 102).cloned().collect());
    assert_eq!(
        Some(&CheckStatus::Fail),
        statuses(&before(move_input_with(lost))).get(CheckNames::CALENDAR)
    );
    // Without the plan as read before, nothing is held as pre-existing.
    assert_eq!(
        Some(&CheckStatus::Fail),
        statuses(&move_input_with(plus_stale(moved))).get(CheckNames::CALENDAR)
    );
}

#[test]
fn move_c_rr_2_a_problem_the_move_caused_stays_fail_though_its_text_matches_part_of_a_pre_existing_problems_name(
) {
    let race_date = day_of(RACE_DAY);
    let plan = plan();
    // A name holding the detail's own separator: its text, split on "; ", ends as the new problem's text does.
    let old = PlanWorkout {
        id: 100,
        day: RACE_DAY,
        name: format!("Old; missing 'Target' on {race_date}"),
        ..plan[0].clone()
    };
    let target = PlanWorkout {
        id: 101,
        day: RACE_DAY,
        name: format!("Target' on {race_date}"),
        ..plan[0].clone()
    };
    let concat = |parts: &[&[PlanWorkout]]| -> Vec<PlanWorkout> {
        parts.iter().flat_map(|p| p.iter().cloned()).collect()
    };
    let after = concat(&[
        &moved_to(2, 2),
        std::slice::from_ref(&old),
        std::slice::from_ref(&target),
    ]);
    // Before the move only the old item's event was missing; after it, the target's is missing too.
    let input = {
        let it = move_input(moved_events(), true, after, BTreeMap::new());
        MoveVerificationInput {
            base: VerificationInput {
                scope: after_move(0, day_of(1), race_date),
                ..it.base.clone()
            },
            before_workouts: Some(concat(&[
                &plan,
                std::slice::from_ref(&old),
                std::slice::from_ref(&target),
            ])),
            before_events: Some(events_for(&concat(&[&plan, std::slice::from_ref(&target)]))),
            ..it
        }
    };

    let report = PlanVerifier::verify_move(&input);
    let calendar = single(&report, CheckNames::CALENDAR);
    assert_eq!(CheckStatus::Fail, calendar.status, "{}", calendar.detail);
    // The old item alone, missing before and after, is still held as pre-existing.
    let kept = MoveVerificationInput {
        base: VerificationInput {
            future_events: Some(events_for(&concat(&[
                &moved_to(2, 2),
                std::slice::from_ref(&target),
            ]))),
            ..input.base.clone()
        },
        ..input.clone()
    };
    assert_eq!(
        Some(&CheckStatus::Info),
        statuses(&kept).get(CheckNames::CALENDAR)
    );
}
