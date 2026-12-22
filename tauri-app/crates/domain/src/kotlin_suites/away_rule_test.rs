//! Mirrors `AwayRuleTest.kt`.
//!
//! Kotlin's `java.time.LocalDate` and `kotlinx.datetime.LocalDate` collapse to [`NaiveDate`], so its
//! `toJavaLocalDate` / `toKotlinLocalDate` conversions are the identity here; `kotlinx.datetime.DayOfWeek`
//! becomes [`DayNum`].

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::accepted_deviation::AcceptedDeviation;
use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availability::Availability;
use crate::calendar_span::CalendarSpan;
use crate::constants::{FIVE_K_M, METERS_PER_MILE, TEN_K_M};
use crate::date_format::format_display_date;
use crate::date_stretch::DateStretch;
use crate::decimal_format::format_one_decimal;
use crate::goal_before_layoff::{GoalBeforeLayoff, GoalUpdate};
use crate::graded_return;
use crate::hard_days::WorkoutKind;
use crate::injury_report::InjuryReport;
use crate::later_race_note::LaterRaceNote;
use crate::move_check;
use crate::plan_fixtures;
use crate::plan_generator::{DayNum, SUN, THU};
use crate::plan_intent::PlanIntent;
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::realign_input::RealignInput;
use crate::revisable::Revisable;
use crate::revision_op::RevisionOp;
use crate::rule_fixtures::{
    easy_mi, easy_min, input, long_mi, mi, plan, session, singles, singles_session, start, t_rep,
    workout,
};
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_activity::RunActivity;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::suggestion_diff::PlanDiffLine;
use crate::training_method::{DanielsMethod, TrainingMethod};
use crate::verification_report::{CheckNames, CheckStatus};
use crate::workout_classifier;
use crate::workout_encoder;
use crate::workout_model::{step_labels, DistanceUnit, StepNode, Zone};

// A 50:00 goal, in seconds.
const GOAL_50_00: i32 = 3000;

// What a card does to a workout it removes: no new title (PlanDiffLine.proposed).
const REMOVED: Option<String> = None;

// What a realigned Race plan's record says it was built from (SPEC AC 134).
fn realign() -> RealignInput {
    RealignInput {
        race_distance_m: Some(10_000.0),
        run_days: (0..7).collect::<BTreeSet<DayNum>>(),
        long_run_day: SUN,
        peak_ceiling: None,
        down_week_every: None,
        build_peak_week: None,
    }
}

/// The Away card's write, which every Away card carries.
struct Revise {
    stretch: DateStretch,
    ops: Vec<RevisionOp>,
    goal: Option<GoalUpdate>,
    later_race: Option<LaterRaceNote>,
    realign_offered: bool,
}

fn revise(s: &Suggestion) -> Revise {
    match s.action.clone() {
        Some(SuggestionAction::ReviseForAway {
            stretch,
            ops,
            goal,
            later_race,
            realign_offered,
        }) => Revise {
            stretch,
            ops,
            goal,
            later_race,
            realign_offered,
        },
        other => panic!("not an Away card's write: {other:?}"),
    }
}

fn single<T: std::fmt::Debug>(items: Vec<T>) -> T {
    assert_eq!(1, items.len(), "{items:?}");
    items.into_iter().next().expect("one item")
}

// Tuesday of full week 1 of a plan whose folder starts on Monday START, 2027-03-01.
fn today() -> NaiveDate {
    date(8)
}

fn date(day: i32) -> NaiveDate {
    start() + Duration::days(day as i64)
}

fn ymd(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
}

fn away(
    first: NaiveDate,
    last: NaiveDate,
    availability: Availability,
    cap_sec: Option<i32>,
) -> CalendarSpan {
    let mut span = CalendarSpan::new(-1, SpanKind::Away, first, last, "", None, availability);
    span.cap_sec = cap_sec;
    span
}

/// One unavailable day, as the Kotlin `away(first)`.
fn away_on(day: NaiveDate) -> CalendarSpan {
    away(day, day, Availability::Unavailable, None)
}

/// Unavailable days, as the Kotlin `away(first, last)`.
fn away_from(first: NaiveDate, last: NaiveDate) -> CalendarSpan {
    away(first, last, Availability::Unavailable, None)
}

fn easy(miles: f64) -> Vec<StepNode> {
    vec![StepNode::Leaf(easy_mi(miles, step_labels::EASY))]
}

fn long(miles: f64) -> Vec<StepNode> {
    vec![StepNode::Leaf(long_mi(miles))]
}

/// The Kotlin `workout` with its default name, `Run <id>`.
fn run(id: i64, day: i32, steps: Vec<StepNode>) -> PlanWorkout {
    workout(id, day, steps, &format!("Run {id}"))
}

fn danjels_plan(workouts: &[PlanWorkout]) -> AnalysedPlan {
    plan(
        workouts,
        TrainingMethod::Daniels(DanielsMethod::default()),
        None,
    )
}

/// Week `w`'s runs: `easy` mi on Monday, Wednesday and Friday and a `long` mi long run on Sunday; ids are 100 + day.
fn steady_week(w: i32, easy_miles: f64, long_miles: f64) -> Vec<PlanWorkout> {
    let mut week: Vec<PlanWorkout> = [0, 2, 4]
        .iter()
        .map(|d| run(100 + (7 * w + d) as i64, 7 * w + d, easy(easy_miles)))
        .collect();
    week.push(run(100 + (7 * w + 6) as i64, 7 * w + 6, long(long_miles)));
    week
}

// 20 mi over 4 runs in week 0, then 25 mi a week for three weeks.
fn steady() -> AnalysedPlan {
    let mut workouts = steady_week(0, 4.0, 8.0);
    for w in 1..=3 {
        workouts.extend(steady_week(w, 5.0, 10.0));
    }
    danjels_plan(&workouts)
}

fn workouts_of(plan: &AnalysedPlan) -> Vec<PlanWorkout> {
    plan.workouts.iter().map(|w| w.workout.clone()).collect()
}

fn analyse(
    plan: &AnalysedPlan,
    spans: Vec<CalendarSpan>,
    on: NaiveDate,
    configure: impl FnOnce(AnalysisInput) -> AnalysisInput,
) -> Vec<Suggestion> {
    let mut base = input(Some(plan.clone()), on);
    base.runs_per_week = 4;
    base.calendar_spans = spans;
    rules_engine::analyse(&configure(base))
}

fn analyse_today(plan: &AnalysedPlan, spans: Vec<CalendarSpan>) -> Vec<Suggestion> {
    analyse(plan, spans, today(), |it| it)
}

fn away_cards(suggestions: Vec<Suggestion>) -> Vec<Suggestion> {
    suggestions
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::AWAY)
        .collect()
}

fn activity(id: String, day: NaiveDate) -> RunActivity {
    RunActivity {
        id,
        start_date_local: day.and_hms_opt(7, 0, 0).expect("a real time"),
        r#type: Some("Run".to_string()),
        distance_m: Some(mi(5.0)),
        moving_time_sec: Some(3000),
        elapsed_time_sec: Some(3000),
        race: false,
        paired_event_id: None,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

/// `input` with a run done on `day`, so that day's planned workout stays as it is (REQUEST 14).
fn ran_on(day: NaiveDate, mut input: AnalysisInput) -> AnalysisInput {
    input.activities.push(activity("done".to_string(), day));
    input
}

/// Each changed workout's id with what the card does to it: [`REMOVED`] or the new name.
fn changes(s: &Suggestion) -> BTreeMap<i64, Option<String>> {
    revise(s)
        .ops
        .iter()
        .map(|op| {
            (
                op.workout_id(),
                match op {
                    RevisionOp::Remove { .. } => REMOVED,
                    RevisionOp::Replace { name, .. } => Some(name.clone()),
                },
            )
        })
        .collect()
}

fn not_removed(changes: BTreeMap<i64, Option<String>>) -> BTreeMap<i64, Option<String>> {
    changes.into_iter().filter(|(_, v)| v.is_some()).collect()
}

fn named(entries: &[(i64, Option<&str>)]) -> BTreeMap<i64, Option<String>> {
    entries
        .iter()
        .map(|(id, name)| (*id, name.map(str::to_string)))
        .collect()
}

fn removed(id: i64) -> (i64, Option<&'static str>) {
    (id, None)
}

#[test]
fn an_away_stretch_holding_workouts_after_today_gives_one_away_card_naming_its_days_whose_diff_removes_them_ac_61_62_63(
) {
    let card = single(away_cards(analyse_today(
        &steady(),
        vec![away_from(date(14), date(16))],
    )));

    assert_eq!(DateStretch::new(date(14), date(16)), revise(&card).stretch);
    assert_eq!(
        vec![
            PlanDiffLine {
                label: format_display_date(date(14)),
                now: "Run 114".to_string(),
                proposed: REMOVED,
            },
            PlanDiffLine {
                label: format_display_date(date(16)),
                now: "Run 116".to_string(),
                proposed: REMOVED,
            },
        ],
        card.plan_diff,
    );
    // Its 3-day return window holds only Friday's easy run, already one easy step at its own volume: unchanged.
    assert_eq!(named(&[removed(114), removed(116)]), changes(&card));
    let ops = revise(&card).ops;
    assert!(
        ops.iter().all(|op| matches!(op, RevisionOp::Remove { .. })),
        "{ops:?}"
    );
}

#[test]
fn move_ac_123_124_and_126_an_accepted_unavailable_or_limited_day_keeps_its_workout_out_of_its_own_kind_of_card_not_the_others(
) {
    let trip_to = |id: i64, day: i32, label: &str| AcceptedDeviation {
        workout_id: id,
        date: date(day),
        label: label.to_string(),
        week_monday: None,
        reason: "Trip, run anyway".to_string(),
        targets: BTreeMap::new(),
    };
    let steady = steady();
    let cards = |deviations: Vec<AcceptedDeviation>| {
        away_cards(analyse(
            &steady,
            vec![away_from(date(14), date(16))],
            today(),
            |mut it| {
                it.accepted_deviations = deviations;
                it
            },
        ))
    };

    assert_eq!(
        named(&[removed(116)]),
        changes(&single(cards(vec![trip_to(
            114,
            14,
            move_check::UNAVAILABLE_DAY
        )])))
    );
    assert!(cards(vec![
        trip_to(114, 14, move_check::UNAVAILABLE_DAY),
        trip_to(116, 16, move_check::UNAVAILABLE_DAY),
    ])
    .is_empty());
    // An accepted limited day answers for a Limited card only: a later away period over it still removes the run.
    assert_eq!(
        named(&[removed(116)]),
        changes(&single(cards(vec![
            trip_to(114, 14, move_check::UNAVAILABLE_DAY),
            trip_to(116, 16, move_check::LIMITED_DAY),
        ])))
    );
    // Lapsed, or for another rule, it keeps nothing out.
    assert_eq!(
        named(&[removed(114), removed(116)]),
        changes(&single(cards(vec![trip_to(
            114,
            15,
            move_check::UNAVAILABLE_DAY
        )])))
    );
    assert_eq!(
        named(&[removed(114), removed(116)]),
        changes(&single(cards(vec![trip_to(
            114,
            14,
            "Back-to-back hard days"
        )])))
    );

    // A limited day's card leaves the accepted long run alone.
    let limited = vec![away(date(20), date(20), Availability::Limited, None)];
    let limited_cards = |deviations: Vec<AcceptedDeviation>| -> Vec<Option<i64>> {
        let mut it = input(Some(steady.clone()), today());
        it.runs_per_week = 4;
        it.calendar_spans = limited.clone();
        it.accepted_deviations = deviations;
        rules_engine::analyse(&it)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::LIMITED)
            .map(|s| s.target_workout_id)
            .collect()
    };
    assert_eq!(vec![Some(120)], limited_cards(vec![]));
    assert!(limited_cards(vec![trip_to(120, 20, move_check::LIMITED_DAY)]).is_empty());
    // An accepted unavailable day answers for an Away card only, never for a Limited one.
    assert_eq!(
        vec![Some(120)],
        limited_cards(vec![trip_to(120, 20, move_check::UNAVAILABLE_DAY)])
    );
}

#[test]
fn a_stretch_begun_before_today_changes_only_today_s_workouts_and_later_today_s_only_before_today_s_run_ac_64_request_14(
) {
    // 4 days, Monday 03-08 to Thursday 03-11, with an easy-only window to Monday 03-15.
    let spans = vec![away_from(date(7), date(10))];
    let steady = steady();

    let from_tuesday = single(away_cards(analyse_today(&steady, spans.clone())));
    // Monday's run is past and Wednesday's removed; Sunday's long run in the window becomes easy running (AC 65).
    assert_eq!(
        named(&[removed(109), (113, Some("Easy 10.0 mi"))]),
        changes(&from_tuesday)
    );

    // On Wednesday its run is today's: removed while not yet run, left as written once today's run is done.
    let from_wednesday = single(away_cards(analyse(&steady, spans.clone(), date(9), |it| {
        it
    })));
    assert_eq!(
        named(&[removed(109), (113, Some("Easy 10.0 mi"))]),
        changes(&from_wednesday)
    );
    assert!(
        from_wednesday.reason.contains("from today on are removed"),
        "{}",
        from_wednesday.reason
    );
    let ran_wednesday = single(away_cards(analyse(&steady, spans, date(9), |it| {
        ran_on(date(9), it)
    })));
    assert_eq!(
        named(&[(113, Some("Easy 10.0 mi"))]),
        changes(&ran_wednesday)
    );
    assert!(
        ran_wednesday
            .reason
            .contains("from tomorrow on are removed"),
        "{}",
        ran_wednesday.reason
    );
}

#[test]
fn a_3_5_day_stretch_s_window_turns_each_run_after_today_a_session_too_into_one_easy_step_of_its_own_volume_ac_65(
) {
    let mut workouts = workouts_of(&steady());
    workouts.push(run(999, 15, session(3, t_rep(1.0))));
    let with_session = danjels_plan(&workouts);
    // 5 days, Wednesday 03-10 to Sunday 03-14; window Monday 03-15 to Friday 03-19.
    let card = single(away_cards(analyse_today(
        &with_session,
        vec![away_from(date(9), date(13))],
    )));

    let session = single(
        with_session
            .workouts
            .iter()
            .filter(|w| w.workout.id == 999)
            .collect(),
    );
    let (name, description) = match single(
        revise(&card)
            .ops
            .into_iter()
            .filter(|op| op.workout_id() == 999)
            .collect(),
    ) {
        RevisionOp::Replace {
            name, description, ..
        } => (name, description),
        other => panic!("not a replacement: {other:?}"),
    };
    assert_eq!(
        format!(
            "Easy {} mi",
            format_one_decimal(session.volume / METERS_PER_MILE)
        ),
        name
    );
    assert_eq!(
        1,
        description.lines().filter(|l| !l.trim().is_empty()).count(),
        "{description}"
    );
    // The window's easy runs are already single easy steps at their own volume; the stretch's three are removed.
    assert_eq!(
        named(&[
            removed(109),
            removed(111),
            removed(113),
            (999, Some(name.as_str()))
        ]),
        changes(&card)
    );
}

#[test]
fn a_6_plus_day_stretch_caps_its_window_s_runs_at_the_graded_return_of_the_plan_s_own_last_clean_week_v_pre_ac_66_35(
) {
    // 6 days, Monday 03-15 to Saturday 03-20; window Sunday 03-21 to Friday 03-26, days 1-3 at 50% and 4-6 at 75%.
    let spans = vec![away_from(date(14), date(19))];
    let steady = steady();

    // V_pre is week 1's 25 mi: 25 × 0.50 / 4 = 3.1 mi, 25 × 0.75 / 4 = 4.6 mi.
    assert_eq!(
        named(&[
            removed(114),
            removed(116),
            removed(118),
            (120, Some("Easy 3.1 mi")),
            (121, Some("Easy 3.1 mi")),
            (123, Some("Easy 4.6 mi")),
            (125, Some("Easy 4.6 mi")),
        ]),
        changes(&single(away_cards(analyse_today(&steady, spans.clone()))))
    );

    // A down week stands for the week it replaced, as the plan's intent stores it: 30 mi gives 3.7 and 5.6 mi, the
    // latter above the 5 mi runs, which stay as they are.
    let down = PlanIntent {
        down_week_indexes: BTreeSet::from([1]),
        replaced_volumes: BTreeMap::from([(1, mi(30.0))]),
        ..Default::default()
    };
    assert_eq!(
        named(&[(120, Some("Easy 3.7 mi")), (121, Some("Easy 3.7 mi"))]),
        not_removed(changes(&single(away_cards(analyse(
            &steady,
            spans.clone(),
            today(),
            |mut it| {
                it.plan_intent = down;
                it
            }
        )))))
    );

    // A week holding a limited day is not clean, so week 0's 20 mi sets the caps: 2.5 and 3.7 mi.
    let mut limited = spans;
    limited.push(away(date(9), date(9), Availability::Limited, None));
    assert_eq!(
        named(&[
            (120, Some("Easy 2.5 mi")),
            (121, Some("Easy 2.5 mi")),
            (123, Some("Easy 3.7 mi")),
            (125, Some("Easy 3.7 mi")),
        ]),
        not_removed(changes(&single(away_cards(analyse_today(
            &steady, limited
        )))))
    );
}

#[test]
fn with_no_clean_full_week_before_the_stretch_v_pre_is_the_plan_s_basis_current_volume_else_the_athlete_s_ac_35(
) {
    // 6 days in week 0, Tuesday 03-02 to Sunday 03-07, analysed on Monday 03-01; window 03-08 to 03-13.
    let spans = vec![away_from(date(1), date(6))];
    let basis = |miles: f64| ProgressionBasis {
        current_volume: Some(mi(miles)),
        ..Default::default()
    };
    let steady = steady();

    // 16 mi: 2.0 mi in the first half, 3.0 mi in the second. Monday's run is done, so the long run is not moved onto it.
    let plan_basis = analyse(&steady, spans.clone(), start(), |it| {
        let mut it = ran_on(start(), it);
        it.plan_basis = Some(basis(16.0));
        it.athlete_basis = basis(40.0);
        it
    });
    assert_eq!(
        named(&[
            (107, Some("Easy 2.0 mi")),
            (109, Some("Easy 2.0 mi")),
            (111, Some("Easy 3.0 mi")),
        ]),
        not_removed(changes(&single(away_cards(plan_basis.clone()))))
    );
    let athlete_basis = analyse(&steady, spans, start(), |it| {
        let mut it = ran_on(start(), it);
        it.athlete_basis = basis(16.0);
        it
    });
    assert_eq!(
        changes(&single(away_cards(plan_basis))),
        changes(&single(away_cards(athlete_basis)))
    );
}

#[test]
fn an_away_card_whose_return_edit_cannot_be_written_as_text_is_advisory_as_a_single_edit_would_be_ac_65_75(
) {
    // 5 days, Wednesday 03-10 to Sunday 03-14; the window's Tuesday session is turned into one easy step.
    let spans = vec![away_from(date(9), date(13))];
    let built = |description: Option<String>| {
        let mut workouts = workouts_of(&steady());
        let mut session_run = run(999, 15, session(3, t_rep(1.0)));
        session_run.description = description;
        workouts.push(session_run);
        danjels_plan(&workouts)
    };
    let writable = |p: &AnalysedPlan| {
        single(away_cards(analyse(p, spans.clone(), today(), |mut it| {
            it.revisable = Revisable::Yes;
            it
        })))
        .writable
    };

    assert!(
        !writable(&built(None)),
        "a workout with steps but no text has no text to edit"
    );
    let with_text = built(Some(
        workout_encoder::encode(&session(3, t_rep(1.0)), DistanceUnit::MI)
            .expect("a session encodes"),
    ));
    assert!(writable(&with_text));
}

#[test]
fn a_removed_sunday_long_run_whose_only_easy_day_is_the_friday_before_a_saturday_t_session_is_only_removed_ac_68(
) {
    let week_with = |saturday: Vec<StepNode>| {
        danjels_plan(&[
            run(107, 7, easy(4.0)),
            run(111, 11, easy(5.0)),
            run(112, 12, saturday),
            run(113, 13, long(10.0)),
        ])
    };
    let spans = vec![away_on(date(13))];

    // Friday touches Saturday's session: no move line, only the removal.
    assert_eq!(
        named(&[removed(113)]),
        changes(&single(away_cards(analyse_today(
            &week_with(session(3, t_rep(1.0))),
            spans.clone()
        ))))
    );

    // With an easy Saturday, the nearest easy run takes the long run, its week's share within the exceptions.
    assert_eq!(
        named(&[(112, Some("Run 113")), removed(113)]),
        changes(&single(away_cards(analyse_today(
            &week_with(easy(5.0)),
            spans
        ))))
    );
}

#[test]
fn a_move_that_would_put_its_week_s_t_work_over_the_per_session_cap_is_not_made_ac_68() {
    // Tuesday's 3 mi of T is 9% of the 33 mi week; moved onto Wednesday's 6 mi easy run, it is 11% of the 27 mi left,
    // and with an 8 mi Thursday 9.6% of 31 mi.
    let week = |thursday: f64| {
        danjels_plan(&[
            run(107, 7, easy(8.0)),
            run(108, 8, session(3, t_rep(1.0))),
            run(109, 9, easy(6.0)),
            run(110, 10, easy(thursday)),
            run(113, 13, long(10.0)),
        ])
    };
    let spans = vec![away_on(date(8))];
    // Monday's run is done, so Wednesday's is the nearest easy run left to move onto.
    let ran_monday = |input: AnalysisInput| ran_on(date(7), input);

    assert_eq!(
        named(&[removed(108)]),
        changes(&single(away_cards(analyse(
            &week(4.0),
            spans.clone(),
            date(7),
            ran_monday
        ))))
    );
    assert_eq!(
        named(&[removed(108), (109, Some("Run 108"))]),
        changes(&single(away_cards(analyse(
            &week(8.0),
            spans,
            date(7),
            ran_monday
        ))))
    );
}

#[test]
fn a_move_that_leaves_its_week_s_long_run_over_the_share_beyond_the_method_s_exceptions_is_not_made_ac_68(
) {
    // Weeks 0 and 2 run a 10 mi long run beside a 2 mi easy run, over the share: the method's two exceptions.
    let plan_with = |earlier_long: f64| {
        danjels_plan(&[
            run(100, 0, easy(2.0)),
            run(106, 6, long(earlier_long)),
            run(114, 14, easy(2.0)),
            run(120, 20, long(earlier_long)),
            run(130, 30, easy(3.0)),
            run(133, 33, easy(3.0)),
            run(134, 34, long(10.0)),
        ])
    };
    let spans = vec![away_on(date(34))];

    // Moved onto Saturday, week 4's long run is 10 of 13 mi: over the share in a third week.
    assert_eq!(
        named(&[removed(134)]),
        changes(&single(away_cards(analyse(
            &plan_with(10.0),
            spans.clone(),
            date(28),
            |it| it
        ))))
    );
    assert_eq!(
        named(&[(133, Some("Run 134")), removed(134)]),
        changes(&single(away_cards(analyse(
            &plan_with(2.0),
            spans,
            date(28),
            |it| it
        ))))
    );
}

#[test]
fn a_removed_session_moves_to_the_nearest_free_easy_run_of_its_week_the_earlier_on_a_tie_never_onto_a_held_day_ac_67(
) {
    // Week 1 analysed on its Monday: easy runs Tuesday and Thursday around Wednesday's T session, then Friday and a
    // Sunday long run far from both.
    let week = danjels_plan(&[
        run(107, 7, easy(8.0)),
        run(108, 8, easy(6.0)),
        workout(109, 9, session(3, t_rep(1.0)), "Wed T"),
        run(110, 10, easy(6.0)),
        run(111, 11, easy(8.0)),
        run(113, 13, long(10.0)),
    ]);
    let wednesday = away_on(date(9));
    let target = |spans: Vec<CalendarSpan>| -> BTreeSet<i64> {
        let card = single(
            away_cards(analyse(&week, spans, date(7), |it| it))
                .into_iter()
                .filter(|s| revise(s).stretch.first == date(9))
                .collect(),
        );
        changes(&card)
            .into_iter()
            .filter(|(_, v)| v.as_deref() == Some("Wed T"))
            .map(|(k, _)| k)
            .collect()
    };

    assert_eq!(
        BTreeSet::from([108]),
        target(vec![wednesday.clone()]),
        "a tie: the earlier"
    );
    assert_eq!(
        BTreeSet::from([110]),
        target(vec![
            wednesday.clone(),
            away(date(8), date(8), Availability::Limited, None)
        ]),
        "Tuesday limited"
    );
    // Away Friday to Sunday before: its 3-day window, Monday to Wednesday, holds Tuesday.
    assert_eq!(
        BTreeSet::from([110]),
        target(vec![wednesday, away_from(date(4), date(6))]),
        "Tuesday in a return window"
    );
}

#[test]
fn a_removed_session_moves_within_its_own_week_only_never_onto_the_next_week_s_easy_run_ac_67() {
    // Away Tuesday to Thursday of week 1, removing both easy runs around the session; week 2 is all easy runs.
    let mut workouts = vec![
        run(107, 7, easy(8.0)),
        run(108, 8, easy(6.0)),
        workout(109, 9, session(3, t_rep(1.0)), "Wed T"),
        run(110, 10, easy(6.0)),
        run(113, 13, long(10.0)),
    ];
    workouts.extend((14..=17).map(|it| run(100 + it as i64, it, easy(8.0))));
    workouts.push(run(120, 20, long(10.0)));
    let weeks = danjels_plan(&workouts);

    let card = single(away_cards(analyse(
        &weeks,
        vec![away_from(date(8), date(10))],
        date(7),
        |it| it,
    )));

    // Sunday's long run, in the window, becomes easy running; the session is only removed.
    assert_eq!(
        named(&[
            removed(108),
            removed(109),
            removed(110),
            (113, Some("Easy 10.0 mi"))
        ]),
        changes(&card)
    );
}

#[test]
fn daniels_a_long_run_moves_6_days_before_the_race_but_not_5_and_a_session_4_days_before_it_but_not_3_ac_68(
) {
    // Race Sunday 03-21, analysed the Sunday before.
    let race = date(20);
    let race_run = run(
        120,
        20,
        vec![StepNode::Leaf(easy_mi(6.2, step_labels::RACE))],
    );

    let card = |removed_workout: &PlanWorkout,
                others: &[PlanWorkout],
                easy_day: i32|
     -> BTreeMap<i64, Option<String>> {
        let mut workouts = others.to_vec();
        workouts.push(removed_workout.clone());
        workouts.push(run(100 + easy_day as i64, easy_day, easy(5.0)));
        workouts.push(race_run.clone());
        let week = plan(
            &workouts,
            TrainingMethod::Daniels(DanielsMethod::default()),
            Some(race),
        );
        changes(&single(away_cards(analyse(
            &week,
            vec![away_on(date(removed_workout.day))],
            today(),
            |mut it| {
                it.race_date = Some(race);
                it
            },
        ))))
    };

    let long_run = workout(117, 17, long(10.0), "Thu long");
    assert_eq!(
        named(&[(114, Some("Thu long")), removed(117)]),
        card(&long_run, &[], 14),
        "6 days before"
    );
    assert_eq!(
        named(&[removed(117)]),
        card(&long_run, &[], 15),
        "5 days before"
    );

    let session_run = workout(115, 15, session(1, t_rep(1.0)), "Tue T");
    let monday_long = [run(114, 14, long(12.0))];
    assert_eq!(
        named(&[removed(115), (116, Some("Tue T"))]),
        card(&session_run, &monday_long, 16),
        "4 days before"
    );
    assert_eq!(
        named(&[removed(115)]),
        card(&session_run, &monday_long, 17),
        "3 days before"
    );
}

#[test]
fn a_race_inside_the_stretch_is_never_removed_or_moved_and_the_card_removes_the_stretch_s_other_workouts_ac_63_208(
) {
    // Week 2 also holds an easy Thursday and a race on Saturday 03-20, inside a Thursday-to-Sunday stretch.
    let race = date(19);
    let mut workouts = workouts_of(&steady());
    workouts.push(run(117, 17, easy(5.0)));
    workouts.push(run(
        119,
        19,
        vec![StepNode::Leaf(easy_mi(6.2, step_labels::RACE))],
    ));
    let with_race = plan(
        &workouts,
        TrainingMethod::Daniels(DanielsMethod::default()),
        Some(race),
    );

    let card = single(away_cards(analyse(
        &with_race,
        vec![away_from(date(17), date(20))],
        today(),
        |mut it| {
            it.race_date = Some(race);
            it
        },
    )));

    assert_eq!(
        named(&[removed(117), removed(118), removed(120)]),
        changes(&card)
    );
    assert!(
        card.plan_diff
            .iter()
            .all(|l| l.label != format_display_date(race)),
        "{:?}",
        card.plan_diff
    );
}

#[test]
fn singles_a_monday_session_moves_to_wednesday_although_friday_saturday_and_sunday_already_touch_ac_67_68(
) {
    let week = plan(
        &[
            workout(107, 7, singles_session(5, 6), "Mon sub-T"),
            run(
                109,
                9,
                vec![StepNode::Leaf(easy_min(50, step_labels::EASY))],
            ),
            run(111, 11, singles_session(5, 6)),
            run(112, 12, singles_session(5, 6)),
            run(
                113,
                13,
                vec![StepNode::Leaf(easy_min(80, step_labels::LONG))],
            ),
        ],
        singles(),
        None,
    );

    let card = single(away_cards(analyse(
        &week,
        vec![away_on(date(7))],
        date(6),
        |it| it,
    )));

    assert_eq!(
        named(&[removed(107), (109, Some("Mon sub-T"))]),
        changes(&card)
    );
    let moved_description = match single(
        revise(&card)
            .ops
            .into_iter()
            .filter(|op| op.workout_id() == 109)
            .collect(),
    ) {
        RevisionOp::Replace { description, .. } => description,
        other => panic!("not a replacement: {other:?}"),
    };
    assert_eq!(
        single(
            week.workouts
                .iter()
                .filter(|w| w.workout.id == 107)
                .collect()
        )
        .workout
        .description,
        Some(moved_description)
    );
    assert_eq!(
        Some(&PlanDiffLine {
            label: format_display_date(date(9)),
            now: "Run 109".to_string(),
            proposed: Some("Mon sub-T".to_string()),
        }),
        card.plan_diff.last()
    );
}

#[test]
fn singles_a_session_moves_2_days_before_the_race_but_not_1_ac_68() {
    let race = date(13);

    let card = |easy_day: i32| {
        // Monday's long run keeps the easy run easy: a week of three runs with none would take it as its long run.
        let week = plan(
            &[
                run(
                    107,
                    7,
                    vec![StepNode::Leaf(easy_min(40, step_labels::LONG))],
                ),
                workout(109, 9, singles_session(5, 6), "Wed sub-T"),
                run(
                    100 + easy_day as i64,
                    easy_day,
                    vec![StepNode::Leaf(easy_min(40, step_labels::EASY))],
                ),
                run(
                    113,
                    13,
                    vec![StepNode::Leaf(easy_min(30, step_labels::RACE))],
                ),
            ],
            singles(),
            Some(race),
        );
        single(away_cards(analyse(
            &week,
            vec![away_on(date(9))],
            today(),
            |mut it| {
                it.race_date = Some(race);
                it
            },
        )))
    };

    assert_eq!(named(&[removed(109)]), changes(&card(12)));
    assert_eq!(
        named(&[removed(109), (111, Some("Wed sub-T"))]),
        changes(&card(11))
    );
}

#[test]
fn singles_a_5k_s_long_run_moves_2_days_before_the_race_but_not_1_as_its_race_week_keeps_it_a_10k_s_not_within_6_days(
) {
    let race = date(13);

    let card = |race_distance_m: f64, easy_day: i32| {
        let week = plan(
            &[
                run(
                    107,
                    7,
                    vec![StepNode::Leaf(easy_min(50, step_labels::EASY))],
                ),
                workout(
                    109,
                    9,
                    vec![StepNode::Leaf(easy_min(50, step_labels::LONG))],
                    "Wed long",
                ),
                run(
                    100 + easy_day as i64,
                    easy_day,
                    vec![StepNode::Leaf(easy_min(50, step_labels::EASY))],
                ),
                run(
                    113,
                    13,
                    vec![StepNode::Leaf(easy_min(30, step_labels::RACE))],
                ),
            ],
            singles(),
            Some(race),
        );
        changes(&single(away_cards(analyse(
            &week,
            vec![away_on(date(9))],
            today(),
            |mut it| {
                it.race_date = Some(race);
                it.plan_intent.race_week = Some(singles().race_week(race_distance_m));
                it
            },
        ))))
    };

    assert_eq!(
        named(&[removed(109), (111, Some("Wed long"))]),
        card(FIVE_K_M, 11)
    );
    assert_eq!(named(&[removed(109)]), card(FIVE_K_M, 12));
    assert_eq!(named(&[removed(109)]), card(TEN_K_M, 11));
}

#[test]
fn a_stretch_the_record_lists_one_wholly_past_or_one_changing_nothing_gives_no_card_one_changing_its_window_does_ac_61_79(
) {
    let spans = vec![away_from(date(14), date(16))];
    let recorded = PlanIntent {
        away_stretches: vec![DateStretch::new(date(14), date(16))],
        ..Default::default()
    };
    let other = PlanIntent {
        away_stretches: vec![DateStretch::new(date(14), date(15))],
        ..Default::default()
    };
    let steady = steady();

    assert!(
        away_cards(analyse(&steady, spans.clone(), today(), |mut it| {
            it.plan_intent = recorded;
            it
        }))
        .is_empty()
    );
    assert_eq!(
        1,
        away_cards(analyse(&steady, spans, today(), |mut it| {
            it.plan_intent = other;
            it
        }))
        .len()
    );
    // Wholly before today: its window still holds runs after today, but the card is gone; one ending today stays
    // until today's run is done (REQUEST 14).
    assert!(away_cards(analyse_today(&steady, vec![away_from(date(3), date(7))])).is_empty());
    assert_eq!(
        1,
        away_cards(analyse_today(&steady, vec![away_from(date(3), date(8))])).len()
    );
    assert!(away_cards(analyse(
        &steady,
        vec![away_from(date(3), date(8))],
        today(),
        |it| ran_on(today(), it)
    ))
    .is_empty());

    // Wednesday 03-10 to Sunday 03-14 minus runs: a plan with a run Monday 03-15 and a session Tuesday 03-16 only.
    let gap = danjels_plan(&[
        run(114, 14, easy(5.0)),
        run(115, 15, session(3, t_rep(1.0))),
    ]);
    let window_only = single(away_cards(analyse_today(
        &gap,
        vec![away_from(date(9), date(13))],
    )));
    assert_eq!(
        BTreeSet::from([115]),
        changes(&window_only).into_keys().collect::<BTreeSet<_>>()
    );
    let easy_only = danjels_plan(&[run(114, 14, easy(5.0))]);
    assert!(away_cards(analyse_today(
        &easy_only,
        vec![away_from(date(9), date(13))]
    ))
    .is_empty());
}

#[test]
fn two_stretches_give_two_cards_each_with_its_own_fingerprint_and_a_normal_span_none_ac_61_78_83() {
    let steady = steady();
    let two = away_cards(analyse_today(
        &steady,
        vec![away_on(date(14)), away_on(date(21))],
    ));

    assert_eq!(
        vec![date(14), date(21)],
        two.iter()
            .map(|it| revise(it).stretch.first)
            .collect::<Vec<_>>()
    );
    assert_ne!(two[0].fingerprint, two[1].fingerprint);

    let normal = analyse_today(
        &steady,
        vec![away(date(14), date(20), Availability::Normal, None)],
    );
    assert!(
        normal
            .iter()
            .all(|it| it.rule_id != RuleIds::AWAY && it.rule_id != RuleIds::LIMITED),
        "{normal:?}"
    );
}

#[test]
fn a_rejected_card_stays_hidden_while_its_stretch_and_workouts_read_the_same_and_returns_when_either_changes_ac_78(
) {
    let spans = vec![away_from(date(14), date(16))];
    let steady = steady();
    let card = single(away_cards(analyse_today(&steady, spans.clone())));
    let rejected = |mut input: AnalysisInput| {
        input.rejected_fingerprints = BTreeSet::from([card.fingerprint.clone()]);
        input
    };

    assert!(away_cards(analyse(&steady, spans.clone(), today(), rejected)).is_empty());
    // A later analysis day changes nothing it compared.
    assert_eq!(
        card.fingerprint,
        single(away_cards(analyse(&steady, spans.clone(), date(9), |it| {
            it
        })))
        .fingerprint
    );
    // Its workout's text changed, or its days.
    let renamed = danjels_plan(
        &steady
            .workouts
            .iter()
            .map(|it| {
                if it.workout.id == 114 {
                    PlanWorkout {
                        name: "Renamed".to_string(),
                        ..it.workout.clone()
                    }
                } else {
                    it.workout.clone()
                }
            })
            .collect::<Vec<_>>(),
    );
    assert_eq!(
        1,
        away_cards(analyse(&renamed, spans, today(), rejected)).len()
    );
    assert_eq!(
        1,
        away_cards(analyse(
            &steady,
            vec![away_from(date(14), date(17))],
            today(),
            rejected
        ))
        .len()
    );
}

#[test]
fn an_away_card_is_writable_only_on_a_plan_running_coach_revises_with_its_method_known_and_its_steps_labelled_ac_75(
) {
    let spans = vec![away_from(date(14), date(16))];
    let steady = steady();
    for &revisable in Revisable::ALL {
        for method_known in [true, false] {
            for fully_labelled in [true, false] {
                let card = single(away_cards(analyse(
                    &steady,
                    spans.clone(),
                    today(),
                    |mut it| {
                        it.revisable = revisable;
                        it.method_known = method_known;
                        it.fully_labelled = fully_labelled;
                        it
                    },
                )));
                let expected = revisable == Revisable::Yes && method_known && fully_labelled;
                assert_eq!(
                    expected, card.writable,
                    "{revisable:?} {method_known} {fully_labelled}"
                );
                // Why it is advisory when the plan is not one RunningCoach revises; the rule's notice otherwise.
                assert_eq!(
                    revisable.reason().map(str::to_string),
                    card.advisory_reason,
                    "{revisable:?}"
                );
            }
        }
    }
}

#[test]
fn an_away_card_is_advisory_by_default_and_none_shows_while_a_rule_8_override_is_active_ac_75_76() {
    let spans = vec![away_from(date(14), date(16))];
    let steady = steady();
    let card = single(away_cards(analyse_today(&steady, spans.clone())));

    assert!(!card.writable);
    assert_eq!(
        Revisable::NotBuiltHere.reason().map(str::to_string),
        card.advisory_reason
    );
    let injured = analyse(&steady, spans, today(), |mut it| {
        it.injury_reports = vec![InjuryReport::new(today(), "sore calf", None)];
        it
    });
    assert!(
        !injured.is_empty() && injured.iter().all(|it| it.rule_id != RuleIds::AWAY),
        "{injured:?}"
    );
}

#[test]
fn rule_0_counts_no_day_of_an_away_stretch_the_record_lists_as_missed_ac_74() {
    // A run every day but 10-16 Mar 2027; analysed on 18 Mar.
    let on = ymd(2027, 3, 18);
    let gone = ymd(2027, 3, 10)..=ymd(2027, 3, 16);
    let runs: Vec<RunActivity> = (0..)
        .map(|d| on - Duration::weeks(12) + Duration::days(d))
        .take_while(|it| *it < on)
        .filter(|it| !gone.contains(it))
        .map(|it| activity(format!("a{it}"), it))
        .collect();
    let daily = danjels_plan(
        &(17..=30)
            .map(|it| run(it as i64, it, easy(5.0)))
            .collect::<Vec<_>>(),
    );
    let recorded = PlanIntent {
        away_stretches: vec![DateStretch::new(ymd(2027, 3, 10), ymd(2027, 3, 16))],
        ..Default::default()
    };

    let rule0 = |intent: PlanIntent| -> Vec<Suggestion> {
        let mut it = input(Some(daily.clone()), on);
        it.activities = runs.clone();
        it.goal_time_sec = Some(GOAL_50_00);
        it.plan_intent = intent;
        rules_engine::analyse(&it)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(0))
            .collect()
    };

    assert!(!rule0(PlanIntent::NONE).is_empty());
    assert!(rule0(recorded).is_empty());
}

#[test]
fn a_race_plan_with_a_goal_shows_rule_0_s_goal_line_for_a_6_28_day_stretch_before_race_day_moving_it_1_percent_a_week_ac_214(
) {
    let race = date(27);
    let steady = steady();

    let card = |last: i32, before: Option<GoalBeforeLayoff>| {
        single(away_cards(analyse(
            &steady,
            vec![away_from(date(9), date(last))],
            today(),
            |mut it| {
                it.race_date = Some(race);
                it.goal_time_sec = Some(GOAL_50_00);
                it.goal_before_layoff = before;
                it
            },
        )))
    };

    let fourteen = card(22, None);
    assert_eq!(vec!["Goal 50:00 → 51:00".to_string()], fourteen.notes);
    assert_eq!(
        Some(GoalUpdate {
            goal_sec: 3060,
            from: GoalBeforeLayoff {
                layoff_start: date(9),
                goal_sec: GOAL_50_00,
                layoff_last: date(22),
            },
        }),
        revise(&fourteen).goal
    );

    let six = card(14, None);
    assert_eq!(vec!["Goal 50:00 stays".to_string()], six.notes);
    assert_eq!(None, revise(&six).goal);

    // A goal a layoff overlapping the stretch moved is moved again from the goal before it, never twice.
    let moved = card(
        22,
        Some(GoalBeforeLayoff {
            layoff_start: date(10),
            goal_sec: 2950,
            layoff_last: date(20),
        }),
    );
    assert_eq!(vec!["Goal 50:00 → 50:09".to_string()], moved.notes);
    assert_eq!(
        Some(GoalUpdate {
            goal_sec: 3009,
            from: GoalBeforeLayoff {
                layoff_start: date(9),
                goal_sec: 2950,
                layoff_last: date(22),
            },
        }),
        revise(&moved).goal
    );
}

#[test]
fn a_race_plan_s_card_whose_window_runs_into_the_peak_or_taper_carries_the_later_race_note_and_realign_when_realigned_ac_77(
) {
    // Race Sunday 03-28: its week starts 03-22, its peak week three weeks before, 03-01.
    let race = date(27);
    // Wednesday 03-10 to Friday 03-12; its 3-day window runs to Monday 03-15.
    let spans = vec![away_from(date(9), date(11))];
    let steady = steady();

    let card = |race_date: NaiveDate,
                on: Vec<CalendarSpan>,
                configure: &dyn Fn(AnalysisInput) -> AnalysisInput| {
        revise(&single(away_cards(analyse(
            &steady,
            on,
            today(),
            |mut it| {
                it.race_date = Some(race_date);
                configure(it)
            },
        ))))
    };
    let unchanged = |it: AnalysisInput| it;

    // The peak week must start after the window's last day: Monday 03-22 plus a week, then the race's three weeks on.
    let note = LaterRaceNote {
        earliest_race_date: ymd(2027, 4, 18),
    };
    assert_eq!(
        Some(note.clone()),
        card(race, spans.clone(), &unchanged).later_race
    );
    assert!(
        !card(race, spans.clone(), &unchanged).realign_offered,
        "an external plan is not realigned"
    );
    // The analysis sets what a plan is realigned from only for a plan that is realigned (COR-6).
    let realigned = |mut input: AnalysisInput| {
        input.revisable = Revisable::Yes;
        input.realign_input = Some(realign());
        input
    };
    let revisable = card(race, spans.clone(), &realigned);
    assert_eq!(
        (Some(note), true),
        (revisable.later_race, revisable.realign_offered)
    );
    assert!(
        !card(race, spans.clone(), &|mut it: AnalysisInput| {
            it.revisable = Revisable::Yes;
            it
        })
        .realign_offered,
        "a record without its run days is not realigned"
    );

    // A window that ends before the peak week, a stretch with no window, and a plan with no race carry neither.
    let later = card(race + Duration::weeks(6), spans.clone(), &realigned);
    assert_eq!((None, false), (later.later_race, later.realign_offered));
    assert_eq!(
        None,
        card(race, vec![away_on(date(9))], &realigned).later_race
    );
    let base = card(race, spans, &|it: AnalysisInput| {
        let mut it = realigned(it);
        it.plan_intent = PlanIntent {
            plan_type: PlanType::Base,
            ..Default::default()
        };
        it
    });
    assert_eq!((None, false), (base.later_race, base.realign_offered));
}

#[test]
fn an_away_card_s_later_race_note_reads_the_plan_s_stored_taper_its_peak_that_many_weeks_before_race_week_ac_77_test_3(
) {
    // Race Sunday 03-28, race week from 03-22; away Wednesday 03-10 to Friday 03-12, its 3-day window to Monday 03-15.
    let spans = vec![away_from(date(9), date(11))];
    let steady = steady();

    let note = |taper_weeks: Option<i32>| {
        revise(&single(away_cards(analyse(
            &steady,
            spans.clone(),
            today(),
            |mut it| {
                it.race_date = Some(date(27));
                it.plan_intent.taper_weeks = taper_weeks;
                it
            },
        ))))
        .later_race
    };

    // A half's one taper week: its peak week of 03-08, two weeks out, must start after 03-15, so it races on 04-11.
    assert_eq!(
        Some(LaterRaceNote {
            earliest_race_date: ymd(2027, 4, 11)
        }),
        note(Some(1))
    );
    // A 10K's taper in race week alone: its peak week of 03-15, the week before race week, races on 04-04.
    assert_eq!(
        Some(LaterRaceNote {
            earliest_race_date: ymd(2027, 4, 4)
        }),
        note(Some(0))
    );
    // A plan that states no taper, as an external plan: the peak 3 weeks out.
    assert_eq!(
        Some(LaterRaceNote {
            earliest_race_date: ymd(2027, 4, 18)
        }),
        note(None)
    );
}

#[test]
fn past_28_days_the_goal_line_asks_for_a_new_race_and_moves_nothing_and_no_goal_race_or_race_plan_shows_none_ac_216(
) {
    let race = date(27);
    let spans = vec![away_from(date(9), date(37))];
    let steady = steady();
    let goal = |mut input: AnalysisInput| {
        input.race_date = Some(race);
        input.goal_time_sec = Some(GOAL_50_00);
        input
    };

    let long_card = single(away_cards(analyse(&steady, spans.clone(), today(), goal)));
    assert_eq!(
        vec!["Goal 50:00: choose a new race".to_string()],
        long_card.notes
    );
    assert_eq!(None, revise(&long_card).goal);

    assert!(single(away_cards(analyse(
        &steady,
        spans.clone(),
        today(),
        |mut it| {
            it.race_date = Some(race);
            it
        }
    )))
    .notes
    .is_empty());
    let base = |input: AnalysisInput| {
        let mut it = goal(input);
        it.plan_intent = PlanIntent {
            plan_type: PlanType::Base,
            ..Default::default()
        };
        it
    };
    assert!(single(away_cards(analyse(&steady, spans, today(), base)))
        .notes
        .is_empty());
    let after_race = vec![away_from(date(9), date(22))];
    assert!(
        single(away_cards(analyse(&steady, after_race, today(), |it| {
            let mut it = goal(it);
            it.race_date = Some(date(8));
            it
        })))
        .notes
        .is_empty()
    );
}

#[test]
fn the_race_is_exempt_generated_as_without_the_stretch_capped_days_around_it_easy_and_never_on_the_card_ac_210(
) {
    let method = TrainingMethod::Daniels(DanielsMethod::default());
    let athlete_request = |availability| {
        plan_fixtures::athlete_request(
            &method,
            5,
            12,
            1.0,
            None,
            &availability,
            &BTreeMap::new(),
            &BTreeSet::new(),
            chrono::Weekday::Sat,
            chrono::Weekday::Sun,
        )
    };
    let race_date = plan_fixtures::spec(&athlete_request(
        crate::plan_availability::PlanAvailability::none(),
    ))
    .race_date()
    .expect("a race plan has a race date");
    // Thursday 9 days before the Saturday race to the Wednesday 3 days before it: 7 days.
    let stretch = DateStretch::new(race_date - Duration::days(9), race_date - Duration::days(3));
    let (with, without) = plan_fixtures::plans(&athlete_request(plan_fixtures::away(
        &[stretch.first..=stretch.last],
        Availability::Unavailable,
        None,
    )));

    let race = single(
        with.workouts
            .iter()
            .filter(|it| it.kind == WorkoutKind::Race)
            .collect(),
    );
    assert_eq!(
        single(
            without
                .workouts
                .iter()
                .filter(|it| it.kind == WorkoutKind::Race)
                .collect()
        ),
        race
    );
    assert_eq!(
        CheckStatus::Pass,
        single(
            PlanVerifier::pre_write_generated(&with, plan_fixtures::today())
                .checks
                .into_iter()
                .filter(|it| it.name == CheckNames::RACE_DATE)
                .collect()
        )
        .status
    );

    // The window's first half, at 50% of V_pre, the volume of the clean week before the stretch's.
    let unit = method.volume_unit();
    let v_pre = plan_fixtures::planned_week_volume(&with, race.week_index - 2, unit);
    let cap = graded_return::cap_from_share(
        graded_return::HALF_SHARE,
        v_pre,
        with.spec.runs_per_week,
        unit,
        DistanceUnit::MI,
    ) as f64
        * progression_rule::rounding_unit(unit, DistanceUnit::MI);
    for day in [race_date - Duration::days(2), race_date - Duration::days(1)] {
        let runs: Vec<_> = with.workouts.iter().filter(|it| it.date == day).collect();
        assert!(runs.len() <= 1, "{day} {runs:?}");
        for run in runs {
            let step = match single(run.steps.clone()) {
                StepNode::Leaf(leaf) => leaf,
                other => panic!("not a leaf: {other:?}"),
            };
            assert_eq!(Zone::E, workout_classifier::leaf_zone(&step), "{day}");
            assert!(run.volume <= cap + 1e-6, "{day} {} over {cap}", run.volume);
        }
    }

    let spans = vec![away_from(stretch.first, stretch.last)];
    let card = single(
        plan_fixtures::analyse(
            &without,
            without.intent.clone(),
            without.spec.race_date(),
            &spans,
            &without.written(),
        )
        .into_iter()
        .filter(|it| it.rule_id == RuleIds::AWAY)
        .collect(),
    );
    let race_id = single(
        without
            .written()
            .into_iter()
            .filter(|it| it.day == race.day)
            .collect(),
    )
    .id;
    let ops = revise(&card).ops;
    assert!(ops.iter().all(|it| it.workout_id() != race_id), "{ops:?}");
    assert!(
        card.plan_diff
            .iter()
            .all(|it| it.label != format_display_date(race_date)),
        "{:?}",
        card.plan_diff
    );
    assert!(!card.plan_diff.is_empty());
}

#[test]
fn a_weekday_limited_date_is_no_limited_day_no_limited_card_no_lost_down_week_no_stored_stretch_no_exemption_ac_233(
) {
    let method = TrainingMethod::Daniels(DanielsMethod::default());
    let request = plan_fixtures::athlete_request(
        &method,
        5,
        12,
        1.0,
        Some(3),
        &crate::plan_availability::PlanAvailability::none(),
        &BTreeMap::new(),
        &BTreeSet::new(),
        chrono::Weekday::Sat,
        chrono::Weekday::Sun,
    );
    let mut limited_request = request.clone();
    limited_request.limited_weekdays = BTreeMap::from([(THU, Some(1800))]);
    let limited = plan_fixtures::generate(&limited_request);
    let plain = plan_fixtures::generate(&request);
    let intent = &limited.intent;

    assert!(plan_fixtures::analyse(
        &limited,
        intent.clone(),
        limited.spec.race_date(),
        &[],
        &limited.written(),
    )
    .iter()
    .all(|it| it.rule_id != RuleIds::LIMITED));
    assert!(!intent.down_week_indexes.is_empty());
    assert_eq!(plain.intent.down_week_indexes, intent.down_week_indexes);
    assert_eq!(BTreeMap::from([(THU, Some(1800))]), intent.limited_weekdays);
    assert!(
        intent.away_stretches.is_empty()
            && intent.limited_stretches.is_empty()
            && intent.capped_stretches.is_empty(),
        "{intent:?}"
    );
    let spec = &limited.spec;
    let mut expected = intent.down_week_indexes.clone();
    expected.extend(intent.down_week_indexes.iter().map(|it| it + 1));
    assert_eq!(
        expected,
        intent.exempt_week_indexes(spec.folder_start(), Some(spec.start_date))
    );
}
