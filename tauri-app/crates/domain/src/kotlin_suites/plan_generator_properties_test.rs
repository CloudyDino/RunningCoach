//! Mirrors `PlanGeneratorPropertiesTest.kt`: plan-shape properties over a grid of methods, run
//! counts, lengths, unavailable days, long-run and race weekdays, races and ceilings. Volumes are
//! summed from each workout's steps, never read from the generator's own figures.

use std::collections::{BTreeMap, BTreeSet};
use std::ops::RangeInclusive;

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::anchor::AnchorCandidate;
use crate::availability::Availability;
use crate::constants::{
    FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, SECONDS_PER_HOUR, TEN_K_M,
};
use crate::hard_days::WorkoutKind;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures::{self, day, start, GENEROUS_CEILING};
use crate::plan_generator::{self, DayNum, GeneratedPlan};
use crate::plan_goal::PlanGoal;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::planned_week::PlanPhaseName;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::training_method::{self, DanielsMethod, MethodId, SinglesMethod, TrainingMethod};
use crate::vdot;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, StepIntensity, StepNode, VolumeUnit, Zone,
};
use crate::{daniels_bands, new_territory};

const WEEKDAYS: [Weekday; 7] = [
    Weekday::Mon,
    Weekday::Tue,
    Weekday::Wed,
    Weekday::Thu,
    Weekday::Fri,
    Weekday::Sat,
    Weekday::Sun,
];

// Days the last long run keeps clear of the race (COR-2).
const LONG_RUN_TAPER_DAYS: i64 = 6;

// Race-week easy running as a share of the peak (SPEC AC 55).
const DANIELS_RACE_WEEK_SHARE: f64 = 0.5;
const SINGLES_RACE_WEEK_SHARE: f64 = 0.6;

// Every race distance the grid plans for: each tapers its own way.
const RACE_DISTANCES: [f64; 4] = [FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M];

// Ceilings as factors of current volume: at it, well above it, and effectively none (AC 54).
const CEILING_FACTORS: [f64; 3] = [1.0, 3.0, 1e6];

const AWAY_CEILING_FACTORS: [f64; 2] = [1.0, 1e6];

const LONG_RUN_DAYS: [Weekday; 3] = [Weekday::Sun, Weekday::Wed, Weekday::Sat];

// Saturday is unavailable in the second day set, so a Saturday race lands on an unavailable weekday (AC 57).
const RACE_DAYS: [Weekday; 4] = [Weekday::Sat, Weekday::Sun, Weekday::Mon, Weekday::Tue];

const NON_RACE_STRETCHES: [&str; 3] = ["3 days on the long-run day", "7-day build week", "35 days"];
const RECOVERY_STRETCHES: [&str; 2] = [
    "7 days in recovery week 2",
    "12 days ending in recovery week 3",
];
const NON_RACE_WEEKS: i32 = 12;

// A Maintenance plan's full weeks (SPEC AC 118).
const MAINTENANCE_WEEKS: i32 = 16;

// A cap the Thursday limited weekday and the peak week's limited days take (SPEC AC 197).
const THIRTY_MINUTES_SEC: i32 = 1800;
const FORTY_FIVE_MINUTES_SEC: i32 = 2700;

fn off_days() -> Vec<Vec<Weekday>> {
    vec![vec![], vec![Weekday::Wed, Weekday::Sat]]
}

fn day_num(day: Weekday) -> DayNum {
    day.num_days_from_monday()
}

fn date_day(date: NaiveDate) -> DayNum {
    date.weekday().num_days_from_monday()
}

/// The first `day` on or after `date`, as `TemporalAdjusters.nextOrSame`.
fn next_or_same(date: NaiveDate, day: Weekday) -> NaiveDate {
    let ahead = (day_num(day) + 7 - date_day(date)) % 7;
    date + Duration::days(ahead as i64)
}

fn days_between(from: NaiveDate, to: NaiveDate) -> i64 {
    (to - from).num_days()
}

fn days(first: NaiveDate, count: i64) -> RangeInclusive<NaiveDate> {
    first..=first + Duration::days(count - 1)
}

fn d(week: i32, weekday: Weekday) -> NaiveDate {
    day(week, weekday, start())
}

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

fn quality_taper_days(id: MethodId) -> i64 {
    match id {
        MethodId::Daniels => 4,
        MethodId::Singles => 2,
    }
}

fn explicit_down_week_interval(method: &TrainingMethod) -> i32 {
    if method.id() == MethodId::Daniels {
        3
    } else {
        4
    }
}

fn max_rise(previous: f64, runs_per_week: i32, step: f64) -> f64 {
    progression_rule::allowed_after(previous, i32::MAX, runs_per_week, step) - previous
}

/// `PlanFixtures.request` with the Kotlin defaults, set by name.
#[derive(Clone)]
struct Req {
    method: TrainingMethod,
    weeks: i32,
    runs_per_week: i32,
    unavailable_days: Vec<Weekday>,
    long_run_day: Weekday,
    race_distance_m: f64,
    race_day: Weekday,
    ceiling: Option<f64>,
    anchor: Option<AnchorCandidate>,
    current_volume: Option<f64>,
    recent_longest_run: Option<f64>,
    down_week_every: Option<i32>,
    availability: PlanAvailability,
    plan_type: PlanType,
    base_weeks: Option<i32>,
}

impl Req {
    fn new(method: &TrainingMethod) -> Req {
        Req {
            method: method.clone(),
            weeks: 12,
            runs_per_week: 5,
            unavailable_days: vec![],
            long_run_day: Weekday::Sun,
            race_distance_m: TEN_K_M,
            race_day: Weekday::Sat,
            ceiling: Some(GENEROUS_CEILING),
            anchor: Some(plan_fixtures::five_k_anchor()),
            current_volume: Some(GENEROUS_CEILING),
            recent_longest_run: None,
            down_week_every: None,
            availability: PlanAvailability::none(),
            plan_type: PlanType::Race,
            base_weeks: None,
        }
    }

    /// `plan_fixtures::request`, its unavailable days set on the request: chrono's `Weekday` has
    /// no `Ord` to fill the fixture's `BTreeSet` with, so it maps them the same way here.
    fn build(&self) -> PlanRequest {
        let request = plan_fixtures::request(
            &self.method,
            self.weeks,
            self.runs_per_week,
            &BTreeSet::new(),
            self.long_run_day,
            self.race_distance_m,
            self.race_day,
            self.ceiling,
            self.anchor.clone(),
            self.current_volume,
            self.recent_longest_run,
            self.down_week_every,
            &self.availability,
            &BTreeMap::new(),
            self.plan_type,
            self.base_weeks,
            None,
            None,
        );
        PlanRequest {
            unavailable_days: self.unavailable_days.iter().map(|d| day_num(*d)).collect(),
            ..request
        }
    }
}

fn validated(request: &PlanRequest) -> PlanSpec {
    match plan_request_validator::validate(request) {
        PlanValidation::Ok { spec } => spec,
        other => panic!("Expected Ok, got {other:?}"),
    }
}

fn gen(spec: &PlanSpec) -> GeneratedPlan {
    plan_generator::generate(spec).unwrap_or_else(|e| panic!("generate failed: {e:?}"))
}

fn with_recent_runs(spec: &PlanSpec, method: &TrainingMethod) -> PlanSpec {
    let runs = plan_fixtures::edge_history(method, spec.start_date);
    plan_fixtures::spec_with_basis(spec, |b| ProgressionBasis {
        recent_runs: runs,
        ..b.clone()
    })
}

fn no_down_weeks(spec: &PlanSpec) -> PlanSpec {
    PlanSpec {
        down_week_every: None,
        ..spec.clone()
    }
}

fn start_label(spec: &PlanSpec) -> String {
    format!("start {:?}", spec.start_date.weekday())
}

/// `ceiling` is a factor of the athlete's current weekly volume.
#[derive(Clone, Debug)]
struct Case {
    method: TrainingMethod,
    runs_per_week: i32,
    weeks: i32,
    unavailable_days: Vec<Weekday>,
    long_run_day: Weekday,
    race_day: Weekday,
    race_distance_m: f64,
    ceiling: f64,
}

fn grid() -> Vec<Case> {
    let mut index = 0usize;
    let mut cases = vec![];
    for method in [daniels(), singles()] {
        for off in off_days() {
            for runs in (3..=7).filter(|r| *r as usize <= 7 - off.len()) {
                for weeks in [6, 7, 12, 18, 30] {
                    for race in RACE_DISTANCES {
                        for ceiling in CEILING_FACTORS {
                            let i = index;
                            index += 1;
                            let long_days: Vec<Weekday> = LONG_RUN_DAYS
                                .iter()
                                .copied()
                                .filter(|d| !off.contains(d))
                                .collect();
                            cases.push(Case {
                                method: method.clone(),
                                runs_per_week: runs,
                                weeks,
                                unavailable_days: off.clone(),
                                long_run_day: long_days[i % long_days.len()],
                                race_day: RACE_DAYS[i / 3 % RACE_DAYS.len()],
                                race_distance_m: race,
                                ceiling,
                            });
                        }
                    }
                }
            }
        }
    }
    cases
}

/// `case`'s request for the marathon-capable athlete, and their current volume.
fn grid_request(case: &Case) -> (PlanRequest, f64) {
    let request = Req {
        weeks: case.weeks,
        runs_per_week: case.runs_per_week,
        unavailable_days: case.unavailable_days.clone(),
        long_run_day: case.long_run_day,
        race_distance_m: case.race_distance_m,
        race_day: case.race_day,
        current_volume: Some(plan_fixtures::athlete_volume(&case.method)),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(&case.method)),
        down_week_every: case.method.default_down_week_every(),
        ..Req::new(&case.method)
    }
    .build();
    let current = request.basis.current_volume.expect("a current volume");
    (request, current)
}

// The Kotlin wraps this suite in a 120-second `assertTimeoutPreemptively`; a Rust test has no
// preemptive timeout, so the bound is left to the runner.
#[test]
fn singles_plans_with_a_wednesday_long_run_build_in_seconds_and_keep_the_spike_guard() {
    for race_distance_m in RACE_DISTANCES {
        for weeks in [6, 7, 12, 18, 30] {
            for runs in 3..=7 {
                for ceiling in CEILING_FACTORS {
                    let case = Case {
                        method: singles(),
                        runs_per_week: runs,
                        weeks,
                        unavailable_days: vec![],
                        long_run_day: Weekday::Wed,
                        race_day: Weekday::Sat,
                        race_distance_m,
                        ceiling,
                    };
                    let (request, current) = grid_request(&case);
                    let unrecorded =
                        plan_fixtures::request_with_basis(&request, |b| ProgressionBasis {
                            recent_runs: vec![],
                            ..b.clone()
                        });
                    for recorded in [&request, &unrecorded] {
                        let base = plan_fixtures::plan_at(
                            recorded,
                            (ceiling * current).min(GENEROUS_CEILING),
                        )
                        .spec;
                        plan_fixtures::for_each_start_weekday(&base, |started| {
                            let edge = with_recent_runs(started, &case.method);
                            for spec in [started.clone(), no_down_weeks(started), edge] {
                                let plan = gen(&spec);
                                let label = format!(
                                    "{race_distance_m} m {weeks} weeks: {runs} runs x{ceiling} from {}, recent {:?}",
                                    spec.start_date, spec.basis.recent_runs
                                );
                                with_context(&label, || {
                                    plan_fixtures::assert_intent_holds(&plan);
                                    assert_race_week_budget(&plan);
                                });
                            }
                        });
                    }
                }
            }
        }
    }
}

/// Runs `block`, prefixing a failure's message with `label`, as the Kotlin's rethrown `AssertionError`.
fn with_context(label: &str, block: impl FnOnce()) {
    if let Err(e) = std::panic::catch_unwind(std::panic::AssertUnwindSafe(block)) {
        let message = e
            .downcast_ref::<String>()
            .cloned()
            .or_else(|| e.downcast_ref::<&str>().map(|s| s.to_string()))
            .unwrap_or_default();
        panic!("{label}: {message}");
    }
}

#[test]
fn every_generated_plan_keeps_the_plan_shape_properties_on_every_start_weekday() {
    for case in grid() {
        with_context(&format!("{}", CaseLabel(&case)), || grid_plan_holds(&case));
    }
}

struct CaseLabel<'a>(&'a Case);

impl std::fmt::Display for CaseLabel<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let c = self.0;
        write!(
            f,
            "{:?} runs={} weeks={} off={:?} long={:?} race={:?} {} m ceiling x{}",
            c.method.id(),
            c.runs_per_week,
            c.weeks,
            c.unavailable_days,
            c.long_run_day,
            c.race_day,
            c.race_distance_m,
            c.ceiling
        )
    }
}

/// Every plan-shape property of `case`'s plan, with down weeks and without, from every start weekday.
fn grid_plan_holds(case: &Case) {
    let (request, current) = grid_request(case);
    let base =
        plan_fixtures::plan_at(&request, (case.ceiling * current).min(GENEROUS_CEILING)).spec;
    // A start after the base's Monday has the race date and full weeks of the plan started the next Monday.
    let next_monday = gen(&PlanSpec {
        start_date: base.start_date + Duration::weeks(1),
        weeks: base.weeks - 1,
        ..base.clone()
    });

    plan_fixtures::for_each_start_weekday(&base, |spec| {
        with_context(&start_label(spec), || {
            let plan = gen(spec);
            let off = gen(&no_down_weeks(spec));
            assert_plan_shape(case, &plan, current, &off);
            assert_plan_shape(case, &off, current, &off);
            assert_race_week_budget(&plan);
            assert_race_week_budget(&off);
            down_week_checks::assert_down_weeks(&plan, &off, true);
            plan_fixtures::assert_intent_holds(&plan);
            plan_fixtures::assert_intent_holds(&off);
            if spec.start_date != base.start_date {
                assert_eq!(
                    taper_and_race_weeks(&next_monday),
                    taper_and_race_weeks(&plan),
                    "AC 135 taper and race weeks"
                );
            }
            // After a long run near the edge of the spike guard's window, the plan still builds and holds.
            let edge = gen(&with_recent_runs(spec, &case.method));
            plan_fixtures::assert_intent_holds(&edge);
            assert_race_week_budget(&edge);
        });
    });
}

/// `every` is the down-week interval, None for Off; `ceiling` is a factor of the athlete's current weekly volume.
#[derive(Debug)]
struct DownWeekCase {
    method: TrainingMethod,
    every: Option<i32>,
    runs_per_week: i32,
    weeks: i32,
    race_distance_m: f64,
    ceiling: f64,
}

fn down_week_grid() -> Vec<DownWeekCase> {
    let mut index = 0usize;
    let mut cases = vec![];
    for method in plan_fixtures::methods() {
        for every in [Some(3), Some(4), Some(5), None] {
            for runs in [3, 5, 7] {
                for weeks in [9, 12, 18, 30] {
                    for race in [TEN_K_M, MARATHON_M] {
                        cases.push(DownWeekCase {
                            method: method.clone(),
                            every,
                            runs_per_week: runs,
                            weeks,
                            race_distance_m: race,
                            ceiling: CEILING_FACTORS[index % CEILING_FACTORS.len()],
                        });
                        index += 1;
                    }
                }
            }
        }
    }
    cases
}

#[test]
fn down_weeks_keep_their_placement_size_and_content_on_every_start_weekday_with_no_check_finding_or_fail_ac_194(
) {
    for case in down_week_grid() {
        let current = plan_fixtures::athlete_volume(&case.method);
        let request = Req {
            weeks: case.weeks,
            runs_per_week: case.runs_per_week,
            race_distance_m: case.race_distance_m,
            current_volume: Some(current),
            recent_longest_run: Some(plan_fixtures::athlete_longest_run(&case.method)),
            down_week_every: case.every,
            ..Req::new(&case.method)
        }
        .build();
        let base =
            plan_fixtures::plan_at(&request, (case.ceiling * current).min(GENEROUS_CEILING)).spec;

        plan_fixtures::for_each_start_weekday(&base, |spec| {
            with_context(&format!("{case:?} {}", start_label(spec)), || {
                let plan = gen(spec);
                down_week_checks::assert_down_weeks(&plan, &gen(&no_down_weeks(spec)), true);
                plan_fixtures::assert_intent_holds(&plan);
            });
        });
    }
}

/// `stretch` names one of the away stretches; `ceiling` is a factor of the athlete's current weekly
/// volume. A Base plan runs `weeks` full weeks; a Post-race plan recovers from a marathon the day
/// before the default start. With `down_weeks` the plan has an explicit down-week interval, else none.
#[derive(Debug)]
struct AwayCase {
    method: TrainingMethod,
    runs_per_week: i32,
    weeks: i32,
    stretch: &'static str,
    ceiling: f64,
    plan_type: PlanType,
    down_weeks: bool,
}

const AWAY_STRETCH_NAMES: [&str; 11] = [
    "none",
    "2 days",
    "3 days on the long-run day",
    "7-day build week",
    "back-to-back 3 + 4 days",
    "3 days in the first taper week",
    "7 days ending 3 days before race day",
    "the lead-in's long-run day",
    "35 days",
    // A marathon's recovery runs to the Sunday of week 4: these stretches' return windows lie inside it.
    "7 days in recovery week 2",
    "12 days ending in recovery week 3",
];

fn away_stretches(
    name: &str,
    first_taper_week: i32,
    race: NaiveDate,
) -> Vec<RangeInclusive<NaiveDate>> {
    match name {
        "none" => vec![],
        "2 days" => vec![days(d(3, Weekday::Tue), 2)],
        "3 days on the long-run day" => vec![days(d(3, Weekday::Fri), 3)],
        "7-day build week" => vec![days(d(4, Weekday::Mon), 7)],
        "back-to-back 3 + 4 days" => vec![days(d(3, Weekday::Wed), 3), days(d(3, Weekday::Sat), 4)],
        "3 days in the first taper week" => vec![days(d(first_taper_week, Weekday::Tue), 3)],
        "7 days ending 3 days before race day" => {
            vec![race - Duration::days(9)..=race - Duration::days(3)]
        }
        "the lead-in's long-run day" => vec![days(d(0, Weekday::Sun), 1)],
        "35 days" => vec![days(d(2, Weekday::Mon), 35)],
        "7 days in recovery week 2" => vec![days(d(1, Weekday::Mon), 7)],
        "12 days ending in recovery week 3" => vec![days(d(1, Weekday::Wed), 12)],
        other => panic!("No stretch {other}"),
    }
}

fn away_grid() -> Vec<AwayCase> {
    let mut index = 0usize;
    let mut cases = vec![];
    for method in plan_fixtures::methods() {
        for runs in [3, 5] {
            for weeks in [12, 18] {
                for stretch in AWAY_STRETCH_NAMES
                    .iter()
                    .filter(|s| !RECOVERY_STRETCHES.contains(s))
                {
                    // The 18-week plans take the method's down weeks, so a down week falls before, in and
                    // after the stretches (AC 35, 96).
                    cases.push(AwayCase {
                        method: method.clone(),
                        runs_per_week: runs,
                        weeks,
                        stretch,
                        ceiling: AWAY_CEILING_FACTORS[index % AWAY_CEILING_FACTORS.len()],
                        plan_type: PlanType::Race,
                        down_weeks: weeks == 18,
                    });
                    index += 1;
                }
            }
        }
    }
    for method in plan_fixtures::methods() {
        for runs in [3, 5] {
            for plan_type in [PlanType::Base, PlanType::Maintenance, PlanType::PostRace] {
                let stretches: Vec<&'static str> = if plan_type == PlanType::PostRace {
                    NON_RACE_STRETCHES
                        .iter()
                        .chain(RECOVERY_STRETCHES.iter())
                        .copied()
                        .collect()
                } else {
                    NON_RACE_STRETCHES.to_vec()
                };
                for stretch in stretches {
                    cases.push(AwayCase {
                        method: method.clone(),
                        runs_per_week: runs,
                        weeks: NON_RACE_WEEKS,
                        stretch,
                        ceiling: AWAY_CEILING_FACTORS[index % AWAY_CEILING_FACTORS.len()],
                        plan_type,
                        down_weeks: plan_type == PlanType::Base,
                    });
                    index += 1;
                }
            }
        }
    }
    cases
}

#[test]
fn away_stretches_keep_every_away_and_return_rule_on_every_start_weekday_with_no_check_finding_or_fail_ac_195(
) {
    for case in away_grid() {
        let current = plan_fixtures::athlete_volume(&case.method);
        let plain = if case.plan_type == PlanType::PostRace {
            plan_fixtures::post_race_request(
                &case.method,
                MARATHON_M,
                start(),
                case.runs_per_week,
                start() - Duration::days(1),
            )
        } else {
            Req {
                weeks: case.weeks,
                runs_per_week: case.runs_per_week,
                current_volume: Some(current),
                recent_longest_run: Some(plan_fixtures::athlete_longest_run(&case.method)),
                ceiling: Some((case.ceiling * current).min(GENEROUS_CEILING)),
                plan_type: case.plan_type,
                base_weeks: (case.plan_type == PlanType::Base).then_some(case.weeks),
                down_week_every: case
                    .down_weeks
                    .then(|| explicit_down_week_interval(&case.method)),
                ..Req::new(&case.method)
            }
            .build()
        };
        let plain_spec = validated(&plain);
        let stretches = away_stretches(
            case.stretch,
            plain_spec.peak_week_index() + 1,
            plain_spec.end_date(),
        );
        let request = PlanRequest {
            availability: plan_fixtures::away(&stretches, Availability::Unavailable, None),
            ..plain.clone()
        };
        let base = match plan_request_validator::validate(&request) {
            PlanValidation::Ok { spec } => spec,
            other => panic!("AC 48 {case:?}: {other:?}"),
        };

        plan_fixtures::for_each_start_weekday(&base, |spec| {
            with_context(&format!("{case:?} {}", start_label(spec)), || {
                crate::away_checks::assert_away_plan(
                    &gen(spec),
                    &gen(&PlanSpec {
                        availability: PlanAvailability::none(),
                        ..spec.clone()
                    }),
                );
            });
        });
    }
}

/// `limits` names one of the limit sets; plans use an explicit down-week interval.
#[derive(Debug)]
struct LimitedCase {
    method: TrainingMethod,
    runs_per_week: i32,
    weeks: i32,
    limits: &'static str,
}

const LIMIT_NAMES: [&str; 4] = [
    "no limited days",
    "Thursday limited to 30 min",
    "Thursday limited with no cap",
    "the peak week limited to 45 min",
];

fn limits(name: &str, peak: i32) -> (PlanAvailability, Vec<(Weekday, Option<i32>)>) {
    match name {
        "no limited days" => (PlanAvailability::none(), vec![]),
        "Thursday limited to 30 min" => (
            PlanAvailability::none(),
            vec![(Weekday::Thu, Some(THIRTY_MINUTES_SEC))],
        ),
        "Thursday limited with no cap" => (PlanAvailability::none(), vec![(Weekday::Thu, None)]),
        "the peak week limited to 45 min" => (
            plan_fixtures::away(
                &[days(d(peak, Weekday::Mon), 7)],
                Availability::Limited,
                Some(FORTY_FIVE_MINUTES_SEC),
            ),
            vec![],
        ),
        other => panic!("No limits {other}"),
    }
}

fn limited_grid() -> Vec<LimitedCase> {
    let mut cases = vec![];
    for method in plan_fixtures::methods() {
        for runs in [3, 5] {
            for weeks in [12, 18] {
                for limits in LIMIT_NAMES {
                    cases.push(LimitedCase {
                        method: method.clone(),
                        runs_per_week: runs,
                        weeks,
                        limits,
                    });
                }
            }
        }
    }
    cases
}

#[test]
fn limited_days_and_weekdays_keep_every_limited_day_rule_on_every_start_weekday_with_no_check_finding_or_fail_ac_197(
) {
    for case in limited_grid() {
        let plain = Req {
            weeks: case.weeks,
            runs_per_week: case.runs_per_week,
            current_volume: Some(plan_fixtures::athlete_volume(&case.method)),
            recent_longest_run: Some(plan_fixtures::athlete_longest_run(&case.method)),
            ceiling: Some(plan_fixtures::athlete_volume(&case.method)),
            down_week_every: Some(explicit_down_week_interval(&case.method)),
            ..Req::new(&case.method)
        }
        .build();
        let peak = validated(&plain).peak_week_index();
        let (availability, limited_weekdays) = limits(case.limits, peak);
        let request = PlanRequest {
            availability,
            limited_weekdays: limited_weekdays
                .iter()
                .map(|(day, cap)| (day_num(*day), *cap))
                .collect(),
            ..plain.clone()
        };
        let base = validated(&request);

        plan_fixtures::for_each_start_weekday(&base, |spec| {
            with_context(&format!("{case:?} {}", start_label(spec)), || {
                let plan = gen(spec);
                // A limited weekday is part of the run pattern, not a limited day (SPEC AC 233), so it stays in the plan
                // the dated limited days are measured against.
                crate::away_checks::assert_away_plan(
                    &plan,
                    &gen(&PlanSpec {
                        availability: PlanAvailability::none(),
                        ..spec.clone()
                    }),
                );
                if !limited_weekdays.is_empty() {
                    let down_weeks = |p: &GeneratedPlan| -> Vec<i32> {
                        p.weeks
                            .iter()
                            .filter(|w| w.down_week)
                            .map(|w| w.index)
                            .collect()
                    };
                    let no_limited_weekday = gen(&PlanSpec {
                        limited_weekdays: BTreeMap::new(),
                        ..spec.clone()
                    });
                    assert_eq!(
                        down_weeks(&no_limited_weekday),
                        down_weeks(&plan),
                        "AC 197 down weeks with a limited weekday"
                    );
                }
            });
        });
    }
}

/// A Base plan runs `base_weeks` full weeks; a Post-race plan recovers from a `race_distance_m` race.
#[derive(Debug)]
struct PlanTypeCase {
    method: TrainingMethod,
    runs_per_week: i32,
    plan_type: PlanType,
    base_weeks: Option<i32>,
    race_distance_m: Option<f64>,
}

fn plan_type_grid() -> Vec<PlanTypeCase> {
    let mut cases = vec![];
    for method in plan_fixtures::methods() {
        for runs in [3, 5, 7] {
            for weeks in [6, 10, 30] {
                cases.push(PlanTypeCase {
                    method: method.clone(),
                    runs_per_week: runs,
                    plan_type: PlanType::Base,
                    base_weeks: Some(weeks),
                    race_distance_m: None,
                });
            }
            cases.push(PlanTypeCase {
                method: method.clone(),
                runs_per_week: runs,
                plan_type: PlanType::Maintenance,
                base_weeks: None,
                race_distance_m: None,
            });
            for (distance, _) in post_race_checks::RECOVERY_DAYS {
                cases.push(PlanTypeCase {
                    method: method.clone(),
                    runs_per_week: runs,
                    plan_type: PlanType::PostRace,
                    base_weeks: None,
                    race_distance_m: Some(distance),
                });
            }
        }
    }
    cases
}

#[test]
fn every_plan_type_keeps_its_shape_the_method_minimum_the_per_run_guard_and_the_long_run_share_on_every_start_weekday_ac_196(
) {
    for case in plan_type_grid() {
        let method = &case.method;
        for weekday in WEEKDAYS {
            let start = next_or_same(
                plan_request_validator::default_start_date(plan_fixtures::today()),
                weekday,
            );
            with_context(&format!("{case:?} start {weekday:?}"), || {
                let request = if case.plan_type == PlanType::PostRace {
                    plan_fixtures::post_race_request(
                        method,
                        case.race_distance_m.expect("a race distance"),
                        start,
                        case.runs_per_week,
                        start - Duration::days(1),
                    )
                } else {
                    // A blank ceiling: the Base target and the Maintenance volume take their defaults (AC 113, 119).
                    let blank = PlanRequest {
                        start_date: Some(start),
                        ..Req {
                            runs_per_week: case.runs_per_week,
                            ceiling: None,
                            current_volume: Some(plan_fixtures::athlete_volume(method)),
                            recent_longest_run: Some(plan_fixtures::athlete_longest_run(method)),
                            down_week_every: Some(explicit_down_week_interval(method)),
                            plan_type: case.plan_type,
                            base_weeks: case.base_weeks,
                            ..Req::new(method)
                        }
                        .build()
                    };
                    PlanRequest {
                        volume_ceiling: plan_request_validator::default_ceiling(&blank),
                        ..blank.clone()
                    }
                };
                let spec = validated(&request);
                let plan = gen(&spec);
                let off = gen(&no_down_weeks(&spec));
                assert_plan_type_shape(&case, &plan, &off);
                match case.plan_type {
                    PlanType::Base => {
                        assert_base(&plan);
                        down_week_checks::assert_down_weeks(&plan, &off, true);
                    }
                    PlanType::Maintenance => assert_maintenance(&plan),
                    PlanType::PostRace => post_race_checks::assert_recovery_plan(&plan),
                    PlanType::Race => panic!("The plan-type axis holds no race plan"),
                }
                plan_fixtures::assert_intent_holds(&plan);
            });
        }
    }
}

fn first_leaf(workout: &PlannedWorkout) -> &LeafStep {
    match workout.steps.first() {
        Some(StepNode::Leaf(leaf)) => leaf,
        other => panic!("Not a leaf first: {other:?}"),
    }
}

fn is_run(workout: &PlannedWorkout) -> bool {
    workout.kind == WorkoutKind::Easy || workout.kind == WorkoutKind::Long
}

fn no_consecutive(weeks: &[i32]) -> bool {
    weeks.windows(2).all(|p| p[1] != p[0] + 1)
}

/// What every plan without a race keeps (AC 111, 118, 126, 196): no race, every workout from the
/// start date through the plan's last day, every full week BASE, no later-race note, every easy and
/// long run at the method minimum and within the per-run guard (`off` holds each down week's
/// replaced week), and no long run past the share in more than the method's non-consecutive
/// exceptions.
fn assert_plan_type_shape(case: &PlanTypeCase, plan: &GeneratedPlan, off: &GeneratedPlan) {
    let spec = &plan.spec;
    let method = &spec.method;
    let unit = method.volume_unit();
    assert_eq!(case.plan_type, plan.intent.plan_type);
    assert!(plan.later_race_note.is_none(), "AC 49");
    assert!(
        plan.workouts.iter().all(|w| w.kind != WorkoutKind::Race),
        "no race"
    );
    for w in &plan.workouts {
        assert!(
            spec.start_date <= w.date && w.date <= spec.end_date(),
            "AC 128 outside the plan: {w:?}"
        );
    }
    let mut sorted = plan.workouts.clone();
    sorted.sort_by_key(|w| w.day);
    assert_eq!(sorted, plan.workouts, "workouts in day order");
    let expected_phases: Vec<Option<PlanPhaseName>> = (0..spec.lead_in_weeks())
        .map(|_| None)
        .chain((0..spec.full_weeks()).map(|_| Some(PlanPhaseName::Base)))
        .collect();
    assert_eq!(
        expected_phases,
        plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
        "phases"
    );
    for w in plan.workouts.iter().filter(|w| is_run(w)) {
        assert!(
            first_leaf(w).volume(unit, false) >= method.easy_run_minimum() - 1e-6,
            "method minimum: {w:?}"
        );
    }
    let guards = plan_fixtures::per_run_guards(plan, off);
    for w in &plan.workouts {
        let guard = guards[w.week_index as usize];
        assert!(
            plan_fixtures::step_volume(w, unit) <= guard + 1e-6,
            "per-run guard {guard}: {w:?}"
        );
    }
    let share_exceeded: Vec<i32> = (spec.lead_in_weeks()..spec.weeks)
        .filter(|week| {
            let workouts: Vec<&PlannedWorkout> = plan
                .workouts
                .iter()
                .filter(|w| w.week_index == *week)
                .collect();
            let longs: Vec<&&PlannedWorkout> = workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Long)
                .collect();
            if longs.len() != 1 {
                return false;
            }
            let volumes: Vec<f64> = workouts
                .iter()
                .map(|w| plan_fixtures::step_volume(w, unit))
                .collect();
            !method.long_run_passes_share(plan_fixtures::step_volume(longs[0], unit), &volumes, 0)
        })
        .collect();
    assert!(
        share_exceeded.len() as i32 <= method.long_run_exception_allowance(),
        "long-run share exceeded in {share_exceeded:?}"
    );
    assert!(
        no_consecutive(&share_exceeded),
        "consecutive long-run share exceptions {share_exceeded:?}"
    );
}

fn has_label(workout: &PlannedWorkout, label: &str) -> bool {
    plan_fixtures::leaves(workout)
        .iter()
        .any(|leaf| leaf.has_label(label))
}

/// AC 111–117: N full weeks, each at most the smaller of the target and its level and building to
/// the last clean week; one session in exactly the quality weeks; Daniels one strides run in every
/// non-down week from week 2 and hill sprints in every non-down week from week 3 with two easy runs
/// besides the long run, their reps 2 up to 6; Singles neither. Full weeks are numbered from the
/// lead-in's end, so every start weekday is checked the same way.
fn assert_base(plan: &GeneratedPlan) {
    let spec = &plan.spec;
    let unit = spec.method.volume_unit();
    let step = progression_rule::per_session_step(unit, Some(plan.bands.e.fast_sec_per_mi));
    let levels = progression_rule::levels(
        spec.current_volume,
        spec.runs_per_week,
        step,
        spec.full_weeks(),
    );
    // A hill-sprint run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
    let volume =
        |full_week: i32| plan_fixtures::planned_week_volume(plan, spec.week_index(full_week), unit);
    let down: Vec<i32> = plan
        .weeks
        .iter()
        .filter(|w| w.down_week)
        .filter_map(|w| w.full_week)
        .collect();
    let clean: Vec<i32> = (1..=spec.full_weeks())
        .filter(|w| !down.contains(w))
        .collect();
    let full_week_of = |w: &PlannedWorkout| spec.full_week_of(w.week_index);

    for it in 1..=spec.full_weeks() {
        assert!(
            volume(it) <= spec.volume_ceiling.min(levels[(it - 1) as usize]) + 1e-6,
            "AC 112 week {it} {}",
            volume(it)
        );
    }
    for p in clean.windows(2).filter(|p| p[1] == p[0] + 1) {
        let (a, b) = (p[0], p[1]);
        assert!(
            volume(b) >= volume(a) - 1e-6,
            "AC 112 week {b} under week {a}"
        );
    }
    let last = *clean.last().expect("a clean week");
    for it in &clean {
        assert!(
            volume(last) >= volume(*it) - 1e-6,
            "AC 112 week {it} above the last"
        );
    }
    let first_quality = spec.full_weeks() / 2;
    let quality: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Quality)
        .collect();
    let quality_weeks: Vec<Option<i32>> = clean
        .iter()
        .filter(|it| **it >= first_quality && (**it - first_quality) % 2 == 0)
        .map(|it| Some(*it))
        .collect();
    assert_eq!(
        quality_weeks,
        quality.iter().map(|w| full_week_of(w)).collect::<Vec<_>>(),
        "AC 116 one session in exactly the quality weeks"
    );
    let strides: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| has_label(w, step_labels::STRIDES))
        .collect();
    let hills: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| has_label(w, step_labels::HILL_SPRINTS))
        .collect();
    match spec.method.id() {
        MethodId::Daniels => {
            // A down week may carry strides too (AC 93), at most one.
            for it in &strides {
                assert!(full_week_of(it).unwrap_or(0) >= 2, "AC 114 {it:?}");
            }
            assert_eq!(
                clean
                    .iter()
                    .filter(|w| **w >= 2)
                    .map(|w| Some(*w))
                    .collect::<Vec<_>>(),
                strides
                    .iter()
                    .map(|w| full_week_of(w))
                    .filter(|w| !w.is_some_and(|w| down.contains(&w)))
                    .collect::<Vec<_>>(),
                "AC 114 one strides run a week"
            );
            for it in &hills {
                let week = full_week_of(it);
                assert!(
                    week.unwrap_or(0) >= 3
                        && !week.is_some_and(|w| down.contains(&w))
                        && !strides.contains(it),
                    "AC 115 {it:?}"
                );
            }
            // Every non-down week from week 3 with two easy runs besides the long run carries them (AC 115).
            let two_easy = |week: i32| {
                plan.workouts
                    .iter()
                    .filter(|w| full_week_of(w) == Some(week) && w.kind == WorkoutKind::Easy)
                    .count()
                    >= 2
            };
            assert_eq!(
                clean
                    .iter()
                    .filter(|w| **w >= 3 && two_easy(**w))
                    .map(|w| Some(*w))
                    .collect::<Vec<_>>(),
                hills.iter().map(|w| full_week_of(w)).collect::<Vec<_>>(),
                "AC 115 hill weeks"
            );
            let reps: Vec<i32> = hills
                .iter()
                .map(|w| {
                    let blocks: Vec<i32> = w
                        .steps
                        .iter()
                        .filter_map(|s| match s {
                            StepNode::Repeat(block) => Some(block.reps),
                            _ => None,
                        })
                        .collect();
                    assert_eq!(1, blocks.len(), "one repeat block in {w:?}");
                    blocks[0]
                })
                .collect();
            assert_eq!(
                (0..reps.len() as i32)
                    .map(|i| (2 + i).min(6))
                    .collect::<Vec<_>>(),
                reps,
                "AC 115 reps"
            );
        }
        MethodId::Singles => assert!(strides.is_empty() && hills.is_empty(), "AC 117"),
    }
}

/// AC 118–121: 16 full weeks, no down week, each at its target min(ceiling, current volume, runs ×
/// per-run guard) within the rounding; Daniels exactly one session a week, T in odd and R in even
/// weeks, and one strides run; Singles exactly as many as a race plan's build week with the same runs.
fn assert_maintenance(plan: &GeneratedPlan) {
    let spec = &plan.spec;
    let method = &spec.method;
    let unit = method.volume_unit();
    let guards = plan_fixtures::per_run_guards(plan, plan);
    // A Singles race plan's build week with the same runs holds the sessions every Maintenance week does (AC 121).
    let build_plan = gen(&plan_fixtures::spec(
        &Req {
            runs_per_week: spec.runs_per_week,
            current_volume: Some(spec.current_volume),
            ..Req::new(method)
        }
        .build(),
    ));
    let mut by_week: BTreeMap<i32, usize> = BTreeMap::new();
    for w in build_plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Quality)
    {
        *by_week.entry(w.week_index).or_default() += 1;
    }
    let build_week_sessions = *by_week.values().max().expect("a session week");
    assert_eq!(MAINTENANCE_WEEKS, spec.full_weeks(), "AC 118");
    assert!(plan.weeks.iter().all(|w| !w.down_week), "AC 118 down weeks");
    for full_week in 1..=spec.full_weeks() {
        let index = spec.week_index(full_week);
        // A Daniels plan's band holds an Upper week's runs to 150 minutes each ([DanielsBands]).
        let expected = plan_fixtures::banded_target(
            spec,
            &plan.bands,
            spec.volume_ceiling
                .min(spec.current_volume)
                .min(spec.runs_per_week as f64 * guards[index as usize]),
        );
        let volume = plan_fixtures::week_step_volume(plan, index, unit);
        assert!(
            expected - progression_rule::rounding_tolerance(unit) - 1e-6 <= volume
                && volume <= expected + 1e-6,
            "AC 119 week {full_week} {volume}"
        );
        let sessions: Vec<&PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == index && w.kind == WorkoutKind::Quality)
            .collect();
        match method.id() {
            MethodId::Daniels => {
                let zone = if full_week % 2 == 1 { Zone::T } else { Zone::R };
                assert_eq!(1, sessions.len(), "AC 120 week {full_week} {sessions:?}");
                for it in &sessions {
                    assert!(
                        plan_fixtures::zone_volume(it, zone, &plan.bands, unit) > 0.0,
                        "AC 120 week {full_week} {it:?}"
                    );
                }
                let strides = plan
                    .workouts
                    .iter()
                    .filter(|w| w.week_index == index && has_label(w, step_labels::STRIDES))
                    .count();
                assert_eq!(1, strides, "AC 120 strides week {full_week}");
            }
            MethodId::Singles => assert_eq!(
                build_week_sessions,
                sessions.len(),
                "AC 121 week {full_week} {sessions:?}"
            ),
        }
    }
}

/// Every [WorkoutKind], date and volume in `plan`'s taper weeks and race week.
fn taper_and_race_weeks(plan: &GeneratedPlan) -> Vec<(WorkoutKind, NaiveDate, f64)> {
    let weeks: Vec<i32> = plan
        .weeks
        .iter()
        .filter(|w| w.phase == Some(PlanPhaseName::Taper))
        .map(|w| w.index)
        .collect();
    plan.workouts
        .iter()
        .filter(|w| weeks.contains(&w.week_index))
        .map(|w| (w.kind, w.date, w.volume))
        .collect()
}

/// Race week's budget, for every method and race distance: a Copeland race week (Singles 5K, 10K
/// and half; Tables 3.3 and 3.5) runs at most its normal week less its cuts, the race not counted
/// (`copeland_budget`), and no run, sessions included, longer than the normal easy run; any other
/// race week counts its race (AC 55): its runs before the race, easy runs and sessions alike, total
/// at most the taper's race-week share of the peak less the race, or are shakeouts at the method
/// minimum when the race leaves none, and no run, sessions included, is longer than the last
/// training week's longest easy run.
fn assert_race_week_budget(plan: &GeneratedPlan) {
    let spec = &plan.spec;
    let unit = spec.method.volume_unit();
    let race_week = spec.weeks - 1;
    let race = single(
        plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Race),
        "the race",
    );
    let runs: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == race_week && w.kind != WorkoutKind::Race)
        .collect();
    let peak = plan_fixtures::week_step_volume(plan, spec.peak_week_index(), unit);
    let copeland = plan_fixtures::copeland_budget(plan);
    // A race week that keeps its long run (Copeland's 5K week) runs its race in a session's place, so counts it.
    let longs: Vec<usize> = runs
        .iter()
        .enumerate()
        .filter(|(_, w)| w.kind == WorkoutKind::Long)
        .map(|(i, _)| i)
        .collect();
    let long = if longs.len() == 1 {
        Some(longs[0])
    } else {
        None
    };
    let race_counted = copeland.is_none() || long.is_some();
    let left = copeland.unwrap_or_else(|| spec.taper().expect("a taper").race_week_share * peak)
        - if race_counted {
            plan_fixtures::step_volume(race, unit)
        } else {
            0.0
        };
    let running = runs
        .iter()
        .map(|w| plan_fixtures::step_volume(w, unit))
        .kotlin_sum();
    assert!(
        running <= left.max(0.0) + 1e-6 || only_shakeouts(plan, race_week),
        "race week's {running} before the race over its budget, {left}: {runs:?}"
    );

    let last: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == race_week - 1 && w.kind != WorkoutKind::Race)
        .collect();
    let longest_easy = if copeland.is_some() {
        plan_fixtures::normal_easy(plan)
    } else {
        let easy: Vec<&PlannedWorkout> = last
            .iter()
            .copied()
            .filter(|w| w.kind == WorkoutKind::Easy)
            .collect();
        let pool = if easy.is_empty() { &last } else { &easy };
        pool.iter()
            .map(|w| plan_fixtures::step_volume(w, unit))
            .reduce(f64::max)
            .unwrap_or(0.0)
    };
    // Sessions included (taper re-review RR-3): a sharpener or session past the cap is shortened or dropped. A long run
    // race week keeps is the peak week's, as built (Singles race-week re-review RR-1).
    for (i, it) in runs.iter().enumerate() {
        if Some(i) == long {
            continue;
        }
        assert!(
            plan_fixtures::step_volume(it, unit) <= longest_easy + 1e-6,
            "race-week {it:?} longer than {longest_easy}"
        );
    }
    if let Some(i) = long {
        let run = runs[i];
        let peak_long = single(
            plan.workouts
                .iter()
                .filter(|w| w.week_index == spec.peak_week_index() && w.kind == WorkoutKind::Long),
            "the peak week's long run",
        );
        assert_eq!(
            peak_long.steps, run.steps,
            "race week's long run is the peak week's"
        );
        assert!(
            days_between(run.date, race.date)
                >= spec
                    .taper()
                    .and_then(|t| t.race_week.long_run_days_before)
                    .expect("a long-run window") as i64,
            "{run:?}"
        );
    }
}

/// The single item of `items`, as Kotlin's `single`.
fn single<'a, T: std::fmt::Debug>(items: impl Iterator<Item = &'a T>, what: &str) -> &'a T {
    let all: Vec<&T> = items.collect();
    assert_eq!(1, all.len(), "expected one {what}: {all:?}");
    all[0]
}

/// 1 when `spec` starts after its folder Monday, so week 0 is a partial lead-in week, else 0.
fn lead_in_weeks(spec: &PlanSpec) -> i32 {
    if spec.start_date.weekday() == Weekday::Mon {
        0
    } else {
        1
    }
}

fn assert_near(expected: f64, actual: f64, tolerance: f64, message: impl std::fmt::Display) {
    assert!(
        (expected - actual).abs() <= tolerance,
        "{message}: expected {expected}, actual {actual}, tolerance {tolerance}"
    );
}

/// The plan-shape properties of `plan`; `off` is the same spec with down weeks Off, which its
/// per-run guard reads.
fn assert_plan_shape(case: &Case, plan: &GeneratedPlan, current: f64, off: &GeneratedPlan) {
    let spec = &plan.spec;
    let method = &spec.method;
    let unit = method.volume_unit();
    let bands = &plan.bands;
    let race_week = spec.weeks - 1;
    let non_race: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.kind != WorkoutKind::Race)
        .collect();
    let week_volume = |week: i32| plan_fixtures::week_step_volume(plan, week, unit);
    let folder = spec.folder_start();
    let lead = lead_in_weeks(spec);
    let race_date = spec.race_date().expect("a race date");

    assert_eq!(Weekday::Mon, folder.weekday(), "AC 129 folder start");
    assert!(
        folder <= spec.start_date && folder + Duration::weeks(1) > spec.start_date,
        "AC 129 {folder} for {}",
        spec.start_date
    );
    for it in &plan.workouts {
        assert!(
            it.date >= spec.start_date,
            "AC 131 before the start: {it:?}"
        );
    }
    for it in &plan.workouts {
        assert_eq!(
            days_between(folder, it.date) as i32,
            it.day,
            "AC 131 day offset of {it:?}"
        );
    }
    let mut sorted = plan.workouts.clone();
    sorted.sort_by_key(|w| w.day);
    assert_eq!(sorted, plan.workouts, "workouts in day order");
    for it in &plan.workouts {
        assert_near(
            plan_fixtures::step_volume(it, unit),
            it.volume,
            1e-6,
            format!("reported volume of {it:?}"),
        );
    }

    let race = single(
        plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Race),
        "race",
    );
    assert_eq!(spec.race_date(), Some(race.date), "AC 56 race date");
    assert_eq!(
        race_week, race.week_index,
        "race in the week after the last training week"
    );

    for it in &non_race {
        assert!(
            !case.unavailable_days.contains(&it.date.weekday()),
            "AC 57 {:?} unavailable: {it:?}",
            it.date.weekday()
        );
    }

    // Full week 1's run days are the schedule's; the lead-in runs on those from the start date on (AC 132).
    let run_days: Vec<Weekday> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == lead)
        .map(|w| w.date.weekday())
        .collect();
    assert_eq!(
        case.runs_per_week as usize,
        run_days.len(),
        "AC 58 runs in full week 1"
    );
    let started = |week: i32, day: Weekday| {
        next_or_same(folder + Duration::weeks(week as i64), day) >= spec.start_date
    };
    for week in 0..race_week {
        let workouts: Vec<&PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == week)
            .collect();
        assert_eq!(
            run_days
                .iter()
                .copied()
                .filter(|day| started(week, *day))
                .collect::<Vec<_>>(),
            workouts
                .iter()
                .map(|w| w.date.weekday())
                .collect::<Vec<_>>(),
            "AC 58, 132 run days in week {week}"
        );
        let long_date = next_or_same(folder + Duration::weeks(week as i64), case.long_run_day);
        let long_expected = days_between(long_date, race_date) >= LONG_RUN_TAPER_DAYS
            && started(week, case.long_run_day);
        assert_eq!(
            if long_expected { 1 } else { 0 },
            workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Long)
                .count(),
            "AC 134 long runs in week {week}"
        );
    }
    for it in plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Long) {
        assert_eq!(case.long_run_day, it.date.weekday(), "AC 59 {it:?}");
    }

    // AC 18: the taper keeps the long run and quality sessions clear of the days before the race; a race week that keeps
    // its long run (Copeland's 5K week) keeps it its own number of days clear.
    let race_week_long_window = spec
        .taper()
        .and_then(|t| t.race_week.long_run_days_before)
        .map(|d| d as i64);
    for workout in &non_race {
        let days_before = days_between(workout.date, race_date);
        let long_window = race_week_long_window
            .filter(|_| workout.week_index == race_week)
            .unwrap_or(LONG_RUN_TAPER_DAYS);
        if workout.kind == WorkoutKind::Long {
            assert!(
                days_before >= long_window,
                "long run {days_before} days before the race"
            );
        }
        if workout.kind == WorkoutKind::Quality {
            assert!(
                days_before >= quality_taper_days(spec.method.id()),
                "session {days_before} days before the race"
            );
        }
    }

    for week in 0..=race_week {
        assert!(
            week_volume(week) <= spec.volume_ceiling + 1e-6,
            "AC 52 week {week} {} > {}",
            week_volume(week),
            spec.volume_ceiling
        );
    }

    // AC 61 on the longest easy or long run of each week, whatever its label; no easy run outruns the long run.
    let runs = |week: i32| -> Vec<&PlannedWorkout> {
        plan.workouts
            .iter()
            .filter(|w| w.week_index == week && is_run(w))
            .collect()
    };
    let share_exceeded = |week: i32| {
        runs(week).iter().any(|w| {
            plan_fixtures::step_volume(w, unit)
                > method.long_run_max_share() * week_volume(week) + 1e-6
        })
    };
    // A partial lead-in week takes no long-run share check (AC 134).
    let exceptions: Vec<i32> = (lead..=race_week).filter(|w| share_exceeded(*w)).collect();
    assert!(
        exceptions.len() as i32 <= method.long_run_exception_allowance(),
        "AC 61 longest-run share exceeded in {exceptions:?}"
    );
    assert!(
        no_consecutive(&exceptions),
        "AC 61 consecutive exceptions {exceptions:?}"
    );
    // Only the taper week and race week may take an exception; every other week keeps the share outright.
    assert!(
        exceptions.iter().all(|w| *w >= race_week - 1),
        "longest-run share exceeded before the taper in {exceptions:?}"
    );
    for week in 0..race_week {
        let week_runs = runs(week);
        let longs: Vec<&&PlannedWorkout> = week_runs
            .iter()
            .filter(|w| w.kind == WorkoutKind::Long)
            .collect();
        if longs.len() != 1 {
            continue;
        }
        let long = longs[0];
        for it in week_runs.iter().filter(|w| w.kind == WorkoutKind::Easy) {
            assert!(
                plan_fixtures::step_volume(it, unit)
                    <= plan_fixtures::step_volume(long, unit) + 1e-6,
                "easy run longer than the long run: {it:?}"
            );
        }
    }

    assert_ramp(plan, off, current, &week_volume);

    for workout in &plan.workouts {
        let threshold_sec = plan_fixtures::zone_volume(
            workout,
            method.threshold_zone(),
            bands,
            VolumeUnit::TimeSec,
        );
        assert!(
            threshold_sec <= method.threshold_max_sec_per_session() as f64,
            "AC 65 {threshold_sec} s of {:?} in {workout:?}",
            method.threshold_zone()
        );
    }

    assert_eq!(
        method.bands(vdot::vdot(FIVE_K_M, 1500.0)).ok().as_ref(),
        Some(bands),
        "AC 155 bands from the anchor"
    );
    let race_distance = match spec.goal {
        PlanGoal::Race { distance_m, .. } => distance_m,
        other => panic!("Not a race goal: {other:?}"),
    };
    let race_band = method
        .race_band(spec.anchor_vdot, race_distance)
        .expect("a race band");
    assert_eq!(
        vec![Some(race_band)],
        plan_fixtures::leaves(race)
            .iter()
            .map(|l| l.pace)
            .collect::<Vec<_>>(),
        "the race is paced at the predicted race pace"
    );
    let leaves: Vec<LeafStep> = plan
        .workouts
        .iter()
        .flat_map(plan_fixtures::leaves)
        .collect();
    let mut allowed = bands.all();
    allowed.push(race_band);
    for it in &leaves {
        assert!(
            it.pace.is_some_and(|p| allowed.contains(&p)),
            "AC 75 off-method pace on {it:?}"
        );
    }

    for leaf in &leaves {
        assert_eq!(
            leaf.intensity == StepIntensity::Rest,
            leaf.pace == Some(bands.rest),
            "AC 141 rest band iff rest intensity: {leaf:?}"
        );
        let recovery = leaf.has_label(step_labels::JOG)
            || leaf.has_label(step_labels::WALK)
            || leaf.has_label(step_labels::WALK_BACK);
        if leaf.intensity == StepIntensity::Rest {
            assert!(recovery, "AC 141 recovery label: {leaf:?}");
        }
        if recovery {
            assert_eq!(
                StepIntensity::Rest,
                leaf.intensity,
                "AC 141 recovery intensity: {leaf:?}"
            );
            assert_eq!(
                Some(bands.rest),
                leaf.pace,
                "AC 141 recovery band: {leaf:?}"
            );
        }
    }

    for workout in plan.workouts.iter().filter(|w| is_run(w)) {
        let run = first_leaf(workout);
        assert!(
            run.volume(unit, false) >= method.easy_run_minimum() - 1e-9,
            "easy-run minimum: {workout:?}"
        );
    }
}

/// AC 44-46, 51, 53-56, 81 and 133: week 1 and the lead-in, the rise from week to week, the per-run
/// guard, the peak 3 weeks before race week and the taper shares. The guard counts each down week as
/// `off`'s (SPEC AC 95, 99).
fn assert_ramp(
    plan: &GeneratedPlan,
    off: &GeneratedPlan,
    current: f64,
    week_volume: &dyn Fn(i32) -> f64,
) {
    let spec = &plan.spec;
    let unit = spec.method.volume_unit();
    let rounding = progression_rule::volume_step(unit);
    let race_week = spec.weeks - 1;
    let volumes: Vec<f64> = (0..=race_week).map(week_volume).collect();
    let step = progression_rule::per_session_step(unit, Some(plan.bands.e.fast_sec_per_mi));
    let baseline = progression_rule::baseline_run(
        spec.basis.recent_longest_run,
        current,
        spec.runs_per_week,
        spec.basis.current_volume_edited,
        rounding,
        spec.method.easy_run_minimum(),
    );
    let lead = lead_in_weeks(spec);
    let lead_u = lead as usize;
    // Kotlin's `kotlin.math.round` rounds half to even.
    let first_week_guard = (current / rounding).round_ties_even() * rounding + step;

    // A Daniels week's band holds it under its target where 150 minutes a run binds, or under 40 mi with 3 runs.
    let week1 = plan_fixtures::banded_target(
        spec,
        &plan.bands,
        current
            .min(spec.volume_ceiling)
            .min(spec.runs_per_week as f64 * progression_rule::per_run_limit(baseline, 0.0, step)),
    );
    assert_near(week1, volumes[lead_u], rounding, "AC 44 week 1");
    assert!(
        volumes[lead_u] <= first_week_guard + 1e-6,
        "AC 45 week 1 {}",
        volumes[lead_u]
    );
    // AC 46 compares full week 1 with the lead-in's unprorated volume, or with current volume when it has no runs.
    // Race week is the race plus its AC 55 share, so the rises run through the last training week.
    let training: Vec<f64> = volumes[..volumes.len() - 1].to_vec();
    let rises: Vec<f64> = if lead == 0 {
        training
    } else {
        let lead_in_runs = plan.workouts.iter().filter(|w| w.week_index == 0).count();
        let share = lead_in_runs as f64 / spec.runs_per_week as f64;
        assert_near(
            week1 * share,
            volumes[0],
            rounding,
            format!("AC 133 lead-in of {lead_in_runs} runs"),
        );
        assert!(
            volumes[0] <= first_week_guard * share + 1e-6,
            "AC 45 lead-in {}",
            volumes[0]
        );
        std::iter::once(if lead_in_runs == 0 {
            current
        } else {
            volumes[0] / share
        })
        .chain(training.iter().skip(1).copied())
        .collect()
    };
    // A down week is no step on the ramp (SPEC AC 180): the week after it rises from the week before it.
    let ramp: Vec<(usize, f64)> = rises
        .iter()
        .copied()
        .enumerate()
        .filter(|(i, _)| !plan.weeks[*i].down_week)
        .collect();
    for pair in ramp.windows(2) {
        let (previous, next) = (pair[0], pair[1]);
        let allowed = max_rise(previous.1, spec.runs_per_week, step);
        assert!(
            next.1 - previous.1 <= allowed + rounding,
            "AC 46 rise into week {}: {} to {}",
            next.0,
            previous.1,
            next.1
        );
    }

    let peak = lead + spec.build_weeks() - 1;
    let peak_u = peak as usize;
    // The levels the plan holds, 3 weeks each for a Daniels race plan short of its needs (SHORT_BUILD_HOLD_WEEKS).
    let levels = progression_rule::levels_with(
        current,
        spec.runs_per_week,
        step,
        spec.build_weeks(),
        spec.build_hold_weeks,
        new_territory::peak_week(spec),
        true,
    );
    let guards = plan_fixtures::per_run_guards(plan, off);
    for week in 0..=race_week {
        let runs: Vec<f64> = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == week && w.kind != WorkoutKind::Race)
            .map(|w| plan_fixtures::step_volume(w, unit))
            .collect();
        let limit = guards[week as usize];
        for it in &runs {
            assert!(
                *it <= limit + 1e-6,
                "AC 56 week {week} run {it} above {limit}"
            );
        }
        // A down week is sized from the week before it, its long run capped by that week's (SPEC AC 91, 94, 193).
        if (lead..=peak).contains(&week) && !plan.weeks[week as usize].down_week {
            let unbanded = spec
                .volume_ceiling
                .min(levels[(week - lead) as usize])
                .min(spec.runs_per_week as f64 * limit);
            let rule = plan_fixtures::banded_target(spec, &plan.bands, unbanded);
            let target = if week < peak {
                rule.min(volumes[peak_u])
            } else {
                rule
            };
            assert_near(
                target,
                volumes[week as usize],
                rounding,
                format!("AC 144 week {}", week - lead + 1),
            );
            // A week of enough runs to be held to the share is never split evenly: its long run starts at
            // LONG_RUN_SHARE of the week, unless the per-run guard caps it, or, in a Daniels Upper week, the band's
            // 25% of the week or 150 minutes ([DanielsBands]).
            let upper = if plan_fixtures::upper_band(spec, unbanded) {
                (daniels_bands::UPPER_LONG_RUN_SHARE * plan_fixtures::band_volume(spec, unbanded))
                    .min(plan_fixtures::max_run(spec, &plan.bands))
            } else {
                f64::INFINITY
            };
            let longs: Vec<&PlannedWorkout> = plan
                .workouts
                .iter()
                .filter(|w| w.week_index == week && w.kind == WorkoutKind::Long)
                .collect();
            if longs.len() == 1 {
                let long = longs[0];
                let start = (plan_generator::LONG_RUN_SHARE * volumes[week as usize])
                    .min(limit)
                    .min(upper)
                    - progression_rule::rounding_unit(unit, DistanceUnit::MI);
                assert!(
                    plan_fixtures::step_volume(long, unit) >= start - 1e-6,
                    "week {week} long run {} under {start}",
                    long.volume
                );
            }
        }
    }

    let safe_ramp_peak = plan_generator::safe_ramp_peak(spec);
    for it in 0..race_week as usize {
        assert!(
            volumes[it] <= volumes[peak_u] + 1e-6,
            "AC 53 week {it} {} above the peak",
            volumes[it]
        );
    }
    for it in (peak_u + 1)..race_week as usize {
        assert!(
            volumes[it] < volumes[it - 1],
            "AC 53 week {it} not below week {}",
            it - 1
        );
    }
    assert_near(
        spec.volume_ceiling.min(safe_ramp_peak),
        volumes[peak_u],
        rounding,
        "AC 51 peak",
    );
    if spec.volume_ceiling > safe_ramp_peak {
        for it in &volumes {
            assert!(
                *it <= safe_ramp_peak + 1e-6,
                "AC 54 {it} above {safe_ramp_peak}"
            );
        }
    }

    // Each taper week is at most its share of the peak, and at it but for the last training week, which the race's
    // taper windows may cut (COR-2).
    let taper = spec.taper().expect("a taper");
    assert_eq!(
        race_week - 1 - taper.weeks() as i32,
        peak,
        "the peak before the taper weeks"
    );
    for (i, share) in taper.week_shares.iter().enumerate() {
        let week = peak_u + 1 + i;
        if (week as i32) < race_week - 1 {
            assert_near(
                share * volumes[peak_u],
                volumes[week],
                rounding,
                format!("AC 55 taper week {week}"),
            );
        }
        assert!(
            volumes[week] <= share * volumes[peak_u] + rounding,
            "AC 55 taper week {week} {}",
            volumes[week]
        );
    }
    let race_week_share = taper.race_week_share;
    let race_week_easy = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == race_week && w.kind != WorkoutKind::Race)
        .map(|w| plan_fixtures::step_volume(w, unit))
        .kotlin_sum();
    // A Copeland race week is its normal week less its cuts, its race in the long run's place and not counted, not a share.
    if taper.race_week.easy_cuts.is_none() {
        assert!(
            race_week_easy <= race_week_share * volumes[peak_u] + rounding,
            "AC 55 race week {race_week_easy}"
        );
    } else {
        assert!(
            race_week_easy
                <= plan_fixtures::copeland_budget(plan).expect("a Copeland budget") + rounding,
            "Copeland race week {race_week_easy}"
        );
    }

    assert_eq!(
        (0..=race_week).collect::<Vec<_>>(),
        plan.weeks.iter().map(|w| w.index).collect::<Vec<_>>(),
        "one planned week per week"
    );
    let full_weeks: Vec<Option<i32>> = (0..lead)
        .map(|_| None)
        .chain((1..=race_week + 1 - lead).map(Some))
        .collect();
    assert_eq!(
        full_weeks,
        plan.weeks.iter().map(|w| w.full_week).collect::<Vec<_>>(),
        "AC 144 full weeks"
    );
    assert!(
        plan.weeks.iter().take(lead_u).all(|w| w.phase.is_none()),
        "the lead-in has no phase"
    );
}

/// `miles` is the athlete's current weekly volume, a mile of Singles time at the anchor's easy pace.
#[derive(Debug)]
struct LowVolumeCase {
    method: TrainingMethod,
    miles: i32,
    runs_per_week: i32,
    race_distance_m: f64,
    weeks: i32,
}

fn low_volume_cases() -> Vec<LowVolumeCase> {
    let mut cases = vec![];
    for method in plan_fixtures::methods() {
        for miles in 5..=9 {
            for runs in 3..=5 {
                for distance in RACE_DISTANCES {
                    cases.push(LowVolumeCase {
                        method: method.clone(),
                        miles,
                        runs_per_week: runs,
                        race_distance_m: distance,
                        weeks: 16,
                    });
                }
            }
        }
    }
    cases
}

#[test]
fn a_low_current_volume_generates_at_the_default_ceiling_from_every_start_weekday_with_every_run_at_the_method_minimum(
) {
    for case in low_volume_cases() {
        for weekday in WEEKDAYS {
            with_context(&format!("{case:?} start {weekday:?}"), || {
                assert_low_volume_plan(&case, weekday)
            });
        }
    }
}

fn assert_low_volume_plan(case: &LowVolumeCase, weekday: Weekday) {
    let request = plan_fixtures::request_at_miles(
        &case.method,
        case.miles,
        case.weeks,
        case.runs_per_week,
        case.race_distance_m,
        weekday,
    );
    let spec = validated(&request);
    let plan = gen(&spec);
    let unit = spec.method.volume_unit();
    let tolerance = progression_rule::rounding_tolerance(unit) + 1e-6;

    for workout in plan.workouts.iter().filter(|w| is_run(w)) {
        let run = first_leaf(workout);
        assert!(
            run.volume(unit, false) >= spec.method.easy_run_minimum() - 1e-6,
            "easy-run minimum: {workout:?}"
        );
    }
    // A race longer than the athlete's current week may itself pass the ceiling; the running around it may not.
    for week in 0..spec.weeks {
        let running = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == week && w.kind != WorkoutKind::Race)
            .map(|w| plan_fixtures::step_volume(w, unit))
            .kotlin_sum();
        assert!(
            running <= spec.volume_ceiling + 1e-6,
            "week {week} {running} above {}",
            spec.volume_ceiling
        );
    }
    let race = single(
        plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Race),
        "race",
    );
    if !progression_rule::race_left_out_of_volume(race.volume, Some(spec.current_volume)) {
        assert!(
            plan_fixtures::week_step_volume(&plan, spec.weeks - 1, unit)
                <= spec.volume_ceiling + 1e-6,
            "race week"
        );
    }
    // The runner has no recorded run, so the spike guard holds each run to 1.3 times the plan's own runs before it,
    // which may hold week 1 under the current volume. With a recent run as long as a week to read, it has nothing to
    // hold, and week 1 starts at the current volume; held by the guard, it is no more than that.
    plan_fixtures::assert_no_run_spikes(&plan);
    let week1 = plan_fixtures::week_step_volume(&plan, spec.week_index(1), unit);
    let unguarded = plan_fixtures::week_step_volume(
        &gen(&plan_fixtures::with_long_recent_run(&spec)),
        spec.week_index(1),
        unit,
    );
    assert_near(spec.current_volume, unguarded, tolerance, "week 1");
    assert!(
        week1 <= spec.current_volume + tolerance,
        "week 1 {week1} above {}",
        spec.current_volume
    );
    if spec.lead_in_weeks() == 1 {
        // AC 133 by the runs the lead-in keeps, as rule 1 prorates it.
        let runs = plan.workouts.iter().filter(|w| w.week_index == 0).count();
        let lead_in = plan_fixtures::week_step_volume(&plan, 0, unit);
        assert!(
            lead_in <= spec.current_volume * runs as f64 / spec.runs_per_week as f64 + tolerance,
            "lead-in {lead_in} over {runs} runs"
        );
    }
}

#[test]
fn a_saturday_start_lead_in_keeps_its_one_long_run_when_a_runs_share_of_week_1_reaches_the_minimum_rr_1(
) {
    for method in plan_fixtures::methods() {
        // 5 mi over 5 runs from a Saturday: the lead-in has only Sunday's long run. Its share of 5 mi is a mile, the
        // Daniels minimum, so it keeps it; Singles' 50 min share 10 min a run, under its 20 min minimum, so keeps none.
        let request = plan_fixtures::request_at_miles(&method, 5, 12, 5, FIVE_K_M, Weekday::Sat);
        let plan = plan_fixtures::generate(&request);
        let lead_in: Vec<&PlannedWorkout> =
            plan.workouts.iter().filter(|w| w.week_index == 0).collect();

        assert_eq!(1, plan.spec.lead_in_weeks());
        match method.id() {
            MethodId::Daniels => {
                assert_eq!(1, lead_in.len(), "{lead_in:?}");
                let run = lead_in[0];
                assert_eq!(
                    (WorkoutKind::Long, Weekday::Sun),
                    (run.kind, run.date.weekday())
                );
                assert_near(
                    METERS_PER_MILE,
                    plan_fixtures::step_volume(run, method.volume_unit()),
                    1e-6,
                    "lead-in run",
                );
            }
            MethodId::Singles => assert!(lead_in.is_empty(), "{lead_in:?}"),
        }
    }
}

#[test]
fn a_lead_in_keeps_as_many_runs_as_its_share_holds_at_the_minimum_from_every_start_weekday_rr_1() {
    for method in plan_fixtures::methods() {
        // Lead-in runs by start weekday, Tuesday to Sunday. The run days are Sunday's long run and, over 5 runs, Monday,
        // Tuesday, Wednesday and Friday; over 3 runs, Tuesday and Thursday. A run's share of 8 mi over 3 runs
        // passes either minimum, so the lead-in keeps every started day. 5 mi over 5 runs gives Daniels a mile a run: a
        // Tuesday start keeps 3 of its 4 days, as four runs would start the long run at 30% of 4 mi and leave the
        // easy runs under a mile; Singles' 10 min share is under 20 min, so it keeps none.
        let expected: Vec<((i32, i32), Vec<usize>)> = vec![
            (
                (5, 5),
                if method.id() == MethodId::Daniels {
                    vec![3, 3, 2, 2, 1, 1]
                } else {
                    vec![0; 6]
                },
            ),
            ((8, 3), vec![3, 2, 2, 1, 1, 1]),
        ];
        for ((miles, runs), counts) in expected {
            for (weekday, count) in WEEKDAYS.iter().skip(1).zip(counts) {
                let request =
                    plan_fixtures::request_at_miles(&method, miles, 12, runs, FIVE_K_M, *weekday);
                let spec = validated(&request);
                let plan = gen(&spec);
                let lead_in: Vec<&PlannedWorkout> =
                    plan.workouts.iter().filter(|w| w.week_index == 0).collect();
                let label = format!("{miles} mi over {runs} runs from {weekday:?}: {lead_in:?}");
                let unit = method.volume_unit();

                assert_eq!(count, lead_in.len(), "{label}");
                for it in &lead_in {
                    assert!(
                        plan_fixtures::step_volume(it, unit) >= method.easy_run_minimum() - 1e-6,
                        "{label}"
                    );
                }
                let volume = plan_fixtures::week_step_volume(&plan, 0, unit);
                assert!(
                    volume <= spec.current_volume * count as f64 / runs as f64 + 1e-6,
                    "AC 133 {label}"
                );
                // One run sits on the long-run day when it has started, as the lead-in's long run.
                if count == 1 {
                    assert_eq!(
                        (WorkoutKind::Long, Weekday::Sun),
                        (lead_in[0].kind, lead_in[0].date.weekday())
                    );
                }
            }
        }
    }
}

#[test]
fn a_lead_in_of_one_run_when_the_long_run_day_has_not_started_takes_the_earliest_started_run_day_rr_1(
) {
    // Long run on Wednesday, start Friday: Saturday is the only run day left, and a mile fits on it as an easy run.
    let request = PlanRequest {
        long_run_day: day_num(Weekday::Wed),
        ..plan_fixtures::request_at_miles(&daniels(), 5, 12, 5, FIVE_K_M, Weekday::Fri)
    };
    let spec = validated(&request);
    let plan = gen(&spec);
    let lead_in: Vec<&PlannedWorkout> =
        plan.workouts.iter().filter(|w| w.week_index == 0).collect();

    assert_eq!(
        vec![day_num(Weekday::Sat)],
        plan_generator::schedule(&spec)
            .run_days
            .into_iter()
            .filter(|d| *d >= day_num(Weekday::Fri))
            .collect::<Vec<_>>()
    );
    assert_eq!(
        vec![(WorkoutKind::Easy, Weekday::Sat)],
        lead_in
            .iter()
            .map(|w| (w.kind, w.date.weekday()))
            .collect::<Vec<_>>()
    );
    assert_eq!(1, lead_in.len());
    assert_near(
        METERS_PER_MILE,
        plan_fixtures::step_volume(lead_in[0], spec.method.volume_unit()),
        1e-6,
        "lead-in run",
    );
}

#[test]
fn a_low_volume_lead_in_is_empty_only_when_a_runs_share_of_week_1_is_under_the_method_minimum_rr_1()
{
    for method in plan_fixtures::methods() {
        let unit = progression_rule::rounding_unit(method.volume_unit(), DistanceUnit::MI);
        for miles in 5..=9 {
            for runs in 3..=5 {
                for weekday in WEEKDAYS.iter().skip(1) {
                    let request = plan_fixtures::request_at_miles(
                        &method, miles, 12, runs, FIVE_K_M, *weekday,
                    );
                    let spec = validated(&request);
                    let plan = gen(&spec);
                    // A run's share of full week 1 (the current volume here) in whole units, float error aside.
                    let share = (spec.current_volume / runs as f64 / unit + 1e-6).floor() * unit;
                    let empty = plan.workouts.iter().all(|w| w.week_index != 0);

                    assert_eq!(
                        share < method.easy_run_minimum() - 1e-6,
                        empty,
                        "{:?} {miles} mi over {runs} runs from {weekday:?}",
                        method.id()
                    );
                }
            }
        }
    }
}

#[test]
fn a_singles_runner_whose_recent_longest_run_is_under_20_min_gets_a_plan_with_every_run_at_20_min_cor_4(
) {
    for minutes in [8, 15] {
        let singles = singles();
        let minute = progression_rule::volume_step(singles.volume_unit());
        let request = plan_fixtures::request_with_basis(
            &Req {
                runs_per_week: 5,
                race_distance_m: FIVE_K_M,
                ceiling: None,
                current_volume: Some(100.0 * minute),
                ..Req::new(&singles)
            }
            .build(),
            |b| ProgressionBasis {
                recent_longest_run: Some(minutes as f64 * minute),
                ..b.clone()
            },
        );
        let default = plan_request_validator::default_ceiling(&request)
            .unwrap_or_else(|| panic!("{minutes} min: no default ceiling"));
        let spec = validated(&PlanRequest {
            volume_ceiling: Some(default),
            ..request.clone()
        });
        let plan = gen(&spec);

        for it in plan.workouts.iter().filter(|w| is_run(w)) {
            assert!(
                first_leaf(it).volume(singles.volume_unit(), false)
                    >= singles.easy_run_minimum() - 1e-6,
                "{minutes} min: {it:?}"
            );
        }
    }
}

#[test]
fn a_low_volume_week_keeps_the_most_easy_runs_that_each_keep_the_minimum_so_5_mi_over_5_runs_keeps_4(
) {
    let request = plan_fixtures::request_at_miles(&daniels(), 5, 12, 5, FIVE_K_M, Weekday::Mon);
    let plan = plan_fixtures::generate(&request);
    let week1: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == plan.spec.week_index(1))
        .collect();

    // 4.9 mi: five runs cannot each take a mile, four can, with a long run of 30% of the week beside three easy runs.
    assert_eq!(
        vec![WorkoutKind::Long],
        week1
            .iter()
            .filter(|w| w.kind != WorkoutKind::Easy)
            .map(|w| w.kind)
            .collect::<Vec<_>>(),
        "{week1:?}"
    );
    assert_eq!(
        3,
        week1.iter().filter(|w| w.kind == WorkoutKind::Easy).count(),
        "{week1:?}"
    );
}

#[test]
fn a_low_volume_singles_week_too_small_for_every_session_keeps_as_many_as_fit_before_going_easy_only(
) {
    let request = plan_fixtures::request_at_miles(&singles(), 9, 12, 5, FIVE_K_M, Weekday::Mon);
    let spec = validated(&request);
    let plan = gen(&spec);
    let session_days = plan_generator::schedule(&spec).quality_days.len();
    let sessions: Vec<usize> = (spec.week_index(1)..=spec.peak_week_index())
        .map(|week| {
            plan.workouts
                .iter()
                .filter(|w| w.week_index == week && w.kind == WorkoutKind::Quality)
                .count()
        })
        .collect();

    assert_eq!(2, session_days);
    assert!(
        sessions.iter().any(|s| (1..session_days).contains(s)),
        "sessions by week {sessions:?}"
    );
    assert!(
        sessions.contains(&session_days),
        "sessions by week {sessions:?}"
    );
}

#[test]
fn qa_24_a_strides_runs_volume_is_its_running_the_walk_backs_counting_no_distance_but_their_time() {
    let walk = LeafStep::new(
        Some(step_labels::WALK_BACK),
        Some(60),
        None,
        None,
        Some(PaceBand::new(700.0, 760.0)),
        StepIntensity::Rest,
    );
    assert_eq!(0.0, walk.volume(VolumeUnit::DistanceM, false));
    assert_eq!(60.0, walk.volume(VolumeUnit::TimeSec, false));

    let request = plan_fixtures::request_at_miles(&daniels(), 20, 12, 5, TEN_K_M, Weekday::Mon);
    let plan = gen(&validated(&request));
    let strides: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| has_label(w, step_labels::STRIDES))
        .collect();
    assert!(!strides.is_empty());
    for w in strides {
        let running = plan_fixtures::leaves(w)
            .iter()
            .filter(|l| !l.has_label(step_labels::WALK_BACK))
            .map(|l| l.volume(VolumeUnit::DistanceM, false))
            .kotlin_sum();
        assert_near(running, w.volume, 1e-6, &w.name);
    }
}

#[test]
fn a_low_volume_daniels_run_too_short_for_strides_beside_the_minimum_keeps_the_run_and_drops_the_strides(
) {
    let request = plan_fixtures::request_at_miles(&daniels(), 7, 12, 5, FIVE_K_M, Weekday::Mon);
    // With a recent run to read: with none, the spike guard holds week 1's long run to 1.3 times its first runs, and
    // the volume it gives up lengthens the strides run enough to carry them.
    let spec = plan_fixtures::with_long_recent_run(&validated(&request));
    let plan = gen(&spec);
    let has_strides = |w: &PlannedWorkout| has_label(w, step_labels::STRIDES);
    let mut strides_days: Vec<Weekday> = vec![];
    for w in plan.workouts.iter().filter(|w| has_strides(w)) {
        if !strides_days.contains(&w.date.weekday()) {
            strides_days.push(w.date.weekday());
        }
    }
    assert_eq!(1, strides_days.len(), "strides days {strides_days:?}");
    let strides_day = strides_days[0];
    let strides_runs: Vec<&PlannedWorkout> = (0..spec.weeks - 1)
        .filter_map(|week| {
            let on_day: Vec<&PlannedWorkout> = plan
                .workouts
                .iter()
                .filter(|w| w.week_index == week && w.date.weekday() == strides_day)
                .collect();
            if on_day.len() == 1 {
                Some(on_day[0])
            } else {
                None
            }
        })
        .collect();

    // Week 1 keeps all 5 runs; its strides day is too short to give strides their share beside a mile (7 mi a week:
    // with walk backs no longer counted as running, QA-24, 8 mi a week now leaves room for them).
    let week1: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == spec.week_index(1))
        .collect();
    assert_eq!(spec.runs_per_week as usize, week1.len(), "{week1:?}");
    let bare = single(
        week1
            .iter()
            .copied()
            .filter(|w| w.date.weekday() == strides_day),
        "strides-day run",
    );
    assert_eq!(WorkoutKind::Easy, bare.kind);
    assert!(!has_strides(bare), "{bare:?}");
    assert!(
        strides_runs.iter().any(|w| has_strides(w)),
        "strides come back as volume grows: {strides_runs:?}"
    );
}

#[test]
fn race_week_trimmed_by_its_budget_keeps_the_easy_days_nearest_the_race_each_at_the_method_minimum()
{
    // 6 mi over 5 runs to a half in 6 weeks: race week's budget, half the low peak, holds some of its four easy days,
    // about a mile each. Held 4 weeks a level, as the builder holds a plan its 3-week holds would not help, the peak
    // stays low.
    let method = daniels();
    let request = plan_fixtures::request_at_miles(&method, 6, 6, 5, HALF_MARATHON_M, Weekday::Mon);
    let spec = PlanSpec {
        build_hold_weeks: progression_rule::BUILD_HOLD_WEEKS,
        ..validated(&request)
    };
    let plan = gen(&spec);
    let easy: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == spec.weeks - 1 && w.kind == WorkoutKind::Easy)
        .collect();
    let scheduled = plan_generator::schedule(&spec).race_week_easy_days;

    assert_eq!(4, scheduled.len());
    assert!((1..scheduled.len()).contains(&easy.len()), "{easy:?}");
    assert_eq!(
        scheduled[scheduled.len() - easy.len()..].to_vec(),
        easy.iter().map(|w| date_day(w.date)).collect::<Vec<_>>(),
        "{easy:?}"
    );
    for it in &easy {
        assert!(it.volume >= method.easy_run_minimum() - 1e-6, "{it:?}");
    }
}

#[test]
fn a_low_volume_5_run_plan_drops_easy_runs_in_its_first_weeks_and_has_every_run_back_by_the_peak() {
    for (id, miles) in [(MethodId::Daniels, 5), (MethodId::Singles, 10)] {
        let runs = 5;
        let request = plan_fixtures::request_at_miles(
            &training_method::method_for(id),
            miles,
            16,
            runs,
            FIVE_K_M,
            Weekday::Mon,
        );
        let plan = plan_fixtures::generate(&request);
        let counts: Vec<i32> = (0..plan.spec.weeks)
            .map(|week| {
                plan.workouts
                    .iter()
                    .filter(|w| w.week_index == week)
                    .count() as i32
            })
            .collect();

        assert!(
            counts[0] < runs,
            "{id:?} {miles} mi: week 1 runs {counts:?}"
        );
        assert!(
            counts[..(plan.spec.peak_week_index() + 1) as usize].contains(&runs),
            "{id:?} {miles} mi: every run back by the peak: {counts:?}"
        );
    }
}

#[test]
fn a_singles_sharpener_2_days_before_a_monday_race_is_kept_and_passes_the_taper_window_ac_18() {
    let method = singles();
    let request = Req {
        runs_per_week: 5,
        unavailable_days: vec![Weekday::Thu, Weekday::Fri],
        race_day: Weekday::Mon,
        current_volume: Some(plan_fixtures::athlete_volume(&method)),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(&method)),
        ..Req::new(&method)
    }
    .build();
    let plan = plan_fixtures::plan_at(&request, GENEROUS_CEILING);
    let race_date = match plan.spec.goal {
        PlanGoal::Race { date, .. } => date,
        other => panic!("Not a race goal: {other:?}"),
    };
    let sharpener = single(
        plan.workouts
            .iter()
            .filter(|w| w.date == race_date - Duration::days(2)),
        "sharpener",
    );

    assert_eq!(
        WorkoutKind::Quality,
        sharpener.kind,
        "Singles sharpener: {sharpener:?}"
    );
    for it in plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Quality)
    {
        assert!(
            days_between(it.date, plan.spec.race_date().expect("a race date"))
                >= quality_taper_days(MethodId::Singles),
            "session {it:?}"
        );
    }
}

/// `hours` is the athlete's current weekly running, None for the fixture athlete's.
#[derive(Debug)]
struct TaperCase {
    method: TrainingMethod,
    ceiling_factor: f64,
    race_distance_m: f64,
    hours: Option<i32>,
}

fn taper_cases() -> Vec<TaperCase> {
    let mut cases = vec![];
    for distance in RACE_DISTANCES {
        for factor in [1.0, 1e6] {
            cases.push(TaperCase {
                method: daniels(),
                ceiling_factor: factor,
                race_distance_m: distance,
                hours: None,
            });
        }
    }
    for distance in RACE_DISTANCES {
        cases.push(TaperCase {
            method: singles(),
            ceiling_factor: 1e6,
            race_distance_m: distance,
            hours: None,
        });
    }
    cases.push(TaperCase {
        method: singles(),
        ceiling_factor: 1e6,
        race_distance_m: MARATHON_M,
        hours: Some(10),
    });
    cases
}

#[test]
fn taper_weeks_and_race_week_are_shares_of_the_actual_peak_ac_55() {
    for case in taper_cases() {
        with_context(&format!("{case:?}"), || {
            assert_taper_shares(
                &case.method,
                case.ceiling_factor,
                case.race_distance_m,
                case.hours,
            )
        });
    }
}

#[test]
fn an_easy_only_singles_race_week_is_at_most_0_6_of_the_peak_even_when_the_ceiling_sets_the_peak_ac_55(
) {
    assert_taper_shares(&singles(), 1.0, MARATHON_M, None);
}

/// A race of `race_distance_m` on `race_day` for an athlete who runs `weekly_volume` a week, in `method`'s unit.
#[derive(Debug)]
struct TaperShapeCase {
    method: TrainingMethod,
    race_distance_m: f64,
    weekly_volume: f64,
    race_day: Weekday,
    shares: Vec<f64>,
    race_week_share: f64,
}

fn taper_shape_cases() -> Vec<TaperShapeCase> {
    let miles = plan_fixtures::athlete_volume(&daniels());
    let hours = |h: f64| h * SECONDS_PER_HOUR as f64;
    let sat = Weekday::Sat;
    let dn = |distance: f64, day: Weekday, shares: Vec<f64>| TaperShapeCase {
        method: daniels(),
        race_distance_m: distance,
        weekly_volume: miles,
        race_day: day,
        shares,
        race_week_share: DANIELS_RACE_WEEK_SHARE,
    };
    let sg = |distance: f64, h: f64, day: Weekday, shares: Vec<f64>| TaperShapeCase {
        method: singles(),
        race_distance_m: distance,
        weekly_volume: hours(h),
        race_day: day,
        shares,
        race_week_share: SINGLES_RACE_WEEK_SHARE,
    };
    vec![
        dn(METERS_PER_MILE, sat, vec![]),
        dn(FIVE_K_M, sat, vec![]),
        dn(FIVE_K_M, Weekday::Sun, vec![]),
        dn(FIVE_K_M, Weekday::Fri, vec![1.0]),
        dn(FIVE_K_M, Weekday::Mon, vec![1.0]),
        dn(TEN_K_M, sat, vec![]),
        dn(TEN_K_M, Weekday::Mon, vec![1.0]),
        dn(FIFTEEN_K_M, sat, vec![0.7]),
        dn(HALF_MARATHON_M, sat, vec![0.7]),
        dn(MARATHON_M, sat, vec![0.88, 0.76]),
        sg(FIVE_K_M, 7.0, sat, vec![]),
        sg(TEN_K_M, 7.0, Weekday::Sun, vec![]),
        sg(HALF_MARATHON_M, 12.0, sat, vec![]),
        sg(HALF_MARATHON_M, 7.0, Weekday::Tue, vec![1.0]),
        sg(MARATHON_M, 4.0, sat, vec![]),
        sg(MARATHON_M, 6.0, sat, vec![]),
        sg(MARATHON_M, 7.9, sat, vec![]),
        sg(MARATHON_M, 8.0, sat, vec![0.7]),
        sg(MARATHON_M, 10.0, sat, vec![0.7]),
        sg(MARATHON_M, 14.0, Weekday::Mon, vec![0.7]),
    ]
}

#[test]
fn each_method_tapers_each_race_distance_over_its_own_weeks_and_an_early_week_race_a_week_more() {
    for case in taper_shape_cases() {
        let method = &case.method;
        let shape = method
            .taper_shape(case.race_distance_m, case.weekly_volume)
            .for_race_on(case.race_day, method.long_run_min_days_before_race());

        assert_eq!(case.shares, shape.week_shares, "{case:?}");
        assert_eq!(case.race_week_share, shape.race_week_share, "{case:?}");
    }
}

#[test]
fn a_ceiling_above_the_safe_ramp_peak_changes_no_week_of_the_plan_ac_54_55() {
    for method in plan_fixtures::methods() {
        let current = plan_fixtures::athlete_volume(&method);
        let longest = plan_fixtures::athlete_longest_run(&method);
        let unbounded = plan_fixtures::ramp_spec(
            current,
            Some(longest),
            5,
            GENEROUS_CEILING,
            12,
            &method,
            false,
        );
        let safe_ramp_peak = plan_generator::safe_ramp_peak(&unbounded);
        let just_above = PlanSpec {
            volume_ceiling: safe_ramp_peak
                + 5.0 * progression_rule::volume_step(method.volume_unit()),
            ..unbounded.clone()
        };

        let volumes = |spec: &PlanSpec| -> Vec<f64> {
            let plan = gen(spec);
            (0..spec.weeks)
                .map(|it| plan_fixtures::week_step_volume(&plan, it, method.volume_unit()))
                .collect()
        };
        let expected = volumes(&unbounded);
        assert!(expected[0] < safe_ramp_peak, "the plan ramps: {expected:?}");
        assert_eq!(expected, volumes(&just_above));
        for it in &expected {
            assert!(
                *it <= safe_ramp_peak + 1e-6,
                "AC 54 {it} above {safe_ramp_peak}"
            );
        }
    }
}

/// AC 55 on a 12-week, 5-run plan to a Saturday `race_distance_m` race at `ceiling_factor` × the
/// athlete's current volume, `hours` a week when set: the peak before the taper weeks, each taper
/// week but the last at its share of the peak and the last, which the race's taper windows may cut,
/// no more, and race week, its race counted, at its share: its runs before the race what the race
/// leaves of the share (a Daniels 5K or 10K exactly), or shakeouts when it leaves none; a Copeland
/// race week within its normal week less its cuts (`copeland_budget`).
fn assert_taper_shares(
    method: &TrainingMethod,
    ceiling_factor: f64,
    race_distance_m: f64,
    hours: Option<i32>,
) {
    let current = hours
        .map(|h| h as f64 * SECONDS_PER_HOUR as f64)
        .unwrap_or_else(|| plan_fixtures::athlete_volume(method));
    let ceiling = (ceiling_factor * current).min(GENEROUS_CEILING);
    let request = Req {
        runs_per_week: 5,
        race_distance_m,
        ceiling: Some(ceiling),
        current_volume: Some(current),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(method)),
        ..Req::new(method)
    }
    .build();
    let spec = plan_fixtures::spec(&request);
    let plan = gen(&spec);
    let taper = spec.taper().expect("a taper");
    let unit = method.volume_unit();
    let rounding = progression_rule::volume_step(unit);
    let race_week = spec.weeks - 1;
    let peak_week = race_week - 1 - taper.weeks() as i32;
    let peak = plan_fixtures::week_step_volume(&plan, peak_week, unit);
    let race_week_easy = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == race_week && w.kind != WorkoutKind::Race)
        .map(|w| plan_fixtures::step_volume(w, unit))
        .kotlin_sum();

    assert_eq!(
        spec.peak_week_index(),
        peak_week,
        "the peak before the taper weeks"
    );
    assert_near(
        ceiling.min(plan_generator::safe_ramp_peak(&spec)),
        peak,
        rounding,
        "peak",
    );
    for (i, share) in taper.week_shares.iter().enumerate() {
        let index = peak_week + 1 + i as i32;
        let week = plan_fixtures::week_step_volume(&plan, index, unit);
        if index < race_week - 1 {
            assert_near(
                share * peak,
                week,
                rounding,
                format!("taper week {}", i + 1),
            );
        }
        assert!(
            week <= share * peak + rounding,
            "taper week {} {week}",
            i + 1
        );
    }
    let race = single(
        plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Race),
        "race",
    );
    // Race week's share counts its race: its runs before the race, sessions included, take what the race leaves of it.
    // A Copeland race week takes its normal week less its cuts instead, the race not counted.
    let left = plan_fixtures::copeland_budget(&plan)
        .unwrap_or_else(|| taper.race_week_share * peak - plan_fixtures::step_volume(race, unit));
    if method.id() == MethodId::Daniels && race_distance_m <= TEN_K_M {
        assert_near(left, race_week_easy, rounding, "race week");
    } else {
        assert!(
            race_week_easy <= left.max(0.0) + rounding || only_shakeouts(&plan, race_week),
            "race week {race_week_easy}"
        );
    }
}

/// Whether week `week`'s runs before its race are all shakeouts at the method minimum, as a race
/// week its budget holds none of.
fn only_shakeouts(plan: &GeneratedPlan, week: i32) -> bool {
    let method = &plan.spec.method;
    plan.workouts
        .iter()
        .filter(|w| w.week_index == week && w.kind != WorkoutKind::Race)
        .all(|w| {
            w.kind == WorkoutKind::Easy
                && (plan_fixtures::step_volume(w, method.volume_unit()) - method.easy_run_minimum())
                    .abs()
                    < 1e-6
        })
}

#[test]
fn the_plans_vdot_is_the_normalised_anchors_so_a_4900_m_effort_reads_as_its_5000_m_equivalent_ac_155(
) {
    let anchor = AnchorCandidate {
        distance_m: 4900.0,
        time_sec: 1470.0,
        ..plan_fixtures::five_k_anchor()
    };
    for method in [daniels(), singles()] {
        let request = Req {
            anchor: Some(anchor.clone()),
            ..Req::new(&method)
        }
        .build();

        let plan = plan_fixtures::plan(&request, 1.2);

        assert_near(
            vdot::vdot(FIVE_K_M, 1500.0),
            plan.spec.anchor_vdot,
            1e-9,
            "anchor VDOT",
        );
        assert_eq!(
            method.bands(plan.spec.anchor_vdot).ok(),
            Some(plan.bands.clone())
        );
    }
    let zones = vdot::zones(vdot::vdot(FIVE_K_M, 1500.0));
    let daniels = plan_fixtures::plan(
        &Req {
            anchor: Some(anchor.clone()),
            ..Req::new(&daniels())
        }
        .build(),
        1.2,
    )
    .bands;
    assert_eq!(
        vec![
            Some(zones.e),
            Some(zones.m),
            Some(zones.t),
            Some(zones.i),
            Some(zones.r)
        ],
        vec![Some(daniels.e), daniels.m, daniels.t, daniels.i, daniels.r]
    );
}

#[test]
fn generate_refuses_a_spec_whose_shape_or_ceiling_the_validator_would_reject() {
    let request = Req::new(&daniels()).build();
    let spec = validated(&request);

    let below_minimum = plan_fixtures::minimum_ceiling(&request)
        - progression_rule::volume_step(spec.method.volume_unit());

    assert!(plan_generator::generate(&PlanSpec {
        start_date: spec.start_date + Duration::weeks(1),
        ..spec.clone()
    })
    .is_err());
    assert!(plan_generator::generate(&PlanSpec {
        weeks: spec.weeks + 1,
        ..spec.clone()
    })
    .is_err());
    assert!(plan_generator::generate(&PlanSpec {
        volume_ceiling: below_minimum,
        ..spec.clone()
    })
    .is_err());
}

#[test]
fn the_safe_ramp_peak_of_a_plan_too_short_for_a_build_week_is_its_current_volume_without_throwing()
{
    let spec = validated(&Req::new(&daniels()).build());
    // A marathon's race week and two taper weeks from a Monday, and the same weeks after a Tuesday lead-in: no build week.
    let race = PlanGoal::Race {
        date: spec.start_date + Duration::days(12),
        distance_m: MARATHON_M,
    };
    let monday = PlanSpec {
        goal: race,
        weeks: 3,
        ..spec.clone()
    };
    let tuesday = PlanSpec {
        start_date: monday.start_date + Duration::days(1),
        ..monday.clone()
    };

    for short in [monday, tuesday] {
        assert_eq!(0, short.build_weeks(), "{}", short.start_date);
        assert_eq!(
            short.current_volume,
            plan_generator::safe_ramp_peak(&short),
            "{}",
            short.start_date
        );
    }
}

#[test]
fn the_last_long_run_and_session_keep_clear_of_an_early_week_race_and_race_week_stays_below_the_week_before_cor_2(
) {
    for race_day in WEEKDAYS {
        for method in [daniels(), singles()] {
            for runs in 3..=7 {
                let plan = plan_fixtures::plan(
                    &Req {
                        runs_per_week: runs,
                        race_distance_m: MARATHON_M,
                        race_day,
                        ..Req::new(&method)
                    }
                    .build(),
                    1.0,
                );
                let race_date = plan.spec.race_date().expect("a race date");
                let last_long = plan
                    .workouts
                    .iter()
                    .rfind(|w| w.kind == WorkoutKind::Long)
                    .expect("a long run");
                let last_session = plan
                    .workouts
                    .iter()
                    .rfind(|w| w.kind == WorkoutKind::Quality)
                    .expect("a session");

                assert!(
                    days_between(last_long.date, race_date) >= LONG_RUN_TAPER_DAYS,
                    "{race_day:?} {:?} runs={runs} {last_long:?}",
                    method.id()
                );
                assert!(
                    days_between(last_session.date, race_date) >= quality_taper_days(method.id()),
                    "{race_day:?} {:?} runs={runs} {last_session:?}",
                    method.id()
                );
                let race_week = plan.spec.weeks - 1;
                if method.id() == MethodId::Daniels {
                    // Race week is judged by its training, the race left out.
                    let race = single(
                        plan.workouts.iter().filter(|w| w.kind == WorkoutKind::Race),
                        "race",
                    );
                    let training = plan.week_volume(race_week) - race.volume;
                    assert!(
                        training < plan.week_volume(race_week - 1),
                        "{race_day:?} {:?} runs={runs} AC 69 race week",
                        method.id()
                    );
                }
            }
        }
    }
}

/// Mirrors `DownWeekChecks.kt`: SPEC AC 88–100 on a generated plan, measured from its steps and
/// never from the generator's own down-week code.
mod down_week_checks {
    use crate::hard_days::WorkoutKind;
    use crate::plan_fixtures;
    use crate::plan_generator::GeneratedPlan;
    use crate::plan_type::PlanType;
    use crate::planned_workout::PlannedWorkout;
    use crate::progression_rule;
    use crate::run_spike_guard::{self, RunVolume};
    use crate::training_method::MethodId;
    use crate::workout_model::{step_labels, DistanceUnit, VolumeUnit};

    // A down week's volume and long run as a share of the full week before it (SPEC AC 91, 94).
    const SHARE: f64 = 0.8;

    // Plans this long or shorter, lead-in included, have no down week (SPEC AC 90).
    const MAX_WEEKS_WITHOUT: i32 = 8;

    // The last full week a down week may fall on is B − 2 (SPEC AC 88, 89), B − 1 in a Base plan.
    const WEEKS_BEFORE_PEAK: i32 = 2;
    const WEEKS_BEFORE_BASE_END: i32 = 1;

    const EPSILON: f64 = 1e-6;

    // The labels a down-week run may carry: its easy running and, in Daniels plans, strides (SPEC AC 93).
    const DOWN_WEEK_LABELS: [&str; 4] = [
        step_labels::EASY,
        step_labels::LONG,
        step_labels::STRIDES,
        step_labels::WALK_BACK,
    ];

    /// Whether `off`'s week `index` would break the spike guard after `plan`'s runs before it,
    /// and `plan`'s week `index`, no larger, keeps it: the guard, not the down week, set it apart.
    fn spike_held(plan: &GeneratedPlan, off: &GeneratedPlan, index: i32, unit: VolumeUnit) -> bool {
        let dated = |p: &GeneratedPlan, keep: &dyn Fn(&PlannedWorkout) -> bool| -> Vec<RunVolume> {
            p.workouts
                .iter()
                .filter(|w| w.kind != WorkoutKind::Race && keep(w))
                .map(|w| RunVolume {
                    date: w.date,
                    volume: plan_fixtures::step_volume(w, unit),
                })
                .collect()
        };
        let mut before =
            run_spike_guard::with_post_race(&plan.spec.basis.recent_runs, &plan.intent, unit);
        before.extend(dated(plan, &|w| w.week_index < index));
        let held = !run_spike_guard::keeps(&dated(off, &|w| w.week_index == index), &before);
        assert!(
            !held
                || plan.weeks[index as usize].volume <= off.weeks[index as usize].volume + EPSILON,
            "AC 95 week {index} held above Off"
        );
        held
    }

    #[derive(Debug, PartialEq)]
    enum Same {
        Hills(i32, &'static str, i32),
        Other(i32, String, String, f64),
    }

    /// AC 88–100 on `plan` against `off`, the same spec with down weeks Off. `lower_bound` asserts
    /// AC 92, which holds for the marathon-capable fixture athlete. Every full week that is not a
    /// down week equals `off`'s (AC 95) but for a Daniels Base plan's hill-sprint reps, which pause
    /// on its down weeks (AC 115): a run carrying them is compared by its day and the whole units it
    /// was planned at, every other workout exactly. The per-run guard counts each down week as the
    /// week it replaced (`per_run_guards`). A later week the spike guard holds lower, as the down
    /// week's shorter runs lower its reference, need not equal `off`'s (`spike_held`).
    pub fn assert_down_weeks(plan: &GeneratedPlan, off: &GeneratedPlan, lower_bound: bool) {
        let spec = &plan.spec;
        let method = &spec.method;
        let unit = method.volume_unit();
        let rounding = progression_rule::rounding_unit(unit, DistanceUnit::MI);
        // A hill-sprint run counts at the whole units it was planned at, its reps riding inside them (AC 115).
        let volume = |index: i32| plan_fixtures::planned_week_volume(plan, index, unit);
        let runs = |p: &'_ GeneratedPlan, index: i32| -> Vec<PlannedWorkout> {
            p.workouts
                .iter()
                .filter(|w| w.week_index == index && w.kind != WorkoutKind::Race)
                .cloned()
                .collect()
        };
        let run = |w: &PlannedWorkout| plan_fixtures::step_volume(w, unit);
        let longest = |index: i32| {
            let longs: Vec<PlannedWorkout> = runs(plan, index)
                .into_iter()
                .filter(|w| w.kind == WorkoutKind::Long)
                .collect();
            assert_eq!(1, longs.len(), "one long run in week {index}: {longs:?}");
            run(&longs[0])
        };
        let flagged: Vec<_> = plan.weeks.iter().filter(|w| w.down_week).collect();

        assert!(
            off.weeks.iter().all(|w| !w.down_week),
            "AC 90 a plan with down weeks Off has none"
        );
        // AC 88-90, 97, 100: full weeks m(N + 1) through B − 2, through B − 1 in a Base plan, which has no peak to rest
        // for, less those whose week before cannot hold a long run and an easy run at the method minimum.
        let every = spec.down_week_every;
        let last_down_week = spec.build_weeks()
            - if spec.goal.r#type() == PlanType::Base {
                WEEKS_BEFORE_BASE_END
            } else {
                WEEKS_BEFORE_PEAK
            };
        let expected: Vec<Option<i32>> = match every {
            Some(every) if spec.weeks > MAX_WEEKS_WITHOUT => (1..=last_down_week)
                .filter(|it| it % (every + 1) == 0)
                .filter(|w| {
                    let previous = spec.week_index(w - 1);
                    floor_units(SHARE * volume(previous), rounding)
                        >= 2 * floor_units(method.easy_run_minimum(), rounding)
                        && floor_units(SHARE * longest(previous), rounding) as f64 * rounding
                            >= method.easy_run_minimum() - EPSILON
                })
                .map(Some)
                .collect(),
            _ => vec![],
        };
        assert_eq!(
            expected,
            flagged.iter().map(|w| w.full_week).collect::<Vec<_>>(),
            "AC 88-90, 97, 100 down weeks"
        );
        assert_eq!(
            off.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
            plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>(),
            "AC 100 phases"
        );

        let guards = plan_fixtures::per_run_guards(plan, off);

        for week in &flagged {
            let i = week.index;
            let previous = i - 1;
            let label = format!("down week {:?}", week.full_week);
            let down = runs(plan, i);
            assert!(
                volume(i) <= SHARE * volume(previous) + EPSILON,
                "AC 91 {label} {} vs {}",
                volume(i),
                volume(previous)
            );
            if lower_bound {
                let floor = SHARE * volume(previous) - progression_rule::rounding_tolerance(unit);
                // After a Daniels Upper week whose runs all sit at the band's longest run, every down-week run sits at
                // its long-run cap, within the rounding tolerance (strides' walk backs go uncounted): it holds no more.
                let cap = floor_units(SHARE * longest(previous) + EPSILON * rounding, rounding)
                    as f64
                    * rounding;
                let full = plan.intent.daniels_max_run.is_some()
                    && down.iter().all(|it| {
                        run(it) >= cap - progression_rule::rounding_tolerance(unit) - EPSILON
                    });
                assert!(
                    volume(i) >= floor - EPSILON || full,
                    "AC 92 {label} {} under {floor}",
                    volume(i)
                );
            }
            assert!(
                down.iter()
                    .all(|it| it.kind == WorkoutKind::Easy || it.kind == WorkoutKind::Long),
                "AC 93 {label} kinds {down:?}"
            );
            for leaf in down.iter().flat_map(plan_fixtures::leaves) {
                assert!(
                    DOWN_WEEK_LABELS.iter().any(|it| leaf.has_label(it)),
                    "AC 93 {label} step {leaf:?}"
                );
            }
            let strides = down
                .iter()
                .filter(|w| {
                    plan_fixtures::leaves(w)
                        .iter()
                        .any(|it| it.has_label(step_labels::STRIDES))
                })
                .count();
            assert!(
                strides
                    <= if method.id() == MethodId::Daniels {
                        1
                    } else {
                        0
                    },
                "AC 93 {label} {strides} runs with strides"
            );
            let long_cap = floor_units(SHARE * longest(previous) + EPSILON * rounding, rounding)
                as f64
                * rounding;
            let max_run = down.iter().map(run).fold(f64::NEG_INFINITY, f64::max);
            assert!(
                max_run <= long_cap + EPSILON,
                "AC 94 {label} longest {max_run} over {long_cap}"
            );
            for it in &down {
                assert!(
                    super::first_leaf(it).volume(unit, false)
                        >= method.easy_run_minimum() - EPSILON,
                    "AC 98 {label} {it:?}"
                );
            }
            assert_eq!(
                1,
                down.iter()
                    .filter(|it| it.kind == WorkoutKind::Long)
                    .count(),
                "AC 98 {label} keeps its long run"
            );
            assert!(
                down.iter().any(|it| it.kind == WorkoutKind::Easy),
                "AC 98 {label} keeps an easy run"
            );
            for index in [i, i + 1] {
                for it in runs(plan, index) {
                    assert!(
                        run(&it) <= guards[index as usize] + EPSILON,
                        "AC 99 week {index} run {it:?}"
                    );
                }
            }
        }

        let hills = |w: &PlannedWorkout| {
            plan_fixtures::leaves(w)
                .iter()
                .any(|it| it.has_label(step_labels::HILL_SPRINTS))
        };
        for week in plan
            .weeks
            .iter()
            .filter(|w| w.full_week.is_some() && !w.down_week)
        {
            let i = week.index;
            let same = |p: &GeneratedPlan| -> Vec<Same> {
                p.workouts
                    .iter()
                    .filter(|w| w.week_index == i)
                    .map(|it| {
                        if hills(it) {
                            Same::Hills(it.day, step_labels::HILL_SPRINTS, planned_units(it, unit))
                        } else {
                            Same::Other(it.day, it.name.clone(), it.description.clone(), it.volume)
                        }
                    })
                    .collect()
            };
            // A week after a down week may be held lower by the spike guard, whose 30 days read the down week's shorter
            // runs: then `off`'s week, run after `plan`'s weeks, breaks the guard, and the plan's is no larger.
            if same(off) != same(plan) && spike_held(plan, off, i, unit) {
                continue;
            }
            assert_eq!(same(off), same(plan), "AC 95 week {i}");
            if !plan.workouts.iter().any(|w| w.week_index == i && hills(w)) {
                assert_eq!(
                    off.weeks[i as usize].volume, week.volume,
                    "AC 95 week {i} volume"
                );
            } else {
                let planned = |p: &GeneratedPlan| plan_fixtures::planned_week_volume(p, i, unit);
                super::assert_near(
                    planned(off),
                    planned(plan),
                    EPSILON,
                    format!("AC 95 week {i} planned volume"),
                );
            }
        }
    }

    /// The whole rounding units `run` was planned at, its hill-sprint reps riding inside them (AC 115).
    fn planned_units(run: &PlannedWorkout, unit: VolumeUnit) -> i32 {
        (plan_fixtures::step_volume(run, unit)
            / progression_rule::rounding_unit(unit, DistanceUnit::MI)
            - EPSILON)
            .ceil() as i32
    }

    fn floor_units(volume: f64, unit: f64) -> i32 {
        (volume / unit + EPSILON).floor() as i32
    }
}

/// Mirrors `PostRaceChecks.kt`: SPEC AC 122–128 on a Post-race plan built without time away, from
/// its steps and the AC's own tables, never from the generator's recovery code.
mod post_race_checks {
    use std::collections::{BTreeMap, BTreeSet};

    use chrono::{Duration, NaiveDate};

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

    /// Recovery length in days by race distance (SPEC AC 122), in the Kotlin map's key order.
    pub const RECOVERY_DAYS: [(f64, i32); 6] = [
        (METERS_PER_MILE, 7),
        (FIVE_K_M, 7),
        (TEN_K_M, 7),
        (FIFTEEN_K_M, 14),
        (HALF_MARATHON_M, 35),
        (MARATHON_M, 35),
    ];

    /// The marathon's most runs by recovery week (SPEC AC 125).
    const MARATHON_RUNS: [usize; 5] = [3, 3, 4, 4, 5];

    // The labels a recovery run may carry after its easy step: Daniels' strides (SPEC AC 126).
    const STRIDE_LABELS: [&str; 2] = [step_labels::STRIDES, step_labels::WALK_BACK];

    fn recovery_days(distance_m: f64) -> i32 {
        RECOVERY_DAYS
            .iter()
            .find(|(d, _)| *d == distance_m)
            .map(|(_, days)| *days)
            .unwrap_or_else(|| panic!("no recovery length for {distance_m} m"))
    }

    /// Recovery day `day`'s share of V_race after a `distance_m` race, None on a rest day (SPEC AC 123, 124).
    fn share(distance_m: f64, day: i32) -> Option<f64> {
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

    /// AC 122–128 on `plan`: every run an easy step on a scheduled, kept, non-rest recovery day
    /// from the start date through the last recovery day; each exactly share × V_race (the plan's
    /// current volume) ÷ the runs its recovery week keeps, floored to the unit, within the per-run
    /// guard, however it compares with its week's other runs, as none is a long run (AC 126); every
    /// such day whose run reaches the method minimum holding one; and Daniels' strides on exactly
    /// one run of the last 7 days.
    pub fn assert_recovery_plan(plan: &GeneratedPlan) {
        let spec = &plan.spec;
        let post_race = match &spec.goal {
            PlanGoal::PostRace { race } => *race,
            other => panic!("Not a Post-race goal: {other:?}"),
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

        assert_eq!(PlanType::PostRace, plan.intent.plan_type);
        assert!(plan.later_race_note.is_none(), "AC 49");
        assert_eq!(last_day, spec.end_date(), "AC 122 end");
        assert!(
            plan.weeks.iter().all(|w| !w.down_week),
            "AC 126 no down week"
        );
        for it in &plan.weeks {
            assert_eq!(
                if it.full_week.is_none() {
                    None
                } else {
                    Some(PlanPhaseName::Base)
                },
                it.phase,
                "AC 126 phase {it:?}"
            );
        }

        // Each recovery week's kept run days: its scheduled ones nearest its end, at most the marathon's count (AC 125).
        let per_week = DAYS_PER_WEEK as i32;
        let kept: BTreeMap<i32, Vec<i32>> = (1..=days / per_week)
            .map(|r| {
                let scheduled: Vec<i32> = (per_week * (r - 1) + 1..=per_week * r)
                    .filter(|it| {
                        run_days.contains(&super::date_day(race_date + Duration::days(*it as i64)))
                    })
                    .collect();
                let take = if distance == MARATHON_M {
                    scheduled.len().min(MARATHON_RUNS[(r - 1) as usize])
                } else {
                    scheduled.len()
                };
                (r, scheduled[scheduled.len() - take..].to_vec())
            })
            .collect();
        let mut expected: BTreeMap<NaiveDate, f64> = BTreeMap::new();
        for kept_days in kept.values() {
            let runs = kept_days.len();
            for &day in kept_days {
                let date = race_date + Duration::days(day as i64);
                let Some(share) = share(distance, day) else {
                    continue;
                };
                if date < spec.start_date {
                    continue;
                }
                let week = ((date - spec.folder_start()).num_days() / DAYS_PER_WEEK) as usize;
                let guard = floor_to_step(guards[week] + EPSILON);
                expected.insert(date, floor_to_step(v_race * share / runs as f64).min(guard));
            }
        }

        if distance == MARATHON_M {
            for (r, kept_days) in &kept {
                let count = plan
                    .workouts
                    .iter()
                    .filter(|it| (day_of(it) + per_week - 1) / per_week == *r)
                    .count();
                assert!(
                    count <= MARATHON_RUNS[(*r - 1) as usize].min(spec.runs_per_week as usize)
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
                    STRIDE_LABELS.iter().any(|it| leaf.has_label(it)),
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
                super::assert_near(want, actual, EPSILON, format!("AC 124 {workout:?}"));
            }
        }
        let planned: BTreeSet<NaiveDate> = plan.workouts.iter().map(|w| w.date).collect();
        for (date, volume) in &expected {
            if *volume >= method.easy_run_minimum() - EPSILON {
                assert!(planned.contains(date), "AC 124 no run on {date}");
            }
        }

        let with_strides: Vec<&PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|it| plan_fixtures::leaves(it).len() > 1)
            .collect();
        match method.id() {
            MethodId::Daniels => {
                assert_eq!(1, with_strides.len(), "AC 126 strides on {with_strides:?}");
                assert!(
                    day_of(with_strides[0]) > days - per_week,
                    "AC 126 strides in the last 7 days"
                );
            }
            MethodId::Singles => {
                assert!(
                    with_strides.is_empty(),
                    "AC 126 Singles strides {with_strides:?}"
                )
            }
        }
    }
}
