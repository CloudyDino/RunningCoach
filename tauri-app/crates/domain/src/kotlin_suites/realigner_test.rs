//! Mirrors `RealignerTest.kt`.
//!
//! Realigning an applied plan as of Thursday 18 Mar 2027 (SPEC AC 133–148, 228–230): a Daniels Race
//! plan of the marathon-capable athlete from Monday 15 Feb to a 10K on Saturday 19 Jun, five runs a
//! week, or a Base or Maintenance plan from the same Monday. By default the athlete ran every day
//! since 4 Jan; a test may give them a layoff.
//!
//! The Kotlin reads the plan's record through the app layer's `DtoMapping`, which this crate cannot
//! use: [`realign_input_of`] and [`away_spans`] are local copies of `PlanRecord.realignInput` and
//! `DtoMapping.awaySpans` (the crate `app`'s `plan_record_analysis::realign_input` and
//! `away_period_mapping::away_spans`), a record's `runDays` are its plan's
//! `plan_generator::schedule(spec).run_days`, and `DtoMapping.planIntent(planRecord(plan))` is the
//! plan's own `intent`, which the record round-trips unchanged for the Base plans it is read from.

use std::collections::{BTreeMap, BTreeSet};
use std::ops::RangeInclusive;
use std::time::{Duration as StdDuration, Instant};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::anchor::anchor_vdot;
use crate::availability::Availability;
use crate::availability_rules;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_span::CalendarSpan;
use crate::constants::{METERS_PER_MILE, TEN_K_M};
use crate::date_format::format_display_date;
use crate::date_stretch::DateStretch;
use crate::english_date_format::format_english_day_month;
use crate::goal_before_layoff::{GoalBeforeLayoff, GoalUpdate};
use crate::goal_move;
use crate::graded_return;
use crate::hard_days::WorkoutKind;
use crate::layoff_rule::LayoffRule;
use crate::new_territory;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, GeneratedPlan, FRI, MON, SAT, THU};
use crate::plan_goal::PlanGoal;
use crate::plan_intent::PlanIntent;
use crate::plan_notes;
use crate::plan_request_validator;
use crate::plan_type::PlanType;
use crate::planned_week::PlanPhaseName;
use crate::progression_rule::{self, ProgressionBasis};
use crate::realign_input::{RealignInput, RealignOption};
use crate::realign_proposal::RealignProposal;
use crate::realigner::{self, Realigner};
use crate::return_shares::ReturnShares;
use crate::revisable::Revisable;
use crate::rule::Rule;
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_activity::RunActivity;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::training_method::{DanielsMethod, TrainingMethod};
use crate::verification_report::CheckNames;
use crate::volume_format::format_volume;
use crate::week_levels::WeekLevels;
use crate::workout_classifier;
use crate::workout_model::{DistanceUnit, StepNode, VolumeUnit, Zone};

// A 50:00 goal and that goal 1% and 2% slower, in seconds.
const GOAL_50_00: i32 = 3000;
const GOAL_50_30: i32 = 3030;
const GOAL_51_00: i32 = 3060;

// The miles each history run covers.
const RUN_MILES: f64 = 5.0;

const RACE_WEEKS: i32 = 16;
const BASE_WEEKS: i32 = 12;

fn d(year: i32, month: u32, day: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(year, month, day).expect("a real date")
}

fn method() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn plan_start() -> NaiveDate {
    d(2027, 2, 15)
}

fn today() -> NaiveDate {
    d(2027, 3, 18)
}

fn tomorrow() -> NaiveDate {
    today() + Duration::days(1)
}

fn history_from() -> NaiveDate {
    d(2027, 1, 4)
}

/// The date on or after `date` falling on `weekday`, as `TemporalAdjusters.nextOrSame` does.
fn next_or_same(date: NaiveDate, weekday: Weekday) -> NaiveDate {
    let days = (weekday.num_days_from_monday() + 7 - date.weekday().num_days_from_monday()) % 7;
    date + Duration::days(days as i64)
}

/// The plan of `plan_type`, built on `built` from `start` around the `availability` it was given.
/// The Kotlin defaults are `RACE`, `PlanAvailability.NONE`, `BASE_WEEKS`, 10 Feb and 15 Feb.
fn plan(
    plan_type: PlanType,
    availability: &PlanAvailability,
    base_weeks: i32,
    built: NaiveDate,
    start: NaiveDate,
) -> GeneratedPlan {
    let method = method();
    let athlete = plan_fixtures::athlete_request(
        &method,
        5,
        RACE_WEEKS,
        1.0,
        None,
        availability,
        &BTreeMap::new(),
        &BTreeSet::new(),
        Weekday::Sat,
        Weekday::Sun,
    );
    let mut request = if plan_type == PlanType::Race {
        athlete
    } else {
        let mut request = plan_fixtures::request(
            &method,
            12,
            5,
            &BTreeSet::new(),
            Weekday::Sun,
            TEN_K_M,
            Weekday::Sat,
            Some(plan_fixtures::GENEROUS_CEILING),
            Some(plan_fixtures::five_k_anchor()),
            athlete.basis.current_volume,
            None,
            None,
            &PlanAvailability::none(),
            &BTreeMap::new(),
            plan_type,
            Some(base_weeks),
            None,
            None,
        );
        request.volume_ceiling = athlete.volume_ceiling;
        request.basis.recent_longest_run = athlete.basis.recent_longest_run;
        request
    };
    request.today = built;
    request.start_date = Some(start);
    plan_fixtures::generate(&request)
}

/// `plan()` with the Kotlin defaults but `plan_type`.
fn plan_of(plan_type: PlanType) -> GeneratedPlan {
    plan(
        plan_type,
        &PlanAvailability::none(),
        BASE_WEEKS,
        plan_start() - Duration::days(5),
        plan_start(),
    )
}

/// `plan()` with the Kotlin defaults.
fn race_plan() -> GeneratedPlan {
    plan_of(PlanType::Race)
}

/// A 5 mi run on `date`.
fn run(date: NaiveDate) -> RunActivity {
    RunActivity {
        id: format!("a{date}"),
        start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
        r#type: Some("Run".to_string()),
        distance_m: Some(RUN_MILES * METERS_PER_MILE),
        moving_time_sec: Some(2700),
        elapsed_time_sec: Some(2700),
        race: false,
        paired_event_id: None,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

/// A run every day from 4 Jan to yesterday but on the days of `layoff`.
fn history(layoff: Option<DateStretch>) -> Vec<RunActivity> {
    history_from()
        .iter_days()
        .take_while(|day| *day < today())
        .filter(|day| layoff.is_none_or(|l| !(l.first..=l.last).contains(day)))
        .map(run)
        .collect()
}

/// An away period as the Kotlin `AwayPeriodRecord` holds it.
#[derive(Clone)]
struct Period {
    first: NaiveDate,
    last: NaiveDate,
    availability: &'static str,
    max_minutes: Option<i32>,
}

fn period(first: NaiveDate, last: NaiveDate) -> Period {
    Period {
        first,
        last,
        availability: "UNAVAILABLE",
        max_minutes: None,
    }
}

/// `DtoMapping.awaySpans`; the span ids, there the stable ids' name-based hashes, are any distinct
/// negative ids here.
fn away_spans(periods: &[Period]) -> Vec<CalendarSpan> {
    periods
        .iter()
        .enumerate()
        .map(|(index, p)| CalendarSpan {
            cap_sec: p.max_minutes.map(|minutes| minutes * 60),
            ..CalendarSpan::new(
                -1 - index as i64,
                SpanKind::Away,
                p.first,
                p.last,
                "",
                None,
                availability_rules::parse(Some(p.availability)),
            )
        })
        .collect()
}

/// `DtoMapping.planRecord(plan, ...).realignInput`: what the generated plan's record says it was
/// built from.
fn realign_input_of(plan: &GeneratedPlan) -> Option<RealignInput> {
    let spec = &plan.spec;
    let race_distance_m = match &spec.goal {
        PlanGoal::Race { distance_m, .. } => Some(*distance_m),
        PlanGoal::PostRace { .. } => return None,
        PlanGoal::Base { .. } | PlanGoal::Maintenance => None,
    };
    Some(RealignInput {
        race_distance_m,
        run_days: plan_generator::schedule(spec)
            .run_days
            .into_iter()
            .collect(),
        long_run_day: spec.long_run_day,
        peak_ceiling: Some(spec.volume_ceiling),
        down_week_every: spec.down_week_every,
        build_peak_week: Some(spec.basis.peak_week.unwrap_or(0.0)),
    })
}

/// The analysis of `plan`, applied and built here, judged with its `intent` (None: the plan's), on
/// `day` with the `history` run since 4 Jan, the athlete's `periods` away, the athlete's `basis`
/// (None: the plan's) and a `goal` time.
fn input(
    plan: &GeneratedPlan,
    history: Vec<RunActivity>,
    periods: &[Period],
    intent: Option<PlanIntent>,
    basis: Option<ProgressionBasis>,
    goal: Option<i32>,
    day: NaiveDate,
) -> AnalysisInput {
    let spec = &plan.spec;
    let written = plan.written();
    AnalysisInput {
        today: day,
        plan: Some(workout_classifier::classify(
            &plan.preview_folder(),
            &written,
            &method(),
            spec.race_date(),
            &workout_classifier::labelled_paces(&written),
            Some(spec.start_date),
            false,
            DistanceUnit::MI,
            false,
        )),
        method_known: true,
        runs_per_week: spec.runs_per_week,
        volume_ceiling: Some(spec.volume_ceiling),
        activities: history,
        activities_from: history_from(),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: spec.race_date(),
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: away_spans(periods),
        athlete_basis: basis.unwrap_or_else(|| spec.basis.clone()),
        plan_basis: Some(spec.basis.clone()),
        goal_time_sec: goal,
        goal_before_layoff: None,
        anchor: Some(plan_fixtures::five_k_anchor()),
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: intent.unwrap_or_else(|| plan.intent.clone()),
        revisable: Revisable::Yes,
        realign_input: realign_input_of(plan),
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

/// `input(plan, history)` with the other Kotlin defaults.
fn input_with(plan: &GeneratedPlan, history: Vec<RunActivity>) -> AnalysisInput {
    input(plan, history, &[], None, None, None, today())
}

/// `input(plan)` with every Kotlin default.
fn input_of(plan: &GeneratedPlan) -> AnalysisInput {
    input_with(plan, history(None))
}

/// A layoff of `days` days ending the day before yesterday.
fn layoff(days: i64) -> DateStretch {
    let last = today() - Duration::days(2);
    DateStretch::new(last - Duration::days(days - 1), last)
}

/// `Realigner.propose(input)` with its defaults.
fn propose(input: &AnalysisInput) -> RealignProposal {
    Realigner::propose(input, None, None, false, None)
}

fn propose_race(input: &AnalysisInput, race: NaiveDate) -> RealignProposal {
    Realigner::propose(input, Some(race), None, false, None)
}

fn propose_option(input: &AnalysisInput, option: RealignOption) -> RealignProposal {
    Realigner::propose(input, None, Some(option), false, None)
}

/// The athlete's basis as the analysis computes it from `history` today (`AnalysisService`).
fn todays_basis(history: &[RunActivity]) -> ProgressionBasis {
    analytics::volume_basis(history, today(), VolumeUnit::DistanceM, &[], &[])
}

fn realign_cards(input: &AnalysisInput) -> Vec<Suggestion> {
    rules_engine::analyse(input)
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::REALIGN)
        .collect()
}

fn rule0(input: &AnalysisInput) -> Vec<Suggestion> {
    rules_engine::analyse(input)
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::rule(0))
        .collect()
}

fn whole_mile() -> f64 {
    progression_rule::rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI)
}

fn share_cap(share: f64, v_pre: f64, runs: i32) -> f64 {
    graded_return::cap_from_share(share, v_pre, runs, VolumeUnit::DistanceM, DistanceUnit::MI)
        as f64
        * whole_mile()
}

fn shown(volume: f64) -> String {
    format_volume(&method(), volume, DistanceUnit::MI)
}

fn realign_proposal(card: &Suggestion) -> &RealignProposal {
    match &card.action {
        Some(SuggestionAction::Realign { proposal }) => proposal,
        other => panic!("not a Realign action: {other:?}"),
    }
}

fn range(stretch: DateStretch) -> RangeInclusive<NaiveDate> {
    stretch.first..=stretch.last
}

#[test]
fn ac_134_a_race_plan_is_generated_from_today_to_its_race_date_with_the_records_values_and_todays_basis_and_anchor(
) {
    let plan = race_plan();
    let basis = ProgressionBasis {
        current_volume: Some(40.0 * METERS_PER_MILE),
        recent_longest_run: Some(12.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };

    let proposal = propose(&input(
        &plan,
        history(None),
        &[],
        None,
        Some(basis.clone()),
        Some(GOAL_50_00),
        today(),
    ));

    let realigned = proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?} {:?}", proposal.failing_checks, proposal.notes));
    let spec = &realigned.spec;
    let built = &plan.spec;
    // From today, not yet run (REQUEST 14).
    assert_eq!(today(), spec.start_date);
    assert_eq!(built.race_date(), spec.race_date());
    assert_eq!(built.race_date(), proposal.race_date);
    assert_eq!(
        PlanGoal::Race {
            date: built.race_date().expect("a race date"),
            distance_m: TEN_K_M
        },
        spec.goal
    );
    assert_eq!(method().id(), spec.method.id());
    assert_eq!(built.runs_per_week, spec.runs_per_week);
    assert_eq!(
        plan_generator::schedule(built).run_days,
        plan_generator::schedule(spec).run_days
    );
    assert_eq!(built.long_run_day, spec.long_run_day);
    assert_eq!(built.volume_ceiling, spec.volume_ceiling);
    assert_eq!(built.down_week_every, spec.down_week_every);
    assert_eq!(built.limited_weekdays, spec.limited_weekdays);
    assert_eq!(Some(GOAL_50_00), spec.goal_time_sec);
    assert_eq!(
        basis.current_volume,
        Some(spec.current_volume),
        "today's basis, not the one the plan was built from"
    );
    assert_eq!(basis.recent_longest_run, spec.basis.recent_longest_run);
    assert_eq!(
        anchor_vdot(&plan_fixtures::five_k_anchor()),
        spec.anchor_vdot
    );
    assert_eq!(Vec::<String>::new(), proposal.failing_checks);
    assert!(proposal.acceptable());
    assert!(
        realigned.workouts.iter().all(|w| w.date > today()),
        "AC 225"
    );
}

#[test]
fn realigning_a_not_yet_started_plan_keeps_its_recorded_basis() {
    let future_plan = plan(
        PlanType::Race,
        &PlanAvailability::none(),
        BASE_WEEKS,
        plan_start() - Duration::days(5),
        today() + Duration::days(7),
    );
    let recorded_basis = ProgressionBasis {
        current_volume: Some(20.0 * METERS_PER_MILE),
        recent_longest_run: Some(8.0 * METERS_PER_MILE),
        peak_week: Some(30.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };
    let today_basis = ProgressionBasis {
        current_volume: Some(10.0 * METERS_PER_MILE),
        recent_longest_run: Some(4.0 * METERS_PER_MILE),
        peak_week: Some(15.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };
    let analysis = AnalysisInput {
        plan_basis: Some(recorded_basis.clone()),
        ..input(
            &future_plan,
            history(None),
            &[],
            None,
            Some(today_basis),
            None,
            today(),
        )
    };

    let proposal = propose_race(&analysis, today() + Duration::weeks(16));

    assert_eq!(recorded_basis, proposal.basis);
    assert_eq!(
        recorded_basis.current_volume,
        proposal.plan().and_then(|p| p.spec.basis.current_volume)
    );
}

#[test]
fn ac_135_228_after_the_accepted_10_16_mar_away_period_the_runs_to_23_mar_are_easy_halves_then_three_quarters_of_v_pre(
) {
    let away = DateStretch::new(d(2027, 3, 10), d(2027, 3, 16));
    let plan = plan(
        PlanType::Race,
        &plan_fixtures::away(&[range(away)], Availability::Unavailable, None),
        BASE_WEEKS,
        plan_start() - Duration::days(5),
        plan_start(),
    );
    assert_eq!(
        vec![away],
        plan.intent.away_stretches,
        "the plan was revised around it"
    );
    // V_pre is the replaced plan's week of 1 Mar, the last full week before the stretch; today's basis is far below it.
    let input = input(
        &plan,
        history(None),
        &[period(away.first, away.last)],
        None,
        Some(ProgressionBasis {
            current_volume: Some(30.0 * METERS_PER_MILE),
            ..ProgressionBasis::default()
        }),
        None,
        today(),
    );
    let v_pre = input.plan.as_ref().expect("a plan").week_volume(2);
    let runs = plan.spec.runs_per_week;

    let proposal = propose(&input);

    let workouts: Vec<_> = proposal
        .plan()
        .expect("a plan")
        .workouts
        .iter()
        .filter(|w| w.date <= d(2027, 3, 23))
        .collect();
    assert!(!workouts.is_empty());
    let half = share_cap(ReturnShares::HALF, v_pre, runs);
    let three_quarters = share_cap(ReturnShares::THREE_QUARTERS, v_pre, runs);
    for w in &workouts {
        let step = match w.steps.as_slice() {
            [StepNode::Leaf(step)] => step,
            other => panic!("not a single leaf: {other:?}"),
        };
        assert_eq!(Zone::E, workout_classifier::leaf_zone(step), "{w:?}");
        let cap = if w.date <= d(2027, 3, 20) {
            half
        } else {
            three_quarters
        };
        assert!(
            w.volume <= cap + 1e-6,
            "{}: {} over {cap}",
            w.date,
            w.volume
        );
    }
    // At least one run reaches its cap, which today's lower basis would not give.
    let todays = share_cap(ReturnShares::THREE_QUARTERS, 30.0 * METERS_PER_MILE, runs);
    assert!(
        workouts.iter().any(|w| w.volume > todays + 1e-6),
        "V_pre is the replaced plan's week, not today's basis"
    );
    // Days 4-6 of the window are three quarters, not halves as counted from tomorrow (TEST-3).
    let three_quarter_days: Vec<_> = workouts
        .iter()
        .filter(|w| w.date >= d(2027, 3, 21))
        .map(|w| (w.date, w.volume))
        .collect();
    assert!(
        three_quarter_days.iter().any(|(_, v)| *v > half + 1e-6),
        "{three_quarter_days:?} over {half}"
    );
}

#[test]
fn ac_135_the_layoffs_window_counts_its_halves_from_the_day_after_it_with_rule_0s_pre_break_mean_as_v_pre(
) {
    // A 10-day layoff to 16 Mar: its window runs 17-26 Mar, halves through 21 Mar.
    let layoff = layoff(10);
    let proposal = propose(&input_with(&race_plan(), history(Some(layoff))));

    let mean = 7.0 * RUN_MILES * METERS_PER_MILE;
    let half = share_cap(ReturnShares::HALF, mean, 5);
    let three_quarters = share_cap(ReturnShares::THREE_QUARTERS, mean, 5);
    let window = graded_return::window(layoff).expect("a window");
    let realigned = proposal.plan().expect("a plan");
    let in_window: Vec<_> = realigned
        .workouts
        .iter()
        .filter(|w| window.covers(w.date))
        .collect();
    assert!(!in_window.is_empty());
    for w in &in_window {
        let cap = if window.day_number(w.date) <= 5 {
            half
        } else {
            three_quarters
        };
        assert!(
            w.volume <= cap + 1e-6,
            "{}: {} over {cap}",
            w.date,
            w.volume
        );
        assert_eq!(1, w.steps.len(), "{}", w.date);
    }
    // 22-23 Mar, days 6-7, are three quarters; counted from tomorrow they would still be halves (TEST-3).
    let days6and7: Vec<_> = in_window
        .iter()
        .filter(|w| (6..=7).contains(&window.day_number(w.date)))
        .map(|w| (w.date, w.volume))
        .collect();
    assert!(
        days6and7.iter().any(|(_, v)| *v > half + 1e-6),
        "{days6and7:?} over {half}"
    );
    assert_eq!(Some(layoff), proposal.layoff);
    // Stored through the Accept day, which the plan leaves unplanned (COR-9).
    assert_eq!(
        Some(DateStretch::new(layoff.first, today())),
        realigned.intent.realigned_layoff,
        "AC 224"
    );
}

/// Each Daniels 10K plan realigned to a race `weeks` plan weeks out: peak before race week, its whole
/// taper, at full week F − 1, and I work cut before T work (SPEC AC 136).
#[test]
fn ac_136_the_realigned_10k_peaks_at_f_1_and_any_i_week_comes_with_at_least_three_t_weeks() {
    for weeks in [6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18] {
        let race = next_or_same(
            monday_on_or_before(tomorrow()) + Duration::weeks(weeks as i64 - 1),
            Weekday::Sat,
        );

        let proposal = propose_race(&input_of(&race_plan()), race);

        let realigned = proposal.plan().unwrap_or_else(|| {
            panic!(
                "{weeks}: {:?} {:?}",
                proposal.failing_checks, proposal.notes
            )
        });
        let spec = &realigned.spec;
        let peak = spec.full_weeks() - 1;
        assert_eq!(weeks, spec.weeks);
        assert_eq!(
            vec![Some(peak)],
            realigned
                .weeks
                .iter()
                .filter(|w| w.phase == Some(PlanPhaseName::Peak))
                .map(|w| w.full_week)
                .collect::<Vec<_>>()
        );
        let zones = |zone: Zone| -> BTreeSet<i32> {
            realigned
                .workouts
                .iter()
                .filter(|w| {
                    w.kind == WorkoutKind::Quality
                        && plan_fixtures::leaves(w)
                            .iter()
                            .any(|l| plan_fixtures::zone_of(l, &realigned.bands) == Some(zone))
                })
                .map(|w| w.week_index)
                .collect()
        };
        if !zones(Zone::I).is_empty() {
            assert!(
                zones(Zone::T).len() >= 3,
                "{weeks} weeks: I {:?}, T {:?}",
                zones(Zone::I),
                zones(Zone::T)
            );
        }
        // From 10 weeks the plan has I work, so the I-before-T check runs (TEST-12).
        if weeks >= 10 {
            assert!(!zones(Zone::I).is_empty(), "{weeks} weeks: no I week");
        }
        // After the peak, race week, the plan's last.
        assert_eq!(
            vec![Some(PlanPhaseName::Taper)],
            realigned
                .weeks
                .iter()
                .filter(|w| w.full_week.unwrap_or(0) > peak)
                .map(|w| w.phase)
                .collect::<Vec<_>>(),
            "{weeks} weeks"
        );
        let race_weeks: Vec<_> = realigned
            .weeks
            .iter()
            .filter(|w| {
                realigned
                    .workouts
                    .iter()
                    .any(|wo| wo.kind == WorkoutKind::Race && wo.week_index == w.index)
            })
            .collect();
        assert_eq!(1, race_weeks.len());
        assert_eq!(Some(spec.full_weeks()), race_weeks[0].full_week);
    }
}

#[test]
fn ac_137_138_a_layoff_over_28_days_advises_a_new_race_and_the_later_race_note_and_still_previews()
{
    let layoff = layoff(30);
    // The 10K peaks the week before race week, the week of 12 Apr, which the 30-day window reaches.
    let race = d(2027, 4, 24);
    let history = history(Some(layoff));
    // Every week current volume counts is in the layoff, so today's basis has none (COR-1).
    let basis = todays_basis(&history);
    assert_eq!(None, basis.current_volume);

    let proposal = propose_race(
        &input(&race_plan(), history, &[], None, Some(basis), None, today()),
        race,
    );

    let realigned = proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks));
    // Built from the graded return's first level, a third of rule 0's pre-break mean, and judged and stored by it.
    let mean = 7.0 * RUN_MILES * METERS_PER_MILE;
    assert!((mean * 0.33 - realigned.spec.current_volume).abs() <= 1e-6);
    assert_eq!(realigned.spec.basis, proposal.basis);
    assert!(proposal.acceptable(), "{:?}", proposal.failing_checks);
    assert!(
        proposal
            .notes
            .iter()
            .any(|n| n == LayoffRule::NEW_RACE_ADVICE),
        "{:?}",
        proposal.notes
    );
    let note = realigned
        .later_race_note
        .as_ref()
        .expect("the 30-day window runs into the peak week");
    assert!(
        proposal.notes.contains(&note.message()),
        "{:?}",
        proposal.notes
    );
    assert_eq!(Some(race), proposal.race_date);
}

#[test]
fn ac_139_a_moved_race_date_regenerates_the_plan_to_it() {
    let race = d(2027, 7, 3);

    let proposal = propose_race(&input_of(&race_plan()), race);

    let realigned = proposal.plan().expect("a plan");
    assert_eq!(Some(race), realigned.spec.race_date());
    let races: Vec<_> = realigned
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Race)
        .map(|w| w.date)
        .collect();
    assert_eq!(vec![race], races);
    assert_eq!(Some(race), proposal.race_date);
}

#[test]
fn ac_140_a_race_fewer_than_6_plan_weeks_away_gives_the_note_no_preview_and_no_accept_the_date_kept_to_edit(
) {
    let race = next_or_same(
        monday_on_or_before(tomorrow()) + Duration::weeks(4),
        Weekday::Sat,
    );

    let proposal = propose_race(&input_of(&race_plan()), race);

    assert_eq!(vec![realigner::TOO_CLOSE.to_string()], proposal.notes);
    assert!(proposal.plan().is_none());
    assert!(proposal.shifted().is_none());
    assert!(proposal.diff.is_empty());
    assert!(!proposal.acceptable());
    assert_eq!(Some(race), proposal.race_date);
    assert!(
        !propose_race(&input_of(&race_plan()), today()).acceptable(),
        "a race today or past is too close"
    );
}

#[test]
fn too_hard_ac_1_3_a_base_or_maintenance_plan_offers_rebuild_first_and_shift_later_second_only_after_a_layoff(
) {
    for plan_type in [PlanType::Base, PlanType::Maintenance] {
        let plan = plan_of(plan_type);
        let after = propose(&input_with(&plan, history(Some(layoff(10)))));
        assert_eq!(
            vec![RealignOption::Rebuild, RealignOption::ShiftLater],
            after.options,
            "{plan_type:?}"
        );
        assert_eq!(
            Some(RealignOption::Rebuild),
            after.option,
            "{plan_type:?}: Rebuild is taken unless Shift later is asked for"
        );
        assert!(after.plan().is_some());
        assert!(after.shifted().is_none());
        let shifted = propose_option(
            &input_with(&plan, history(Some(layoff(10)))),
            RealignOption::ShiftLater,
        );
        assert_eq!(Some(RealignOption::ShiftLater), shifted.option);
        assert!(shifted.shifted().is_some());
        assert!(shifted.plan().is_none());

        let without = propose(&input_of(&plan));
        assert_eq!(
            vec![RealignOption::Rebuild],
            without.options,
            "{plan_type:?}"
        );
        assert_eq!(Some(RealignOption::Rebuild), without.option);
        assert!(without.plan().is_some());
        // Shift later without a layoff is not offered, so asking for it rebuilds.
        assert_eq!(
            Some(RealignOption::Rebuild),
            propose_option(&input_of(&plan), RealignOption::ShiftLater).option
        );
    }
    assert_eq!(
        Vec::<RealignOption>::new(),
        propose(&input_of(&race_plan())).options,
        "a Race plan keeps its race"
    );
}

#[test]
fn user_feedback_2026_12_05_shift_later_is_offered_only_for_a_layoff_that_began_on_or_after_the_plans_first_day(
) {
    // Eleven days missed through the day before yesterday, so still missed on the day a plan built during it is.
    let layoff = layoff(11);
    let during = plan(
        PlanType::Base,
        &PlanAvailability::none(),
        BASE_WEEKS,
        layoff.first + Duration::days(4),
        layoff.first + Duration::days(4),
    );
    let proposal = propose_option(
        &input_with(&during, history(Some(layoff))),
        RealignOption::ShiftLater,
    );
    assert_eq!(
        Some(layoff),
        proposal.layoff,
        "the plan was not built after it"
    );
    assert_eq!(vec![RealignOption::Rebuild], proposal.options);
    assert_eq!(Some(RealignOption::Rebuild), proposal.option);
    assert!(proposal.plan().is_some());

    let on_first_day = plan(
        PlanType::Base,
        &PlanAvailability::none(),
        BASE_WEEKS,
        layoff.first - Duration::days(5),
        layoff.first,
    );
    assert_eq!(
        vec![RealignOption::Rebuild, RealignOption::ShiftLater],
        propose(&input_with(&on_first_day, history(Some(layoff)))).options,
        "a layoff from the plan's first day"
    );
}

#[test]
fn ac_142_shift_later_moves_each_workout_from_the_layoffs_first_day_by_14_days_for_a_10_day_layoff_and_caps_the_return(
) {
    let layoff = layoff(10);
    let plan = plan_of(PlanType::Base);
    let input = input_with(&plan, history(Some(layoff)));

    let proposal = propose_option(&input, RealignOption::ShiftLater);

    let shifted = proposal
        .shifted()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks));
    let expected: Vec<NaiveDate> = input
        .plan
        .as_ref()
        .expect("a plan")
        .workouts
        .iter()
        .map(|w| w.date + Duration::days(14))
        .filter(|date| *date > today() && *date - Duration::days(14) >= layoff.first)
        .collect();
    assert_eq!(
        expected,
        shifted.workouts.iter().map(|w| w.date).collect::<Vec<_>>()
    );
    assert_eq!(
        Some(monday_on_or_before(tomorrow())),
        shifted.folder.start_date
    );
    let window = graded_return::window(layoff).expect("a window");
    let mean = 7.0 * RUN_MILES * METERS_PER_MILE;
    let capped: Vec<_> = shifted
        .workouts
        .iter()
        .filter(|w| window.covers(w.date))
        .collect();
    assert!(!capped.is_empty());
    for w in capped {
        let cap = graded_return::cap(
            &window,
            w.date,
            mean,
            plan.spec.runs_per_week,
            VolumeUnit::DistanceM,
            DistanceUnit::MI,
        )
        .map(|c| c as f64 * whole_mile())
        .expect("a cap");
        assert!(
            w.volume <= cap + 1e-6,
            "{}: {} over {cap}",
            w.date,
            w.volume
        );
        assert_eq!(WorkoutKind::Easy, w.kind);
    }
    assert_eq!(
        Some(DateStretch::new(layoff.first, today())),
        proposal.intent.realigned_layoff
    );
    assert!(proposal.acceptable(), "{:?}", proposal.failing_checks);
}

#[test]
fn request_14_a_plan_is_realigned_from_today_or_from_tomorrow_once_todays_run_is_done_and_never_touches_an_earlier_day(
) {
    let plan = race_plan();
    let not_run = propose(&input_of(&plan));
    let mut ran_history = history(None);
    ran_history.push(run(today()));
    let ran = propose(&input_with(&plan, ran_history));

    let not_run_plan = not_run.plan().expect("a plan");
    let ran_plan = ran.plan().expect("a plan");
    assert_eq!(today(), not_run_plan.spec.start_date);
    assert!(not_run_plan.workouts.iter().all(|w| w.date >= today()));
    assert_eq!(tomorrow(), ran_plan.spec.start_date);
    assert!(
        ran_plan.workouts.iter().all(|w| w.date > today()),
        "today's planned workout stays once run"
    );
}

#[test]
fn too_hard_ac_18_19_a_base_rebuild_lowers_a_target_above_the_safe_default_to_it_and_notes_both() {
    let plan = plan_of(PlanType::Base);
    let recorded = plan.spec.volume_ceiling;
    let current = 30.0 * METERS_PER_MILE;
    // The new-territory cap binds, then the safe-ramp peak, then with no prior-year peak only the ramp is left.
    let targets: Vec<f64> = [
        Some(20.0 * METERS_PER_MILE),
        Some(30.0 * METERS_PER_MILE),
        None,
    ]
    .into_iter()
    .map(|peak_week| {
        let basis = ProgressionBasis {
            current_volume: Some(current),
            recent_longest_run: Some(8.0 * METERS_PER_MILE),
            peak_week,
            ..ProgressionBasis::default()
        };

        let proposal = propose(&input(
            &plan,
            history(None),
            &[],
            None,
            Some(basis),
            None,
            today(),
        ));

        let spec = &proposal
            .plan()
            .unwrap_or_else(|| panic!("{peak_week:?}: {:?}", proposal.failing_checks))
            .spec;
        let ramp = plan_generator::safe_ramp_peak(spec);
        let expected = peak_week
            .map(|it| ramp.min(current.max(it * new_territory::CAP_FACTOR)))
            .unwrap_or(ramp);
        assert!(
            (expected - spec.volume_ceiling).abs() <= 1e-6,
            "{peak_week:?}: {expected} vs {}",
            spec.volume_ceiling
        );
        assert!(expected < recorded, "{peak_week:?}");
        let note = format!(
            "Target {} → {}: the safe default from your current running",
            shown(recorded),
            shown(expected)
        );
        assert!(
            proposal.notes.contains(&note),
            "{peak_week:?}: {:?}",
            proposal.notes
        );
        assert!(
            proposal.acceptable(),
            "{peak_week:?}: {:?}",
            proposal.failing_checks
        );
        expected
    })
    .collect();
    let mut distinct: Vec<f64> = Vec::new();
    for t in &targets {
        if !distinct.contains(t) {
            distinct.push(*t);
        }
    }
    assert_eq!(
        2,
        distinct.len(),
        "the cap and the ramp each bind: {targets:?}"
    );
}

#[test]
fn too_hard_ac_18_a_base_target_at_or_under_the_safe_default_is_kept_with_no_target_note() {
    let plan = plan_of(PlanType::Base);

    let proposal = propose(&input_of(&plan));

    let spec = &proposal.plan().expect("a plan").spec;
    assert!(
        plan_generator::safe_ramp_peak(spec) > plan.spec.volume_ceiling,
        "the safe default is above the recorded target"
    );
    assert_eq!(plan.spec.volume_ceiling, spec.volume_ceiling);
    assert!(
        !proposal.notes.iter().any(|n| n.starts_with("Target ")),
        "{:?}",
        proposal.notes
    );
}

#[test]
fn qa_12_a_target_a_hair_above_the_safe_default_shows_no_no_op_target_note() {
    let plan = plan_of(PlanType::Base);
    let basis = ProgressionBasis {
        current_volume: Some(30.0 * METERS_PER_MILE),
        recent_longest_run: Some(8.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };
    let with_basis = || {
        input(
            &plan,
            history(None),
            &[],
            None,
            Some(basis.clone()),
            None,
            today(),
        )
    };
    let safe = propose(&with_basis())
        .plan()
        .expect("a plan")
        .spec
        .volume_ceiling;
    // Recorded 0.02 mi above it: both read the same to a tenth of a mile.
    let base = with_basis();
    let hair = AnalysisInput {
        realign_input: base.realign_input.clone().map(|r| RealignInput {
            peak_ceiling: Some(safe + 0.02 * METERS_PER_MILE),
            ..r
        }),
        ..base
    };

    let proposal = propose(&hair);

    assert!((safe - proposal.plan().expect("a plan").spec.volume_ceiling).abs() <= 1e-6);
    assert!(
        !proposal.notes.iter().any(|n| n.starts_with("Target ")),
        "{:?}",
        proposal.notes
    );
}

#[test]
fn qa_12_the_too_hard_card_never_rebuilds_a_plan_to_peak_above_its_own_highest_week_left_and_says_why_first(
) {
    // The card's rebuild stays at or under the plan's own highest week left, whatever target its record and today's
    // running would allow.
    let plan = plan_of(PlanType::Base);
    let analysed = input_of(&plan);
    let first = analysed.first_changeable_day();
    let mut weeks: BTreeMap<NaiveDate, Vec<f64>> = BTreeMap::new();
    for w in analysed
        .plan
        .as_ref()
        .expect("a plan")
        .workouts
        .iter()
        .filter(|w| w.date >= first && w.kind != WorkoutKind::Race)
    {
        weeks
            .entry(monday_on_or_before(w.date))
            .or_default()
            .push(w.volume);
    }
    let left = weeks
        .into_values()
        .map(|week| week.into_iter().kotlin_sum())
        .fold(f64::NEG_INFINITY, f64::max);
    // Today's running is already at that week, and the record's target 5 mi above it, as a target the plan never reached.
    let generous = ProgressionBasis {
        current_volume: Some(left),
        recent_longest_run: Some(12.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };
    let above = {
        let it = input(
            &plan,
            history(None),
            &[],
            None,
            Some(generous),
            None,
            today(),
        );
        AnalysisInput {
            realign_input: it.realign_input.clone().map(|r| RealignInput {
                peak_ceiling: Some(left + 5.0 * METERS_PER_MILE),
                ..r
            }),
            ..it
        }
    };
    let max_week = |p: &GeneratedPlan| {
        p.weeks
            .iter()
            .map(|w| w.volume)
            .fold(f64::NEG_INFINITY, f64::max)
    };
    let unlowered_proposal = propose(&above);
    let unlowered = unlowered_proposal.plan().expect("a plan");
    assert!(
        max_week(unlowered) > left + 1e-6,
        "a layoff card's rebuild would peak higher"
    );

    let proposal = Realigner::propose(&above, None, None, true, Some("You ran about 45% of it."));

    let rebuilt = proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks));
    assert!(
        max_week(rebuilt) <= left + 1e-6,
        "{} vs {left}",
        max_week(rebuilt)
    );
    assert_eq!("You ran about 45% of it.", proposal.notes[0]);
    assert_eq!(
        Some("You ran about 45% of it."),
        proposal.too_hard_reason.as_deref()
    );
    let note = format!(
        "Target {} → {}: the plan's own highest week left",
        shown(left + 5.0 * METERS_PER_MILE),
        shown(left)
    );
    assert!(proposal.notes.contains(&note), "{:?}", proposal.notes);
}

#[test]
fn too_hard_ac_20_a_maintenance_rebuild_holds_at_the_current_volume_it_was_rebuilt_from() {
    let current = 30.0 * METERS_PER_MILE;
    let basis = ProgressionBasis {
        current_volume: Some(current),
        recent_longest_run: Some(8.0 * METERS_PER_MILE),
        ..ProgressionBasis::default()
    };

    let proposal = propose(&input(
        &plan_of(PlanType::Maintenance),
        history(None),
        &[],
        None,
        Some(basis),
        None,
        today(),
    ));

    let realigned = proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", proposal.failing_checks));
    assert_eq!(current, realigned.spec.current_volume);
    let tolerance = progression_rule::rounding_tolerance(VolumeUnit::DistanceM);
    let full: Vec<_> = realigned
        .weeks
        .iter()
        .filter(|w| w.full_week.is_some())
        .collect();
    assert!(!full.is_empty());
    for w in full {
        assert!(
            (current - w.volume).abs() <= tolerance,
            "full week {:?}: {} vs {current}",
            w.full_week,
            w.volume
        );
    }
    assert!(
        !proposal.notes.iter().any(|n| n.starts_with("Target ")),
        "{:?}",
        proposal.notes
    );
}

#[test]
fn too_hard_ac_4_a_layoff_card_on_a_base_plan_says_it_is_rebuilt_from_today_or_tomorrow_once_todays_run_is_done(
) {
    let history = history(Some(layoff(10)));
    let plan = plan_of(PlanType::Base);

    let today_cards = realign_cards(&input_with(&plan, history.clone()));
    let mut ran = history;
    ran.push(run(today()));
    let tomorrow_cards = realign_cards(&input_with(&plan, ran));

    assert_eq!(1, today_cards.len());
    assert_eq!(1, tomorrow_cards.len());
    let (today_card, tomorrow_card) = (&today_cards[0], &tomorrow_cards[0]);
    assert!(
        today_card
            .reason
            .contains("it is rebuilt from today from your current fitness"),
        "{}",
        today_card.reason
    );
    assert!(
        tomorrow_card
            .reason
            .contains("it is rebuilt from tomorrow from your current fitness"),
        "{}",
        tomorrow_card.reason
    );
    assert_eq!(
        Some(RealignOption::Rebuild),
        realign_proposal(today_card).option
    );
}

#[test]
fn ac_143_rebuild_from_this_week_keeps_a_base_plans_last_full_week_else_6_weeks_and_gives_maintenance_16(
) {
    let base_plan = |base_weeks: i32| {
        plan(
            PlanType::Base,
            &PlanAvailability::none(),
            base_weeks,
            plan_start() - Duration::days(5),
            plan_start(),
        )
    };
    let base = propose_option(&input_of(&base_plan(12)), RealignOption::Rebuild);
    let spec = &base.plan().expect("a plan").spec;
    assert_eq!(today(), spec.start_date);
    // The 12-week plan from 15 Feb ends on Sunday 9 May.
    assert_eq!(d(2027, 5, 9), spec.end_date());

    let short = propose_option(&input_of(&base_plan(6)), RealignOption::Rebuild);
    assert_eq!(
        PlanGoal::Base {
            weeks: plan_request_validator::BASE_WEEKS_MIN
        },
        short.plan().expect("a plan").spec.goal
    );

    let maintenance = propose(&input_of(&plan_of(PlanType::Maintenance)));
    let maintenance_plan = maintenance.plan().expect("a plan");
    assert_eq!(PlanGoal::Maintenance, maintenance_plan.spec.goal);
    assert_eq!(
        plan_request_validator::MAINTENANCE_WEEKS,
        maintenance_plan.spec.full_weeks()
    );
}

#[test]
fn ac_144_one_diff_line_per_week_from_tomorrows_to_the_later_last_week_with_each_plans_volume_and_titles(
) {
    let plan = race_plan();
    let input = input_of(&plan);
    let race = plan.spec.race_date().expect("a race date") + Duration::weeks(2);

    let proposal = propose_race(&input, race);

    let weeks: Vec<NaiveDate> = std::iter::successors(Some(monday_on_or_before(tomorrow())), |m| {
        Some(*m + Duration::weeks(1))
    })
    .take_while(|m| *m <= monday_on_or_before(race))
    .collect();
    assert_eq!(
        weeks
            .iter()
            .map(|m| format_english_day_month(*m))
            .collect::<Vec<_>>(),
        proposal
            .diff
            .iter()
            .map(|l| l.label.clone())
            .collect::<Vec<_>>()
    );
    let line = |workouts: Vec<(String, f64)>| -> String {
        if workouts.is_empty() {
            "No workouts".to_string()
        } else {
            format!(
                "{} · {}",
                shown(workouts.iter().map(|w| w.1).kotlin_sum()),
                workouts
                    .iter()
                    .map(|w| w.0.as_str())
                    .collect::<Vec<_>>()
                    .join(", ")
            )
        }
    };
    let current: Vec<_> = input
        .plan
        .as_ref()
        .expect("a plan")
        .workouts
        .iter()
        .filter(|w| w.date > today())
        .collect();
    let proposed = &proposal.plan().expect("a plan").workouts;
    for (monday, diff) in weeks.iter().zip(&proposal.diff) {
        assert_eq!(
            line(
                current
                    .iter()
                    .filter(|w| monday_on_or_before(w.date) == *monday)
                    .map(|w| (w.workout.name.clone(), w.volume))
                    .collect()
            ),
            diff.now,
            "{monday}"
        );
        assert_eq!(
            Some(line(
                proposed
                    .iter()
                    .filter(|w| monday_on_or_before(w.date) == *monday)
                    .map(|w| (w.name.clone(), w.volume))
                    .collect()
            )),
            diff.proposed,
            "{monday}"
        );
    }
    assert_eq!(
        "No workouts",
        proposal.diff.last().expect("a line").now,
        "the current plan has raced by then"
    );
}

#[test]
fn ac_145_a_proposal_that_cannot_be_built_lists_why_by_name_and_cannot_be_accepted() {
    let plan = race_plan();

    let no_anchor = propose(&AnalysisInput {
        anchor: None,
        ..input_of(&plan)
    });
    assert_eq!(
        vec![plan_request_validator::NO_ANCHOR_MESSAGE.to_string()],
        no_anchor.failing_checks
    );
    assert!(!no_anchor.acceptable());

    let low_ceiling = {
        let it = input_of(&plan);
        AnalysisInput {
            realign_input: Some(RealignInput {
                peak_ceiling: Some(1.0),
                ..it.realign_input.clone().expect("a realign input")
            }),
            ..it
        }
    };
    let invalid = propose(&low_ceiling);
    assert_eq!(
        1,
        invalid.failing_checks.len(),
        "{:?}",
        invalid.failing_checks
    );
    assert!(invalid.failing_checks[0].starts_with("The weekly volume ceiling must be at least"));
    assert!(!invalid.acceptable());
}

#[test]
fn ac_145_the_gate_lists_each_failing_check_by_name() {
    // Held to rule 1 levels far below the plan, the shifted weeks rise too fast.
    let layoff = layoff(10);
    let plan = plan_of(PlanType::Base);
    let low = PlanIntent {
        levels: Some(WeekLevels::new(
            10.0 * METERS_PER_MILE,
            vec![10.0 * METERS_PER_MILE; BASE_WEEKS as usize],
        )),
        ..plan.intent.clone()
    };

    let proposal = propose_option(
        &input(
            &plan,
            history(Some(layoff)),
            &[],
            Some(low),
            None,
            None,
            today(),
        ),
        RealignOption::ShiftLater,
    );

    assert!(proposal.shifted().is_some());
    let name = Rule::R1.check_name().expect("a check name");
    assert!(
        proposal.failing_checks.iter().any(|c| c == name),
        "{:?}",
        proposal.failing_checks
    );
    assert!(!proposal.acceptable());
}

#[test]
fn ac_148_the_goal_moves_1_percent_per_full_week_of_the_layoff_from_the_goal_before_it() {
    let layoff = layoff(10);

    let proposal = propose(&input(
        &race_plan(),
        history(Some(layoff)),
        &[],
        None,
        None,
        Some(GOAL_50_00),
        today(),
    ));

    assert_eq!(
        Some(GoalUpdate {
            goal_sec: GOAL_50_30,
            from: GoalBeforeLayoff {
                layoff_start: layoff.first,
                goal_sec: GOAL_50_00,
                layoff_last: layoff.last
            }
        }),
        proposal.goal
    );
    assert!(
        proposal.notes.iter().any(|n| n == "Goal 50:00 → 50:30"),
        "{:?}",
        proposal.notes
    );
    // Rule 0's goal card already moved it for these days: it stays.
    let moved = propose(&AnalysisInput {
        goal_before_layoff: Some(GoalBeforeLayoff {
            layoff_start: layoff.first,
            goal_sec: GOAL_50_00,
            layoff_last: layoff.last,
        }),
        ..input(
            &race_plan(),
            history(Some(layoff)),
            &[],
            None,
            None,
            Some(GOAL_50_30),
            today(),
        )
    });
    assert_eq!(None, moved.goal);
    assert!(
        moved.notes.iter().any(|n| n == "Goal 50:30 stays"),
        "{:?}",
        moved.notes
    );
    assert_eq!(
        None,
        propose(&input(
            &race_plan(),
            history(None),
            &[],
            None,
            None,
            Some(GOAL_50_00),
            today()
        ))
        .goal,
        "no layoff, no move"
    );
}

#[test]
fn ac_229_shift_later_removes_what_lands_on_an_accepted_away_period_and_eases_its_return_window() {
    // A 10-day layoff to 16 Mar shifts 18-24 Mar's workouts onto the 1-7 Apr away period.
    let layoff = layoff(10);
    let away = DateStretch::new(d(2027, 4, 1), d(2027, 4, 7));
    let plan = plan_of(PlanType::Base);
    let input = input(
        &plan,
        history(Some(layoff)),
        &[period(away.first, away.last)],
        None,
        None,
        None,
        today(),
    );
    assert!(input
        .plan
        .as_ref()
        .expect("a plan")
        .workouts
        .iter()
        .any(|w| (d(2027, 3, 18)..=d(2027, 3, 24)).contains(&w.date)));

    let proposal = propose_option(&input, RealignOption::ShiftLater);

    let shifted = proposal.shifted().expect("shifted workouts");
    assert_eq!(
        Vec::<NaiveDate>::new(),
        shifted
            .workouts
            .iter()
            .filter(|w| range(away).contains(&w.date))
            .map(|w| w.date)
            .collect::<Vec<_>>()
    );
    let window = graded_return::window(away).expect("a window");
    let returning: Vec<_> = shifted
        .workouts
        .iter()
        .filter(|w| window.covers(w.date))
        .collect();
    assert!(!returning.is_empty());
    assert!(
        returning.iter().all(|w| w.kind == WorkoutKind::Easy),
        "{:?}",
        returning.iter().map(|w| w.kind).collect::<Vec<_>>()
    );
    assert!(proposal.intent.away_stretches.contains(&away));
}

#[test]
fn ac_230_a_race_day_inside_an_away_period_keeps_the_race_with_the_note() {
    let plan = race_plan();
    let race = plan.spec.race_date().expect("a race date");
    let periods = [period(race - Duration::days(2), race + Duration::days(1))];
    let input = input(&plan, history(None), &periods, None, None, None, today());

    let proposal = propose(&input);

    assert_eq!(1, input.calendar_spans.len());
    assert!(
        proposal
            .notes
            .contains(&plan_notes::race_day_inside(&input.calendar_spans[0])),
        "{:?}",
        proposal.notes
    );
    let races: Vec<_> = proposal
        .plan()
        .expect("a plan")
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Race)
        .map(|w| w.date)
        .collect();
    assert_eq!(vec![race], races);
    // Accept follows the gate, which the race inside the stretch passes (TEST-13).
    assert_eq!(Vec::<String>::new(), proposal.failing_checks);
    assert!(proposal.acceptable());
}

#[test]
fn ac_133_a_layoff_whose_window_reaches_today_gives_one_realign_card_on_a_race_base_or_maintenance_plan_built_here(
) {
    for plan_type in [PlanType::Race, PlanType::Base, PlanType::Maintenance] {
        let input = input_with(&plan_of(plan_type), history(Some(layoff(10))));

        let cards = realign_cards(&input);
        assert_eq!(1, cards.len(), "{plan_type:?}");
        let card = &cards[0];

        let proposal = realign_proposal(card);
        assert_eq!(&propose(&input), proposal, "{plan_type:?}");
        assert_eq!(proposal.acceptable(), card.writable);
        assert!(
            card.writable,
            "{plan_type:?}: {:?}",
            proposal.failing_checks
        );
        assert_eq!(
            Some("Realign"),
            Rule::of(&card.rule_id).map(|r| r.category())
        );
        assert_eq!(
            Vec::<Suggestion>::new(),
            realign_cards(&input_of(&plan_of(plan_type))),
            "{plan_type:?}: no layoff, no card"
        );
        assert_eq!(
            Vec::<Suggestion>::new(),
            realign_cards(&AnalysisInput {
                realign_input: None,
                ..input.clone()
            }),
            "{plan_type:?}: not realigned"
        );
    }
    // A layoff whose window ended before today gets none.
    let ended = DateStretch::new(d(2027, 2, 20), d(2027, 2, 27));
    assert_eq!(
        Vec::<Suggestion>::new(),
        realign_cards(&input_with(&race_plan(), history(Some(ended))))
    );
}

// Not mirrored: `AC 133 a Post-race plan, an external plan and a record without its run days are not
// realigned` reads `DtoMapping.planRecord(...).realignInput`, the app layer's `PlanRecord` mapping,
// which the domain crate cannot reach; the crate `app`'s `plan_record_analysis::realign_input` and
// its tests (`legacy_records_preserve_units_and_realignment_eligibility`) cover it there.

#[test]
fn ac_147_a_rejected_card_returns_only_for_a_layoff_with_another_first_or_last_day() {
    let layoff = layoff(10);
    let input = input_with(&race_plan(), history(Some(layoff)));
    let cards = realign_cards(&input);
    assert_eq!(1, cards.len());
    let card = &cards[0];
    assert_eq!(Realigner::fingerprint(layoff), card.fingerprint);

    let rejected: BTreeSet<String> = [card.fingerprint.clone()].into_iter().collect();
    assert_eq!(
        Vec::<Suggestion>::new(),
        realign_cards(&AnalysisInput {
            rejected_fingerprints: rejected.clone(),
            ..input.clone()
        })
    );
    let longer = self::layoff(11);
    assert_eq!(
        1,
        realign_cards(&AnalysisInput {
            rejected_fingerprints: rejected,
            ..input_with(&race_plan(), history(Some(longer)))
        })
        .len()
    );
}

#[test]
fn ac_235_a_plan_realigned_around_the_layoff_gets_no_realign_card_and_no_rule_0_run_card() {
    let layoff = layoff(10);
    let input = input(
        &race_plan(),
        history(Some(layoff)),
        &[],
        None,
        None,
        Some(GOAL_50_00),
        today(),
    );
    let realigned = AnalysisInput {
        plan_intent: PlanIntent {
            away_stretches: vec![layoff],
            realigned_layoff: Some(layoff),
            ..input.plan_intent.clone()
        },
        ..input.clone()
    };
    assert!(rule0(&input).iter().any(|s| s.target_workout_id.is_some()));

    assert_eq!(Vec::<Suggestion>::new(), realign_cards(&realigned));
    assert_eq!(
        rule0(&input)
            .into_iter()
            .filter(|s| s.target_workout_id.is_none())
            .collect::<Vec<_>>(),
        rule0(&realigned),
        "only the goal card, as without it"
    );
}

#[test]
fn user_feedback_2026_12_05_a_plan_built_after_a_layoff_ended_gets_no_rule_0_card_and_no_realign_card_for_it(
) {
    // Seven days missed, ending five days before a Base plan is built from today: built from the fitness they left.
    let layoff = DateStretch::new(today() - Duration::days(11), today() - Duration::days(5));
    let built = plan(
        PlanType::Base,
        &PlanAvailability::none(),
        BASE_WEEKS,
        today(),
        today(),
    );
    let intent = built.intent.clone();
    assert_eq!(
        Some(today()),
        intent.built_on,
        "the record stores the build day"
    );
    for day in [today(), tomorrow()] {
        let input = input(
            &built,
            history(Some(layoff)),
            &[],
            Some(intent.clone()),
            None,
            Some(GOAL_50_00),
            day,
        );

        assert_eq!(None, LayoffRule::layoff(&input), "{day}");
        assert_eq!(Vec::<Suggestion>::new(), rule0(&input), "{day}");
        assert_eq!(Vec::<Suggestion>::new(), realign_cards(&input), "{day}");
    }

    // A record from before the build day was stored returns from it as before.
    let legacy = input(
        &built,
        history(Some(layoff)),
        &[],
        Some(PlanIntent {
            built_on: None,
            ..intent.clone()
        }),
        None,
        None,
        today(),
    );
    assert!(rule0(&legacy).iter().any(|s| s.target_workout_id.is_some()));
    assert_eq!(1, realign_cards(&legacy).len());
    let rebuilt_proposal = propose(&legacy);
    let rebuilt = rebuilt_proposal.plan().expect("a plan");
    assert_eq!(
        Some(today()),
        rebuilt.intent.built_on,
        "a rebuild is built today"
    );
    // A layoff that starts after the plan was built still gives both.
    let earlier = plan_of(PlanType::Base);
    let after = input(
        &earlier,
        history(Some(self::layoff(10))),
        &[],
        Some(earlier.intent.clone()),
        None,
        None,
        today(),
    );
    assert!(after.plan_intent.built_on.expect("a build day") < self::layoff(10).first);
    assert!(rule0(&after).iter().any(|s| s.target_workout_id.is_some()));
    assert_eq!(1, realign_cards(&after).len());
}

#[test]
fn a_layoff_still_running_through_yesterday_gets_its_cards_from_a_plan_built_today_one_that_ended_before_the_build_does_not(
) {
    let built = plan(
        PlanType::Base,
        &PlanAvailability::none(),
        BASE_WEEKS,
        today(),
        today(),
    );
    let intent = built.intent.clone();
    assert_eq!(
        Some(today()),
        intent.built_on,
        "the record stores the build day"
    );
    // Seven days missed through yesterday and no run yet today: the layoff may still be running.
    let ongoing = DateStretch::new(today() - Duration::days(7), today() - Duration::days(1));
    let running = input(
        &built,
        history(Some(ongoing)),
        &[],
        Some(intent.clone()),
        None,
        Some(GOAL_50_00),
        today(),
    );

    assert_eq!(Some(ongoing), LayoffRule::layoff(&running));
    assert!(!rule0(&running).is_empty());
    assert_eq!(1, realign_cards(&running).len());
    // The user's case: seven days missed, ending five days before the build.
    let ended = input(
        &built,
        history(Some(DateStretch::new(
            today() - Duration::days(11),
            today() - Duration::days(5),
        ))),
        &[],
        Some(intent),
        None,
        Some(GOAL_50_00),
        today(),
    );
    assert_eq!(None, LayoffRule::layoff(&ended));
    assert_eq!(Vec::<Suggestion>::new(), rule0(&ended));
    assert_eq!(Vec::<Suggestion>::new(), realign_cards(&ended));
}

#[test]
fn inputs_built_apart_from_the_same_values_give_the_same_proposal() {
    for plan_type in [PlanType::Race, PlanType::Base] {
        let build = || {
            input(
                &plan_of(plan_type),
                history(Some(layoff(10))),
                &[period(tomorrow(), tomorrow() + Duration::days(2))],
                None,
                None,
                None,
                today(),
            )
        };

        assert_eq!(propose(&build()), propose(&build()), "{plan_type:?}");
    }
}

#[test]
fn ac_137_the_new_race_advice_comes_only_past_28_days_and_never_keeps_accept_from_a_plan_that_passes_its_gate(
) {
    for days in [28, 29] {
        let history = history(Some(layoff(days)));
        let basis = todays_basis(&history);

        let proposal = propose_race(
            &input(
                &race_plan(),
                history.clone(),
                &[],
                None,
                Some(basis.clone()),
                None,
                today(),
            ),
            d(2027, 5, 29),
        );

        assert_eq!(
            days > goal_move::NEW_RACE_AFTER_DAYS as i64,
            proposal
                .notes
                .iter()
                .any(|n| n == LayoffRule::NEW_RACE_ADVICE),
            "{days}: {:?}",
            proposal.notes
        );
        assert!(
            proposal.plan().is_some(),
            "{days}: {:?} {basis:?}",
            proposal.failing_checks
        );
        assert_eq!(Vec::<String>::new(), proposal.failing_checks, "{days}");
        assert!(proposal.acceptable(), "{days}");
    }
}

#[test]
fn ac_137_a_base_plan_with_no_race_to_change_gets_no_new_race_advice_after_a_long_layoff() {
    let history = history(Some(layoff(30)));

    for option in [RealignOption::ShiftLater, RealignOption::Rebuild] {
        let proposal = propose_option(
            &input(
                &plan_of(PlanType::Base),
                history.clone(),
                &[],
                None,
                Some(todays_basis(&history)),
                None,
                today(),
            ),
            option,
        );

        assert!(
            !proposal
                .notes
                .iter()
                .any(|n| n == LayoffRule::NEW_RACE_ADVICE),
            "{option:?}: {:?}",
            proposal.notes
        );
    }
}

#[test]
fn ac_134_a_records_non_default_values_come_through_to_the_rebuilt_plan() {
    // `chrono::Weekday` is not `Ord`, so the fixture's weekday map and set are passed empty and the
    // request's `DayNum` fields, which the fixture maps them to, are set here.
    let limited: BTreeMap<u32, Option<i32>> = [(THU, Some(40 * 60))].into_iter().collect();
    let mut request = plan_fixtures::athlete_request(
        &method(),
        5,
        RACE_WEEKS,
        1.0,
        Some(3),
        &PlanAvailability::none(),
        &BTreeMap::new(),
        &BTreeSet::new(),
        Weekday::Sun,
        Weekday::Sat,
    );
    request.limited_weekdays = limited.clone();
    request.unavailable_days = [MON, FRI].into_iter().collect();
    request.today = plan_start() - Duration::days(5);
    request.start_date = Some(plan_start());
    let plan = plan_fixtures::generate(&request);
    let input = input_of(&plan);

    let proposal = propose(&input);
    let spec = &proposal
        .plan()
        .unwrap_or_else(|| panic!("{:?}", propose(&input).failing_checks))
        .spec;

    assert_eq!(Some(3), spec.down_week_every);
    assert_eq!(limited, spec.limited_weekdays);
    assert_eq!(SAT, spec.long_run_day);
    let run_days = plan_generator::schedule(&plan.spec).run_days;
    assert!(
        !(run_days.contains(&MON) || run_days.contains(&FRI)),
        "{run_days:?}"
    );
    assert_eq!(
        run_days,
        plan_generator::schedule(&propose(&input).plan().expect("a plan").spec).run_days
    );
}

#[test]
fn ac_145_a_shifted_workout_whose_title_no_longer_matches_its_steps_fails_the_verifier_and_accept_is_disabled(
) {
    let layoff = layoff(10);
    let plan = plan_of(PlanType::Base);
    let input = input_with(&plan, history(Some(layoff)));
    let analysed = input.plan.as_ref().expect("a plan");
    // A workout after the layoff's window that the athlete renamed: Shift later moves it as it is.
    let renamed = analysed
        .workouts
        .iter()
        .rev()
        .find(|w| w.kind == WorkoutKind::Easy)
        .expect("an easy run");
    let workouts: Vec<_> = analysed
        .workouts
        .iter()
        .map(|w| {
            if w == renamed {
                let mut workout = w.workout.clone();
                workout.name = "Renamed run".to_string();
                workout
            } else {
                w.workout.clone()
            }
        })
        .collect();
    let reread = workout_classifier::classify(
        &analysed.folder,
        &workouts,
        &method(),
        None,
        &workout_classifier::labelled_paces(&workouts),
        analysed.requested_start_date,
        false,
        DistanceUnit::MI,
        false,
    );

    let proposal = propose_option(
        &AnalysisInput {
            plan: Some(reread),
            ..input.clone()
        },
        RealignOption::ShiftLater,
    );

    assert!(proposal.shifted().is_some());
    assert!(
        proposal
            .failing_checks
            .iter()
            .any(|c| c == CheckNames::TITLE),
        "{:?}",
        proposal.failing_checks
    );
    assert!(!proposal.acceptable());
}

#[test]
fn ac_148_a_goal_moved_for_the_layoff_and_an_added_away_stretch_is_stored_for_both_and_rule_0_then_leaves_it(
) {
    // A 10-day layoff to 16 Mar, then a 7-day trip in April the plan was not built around.
    let layoff = layoff(10);
    let trip = DateStretch::new(d(2027, 4, 12), d(2027, 4, 18));
    let input = input(
        &race_plan(),
        history(Some(layoff)),
        &[period(trip.first, trip.last)],
        None,
        None,
        Some(GOAL_50_00),
        today(),
    );

    let proposal = propose(&input);

    // One full week each: 2%.
    let moved = GoalUpdate {
        goal_sec: GOAL_51_00,
        from: GoalBeforeLayoff {
            layoff_start: layoff.first,
            goal_sec: GOAL_50_00,
            layoff_last: trip.last,
        },
    };
    assert_eq!(Some(moved.clone()), proposal.goal);
    // After Accept the record stores the moved goal and the realigned layoff; rule 0's goal card keeps it (COR-5).
    let accepted = AnalysisInput {
        goal_time_sec: Some(moved.goal_sec),
        goal_before_layoff: Some(moved.from.clone()),
        plan_intent: PlanIntent {
            realigned_layoff: proposal.intent.realigned_layoff,
            ..input.plan_intent.clone()
        },
        ..input.clone()
    };
    let goal_cards: Vec<_> = rule0(&accepted)
        .into_iter()
        .filter(|s| s.target_workout_id.is_none())
        .collect();
    assert!(!goal_cards.is_empty());
    assert!(
        !goal_cards
            .iter()
            .any(|s| matches!(s.action, Some(SuggestionAction::StoreGoal { .. }))),
        "{:?}",
        goal_cards.iter().map(|s| &s.reason).collect::<Vec<_>>()
    );
}

#[test]
fn shift_later_records_an_away_period_already_under_way_at_its_full_extent_so_no_away_card_follows_accept(
) {
    // A 10-day layoff to 16 Mar and a holiday from 17 Mar, which has begun, to 25 Mar.
    let layoff = layoff(10);
    let holiday = DateStretch::new(d(2027, 3, 17), d(2027, 3, 25));
    let plan = plan_of(PlanType::Base);
    let input = input(
        &plan,
        history(Some(layoff)),
        &[period(holiday.first, holiday.last)],
        None,
        None,
        None,
        today(),
    );

    let proposal = propose_option(&input, RealignOption::ShiftLater);

    let shifted = proposal.shifted().expect("shifted workouts");
    assert!(
        proposal.intent.away_stretches.contains(&holiday),
        "{:?}",
        proposal.intent.away_stretches
    );
    let accepted = AnalysisInput {
        plan: Some(shifted.clone()),
        plan_intent: proposal.intent.clone(),
        plan_basis: Some(proposal.basis.clone()),
        ..input.clone()
    };
    assert_eq!(
        Vec::<String>::new(),
        rules_engine::analyse(&accepted)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::AWAY)
            .map(|s| s.reason)
            .collect::<Vec<_>>()
    );
}

#[test]
fn shift_later_is_judged_by_the_basis_its_record_stores_todays_so_the_plan_it_writes_gives_no_rule_1_card(
) {
    let layoff = layoff(10);
    let plan = plan_of(PlanType::Base);
    let history = history(Some(layoff));
    let basis = todays_basis(&history);
    let input = input(
        &plan,
        history,
        &[],
        None,
        Some(basis.clone()),
        None,
        today(),
    );

    let proposal = propose_option(&input, RealignOption::ShiftLater);

    assert_eq!(basis, proposal.basis, "today's, not the replaced record's");
    let shifted = proposal.shifted().expect("shifted workouts");
    let accepted = AnalysisInput {
        plan: Some(shifted.clone()),
        plan_intent: proposal.intent.clone(),
        plan_basis: Some(proposal.basis.clone()),
        ..input.clone()
    };
    let rule1: Vec<_> = rules_engine::analyse(&accepted)
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::rule(1))
        .collect();
    assert_eq!(
        proposal.acceptable(),
        rule1.is_empty(),
        "{:?}: {:?}",
        proposal.failing_checks,
        rule1.iter().map(|s| &s.reason).collect::<Vec<_>>()
    );
}

#[test]
fn ac_229_shift_later_eases_what_lands_on_a_limited_day_moves_a_long_run_off_an_away_day_and_caps_the_away_window(
) {
    // A 10-day layoff shifts 18-24 Mar onto 1-7 Apr; 1 Apr is away, and 6 Apr limited to 30 minutes.
    let layoff = layoff(10);
    let plan = plan_of(PlanType::Base);
    let analysed_input = input_of(&plan);
    let analysed = analysed_input.plan.as_ref().expect("a plan");
    let shift = Duration::days(14);
    let long_day = analysed
        .workouts
        .iter()
        .find(|w| w.kind == WorkoutKind::Long && w.date >= layoff.first + Duration::days(7))
        .expect("a long run")
        .date;
    let away = DateStretch::new(long_day + shift, long_day + shift);
    let session = analysed
        .workouts
        .iter()
        .find(|w| w.kind == WorkoutKind::Quality && w.date + shift > away.last)
        .expect("a session");
    let limited_day = session.date + shift;
    let periods = [
        period(away.first, away.last),
        Period {
            first: limited_day,
            last: limited_day,
            availability: "LIMITED",
            max_minutes: Some(30),
        },
    ];
    let input = input(
        &plan,
        history(Some(layoff)),
        &periods,
        None,
        None,
        None,
        today(),
    );

    let proposal = propose_option(&input, RealignOption::ShiftLater);

    let shifted = proposal.shifted().expect("shifted workouts");
    assert_eq!(
        Vec::<String>::new(),
        shifted
            .workouts
            .iter()
            .filter(|w| w.date == away.first)
            .map(|w| w.workout.name.clone())
            .collect::<Vec<_>>()
    );
    // The long run landing on the away day moves to another day of its week.
    let week = monday_on_or_before(away.first);
    assert!(
        shifted
            .workouts
            .iter()
            .any(|w| w.kind == WorkoutKind::Long && monday_on_or_before(w.date) == week),
        "{:?}",
        shifted.workouts
    );
    // The session landing on the limited day becomes one easy step within its cap.
    let on_limited: Vec<_> = shifted
        .workouts
        .iter()
        .filter(|w| w.date == limited_day)
        .collect();
    assert_eq!(1, on_limited.len());
    let on_limited = on_limited[0];
    assert_eq!(WorkoutKind::Easy, on_limited.kind);
    let steps = &on_limited.workout.doc.as_ref().expect("a doc").steps;
    assert_eq!(1, steps.len());
    assert!(
        proposal
            .limited_spans
            .iter()
            .map(|(s, cap)| (s.first, *cap))
            .any(|pair| pair == (limited_day, Some(30 * 60))),
        "{:?}",
        proposal.limited_spans
    );
    assert!(proposal.acceptable(), "{:?}", proposal.failing_checks);
}

/// The Kotlin's second date is `LocalDate.of(999_999_999, 12, 31)`, `java.time`'s last; chrono's last
/// date, [`NaiveDate::MAX`], stands in for it.
#[test]
fn ac_139_a_race_date_past_30_plan_weeks_even_the_last_date_there_is_is_refused_at_once_with_no_preview(
) {
    let far = next_or_same(
        monday_on_or_before(tomorrow()) + Duration::weeks(30),
        Weekday::Sat,
    );

    for race in [far, NaiveDate::MAX] {
        let started = Instant::now();
        let proposal = propose_race(&input_of(&race_plan()), race);
        assert!(started.elapsed() < StdDuration::from_secs(5), "{race}");

        assert!(proposal.plan().is_none());
        assert_eq!(Some(race), proposal.race_date, "kept to edit");
        assert_eq!(
            1,
            proposal.failing_checks.len(),
            "{:?}",
            proposal.failing_checks
        );
        assert!(
            proposal.failing_checks[0].starts_with(&format!(
                "The race date {} makes a",
                format_display_date(race)
            )),
            "{:?}",
            proposal.failing_checks
        );
        assert!(!proposal.acceptable());
    }
}

#[test]
fn ac_140_a_race_moved_from_too_close_to_10_weeks_out_previews_and_can_be_accepted() {
    let close = next_or_same(
        monday_on_or_before(tomorrow()) + Duration::weeks(4),
        Weekday::Sat,
    );
    let input = input_of(&race_plan());
    let too_close = propose_race(&input, close);
    assert!(!too_close.acceptable());

    let later = Realigner::propose(
        &input,
        Some(close + Duration::weeks(6)),
        too_close.option,
        false,
        None,
    );

    assert!(later.plan().is_some());
    assert!(later.acceptable(), "{:?}", later.failing_checks);
}
