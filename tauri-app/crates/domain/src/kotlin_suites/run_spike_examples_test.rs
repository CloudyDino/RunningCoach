//! Mirrors `RunSpikeExamplesTest.kt`: worked examples of the single-run spike guard (DOMAIN "Single-run spike
//! guard"), each plan as the generator builds it with the guard and as it built it before
//! (`run_spike_guard::generating` off), week by week.
//!
//! Deviation: Kotlin's `plans` builds the guard-off plan by turning `RunSpikeGuard.generating` off. In Rust that
//! is the process-wide `run_spike_guard::set_generating`, and cargo runs tests in parallel, so turning it off in a
//! default test would let other tests' plans generate unguarded. Each of the two tests that need the guard-off
//! plan keeps its guard-on assertions in the default test. Its guard-off assertions live in an `#[ignore]`d
//! `…_without_the_guard` companion; run those alone with `-- --ignored --test-threads=1`.

use chrono::{Duration, NaiveDate, Weekday};

use crate::anchor::{AnchorCandidate, AnchorSource};
use crate::constants::{FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M};
use crate::hard_days::WorkoutKind;
use crate::plan_fixtures::{self, assert_intent_holds};
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_grid::{self, Ceiling, Outcome};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_type::PlanType;
use crate::run_spike_guard::{self, RunVolume};
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::workout_model::DistanceUnit;

use super::non_race_plan_test::Req;

const MILE: f64 = METERS_PER_MILE;

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn plan_of(case: &plan_grid::Case) -> GeneratedPlan {
    match plan_grid::outcome(case) {
        Outcome::Plan { plan, .. } => *plan,
        Outcome::NotOk { validation } => panic!("not a plan: {validation:?}"),
    }
}

/// `case`'s plan with the guard and without it, as the plan builder builds them, a blank ceiling at its default.
/// Turns the process-wide guard off for the second plan: call it only from an `#[ignore]`d test run alone.
fn plans(case: &plan_grid::Case) -> (GeneratedPlan, GeneratedPlan) {
    let with = plan_of(case);
    run_spike_guard::set_generating(false);
    let without = std::panic::catch_unwind(|| plan_of(case));
    run_spike_guard::set_generating(true);
    (
        with,
        without.unwrap_or_else(|e| std::panic::resume_unwind(e)),
    )
}

/// Each week's volume and longest run, in miles.
fn weeks(plan: &GeneratedPlan) -> Vec<String> {
    plan.weeks
        .iter()
        .map(|week| {
            let longest = plan
                .workouts
                .iter()
                .filter(|it| it.week_index == week.index && it.kind != WorkoutKind::Race)
                .map(|it| it.volume)
                .fold(None, |m: Option<f64>, v| Some(m.map_or(v, |m| m.max(v))))
                .unwrap_or(0.0);
            format!("{:.1}/{:.1}", week.volume / MILE, longest / MILE)
        })
        .collect()
}

fn case(distance_m: f64, runs: i32, weeks: i32, miles: f64, longest_miles: f64) -> plan_grid::Case {
    plan_grid::Case {
        method: daniels(),
        distance_m,
        runs,
        weeks,
        miles,
        ceiling: Ceiling::Blank,
        vdot: 33.8,
        unit: DistanceUnit::MI,
        down_weeks: false,
        past_peak: false,
        longest_miles: Some(longest_miles),
    }
}

fn beginner() -> plan_grid::Case {
    case(FIVE_K_M, 3, 12, 9.0, 2.0)
}

fn users_half() -> plan_grid::Case {
    // 4 runs a week, VDOT 33.8, the ceiling blank.
    case(HALF_MARATHON_M, 4, 19, 5.8, 7.1)
}

#[test]
fn a_9_mi_a_week_beginner_whose_longest_run_of_the_past_30_days_is_2_mi_starts_at_2_6_mi_runs_and_builds_by_1_3_times(
) {
    let with = plan_of(&beginner());
    println!(
        "2 mi beginner, weekly volume/longest run in mi:\n  after  {:?}",
        weeks(&with)
    );

    assert_intent_holds(&with);
    for it in with.workouts.iter().filter(|it| it.week_index == 0) {
        assert!(it.volume <= 2.6 * MILE + 1e-6, "{it:?}");
    }
    // Each week's longest run is at most 1.3 times the one before it, as the guard reads the last 30 days.
    let longest: Vec<f64> = with.weeks[..with.weeks.len() - 1]
        .iter()
        .map(|w| {
            with.workouts
                .iter()
                .filter(|it| it.week_index == w.index)
                .map(|it| it.volume)
                .fold(f64::NEG_INFINITY, f64::max)
        })
        .collect();
    for pair in longest.windows(2) {
        assert!(pair[1] <= 1.3 * pair[0] + 1e-6, "{longest:?}");
    }
}

#[test]
#[ignore = "toggles the process-wide run_spike_guard::set_generating; run alone with --ignored --test-threads=1"]
fn a_9_mi_a_week_beginner_whose_longest_run_of_the_past_30_days_is_2_mi_starts_at_2_6_mi_runs_and_builds_by_1_3_times_without_the_guard(
) {
    let (with, without) = plans(&beginner());
    println!(
        "2 mi beginner, weekly volume/longest run in mi:\n  before {:?}\n  after  {:?}",
        weeks(&without),
        weeks(&with)
    );

    assert!(
        without
            .workouts
            .iter()
            .filter(|it| it.week_index == 0)
            .any(|it| it.volume > 2.6 * MILE),
        "without the guard week 1 spikes"
    );
}

#[test]
fn the_users_19_week_daniels_half_from_5_8_mi_a_week_and_a_7_1_mi_longest_run() {
    let with = plan_of(&users_half());
    println!(
        "user's half, weekly volume/longest run in mi:\n  after  {:?}",
        weeks(&with)
    );

    assert_intent_holds(&with);
}

#[test]
#[ignore = "toggles the process-wide run_spike_guard::set_generating; run alone with --ignored --test-threads=1"]
fn the_users_19_week_daniels_half_from_5_8_mi_a_week_and_a_7_1_mi_longest_run_without_the_guard() {
    let (with, without) = plans(&users_half());
    println!(
        "user's half, weekly volume/longest run in mi:\n  before {:?}\n  after  {:?}",
        weeks(&without),
        weeks(&with)
    );

    // The 7.1 mi run covers the first four weeks, and the plan's runs build no faster than 1.3 times its own: the
    // guard changes nothing.
    assert_eq!(without.workouts, with.workouts);
}

#[test]
fn a_long_run_about_to_leave_the_30_day_window_blocks_no_plan_its_weeks_own_runs_keep_within_the_guard(
) {
    // Singles, 5 h a week over 4 runs, after a 40 min run and three of 15 min. Read from the runs before the plan
    // alone, a day of week 1 whose window has lost the 40 min run allows 19.5 min, under the 20 min shortest run; but
    // by then the week's own earlier runs are in that window, so the plan builds wherever the 40 min run falls.
    let method = TrainingMethod::Singles(SinglesMethod::default());
    for days_before in [23_i64, 25, 30] {
        let start = plan_fixtures::start();
        let history: Vec<RunVolume> = [days_before, 20, 13, 6]
            .iter()
            .enumerate()
            .map(|(i, &days)| RunVolume {
                date: start - Duration::days(days),
                volume: (if i == 0 { 40.0 } else { 15.0 }) * 60.0,
            })
            .collect();
        let request = plan_fixtures::request_with_basis(
            &Req {
                runs_per_week: 4,
                current_volume: Some(5.0 * 3600.0),
                ..Req::new(&method)
            }
            .build(),
            |b| crate::progression_rule::ProgressionBasis {
                recent_runs: history.clone(),
                ..b.clone()
            },
        );

        let validation = plan_request_validator::validate(&request);

        assert!(
            matches!(validation, PlanValidation::Ok { .. }),
            "40 min run {days_before} days before: {validation:?}"
        );
        assert_intent_holds(&plan_fixtures::generate(&request));
    }
}

#[test]
fn hill_sprints_that_shorten_the_run_a_long_run_is_guarded_by_leave_the_week_without_them_so_a_4_run_base_plan_fits(
) {
    // Daniels Base, 20 weeks, 4 runs a week, from 6 mi. A full week's long run is held to 1.3 times its own Monday
    // run; the hill sprints that Monday would carry count their walk backs as no distance, so the Monday run falls
    // short of the units it was built at and the long run passes the guard. Before, that left the default ceiling
    // without a fitting plan, though the 3- and 5-run plans built.
    let start = plan_fixtures::start();
    let history: Vec<RunVolume> = (1..=4)
        .flat_map(|week: i64| {
            let saturday: NaiveDate = start - Duration::days(7 * week - 5);
            [5_i64, 3, 0].into_iter().map(move |days_before| RunVolume {
                date: saturday - Duration::days(days_before),
                volume: (if days_before == 0 { 3.0 } else { 1.5 }) * MILE,
            })
        })
        .collect();
    let anchor = AnchorCandidate {
        source: AnchorSource::Manual,
        date: plan_fixtures::five_k_anchor().date,
        distance_m: FIVE_K_M,
        time_sec: 1980.0,
        activity_id: None,
    };

    for runs in 3..=5 {
        let request = plan_fixtures::request_with_basis(
            &Req {
                runs_per_week: runs,
                long_run_day: Weekday::Sat,
                ceiling: None,
                anchor: Some(anchor.clone()),
                current_volume: Some(6.0 * MILE),
                recent_longest_run: Some(3.0 * MILE),
                plan_type: PlanType::Base,
                base_weeks: Some(20),
                ..Req::new(&daniels())
            }
            .build(),
            |b| crate::progression_rule::ProgressionBasis {
                recent_runs: history.clone(),
                ..b.clone()
            },
        );
        let ceiling = plan_request_validator::default_ceiling(&request);

        let validation = plan_request_validator::validate(&PlanRequest {
            volume_ceiling: ceiling,
            ..request.clone()
        });

        let PlanValidation::Ok { spec } = &validation else {
            panic!(
                "{runs} runs a week at {:?} mi: {validation:?}",
                ceiling.map(|it| it / MILE)
            );
        };
        assert_intent_holds(&plan_generator::generate(spec).expect("a plan"));
    }
}

#[test]
fn a_plan_whose_time_away_ends_shortly_before_its_peak_passes_its_own_checks_card_the_weeks_the_guard_held_left_out(
) {
    // Weeks away cut the runs the guard reads, so it holds the weeks after them below their build, the peak's run-up
    // among them: those weeks are stored in the plan's intent, and rule 5 leaves them out of the peak's shape as the
    // generator did.
    for ((distance_m, weeks, runs), away_weeks) in
        [((MARATHON_M, 12, 4), 3_i64), ((TEN_K_M, 16, 6), 2)]
    {
        let volume = 15.0 * MILE;
        let request = Req {
            weeks,
            runs_per_week: runs,
            race_distance_m: distance_m,
            current_volume: Some(volume),
            ceiling: Some(volume * 1.5),
            ..Req::new(&daniels())
        }
        .build();
        let PlanValidation::Ok { spec } = plan_request_validator::validate(&request) else {
            panic!("not Ok");
        };
        let peak_monday = spec.folder_start() + Duration::weeks(spec.peak_week_index() as i64);
        let last = peak_monday - Duration::days(15);
        let away = plan_fixtures::away(
            &[last - Duration::days(7 * away_weeks - 1)..=last],
            crate::availability::Availability::Unavailable,
            None,
        );

        let plan = plan_fixtures::generate(&PlanRequest {
            availability: away,
            ..request.clone()
        });

        assert!(
            !plan.intent.guard_held_weeks.is_empty(),
            "{:?}: the guard holds a week after the time away",
            (distance_m, weeks, runs)
        );
        assert_intent_holds(&plan);
        // Not mirrored: the plan record round trip through `DtoMapping.planRecord`/`DtoMapping.planIntent`, which
        // lives in the app crate (`crates/app/src/dto_mapping.rs`) the domain crate cannot depend on.
    }
}
