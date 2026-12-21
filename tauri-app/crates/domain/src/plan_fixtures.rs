//! Synthetic plan requests and plan measurements shared by the generator tests: a mirror of the
//! `PlanFixtures` object in `PlanFixtures.kt` (test-only, as in the Kotlin: the object lives in the
//! test source set).
//!
//! Mirroring conventions (the batch-40 precedent): the object's `val` members become functions —
//! [`today`], [`start`], [`five_k_anchor`] — and its named-default parameters become explicit
//! arguments in the Kotlin file's own order, the defaults documented per function. Kotlin's
//! `java.time.DayOfWeek` and `kotlinx.datetime.DayOfWeek` pair collapses to [`chrono::Weekday`]:
//! the `valueOf(name)` conversion is the identity, and the stored weekday fields are `DayNum`
//! (`Weekday::num_days_from_monday`, `Mon = 0 .. Sun = 6`). The top-level `withBasis` extension
//! functions become [`request_with_basis`] and [`spec_with_basis`]; `withLongRecentRun` becomes
//! [`with_long_recent_run`].

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::ops::RangeInclusive;

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::analysis_input::AnalysisInput;
use crate::anchor::{anchor_vdot, AnchorCandidate, AnchorSource};
use crate::availability::{Availability, DayAvailability};
use crate::calendar_span::CalendarSpan;
use crate::constants::{FIVE_K_M, METERS_PER_MILE, SECONDS_PER_MINUTE, TEN_K_M};
use crate::daniels_bands;
use crate::hard_days::WorkoutKind;
use crate::num::kotlin_round;
use crate::plan_availability::PlanAvailability;
use crate::plan_generator::{self, DayNum, GeneratedPlan};
use crate::plan_goal::{PlanGoalInput, RecoveryRace};
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::plan_workout::PlanWorkout;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule::{
    baseline_run, per_run_limit, per_session_step, rounding_unit, volume_step, ProgressionBasis,
};
use crate::revisable::Revisable;
use crate::rules_engine;
use crate::run_spike_guard::{self, RunVolume};
use crate::suggestion::Suggestion;
use crate::training_method::{DanielsMethod, MethodBands, MethodId, SinglesMethod, TrainingMethod};
use crate::vdot;
use crate::volume_math;
use crate::workout_classifier;
use crate::workout_encoder;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
    VolumeUnit, WorkoutDoc, Zone,
};

/// A Wednesday, so the default start is the following Monday, as the Kotlin `TODAY`.
pub fn today() -> NaiveDate {
    NaiveDate::from_ymd_opt(2027, 3, 3).expect("a real date")
}

/// A 25:00 5 km, entered by hand, as the Kotlin `FIVE_K_ANCHOR`.
pub fn five_k_anchor() -> AnchorCandidate {
    AnchorCandidate {
        source: AnchorSource::Manual,
        date: today() - Duration::days(10),
        distance_m: FIVE_K_M,
        time_sec: 1500.0,
        activity_id: None,
    }
}

const EPSILON: f64 = 1e-6;

/// The runs a request's basis holds for the spike guard when `recent_longest_run` is its recent
/// longest run: that run, on the last day the app reads a recent longest run from (the Sunday
/// before [`today`]'s week), as the app's recent runs would hold it; none without one, as the
/// Kotlin `recentRuns`.
pub fn recent_runs(recent_longest_run: Option<f64>) -> Vec<RunVolume> {
    match recent_longest_run {
        Some(volume) => vec![RunVolume {
            date: previous_or_same(today(), Weekday::Mon) - Duration::days(1),
            volume,
        }],
        None => vec![],
    }
}

/// A history whose long run, `athlete_longest_run`, is 25 days before `start`, near the edge of
/// the spike guard's 30-day window, with three runs since, each short enough that 1.3 times one
/// is under `method`'s shortest run: read without the plan's own runs, a day of week 1 whose
/// window has lost the long run would allow no run at all, as the Kotlin `edgeHistory`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn edge_history(method: &TrainingMethod, start: NaiveDate) -> Vec<RunVolume> {
    let short = method.easy_run_minimum() * 0.7;
    let mut runs = vec![RunVolume {
        date: start - Duration::days(25),
        volume: athlete_longest_run(method),
    }];
    for days in [20, 13, 6] {
        runs.push(RunVolume {
            date: start - Duration::days(days),
            volume: short,
        });
    }
    runs
}

/// A ceiling every fixture plan fits under, in either unit, as the Kotlin `GENEROUS_CEILING`.
pub const GENEROUS_CEILING: f64 = plan_generator::LARGEST_CEILING;

/// The default start: the Monday after [`today`], as the Kotlin `START`.
pub fn start() -> NaiveDate {
    plan_request_validator::default_start_date(today())
}

/// Both methods, for `@MethodSource("com.runningcoach.testing.PlanFixtures#methods")`, as the
/// Kotlin `methods`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn methods() -> Vec<TrainingMethod> {
    vec![
        TrainingMethod::Daniels(DanielsMethod::default()),
        TrainingMethod::Singles(SinglesMethod::default()),
    ]
}

/// `day` of week `week` from `monday`, the default start's Monday unless given, as the Kotlin
/// `day`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn day(week: i32, day_of_week: Weekday, monday: NaiveDate) -> NaiveDate {
    next_or_same(monday + Duration::weeks(week as i64), day_of_week)
}

// A marathon-capable athlete, so every grid case (3-7 runs, 10K to marathon) has a fitting
// ceiling, as the Kotlin private constants.
const CURRENT_MILES: f64 = 60.0;
const LONGEST_MILES: f64 = 18.0;
const CURRENT_MINUTES: f64 = 420.0;
const LONGEST_MINUTES: f64 = 120.0;

/// A marathon-capable athlete's current weekly volume in `method`'s unit, as the Kotlin
/// `athleteVolume`.
pub fn athlete_volume(method: &TrainingMethod) -> f64 {
    match method.volume_unit() {
        VolumeUnit::DistanceM => CURRENT_MILES * METERS_PER_MILE,
        VolumeUnit::TimeSec => CURRENT_MINUTES * (SECONDS_PER_MINUTE as f64),
    }
}

/// That athlete's recent longest run in `method`'s unit, as the Kotlin `athleteLongestRun`.
pub fn athlete_longest_run(method: &TrainingMethod) -> f64 {
    match method.volume_unit() {
        VolumeUnit::DistanceM => LONGEST_MILES * METERS_PER_MILE,
        VolumeUnit::TimeSec => LONGEST_MINUTES * (SECONDS_PER_MINUTE as f64),
    }
}

/// A request for an athlete running `miles` a week, with no recent run, at the default ceiling,
/// starting on `start_day` of the default start's week (a later weekday opens with a lead-in; the
/// race date stays). For a time method a mile is the method's per-session step: a mile at the
/// anchor's easy pace, as the Kotlin `requestAtMiles`.
pub fn request_at_miles(
    method: &TrainingMethod,
    miles: i32,
    weeks: i32,
    runs_per_week: i32,
    race_distance_m: f64,
    start_day: Weekday,
) -> PlanRequest {
    let bands = method
        .bands(anchor_vdot(&five_k_anchor()))
        .expect("the anchor's VDOT derives bands");
    let mile = per_session_step(method.volume_unit(), Some(bands.e.fast_sec_per_mi));
    let start = next_or_same(
        plan_request_validator::default_start_date(today()),
        start_day,
    );
    let request = request(
        method,
        weeks,
        runs_per_week,
        &BTreeSet::new(),
        Weekday::Sun,
        race_distance_m,
        Weekday::Sat,
        None,
        Some(five_k_anchor()),
        Some(miles as f64 * mile),
        None,
        None,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    let request = PlanRequest {
        start_date: Some(start),
        ..request
    };
    PlanRequest {
        volume_ceiling: plan_request_validator::default_ceiling(&request),
        ..request
    }
}

/// A request whose race falls on `race_day` of week `weeks` from the default start; a `plan_type`
/// other than RACE has no race date and runs `base_weeks` (Base), the Maintenance weeks or the
/// recovery from `post_race` with its `v_race` instead, as the Kotlin `request`.
///
/// The Kotlin defaults are `weeks = 12`, `runs_per_week = 5`, `unavailable_days = emptySet()`,
/// `long_run_day = SUNDAY`, `race_distance_m = TEN_K_M`, `race_day = SATURDAY`,
/// `ceiling = GENEROUS_CEILING`, `anchor = FIVE_K_ANCHOR`, `current_volume = GENEROUS_CEILING`,
/// `recent_longest_run = null`, `down_week_every = null`, `availability = PlanAvailability.NONE`,
/// `limited_weekdays = emptyMap()`, `plan_type = RACE`, `base_weeks = null` (the validator's
/// `DEFAULT_BASE_WEEKS`), `post_race = null`, `v_race = null`.
#[allow(clippy::too_many_arguments)]
pub fn request(
    method: &TrainingMethod,
    weeks: i32,
    runs_per_week: i32,
    unavailable_days: &BTreeSet<Weekday>,
    long_run_day: Weekday,
    race_distance_m: f64,
    race_day: Weekday,
    ceiling: Option<f64>,
    anchor: Option<AnchorCandidate>,
    current_volume: Option<f64>,
    recent_longest_run: Option<f64>,
    down_week_every: Option<i32>,
    availability: &PlanAvailability,
    limited_weekdays: &BTreeMap<Weekday, Option<i32>>,
    plan_type: PlanType,
    base_weeks: Option<i32>,
    post_race: Option<RecoveryRace>,
    v_race: Option<f64>,
) -> PlanRequest {
    let start = plan_request_validator::default_start_date(today());
    let race_date = next_or_same(start + Duration::weeks((weeks - 1) as i64), race_day);
    PlanRequest {
        name: "Test Runner plan".to_string(),
        method: method.clone(),
        anchor,
        goal: PlanGoalInput::of(
            plan_type,
            Some(race_date),
            race_distance_m,
            base_weeks.unwrap_or(plan_request_validator::DEFAULT_BASE_WEEKS),
            post_race,
            v_race,
        ),
        start_date: None,
        runs_per_week,
        unavailable_days: unavailable_days
            .iter()
            .map(|day| day.num_days_from_monday() as DayNum)
            .collect(),
        long_run_day: long_run_day.num_days_from_monday() as DayNum,
        volume_ceiling: ceiling,
        today: today(),
        basis: ProgressionBasis {
            current_volume,
            recent_longest_run,
            recent_runs: recent_runs(recent_longest_run),
            ..Default::default()
        },
        goal_time_sec: None,
        down_week_every,
        availability: availability.clone(),
        limited_weekdays: limited_weekdays
            .iter()
            .map(|(day, cap)| (day.num_days_from_monday() as DayNum, *cap))
            .collect(),
        distance_unit: DistanceUnit::MI,
        anchor_projected: false,
    }
}

/// The marathon-capable athlete's Post-race request after a `race_distance_m` race on `race_date`,
/// the day before `start` by default, with that athlete's volume as V_race and no ceiling, as the
/// plan builder sends it (SPEC AC 108). The race is among the athlete's recent runs, as the app
/// reads a race already run, as the Kotlin `postRaceRequest`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn post_race_request(
    method: &TrainingMethod,
    race_distance_m: f64,
    start: NaiveDate,
    runs_per_week: i32,
    race_date: NaiveDate,
) -> PlanRequest {
    let request = request(
        method,
        12,
        runs_per_week,
        &BTreeSet::new(),
        Weekday::Sun,
        TEN_K_M,
        Weekday::Sat,
        None,
        None,
        None,
        Some(athlete_longest_run(method)),
        None,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::PostRace,
        None,
        Some(RecoveryRace {
            race_date,
            race_distance_m,
        }),
        Some(athlete_volume(method)),
    );
    let request = PlanRequest {
        start_date: Some(start),
        ..request
    };
    let mut recent = recent_runs(Some(athlete_longest_run(method)));
    recent.push(RunVolume {
        date: race_date,
        volume: race_volume(method, race_distance_m),
    });
    PlanRequest {
        basis: ProgressionBasis {
            recent_runs: recent,
            ..request.basis.clone()
        },
        ..request
    }
}

/// A race of `distance_m` as `method` measures a run: its distance, or its time at the fixture
/// anchor's VDOT, as the Kotlin `raceVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
fn race_volume(method: &TrainingMethod, distance_m: f64) -> f64 {
    match method.volume_unit() {
        VolumeUnit::DistanceM => distance_m,
        VolumeUnit::TimeSec => vdot::race_time_sec(anchor_vdot(&five_k_anchor()), distance_m)
            .expect("the anchor's VDOT races a real distance"),
    }
}

/// The marathon-capable athlete's request: `runs` a week on the weekdays not `unavailable`,
/// `weeks` weeks to a race on `race_day`, the ceiling `ceiling_factor` × their volume (capped at
/// [`GENEROUS_CEILING`]), down weeks every `down_week_every` or Off, and the given `availability`
/// and `limited_weekdays`, as the Kotlin `athleteRequest`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code, clippy::too_many_arguments)]
pub fn athlete_request(
    method: &TrainingMethod,
    runs: i32,
    weeks: i32,
    ceiling_factor: f64,
    down_week_every: Option<i32>,
    availability: &PlanAvailability,
    limited_weekdays: &BTreeMap<Weekday, Option<i32>>,
    unavailable: &BTreeSet<Weekday>,
    race_day: Weekday,
    long_run_day: Weekday,
) -> PlanRequest {
    request(
        method,
        weeks,
        runs,
        unavailable,
        long_run_day,
        TEN_K_M,
        race_day,
        Some((ceiling_factor * athlete_volume(method)).min(GENEROUS_CEILING)),
        None,
        Some(athlete_volume(method)),
        Some(athlete_longest_run(method)),
        down_week_every,
        availability,
        limited_weekdays,
        PlanType::Race,
        None,
        None,
        None,
    )
}

/// `steps` with every pace at the whole seconds its workout text writes (`9:21/mi-10:24/mi`), as
/// intervals.icu reads the workout back (QA-3), as the Kotlin `atWirePaces`.
pub fn at_wire_paces(steps: &[StepNode]) -> Vec<StepNode> {
    steps
        .iter()
        .map(|node| match node {
            StepNode::Repeat(block) => StepNode::Repeat(RepeatBlock {
                reps: block.reps,
                // Kotlin's `atWirePaces(node.steps).map { it as LeafStep }`: a block's steps are
                // all leaves, so the cast is the identity and only the paces change.
                steps: block
                    .steps
                    .iter()
                    .map(|leaf| LeafStep {
                        pace: leaf.pace.as_ref().map(|band| at_wire_pace(*band)),
                        ..leaf.clone()
                    })
                    .collect(),
            }),
            StepNode::Leaf(leaf) => StepNode::Leaf(LeafStep {
                pace: leaf.pace.as_ref().map(|band| at_wire_pace(*band)),
                ..leaf.clone()
            }),
        })
        .collect()
}

fn at_wire_pace(band: PaceBand) -> PaceBand {
    let text = band.wire_text(DistanceUnit::MI);
    let mut ends = text.split('-');
    let parse = |end: &str| -> f64 {
        let mut parts = end.strip_suffix("/mi").expect("a /mi wire end").split(':');
        let minutes: f64 = parts
            .next()
            .expect("a minute count")
            .parse()
            .expect("a number of minutes");
        let seconds: f64 = parts
            .next()
            .expect("a second count")
            .parse()
            .expect("a number of seconds");
        minutes * (SECONDS_PER_MINUTE as f64) + seconds
    };
    let fast = parse(ends.next().expect("a fast end"));
    let slow = parse(ends.next().expect("a slow end"));
    PaceBand {
        fast_sec_per_mi: fast,
        slow_sec_per_mi: slow,
    }
}

/// `request`'s validated spec; the request must validate Ok, as the Kotlin `spec`.
pub fn spec(request: &PlanRequest) -> PlanSpec {
    match plan_request_validator::validate(request) {
        PlanValidation::Ok { spec } => spec,
        other => panic!("the request does not validate Ok: {other:?}"),
    }
}

/// The plan for `request` as the plan builder generates it: validated, which it must be Ok, then
/// generated, as the Kotlin `generate`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn generate(request: &PlanRequest) -> GeneratedPlan {
    plan_generator::generate(&spec(request)).expect("a validated request generates a plan")
}

/// The plan for `request` and the plan for the same spec without its availability, as the Kotlin
/// `plans`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn plans(request: &PlanRequest) -> (GeneratedPlan, GeneratedPlan) {
    let spec = spec(request);
    (
        plan_generator::generate(&spec).expect("a validated request generates a plan"),
        plan_generator::generate(&PlanSpec {
            availability: PlanAvailability::none(),
            ..spec.clone()
        })
        .expect("a validated request generates a plan"),
    )
}

/// `block` on `request`'s spec started on each weekday of the default start's week, validated as
/// the builder would, as a plan without a race needs: its weeks depend on its lead-in, as the
/// Kotlin `forEachValidatedStartWeekday`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn for_each_validated_start_weekday(request: &PlanRequest, block: impl Fn(&PlanSpec)) {
    for weekday in [
        Weekday::Mon,
        Weekday::Tue,
        Weekday::Wed,
        Weekday::Thu,
        Weekday::Fri,
        Weekday::Sat,
        Weekday::Sun,
    ] {
        block(&spec(&PlanRequest {
            start_date: Some(day(0, weekday, start())),
            ..request.clone()
        }));
    }
}

/// Every date of `ranges` at `availability`, with `cap_sec` for a LIMITED day, as the Kotlin
/// `away`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn away(
    ranges: &[RangeInclusive<NaiveDate>],
    availability: Availability,
    cap_sec: Option<i32>,
) -> PlanAvailability {
    let mut days = HashMap::new();
    for range in ranges {
        let mut date = *range.start();
        while date <= *range.end() {
            days.insert(
                date,
                DayAvailability {
                    availability,
                    cap_sec,
                },
            );
            date += Duration::days(1);
        }
    }
    PlanAvailability {
        days,
        earlier_stretches: vec![],
        earlier_v_pre: HashMap::new(),
    }
}

/// The validated spec of a `weeks`-week `method` plan for an athlete at `current` with a `longest`
/// recent run and, when `edited`, a hand-typed current volume, as the Kotlin `rampSpec`.
///
/// The Kotlin default `method` is `DanielsMethod()`.
pub fn ramp_spec(
    current: f64,
    longest: Option<f64>,
    runs: i32,
    ceiling: f64,
    weeks: i32,
    method: &TrainingMethod,
    edited: bool,
) -> PlanSpec {
    let request = request(
        method,
        weeks,
        runs,
        &BTreeSet::new(),
        Weekday::Sun,
        TEN_K_M,
        Weekday::Sat,
        Some(ceiling),
        Some(five_k_anchor()),
        Some(current),
        longest,
        None,
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    spec(&request_with_basis(&request, |basis| ProgressionBasis {
        current_volume_edited: edited,
        ..basis.clone()
    }))
}

/// `request`'s minimum ceiling on the validator's grid; the request must have one, as the Kotlin
/// `minimumCeiling`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn minimum_ceiling(request: &PlanRequest) -> f64 {
    let generous = PlanRequest {
        volume_ceiling: Some(GENEROUS_CEILING),
        ..request.clone()
    };
    plan_request_validator::minimum_ceiling(&spec(&generous))
        .unwrap_or_else(|| panic!("No ceiling fits {request:?}"))
}

/// `block` on `base`, a Monday-start spec, and on `base` started each later weekday of its first
/// week, Tuesday to Sunday, so the plan opens with a partial lead-in week. The copies bypass the
/// validator, as the Kotlin `forEachStartWeekday`.
pub fn for_each_start_weekday(base: &PlanSpec, block: impl Fn(&PlanSpec)) {
    assert_eq!(
        base.start_date.weekday(),
        Weekday::Mon,
        "Base start {} is not a Monday",
        base.start_date
    );
    for day in [
        Weekday::Mon,
        Weekday::Tue,
        Weekday::Wed,
        Weekday::Thu,
        Weekday::Fri,
        Weekday::Sat,
        Weekday::Sun,
    ] {
        block(&PlanSpec {
            start_date: next_or_same(base.start_date, day),
            ..base.clone()
        });
    }
}

/// The plan for `request` with its ceiling set to `ceiling_factor` × the plan's minimum ceiling,
/// as the Kotlin `plan`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn plan(request: &PlanRequest, ceiling_factor: f64) -> GeneratedPlan {
    let request = PlanRequest {
        volume_ceiling: Some(minimum_ceiling(request) * ceiling_factor),
        ..request.clone()
    };
    plan_generator::generate(&spec(&request)).expect("a plan at a fitting ceiling generates")
}

/// The plan for `request` at the absolute weekly `ceiling`, as the Kotlin `planAt`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn plan_at(request: &PlanRequest, ceiling: f64) -> GeneratedPlan {
    let request = PlanRequest {
        volume_ceiling: Some(ceiling),
        ..request.clone()
    };
    plan_generator::generate(&spec(&request)).expect("a plan at the ceiling generates")
}

/// A generated leaf's zone as `WorkoutClassifier.leafZone` reads it back; null when the leaf has
/// no pace or a pace outside `bands`, such as the race band, as the Kotlin `zoneOf`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn zone_of(leaf: &LeafStep, bands: &MethodBands) -> Option<Zone> {
    match &leaf.pace {
        None => None,
        Some(pace) => {
            if bands.all().contains(pace) {
                Some(workout_classifier::leaf_zone(leaf))
            } else {
                None
            }
        }
    }
}

/// Volume in `unit` of `workout`'s leaves in `zone`, as the Kotlin `zoneVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn zone_volume(
    workout: &PlannedWorkout,
    zone: Zone,
    bands: &MethodBands,
    unit: VolumeUnit,
) -> f64 {
    WorkoutDoc {
        steps: workout.steps.clone(),
    }
    .leaves()
    .iter()
    .filter(|leaf| zone_of(leaf, bands) == Some(zone))
    .map(|leaf| leaf.volume(unit, false))
    .sum()
}

/// `workout`'s leaves in execution order, as the Kotlin `leaves`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn leaves(workout: &PlannedWorkout) -> Vec<LeafStep> {
    WorkoutDoc {
        steps: workout.steps.clone(),
    }
    .leaves()
}

/// `workout`'s volume in `unit` summed from its leaves, repeats expanded, independently of the
/// generator's figure, as the Kotlin `stepVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn step_volume(workout: &PlannedWorkout, unit: VolumeUnit) -> f64 {
    leaves(workout)
        .iter()
        .map(|leaf| leaf.volume(unit, false))
        .sum()
}

/// The per-run guard (2a AC 56) of each of `plan`'s weeks, from its spec and steps:
/// `ProgressionRule.perRunLimit` of the spec's recent-run baseline and the longest run of the full
/// weeks before it. A down week counts as the week it replaced, as `off`, the same spec with down
/// weeks Off, holds it (SPEC AC 95, 99); the lead-in never counts, as the Kotlin `perRunGuards`.
// The Kotlin default `off` is `plan` itself.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn per_run_guards(plan: &GeneratedPlan, off: &GeneratedPlan) -> Vec<f64> {
    let spec = &plan.spec;
    let method = &spec.method;
    let unit = method.volume_unit();
    let step = per_session_step(unit, Some(plan.bands.e.fast_sec_per_mi));
    let baseline = baseline_run(
        spec.basis.recent_longest_run,
        spec.current_volume,
        spec.runs_per_week,
        spec.basis.current_volume_edited,
        volume_step(unit),
        method.easy_run_minimum(),
    );
    let mut earlier = 0.0;
    plan.weeks
        .iter()
        .map(|week| {
            let guard = per_run_limit(baseline, earlier, step);
            let source = if week.down_week { off } else { plan };
            let runs: Vec<&PlannedWorkout> = source
                .workouts
                .iter()
                .filter(|w| w.week_index == week.index && w.kind != WorkoutKind::Race)
                .collect();
            if week.index >= spec.lead_in_weeks() {
                let longest = runs
                    .iter()
                    .map(|run| step_volume(run, unit))
                    .reduce(f64::max)
                    .unwrap_or(0.0);
                earlier = earlier.max(longest);
            }
            guard
        })
        .collect()
}

/// `target`, a full week's progression target, as a Daniels plan holds it (`DanielsBands`): a plan
/// of under 4 runs stays under the Upper band, or at its current volume once in it, and no run is
/// past the plan's longest run (`max_run`), so its runs hold at most that each. Every other
/// method's target as it is, as the Kotlin `bandedTarget`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn banded_target(spec: &PlanSpec, bands: &MethodBands, target: f64) -> f64 {
    if spec.method.id() != MethodId::Daniels {
        return target;
    }
    band_volume(spec, target).min(spec.runs_per_week as f64 * max_run(spec, bands))
}

/// The volume a Daniels week of `target` reads its band from: under 40 mi for a plan of under 4
/// runs not yet in it, as the Kotlin `bandVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn band_volume(spec: &PlanSpec, target: f64) -> f64 {
    if spec.runs_per_week >= daniels_bands::UPPER_SHARE_MIN_RUNS {
        return target;
    }
    let unit = rounding_unit(spec.method.volume_unit(), spec.distance_unit);
    target.min((daniels_bands::UPPER_FROM_M - unit).max(spec.current_volume))
}

/// Whether a Daniels week of `target` is in the Upper band, as the Kotlin `upperBand`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn upper_band(spec: &PlanSpec, target: f64) -> bool {
    spec.method.id() == MethodId::Daniels
        && band_volume(spec, target) >= daniels_bands::UPPER_FROM_M - 1e-6
}

/// The longest run, in whole units, a Daniels plan holds (`DanielsBands.maxRun`): 150 minutes at
/// the slow end of the E band, or the current volume's even share where that is longer, as the
/// Kotlin `maxRun`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn max_run(spec: &PlanSpec, bands: &MethodBands) -> f64 {
    let unit = rounding_unit(spec.method.volume_unit(), spec.distance_unit);
    (volume_math::whole_units(daniels_bands::pace_max_run(bands.e.slow_sec_per_mi), unit).max(
        volume_math::ceil_units(spec.current_volume / spec.runs_per_week as f64, unit),
    ) as f64)
        * unit
}

/// No plan-check finding on `plan` (SPEC AC 178), no FAIL in its pre-write checks (AC 179), and no
/// run, a session's included, past the spike guard ([`assert_no_run_spikes`]), which the checks
/// hold sessions to as advice only, as the Kotlin `assertIntentHolds`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn assert_intent_holds(plan: &GeneratedPlan) {
    let findings: Vec<String> = rules_engine::plan_checks_generated(plan, today())
        .iter()
        .filter_map(|check| check.finding.as_ref())
        .map(|finding| format!("{}: {}", finding.rule_id, finding.reason))
        .collect();
    assert!(findings.is_empty(), "AC 178 plan checks: {findings:?}");
    let failing = PlanVerifier::pre_write_generated(plan, today()).failing();
    assert!(failing.is_empty(), "AC 179 pre-write checks: {failing:?}");
    assert_no_run_spikes(plan);
}

/// Every run of `plan` but its race within 1.3 times the longest run in the 30 days before it,
/// read from the steps: the runs its basis records and, in a distance plan, a Post-race plan's
/// race, then the plan's own runs by date, as the Kotlin `assertNoRunSpikes`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn assert_no_run_spikes(plan: &GeneratedPlan) {
    let unit = plan.spec.method.volume_unit();
    let mut history =
        run_spike_guard::with_post_race(&plan.spec.basis.recent_runs, &plan.intent, unit);
    let mut runs: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.kind != WorkoutKind::Race)
        .collect();
    runs.sort_by_key(|w| w.date);
    for run in runs {
        let volume = step_volume(run, unit);
        let limit = run_spike_guard::limit(run.date, &history);
        assert!(
            limit.is_none() || volume <= limit.expect("a limit is set") + EPSILON,
            "spike guard: {} {} {} over {:?}",
            run.date,
            run.name,
            volume,
            limit
        );
        history.push(RunVolume {
            date: run.date,
            volume,
        });
    }
}

/// `plan` hand-edited so the run on `date` is `volume` in its method's unit: the workout there
/// keeps its other steps with its first step's amount changed, or an easy run is added on a day
/// without one, as the Kotlin `withRun`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn with_run(plan: &GeneratedPlan, date: NaiveDate, volume: f64) -> GeneratedPlan {
    let distance = plan.spec.method.volume_unit() == VolumeUnit::DistanceM;
    let amount = |leaf: &LeafStep| -> LeafStep {
        if distance {
            LeafStep {
                distance_m: Some(volume),
                distance_unit: Some(DistanceUnit::MI),
                ..leaf.clone()
            }
        } else {
            LeafStep {
                duration_sec: Some(kotlin_round(volume) as i32),
                ..leaf.clone()
            }
        }
    };
    let existing = plan.workouts.iter().find(|w| w.date == date);
    let steps = match existing {
        Some(workout) => {
            let first = match workout.steps.first() {
                Some(StepNode::Leaf(leaf)) => amount(leaf),
                Some(other) => panic!("a workout's first step is a leaf: {other:?}"),
                None => panic!("a workout has steps"),
            };
            let mut steps = vec![StepNode::Leaf(first)];
            steps.extend_from_slice(&workout.steps[1..]);
            steps
        }
        None => vec![StepNode::Leaf(amount(&LeafStep::new(
            Some(step_labels::EASY),
            None,
            None,
            None,
            Some(plan.bands.e),
            StepIntensity::Active,
        )))],
    };
    let day = (date - plan.spec.folder_start()).num_days() as i32;
    let run = PlannedWorkout {
        day,
        date,
        week_index: day / 7,
        kind: existing.map(|w| w.kind).unwrap_or(WorkoutKind::Easy),
        steps: steps.clone(),
        name: existing
            .map(|w| w.name.clone())
            .unwrap_or_else(|| "Easy run".to_string()),
        description: workout_encoder::encode(&steps, DistanceUnit::MI)
            .expect("a generated run encodes"),
        volume: WorkoutDoc {
            steps: steps.clone(),
        }
        .leaves()
        .iter()
        .map(|leaf| leaf.volume(plan.spec.method.volume_unit(), false))
        .sum(),
    };
    let mut workouts: Vec<PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.date != date)
        .cloned()
        .collect();
    workouts.push(run);
    workouts.sort_by_key(|w| w.day);
    GeneratedPlan {
        workouts,
        ..plan.clone()
    }
}

/// Every suggestion on `plan` as the plan builder's checks read it (`RulesEngine.planChecks`), but
/// judged with `intent`, the race on `race_date` and the athlete's `spans`, its workouts read as
/// `written`, as the Kotlin `analyse`.
// The Kotlin defaults are `race_date = plan.spec.raceDate`, `spans = emptyList()` and
// `written = plan.written()`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn analyse(
    plan: &GeneratedPlan,
    intent: PlanIntent,
    race_date: Option<NaiveDate>,
    spans: &[CalendarSpan],
    written: &[PlanWorkout],
) -> Vec<Suggestion> {
    let spec = &plan.spec;
    rules_engine::analyse(&AnalysisInput {
        today: today(),
        plan: Some(workout_classifier::classify(
            &plan.preview_folder(),
            written,
            &spec.method,
            race_date,
            &workout_classifier::labelled_paces(written),
            Some(spec.start_date),
            false,
            DistanceUnit::MI,
            false,
        )),
        method_known: true,
        runs_per_week: spec.runs_per_week,
        volume_ceiling: Some(spec.volume_ceiling),
        activities: vec![],
        activities_from: today(),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: spans.to_vec(),
        athlete_basis: spec.basis.clone(),
        plan_basis: Some(spec.basis.clone()),
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: None,
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: intent,
        revisable: Revisable::NotBuiltHere,
        realign_input: None,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    })
}

/// Week `week_index`'s volume in `unit` as planned: from its workouts' leaves, a run carrying hill
/// sprints at the whole `ProgressionRule.roundingUnit`s it was planned at, as the reps ride inside
/// them (SPEC AC 35, 112, 115), as the Kotlin `plannedWeekVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn planned_week_volume(plan: &GeneratedPlan, week_index: i32, unit: VolumeUnit) -> f64 {
    let whole = rounding_unit(unit, DistanceUnit::MI);
    plan.workouts
        .iter()
        .filter(|w| w.week_index == week_index)
        .map(|workout| {
            let volume = step_volume(workout, unit);
            if (WorkoutDoc {
                steps: workout.steps.clone(),
            }
            .leaves()
            .iter()
            .any(|leaf| leaf.has_label(step_labels::HILL_SPRINTS)))
            {
                ((volume / whole - EPSILON).ceil()) * whole
            } else {
                volume
            }
        })
        .sum()
}

/// Week `week_index`'s volume in `unit` from its workouts' leaves, as the Kotlin `weekStepVolume`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn week_step_volume(plan: &GeneratedPlan, week_index: i32, unit: VolumeUnit) -> f64 {
    plan.workouts
        .iter()
        .filter(|w| w.week_index == week_index)
        .map(|workout| step_volume(workout, unit))
        .sum()
}

/// `plan`'s normal easy run: its peak week's longest easy run, in the method's unit, from its
/// steps, as the Kotlin `normalEasy`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn normal_easy(plan: &GeneratedPlan) -> f64 {
    let unit = plan.spec.method.volume_unit();
    plan.workouts
        .iter()
        .filter(|w| w.week_index == plan.spec.peak_week_index() && w.kind == WorkoutKind::Easy)
        .map(|w| step_volume(w, unit))
        .reduce(f64::max)
        .expect("a peak week has an easy run")
}

/// A Copeland race week's budget (Copeland NSM Tables 3.3 and 3.5; the 5K's normal week, ch. 4):
/// `plan`'s normal training week, its peak, less the taper's cuts to its `normal_easy` run, the
/// race not counted; null for a race week of another shape, as the Kotlin `copelandBudget`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn copeland_budget(plan: &GeneratedPlan) -> Option<f64> {
    let cuts = plan.spec.taper().expect("a taper").race_week.easy_cuts?;
    Some(
        week_step_volume(
            plan,
            plan.spec.peak_week_index(),
            plan.spec.method.volume_unit(),
        ) - cuts.iter().sum::<f64>() * normal_easy(plan),
    )
}

/// This request with its progression basis changed by `change`, as the Kotlin `withBasis`.
pub fn request_with_basis(
    request: &PlanRequest,
    change: impl FnOnce(&ProgressionBasis) -> ProgressionBasis,
) -> PlanRequest {
    PlanRequest {
        basis: change(&request.basis),
        ..request.clone()
    }
}

/// This spec with its progression basis changed by `change`; its current volume stays
/// `PlanSpec.currentVolume`, as the Kotlin `withBasis`.
pub fn spec_with_basis(
    spec: &PlanSpec,
    change: impl FnOnce(&ProgressionBasis) -> ProgressionBasis,
) -> PlanSpec {
    PlanSpec {
        basis: change(&spec.basis),
        ..spec.clone()
    }
}

/// This spec as for a runner who ran a whole week's `currentVolume` in one run the day before it
/// starts: no run of its first weeks passes 1.3 times that, so the spike guard leaves them as
/// without it, as the Kotlin `withLongRecentRun`.
// Consumed by a later batch's generator-test mirrors; kept for parity with `PlanFixtures.kt`.
#[allow(dead_code)]
pub fn with_long_recent_run(spec: &PlanSpec) -> PlanSpec {
    let run = RunVolume {
        date: spec.start_date - Duration::days(1),
        volume: spec.current_volume,
    };
    spec_with_basis(spec, |_| ProgressionBasis {
        recent_runs: vec![run],
        ..spec.basis.clone()
    })
}

/// The date on or after `date` falling on `weekday`, as `TemporalAdjusters.nextOrSame` does.
fn next_or_same(date: NaiveDate, weekday: Weekday) -> NaiveDate {
    let days = (weekday.num_days_from_monday() + 7 - date.weekday().num_days_from_monday()) % 7;
    date + Duration::days(days as i64)
}

/// The date on or before `date` falling on `weekday`, as `TemporalAdjusters.previousOrSame` does.
fn previous_or_same(date: NaiveDate, weekday: Weekday) -> NaiveDate {
    let days = (date.weekday().num_days_from_monday() + 7 - weekday.num_days_from_monday()) % 7;
    date - Duration::days(days as i64)
}
