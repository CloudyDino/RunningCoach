//! Mirrors `NonRacePlanTest.kt`: Base building and Maintenance plans (SPEC AC 110–121), measured from their steps.
//! [`Req`] and [`post_race_request`] give the sibling suites `PlanFixtures.request` and `postRaceRequest` with their
//! Kotlin defaults.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use super::down_weeks_test::down_week_checks;
use crate::anchor::AnchorCandidate;
use crate::constants::{MARATHON_M, TEN_K_M};
use crate::hard_days::WorkoutKind;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures::{self, spec};
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_goal::{PlanGoalInput, RecoveryRace};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation, ValidationError};
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::planned_week::PlanPhaseName;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::workout_model::{step_labels, StepIntensity, StepNode, VolumeUnit, Zone};

/// `PlanFixtures.request`'s named arguments at their Kotlin defaults, so a mirror names only the ones its Kotlin
/// call names; [`Req::build`] calls [`plan_fixtures::request`].
#[derive(Clone)]
pub(super) struct Req {
    pub method: TrainingMethod,
    pub weeks: i32,
    pub runs_per_week: i32,
    pub unavailable_days: BTreeSet<crate::plan_generator::DayNum>,
    pub long_run_day: Weekday,
    pub race_distance_m: f64,
    pub race_day: Weekday,
    pub ceiling: Option<f64>,
    pub anchor: Option<AnchorCandidate>,
    pub current_volume: Option<f64>,
    pub recent_longest_run: Option<f64>,
    pub down_week_every: Option<i32>,
    pub availability: PlanAvailability,
    pub limited_weekdays: BTreeMap<crate::plan_generator::DayNum, Option<i32>>,
    pub plan_type: PlanType,
    pub base_weeks: Option<i32>,
    pub post_race: Option<RecoveryRace>,
    pub v_race: Option<f64>,
}

impl Req {
    pub fn new(method: &TrainingMethod) -> Req {
        Req {
            method: method.clone(),
            weeks: 12,
            runs_per_week: 5,
            unavailable_days: BTreeSet::new(),
            long_run_day: Weekday::Sun,
            race_distance_m: TEN_K_M,
            race_day: Weekday::Sat,
            ceiling: Some(plan_fixtures::GENEROUS_CEILING),
            anchor: Some(plan_fixtures::five_k_anchor()),
            current_volume: Some(plan_fixtures::GENEROUS_CEILING),
            recent_longest_run: None,
            down_week_every: None,
            availability: PlanAvailability::none(),
            limited_weekdays: BTreeMap::new(),
            plan_type: PlanType::Race,
            base_weeks: None,
            post_race: None,
            v_race: None,
        }
    }

    pub fn build(&self) -> PlanRequest {
        plan_fixtures::request(
            &self.method,
            self.weeks,
            self.runs_per_week,
            &self.unavailable_days,
            self.long_run_day,
            self.race_distance_m,
            self.race_day,
            self.ceiling,
            self.anchor.clone(),
            self.current_volume,
            self.recent_longest_run,
            self.down_week_every,
            &self.availability,
            &self.limited_weekdays,
            self.plan_type,
            self.base_weeks,
            self.post_race,
            self.v_race,
        )
    }
}

/// `PlanFixtures.postRaceRequest` with its Kotlin defaults: the default start, 5 runs, the race the day before.
pub(super) fn post_race_request(method: &TrainingMethod, distance_m: f64) -> PlanRequest {
    let start = plan_request_validator::default_start_date(plan_fixtures::today());
    post_race_request_at(method, distance_m, start, 5, start - Duration::days(1))
}

/// `PlanFixtures.postRaceRequest` with every argument given.
pub(super) fn post_race_request_at(
    method: &TrainingMethod,
    distance_m: f64,
    start: NaiveDate,
    runs_per_week: i32,
    race_date: NaiveDate,
) -> PlanRequest {
    plan_fixtures::post_race_request(method, distance_m, start, runs_per_week, race_date)
}

const EPSILON: f64 = 1e-6;
const BASE_WEEKS: i32 = 10;
const MAINTENANCE_WEEKS: i32 = 16;
const HILL_SPRINT_SEC: i32 = 10;
const WALK_BACK_SEC: i32 = 90;
const FIRST_HILL_REPS: i32 = 2;
const FIRST_HILL_WEEK: i32 = 3;
const FOUR_HOURS: i32 = 14_400;
const MAX_HILL_REPS: i32 = 6;
const BLOCK_WEEKS: i32 = 4;
const T_BLOCK_WEEKS: [i32; 2] = [0, 2];

// Ceilings as factors: below the current volume (AC 119's min), and above a plan's current volume or peak (AC 60).
const BELOW_CURRENT: f64 = 0.8;
const CEILING_BOUND: f64 = 0.25;
const ABOVE_CURRENT: f64 = 1.3;

/// The Kotlin `base` with its defaults: `weeks = BASE_WEEKS`, `runs = 5`, `down_week_every = null`,
/// `ceiling = GENEROUS_CEILING`.
fn base(
    method: &TrainingMethod,
    weeks: i32,
    runs: i32,
    down_week_every: Option<i32>,
    ceiling: Option<f64>,
) -> PlanRequest {
    Req {
        runs_per_week: runs,
        ceiling,
        current_volume: Some(plan_fixtures::athlete_volume(method)),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(method)),
        down_week_every,
        plan_type: PlanType::Base,
        base_weeks: Some(weeks),
        ..Req::new(method)
    }
    .build()
}

fn base_default(method: &TrainingMethod) -> PlanRequest {
    base(
        method,
        BASE_WEEKS,
        5,
        None,
        Some(plan_fixtures::GENEROUS_CEILING),
    )
}

/// The Kotlin `maintenance` with its defaults: `runs = 5`, `ceiling = athleteVolume(method)`.
fn maintenance(method: &TrainingMethod, runs: i32, ceiling: Option<f64>) -> PlanRequest {
    Req {
        runs_per_week: runs,
        ceiling,
        current_volume: Some(plan_fixtures::athlete_volume(method)),
        recent_longest_run: Some(plan_fixtures::athlete_longest_run(method)),
        plan_type: PlanType::Maintenance,
        ..Req::new(method)
    }
    .build()
}

fn maintenance_default(method: &TrainingMethod) -> PlanRequest {
    maintenance(method, 5, Some(plan_fixtures::athlete_volume(method)))
}

fn generate(spec: &PlanSpec) -> GeneratedPlan {
    plan_generator::generate(spec).expect("a plan")
}

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

fn single_block(run: &PlannedWorkout) -> &crate::workout_model::RepeatBlock {
    let blocks: Vec<_> = run
        .steps
        .iter()
        .filter_map(|s| match s {
            StepNode::Repeat(b) => Some(b),
            _ => None,
        })
        .collect();
    assert_eq!(1, blocks.len(), "a single repeat block: {run:?}");
    blocks[0]
}

fn reps(run: &PlannedWorkout) -> i32 {
    single_block(run).reps
}

fn has_label(w: &PlannedWorkout, label: &str) -> bool {
    plan_fixtures::leaves(w).iter().any(|l| l.has_label(label))
}

/// Kotlin's `zipWithNext().filter { (a, b) -> b == a + 1 }`.
fn consecutive(clean: &[i32]) -> Vec<(i32, i32)> {
    clean
        .windows(2)
        .map(|p| (p[0], p[1]))
        .filter(|(a, b)| *b == a + 1)
        .collect()
}

#[test]
fn a_base_plan_is_the_lead_in_plus_n_full_weeks_all_base_with_no_taper_or_race_ac_111() {
    for method in plan_fixtures::methods() {
        plan_fixtures::for_each_validated_start_weekday(&base_default(&method), |spec| {
            let plan = generate(spec);

            assert_eq!(
                (spec.lead_in_weeks() + BASE_WEEKS) as usize,
                plan.weeks.len(),
                "{}",
                spec.start_date
            );
            let mut phases = vec![None; spec.lead_in_weeks() as usize];
            phases.extend(vec![Some(PlanPhaseName::Base); BASE_WEEKS as usize]);
            assert_eq!(
                phases,
                plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>()
            );
            assert!(plan.workouts.iter().all(|w| w.kind != WorkoutKind::Race));
            assert_eq!(
                spec.folder_start() + Duration::weeks(spec.weeks as i64) - Duration::days(1),
                spec.end_date()
            );
            assert!(plan
                .workouts
                .iter()
                .all(|w| (spec.start_date..=spec.end_date()).contains(&w.date)));
            assert_eq!(PlanType::Base, plan.intent.plan_type);
            plan_fixtures::assert_intent_holds(&plan);
        });
    }
}

#[test]
fn a_base_plan_builds_to_its_last_clean_week_no_week_above_its_level_its_default_target_the_safe_ramp_peak_ac_112_113(
) {
    // Both methods at N = 6, 10 and 30 full weeks, so a regression in B moves the default target (AC 113).
    for method in plan_fixtures::methods() {
        for weeks in [6, 10, 30] {
            let request = base(&method, weeks, 5, None, None);
            let target =
                plan_request_validator::default_ceiling(&request).expect("a default ceiling");
            let spec = spec(&PlanRequest {
                volume_ceiling: Some(target),
                ..request.clone()
            });
            let unit = method.volume_unit();
            let plan = generate(&spec);
            let step = progression_rule::per_session_step(unit, Some(plan.bands.e.fast_sec_per_mi));
            let levels =
                progression_rule::levels(spec.current_volume, spec.runs_per_week, step, weeks);
            // A hill-sprint run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
            let volume = |full_week: i32| {
                plan_fixtures::planned_week_volume(&plan, spec.week_index(full_week), unit)
            };
            let clean: Vec<i32> = (1..=weeks)
                .filter(|&it| !plan.weeks[spec.week_index(it) as usize].down_week)
                .collect();
            let rounding = progression_rule::rounding_tolerance(unit);
            // AC 113: the safe-ramp peak for N build weeks, week N's level or its runs at the per-run guard, landed
            // within the rounding the generator allows a week. A Daniels Upper week holds no run past 150 minutes
            // (`DanielsBands`).
            let peak = plan_fixtures::banded_target(
                &spec,
                &plan.bands,
                levels[(weeks - 1) as usize].min(
                    spec.runs_per_week as f64
                        * plan_fixtures::per_run_guards(&plan, &plan)
                            [spec.week_index(weeks) as usize],
                ),
            );
            let label = format!("{:?} {weeks} weeks", method.id());

            assert!(
                (peak - rounding - EPSILON..=peak + EPSILON).contains(&target),
                "AC 113 {target} for {peak} ({label})"
            );
            assert!(
                target > spec.current_volume,
                "the default target is above the current volume ({label})"
            );
            for it in 1..=weeks {
                assert!(
                    volume(it) <= target.min(levels[(it - 1) as usize]) + EPSILON,
                    "AC 112 week {it} {} ({label})",
                    volume(it)
                );
            }
            for (a, b) in consecutive(&clean) {
                assert!(
                    volume(b) >= volume(a) - EPSILON,
                    "AC 112 week {b} {} under week {a} {} ({label})",
                    volume(b),
                    volume(a)
                );
            }
            let last = *clean.last().expect("a clean week");
            for &it in &clean {
                assert!(
                    volume(last) >= volume(it) - EPSILON,
                    "AC 112 week {it} above the last ({label})"
                );
            }
            assert!(
                (target - volume(weeks)).abs() <= rounding,
                "the plan ends at its target ({label})"
            );
            plan_fixtures::assert_intent_holds(&plan);
        }
    }
}

#[test]
fn a_base_plan_held_at_a_ceiling_under_its_levels_never_falls_into_its_quality_weeks_ac_112() {
    for method in plan_fixtures::methods() {
        // 4 runs from a third of the athlete's volume to a ceiling under it: every week from the first T week holds
        // at the ceiling, its session and hill run landing under the plain easy runs they replace unless the plan
        // rebuilds.
        let volume = plan_fixtures::athlete_volume(&method);
        let request = plan_fixtures::request_with_basis(
            &base(
                &method,
                BASE_WEEKS,
                4,
                Some(3),
                Some(CEILING_BOUND * volume),
            ),
            |b| ProgressionBasis {
                current_volume: Some(volume / 3.0),
                recent_longest_run: None,
                ..b.clone()
            },
        );
        let plan = generate(&spec(&request));
        let spec = &plan.spec;
        let planned = |full_week: i32| {
            plan_fixtures::planned_week_volume(
                &plan,
                spec.week_index(full_week),
                method.volume_unit(),
            )
        };
        let clean: Vec<i32> = (1..=BASE_WEEKS)
            .filter(|&it| !plan.weeks[spec.week_index(it) as usize].down_week)
            .collect();

        assert!(
            planned(BASE_WEEKS)
                > spec.volume_ceiling - progression_rule::rounding_tolerance(method.volume_unit()),
            "held at the ceiling"
        );
        for (a, b) in consecutive(&clean) {
            assert!(
                planned(b) >= planned(a) - EPSILON,
                "AC 112 week {b} {} under week {a} {}",
                planned(b),
                planned(a)
            );
        }
        let last = *clean.last().expect("a clean week");
        for &it in &clean {
            assert!(
                planned(last) >= planned(it) - EPSILON,
                "AC 112 week {it} above the last"
            );
        }
        plan_fixtures::assert_intent_holds(&plan);
    }
}

#[test]
fn a_daniels_base_plan_holds_t_sessions_from_week_n_div_2_every_other_week_but_its_down_weeks_within_the_t_caps_ac_116(
) {
    // N, the down weeks every 3 and the T-session weeks of a Daniels Base plan (SPEC AC 116): N = 10 is the AC's
    // fixture, and odd N = 9 tells ⌊N/2⌋ from ⌈N/2⌉; its down weeks run through week 8, B − 1 (re-pinned 2026-12-05).
    let cases: [(i32, Vec<i32>, Vec<i32>); 2] =
        [(10, vec![4, 8], vec![5, 7, 9]), (9, vec![4, 8], vec![6])];
    for (weeks, down_weeks, quality_weeks) in cases {
        let method = daniels();
        let plan = generate(&spec(&base(
            &method,
            weeks,
            5,
            Some(3),
            Some(plan_fixtures::GENEROUS_CEILING),
        )));
        let sessions: Vec<_> = plan
            .workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Quality)
            .collect();

        assert_eq!(
            down_weeks.iter().copied().map(Some).collect::<Vec<_>>(),
            plan.weeks
                .iter()
                .filter(|w| w.down_week)
                .map(|w| w.full_week)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            (weeks / 2..=weeks)
                .step_by(2)
                .filter(|it| !down_weeks.contains(it))
                .collect::<Vec<_>>(),
            quality_weeks,
            "the fixture follows AC 116"
        );
        assert_eq!(
            quality_weeks.iter().copied().map(Some).collect::<Vec<_>>(),
            sessions
                .iter()
                .map(|s| plan.spec.full_week_of(s.week_index))
                .collect::<Vec<_>>()
        );
        for session in &sessions {
            let t = plan_fixtures::zone_volume(session, Zone::T, &plan.bands, method.volume_unit());
            assert!(t > 0.0, "{session:?}");
            assert!(
                t <= method.session_zone_caps()[&Zone::T] * plan.week_volume(session.week_index)
                    + EPSILON,
                "AC 116 T cap {session:?}"
            );
            let seconds =
                plan_fixtures::zone_volume(session, Zone::T, &plan.bands, VolumeUnit::TimeSec);
            assert!(
                seconds <= method.threshold_max_sec_per_session() as f64,
                "AC 116 {seconds} s of T in {session:?}"
            );
        }
        plan_fixtures::assert_intent_holds(&plan);
    }
}

#[test]
fn daniels_base_strides_start_in_week_2_and_hill_sprints_in_week_3_their_reps_continuing_past_skipped_weeks_ac_114_115(
) {
    // Runs per week and the hill weeks of a 10-week Daniels Base plan: with 5 runs every non-down week from 3; with 3
    // runs a quality week keeps one easy run besides the long run, so only weeks 3, 6 and 10 (SPEC AC 115).
    let cases: [(i32, Vec<i32>); 2] = [(5, vec![3, 5, 6, 7, 9, 10]), (3, vec![3, 6, 10])];
    for (runs, hill_weeks) in cases {
        let plan = generate(&spec(&base(
            &daniels(),
            BASE_WEEKS,
            runs,
            Some(3),
            Some(plan_fixtures::GENEROUS_CEILING),
        )));
        let spec = &plan.spec;
        let with_label = |label: &str| -> Vec<&PlannedWorkout> {
            plan.workouts
                .iter()
                .filter(|w| has_label(w, label))
                .collect()
        };
        let full_week_of = |w: &PlannedWorkout| spec.full_week_of(w.week_index);
        let strides = with_label(step_labels::STRIDES);
        let hills = with_label(step_labels::HILL_SPRINTS);

        let down: Vec<Option<i32>> = plan
            .weeks
            .iter()
            .filter(|w| w.down_week)
            .map(|w| w.full_week)
            .collect();
        let non_down: Vec<i32> = plan
            .weeks
            .iter()
            .filter_map(|w| w.full_week)
            .filter(|it| !down.contains(&Some(*it)))
            .collect();
        assert_eq!(
            non_down
                .iter()
                .filter(|&&it| it >= 2)
                .map(|&it| Some(it))
                .collect::<Vec<_>>(),
            strides
                .iter()
                .map(|w| full_week_of(w))
                .filter(|it| !down.contains(it))
                .collect::<Vec<_>>(),
            "AC 114 one strides run a week ({runs} runs)"
        );
        assert!(
            strides
                .iter()
                .all(|w| !full_week_of(w).is_none_or(|week| week < 2)),
            "AC 114 no strides before week 2"
        );
        assert_eq!(
            hill_weeks.iter().copied().map(Some).collect::<Vec<_>>(),
            hills.iter().map(|w| full_week_of(w)).collect::<Vec<_>>(),
            "AC 115 hill weeks"
        );
        assert_eq!(
            (0..hill_weeks.len() as i32)
                .map(|it| (FIRST_HILL_REPS + it).min(MAX_HILL_REPS))
                .collect::<Vec<_>>(),
            hills.iter().map(|w| reps(w)).collect::<Vec<_>>(),
            "AC 115 reps"
        );
        for run in &strides {
            let recovery = single_block(run).steps.last().expect("a recovery step");
            assert_eq!(
                Some(step_labels::WALK_BACK),
                recovery.label.as_deref(),
                "Daniels strides recovery: {run:?}"
            );
        }
        for run in &hills {
            assert_eq!(WorkoutKind::Easy, run.kind, "{run:?}");
            assert!(
                !strides.contains(run),
                "AC 115 hills on the strides run: {run:?}"
            );
            let block = single_block(run);
            let (sprint, walk) = (&block.steps[0], &block.steps[1]);
            assert_eq!(
                (Some(HILL_SPRINT_SEC), plan.bands.r),
                (sprint.duration_sec, sprint.pace),
                "AC 115 {sprint:?}"
            );
            assert_eq!(
                (Some(WALK_BACK_SEC), StepIntensity::Rest),
                (walk.duration_sec, walk.intensity),
                "AC 115 {walk:?}"
            );
            assert_eq!(
                Some(step_labels::WALK_BACK),
                walk.label.as_deref(),
                "Daniels hill-sprint recovery: {run:?}"
            );
        }
        plan_fixtures::assert_intent_holds(&plan);
    }
}

#[test]
fn a_daniels_base_week_its_capped_tuesday_leaves_two_uncapped_runs_carries_no_hill_sprints_on_them_ac_39_115(
) {
    // Runs Tue, Thu and Sun: uncapped, week 3 carries hill sprints; Tuesday capped leaves the long run and Thursday,
    // split evenly, so neither carries an extra.
    let request = base(
        &daniels(),
        BASE_WEEKS,
        3,
        None,
        Some(plan_fixtures::GENEROUS_CEILING),
    );
    let plain = generate(&spec(&request));
    let plan = generate(&spec(&PlanRequest {
        limited_weekdays: BTreeMap::from([(Weekday::Tue.num_days_from_monday(), Some(FOUR_HOURS))]),
        ..request.clone()
    }));
    let hills = |p: &GeneratedPlan| -> Vec<PlannedWorkout> {
        p.workouts
            .iter()
            .filter(|w| has_label(w, step_labels::HILL_SPRINTS))
            .cloned()
            .collect()
    };

    assert!(
        hills(&plain)
            .iter()
            .any(|w| plain.spec.full_week_of(w.week_index) == Some(FIRST_HILL_WEEK)),
        "the uncapped plan's week 3 carries hills"
    );
    // Every week's capped Tuesday splits it evenly, so no week carries hill sprints on any day, the capped one
    // included.
    assert_eq!(Vec::<PlannedWorkout>::new(), hills(&plan));
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn a_singles_base_plan_has_one_sub_t_session_in_its_quality_weeks_but_its_down_week_and_no_strides_or_hill_sprints_ac_116_117(
) {
    let method = singles();
    let plan = generate(&spec(&base(
        &method,
        BASE_WEEKS,
        5,
        Some(4),
        Some(plan_fixtures::GENEROUS_CEILING),
    )));
    let sessions: Vec<_> = plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Quality)
        .collect();

    // Singles' down weeks fall every 5th week, so week 5 is a down week without its session.
    assert_eq!(
        vec![Some(5)],
        plan.weeks
            .iter()
            .filter(|w| w.down_week)
            .map(|w| w.full_week)
            .collect::<Vec<_>>()
    );
    assert_eq!(
        vec![Some(7), Some(9)],
        sessions
            .iter()
            .map(|s| plan.spec.full_week_of(s.week_index))
            .collect::<Vec<_>>()
    );
    for it in &sessions {
        let seconds = plan_fixtures::zone_volume(it, Zone::SubT, &plan.bands, VolumeUnit::TimeSec);
        assert!(
            (1.0..=method.threshold_max_sec_per_session() as f64).contains(&seconds),
            "AC 116 {seconds} s of sub-T in {it:?}"
        );
    }
    let extras = [step_labels::STRIDES, step_labels::HILL_SPRINTS];
    assert!(
        plan.workouts
            .iter()
            .flat_map(plan_fixtures::leaves)
            .all(|leaf| !extras.iter().any(|l| leaf.has_label(l))),
        "AC 117"
    );
    plan_fixtures::assert_intent_holds(&plan);
}

#[test]
fn base_down_weeks_follow_the_cycle_through_f_minus_1_none_in_a_plan_of_8_weeks_or_fewer_ac_88_90()
{
    for method in plan_fixtures::methods() {
        // N full weeks and the start weekday: a Tuesday start adds the lead-in, which AC 90 counts.
        let mut cases: Vec<(i32, Weekday)> = [6, 8, 9, 12, 17]
            .into_iter()
            .map(|w| (w, Weekday::Mon))
            .collect();
        cases.extend([(7, Weekday::Tue), (8, Weekday::Tue), (9, Weekday::Tue)]);
        for (weeks, start_day) in cases {
            let mut start = plan_request_validator::default_start_date(plan_fixtures::today());
            while start.weekday() != start_day {
                start += Duration::days(1);
            }
            let spec = spec(&PlanRequest {
                start_date: Some(start),
                ..base(
                    &method,
                    weeks,
                    5,
                    Some(3),
                    Some(plan_fixtures::GENEROUS_CEILING),
                )
            });
            let plan = generate(&spec);
            // A Base plan has no peak to rest for, so its cycle runs on through the week before its last (user,
            // 2026-12-05).
            let expected: Vec<i32> = if spec.weeks <= 8 {
                Vec::new()
            } else {
                (4..=weeks - 1).step_by(4).collect()
            };
            if weeks == 17 {
                assert_eq!(
                    vec![4, 8, 12, 16],
                    expected,
                    "the user's 17-week Base plan at N = 3"
                );
            }

            assert_eq!(
                if start_day == Weekday::Mon {
                    weeks
                } else {
                    weeks + 1
                },
                spec.weeks,
                "{weeks} weeks from {start_day}"
            );
            assert_eq!(
                expected.iter().copied().map(Some).collect::<Vec<_>>(),
                plan.weeks
                    .iter()
                    .filter(|w| w.down_week)
                    .map(|w| w.full_week)
                    .collect::<Vec<_>>(),
                "{weeks} weeks from {start_day}"
            );
            // Every other week is as with down weeks Off, but for Daniels' hill-sprint reps (AC 95, 115).
            down_week_checks::assert_down_weeks(
                &plan,
                &generate(&PlanSpec {
                    down_week_every: None,
                    ..spec.clone()
                }),
                true,
            );
        }
    }
}

#[test]
fn a_maintenance_plan_is_the_lead_in_plus_16_weeks_at_its_target_all_base_with_no_down_week_ac_118_119(
) {
    for method in plan_fixtures::methods() {
        let request = PlanRequest {
            down_week_every: Some(3),
            ..maintenance(&method, 5, None)
        };
        let target = plan_request_validator::default_ceiling(&request);
        let unit = method.volume_unit();

        assert_eq!(
            request.basis.current_volume, target,
            "AC 119 a blank ceiling is the current volume"
        );
        // A ceiling above the current volume still holds the plan there; one below it holds the plan at the ceiling.
        let target = target.expect("a default ceiling");
        for ceiling in [2.0 * target, BELOW_CURRENT * target] {
            plan_fixtures::for_each_validated_start_weekday(
                &PlanRequest {
                    volume_ceiling: Some(ceiling),
                    ..request.clone()
                },
                |spec| {
                    let plan = generate(spec);
                    let guards = plan_fixtures::per_run_guards(&plan, &plan);

                    assert_eq!(
                        (spec.lead_in_weeks() + MAINTENANCE_WEEKS) as usize,
                        plan.weeks.len()
                    );
                    let mut phases = vec![None; spec.lead_in_weeks() as usize];
                    phases.extend(vec![Some(PlanPhaseName::Base); MAINTENANCE_WEEKS as usize]);
                    assert_eq!(
                        phases,
                        plan.weeks.iter().map(|w| w.phase).collect::<Vec<_>>()
                    );
                    assert!(
                        plan.weeks.iter().all(|w| !w.down_week)
                            && plan.workouts.iter().all(|w| w.kind != WorkoutKind::Race)
                    );
                    for index in spec.lead_in_weeks()..spec.weeks {
                        let expected = spec
                            .volume_ceiling
                            .min(spec.current_volume)
                            .min(spec.runs_per_week as f64 * guards[index as usize]);
                        let volume = plan_fixtures::week_step_volume(&plan, index, unit);
                        assert!(
                            (expected - progression_rule::rounding_tolerance(unit) - EPSILON
                                ..=expected + EPSILON)
                                .contains(&volume),
                            "AC 119 week {index} {volume}"
                        );
                    }
                    assert_eq!(PlanType::Maintenance, plan.intent.plan_type);
                    plan_fixtures::assert_intent_holds(&plan);
                },
            );
        }
    }
}

#[test]
fn a_maintenance_or_post_race_plan_gets_no_safe_build_notice_whatever_its_ceiling_a_base_plan_above_its_peak_does_ac_60_119(
) {
    for method in plan_fixtures::methods() {
        let maintenance = maintenance(&method, 5, None);
        let maintenance_plan = generate(&spec(&PlanRequest {
            volume_ceiling: Some(ABOVE_CURRENT * plan_fixtures::athlete_volume(&method)),
            ..maintenance.clone()
        }));
        let post_race = post_race_request(&method, MARATHON_M);
        let base = base(&method, BASE_WEEKS, 5, None, None);
        let base_peak = plan_request_validator::default_ceiling(&base).expect("a default ceiling");
        let base_plan = generate(&spec(&PlanRequest {
            volume_ceiling: Some(ABOVE_CURRENT * base_peak),
            ..base.clone()
        }));

        assert_eq!(
            None,
            plan_request_validator::safe_build_warning(
                &maintenance_plan,
                plan_request_validator::default_ceiling(&maintenance).expect("a default ceiling"),
            )
        );
        assert_eq!(
            None,
            plan_request_validator::safe_build_warning(
                &generate(&spec(&post_race)),
                plan_request_validator::default_ceiling(&post_race).expect("a default ceiling"),
            )
        );
        assert!(plan_request_validator::safe_build_warning(&base_plan, base_peak).is_some());
    }
}

#[test]
fn a_daniels_maintenance_plan_holds_one_session_a_week_t_in_weeks_1_and_3_of_each_block_and_r_in_2_and_4_and_strides_ac_120(
) {
    let method = daniels();
    plan_fixtures::for_each_validated_start_weekday(&maintenance_default(&method), |spec| {
        assert_maintenance_rotation(&generate(spec))
    });
}

/// AC 120 on a Daniels Maintenance `plan`: its blocks run from full week 1, whatever its lead-in.
fn assert_maintenance_rotation(plan: &GeneratedPlan) {
    let method = &plan.spec.method;
    for week in &plan.weeks {
        let Some(full_week) = week.full_week else {
            continue;
        };
        let workouts: Vec<_> = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == week.index)
            .collect();
        let quality: Vec<_> = workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Quality)
            .collect();
        assert_eq!(1, quality.len(), "one session in week {full_week}");
        let session = quality[0];
        // Weeks 1 and 3 of each 4-week block hold T, weeks 2 and 4 R.
        let expected = if T_BLOCK_WEEKS.contains(&((full_week - 1) % BLOCK_WEEKS)) {
            Zone::T
        } else {
            Zone::R
        };
        let zone_volume =
            plan_fixtures::zone_volume(session, expected, &plan.bands, method.volume_unit());
        assert!(zone_volume > 0.0, "AC 120 week {full_week} {session:?}");
        assert!(
            zone_volume
                <= method.session_zone_caps()[&expected] * plan.week_volume(week.index) + EPSILON,
            "AC 120 cap {session:?}"
        );
        assert_eq!(
            1,
            workouts
                .iter()
                .filter(|w| has_label(w, step_labels::STRIDES))
                .count(),
            "AC 120 strides"
        );
    }
    plan_fixtures::assert_intent_holds(plan);
}

#[test]
fn a_singles_maintenance_week_holds_as_many_sub_t_sessions_as_a_race_plans_build_week_each_within_the_caps_ac_121(
) {
    for runs in [5, 6] {
        let method = singles();
        let plan = generate(&spec(&maintenance(
            &method,
            runs,
            Some(plan_fixtures::athlete_volume(&method)),
        )));
        let race_week = generate(&spec(
            &Req {
                runs_per_week: runs,
                current_volume: Some(plan_fixtures::athlete_volume(&method)),
                ..Req::new(&method)
            }
            .build(),
        ));
        let mut per_week: BTreeMap<i32, usize> = BTreeMap::new();
        for w in race_week
            .workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Quality)
        {
            *per_week.entry(w.week_index).or_default() += 1;
        }
        let build_week_sessions = *per_week.values().max().expect("a session week");

        assert_eq!(
            if runs <= 5 { 2 } else { 3 },
            build_week_sessions,
            "{runs} runs"
        );
        for week in &plan.weeks {
            let sessions: Vec<_> = plan
                .workouts
                .iter()
                .filter(|w| w.week_index == week.index && w.kind == WorkoutKind::Quality)
                .collect();
            assert_eq!(
                build_week_sessions,
                sessions.len(),
                "week {:?} ({runs} runs)",
                week.full_week
            );
            for it in &sessions {
                let seconds =
                    plan_fixtures::zone_volume(it, Zone::SubT, &plan.bands, VolumeUnit::TimeSec);
                assert!(
                    (1.0..=method.threshold_max_sec_per_session() as f64).contains(&seconds),
                    "AC 121 {seconds} s of sub-T in {it:?}"
                );
            }
        }
        plan_fixtures::assert_intent_holds(&plan);
    }
}

#[test]
fn base_weeks_outside_6_30_are_a_field_error_and_plans_without_a_race_need_no_race_date_or_distance_ac_110(
) {
    let method = daniels();
    for weeks in [5, 31] {
        let PlanValidation::Invalid { errors } = plan_request_validator::validate(&base(
            &method,
            weeks,
            5,
            None,
            Some(plan_fixtures::GENEROUS_CEILING),
        )) else {
            panic!("{weeks} weeks: not Invalid");
        };
        assert_eq!(
            vec![ValidationError {
                field: plan_request_validator::FIELD_WEEKS.to_string(),
                message: "Choose 6 to 30 weeks.".to_string(),
            }],
            errors
        );
    }
    for request in [base_default(&method), maintenance_default(&method)] {
        assert_eq!(None, spec(&request).race_date());
    }
    let race_request = Req::new(&method).build();
    let PlanGoalInput::Race { distance_m, .. } = race_request.goal else {
        panic!("not a race goal");
    };
    let no_race_date = PlanRequest {
        goal: PlanGoalInput::Race {
            date: None,
            distance_m,
        },
        ..race_request.clone()
    };
    let PlanValidation::Invalid { errors } = plan_request_validator::validate(&no_race_date) else {
        panic!("no race date: not Invalid");
    };
    assert_eq!(
        vec![ValidationError {
            field: plan_request_validator::FIELD_RACE_DATE.to_string(),
            message: "Choose a race date.".to_string(),
        }],
        errors
    );
    assert_eq!(
        plan_request_validator::DEFAULT_BASE_WEEKS,
        spec(&PlanRequest {
            goal: PlanGoalInput::Base {
                weeks: plan_request_validator::DEFAULT_BASE_WEEKS,
            },
            ..base_default(&method)
        })
        .full_weeks()
    );
}
