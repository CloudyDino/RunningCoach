//! Mirrors `TooHardPlanTest.kt`: the too-hard Realign card (too-hard SPEC AC 5–27, rulings R1–R4) on
//! synthetic Daniels plans from Monday 15 Feb 2027, five runs a week, for an athlete who ran a steady
//! week before the plan; by default analysed on Thursday 4 Mar, after two completed plan weeks.
//!
//! The Kotlin suite builds each plan's `PlanRecord` (`DtoMapping.planRecord`) and reads `revisable`
//! and `realignInput` from it; those live in the app crate, so [`Record`] holds what that record
//! carries for these cases, and [`Record::revisable`] and [`Record::realign_input`] mirror
//! `PlanRecordAnalysis.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::availability::Availability;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::{monday_on_or_before, week_index_from};
use crate::calendar_span::{CalendarSpan, EventSpans, InjuryCalendarReport};
use crate::constants::{LOOKBACK_WEEKS, METERS_PER_MILE, TEN_K_M};
use crate::date_format::format_short_date;
use crate::date_stretch::DateStretch;
use crate::hard_days::WorkoutKind;
use crate::injury_report::{calendar_injury_reports, InjuryReport};
use crate::layoff_rule::LayoffRule;
use crate::new_territory;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_goal::{PlanGoal, PlanGoalInput};
use crate::plan_intent::PlanIntent;
use crate::plan_request_validator;
use crate::plan_type::PlanType;
use crate::progression_rule::{self, ProgressionBasis};
use crate::realign_input::{RealignInput, RealignOption};
use crate::realign_proposal::RealignProposal;
use crate::realigner::{Realigner, TOO_CLOSE};
use crate::revisable::Revisable;
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_activity::RunActivity;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::training_method::{DanielsMethod, TrainingMethod};
use crate::volume_format::format_volume;
use crate::workout_classifier;
use crate::workout_model::{DistanceUnit, VolumeUnit};

const RISES: &str = "the plan rises faster than your recent running.";
const PEAK: &str = "the plan's peak is more than 1.5 times your biggest week of the past year.";

const RUNS: i32 = 5;
const BASE_WEEKS: i32 = 12;
const PRE_WEEKS: i64 = 10;
const PRE_MILES: f64 = 20.0;

// Short of the plan, but above half of it.
const BEHIND: f64 = 0.7;

// The share of the plan R1 counts as keeping up.
const KEPT_UP: f64 = 0.85;
const SPAN_ID: i64 = 71;
const OWNER: &str = "i900071";

const MILE: f64 = METERS_PER_MILE;
const UNIT: VolumeUnit = VolumeUnit::DistanceM;

fn method() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn plan_start() -> NaiveDate {
    NaiveDate::from_ymd_opt(2027, 2, 15).expect("a real date")
}

fn weeks(n: i64) -> Duration {
    Duration::weeks(n)
}

fn days(n: i64) -> Duration {
    Duration::days(n)
}

fn today() -> NaiveDate {
    plan_start() + weeks(2) + days(3)
}

fn tolerance() -> f64 {
    progression_rule::rounding_tolerance(UNIT)
}

/// A five-run build rise: a mile a weekly run.
fn rise() -> f64 {
    progression_rule::build_rise(RUNS, MILE)
}

/// A tenth of a mile, the unit the generator sizes runs in.
fn unit_volume() -> f64 {
    progression_rule::rounding_unit(UNIT, DistanceUnit::MI)
}

const PRE_RUN_DAYS: [Weekday; 5] = [
    Weekday::Mon,
    Weekday::Tue,
    Weekday::Thu,
    Weekday::Sat,
    Weekday::Sun,
];

/// `monday.with(day)`.
fn with_day(monday: NaiveDate, day: Weekday) -> NaiveDate {
    monday
        + days(day.num_days_from_monday() as i64 - monday.weekday().num_days_from_monday() as i64)
}

fn run(date: NaiveDate, distance: f64) -> RunActivity {
    RunActivity {
        id: format!("a{date}"),
        start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
        r#type: Some("Run".to_string()),
        distance_m: Some(distance),
        moving_time_sec: Some((distance / MILE * 600.0) as i32),
        elapsed_time_sec: None,
        race: false,
        paired_event_id: None,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

/// `miles` a week over five runs in each week from `from`'s Monday, the runs before `until` only.
fn steady(miles: f64, from: NaiveDate, until: NaiveDate) -> Vec<RunActivity> {
    let mut runs = vec![];
    let mut monday = monday_on_or_before(from);
    while monday < until {
        for day in PRE_RUN_DAYS {
            let date = with_day(monday, day);
            if date < until {
                runs.push(run(date, miles * MILE / RUNS as f64));
            }
        }
        monday += weeks(1);
    }
    runs
}

/// Ten steady weeks of `miles` before the plan's start.
fn pre_plan(miles: f64) -> Vec<RunActivity> {
    steady(miles, plan_start() - weeks(PRE_WEEKS), plan_start())
}

/// `plan`'s workouts run at `share` of their volume on their days before `until`, from `from`.
fn followed_from(
    plan: &AnalysedPlan,
    share: f64,
    until: NaiveDate,
    from: NaiveDate,
) -> Vec<RunActivity> {
    plan.workouts
        .iter()
        .filter(|w| w.date >= from && w.date < until)
        .map(|w| run(w.date, w.volume * share))
        .collect()
}

fn followed(plan: &AnalysedPlan, share: f64, until: NaiveDate) -> Vec<RunActivity> {
    followed_from(plan, share, until, NaiveDate::MIN)
}

fn cat(parts: &[&[RunActivity]]) -> Vec<RunActivity> {
    parts.iter().flat_map(|p| p.iter().cloned()).collect()
}

fn analysed(plan: &GeneratedPlan) -> AnalysedPlan {
    let spec = &plan.spec;
    let written = plan.written();
    workout_classifier::classify(
        &plan.preview_folder(),
        &written,
        &method(),
        spec.race_date(),
        &workout_classifier::labelled_paces(&written),
        Some(spec.start_date),
        false,
        DistanceUnit::MI,
        false,
    )
}

fn basis_on(history: &[RunActivity], day: NaiveDate) -> ProgressionBasis {
    analytics::volume_basis(history, day, UNIT, &[], &[])
}

/// The Kotlin `plan`'s named defaults.
struct PlanArgs {
    goal: PlanGoalInput,
    history: Option<Vec<RunActivity>>,
    current: Option<f64>,
    ceiling: Option<f64>,
    start: NaiveDate,
    down_week_every: Option<i32>,
}

impl Default for PlanArgs {
    fn default() -> Self {
        PlanArgs {
            goal: PlanGoalInput::Base { weeks: BASE_WEEKS },
            history: None,
            current: None,
            ceiling: None,
            start: plan_start(),
            down_week_every: None,
        }
    }
}

/// A plan of `goal` from `start` for the athlete with `history` before it, built from their basis
/// then, or from a typed `current` volume, to the `ceiling` typed, else the default target, with
/// down weeks every `down_week_every`.
fn plan(args: PlanArgs) -> GeneratedPlan {
    let history = args.history.unwrap_or_else(|| pre_plan(PRE_MILES));
    let built = basis_on(&history, args.start);
    let basis = match args.current {
        Some(current) => ProgressionBasis {
            current_volume: Some(current),
            current_volume_edited: true,
            ..built
        },
        None => built,
    };
    let mut request = plan_fixtures::request(
        &method(),
        12,
        RUNS,
        &BTreeSet::new(),
        Weekday::Sun,
        TEN_K_M,
        Weekday::Sat,
        Some(plan_fixtures::GENEROUS_CEILING),
        Some(plan_fixtures::five_k_anchor()),
        Some(plan_fixtures::GENEROUS_CEILING),
        None,
        args.down_week_every,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    request.goal = args.goal;
    request.today = args.start - days(3);
    request.start_date = Some(args.start);
    request.basis = basis;
    request.volume_ceiling = args
        .ceiling
        .or_else(|| plan_request_validator::default_ceiling(&request));
    plan_fixtures::generate(&request)
}

/// The Saturday of the plan's 16th week.
fn race_day() -> NaiveDate {
    with_day(plan_start() + weeks(15), Weekday::Sat)
}

/// A 10K on [`race_day`].
fn race() -> PlanGoalInput {
    PlanGoalInput::Race {
        date: Some(race_day()),
        distance_m: TEN_K_M,
    }
}

/// What `DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER)` holds that these cases read.
#[derive(Clone)]
struct Record {
    athlete_id: String,
    owner_id: String,
    external: bool,
    post_race: bool,
    race_distance_m: Option<f64>,
    run_days: BTreeSet<u32>,
    long_run_day: u32,
    peak_ceiling: Option<f64>,
    down_week_every: Option<i32>,
    build_peak_week: Option<f64>,
}

impl Record {
    /// `revisable(record, applied, athlete, OWNER)`.
    fn revisable(&self, applied: bool, athlete: &str) -> Revisable {
        if !applied {
            Revisable::NotApplied
        } else if !(self.athlete_id == athlete && self.owner_id == OWNER) {
            Revisable::OtherAthlete
        } else {
            Revisable::Yes
        }
    }

    /// `realignInput(record, applied, athlete, OWNER)`.
    fn realign_input(&self, applied: bool, athlete: &str) -> Option<RealignInput> {
        if self.external || self.post_race {
            return None;
        }
        let plan_type = if self.race_distance_m.is_some() {
            PlanType::Race
        } else {
            PlanType::Base
        };
        Realigner::realignable(plan_type, self.revisable(applied, athlete)).then(|| RealignInput {
            race_distance_m: self.race_distance_m,
            run_days: self.run_days.clone(),
            long_run_day: self.long_run_day,
            peak_ceiling: self.peak_ceiling,
            down_week_every: self.down_week_every,
            build_peak_week: self.build_peak_week,
        })
    }
}

fn record(plan: &GeneratedPlan) -> Record {
    let spec = &plan.spec;
    Record {
        athlete_id: OWNER.to_string(),
        owner_id: OWNER.to_string(),
        external: false,
        post_race: false,
        race_distance_m: match spec.goal {
            PlanGoal::Race { distance_m, .. } => Some(distance_m),
            _ => None,
        },
        run_days: plan_generator::schedule(spec)
            .run_days
            .into_iter()
            .collect(),
        long_run_day: spec.long_run_day,
        peak_ceiling: Some(spec.volume_ceiling),
        down_week_every: spec.down_week_every,
        build_peak_week: Some(spec.basis.peak_week.unwrap_or(0.0)),
    }
}

/// `plan`'s record as one built with no past-year peak, so only today's 52 weeks set the cap (COR-1).
fn no_build_peak(plan: &GeneratedPlan) -> Record {
    Record {
        build_peak_week: Some(0.0),
        ..record(plan)
    }
}

/// The Kotlin `input`'s named defaults.
#[derive(Default)]
struct In {
    day: Option<NaiveDate>,
    athlete_basis: Option<ProgressionBasis>,
    analysed: Option<AnalysedPlan>,
    intent: Option<PlanIntent>,
    basis: Option<ProgressionBasis>,
    record: Option<Record>,
    not_applied: bool,
    athlete: Option<&'static str>,
    reports: Vec<InjuryReport>,
}

/// The analysis on `day` of `plan`, judged by `intent` and the `basis` it was built from, with the
/// `history` run before it, the athlete's basis from that history unless `athlete_basis` is given;
/// for `athlete`, whose applied plan it is unless `not_applied`.
fn input(plan: &GeneratedPlan, history: &[RunActivity], o: In) -> AnalysisInput {
    let day = o.day.unwrap_or_else(today);
    let athlete_basis = o.athlete_basis.unwrap_or_else(|| basis_on(history, day));
    let analysed = o.analysed.unwrap_or_else(|| analysed(plan));
    let record = o.record.unwrap_or_else(|| record(plan));
    let athlete = o.athlete.unwrap_or(OWNER);
    let applied = !o.not_applied;
    AnalysisInput {
        today: day,
        plan: Some(analysed),
        method_known: true,
        runs_per_week: RUNS,
        volume_ceiling: Some(plan.spec.volume_ceiling),
        activities: history.to_vec(),
        activities_from: day - weeks(LOOKBACK_WEEKS as i64),
        wellness: vec![],
        injury_reports: o.reports,
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: plan.spec.race_date(),
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis,
        plan_basis: Some(o.basis.unwrap_or_else(|| plan.spec.basis.clone())),
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: Some(plan_fixtures::five_k_anchor()),
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: o.intent.unwrap_or_else(|| plan.intent.clone()),
        revisable: record.revisable(applied, athlete),
        realign_input: record.realign_input(applied, athlete),
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

fn with_spans(input: AnalysisInput, spans: &[CalendarSpan]) -> AnalysisInput {
    AnalysisInput {
        calendar_spans: spans.to_vec(),
        ..input
    }
}

fn realign_cards(input: &AnalysisInput) -> Vec<Suggestion> {
    rules_engine::analyse(input)
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::REALIGN)
        .collect()
}

fn reasons(input: &AnalysisInput) -> Vec<String> {
    realign_cards(input).into_iter().map(|s| s.reason).collect()
}

fn single<T: std::fmt::Debug>(items: Vec<T>) -> T {
    assert_eq!(1, items.len(), "{items:?}");
    items.into_iter().next().expect("one item")
}

fn proposal_of(card: &Suggestion) -> &RealignProposal {
    match &card.action {
        Some(SuggestionAction::Realign { proposal }) => proposal,
        other => panic!("not a Realign action: {other:?}"),
    }
}

/// The too-hard card's reason: why the plan is too hard ([`RISES`], [`PEAK`] or [`ran`]), then from
/// when it rebuilds (QA-12).
fn too_hard_reason(day: &str, why: &str) -> String {
    format!("This plan is above your recent running: {why} Rebuild from {day}.")
}

/// The under-completed weeks' reason, the share of their plan run in whole percent.
fn ran(percent: i32) -> String {
    format!("you ran about {percent}% of the last two weeks' plan.")
}

/// Week `i` of `plan` with its races left out, as the too-hard check reads it.
fn training(plan: &AnalysedPlan, i: i32) -> f64 {
    plan.week(i)
        .iter()
        .filter(|w| w.kind != WorkoutKind::Race)
        .map(|w| w.volume)
        .kotlin_sum()
}

fn max_training(plan: &AnalysedPlan, weeks: std::ops::Range<i32>) -> f64 {
    weeks
        .map(|i| training(plan, i))
        .fold(f64::NEG_INFINITY, f64::max)
}

/// A Base plan built from a typed 30 mi current volume for an athlete who ran 12 mi weeks: too hard
/// every way. It is too hard for the progression, not for being under-run: the spike guard holds its
/// first runs to 1.3 times the athlete's 2.4 mi runs, so their 12 mi weeks keep up with those, and
/// its later weeks still rise past what their running allows.
fn overreached() -> (GeneratedPlan, Vec<RunActivity>) {
    let history = pre_plan(12.0);
    let plan = plan(PlanArgs {
        history: Some(history.clone()),
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    (plan, history)
}

fn without_layoff(history: Vec<RunActivity>, layoff: DateStretch) -> Vec<RunActivity> {
    history
        .into_iter()
        .filter(|a| {
            let date = a.start_date_local.date();
            !(layoff.first <= date && date <= layoff.last)
        })
        .collect()
}

fn assert_close(expected: f64, actual: f64, tolerance: f64) {
    assert!(
        (expected - actual).abs() <= tolerance,
        "expected {expected}, actual {actual}"
    );
}

#[test]
fn ac_12_17_23_a_base_plan_built_from_a_typed_volume_well_above_the_athletes_running_gets_one_rebuild_from_today_card(
) {
    let (plan, pre) = overreached();
    // The athlete keeps running their own 12 mi weeks.
    let history = cat(&[&pre, &steady(12.0, plan_start(), today())]);

    let card = single(realign_cards(&input(&plan, &history, In::default())));

    assert_eq!(too_hard_reason("today", RISES), card.reason);
    let proposal = proposal_of(&card);
    assert_eq!(
        vec![RealignOption::Rebuild],
        proposal.options,
        "no layoff, no shift"
    );
    assert_eq!(Some(RealignOption::Rebuild), proposal.option);
    let rebuilt = &proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks))
        .spec;
    assert_eq!(today(), rebuilt.start_date);
    assert_eq!(
        basis_on(&history, today()).current_volume,
        Some(rebuilt.current_volume)
    );
    assert!(card.writable, "{:?}", proposal.failing_checks);
}

#[test]
fn a_normal_marked_injury_keeps_zero_plan_weeks_out_of_the_too_hard_comparison() {
    let history = pre_plan(PRE_MILES);
    let generated = plan(PlanArgs {
        history: Some(history.clone()),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    let report = single(calendar_injury_reports(&EventSpans::spans(&[
        CalendarEvent {
            last_date: today(),
            training_availability: Some("NORMAL".to_string()),
            external_id: Some(InjuryCalendarReport::active_id(
                "00000000-0000-0000-0000-000000000001",
            )),
            ..CalendarEvent::new(42, "INJURED", plan_start(), "Old injury", None, None)
        },
    ])));
    let injured_basis =
        analytics::volume_basis(&history, today(), UNIT, std::slice::from_ref(&report), &[]);
    let with_report = input(
        &generated,
        &history,
        In {
            athlete_basis: Some(injured_basis),
            reports: vec![report],
            ..Default::default()
        },
    );

    assert!(
        !realign_cards(&input(&generated, &history, In::default())).is_empty(),
        "without the report, zero weeks are under-completed"
    );
    assert!(
        realign_cards(&with_report).is_empty(),
        "reported zero weeks say nothing about plan adherence"
    );
}

#[test]
fn ac_23_once_todays_run_is_done_the_card_rebuilds_from_tomorrow() {
    let (plan, pre) = overreached();
    let history = cat(&[
        &pre,
        &steady(12.0, plan_start(), today()),
        &[run(today(), 3.0 * MILE)],
    ]);

    let card = single(realign_cards(&input(&plan, &history, In::default())));

    assert_eq!(too_hard_reason("tomorrow", RISES), card.reason);
    assert_eq!(
        today() + days(1),
        proposal_of(&card).plan().expect("a plan").spec.start_date
    );
}

#[test]
fn ac_12_r1_a_week_up_to_two_rises_and_the_rounding_tolerance_above_current_volume_passes_a_tenth_of_a_mile_more_does_not(
) {
    let plan = plan(PlanArgs {
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Run short of the plan, but over half of it, so only the progression check can fire.
    let history = cat(&[&pre_plan(30.0), &followed(&analysed, BEHIND, today())]);
    let week = week_index_from(plan_start(), today());
    let highest = max_training(&analysed, week..week + 4);
    // Current volume may rise once and hold four weeks; R1 allows one rise more.
    let edge = highest - 2.0 * rise() - tolerance();
    let cards = |current: f64| {
        let basis = ProgressionBasis {
            current_volume: Some(current),
            recent_longest_run: Some(6.0 * MILE),
            ..Default::default()
        };
        reasons(&input(
            &plan,
            &history,
            In {
                athlete_basis: Some(basis),
                record: Some(no_build_peak(&plan)),
                ..Default::default()
            },
        ))
    };

    assert_eq!(Vec::<String>::new(), cards(edge), "at the edge");
    assert_eq!(Vec::<String>::new(), cards(edge + unit_volume()), "within");
    assert_eq!(
        vec![too_hard_reason("today", RISES)],
        cards(edge - unit_volume()),
        "a unit beyond"
    );
}

#[test]
fn r1_an_athlete_who_ran_85_percent_of_the_plans_completed_weeks_is_not_judged_by_the_progression_check_84_percent_is(
) {
    let plan = plan(PlanArgs {
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    let basis = ProgressionBasis {
        current_volume: Some(15.0 * MILE),
        recent_longest_run: Some(6.0 * MILE),
        ..Default::default()
    };
    let cards = |share: f64| {
        reasons(&input(
            &plan,
            &cat(&[&pre_plan(30.0), &followed(&analysed, share, today())]),
            In {
                athlete_basis: Some(basis.clone()),
                record: Some(no_build_peak(&plan)),
                ..Default::default()
            },
        ))
    };

    assert_eq!(Vec::<String>::new(), cards(KEPT_UP));
    assert_eq!(vec![too_hard_reason("today", RISES)], cards(KEPT_UP - 0.01));
}

#[test]
fn ac_13_r2_a_remaining_week_up_to_the_1_5x_past_year_cap_and_the_tolerance_passes_a_unit_more_does_not_no_peak_no_cap(
) {
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Base { weeks: 20 },
        current: Some(30.0 * MILE),
        ceiling: Some(60.0 * MILE),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    let history = cat(&[&pre_plan(30.0), &followed(&analysed, 1.0, today())]);
    let week = week_index_from(plan_start(), today());
    let current = training(&analysed, week);
    let highest = max_training(&analysed, week..analysed.week_count());
    assert!(
        highest > current + 2.0 * rise() + tolerance(),
        "the peak is beyond the next four weeks: {highest}"
    );
    let cards = |peak_week: Option<f64>| {
        let basis = ProgressionBasis {
            current_volume: Some(current),
            recent_longest_run: Some(6.0 * MILE),
            peak_week,
            ..Default::default()
        };
        reasons(&input(
            &plan,
            &history,
            In {
                athlete_basis: Some(basis),
                record: Some(no_build_peak(&plan)),
                ..Default::default()
            },
        ))
    };
    let edge = (highest - tolerance()) / new_territory::CAP_FACTOR;
    assert!(
        edge * new_territory::CAP_FACTOR > current,
        "the cap, not current volume, binds"
    );

    assert_eq!(Vec::<String>::new(), cards(Some(edge)), "at the edge");
    assert_eq!(
        vec![too_hard_reason("today", PEAK)],
        cards(Some(edge - unit_volume() / new_territory::CAP_FACTOR)),
        "a unit beyond"
    );
    assert_eq!(
        Vec::<String>::new(),
        cards(None),
        "no prior-year peak adds no limit"
    );
}

#[test]
fn r2_a_plan_generated_at_its_default_target_never_trips_the_cap_while_the_athlete_runs_it() {
    for goal in [PlanGoalInput::Base { weeks: 20 }, race()] {
        let pre = pre_plan(30.0);
        let plan = plan(PlanArgs {
            goal,
            history: Some(pre.clone()),
            ..Default::default()
        });
        let analysed = analysed(&plan);
        assert!(plan.spec.basis.peak_week.is_some(), "the cap applies");
        for week in 1..analysed.week_count() {
            let day = plan_start() + weeks(week as i64) + days(3);
            let history = cat(&[&pre, &followed(&analysed, 1.0, day)]);

            assert_eq!(
                Vec::<String>::new(),
                reasons(&input(
                    &plan,
                    &history,
                    In {
                        day: Some(day),
                        ..Default::default()
                    }
                )),
                "{goal:?} week {week}"
            );
        }
    }
}

#[test]
fn cor_1_a_default_target_plan_run_in_full_is_held_to_the_peak_it_was_built_under_after_that_peak_leaves_the_52_weeks(
) {
    // 40 mi weeks 52 to 49 weeks before the plan, then 10 mi weeks: the default target is held to
    // the 40 mi peak.
    let pre = cat(&[
        &steady(40.0, plan_start() - weeks(52), plan_start() - weeks(48)),
        &steady(10.0, plan_start() - weeks(48), plan_start()),
    ]);
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Base { weeks: 16 },
        history: Some(pre.clone()),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    assert_eq!(Some(40.0 * MILE), plan.spec.basis.peak_week);
    assert_eq!(Some(40.0 * MILE), record(&plan).build_peak_week);
    let mut aged_out = false;
    for week in 1..analysed.week_count() {
        let day = plan_start() + weeks(week as i64) + days(3);
        let history = cat(&[&pre, &followed(&analysed, 1.0, day)]);
        let todays = basis_on(&history, day);
        let remaining = max_training(
            &analysed,
            week_index_from(plan_start(), day)..analysed.week_count(),
        );
        let todays_cap = new_territory::cap(
            todays.peak_week.expect("a peak week"),
            todays.current_volume.unwrap_or(0.0),
        ) + tolerance();
        aged_out = aged_out || remaining > todays_cap;

        assert_eq!(
            Vec::<String>::new(),
            reasons(&input(
                &plan,
                &history,
                In {
                    day: Some(day),
                    ..Default::default()
                }
            )),
            "week {week}"
        );
        // A record from before the peak was stored is never held to one.
        let legacy = Record {
            build_peak_week: None,
            ..record(&plan)
        };
        assert_eq!(
            Vec::<String>::new(),
            reasons(&input(
                &plan,
                &history,
                In {
                    day: Some(day),
                    record: Some(legacy),
                    ..Default::default()
                }
            )),
            "legacy, week {week}"
        );
    }
    assert!(
        aged_out,
        "today's 52 weeks alone would cap the plan below its remaining peak"
    );
}

#[test]
fn cor_1_a_record_from_before_the_build_peak_was_stored_skips_the_peak_cap_which_a_stored_one_applies(
) {
    // Typed to 60 mi over a 30 mi past year, and run in full: only the peak cap can fire.
    let pre = pre_plan(30.0);
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Base { weeks: 20 },
        history: Some(pre.clone()),
        ceiling: Some(60.0 * MILE),
        ..Default::default()
    });
    let history = cat(&[&pre, &followed(&analysed(&plan), 1.0, today())]);

    assert_eq!(
        vec![too_hard_reason("today", PEAK)],
        reasons(&input(&plan, &history, In::default()))
    );
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &plan,
            &history,
            In {
                record: Some(Record {
                    build_peak_week: None,
                    ..record(&plan)
                }),
                ..Default::default()
            }
        ))
    );
}

#[test]
fn r1_ac_24_a_generated_plan_followed_a_little_short_of_its_volume_gets_no_card() {
    for share in [0.85, 0.9, 0.95] {
        let pre = pre_plan(PRE_MILES);
        let plans = [
            plan(PlanArgs {
                goal: PlanGoalInput::Base { weeks: 20 },
                history: Some(pre.clone()),
                ..Default::default()
            }),
            plan(PlanArgs {
                goal: race(),
                history: Some(pre.clone()),
                down_week_every: Some(3),
                ..Default::default()
            }),
        ];
        for plan in &plans {
            let analysed = analysed(plan);
            let peak = plan
                .weeks
                .iter()
                .map(|w| w.volume)
                .fold(f64::NEG_INFINITY, f64::max);
            assert!(peak > plan.weeks[0].volume + rise(), "the plan rises");
            for week in 1..analysed.week_count() {
                let day = plan_start() + weeks(week as i64) + days(3);
                let history = cat(&[&pre, &followed(&analysed, share, day)]);

                assert_eq!(
                    Vec::<String>::new(),
                    reasons(&input(
                        plan,
                        &history,
                        In {
                            day: Some(day),
                            ..Default::default()
                        }
                    )),
                    "{:?}, {share}, week {week}",
                    plan.spec.goal
                );
            }
        }
    }
}

#[test]
fn r1_a_generated_plan_followed_at_90_percent_for_3_weeks_gets_no_card() {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let day = plan_start() + weeks(3);

    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &plan,
            &cat(&[&pre, &followed(&analysed(&plan), 0.9, day)]),
            In {
                day: Some(day),
                ..Default::default()
            }
        ))
    );
}

#[test]
fn ac_24_an_athlete_ahead_of_a_plan_within_the_safe_limits_gets_no_card() {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });

    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &plan,
            &cat(&[&pre, &followed(&analysed(&plan), 1.2, today())]),
            In::default()
        ))
    );
}

#[test]
fn ac_14_two_completed_plan_weeks_each_at_half_their_planned_volume_or_less_give_the_card_a_tenth_of_a_mile_more_does_not(
) {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Judged by the basis the plan was built from, so only the completed weeks can fire.
    let basis = plan.spec.basis.clone();
    let half = followed(&analysed, 0.5, today());
    let cards = |history: &[RunActivity]| {
        reasons(&input(
            &plan,
            &cat(&[&pre, history]),
            In {
                athlete_basis: Some(basis.clone()),
                ..Default::default()
            },
        ))
    };
    assert!(cards(&followed(&analysed, 1.0, today())).is_empty());

    assert_eq!(
        vec![too_hard_reason("today", &ran(50))],
        cards(&half),
        "both at exactly half"
    );
    // A tenth of a mile more in either week leaves it above half.
    for week in 0..=1i64 {
        let monday = plan_start() + weeks(week);
        let extra = RunActivity {
            id: format!("extra{week}"),
            ..run(monday + days(2), unit_volume())
        };
        assert_eq!(
            Vec::<String>::new(),
            cards(&cat(&[&half, &[extra]])),
            "week {week} a unit above half"
        );
    }
    // A single under-completed week is not enough.
    let one = cat(&[
        &followed(&analysed, 1.0, plan_start() + weeks(1)),
        &followed_from(&analysed, 0.5, today(), plan_start() + weeks(1)),
    ]);
    assert_eq!(
        Vec::<String>::new(),
        cards(&one),
        "only the latest week under"
    );
}

#[test]
fn ac_10_15_a_plan_with_no_completed_full_week_or_one_with_pre_plan_or_lead_in_weeks_under_half_gets_no_card(
) {
    let (_, pre) = overreached();
    // Started this Monday: no completed plan week, however far above the athlete.
    let this_week = plan(PlanArgs {
        history: Some(pre.clone()),
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        start: monday_on_or_before(today()),
        ..Default::default()
    });
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &this_week,
            &cat(&[&pre, &steady(12.0, plan_start(), today())]),
            In::default()
        )),
        "no completed week"
    );
    let created_today = plan(PlanArgs {
        history: Some(pre.clone()),
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        start: today(),
        ..Default::default()
    });
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &created_today,
            &cat(&[&pre, &steady(12.0, plan_start(), today())]),
            In::default()
        )),
        "created today"
    );

    // Started last Monday, run at half for its one completed week after a light pre-plan week:
    // pre-plan weeks do not count.
    let last_week = monday_on_or_before(today()) - weeks(1);
    let sane = pre_plan(PRE_MILES);
    let recent = plan(PlanArgs {
        history: Some(sane.clone()),
        start: last_week,
        ..Default::default()
    });
    let analysed_recent = analysed(&recent);
    let light: Vec<RunActivity> = sane
        .iter()
        .filter(|a| a.start_date_local.date() < last_week - weeks(1))
        .cloned()
        .chain(steady(PRE_MILES / 2.0, last_week - weeks(1), last_week))
        .collect();
    let history = cat(&[&light, &followed(&analysed_recent, 0.5, today())]);
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &recent,
            &history,
            In {
                athlete_basis: Some(recent.spec.basis.clone()),
                ..Default::default()
            }
        )),
        "pre-plan week"
    );

    // Started on the Wednesday two weeks back: its lead-in is no full week, so one completed week
    // again.
    let wednesday = last_week - weeks(1) + days(2);
    let lead_in = plan(PlanArgs {
        history: Some(sane.clone()),
        start: wednesday,
        ..Default::default()
    });
    let analysed_lead_in = analysed(&lead_in);
    assert_eq!(1, analysed_lead_in.lead_in_weeks());
    let under_run: Vec<RunActivity> = sane
        .iter()
        .filter(|a| a.start_date_local.date() < wednesday)
        .cloned()
        .chain(followed(&analysed_lead_in, 0.5, today()))
        .collect();
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(
            &lead_in,
            &under_run,
            In {
                athlete_basis: Some(lead_in.spec.basis.clone()),
                ..Default::default()
            }
        )),
        "lead-in week"
    );
}

#[test]
fn ac_11_16_current_volume_counts_pre_plan_weeks_in_its_four_week_mean_and_the_past_year_peak_counts_pre_plan_weeks(
) {
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Base { weeks: 20 },
        history: Some(pre_plan(30.0)),
        ceiling: Some(60.0 * MILE),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // After one completed plan week, run short, the four-week mean holds three pre-plan weeks.
    let day = plan_start() + weeks(1) + days(3);
    let in_plan = followed(&analysed, BEHIND, day);
    let older = steady(
        30.0,
        plan_start() - weeks(PRE_WEEKS),
        plan_start() - weeks(3),
    );
    let low = cat(&[
        &older,
        &steady(10.0, plan_start() - weeks(3), plan_start()),
        &in_plan,
    ]);
    let usual = cat(&[
        &older,
        &steady(30.0, plan_start() - weeks(3), plan_start()),
        &in_plan,
    ]);
    // A big week 40 weeks back lifts the past-year peak, so the cap holds the plan's later weeks.
    let big = run(plan_start() - weeks(40), 50.0 * MILE);
    let low_big = cat(&[&low, std::slice::from_ref(&big)]);
    let usual_big = cat(&[&usual, &[big]]);
    assert!(
        basis_on(&low_big, day).current_volume.expect("a volume")
            < basis_on(&usual_big, day).current_volume.expect("a volume")
    );
    assert_eq!(Some(50.0 * MILE), basis_on(&usual_big, day).peak_week);

    let on_day = || In {
        day: Some(day),
        ..Default::default()
    };
    assert_eq!(
        vec![too_hard_reason("today", RISES)],
        reasons(&input(&plan, &low_big, on_day())),
        "low pre-plan weeks"
    );
    assert_eq!(
        Vec::<String>::new(),
        reasons(&input(&plan, &usual_big, on_day())),
        "usual pre-plan weeks"
    );
    // Without that big pre-plan week the past-year peak is 30 mi, whose cap the plan's later weeks
    // pass.
    assert_eq!(
        vec![too_hard_reason("today", PEAK)],
        reasons(&input(&plan, &usual, on_day())),
        "no big week"
    );
}

#[test]
fn ac_22_a_too_hard_plan_after_a_layoff_gives_one_card_with_the_too_hard_reason_and_the_layoffs_return(
) {
    let (plan, pre) = overreached();
    let layoff = DateStretch::new(today() - days(10), today() - days(1));
    let history = without_layoff(cat(&[&pre, &steady(12.0, plan_start(), today())]), layoff);

    let card = single(realign_cards(&input(&plan, &history, In::default())));

    assert_eq!(too_hard_reason("today", RISES), card.reason);
    let proposal = proposal_of(&card);
    assert_eq!(Some(layoff), proposal.layoff);
    assert_eq!(
        vec![RealignOption::Rebuild, RealignOption::ShiftLater],
        proposal.options
    );
    assert_eq!(Some(RealignOption::Rebuild), proposal.option);
    assert_eq!(
        Some(DateStretch::new(layoff.first, today())),
        proposal.plan().expect("a plan").intent.realigned_layoff,
        "it returns from the layoff"
    );
}

#[test]
fn ac_5_a_plan_shifted_later_after_a_layoff_is_still_judged_and_gets_the_card_once_a_shifted_week_is_done(
) {
    let (plan, pre) = overreached();
    let layoff = DateStretch::new(today() - days(10), today() - days(1));
    let history = without_layoff(cat(&[&pre, &steady(12.0, plan_start(), today())]), layoff);
    let shift = Realigner::propose(
        &input(&plan, &history, In::default()),
        None,
        Some(RealignOption::ShiftLater),
        false,
        None,
    );
    let shifted = shift.shifted().expect("a shifted plan").clone();
    // Accepted, then run short of it for two weeks, so its first full week is done.
    let later = today() + weeks(2);
    let ran = cat(&[&history, &followed_from(&shifted, BEHIND, later, today())]);
    let accepted = input(
        &plan,
        &ran,
        In {
            day: Some(later),
            analysed: Some(shifted),
            intent: Some(shift.intent.clone()),
            basis: Some(shift.basis.clone()),
            record: Some(record(&plan)),
            ..Default::default()
        },
    );

    let card = single(realign_cards(&accepted));

    assert_eq!(too_hard_reason("today", PEAK), card.reason);
    assert_eq!(Some(RealignOption::Rebuild), proposal_of(&card).option);
}

#[test]
fn cor_5_a_plan_shifted_later_for_a_layoff_then_too_hard_offers_only_rebuild_while_that_layoffs_return_lasts(
) {
    let (plan, pre) = overreached();
    // Two weeks missed, so the shift is exactly two weeks and the shifted plan runs again from today.
    let layoff = DateStretch::new(today() - days(14), today() - days(1));
    let history = cat(&[
        &without_layoff(cat(&[&pre, &steady(12.0, plan_start(), today())]), layoff),
        &[run(layoff.first - days(1), 2.0 * MILE)],
    ]);
    let shift = Realigner::propose(
        &input(&plan, &history, In::default()),
        None,
        Some(RealignOption::ShiftLater),
        false,
        None,
    );
    let shifted = shift.shifted().expect("a shifted plan").clone();
    // Run short of it until the Tuesday after its first full week, inside the layoff's 14-day
    // return window.
    let later = monday_on_or_before(today()) + weeks(2) + days(1);
    let ran = cat(&[&history, &followed_from(&shifted, BEHIND, later, today())]);
    let accepted = input(
        &plan,
        &ran,
        In {
            day: Some(later),
            analysed: Some(shifted),
            intent: Some(shift.intent.clone()),
            basis: Some(shift.basis.clone()),
            ..Default::default()
        },
    );
    let found = LayoffRule::layoff(&accepted).expect("the layoff's return window reaches the day");
    assert_eq!(layoff.first, found.first);
    assert!(
        shift.intent.realigned_around(found),
        "the shifted plan was realigned around it: {found:?}"
    );

    let card = single(realign_cards(&accepted));

    assert_eq!(too_hard_reason("today", PEAK), card.reason);
    assert_eq!(
        vec![RealignOption::Rebuild],
        proposal_of(&card).options,
        "no second shift for the same layoff"
    );
    assert_eq!(Some(RealignOption::Rebuild), proposal_of(&card).option);
    assert_eq!(
        Some(found),
        proposal_of(&card).layoff,
        "the rebuild still returns from it"
    );
    // Asked for on request too: the shifted plan starts after the layoff began (user feedback
    // 2026-12-05).
    assert_eq!(
        vec![RealignOption::Rebuild],
        Realigner::propose(&accepted, None, None, false, None).options
    );
}

#[test]
fn cor_2_a_too_hard_race_plans_rebuild_lowers_its_typed_target_keeps_its_race_and_its_rebuilt_plan_run_in_full_gets_no_card(
) {
    // A 10K 24 weeks out typed to 45 mi over a steady 20 mi year, and run in full: its build passes
    // 1.5x the athlete's biggest week, so only the peak cap fires. Rebuilt at the typed target, it
    // would still build past the cap.
    let pre = pre_plan(20.0);
    let long_race_day = with_day(plan_start() + weeks(23), Weekday::Sat);
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Race {
            date: Some(long_race_day),
            distance_m: TEN_K_M,
        },
        history: Some(pre.clone()),
        ceiling: Some(45.0 * MILE),
        ..Default::default()
    });
    let history = cat(&[&pre, &followed(&analysed(&plan), 1.0, today())]);
    let card = single(realign_cards(&input(&plan, &history, In::default())));
    let proposal = proposal_of(&card);
    assert!(proposal.too_hard);
    let rebuilt = proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks));
    let spec = &rebuilt.spec;

    assert_eq!(
        PlanGoal::Race {
            date: long_race_day,
            distance_m: TEN_K_M
        },
        spec.goal,
        "the race distance and date stay"
    );
    let safe = new_territory::default_ceiling(spec, plan_generator::safe_ramp_peak(spec));
    assert_close(safe, spec.volume_ceiling, 1e-6);
    assert!(safe < 45.0 * MILE, "{}", safe / MILE);
    let note = format!(
        "Target 45.0 mi → {}: the safe default from your current running",
        format_volume(&method(), safe, DistanceUnit::MI)
    );
    assert!(proposal.notes.contains(&note), "{:?}", proposal.notes);
    assert!(card.writable, "{:?}", proposal.failing_checks);
    // The same race date asked for again on the card keeps the lowered target.
    let again = Realigner::propose(
        &input(&plan, &history, In::default()),
        Some(long_race_day),
        None,
        true,
        None,
    );
    assert_close(
        safe,
        again.plan().expect("a plan").spec.volume_ceiling,
        1e-6,
    );
    // Realigned outside the too-hard card, the typed target stays.
    assert_close(
        45.0 * MILE,
        Realigner::propose(
            &input(&plan, &history, In::default()),
            None,
            None,
            false,
            None,
        )
        .plan()
        .expect("a plan")
        .spec
        .volume_ceiling,
        1e-6,
    );

    // Accepted, then run in full: after its first full week and the ones after, no card returns.
    let rebuilt_record = record(rebuilt);
    let analysed_rebuilt = analysed(rebuilt);
    assert_eq!(1, analysed_rebuilt.lead_in_weeks(), "today is a Thursday");
    for w in 2..=8i64 {
        let day = today() + weeks(w);
        let ran = cat(&[
            &history,
            &followed_from(&analysed_rebuilt, 1.0, day, today()),
        ]);

        assert_eq!(
            Vec::<String>::new(),
            reasons(&input(
                rebuilt,
                &ran,
                In {
                    day: Some(day),
                    record: Some(rebuilt_record.clone()),
                    ..Default::default()
                }
            )),
            "{w} weeks on"
        );
    }
}

/// A LIMITED span, a holiday capped at 20 minutes a day, over `first` through `last`.
fn limited(first: NaiveDate, last: NaiveDate) -> CalendarSpan {
    CalendarSpan {
        cap_sec: Some(20 * 60),
        ..CalendarSpan::new(
            SPAN_ID,
            SpanKind::Holiday,
            first,
            last,
            "Holiday",
            None,
            Availability::Limited,
        )
    }
}

#[test]
fn cor_3_two_plan_weeks_under_a_limited_span_run_at_40_percent_give_no_card_the_same_weeks_without_it_do(
) {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let history = cat(&[&pre, &followed(&analysed(&plan), 0.4, today())]);
    let spans = vec![limited(plan_start(), plan_start() + weeks(2) - days(1))];
    let basis = analytics::volume_basis(&history, today(), UNIT, &[], &spans);
    assert_close(
        PRE_MILES * MILE,
        basis.current_volume.expect("a volume"),
        1e-6,
    );
    let with_basis = || In {
        athlete_basis: Some(basis.clone()),
        ..Default::default()
    };

    assert_eq!(
        Vec::<String>::new(),
        reasons(&with_spans(input(&plan, &history, with_basis()), &spans))
    );
    assert_eq!(
        vec![too_hard_reason("today", &ran(40))],
        reasons(&input(&plan, &history, with_basis())),
        "no span"
    );
}

#[test]
fn cor_3_a_limited_week_run_short_is_left_out_of_the_kept_up_share_so_the_progression_check_skips_an_athlete_keeping_up(
) {
    let plan = plan(PlanArgs {
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Week 0 run in full, week 1 at 40 percent under a limited span.
    let history = cat(&[
        &pre_plan(30.0),
        &followed(&analysed, 1.0, plan_start() + weeks(1)),
        &followed_from(&analysed, 0.4, today(), plan_start() + weeks(1)),
    ]);
    let spans = vec![limited(
        plan_start() + weeks(1) + days(1),
        plan_start() + weeks(1) + days(2),
    )];
    // A current volume the plan's next weeks pass by more than two rises, and no past-year peak.
    let basis = ProgressionBasis {
        current_volume: Some(15.0 * MILE),
        recent_longest_run: Some(6.0 * MILE),
        ..Default::default()
    };
    let cards = |spans: &[CalendarSpan]| {
        reasons(&with_spans(
            input(
                &plan,
                &history,
                In {
                    athlete_basis: Some(basis.clone()),
                    record: Some(no_build_peak(&plan)),
                    ..Default::default()
                },
            ),
            spans,
        ))
    };

    assert_eq!(
        vec![too_hard_reason("today", RISES)],
        cards(&[]),
        "70 percent of the two weeks"
    );
    assert_eq!(
        Vec::<String>::new(),
        cards(&spans),
        "all of the one week the check reads"
    );
}

#[test]
fn cor_3_under_completed_weeks_either_side_of_a_limited_week_are_not_consecutive_so_they_give_no_card(
) {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Four completed weeks: the first in full, then three at 40 percent, the third of them under a
    // limited span.
    let day = plan_start() + weeks(4) + days(3);
    let history = cat(&[
        &pre,
        &followed(&analysed, 1.0, plan_start() + weeks(1)),
        &followed_from(&analysed, 0.4, day, plan_start() + weeks(1)),
    ]);
    let third = plan_start() + weeks(2);
    let spans = vec![limited(third + days(2), third + days(3))];
    // Judged by the basis the plan was built from, so only the completed weeks can fire.
    let cards = |spans: &[CalendarSpan]| {
        reasons(&with_spans(
            input(
                &plan,
                &history,
                In {
                    day: Some(day),
                    athlete_basis: Some(plan.spec.basis.clone()),
                    ..Default::default()
                },
            ),
            spans,
        ))
    };

    assert_eq!(
        vec![too_hard_reason("today", &ran(40))],
        cards(&[]),
        "the latest two weeks are under"
    );
    assert_eq!(
        Vec::<String>::new(),
        cards(&spans),
        "weeks 1 and 3 are the latest the check reads"
    );
}

#[test]
fn cor_3_a_week_the_plan_was_built_around_time_away_is_left_out_of_the_under_completed_weeks() {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Week 0 run at 40 percent, then away all of week 1, which the plan's intent records.
    let away = DateStretch::new(plan_start() + weeks(1), plan_start() + weeks(2) - days(1));
    let history = cat(&[&pre, &followed(&analysed, 0.4, plan_start() + weeks(1))]);
    let cards = |intent: PlanIntent| {
        reasons(&input(
            &plan,
            &history,
            In {
                athlete_basis: Some(plan.spec.basis.clone()),
                intent: Some(intent),
                ..Default::default()
            },
        ))
    };

    assert_eq!(
        vec![too_hard_reason("today", &ran(20))],
        cards(plan.intent.clone()),
        "not recorded: two weeks under"
    );
    assert_eq!(
        Vec::<String>::new(),
        cards(PlanIntent {
            away_stretches: vec![away],
            ..plan.intent.clone()
        }),
        "recorded: one week left"
    );
}

#[test]
fn cor_3_two_weeks_off_sick_under_a_calendar_span_give_the_layoffs_card_not_the_too_hard_one() {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let analysed = analysed(&plan);
    // Sick from Tuesday of week 0 through Sunday of week 1, so both weeks are run under half, then
    // back on the plan.
    let sick = DateStretch::new(plan_start() + days(1), plan_start() + weeks(2) - days(1));
    let history = cat(&[
        &pre,
        &followed(&analysed, 1.0, sick.first),
        &followed_from(&analysed, 1.0, today(), sick.last + days(1)),
    ]);
    let spans = vec![CalendarSpan::new(
        SPAN_ID,
        SpanKind::Sick,
        sick.first,
        sick.last,
        "Flu",
        None,
        Availability::Unavailable,
    )];
    let input = with_spans(
        input(
            &plan,
            &history,
            In {
                athlete_basis: Some(analytics::volume_basis(
                    &history,
                    today(),
                    UNIT,
                    &[],
                    &spans,
                )),
                ..Default::default()
            },
        ),
        &spans,
    );

    let card = single(realign_cards(&input));

    assert!(
        card.reason.starts_with("Realign the plan after "),
        "{}",
        card.reason
    );
    assert_eq!(sick.last, proposal_of(&card).layoff.expect("a layoff").last);
}

#[test]
fn test_1_a_completed_week_the_plan_leaves_empty_run_at_nothing_does_not_make_two_under_completed_weeks(
) {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    // Week 1's workouts were deleted from the calendar: it plans nothing, and nothing was run.
    let written: Vec<_> = plan
        .written()
        .into_iter()
        .filter(|w| !(7..=13).contains(&w.day))
        .collect();
    let emptied = workout_classifier::classify(
        &plan.preview_folder(),
        &written,
        &method(),
        plan.spec.race_date(),
        &workout_classifier::labelled_paces(&written),
        Some(plan.spec.start_date),
        false,
        DistanceUnit::MI,
        false,
    );
    assert_eq!(0.0, emptied.week_volume(1));
    let history = cat(&[&pre, &followed(&emptied, 0.4, today())]);
    // The empty week is a week missed, so a layoff's card may show; only the too-hard reason is in
    // question.
    let too_hard = |analysed: AnalysedPlan| {
        realign_cards(&input(
            &plan,
            &history,
            In {
                athlete_basis: Some(plan.spec.basis.clone()),
                analysed: Some(analysed),
                ..Default::default()
            },
        ))
        .into_iter()
        .filter(|s| {
            s.reason
                .starts_with("This plan is above your recent running: you ran about")
        })
        .count()
    };

    assert_eq!(0, too_hard(emptied));
    // The same run against the full plan is two weeks under.
    assert_eq!(1, too_hard(analysed(&plan)));
}

#[test]
fn cor_4_a_rejected_too_hard_card_still_leaves_a_later_layoff_its_own_realign_card() {
    let (plan, pre) = overreached();
    let rejected = single(realign_cards(&input(
        &plan,
        &cat(&[&pre, &steady(12.0, plan_start(), today())]),
        In::default(),
    )));
    assert_eq!(too_hard_reason("today", RISES), rejected.reason);
    // Then ten days missed.
    let later = today() + weeks(1);
    let layoff = DateStretch::new(later - days(10), later - days(1));
    let history = without_layoff(cat(&[&pre, &steady(12.0, plan_start(), later)]), layoff);
    let input = AnalysisInput {
        rejected_fingerprints: BTreeSet::from([rejected.fingerprint.clone()]),
        ..input(
            &plan,
            &history,
            In {
                day: Some(later),
                ..Default::default()
            },
        )
    };

    let card = single(realign_cards(&input));

    assert_eq!(
        format!(
            "Realign the plan after 10 missed days ({} to {}): it is rebuilt from today from your \
             current fitness, returning first with easy running.",
            format_short_date(layoff.first),
            format_short_date(layoff.last)
        ),
        card.reason
    );
    assert_eq!(Realigner::fingerprint(layoff), card.fingerprint);
    assert_eq!(
        vec![too_hard_reason("today", RISES)],
        reasons(&AnalysisInput {
            rejected_fingerprints: BTreeSet::new(),
            ..input
        })
    );
}

#[test]
fn user_feedback_2026_12_05_a_rejected_too_hard_card_leaves_no_layoff_card_for_a_layoff_the_plan_was_built_after(
) {
    let (plan, pre) = overreached();
    let rejected = single(realign_cards(&input(
        &plan,
        &cat(&[&pre, &steady(12.0, plan_start(), today())]),
        In::default(),
    )));
    let later = today() + weeks(1);
    let layoff = DateStretch::new(later - days(10), later - days(3));
    let history = without_layoff(cat(&[&pre, &steady(12.0, plan_start(), later)]), layoff);
    let built = |day: NaiveDate| AnalysisInput {
        rejected_fingerprints: BTreeSet::from([rejected.fingerprint.clone()]),
        ..input(
            &plan,
            &history,
            In {
                day: Some(later),
                intent: Some(PlanIntent {
                    built_on: Some(day),
                    ..plan.intent.clone()
                }),
                ..Default::default()
            },
        )
    };

    assert_eq!(
        Vec::<String>::new(),
        reasons(&built(layoff.last + days(1))),
        "built after the layoff"
    );
    assert_eq!(
        Realigner::fingerprint(layoff),
        single(realign_cards(&built(layoff.last))).fingerprint,
        "built on its last day"
    );
}

#[test]
fn ac_6_7_8_only_the_applied_plan_built_here_for_the_athlete_of_type_race_base_or_maintenance_is_judged(
) {
    let (plan, pre) = overreached();
    let history = cat(&[&pre, &steady(12.0, plan_start(), today())]);
    let record = record(&plan);
    assert_eq!(
        1,
        realign_cards(&input(&plan, &history, In::default())).len(),
        "eligible"
    );

    let none = Vec::<String>::new();
    assert_eq!(
        none,
        reasons(&input(
            &plan,
            &history,
            In {
                record: Some(Record {
                    external: true,
                    ..record.clone()
                }),
                ..Default::default()
            }
        )),
        "external"
    );
    assert_eq!(
        none,
        reasons(&input(
            &plan,
            &history,
            In {
                not_applied: true,
                ..Default::default()
            }
        )),
        "not applied"
    );
    assert_eq!(
        none,
        reasons(&input(
            &plan,
            &history,
            In {
                athlete: Some("i900072"),
                ..Default::default()
            }
        )),
        "another athlete's"
    );
    assert_eq!(
        none,
        reasons(&input(
            &plan,
            &history,
            In {
                record: Some(Record {
                    post_race: true,
                    ..record
                }),
                ..Default::default()
            }
        )),
        "post-race"
    );
}

#[test]
fn ac_9_an_active_injury_report_suppresses_the_card() {
    let (plan, pre) = overreached();
    let reports = vec![InjuryReport::new(today() - days(1), "sore shin", None)];

    let cards = rules_engine::analyse(&input(
        &plan,
        &cat(&[&pre, &steady(12.0, plan_start(), today())]),
        In {
            reports,
            ..Default::default()
        },
    ));

    assert!(!cards.is_empty());
    assert!(
        cards.iter().all(|c| c.rule_id != RuleIds::REALIGN),
        "{:?}",
        cards.iter().map(|c| &c.rule_id).collect::<Vec<_>>()
    );
}

#[test]
fn ac_18_19_25_r3_the_base_rebuild_lowers_the_raised_target_and_its_plan_gets_no_card_that_day_the_next_or_a_week_on(
) {
    // The athlete raised the target to 60 mi; the default holds it to 1.5x their 30 mi past-year
    // peak.
    let pre = pre_plan(30.0);
    let plan = plan(PlanArgs {
        goal: PlanGoalInput::Base { weeks: 20 },
        history: Some(pre.clone()),
        ceiling: Some(60.0 * MILE),
        ..Default::default()
    });
    let history = cat(&[&pre, &followed(&analysed(&plan), 1.0, today())]);
    let card = single(realign_cards(&input(&plan, &history, In::default())));
    let proposal = proposal_of(&card);
    let rebuilt = proposal.plan().expect("a plan");
    let spec = &rebuilt.spec;
    let safe = new_territory::default_ceiling(spec, plan_generator::safe_ramp_peak(spec));
    assert_close(safe, spec.volume_ceiling, 1e-6);
    assert!(safe <= 1.5 * 30.0 * MILE + 1e-6, "{}", safe / MILE);
    let note = format!(
        "Target 60.0 mi → {}: the safe default from your current running",
        format_volume(&method(), safe, DistanceUnit::MI)
    );
    assert!(proposal.notes.contains(&note), "{:?}", proposal.notes);
    assert!(card.writable);

    let rebuilt_record = record(rebuilt);
    let after = |day: NaiveDate, ran: &[RunActivity]| {
        reasons(&input(
            rebuilt,
            ran,
            In {
                day: Some(day),
                record: Some(rebuilt_record.clone()),
                ..Default::default()
            },
        ))
    };
    assert_eq!(
        Vec::<String>::new(),
        after(today(), &history),
        "the same day"
    );
    assert_eq!(
        Vec::<String>::new(),
        after(today() + days(1), &history),
        "the next day, no new runs"
    );
    let week_on = today() + weeks(2);
    assert_eq!(
        Vec::<String>::new(),
        after(
            week_on,
            &cat(&[
                &history,
                &followed_from(&analysed(rebuilt), 1.0, week_on, today())
            ])
        ),
        "run as rebuilt"
    );
}

#[test]
fn ac_21_26_a_too_hard_race_plans_card_keeps_its_race_and_one_too_close_to_rebuild_is_not_writable()
{
    let history = pre_plan(12.0);
    let race_date = race_day();
    // Overreached as [overreached] is, so too hard for the progression.
    let plan = plan(PlanArgs {
        goal: race(),
        history: Some(history.clone()),
        current: Some(30.0 * MILE),
        ceiling: Some(40.0 * MILE),
        ..Default::default()
    });
    let ran_history = cat(&[&history, &steady(12.0, plan_start(), today())]);

    let card = single(realign_cards(&input(&plan, &ran_history, In::default())));

    assert_eq!(too_hard_reason("today", RISES), card.reason);
    let goal = &proposal_of(&card).plan().expect("a plan").spec.goal;
    assert_eq!(
        &PlanGoal::Race {
            date: race_date,
            distance_m: TEN_K_M
        },
        goal
    );
    assert!(card.writable);

    // Four weeks before race day the rebuild is too close to build: the card shows, but cannot be
    // accepted.
    let close = race_date - weeks(4);
    let late = cat(&[&history, &steady(12.0, plan_start(), close)]);
    let too_close = single(realign_cards(&input(
        &plan,
        &late,
        In {
            day: Some(close),
            ..Default::default()
        },
    )));
    // By then the plan's weeks have risen past the athlete's, who ran under half of the last two.
    assert_eq!(too_hard_reason("today", &ran(30)), too_close.reason);
    assert!(!proposal_of(&too_close).acceptable());
    assert!(!too_close.writable);
    // Why the plan is too hard leads the notes (QA-12).
    assert_eq!(
        vec![
            "You ran about 30% of the last two weeks' plan.".to_string(),
            TOO_CLOSE.to_string()
        ],
        proposal_of(&too_close).notes
    );
}

#[test]
fn ac_27_analysing_a_plan_that_meets_no_trigger_leaves_its_workouts_as_they_were() {
    let pre = pre_plan(PRE_MILES);
    let plan = plan(PlanArgs {
        history: Some(pre.clone()),
        ..Default::default()
    });
    let input = input(
        &plan,
        &cat(&[&pre, &followed(&analysed(&plan), 1.0, today())]),
        In::default(),
    );
    let analysed_plan = input.plan.as_ref().expect("a plan");
    // Each workout's id, date, name, text and steps, copied out before the analysis reads them.
    let snapshot = |p: &AnalysedPlan| -> Vec<String> {
        p.workouts
            .iter()
            .map(|w| {
                format!(
                    "{} {} {}\n{:?}\n{:?}",
                    w.workout.id, w.date, w.workout.name, w.workout.description, w.workout.doc
                )
            })
            .collect()
    };
    let before = snapshot(analysed_plan);

    let suggestions = rules_engine::analyse(&input);

    assert!(suggestions.iter().all(|s| s.rule_id != RuleIds::REALIGN));
    assert_eq!(before, snapshot(analysed_plan), "the analysed workouts");
    assert_eq!(
        snapshot(&analysed(&plan)),
        snapshot(analysed_plan),
        "as a fresh read of the plan"
    );
}

#[test]
fn r4_a_rejected_too_hard_card_stays_away_for_that_plan() {
    let (plan, pre) = overreached();
    let history = cat(&[&pre, &steady(12.0, plan_start(), today())]);
    let input = input(&plan, &history, In::default());
    let card = single(realign_cards(&input));

    assert_eq!(
        Vec::<String>::new(),
        reasons(&AnalysisInput {
            rejected_fingerprints: BTreeSet::from([card.fingerprint.clone()]),
            ..input
        })
    );
    assert_eq!(
        card.fingerprint,
        single(realign_cards(&input_on(&plan, &history, today() + days(1)))).fingerprint
    );
}

fn input_on(plan: &GeneratedPlan, history: &[RunActivity], day: NaiveDate) -> AnalysisInput {
    input(
        plan,
        history,
        In {
            day: Some(day),
            ..Default::default()
        },
    )
}
