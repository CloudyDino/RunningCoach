//! Mirrors `TooHardSinglesPlanTest.kt`: the too-hard Realign card on a time-based Singles plan
//! (too-hard SPEC AC 12–14, TEST-2): synthetic Base plans from Monday 15 Feb 2027, five runs a week,
//! judged in seconds with a minute's rounding unit and the Singles time step; analysed on Thursday
//! 4 Mar, after two completed plan weeks.
//!
//! The Kotlin suite reads `revisable` and `realignInput` from the plan's `PlanRecord`, built for the
//! owner and applied; those live in the app crate, so [`realign_input`] holds what that record's
//! `realignInput` carries, with its `buildPeakWeek` as given.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::calendar_math::week_index_from;
use crate::constants::{LOOKBACK_WEEKS, METERS_PER_MILE, TEN_K_M};
use crate::hard_days::WorkoutKind;
use crate::new_territory;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_goal::PlanGoalInput;
use crate::plan_request_validator;
use crate::plan_type::PlanType;
use crate::progression_rule::{self, ProgressionBasis};
use crate::realign_input::RealignInput;
use crate::realigner::Realigner;
use crate::revisable::Revisable;
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_activity::RunActivity;
use crate::training_method::{SinglesMethod, TrainingMethod};
use crate::workout_classifier;
use crate::workout_model::{DistanceUnit, VolumeUnit, Zone};

const RUNS: i32 = 5;
const BEHIND: f64 = 0.7;
const UNIT: VolumeUnit = VolumeUnit::TimeSec;
const MINUTE: f64 = 60.0;

fn method() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

fn plan_start() -> NaiveDate {
    NaiveDate::from_ymd_opt(2027, 2, 15).expect("a real date")
}

fn today() -> NaiveDate {
    plan_start() + Duration::weeks(2) + Duration::days(3)
}

fn tolerance() -> f64 {
    progression_rule::rounding_tolerance(UNIT)
}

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

/// A run of `seconds`, at 10:00/mi.
fn run(date: NaiveDate, seconds: f64, id: Option<String>) -> RunActivity {
    RunActivity {
        id: id.unwrap_or_else(|| format!("a{date}")),
        start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
        r#type: Some("Run".to_string()),
        distance_m: Some(seconds / 600.0 * METERS_PER_MILE),
        moving_time_sec: Some(seconds as i32),
        elapsed_time_sec: None,
        race: false,
        paired_event_id: None,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

/// Ten steady weeks of `minutes` a week over five runs before the plan's start.
fn pre_plan(minutes: f64) -> Vec<RunActivity> {
    let mut runs = vec![];
    let mut monday = plan_start() - Duration::weeks(10);
    while monday < plan_start() {
        for day in PRE_RUN_DAYS {
            let date = monday
                + Duration::days(
                    day.num_days_from_monday() as i64
                        - monday.weekday().num_days_from_monday() as i64,
                );
            runs.push(run(date, minutes * MINUTE / RUNS as f64, None));
        }
        monday += Duration::weeks(1);
    }
    runs
}

/// `plan`'s workouts run at `share` of their time on their days before `until`.
fn followed(plan: &AnalysedPlan, share: f64, until: NaiveDate) -> Vec<RunActivity> {
    plan.workouts
        .iter()
        .filter(|w| w.date < until)
        .map(|w| run(w.date, w.volume * share, None))
        .collect()
}

fn cat(a: &[RunActivity], b: &[RunActivity]) -> Vec<RunActivity> {
    a.iter().chain(b).cloned().collect()
}

fn analysed(plan: &GeneratedPlan) -> AnalysedPlan {
    let written = plan.written();
    workout_classifier::classify(
        &plan.preview_folder(),
        &written,
        &method(),
        None,
        &workout_classifier::labelled_paces(&written),
        Some(plan.spec.start_date),
        false,
        DistanceUnit::MI,
        false,
    )
}

/// A Base plan for an athlete with `history`, from their basis then or a typed `current` volume, to
/// `ceiling` or the default.
fn plan(
    history: &[RunActivity],
    current: Option<f64>,
    ceiling: Option<f64>,
    weeks: i32,
) -> GeneratedPlan {
    let built = analytics::volume_basis(history, plan_start(), UNIT, &[], &[]);
    let basis = match current {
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
        None,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    request.goal = PlanGoalInput::Base { weeks };
    request.today = plan_start() - Duration::days(3);
    request.start_date = Some(plan_start());
    request.basis = basis;
    request.volume_ceiling = ceiling.or_else(|| plan_request_validator::default_ceiling(&request));
    plan_fixtures::generate(&request)
}

/// What the plan's record (`DtoMapping.planRecord`, built for the owner) gives `realignInput`, with
/// `build_peak_week` as stored: the record's own `Some(peak.unwrap_or(0.0))` by default. An applied,
/// owned, non-race record of this app's own plan, so `realignInput` is set when a Base plan is realignable.
fn realign_input(
    plan: &GeneratedPlan,
    build_peak_week: Option<Option<f64>>,
) -> Option<RealignInput> {
    let spec = &plan.spec;
    Realigner::realignable(PlanType::Base, Revisable::Yes).then(|| RealignInput {
        race_distance_m: None,
        run_days: plan_generator::schedule(spec)
            .run_days
            .into_iter()
            .collect(),
        long_run_day: spec.long_run_day,
        peak_ceiling: Some(spec.volume_ceiling),
        down_week_every: spec.down_week_every,
        build_peak_week: build_peak_week
            .unwrap_or_else(|| Some(spec.basis.peak_week.unwrap_or(0.0))),
    })
}

fn input(
    plan: &GeneratedPlan,
    history: &[RunActivity],
    athlete_basis: ProgressionBasis,
    record: Option<RealignInput>,
) -> AnalysisInput {
    AnalysisInput {
        today: today(),
        plan: Some(analysed(plan)),
        method_known: true,
        runs_per_week: RUNS,
        volume_ceiling: Some(plan.spec.volume_ceiling),
        activities: history.to_vec(),
        activities_from: today() - Duration::weeks(LOOKBACK_WEEKS as i64),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: None,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis,
        plan_basis: Some(plan.spec.basis.clone()),
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: Some(plan_fixtures::five_k_anchor()),
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: plan.intent.clone(),
        revisable: Revisable::Yes,
        realign_input: record,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

fn reasons(input: &AnalysisInput) -> Vec<String> {
    rules_engine::analyse(input)
        .into_iter()
        .filter(|s| s.rule_id == RuleIds::REALIGN)
        .map(|s| s.reason)
        .collect()
}

/// The too-hard card's reason for `why` (QA-12).
fn too_hard(why: &str) -> Vec<String> {
    vec![format!(
        "This plan is above your recent running: {why} Rebuild from today."
    )]
}

/// Week `i` of `plan` with its races left out.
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

#[test]
fn ac_12_r1_a_singles_week_up_to_two_time_rises_and_2_minutes_above_current_volume_passes_a_minute_more_does_not(
) {
    let plan = plan(
        &pre_plan(300.0),
        Some(300.0 * MINUTE),
        Some(400.0 * MINUTE),
        12,
    );
    let analysed = analysed(&plan);
    // Run short of the plan, but over half of it, so only the progression check can fire.
    let history = cat(&pre_plan(300.0), &followed(&analysed, BEHIND, today()));
    let step = progression_rule::per_session_step(
        UNIT,
        analysed.paces.get(&Zone::E).map(|p| p.fast_sec_per_mi),
    );
    assert!(
        step >= 5.0 * MINUTE && step % MINUTE == 0.0,
        "a whole-minute time step: {step}"
    );
    let rise = progression_rule::build_rise(RUNS, step);
    let week = week_index_from(plan_start(), today());
    let highest = max_training(&analysed, week..week + 4);
    let edge = highest - 2.0 * rise - tolerance();
    // No past-year peak, so the cap adds nothing.
    let record = realign_input(&plan, Some(Some(0.0)));
    let cards = |current: f64| {
        reasons(&input(
            &plan,
            &history,
            ProgressionBasis {
                current_volume: Some(current),
                ..Default::default()
            },
            record.clone(),
        ))
    };

    assert_eq!(Vec::<String>::new(), cards(edge), "at the edge");
    assert_eq!(Vec::<String>::new(), cards(edge + unit_volume()), "within");
    assert_eq!(
        too_hard("the plan rises faster than your recent running."),
        cards(edge - unit_volume()),
        "a minute beyond"
    );
}

#[test]
fn ac_13_a_singles_plans_remaining_peak_up_to_1_5x_the_past_year_peak_and_2_minutes_passes_a_minute_more_does_not(
) {
    let plan = plan(
        &pre_plan(300.0),
        Some(300.0 * MINUTE),
        Some(600.0 * MINUTE),
        20,
    );
    let analysed = analysed(&plan);
    let history = cat(&pre_plan(300.0), &followed(&analysed, 1.0, today()));
    let current = training(&analysed, week_index_from(plan_start(), today()));
    let highest = max_training(
        &analysed,
        week_index_from(plan_start(), today())..analysed.week_count(),
    );
    let edge = (highest - tolerance()) / new_territory::CAP_FACTOR;
    assert!(
        edge * new_territory::CAP_FACTOR > current,
        "the cap, not current volume, binds"
    );
    let record = realign_input(&plan, Some(Some(0.0)));
    let cards = |peak: f64| {
        reasons(&input(
            &plan,
            &history,
            ProgressionBasis {
                current_volume: Some(current),
                peak_week: Some(peak),
                ..Default::default()
            },
            record.clone(),
        ))
    };

    assert_eq!(Vec::<String>::new(), cards(edge), "at the edge");
    assert_eq!(
        too_hard("the plan's peak is more than 1.5 times your biggest week of the past year."),
        cards(edge - unit_volume() / new_territory::CAP_FACTOR),
        "a minute beyond"
    );
}

#[test]
fn ac_14_two_singles_weeks_at_half_their_planned_time_give_the_card_a_minute_more_in_either_does_not(
) {
    let pre = pre_plan(200.0);
    let plan = plan(&pre, None, None, 12);
    let analysed = analysed(&plan);
    let half = followed(&analysed, 0.5, today());
    let cards = |history: &[RunActivity]| {
        reasons(&input(
            &plan,
            &cat(&pre, history),
            plan.spec.basis.clone(),
            realign_input(&plan, None),
        ))
    };
    assert!(plan.spec.basis.current_volume.is_some());
    assert_eq!(
        Vec::<String>::new(),
        cards(&followed(&analysed, 1.0, today())),
        "run in full"
    );

    assert_eq!(
        too_hard("you ran about 50% of the last two weeks' plan."),
        cards(&half),
        "both at half"
    );
    for week in 0..=1i64 {
        let extra = run(
            plan_start() + Duration::weeks(week) + Duration::days(2),
            unit_volume(),
            Some(format!("extra{week}")),
        );
        assert_eq!(
            Vec::<String>::new(),
            cards(&cat(&half, &[extra])),
            "week {week} a minute above half"
        );
    }
}
