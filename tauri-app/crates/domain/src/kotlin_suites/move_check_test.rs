//! Mirrors `MoveCheckTest.kt`: the pure move check (move SPEC AC 30–64) on synthetic plans from
//! Mon 7 Dec 2026, the race on Sun 28 Mar 2027, with the DeleteCheck cases it holds.
//!
//! `MoveCheckCommonTest.kt`'s one case is already mirrored at
//! `move_check.rs:tests::a_swap_preserves_slots_and_a_completed_run_blocks_changes_today`.

use std::collections::{BTreeMap, BTreeSet};

use indexmap::{IndexMap, IndexSet};

use chrono::{Duration, NaiveDate, Weekday};

use crate::accepted_deviation::AcceptedDeviation;
use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availability::Availability;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::week_index_from;
use crate::calendar_span::CalendarSpan;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::{FIVE_K_M, HALF_MARATHON_M, METERS_PER_MILE, SECONDS_PER_MINUTE, TEN_K_M};
use crate::delete_check::{self, DeleteCheckInput};
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::move_check::{
    self, MoveChange, MoveCheckInput, MoveCheckResult, MoveViolation, MoveWeekVolume,
};
use crate::plan_availability::PlanAvailability;
use crate::plan_deviations::PlanDeviations;
use crate::plan_fixtures;
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator;
use crate::plan_type::PlanType;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::ProgressionBasis;
use crate::revisable::Revisable;
use crate::rule::Rule;
use crate::rule_fixtures::{
    d_bands, danjels, easy_mi, easy_min, i_rep, long_mi, mi, session, singles, singles_session,
    t_rep, workout, FOLDER_ID,
};
use crate::rules_engine;
use crate::run_spike_guard::RunVolume;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::training_method::{method_for, MethodId, TrainingMethod};
use crate::week_levels::WeekLevels;
use crate::workout_classifier;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, StepIntensity, StepNode, WorkoutDoc,
};

const RACE_WEEK: i64 = 15;
const UNREACHED: f64 = 1e9;
const LONG_RUN_SHARE: &str = "Long run within its share of each week";

fn d(y: i32, m: u32, day: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
}

fn start() -> NaiveDate {
    d(2026, 12, 7)
}

fn race() -> NaiveDate {
    d(2027, 3, 28)
}

fn dec(day: u32) -> NaiveDate {
    d(2026, 12, day)
}

fn jan(day: u32) -> NaiveDate {
    d(2027, 1, day)
}

fn mar(day: u32) -> NaiveDate {
    d(2027, 3, day)
}

fn id(date: NaiveDate) -> i64 {
    (date - start()).num_days() + 1
}

fn leaf(step: LeafStep) -> Vec<StepNode> {
    vec![StepNode::Leaf(step)]
}

fn easy(miles: f64) -> Vec<StepNode> {
    leaf(easy_mi(miles, step_labels::EASY))
}

fn long(miles: f64) -> Vec<StepNode> {
    leaf(long_mi(miles))
}

fn easy_minutes(minutes: i32) -> Vec<StepNode> {
    leaf(easy_min(minutes, step_labels::EASY))
}

/// A workout on `date`; its id is its day plus one, so ids ascend with dates.
fn on(date: NaiveDate, steps: Vec<StepNode>, name: &str) -> PlanWorkout {
    let day = (date - start()).num_days() as i32;
    workout(day as i64 + 1, day, steps, name)
}

/// A Daniels week from `monday`: T session Tue, easy 5 mi Wed and Fri, easy 4 mi Sat, long 9 mi
/// Sun; Mon and Thu free.
fn daniels_week(monday: NaiveDate) -> Vec<PlanWorkout> {
    vec![
        on(
            monday + Duration::days(1),
            session(2, t_rep(1.0)),
            "Threshold",
        ),
        on(monday + Duration::days(2), easy(5.0), "Easy 5 mi"),
        on(monday + Duration::days(4), easy(5.0), "Easy 5 mi"),
        on(monday + Duration::days(5), easy(4.0), "Easy 4 mi"),
        on(monday + Duration::days(6), long(9.0), "Long Run 9 mi"),
    ]
}

/// A Singles week from `monday`: easy 50 min Mon, sub-T Tue, Thu and Sat, easy 40 min Wed, long 90
/// min Sun; Fri free.
fn singles_week(monday: NaiveDate) -> Vec<PlanWorkout> {
    vec![
        on(monday, easy_minutes(50), "Easy 50 min"),
        on(
            monday + Duration::days(1),
            singles_session(5, 6),
            "Sub-T Tue",
        ),
        on(monday + Duration::days(2), easy_minutes(40), "Easy 40 min"),
        on(
            monday + Duration::days(3),
            singles_session(5, 6),
            "Sub-T Thu",
        ),
        on(
            monday + Duration::days(5),
            singles_session(5, 6),
            "Sub-T Sat",
        ),
        on(
            monday + Duration::days(6),
            leaf(easy_min(90, step_labels::LONG)),
            "Long Run 90 min",
        ),
    ]
}

fn classify_in(
    folder: FolderSnapshot,
    workouts: Vec<PlanWorkout>,
    method: &TrainingMethod,
    race_date: Option<NaiveDate>,
    requested_start: Option<NaiveDate>,
) -> AnalysedPlan {
    workout_classifier::classify(
        &folder,
        &workouts,
        method,
        race_date,
        &workout_classifier::labelled_paces(&workouts),
        requested_start,
        false,
        DistanceUnit::MI,
        false,
    )
}

fn folder(name: &str, start_date: NaiveDate) -> FolderSnapshot {
    FolderSnapshot {
        id: FOLDER_ID,
        name: name.to_string(),
        start_date: Some(start_date),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    }
}

fn classify(
    mut workouts: Vec<PlanWorkout>,
    method: &TrainingMethod,
    race_date: Option<NaiveDate>,
    requested_start: Option<NaiveDate>,
) -> AnalysedPlan {
    workouts.sort_by_key(|w| w.day);
    classify_in(
        folder("Winter", start()),
        workouts,
        method,
        race_date,
        requested_start,
    )
}

fn race_step(distance_m: f64) -> Vec<StepNode> {
    leaf(LeafStep::new(
        Some(step_labels::RACE),
        None,
        Some(distance_m),
        Some(DistanceUnit::KM),
        d_bands().t,
        StepIntensity::Interval,
    ))
}

/// `week` for each of the 15 weeks before race week, then a race week holding only the 10K on Sun
/// 28 Mar 2027.
fn race_plan_with(
    method: &TrainingMethod,
    week: impl Fn(NaiveDate) -> Vec<PlanWorkout>,
    extra: Vec<PlanWorkout>,
) -> AnalysedPlan {
    let mut workouts: Vec<PlanWorkout> = (0..RACE_WEEK)
        .flat_map(|w| week(start() + Duration::weeks(w)))
        .collect();
    workouts.push(on(race(), race_step(TEN_K_M), "Race 10K"));
    workouts.extend(extra);
    classify(workouts, method, Some(race()), Some(start()))
}

fn race_plan() -> AnalysedPlan {
    race_plan_with(&danjels(), daniels_week, vec![])
}

fn race_plan_extra(extra: Vec<PlanWorkout>) -> AnalysedPlan {
    race_plan_with(&danjels(), daniels_week, extra)
}

/// Levels no week reaches, so rule 1 judges only the ceiling.
fn no_rise() -> WeekLevels {
    WeekLevels::new(UNREACHED, vec![UNREACHED; RACE_WEEK as usize + 1])
}

/// The 10K taper the plan was built with, as its record stores it.
fn intent() -> PlanIntent {
    PlanIntent {
        taper_weeks: Some(danjels().taper_shape(TEN_K_M, mi(28.0)).weeks() as i32),
        levels: Some(no_rise()),
        ..PlanIntent::NONE
    }
}

fn base_intent() -> PlanIntent {
    PlanIntent {
        plan_type: PlanType::Base,
        ..PlanIntent::NONE
    }
}

fn input_on(
    plan: &AnalysedPlan,
    source: NaiveDate,
    destination: NaiveDate,
    today: NaiveDate,
) -> MoveCheckInput {
    MoveCheckInput {
        plan: plan.clone(),
        source_workout_id: id(source),
        destination,
        today,
        time_zone_valid: true,
        completed_run_today: false,
        calendar_spans: vec![],
        race_events: vec![],
        race_date: Some(race()),
        intent: intent(),
        external: false,
        runs_per_week: 5,
        effective_ceiling: None,
        // A run the day before the plan longer than any of its runs, so the spike guard holds none
        // of them until a test gives its own recent runs.
        basis: ProgressionBasis {
            recent_runs: vec![RunVolume {
                date: start() - Duration::days(1),
                volume: 100.0 * METERS_PER_MILE,
            }],
            ..Default::default()
        },
    }
}

fn input(plan: &AnalysedPlan, source: NaiveDate, destination: NaiveDate) -> MoveCheckInput {
    input_on(plan, source, destination, start())
}

fn check(input: &MoveCheckInput) -> MoveCheckResult {
    move_check::check(input)
}

fn labels(result: &MoveCheckResult) -> Vec<String> {
    result.violations.iter().map(|v| v.label.clone()).collect()
}

fn labelled<'a>(result: &'a MoveCheckResult, label: &str) -> Vec<&'a MoveViolation> {
    result
        .violations
        .iter()
        .filter(|v| v.label == label)
        .collect()
}

fn mondays(result: &MoveCheckResult, label: &str) -> Vec<Option<NaiveDate>> {
    labelled(result, label)
        .iter()
        .map(|v| v.week_monday)
        .collect()
}

fn single(violations: Vec<&MoveViolation>) -> &MoveViolation {
    assert_eq!(1, violations.len(), "{violations:?}");
    violations[0]
}

fn no_peaks(result: &MoveCheckResult) -> Vec<&MoveViolation> {
    result
        .violations
        .iter()
        .filter(|v| !v.label.starts_with("Volume peaks"))
        .collect()
}

#[allow(clippy::too_many_arguments)]
fn span_full(
    kind: SpanKind,
    date: NaiveDate,
    availability: Availability,
    name: &str,
    note: Option<&str>,
    cap_sec: Option<i32>,
    can_train_sports: Option<Vec<String>>,
) -> CalendarSpan {
    CalendarSpan {
        cap_sec,
        can_train_sports,
        ..CalendarSpan::new(
            1,
            kind,
            date,
            date,
            name,
            note.map(str::to_string),
            availability,
        )
    }
}

fn span(kind: SpanKind, date: NaiveDate) -> CalendarSpan {
    span_full(kind, date, Availability::Unavailable, "", None, None, None)
}

fn away_note(date: NaiveDate, note: &str) -> CalendarSpan {
    span_full(
        SpanKind::Away,
        date,
        Availability::Unavailable,
        "",
        Some(note),
        None,
        None,
    )
}

fn r_name(rule: Rule) -> &'static str {
    rule.check_name().expect("a rule-table check")
}

fn empty() -> Vec<String> {
    Vec::new()
}

#[test]
fn ac_30_a_destination_or_source_before_today_is_a_hard_block() {
    let plan = race_plan();

    assert_eq!(
        vec!["Dates before today can't be changed."],
        check(&input_on(&plan, dec(16), dec(10), dec(14))).hard_blocks
    );
    assert_eq!(
        vec!["Dates before today can't be changed."],
        check(&input_on(&plan, dec(9), dec(17), dec(14))).hard_blocks
    );
}

#[test]
fn ac_31_and_38_today_is_a_destination_and_a_source_until_the_athlete_has_run_today() {
    let plan = race_plan();
    let ran_today = "You've already run today; today's workout stays.";

    assert_eq!(empty(), check(&input(&plan, dec(9), dec(7))).hard_blocks);
    assert_eq!(
        vec![ran_today],
        check(&MoveCheckInput {
            completed_run_today: true,
            ..input(&plan, dec(9), dec(7))
        })
        .hard_blocks
    );
    assert_eq!(
        empty(),
        check(&input_on(&plan, dec(9), dec(10), dec(9))).hard_blocks
    );
    assert_eq!(
        vec![ran_today],
        check(&MoveCheckInput {
            completed_run_today: true,
            ..input_on(&plan, dec(9), dec(10), dec(9))
        })
        .hard_blocks
    );
}

#[test]
fn ac_32_and_33_a_lead_in_workout_moves_within_the_lead_in_or_into_full_week_1_never_before_the_requested_start(
) {
    let workouts = vec![
        on(dec(10), easy(4.0), "Easy 4 mi"),
        on(dec(12), easy(4.0), "Easy 4 mi"),
        on(dec(15), easy(5.0), "Easy 5 mi"),
        on(dec(20), long(8.0), "Long Run 8 mi"),
    ];
    let plan = classify(workouts, &danjels(), None, Some(dec(9)));
    let base = |source: NaiveDate, destination: NaiveDate| MoveCheckInput {
        race_date: None,
        intent: base_intent(),
        ..input(&plan, source, destination)
    };

    assert_eq!(
        vec!["Before the plan's start (Wed 9 Dec 2026)"],
        check(&base(dec(10), dec(8))).hard_blocks
    );
    assert_eq!(empty(), check(&base(dec(10), dec(11))).hard_blocks);
    assert_eq!(empty(), check(&base(dec(12), dec(14))).hard_blocks);
    // AC 34: a plan without a race ends on its last workout.
    assert_eq!(
        vec!["After the plan's end (Sun 20 Dec 2026)"],
        check(&base(dec(15), dec(21))).hard_blocks
    );
}

#[test]
fn a_long_run_moved_past_its_30_day_reference_to_after_a_short_run_breaks_the_spike_guard_and_moved_back_does_not(
) {
    // A 6 mi run the day before the plan covers the 7 mi long run on 13 Dec. Moved to 8 Jan, 33
    // days on, only the 3 mi run of 6 Jan is in the 30 days before it, and 7 mi is over its 3.9 mi
    // limit.
    let workouts = vec![
        on(dec(7), easy(3.0), "Easy 3 mi"),
        on(dec(13), long(7.0), "Long Run 7 mi"),
        on(jan(6), easy(3.0), "Easy 3 mi"),
        on(jan(10), easy(3.0), "Easy 3 mi"),
    ];
    let plan = classify(workouts, &danjels(), None, Some(start()));
    let mv = |destination: NaiveDate| {
        check(&MoveCheckInput {
            race_date: None,
            intent: base_intent(),
            basis: ProgressionBasis {
                recent_runs: vec![RunVolume {
                    date: dec(6),
                    volume: mi(6.0),
                }],
                ..Default::default()
            },
            ..input(&plan, dec(13), destination)
        })
    };

    let result = mv(jan(8));
    let spike = single(labelled(&result, r_name(Rule::R9)));
    assert_eq!(Some(jan(4)), spike.week_monday);
    assert!(!labels(&mv(dec(12))).contains(&r_name(Rule::R9).to_string()));
}

#[test]
fn an_in_progress_plans_runs_before_today_count_toward_the_spike_guard_of_a_moved_run() {
    // The check reads no activities and the record stores no recent runs: the 7 mi long run of 13
    // Dec, before today, stands in for what was run, so the 7.5 mi long run moved from 20 to 21 Dec
    // is within its 9.1 mi limit, not over 1.3 times the 4 mi run of 19 Dec.
    let workouts = vec![
        on(dec(8), easy(3.0), "Easy 3 mi"),
        on(dec(13), long(7.0), "Long Run 7 mi"),
        on(dec(16), easy(3.0), "Easy 3 mi"),
        on(dec(19), easy(4.0), "Easy 4 mi"),
        on(dec(20), long(7.5), "Long Run 7.5 mi"),
        on(dec(23), easy(3.0), "Easy 3 mi"),
    ];
    let plan = classify(workouts, &danjels(), None, Some(start()));
    let moved = check(&MoveCheckInput {
        race_date: None,
        intent: base_intent(),
        basis: ProgressionBasis::default(),
        ..input_on(&plan, dec(20), dec(21), dec(16))
    });

    assert!(
        !labels(&moved).contains(&r_name(Rule::R9).to_string()),
        "{:?}",
        labels(&moved)
    );
}

#[test]
fn ac_34_to_36_the_race_plan_ends_on_race_day_which_is_fixed_as_is_every_race_a_race_b_and_race_c_day(
) {
    let plan = race_plan();

    assert_eq!(
        vec!["After the plan's end (Sun 28 Mar 2027)"],
        check(&input(&plan, mar(20), mar(29))).hard_blocks
    );
    assert_eq!(
        vec!["The race is fixed."],
        check(&input(&plan, mar(20), race())).hard_blocks
    );
    assert_eq!(
        vec!["The race is fixed."],
        check(&input(&plan, race(), mar(25))).hard_blocks
    );
    let tune_up = CalendarEvent::new(5, "RACE_B", dec(17), "Half tune-up", None, None);
    assert_eq!(
        vec!["Race day (Half tune-up)"],
        check(&MoveCheckInput {
            race_events: vec![tune_up],
            ..input(&plan, dec(16), dec(17))
        })
        .hard_blocks
    );
}

#[test]
fn ac_37_a_day_already_holding_two_workouts_is_a_hard_block_and_lays_out_no_plan() {
    let doubled = vec![
        PlanWorkout {
            id: 9001,
            folder_id: FOLDER_ID,
            day: 3,
            name: "AM".to_string(),
            description: None,
            doc: Some(WorkoutDoc { steps: easy(3.0) }),
        },
        PlanWorkout {
            id: 9002,
            folder_id: FOLDER_ID,
            day: 3,
            name: "PM".to_string(),
            description: None,
            doc: Some(WorkoutDoc { steps: easy(3.0) }),
        },
    ];

    let result = check(&input(&race_plan_extra(doubled), dec(9), dec(10)));

    assert_eq!(
        vec!["That day has more than one workout; choose another day."],
        result.hard_blocks
    );
    assert!(result.resulting_plan.is_none());
}

#[test]
fn an_unknown_time_zone_a_workout_not_in_the_plan_or_a_folder_without_a_start_is_a_hard_block_never_a_throw(
) {
    let plan = race_plan();

    let no_zone = check(&MoveCheckInput {
        time_zone_valid: false,
        ..input(&plan, dec(9), dec(10))
    });
    assert_eq!(
        vec!["Set your time zone in intervals.icu to move workouts."],
        no_zone.hard_blocks
    );
    assert!(no_zone.resulting_plan.is_none());
    assert_eq!(
        vec!["That workout is not in this plan."],
        check(&MoveCheckInput {
            source_workout_id: 1,
            ..input(&plan, dec(9), dec(10))
        })
        .hard_blocks
    );
    let mut no_start = plan.clone();
    no_start.folder.start_date = None;
    assert_eq!(
        vec!["This plan's folder has no start date."],
        check(&input(&no_start, dec(9), dec(10))).hard_blocks
    );
}

#[test]
fn ac_39_to_41_an_unavailable_away_period_or_span_is_an_unavailable_day_named_by_its_note_and_normal_is_nothing(
) {
    let plan = race_plan();
    let mv = input(&plan, dec(16), dec(17));
    let with = |spans: Vec<CalendarSpan>| {
        check(&MoveCheckInput {
            calendar_spans: spans,
            ..mv.clone()
        })
    };

    let ski_result = with(vec![away_note(dec(17), "Ski trip")]);
    let ski = single(ski_result.violations.iter().collect());
    assert_eq!("Unavailable day", ski.label);
    assert!(
        ski.reason.contains("Ski trip") && ski.reason.contains("Thu 17 Dec 2026"),
        "{}",
        ski.reason
    );
    let away_result = with(vec![span(SpanKind::Away, dec(17))]);
    let away = single(away_result.violations.iter().collect());
    assert!(away.reason.contains("Away"), "{}", away.reason);
    let flu_result = with(vec![span_full(
        SpanKind::Sick,
        dec(17),
        Availability::Unavailable,
        "Flu",
        None,
        None,
        None,
    )]);
    let flu = single(flu_result.violations.iter().collect());
    assert_eq!("Unavailable day", flu.label);
    assert!(flu.reason.contains("Flu"), "{}", flu.reason);
    let ride = span_full(
        SpanKind::Holiday,
        dec(17),
        Availability::Limited,
        "Bike tour",
        None,
        None,
        Some(vec!["Ride".to_string()]),
    );
    assert_eq!(vec!["Unavailable day"], labels(&with(vec![ride])));
    let normal = span_full(
        SpanKind::Holiday,
        dec(17),
        Availability::Normal,
        "Home",
        None,
        None,
        None,
    );
    assert_eq!(Vec::<MoveViolation>::new(), with(vec![normal]).violations);
}

#[test]
fn ac_42_a_session_or_long_run_onto_a_dated_limited_span_or_a_stored_limited_weekday_is_a_limited_day(
) {
    let plan = race_plan();
    let limited = vec![span_full(
        SpanKind::Holiday,
        dec(17),
        Availability::Limited,
        "Trip",
        None,
        Some(3600),
        None,
    )];

    assert_eq!(
        vec!["Limited day"],
        labels(&check(&MoveCheckInput {
            calendar_spans: limited.clone(),
            ..input(&plan, dec(15), dec(17))
        }))
    );
    assert_eq!(
        vec!["Limited day"],
        labels(&check(&MoveCheckInput {
            calendar_spans: limited,
            ..input(&plan, dec(20), dec(17))
        }))
    );
    let thursdays = PlanIntent {
        limited_weekdays: BTreeMap::from([(Weekday::Thu.num_days_from_monday(), None)]),
        ..intent()
    };
    assert_eq!(
        vec!["Limited day"],
        labels(&check(&MoveCheckInput {
            intent: thursdays,
            ..input(&plan, dec(15), dec(17))
        }))
    );
}

fn singles_plan(weeks: i64) -> AnalysedPlan {
    classify(
        (0..weeks)
            .flat_map(|w| singles_week(start() + Duration::weeks(w)))
            .collect(),
        &singles(),
        None,
        None,
    )
}

#[test]
fn ac_43_and_44_an_easy_run_onto_a_limited_day_breaks_only_a_cap_sized_in_the_methods_unit() {
    let plan = singles_plan(2);
    let capped = vec![span_full(
        SpanKind::Holiday,
        dec(11),
        Availability::Limited,
        "Trip",
        None,
        Some(45 * SECONDS_PER_MINUTE),
        None,
    )];
    let uncapped = vec![span_full(
        SpanKind::Holiday,
        dec(11),
        Availability::Limited,
        "Trip",
        None,
        None,
        None,
    )];
    let singles_move = |source: NaiveDate, spans: Vec<CalendarSpan>| MoveCheckInput {
        race_date: None,
        intent: base_intent(),
        runs_per_week: 6,
        calendar_spans: spans,
        ..input(&plan, source, dec(11))
    };

    let over_result = check(&singles_move(dec(7), capped.clone()));
    let over = single(over_result.violations.iter().collect());
    assert_eq!("Limited day", over.label);
    assert!(over.reason.contains("45 min"), "{}", over.reason);
    assert_eq!(
        Vec::<MoveViolation>::new(),
        check(&singles_move(dec(9), capped)).violations
    );
    assert_eq!(
        Vec::<MoveViolation>::new(),
        check(&singles_move(dec(7), uncapped)).violations
    );
}

#[test]
fn ac_45_to_48_a_moved_session_or_long_run_next_to_another_across_sunday_to_monday_is_back_to_back()
{
    let plan = race_plan();

    // The week-3 session onto Mon 14 Dec: after Sun 13's long run and before Tue 15's session.
    let both_result = check(&input(&plan, dec(22), dec(14)));
    let both = labelled(&both_result, "Back-to-back hard days");
    assert_eq!(2, both.len());
    assert!(
        both[0].reason.contains("Long Run 9 mi on Sun 13 Dec 2026"),
        "{}",
        both[0].reason
    );
    assert!(
        both[1].reason.contains("Threshold on Tue 15 Dec 2026"),
        "{}",
        both[1].reason
    );
    // The long run of Sun 13 Dec onto Mon 14 Dec: before Tue 15's session.
    let long_result = check(&input(&plan, dec(13), dec(14)));
    let long_reasons: Vec<String> = labelled(&long_result, "Back-to-back hard days")
        .iter()
        .map(|v| v.reason.clone())
        .collect();
    assert_eq!(
        vec!["Long Run 9 mi on Mon 14 Dec 2026 and Threshold on Tue 15 Dec 2026"],
        long_reasons
    );
}

#[test]
fn ac_49_and_50_adjacency_of_workouts_that_did_not_move_and_an_easy_run_moved_next_to_a_hard_day_are_never_reported(
) {
    let singles_plan = singles_plan(2);
    let swap = MoveCheckInput {
        race_date: None,
        intent: base_intent(),
        runs_per_week: 6,
        ..input(&singles_plan, dec(7), dec(9))
    };

    assert_eq!(Vec::<MoveViolation>::new(), check(&swap).violations);
    assert_eq!(
        Vec::<MoveViolation>::new(),
        check(&input(&race_plan(), dec(16), dec(14))).violations
    );
}

#[test]
fn ac_51_and_56_a_session_into_a_week_at_its_quality_maximum_lists_the_rule_table_violation_for_that_week(
) {
    // The 10K peaks the week before race week, so the moved session also lifts its week above the
    // peak (rule 5).
    let result = check(&input(&race_plan(), dec(22), dec(17)));
    let violation = single(no_peaks(&result));

    assert_eq!(
        "No more quality sessions than the week allows",
        violation.label
    );
    assert_eq!(Some(dec(14)), violation.week_monday);
    assert!(
        violation.reason.contains("Mon 14 Dec 2026"),
        "{}",
        violation.reason
    );
}

#[test]
fn qa_22_a_rule_table_violations_line_names_its_week_and_the_figures_behind_it() {
    let result = check(&input(&race_plan(), dec(22), dec(17)));
    let violation = single(no_peaks(&result));
    let rest = violation
        .reason
        .strip_prefix("In the week of Mon 14 Dec 2026")
        .unwrap_or(&violation.reason);
    assert!(
        rest.chars().any(|c| c.is_ascii_digit()),
        "{}",
        violation.reason
    );

    assert_eq!(
        "In the week of Mon 14 Dec 2026",
        move_check::violation_line(Some(dec(14)), &[])
    );
    assert_eq!(
        "Across the plan's weeks",
        move_check::violation_line(None, &[])
    );
    assert_eq!(
        "Week of Mon 8 Feb plans 48.2 mi, over the 37.5 mi ceiling",
        move_check::violation_line(
            Some(dec(14)),
            &["Week of Mon 8 Feb plans 48.2 mi, over the 37.5 mi ceiling: the easy runs share the cut"
                .to_string()],
        )
    );
}

#[test]
fn ac_57_a_rule_the_current_plan_already_breaks_in_that_week_lists_no_violation() {
    let second = on(dec(14), session(2, t_rep(1.0)), "Second session");

    assert_eq!(
        Vec::<MoveViolation>::new(),
        check(&input(&race_plan_extra(vec![second]), dec(22), dec(17))).violations
    );
}

#[test]
fn ac_56_and_57_a_rule_already_broken_in_one_week_still_lists_the_moves_new_finding_of_that_rule_in_another_week(
) {
    // The week of Mon 14 Dec already holds two sessions; Tue 29 Dec's session moves into the week
    // of Mon 21 Dec.
    let second = on(dec(14), session(2, t_rep(1.0)), "Second session");

    let result = check(&input(&race_plan_extra(vec![second]), dec(29), dec(24)));

    assert_eq!(vec![Some(dec(21))], mondays(&result, r_name(Rule::R6)));
}

#[test]
fn ac_51_a_singles_week_allows_two_sessions_at_up_to_5_runs_a_week_and_three_at_6_judged_at_each_boundary(
) {
    // Two sub-T sessions a week (Tue, Thu); Tue 15 Dec's moves onto Sat 12 Dec's easy run, a third
    // in that week.
    let week = |monday: NaiveDate| {
        singles_week(monday)
            .into_iter()
            .map(|w| {
                if w.name == "Sub-T Sat" {
                    on(monday + Duration::days(5), easy_minutes(50), "Easy 50 min")
                } else {
                    w
                }
            })
            .collect::<Vec<_>>()
    };
    let plan = classify(
        (0..3)
            .flat_map(|w| week(start() + Duration::weeks(w)))
            .collect(),
        &singles(),
        None,
        None,
    );
    let base = MoveCheckInput {
        race_date: None,
        intent: PlanIntent {
            plan_type: PlanType::Base,
            levels: Some(no_rise()),
            ..PlanIntent::NONE
        },
        ..input(&plan, dec(15), dec(12))
    };
    let mv = |runs: i32| {
        check(&MoveCheckInput {
            runs_per_week: runs,
            ..base.clone()
        })
    };
    let quality = r_name(Rule::R6);

    assert_eq!(vec![Some(dec(7))], mondays(&mv(5), quality));
    assert!(labelled(&mv(6), quality).is_empty());
}

#[test]
fn ac_56_an_easy_run_moved_out_of_a_week_that_lifts_its_session_over_the_zone_cap_lists_the_quality_cap_rule_for_that_week(
) {
    // 2.5 mi at T in a 27.5 mi week is 9.1%; without Wed 16 Dec's 5 mi run it is 11.1%, over
    // Daniels' 10% cap.
    let week = |monday: NaiveDate| {
        daniels_week(monday)
            .into_iter()
            .map(|w| {
                if w.name == "Threshold" {
                    PlanWorkout {
                        doc: Some(WorkoutDoc {
                            steps: session(2, t_rep(1.25)),
                        }),
                        ..w
                    }
                } else {
                    w
                }
            })
            .collect::<Vec<_>>()
    };

    let result = check(&input(
        &race_plan_with(&danjels(), week, vec![]),
        dec(16),
        dec(24),
    ));

    assert_eq!(vec![Some(dec(14))], mondays(&result, r_name(Rule::R3)));
}

#[test]
fn ac_56_an_interval_session_moved_into_the_three_weeks_before_race_week_lists_the_no_interval_rule_for_that_week(
) {
    // Thu 25 Feb's I session, in the fourth week before race week, onto the free Thu 4 Mar, in the
    // third.
    let intervals = on(d(2027, 2, 25), session(4, i_rep(1.0)), "Intervals");

    let result = check(&input(
        &race_plan_extra(vec![intervals]),
        d(2027, 2, 25),
        mar(4),
    ));

    assert_eq!(vec![Some(mar(1))], mondays(&result, r_name(Rule::R4)));
}

#[test]
fn a_folder_starting_on_a_thursday_keys_its_week_volumes_and_rule_table_violations_by_the_same_calendar_mondays(
) {
    let thursday = dec(10);
    let external = |date: NaiveDate, steps: Vec<StepNode>, name: &str| {
        let day = (date - thursday).num_days() as i32;
        workout(day as i64 + 1, day, steps, name)
    };
    let workouts = vec![
        external(dec(14), easy(5.0), "Easy 5 mi"),
        external(dec(15), easy(5.0), "Easy 5 mi"),
        external(dec(20), long(9.0), "Long Run 9 mi"),
        external(dec(22), easy(5.0), "Easy 5 mi"),
        external(dec(28), easy(5.0), "Easy 5 mi"),
    ];
    let plan = classify_in(
        folder("External", thursday),
        workouts,
        &danjels(),
        None,
        None,
    );
    // Tue 22 Dec's run onto Wed 16 Dec lifts the folder week from Thu 10 Dec to 15 mi, over its 14
    // mi ceiling.
    let mv = MoveCheckInput {
        source_workout_id: (dec(22) - thursday).num_days() + 1,
        race_date: None,
        intent: PlanIntent::NONE,
        external: true,
        effective_ceiling: Some(mi(14.0)),
        basis: ProgressionBasis {
            current_volume: Some(mi(40.0)),
            recent_longest_run: Some(mi(12.0)),
            ..Default::default()
        },
        ..input(&plan, dec(22), dec(16))
    };

    let result = check(&mv);

    // Mon 14 to Sun 20 Dec holds 19 mi, then 24; Mon 21 to Sun 27 Dec 5 mi, then none.
    assert_eq!(
        vec![dec(14), dec(21)],
        result
            .week_volumes
            .iter()
            .map(|w| w.monday)
            .collect::<Vec<_>>()
    );
    let expected = [mi(19.0), mi(24.0), mi(5.0), 0.0];
    let actual: Vec<f64> = result
        .week_volumes
        .iter()
        .flat_map(|w| [w.before, w.after])
        .collect();
    assert_eq!(expected.len(), actual.len());
    for (e, a) in expected.iter().zip(&actual) {
        assert!((e - a).abs() <= 1e-6, "{e} vs {a}");
    }
    let ceiling = mondays(&result, r_name(Rule::R1));
    assert_eq!(vec![Some(dec(14))], ceiling);
    assert!(ceiling.iter().all(|monday| result
        .week_volumes
        .iter()
        .any(|w| Some(w.monday) == *monday)));
}

#[test]
fn ac_52_and_63_a_session_into_a_stored_down_week_is_a_down_week_violation_but_not_for_an_external_plan(
) {
    let down_week_1 = PlanIntent {
        down_week_indexes: BTreeSet::from([1]),
        limited_weekdays: BTreeMap::from([(Weekday::Thu.num_days_from_monday(), None)]),
        ..intent()
    };
    let mv = MoveCheckInput {
        intent: down_week_1,
        ..input(&race_plan(), dec(22), dec(17))
    };
    let quality = r_name(Rule::R6);
    let not_quality = |result: &MoveCheckResult| {
        labels(result)
            .into_iter()
            .filter(|l| l != quality)
            .collect::<Vec<_>>()
    };

    assert_eq!(vec!["Limited day", "Down week"], not_quality(&check(&mv)));
    assert_eq!(
        empty(),
        not_quality(&check(&MoveCheckInput {
            external: true,
            ..mv.clone()
        }))
    );
}

fn has_taper(result: &MoveCheckResult) -> bool {
    labels(result).iter().any(|l| l == "Race taper")
}

#[test]
fn ac_53_a_daniels_session_within_4_days_of_the_race_is_in_the_race_taper_at_4_days_it_is_not() {
    let plan = race_plan();

    assert!(has_taper(&check(&input(&plan, mar(16), mar(25)))));
    assert!(!has_taper(&check(&input(&plan, mar(16), mar(24)))));
}

#[test]
fn ac_54_a_singles_session_the_day_before_the_race_is_in_the_race_taper_2_days_before_it_is_not() {
    let plan = race_plan_with(&singles(), singles_week, vec![]);
    let singles_move = |destination: NaiveDate| MoveCheckInput {
        runs_per_week: 6,
        ..input(&plan, mar(16), destination)
    };

    assert!(has_taper(&check(&singles_move(mar(27)))));
    assert!(!has_taper(&check(&singles_move(mar(26)))));
}

#[test]
fn ac_55_a_long_run_within_6_days_of_the_race_is_in_the_race_taper_at_6_days_it_is_not() {
    let plan = race_plan();

    assert!(has_taper(&check(&input(&plan, mar(21), mar(23)))));
    assert!(!has_taper(&check(&input(&plan, mar(21), mar(22)))));
}

#[test]
fn a_singles_5k_long_run_2_days_before_the_race_is_outside_the_race_taper_as_its_race_week_keeps_it_the_day_before_it_is_not(
) {
    let plan = race_plan_with(&singles(), singles_week, vec![]);
    let singles_move = |distance_m: f64, destination: NaiveDate| MoveCheckInput {
        runs_per_week: 6,
        intent: PlanIntent {
            race_week: Some(singles().race_week(distance_m)),
            ..intent()
        },
        ..input(&plan, mar(21), destination)
    };

    assert!(!has_taper(&check(&singles_move(FIVE_K_M, mar(26)))));
    assert!(has_taper(&check(&singles_move(FIVE_K_M, mar(27)))));
    // A 10K's race week keeps no long run, so the method's 6 days hold.
    assert!(has_taper(&check(&singles_move(TEN_K_M, mar(26)))));
}

/// Daniels weeks as `weeks` lists their runs: Tue, Wed and Fri easy runs, then the Sun long run,
/// last.
fn weeks(weeks: &[&[f64]]) -> AnalysedPlan {
    let easy_days = [1i64, 2, 4];
    let workouts = weeks
        .iter()
        .enumerate()
        .flat_map(|(w, runs)| {
            let monday = start() + Duration::weeks(w as i64);
            let (last, easy_runs) = runs.split_last().expect("a long run");
            let mut week: Vec<PlanWorkout> = easy_runs
                .iter()
                .enumerate()
                .map(|(i, miles)| on(monday + Duration::days(easy_days[i]), easy(*miles), "Easy"))
                .collect();
            week.push(on(monday + Duration::days(6), long(*last), "Long Run"));
            week
        })
        .collect();
    classify(workouts, &danjels(), None, None)
}

fn base_input(plan: &AnalysedPlan, source: NaiveDate, destination: NaiveDate) -> MoveCheckInput {
    MoveCheckInput {
        race_date: None,
        intent: PlanIntent {
            plan_type: PlanType::Base,
            levels: Some(no_rise()),
            ..PlanIntent::NONE
        },
        ..input(plan, source, destination)
    }
}

fn share_plan() -> AnalysedPlan {
    weeks(&[
        &[3.0, 10.0],
        &[8.0, 6.0, 6.0, 10.0],
        &[3.0, 10.0],
        &[8.0, 6.0, 6.0, 10.0],
        &[8.0, 10.0],
    ])
}

#[test]
fn ac_58_a_week_left_with_too_short_a_share_for_its_long_run_its_exceptions_used_lists_the_long_run_rule_for_that_week(
) {
    // Weeks 0 and 2 already take both exceptions; week 3 is long 10 mi with easy 8, 6 and 6 mi.
    let plan = share_plan();

    // Fri 1 Jan's 6 mi run into Thu 7 Jan's week.
    let result = check(&base_input(&plan, jan(1), jan(7)));

    assert_eq!(vec![Some(dec(28))], mondays(&result, LONG_RUN_SHARE));
}

#[test]
fn ac_59_a_swap_that_ends_a_two_run_weeks_even_split_lists_the_long_run_rule_for_that_week() {
    let plan = weeks(&[
        &[3.0, 10.0],
        &[8.0, 6.0, 6.0, 10.0],
        &[3.0, 10.0],
        &[5.0, 5.0],
        &[4.0, 5.0],
    ]);

    // Tue 29 Dec's 5 mi easy run swaps with Tue 5 Jan's 4 mi one.
    let result = check(&base_input(&plan, dec(29), jan(5)));

    assert_eq!(vec![Some(dec(28))], mondays(&result, LONG_RUN_SHARE));
}

/// The deletion of `date`'s workout from `plan`, checked as [`base_input`] checks a move.
fn deletion(plan: &AnalysedPlan, date: NaiveDate, today: NaiveDate) -> DeleteCheckInput {
    let mv = base_input(plan, date, date);
    DeleteCheckInput {
        plan: plan.clone(),
        workout_id: id(date),
        today,
        completed_run_today: false,
        race_date: None,
        intent: mv.intent,
        external: false,
        runs_per_week: 5,
        effective_ceiling: None,
        basis: ProgressionBasis::default(),
    }
}

/// An analysis of `plan` as the Kotlin tests build it, its other fields at their defaults.
fn analysis(
    plan: AnalysedPlan,
    race_date: Option<NaiveDate>,
    plan_basis: Option<ProgressionBasis>,
    plan_intent: PlanIntent,
) -> AnalysisInput {
    AnalysisInput {
        today: start(),
        plan: Some(plan),
        method_known: true,
        runs_per_week: 5,
        volume_ceiling: None,
        activities: vec![],
        activities_from: start(),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis: ProgressionBasis::default(),
        plan_basis,
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: None,
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent,
        revisable: Revisable::NotBuiltHere,
        realign_input: None,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

#[test]
fn availability_ac_88_to_90_a_deletion_shows_its_weeks_volume_with_and_without_it_and_each_rule_finding_new_without_it(
) {
    let plan = share_plan();

    // Fri 1 Jan's 6 mi run, as AC 58's move takes it out of the week of Mon 28 Dec.
    let result = delete_check::check(&deletion(&plan, jan(1), start()));

    assert_eq!(empty(), result.hard_blocks);
    assert_eq!(
        Some(MoveWeekVolume {
            monday: dec(28),
            before: mi(30.0),
            after: mi(24.0),
        }),
        result.week_volume
    );
    let share = single(
        result
            .violations
            .iter()
            .filter(|v| v.label == LONG_RUN_SHARE)
            .collect(),
    );
    assert_eq!(Some(dec(28)), share.week_monday);
    assert_eq!(
        Rule::R2.violation().expect("rule 2's problem"),
        share.problem
    );
    // Stored once accepted for a workout the finding is about, which stays in the plan.
    assert_eq!(1, share.workout_ids.len());
    let only = *share.workout_ids.iter().next().expect("one workout");
    assert!(share.targets.contains_key(&only) && only != id(jan(1)));
    // Week 0 already breaks the share, so leaving its 3 mi run out adds no finding there.
    assert_eq!(
        Vec::<MoveViolation>::new(),
        delete_check::check(&deletion(&plan, dec(8), start()))
            .violations
            .into_iter()
            .filter(|v| v.week_monday == Some(dec(7)))
            .collect::<Vec<_>>()
    );
}

#[test]
fn availability_ac_110_the_next_analysis_raises_no_suggestion_for_a_finding_a_deletion_accepted_while_its_workouts_stay(
) {
    // Week 3 takes the second long-run exception at 24 mi, so week 4 rises from it within the
    // build-rise cap and only rule 2 speaks for its long run (a rule 1 week card for a steeper rise
    // would cut that long run itself).
    let plan = weeks(&[
        &[3.0, 10.0],
        &[8.0, 6.0, 6.0, 10.0],
        &[6.0, 8.0, 10.0],
        &[8.0, 6.0, 6.0, 10.0],
        &[8.0, 10.0],
    ]);
    let deleted = id(jan(1));
    let result = delete_check::check(&deletion(&plan, jan(1), start()));
    let share = single(
        result
            .violations
            .iter()
            .filter(|v| v.label == LONG_RUN_SHARE)
            .collect(),
    );
    // As WorkoutDeleteService stores it: for its slot, on its date, with the reason "Deleted
    // workout".
    let without = classify(
        plan.workouts
            .iter()
            .map(|cw| cw.workout.clone())
            .filter(|w| w.id != deleted)
            .collect(),
        &danjels(),
        None,
        None,
    );
    let dates: BTreeMap<i64, NaiveDate> = without
        .workouts
        .iter()
        .map(|cw| (cw.workout.id, cw.date))
        .collect();
    let accepted: Vec<AcceptedDeviation> = share
        .workout_ids
        .iter()
        .map(|slot| AcceptedDeviation {
            workout_id: *slot,
            date: dates[slot],
            label: share.label.clone(),
            week_monday: share.week_monday,
            reason: PlanDeviations::DELETION_REASON.to_string(),
            targets: share.targets.clone().into_iter().collect(),
        })
        .collect();
    let input = analysis(
        without.clone(),
        None,
        None,
        PlanIntent {
            plan_type: PlanType::Base,
            levels: Some(no_rise()),
            ..PlanIntent::NONE
        },
    );
    let in_week = |input: &AnalysisInput| -> Vec<Suggestion> {
        rules_engine::analyse(input)
            .into_iter()
            .filter(|s| {
                s.rule_id == Rule::R2.id()
                    && s.target_workout_id
                        .is_some_and(|t| share.targets.contains_key(&t))
            })
            .collect()
    };

    assert!(
        !in_week(&input).is_empty(),
        "unaccepted, the finding is a suggestion"
    );
    assert!(in_week(&AnalysisInput {
        accepted_deviations: accepted,
        ..input.clone()
    })
    .is_empty());
    // The deleted workout's date is a rest day of the plan read: nothing is planned there.
    assert!(without.workouts.iter().all(|cw| cw.date != jan(1)));
}

#[test]
fn availability_ac_80_81_and_97_the_race_a_past_workout_and_todays_after_todays_run_are_blocked() {
    let plan = race_plan();

    assert_eq!(
        vec![move_check::RACE_FIXED],
        delete_check::check(&DeleteCheckInput {
            race_date: Some(race()),
            ..deletion(&plan, race(), start())
        })
        .hard_blocks
    );
    assert_eq!(
        vec![move_check::PAST],
        delete_check::check(&deletion(&plan, dec(9), dec(10))).hard_blocks
    );
    let today = deletion(&plan, dec(9), dec(9));
    assert_eq!(empty(), delete_check::check(&today).hard_blocks);
    assert_eq!(
        vec![move_check::RAN_TODAY],
        delete_check::check(&DeleteCheckInput {
            completed_run_today: true,
            ..today.clone()
        })
        .hard_blocks
    );
    assert_eq!(
        vec![move_check::NOT_IN_PLAN],
        delete_check::check(&deletion(&plan, dec(7), start())).hard_blocks
    );
}

fn ceiling_plan() -> AnalysedPlan {
    weeks(&[
        &[8.0, 7.0, 4.0, 9.0],
        &[8.0, 7.0, 4.0, 9.0],
        &[8.0, 7.0, 4.0, 9.0],
    ])
}

#[test]
fn ac_60_and_64_a_run_moved_into_a_week_up_to_its_stored_ceiling_lists_the_ceiling_rule_for_that_week_external_plans_too(
) {
    let plan = ceiling_plan();
    let ceiling_rule = "Weekly volume within the ceiling and the safe build rate";
    // Fri 18 Dec's 4 mi run into Thu 10 Dec's week, which plans 28 mi under a 30 mi ceiling.
    let mv = MoveCheckInput {
        effective_ceiling: Some(mi(30.0)),
        ..base_input(&plan, dec(18), dec(10))
    };

    assert_eq!(vec![Some(dec(7))], mondays(&check(&mv), ceiling_rule));
    let external = MoveCheckInput {
        external: true,
        intent: PlanIntent::NONE,
        basis: ProgressionBasis {
            current_volume: Some(mi(40.0)),
            recent_longest_run: Some(mi(12.0)),
            ..Default::default()
        },
        ..mv.clone()
    };
    assert_eq!(vec![Some(dec(7))], mondays(&check(&external), ceiling_rule));
    assert!(mondays(
        &check(&MoveCheckInput {
            effective_ceiling: Some(mi(33.0)),
            ..mv.clone()
        }),
        ceiling_rule
    )
    .is_empty());
}

#[test]
fn user_feedback_2026_12_05_the_volume_rules_warning_names_the_limit_the_move_breaks_its_stored_label_the_check(
) {
    let plan = ceiling_plan();
    // Fri 18 Dec's 4 mi run into Thu 10 Dec's 28 mi week: 32 mi, over a 30 mi ceiling and over 28
    // mi levels.
    let mv = base_input(&plan, dec(18), dec(10));
    let levels = WeekLevels::new(mi(28.0), vec![mi(28.0); RACE_WEEK as usize + 1]);
    let held = PlanIntent {
        levels: Some(levels),
        ..mv.intent.clone()
    };
    let volume = |input: MoveCheckInput| -> String {
        let result = check(&input);
        single(labelled(&result, r_name(Rule::R1))).problem.clone()
    };

    assert_eq!(
        "Weekly volume above the ceiling",
        volume(MoveCheckInput {
            effective_ceiling: Some(mi(30.0)),
            ..mv.clone()
        })
    );
    assert_eq!(
        "Weekly volume above the safe build rate",
        volume(MoveCheckInput {
            intent: held.clone(),
            ..mv.clone()
        })
    );
    assert_eq!(
        "Weekly volume above the ceiling and the safe build rate",
        volume(MoveCheckInput {
            intent: held,
            effective_ceiling: Some(mi(30.0)),
            ..mv.clone()
        })
    );
    // Every other warning says its problem too: the long-run share's (AC 58's move), and a move
    // check's own label as it is.
    let share = check(&base_input(&share_plan(), jan(1), jan(7)));
    assert!(share.violations.iter().any(|v| v.label == LONG_RUN_SHARE));
    assert_eq!(
        share
            .violations
            .iter()
            .map(|v| if v.label == LONG_RUN_SHARE {
                Rule::R2.violation().expect("rule 2's problem").to_string()
            } else {
                v.label.clone()
            })
            .collect::<Vec<_>>(),
        share
            .violations
            .iter()
            .map(|v| v.problem.clone())
            .collect::<Vec<_>>()
    );
}

#[test]
fn a_move_into_a_week_over_its_ceiling_quotes_the_week_cards_problem_alone_and_covers_every_workout_the_card_changes(
) {
    let plan = ceiling_plan();
    let result = check(&MoveCheckInput {
        effective_ceiling: Some(mi(30.0)),
        ..base_input(&plan, dec(18), dec(10))
    });
    let volume = single(labelled(&result, r_name(Rule::R1)));

    // The card's problem: its scheduled volume and how far over; never the changes it proposes,
    // which the warning does not show (review WT-9).
    assert!(
        volume
            .reason
            .contains("scheduled, 2.0 mi over the 30.0 mi ceiling"),
        "{}",
        volume.reason
    );
    for phrase in [
        "changes below",
        "change below",
        "Easy runs are cut first",
        "bringing the week",
    ] {
        assert!(!volume.reason.contains(phrase), "{}", volume.reason);
    }
    // Each workout of the moved week the card would change is one the deviation answers for.
    let mut moved: BTreeSet<i64> = plan
        .workouts
        .iter()
        .filter(|cw| cw.week_index == 0 && cw.date != dec(18))
        .map(|cw| cw.workout.id)
        .collect();
    let on_18: Vec<&ClassifiedWorkout> = plan
        .workouts
        .iter()
        .filter(|cw| cw.date == dec(18))
        .collect();
    assert_eq!(1, on_18.len());
    moved.insert(on_18[0].workout.id);
    assert!(
        !volume.targets.is_empty() && volume.targets.keys().all(|k| moved.contains(k)),
        "{:?} of {:?}",
        volume.targets,
        moved
    );
}

#[test]
fn user_feedback_2026_12_05_a_stored_deviations_rule_check_name_reads_as_its_problem_any_other_label_as_it_is(
) {
    assert!(Rule::ALL
        .iter()
        .filter(|r| r.check_name().is_some())
        .all(|r| r.violation().is_some() && r.violation() != r.check_name()));
    assert_eq!(
        "Weekly volume above its limits",
        Rule::problem_of(r_name(Rule::R1))
    );
    assert_eq!(
        "Long run over its share of the week",
        Rule::problem_of(LONG_RUN_SHARE)
    );
    // QA-22: rule 5's keeps its taper, as the move preview's tag words it.
    assert_eq!(
        Rule::R5.violation_for(&intent()).expect("rule 5's problem"),
        Rule::problem_of(&Rule::R5.check_name_for(&intent()).expect("rule 5's check")),
        "rule 5's, for its taper"
    );
    assert_eq!(
        Rule::R5.violation().expect("rule 5's problem"),
        Rule::problem_of(r_name(Rule::R5)),
        "rule 5's generic check name"
    );
    assert_eq!(
        "Back-to-back hard days",
        Rule::problem_of("Back-to-back hard days")
    );
}

#[test]
fn ac_61_a_swap_keeps_both_slots_and_exchanges_their_sessions_each_checked_at_its_receiving_slots_date(
) {
    let plan = race_plan();
    let away = vec![away_note(dec(15), "Work trip")];

    let result = check(&MoveCheckInput {
        calendar_spans: away,
        ..input(&plan, dec(15), dec(19))
    });

    assert_eq!(
        vec![
            MoveChange {
                workout_id: id(dec(15)),
                receiving_workout_id: id(dec(19)),
                title: "Threshold".to_string(),
                from: dec(15),
                to: dec(19),
            },
            MoveChange {
                workout_id: id(dec(19)),
                receiving_workout_id: id(dec(15)),
                title: "Easy 4 mi".to_string(),
                from: dec(19),
                to: dec(15),
            },
        ],
        result.changes
    );
    let resulting = result.resulting_plan.as_ref().expect("a laid-out plan");
    let slot = |slot_id: i64| {
        resulting
            .workouts
            .iter()
            .find(|cw| cw.workout.id == slot_id)
            .expect("the slot")
    };
    let fifteenth = slot(id(dec(15)));
    assert_eq!(
        (dec(15), "Easy 4 mi"),
        (fifteenth.date, fifteenth.workout.name.as_str())
    );
    let nineteenth = slot(id(dec(19)));
    assert_eq!(
        (dec(19), WorkoutKind::Quality),
        (nineteenth.date, nineteenth.kind)
    );
    // The easy run receives Tue 15's away day; the session receives Sat 19, next to Sun 20's long
    // run.
    assert_eq!(
        vec!["Unavailable day", "Back-to-back hard days"],
        labels(&result)
    );
    assert!(
        result.violations[0].reason.contains("Easy 4 mi"),
        "{}",
        result.violations[0].reason
    );
    assert_eq!(empty(), result.hard_blocks);
    // Each concerns the session in its receiving slot, whose record stores it once accepted (AC
    // 110, 111).
    assert_eq!(
        vec![IndexSet::from([id(dec(15))]), IndexSet::from([id(dec(19))])],
        result
            .violations
            .iter()
            .map(|v| v.workout_ids.clone())
            .collect::<Vec<_>>()
    );
}

#[test]
fn ac_110_a_rule_table_violation_concerns_the_moved_sessions_in_its_week_or_every_moved_session_when_none_lands_there(
) {
    let plan = share_plan();

    // Fri 1 Jan's 6 mi run leaves the week of Mon 28 Dec for Thu 7 Jan's: no moved session lands
    // in the source week.
    let result = check(&base_input(&plan, jan(1), jan(7)));
    let share = single(labelled(&result, LONG_RUN_SHARE));

    assert_eq!(IndexSet::from([id(jan(1))]), share.workout_ids);
}

#[test]
fn move_c_cor_2_a_rule_table_violation_targets_the_workout_its_rules_finding_is_about_here_the_weeks_long_run(
) {
    let plan = share_plan();

    // Fri 1 Jan's 6 mi run leaves the week of Mon 28 Dec, whose Sun 3 Jan long run is then over
    // its share.
    let result = check(&base_input(&plan, jan(1), jan(7)));
    let share = single(labelled(&result, LONG_RUN_SHARE));

    assert_eq!(IndexMap::from([(id(jan(3)), jan(3))]), share.targets);
    // An availability violation targets nothing beyond its moved session.
    let away = vec![away_note(jan(7), "Work trip")];
    let unavailable_result = check(&MoveCheckInput {
        calendar_spans: away,
        ..base_input(&plan, jan(1), jan(7))
    });
    let unavailable = unavailable_result.violations.first().expect("a violation");
    assert_eq!(
        ("Unavailable day", IndexMap::new()),
        (unavailable.label.as_str(), unavailable.targets.clone())
    );
}

#[test]
fn ac_62_an_external_plan_keeps_the_dated_limited_span_and_spacing_checks() {
    let limited = vec![span_full(
        SpanKind::Holiday,
        dec(14),
        Availability::Limited,
        "Trip",
        None,
        None,
        None,
    )];

    let result = check(&MoveCheckInput {
        external: true,
        intent: PlanIntent::NONE,
        calendar_spans: limited,
        ..input(&race_plan(), dec(22), dec(14))
    });

    assert_eq!(
        vec![
            "Limited day",
            "Back-to-back hard days",
            "Back-to-back hard days"
        ],
        labels(&result).into_iter().take(3).collect::<Vec<_>>()
    );
}

#[test]
fn ac_24_each_week_a_moved_session_leaves_or_enters_has_its_volume_before_and_after() {
    let plan = race_plan();

    let result = check(&input(&plan, dec(22), dec(17)));

    let session_volume = plan
        .workouts
        .iter()
        .find(|cw| cw.workout.id == id(dec(22)))
        .expect("the session")
        .volume;
    assert_eq!(
        vec![dec(14), dec(21)],
        result
            .week_volumes
            .iter()
            .map(|w| w.monday)
            .collect::<Vec<_>>()
    );
    let (into, from) = (&result.week_volumes[0], &result.week_volumes[1]);
    assert!((plan.week_volume(1) - into.before).abs() <= 1e-9);
    assert!((plan.week_volume(1) + session_volume - into.after).abs() <= 1e-9);
    assert!((plan.week_volume(2) - session_volume - from.after).abs() <= 1e-9);
    assert_eq!(
        vec![MoveChange {
            workout_id: id(dec(22)),
            receiving_workout_id: id(dec(22)),
            title: "Threshold".to_string(),
            from: dec(22),
            to: dec(17),
        }],
        result.changes
    );
}

/// The half on Sun 10 Jan 2027 of the peak checks: its build weeks, an easy run in its race week
/// and the race.
fn half_workouts() -> Vec<PlanWorkout> {
    let half = jan(10);
    let build = weeks(&[
        &[5.0, 5.0, 4.0, 6.0],
        &[6.0, 5.0, 4.0, 7.0],
        &[6.0, 6.0, 4.0, 8.0],
        &[5.0, 5.0, 4.0, 6.0],
    ]);
    let mut workouts: Vec<PlanWorkout> =
        build.workouts.iter().map(|cw| cw.workout.clone()).collect();
    workouts.push(on(half - Duration::days(5), easy(4.0), "Easy"));
    workouts.push(on(half, race_step(HALF_MARATHON_M), "Race half"));
    workouts
}

#[test]
fn the_peak_check_reads_the_plans_stored_taper_by_race_distance_not_a_fixed_number_of_weeks() {
    // A half on Sun 10 Jan 2027 tapers one week before race week (DanielsMethod.taperShape), so it
    // peaks in week 2.
    let half = jan(10);
    let plan = classify(half_workouts(), &danjels(), Some(half), None);
    let taper = danjels().taper_shape(HALF_MARATHON_M, mi(24.0));
    let stored = PlanIntent {
        taper_weeks: Some(taper.weeks() as i32),
        levels: Some(no_rise()),
        ..PlanIntent::NONE
    };
    // Wed 23 Dec's 6 mi run into Thu 31 Dec's week, after the peak.
    let mv = MoveCheckInput {
        race_date: Some(half),
        intent: stored.clone(),
        ..input(&plan, dec(23), dec(31))
    };

    let result = check(&mv);
    let peak: Vec<&MoveViolation> = result
        .violations
        .iter()
        .filter(|v| v.label.starts_with("Volume peaks"))
        .collect();

    assert_eq!(1, taper.weeks());
    assert_eq!(
        vec!["Volume peaks 2 weeks out, then falls every week"],
        peak.iter().map(|v| v.label.clone()).collect::<Vec<_>>()
    );
    assert_eq!(None, single(peak).week_monday);
    // Read with no stated taper, as an external plan is, week 2 already out-builds its peak, so
    // the move breaks nothing new.
    let unstated = MoveCheckInput {
        intent: PlanIntent {
            taper_weeks: None,
            ..stored
        },
        ..mv.clone()
    };
    assert!(check(&unstated)
        .violations
        .iter()
        .all(|v| !v.label.starts_with("Volume peaks")));
}

#[test]
fn availability_cor_2_a_deletions_finding_on_the_plan_as_a_whole_is_stored_for_a_workout_it_keeps_and_its_card_does_not_return(
) {
    // The half of the peak check above, peaking in the week of Mon 21 Dec (24 mi).
    let half = jan(10);
    let workouts = half_workouts();
    let plan = classify(workouts.clone(), &danjels(), Some(half), None);
    let stored = PlanIntent {
        taper_weeks: Some(danjels().taper_shape(HALF_MARATHON_M, mi(24.0)).weeks() as i32),
        levels: Some(no_rise()),
        ..PlanIntent::NONE
    };
    // Sun 27 Dec's 8 mi long run: its week falls below the weeks either side of it.
    let deleted = id(dec(27));

    let result = delete_check::check(&DeleteCheckInput {
        plan,
        workout_id: deleted,
        today: start(),
        completed_run_today: false,
        race_date: Some(half),
        intent: stored.clone(),
        external: false,
        runs_per_week: 5,
        effective_ceiling: None,
        basis: ProgressionBasis::default(),
    });

    let peak = single(
        result
            .violations
            .iter()
            .filter(|v| Rule::names_peak_check(&v.label))
            .collect(),
    );
    assert_eq!(None, peak.week_monday);
    assert_eq!(IndexMap::<i64, NaiveDate>::new(), peak.targets);
    // Stored for the plan's next workout after the deleted one, which stays in the plan.
    assert_eq!(IndexSet::from([id(dec(29))]), peak.workout_ids);

    // The plan as read once deleted, with that finding accepted as the deletion stores it (AC 110).
    let without = classify(
        workouts.into_iter().filter(|w| w.id != deleted).collect(),
        &danjels(),
        Some(half),
        None,
    );
    let accepted = AcceptedDeviation {
        workout_id: id(dec(29)),
        date: dec(29),
        label: peak.label.clone(),
        week_monday: None,
        reason: PlanDeviations::DELETION_REASON.to_string(),
        targets: BTreeMap::new(),
    };
    let input = analysis(
        without,
        Some(half),
        Some(ProgressionBasis::default()),
        stored,
    );
    let r5 = |input: &AnalysisInput| {
        rules_engine::analyse(input)
            .into_iter()
            .filter(|s| s.rule_id == Rule::R5.id())
            .count()
    };
    assert_eq!(1, r5(&input));
    assert_eq!(
        0,
        r5(&AnalysisInput {
            accepted_deviations: vec![accepted.clone()],
            ..input.clone()
        })
    );
    // Once that workout leaves its date the deviation lapses, and the card returns.
    let moved = AcceptedDeviation {
        date: dec(30),
        ..accepted
    };
    assert_eq!(
        1,
        r5(&AnalysisInput {
            accepted_deviations: vec![moved],
            ..input.clone()
        })
    );
}

#[allow(clippy::too_many_arguments)]
fn fixture_request(
    method: &TrainingMethod,
    weeks: i32,
    runs_per_week: i32,
    unavailable_days: &BTreeSet<Weekday>,
    race_distance_m: f64,
    race_day: Weekday,
    ceiling: Option<f64>,
    current_volume: Option<f64>,
    recent_longest_run: Option<f64>,
    down_week_every: Option<i32>,
) -> PlanRequest {
    plan_fixtures::request(
        method,
        weeks,
        runs_per_week,
        unavailable_days,
        Weekday::Sun,
        race_distance_m,
        race_day,
        ceiling,
        Some(plan_fixtures::five_k_anchor()),
        current_volume,
        recent_longest_run,
        down_week_every,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    )
}

/// `generated` read back as its folder holds it, with each workout's steps from `steps`.
fn read_back(
    generated: &GeneratedPlan,
    method: &TrainingMethod,
    written: &[PlanWorkout],
) -> AnalysedPlan {
    workout_classifier::classify_with_bands(
        &generated.preview_folder(),
        written,
        method,
        Some(&generated.bands),
        generated.spec.race_date(),
        Some(generated.spec.start_date),
        false,
        DistanceUnit::MI,
        false,
    )
}

#[test]
fn a_generated_race_weeks_session_moved_inside_the_races_quality_window_is_the_race_taper_and_no_rule_table_check_moves(
) {
    let rows = [
        (MethodId::Daniels, 5000.0, 5, Weekday::Sat),
        (MethodId::Daniels, 10000.0, 5, Weekday::Sat),
        (MethodId::Singles, 5000.0, 7, Weekday::Sat),
        (MethodId::Singles, 10000.0, 7, Weekday::Sat),
        (MethodId::Singles, 21097.5, 6, Weekday::Sun),
    ];
    for (method_id, race_distance_m, runs, race_day) in rows {
        let method = method_for(method_id);
        let request = fixture_request(
            &method,
            12,
            runs,
            &BTreeSet::new(),
            race_distance_m,
            race_day,
            Some(plan_fixtures::GENEROUS_CEILING),
            Some(plan_fixtures::athlete_volume(&method)),
            Some(plan_fixtures::athlete_longest_run(&method)),
            None,
        );
        let generated = plan_fixtures::plan_at(&request, plan_fixtures::GENEROUS_CEILING);
        let spec = &generated.spec;
        let race_date = spec.race_date().expect("a race date");
        let plan = read_back(&generated, &method, &generated.written());
        let mv = |source: &ClassifiedWorkout, destination: NaiveDate| {
            move_check::check(&MoveCheckInput {
                plan: plan.clone(),
                source_workout_id: source.workout.id,
                destination,
                today: plan_fixtures::today(),
                time_zone_valid: true,
                completed_run_today: false,
                calendar_spans: vec![],
                race_events: vec![],
                race_date: Some(race_date),
                intent: generated.intent.clone(),
                external: false,
                runs_per_week: spec.runs_per_week,
                effective_ceiling: Some(spec.volume_ceiling),
                basis: spec.basis.clone(),
            })
        };
        let rule_table: Vec<String> = Rule::ALL
            .iter()
            .filter_map(|r| r.check_name_for(&generated.intent))
            .collect();
        let sessions: Vec<&ClassifiedWorkout> = plan
            .workouts
            .iter()
            .filter(|cw| cw.week_index == spec.weeks - 1 && cw.kind == WorkoutKind::Quality)
            .collect();
        let window = method.quality_min_days_before_race();
        let row = format!("{method_id:?} {race_distance_m} m over {runs} runs, race on {race_day}");

        assert!(
            !sessions.is_empty(),
            "{row}: race week carries a session: {:?}",
            plan.workouts
                .iter()
                .filter(|cw| cw.week_index == spec.weeks - 1)
                .collect::<Vec<_>>()
        );
        let race_week_days: Vec<NaiveDate> = (1..=6)
            .map(|days| race_date - Duration::days(days))
            .filter(|day| week_index_from(spec.folder_start(), *day) == spec.weeks - 1)
            .collect();
        for session in &sessions {
            for day in race_week_days
                .iter()
                .copied()
                .filter(|day| *day != session.date)
            {
                // Its week keeps its volume and sessions, so no rule-table check moves: only the
                // window judges the day.
                let result = mv(session, day);
                let in_window = (race_date - day).num_days() < window;
                assert_eq!(
                    in_window,
                    has_taper(&result),
                    "{row}: {} to {day}: {:?}",
                    session.workout.name,
                    result.violations
                );
                assert!(
                    labels(&result).iter().all(|l| !rule_table.contains(l)),
                    "{row}: {} to {day}: {:?}",
                    session.workout.name,
                    result.violations
                );
                assert_eq!(
                    empty(),
                    result.hard_blocks,
                    "{row}: {} to {day}",
                    session.workout.name
                );
            }
        }
    }
}

/// QA-4's plan: a 27.6 mi a week runner's 13-week Daniels 10K on Sat 6 Mar 2027 at the default
/// ceiling, running Tue, Wed, Thu, Sat and Sun with down weeks every 4th week, and the move of its
/// week `from`'s long run to the Monday of week `from` + 1, judged as the calendar judges a move on
/// the plan's first day. Its peak weeks already read back a hair over the ceiling, which once hid
/// the move's real excess (QA-3).
fn qa4_move(from: i32) -> (MoveCheckResult, GeneratedPlan) {
    // `Weekday` is not `Ord`, so the fixture's set cannot hold Mon and Fri: set them on the request
    // as the fixture maps them.
    let base = fixture_request(
        &danjels(),
        13,
        5,
        &BTreeSet::new(),
        TEN_K_M,
        Weekday::Sat,
        None,
        Some(mi(27.55)),
        Some(mi(8.0)),
        Some(3),
    );
    let base = PlanRequest {
        unavailable_days: [Weekday::Mon, Weekday::Fri]
            .iter()
            .map(|day| day.num_days_from_monday())
            .collect(),
        ..base
    };
    let generated = plan_generator::generate(&plan_fixtures::spec(&PlanRequest {
        volume_ceiling: plan_request_validator::default_ceiling(&base),
        ..base.clone()
    }))
    .expect("QA-4's plan generates");
    let spec = &generated.spec;
    let race_date = spec.race_date().expect("a race date");
    // Read back as intervals.icu holds it, at the text's whole-second paces, so its peak weeks sit
    // a hair over the ceiling.
    let written: Vec<PlanWorkout> = generated
        .written()
        .into_iter()
        .map(|w| {
            let steps = plan_fixtures::at_wire_paces(&w.doc.as_ref().expect("a doc").steps);
            PlanWorkout {
                doc: Some(WorkoutDoc { steps }),
                ..w
            }
        })
        .collect();
    let plan = read_back(&generated, &danjels(), &written);
    let longs: Vec<&ClassifiedWorkout> = plan
        .workouts
        .iter()
        .filter(|cw| cw.week_index == from && cw.kind == WorkoutKind::Long)
        .collect();
    assert_eq!(1, longs.len());
    let input = MoveCheckInput {
        plan: plan.clone(),
        source_workout_id: longs[0].workout.id,
        destination: spec.folder_start() + Duration::weeks(from as i64 + 1),
        today: spec.folder_start(),
        time_zone_valid: true,
        completed_run_today: false,
        calendar_spans: vec![],
        race_events: vec![],
        race_date: Some(race_date),
        intent: generated.intent.clone(),
        external: false,
        runs_per_week: spec.runs_per_week,
        effective_ceiling: Some(spec.volume_ceiling),
        basis: spec.basis.clone(),
    };
    (move_check::check(&input), generated)
}

#[test]
fn qa_4_a_peak_weeks_long_run_moved_onto_the_next_peak_weeks_monday_is_flagged_above_the_ceiling() {
    let (_, generated) = qa4_move(0);
    let ceiling = generated.spec.volume_ceiling;
    let peak = (0..generated.spec.weeks - 1)
        .find(|w| generated.week_volume(*w) > ceiling - mi(0.5))
        .expect("a peak week");

    let (result, _) = qa4_move(peak);

    let volume = single(labelled(&result, r_name(Rule::R1)));
    assert_eq!(
        Some(generated.spec.folder_start() + Duration::weeks(peak as i64 + 1)),
        volume.week_monday
    );
    assert!(volume.problem.contains("ceiling"), "{}", volume.problem);
}

#[test]
fn qa_4_a_long_run_moved_into_a_down_week_making_it_bigger_than_the_build_weeks_around_it_is_above_the_safe_build_rate(
) {
    let (_, generated) = qa4_move(0);
    let down = *generated
        .intent
        .down_week_indexes
        .iter()
        .min()
        .expect("a down week");

    let (result, _) = qa4_move(down - 1);

    let volume = single(labelled(&result, r_name(Rule::R1)));
    assert_eq!(
        Some(generated.spec.folder_start() + Duration::weeks(down as i64)),
        volume.week_monday
    );
    assert_eq!("Weekly volume above the safe build rate", volume.problem);
}
