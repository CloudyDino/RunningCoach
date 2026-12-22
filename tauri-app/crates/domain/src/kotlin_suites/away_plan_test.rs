//! Mirrors `AwayPlanTest.kt`: dated away days in the generator (SPEC AC 25, 29, 39-45, 182, 208,
//! 209, 212), measured against the plan without them.
//!
//! Kotlin's `java.time.DayOfWeek` becomes [`Weekday`] where the fixtures take it and [`DayNum`]
//! where the generator's schedule returns it; Kotlin's named arguments to `athleteRequest` become
//! the [`Athlete`] builder.

use std::collections::{BTreeMap, BTreeSet};
use std::ops::RangeInclusive;
use std::panic::{catch_unwind, AssertUnwindSafe};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::availability::Availability;
use crate::away_checks::assert_away_plan;
use crate::constants::{FIVE_K_M, HALF_MARATHON_M, METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::daniels_plan_builder::DanielsPlanBuilder;
use crate::date_stretch::DateStretch;
use crate::down_weeks;
use crate::hard_days::WorkoutKind;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, DayNum, GeneratedPlan, MethodPlanBuilder, FRI, SAT, SUN, WED};
use crate::plan_goal::{PlanGoal, PlanGoalInput};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator;
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule;
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::workout_model::{DistanceUnit, VolumeUnit};

const WEEKDAYS: [Weekday; 7] = [
    Weekday::Mon,
    Weekday::Tue,
    Weekday::Wed,
    Weekday::Thu,
    Weekday::Fri,
    Weekday::Sat,
    Weekday::Sun,
];

/// The Kotlin `athleteRequest`'s named arguments, at its defaults.
struct Athlete {
    runs: i32,
    weeks: i32,
    ceiling_factor: f64,
    down_week_every: Option<i32>,
    availability: PlanAvailability,
    unavailable: BTreeSet<DayNum>,
    race_day: Weekday,
    long_run_day: Weekday,
}

fn athlete(method: &TrainingMethod, configure: impl FnOnce(&mut Athlete)) -> PlanRequest {
    let mut a = Athlete {
        runs: 5,
        weeks: 12,
        ceiling_factor: 1.0,
        down_week_every: None,
        availability: PlanAvailability::none(),
        unavailable: BTreeSet::new(),
        race_day: Weekday::Sat,
        long_run_day: Weekday::Sun,
    };
    configure(&mut a);
    plan_fixtures::athlete_request(
        method,
        a.runs,
        a.weeks,
        a.ceiling_factor,
        a.down_week_every,
        &a.availability,
        &BTreeMap::new(),
        &a.unavailable,
        a.race_day,
        a.long_run_day,
    )
}

fn plain(method: &TrainingMethod) -> PlanRequest {
    athlete(method, |_| {})
}

/// The Kotlin `PlanFixtures.day`, from the default start's Monday.
fn day(week: i32, day_of_week: Weekday) -> NaiveDate {
    plan_fixtures::day(week, day_of_week, plan_fixtures::start())
}

fn one(week: i32, day_of_week: Weekday) -> RangeInclusive<NaiveDate> {
    day(week, day_of_week)..=day(week, day_of_week)
}

fn away(ranges: &[RangeInclusive<NaiveDate>]) -> PlanAvailability {
    plan_fixtures::away(ranges, Availability::Unavailable, None)
}

fn weekday(day: DayNum) -> Weekday {
    WEEKDAYS[day as usize]
}

fn num(day: Weekday) -> DayNum {
    day.num_days_from_monday()
}

fn week_of(plan: &GeneratedPlan, week: i32) -> Vec<PlannedWorkout> {
    plan.workouts
        .iter()
        .filter(|w| w.week_index == week)
        .cloned()
        .collect()
}

fn volume(workouts: &[PlannedWorkout]) -> f64 {
    workouts.iter().map(|w| w.volume).kotlin_sum()
}

fn days_before(w: &PlannedWorkout, race: Option<NaiveDate>) -> i64 {
    (race.expect("a race plan has a race date") - w.date).num_days()
}

fn generate(spec: &PlanSpec) -> GeneratedPlan {
    plan_generator::generate(spec).expect("the spec generates a plan")
}

fn without_availability(spec: &PlanSpec) -> PlanSpec {
    PlanSpec {
        availability: PlanAvailability::none(),
        ..spec.clone()
    }
}

/// Short, spanning, peak-week, lead-in, race-week and taper away periods of a 12-week plan, to a
/// Saturday race but where the race day names another, as the Kotlin `PATTERNS` and `RACE_DAYS`.
fn patterns() -> Vec<(&'static str, PlanAvailability, Weekday)> {
    vec![
        (
            "Tue-Wed week 3",
            away(&[day(3, Weekday::Tue)..=day(3, Weekday::Wed)]),
            Weekday::Sat,
        ),
        (
            "Fri week 4 to Tue week 5",
            away(&[day(4, Weekday::Fri)..=day(5, Weekday::Tue)]),
            Weekday::Sat,
        ),
        (
            "peak week",
            away(&[day(8, Weekday::Mon)..=day(8, Weekday::Sun)]),
            Weekday::Sat,
        ),
        (
            "Wed-Sun week 0",
            away(&[day(0, Weekday::Wed)..=day(0, Weekday::Sun)]),
            Weekday::Sat,
        ),
        (
            "race week Thu-Sun",
            away(&[day(11, Weekday::Thu)..=day(11, Weekday::Sun)]),
            Weekday::Sat,
        ),
        (
            "taper weeks",
            away(&[day(9, Weekday::Sat)..=day(10, Weekday::Wed)]),
            Weekday::Sat,
        ),
        // F-1's Thursday and weekend before a Monday race: the long run and sessions move into the
        // taper windows.
        (
            "F-1 Thu, Sat-Sun, Monday race",
            away(&[
                one(10, Weekday::Thu),
                day(10, Weekday::Sat)..=day(10, Weekday::Sun),
            ]),
            Weekday::Mon,
        ),
    ]
}

#[test]
fn an_away_plan_keeps_every_away_rule_from_every_start_weekday() {
    for method in plan_fixtures::methods() {
        for runs in [3, 5] {
            for ceiling in [1.0, 1e6] {
                for (pattern, availability, race_day) in patterns() {
                    let case =
                        format!("{:?} runs={runs} ceiling ×{ceiling} {pattern}", method.id());
                    let request = athlete(&method, |a| {
                        a.runs = runs;
                        a.ceiling_factor = ceiling;
                        a.availability = availability.clone();
                        a.race_day = race_day;
                    });
                    let base = plan_fixtures::spec(&request);

                    plan_fixtures::for_each_start_weekday(&base, |spec| {
                        let result = catch_unwind(AssertUnwindSafe(|| {
                            let plan = generate(spec);
                            assert_away_plan(&plan, &generate(&without_availability(spec)));
                        }));
                        if let Err(e) = result {
                            let message = e
                                .downcast_ref::<String>()
                                .cloned()
                                .or_else(|| e.downcast_ref::<&str>().map(|s| s.to_string()))
                                .unwrap_or_default();
                            panic!("{case}: start {}: {message}", spec.start_date.weekday());
                        }
                    });
                }
            }
        }
    }
}

#[test]
fn with_sat_sun_away_a_5_run_week_runs_only_mon_tue_and_thu_at_most_0_6_of_its_target_its_long_run_on_thursday_ac_29_41(
) {
    for method in plan_fixtures::methods() {
        // Wednesday and Friday off leave the run days Mon, Tue, Thu, Sat and Sun, the long run on Sunday.
        let away = away(&[day(4, Weekday::Sat)..=day(4, Weekday::Sun)]);
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.unavailable = BTreeSet::from([WED, FRI]);
            a.availability = away;
        }));
        let week = week_of(&plan, 4);

        assert_eq!(
            vec![
                Weekday::Mon,
                Weekday::Tue,
                Weekday::Thu,
                Weekday::Sat,
                Weekday::Sun
            ],
            plan_generator::schedule(&plan.spec)
                .run_days
                .into_iter()
                .map(weekday)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![Weekday::Mon, Weekday::Tue, Weekday::Thu],
            week.iter().map(|w| w.date.weekday()).collect::<Vec<_>>()
        );
        assert!(
            volume(&week) <= 0.6 * volume(&week_of(&no_away, 4)) + 1e-6,
            "AC 29 {}",
            volume(&week)
        );
        let longs: Vec<_> = week
            .iter()
            .filter(|w| w.kind == WorkoutKind::Long)
            .collect();
        assert_eq!(1, longs.len());
        assert_eq!(Weekday::Thu, longs[0].date.weekday(), "AC 41");
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn a_3_run_week_with_one_away_day_splits_its_two_runs_evenly_within_every_cap_ac_39() {
    for method in plan_fixtures::methods() {
        let no_away_schedule =
            plan_generator::schedule(&plan_fixtures::spec(&athlete(&method, |a| a.runs = 3)));
        let away_day = weekday(
            *no_away_schedule
                .run_days
                .iter()
                .find(|&&d| d != SUN)
                .expect("a run day not Sunday"),
        );
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.runs = 3;
            a.availability = away(&[one(5, away_day)]);
        }));
        let week = week_of(&plan, 5);
        let unit = method.volume_unit();
        let volumes: Vec<f64> = week
            .iter()
            .map(|w| plan_fixtures::step_volume(w, unit))
            .collect();

        let mut kinds: Vec<WorkoutKind> = week.iter().map(|w| w.kind).collect();
        kinds.sort_by_key(|k| *k as u8);
        assert_eq!(
            vec![WorkoutKind::Easy, WorkoutKind::Long],
            kinds,
            "{week:?}"
        );
        assert!(
            (volumes[0] - volumes[1]).abs()
                <= progression_rule::rounding_unit(unit, DistanceUnit::MI) + 1e-6,
            "{volumes:?}"
        );
        let max = volumes.iter().cloned().fold(f64::NEG_INFINITY, f64::max);
        assert!(
            method.long_run_passes_share(max, &volumes, 0),
            "{volumes:?}"
        );
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn a_week_left_one_run_holds_one_easy_run_and_a_week_with_every_run_day_away_holds_none_ac_40() {
    for method in plan_fixtures::methods() {
        let run_days: Vec<Weekday> =
            plan_generator::schedule(&plan_fixtures::spec(&athlete(&method, |a| a.runs = 3)))
                .run_days
                .into_iter()
                .map(weekday)
                .collect();
        let (first, second) = (run_days[0], run_days[1]);
        let away = away(&[
            one(3, first),
            one(3, second),
            day(6, Weekday::Mon)..=day(6, Weekday::Sun),
        ]);
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.runs = 3;
            a.availability = away;
        }));

        let one_left = week_of(&plan, 3);
        assert_eq!(
            vec![(WorkoutKind::Easy, run_days[2])],
            one_left
                .iter()
                .map(|w| (w.kind, w.date.weekday()))
                .collect::<Vec<_>>()
        );
        assert_eq!(Vec::<PlannedWorkout>::new(), week_of(&plan, 6));
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn an_away_quality_day_moves_the_session_to_another_free_run_day_and_a_week_without_room_drops_it_ac_42(
) {
    let method = TrainingMethod::Singles(SinglesMethod::default());
    let schedule = plan_generator::schedule(&plan_fixtures::spec(&plain(&method)));
    let session_days = &schedule.quality_days;
    // Week 5 loses one session day; week 6 keeps two run days, the long run and an easy run, so no session.
    let keep: Vec<DayNum> = schedule
        .run_days
        .iter()
        .copied()
        .filter(|&d| d == SUN || d == session_days[0])
        .collect();
    let week6: Vec<DayNum> = schedule
        .run_days
        .iter()
        .copied()
        .filter(|d| !keep.contains(d))
        .collect();
    let mut ranges = vec![one(5, weekday(session_days[0]))];
    ranges.extend(week6.iter().map(|&d| one(6, weekday(d))));
    let away = away(&ranges);
    let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| a.availability = away));
    let sessions = |p: &GeneratedPlan, week: i32| -> Vec<PlannedWorkout> {
        p.workouts
            .iter()
            .filter(|w| w.week_index == week && w.kind == WorkoutKind::Quality)
            .cloned()
            .collect()
    };

    assert_eq!(
        sessions(&no_away, 5).len(),
        sessions(&plan, 5).len(),
        "{:?}",
        sessions(&plan, 5)
    );
    assert!(sessions(&plan, 5)
        .iter()
        .all(|w| num(w.date.weekday()) != session_days[0]));
    // The moved sessions are spaced as the schedule spaces them, round the long run, on the days left.
    let open: Vec<DayNum> = plan_generator::schedule(&plan.spec)
        .run_days
        .into_iter()
        .filter(|&d| d != session_days[0] && d != SUN)
        .collect();
    assert_eq!(
        plan_generator::pick_spaced(
            &open,
            sessions(&plan, 5).len() as i32,
            &BTreeSet::from([SUN])
        ),
        sessions(&plan, 5)
            .iter()
            .map(|w| num(w.date.weekday()))
            .collect::<Vec<_>>()
    );
    assert_eq!(Vec::<PlannedWorkout>::new(), sessions(&plan, 6));
    assert_eq!(
        BTreeSet::from([WorkoutKind::Long as u8, WorkoutKind::Easy as u8]),
        week_of(&plan, 6)
            .iter()
            .map(|w| w.kind as u8)
            .collect::<BTreeSet<_>>()
    );
    assert_away_plan(&plan, &no_away);
}

#[test]
fn an_away_day_in_the_peak_week_leaves_the_taper_targets_at_shares_of_the_unscaled_peak_ac_43_44() {
    for method in plan_fixtures::methods() {
        let peak = plan_fixtures::spec(&plain(&method)).peak_week_index();
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.availability = away(&[day(peak, Weekday::Tue)..=day(peak, Weekday::Wed)])
        }));
        let unit = method.volume_unit();
        let volumes = |p: &GeneratedPlan| -> Vec<f64> {
            (0..p.spec.weeks)
                .map(|i| plan_fixtures::week_step_volume(p, i, unit))
                .collect()
        };
        let rounding = progression_rule::volume_step(unit);
        let peak_at = peak as usize;

        assert_eq!(peak, plan.spec.peak_week_index());
        assert!(
            volumes(&plan)[peak_at] < volumes(&no_away)[peak_at],
            "the peak is scaled"
        );
        let taper = plan.spec.taper().expect("a race plan tapers");
        for (i, share) in taper.week_shares.iter().enumerate() {
            let expected = share * volumes(&no_away)[peak_at];
            let actual = volumes(&plan)[peak_at + 1 + i];
            assert!(
                (expected - actual).abs() <= rounding,
                "AC 44 taper week {}: expected {expected}, actual {actual}",
                i + 1
            );
        }
        assert_eq!(
            volumes(&no_away)[peak_at + 1..].to_vec(),
            volumes(&plan)[peak_at + 1..].to_vec(),
            "AC 44 taper and race weeks"
        );
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn a_daniels_12_week_half_with_tue_thu_of_the_first_taper_week_away_keeps_its_taper_windows_and_its_race_ac_45(
) {
    let method = TrainingMethod::Daniels(DanielsMethod::default());
    let request = athlete(&method, |a| {
        a.availability = away(&[day(10, Weekday::Tue)..=day(10, Weekday::Thu)])
    });
    let date = match request.goal {
        PlanGoalInput::Race { date, .. } => date,
        ref other => panic!("not a race goal: {other:?}"),
    };
    let half = PlanRequest {
        goal: PlanGoalInput::Race {
            date,
            distance_m: HALF_MARATHON_M,
        },
        ..request.clone()
    };
    let (plan, no_away) = plan_fixtures::plans(&half);
    let spec = &plan.spec;
    let week = week_of(&plan, spec.peak_week_index() + 1);
    let race = spec.race_date();

    // A half's one taper week, the last before race week (a 10K tapers in race week alone).
    assert_eq!(spec.peak_week_index() + 1, 10);
    assert!(
        week.iter()
            .all(|w| !(1..=3).contains(&w.date.weekday().num_days_from_monday())),
        "{week:?}"
    );
    assert!(plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Quality)
        .all(|w| days_before(w, race) >= method.quality_min_days_before_race()));
    assert!(plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Long)
        .all(|w| days_before(w, race) >= method.long_run_min_days_before_race()));
    assert!(
        volume(&week)
            <= spec.taper().expect("a race plan tapers").week_shares[0]
                * no_away.week_volume(spec.peak_week_index())
                + 1e-6,
        "{}",
        volume(&week)
    );
    assert_away_plan(&plan, &no_away);
}

#[test]
fn before_a_monday_race_the_long_run_and_session_moved_off_f_1_s_away_days_keep_their_taper_windows_ac_25_45(
) {
    for method in plan_fixtures::methods() {
        let no_away_spec = plan_fixtures::spec(&athlete(&method, |a| a.race_day = Weekday::Mon));
        let f1 = no_away_spec.weeks - 2;
        let session_day = weekday(plan_generator::schedule(&no_away_spec).quality_days[0]);
        // The long-run day and a session day away: both move to days 1 to 5 before the race, inside their windows.
        let away = away(&[one(f1, Weekday::Sun), one(f1, session_day)]);
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.race_day = Weekday::Mon;
            a.availability = away;
        }));
        let race = plan.spec.race_date();

        assert_eq!(10, f1);
        match &plan.spec.goal {
            PlanGoal::Race { date, .. } => assert_eq!(Weekday::Mon, date.weekday()),
            other => panic!("not a race goal: {other:?}"),
        }
        assert!(plan
            .workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Long)
            .all(|w| days_before(w, race) >= method.long_run_min_days_before_race()));
        assert!(plan
            .workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Quality)
            .all(|w| days_before(w, race) >= method.quality_min_days_before_race()));
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn an_away_long_run_day_between_two_run_days_moves_the_long_run_to_the_earlier_ac_41() {
    for method in plan_fixtures::methods() {
        // Saturday and Sunday off leave Monday to Friday as the run days, the long run on Wednesday: Tuesday and Thursday tie.
        let away = away(&[one(4, Weekday::Wed)]);
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
            a.unavailable = BTreeSet::from([SAT, SUN]);
            a.long_run_day = Weekday::Wed;
            a.availability = away;
        }));

        assert_eq!(
            vec![
                Weekday::Mon,
                Weekday::Tue,
                Weekday::Wed,
                Weekday::Thu,
                Weekday::Fri
            ],
            plan_generator::schedule(&plan.spec)
                .run_days
                .into_iter()
                .map(weekday)
                .collect::<Vec<_>>()
        );
        let longs: Vec<_> = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == 4 && w.kind == WorkoutKind::Long)
            .collect();
        assert_eq!(1, longs.len());
        assert_eq!(Weekday::Tue, longs[0].date.weekday());
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn a_low_volume_3_run_week_with_a_run_day_away_keeps_the_one_run_its_volume_holds_and_the_plan_is_built_cor_2(
) {
    for method in plan_fixtures::methods() {
        // 45 min, or 2.5 mi, over 3 runs: the two runs left share two-thirds of it, under two 20 min or 1 mi minima.
        let current = if method.volume_unit() == VolumeUnit::TimeSec {
            45.0 * SECONDS_PER_MINUTE as f64
        } else {
            2.5 * METERS_PER_MILE
        };
        let plain = plan_fixtures::request(
            &method,
            12,
            3,
            &BTreeSet::new(),
            Weekday::Sun,
            FIVE_K_M,
            Weekday::Sat,
            None,
            Some(plan_fixtures::five_k_anchor()),
            Some(current),
            None,
            None,
            &PlanAvailability::none(),
            &BTreeMap::new(),
            PlanType::Race,
            None,
            None,
            None,
        );
        let ceiling = plan_request_validator::default_ceiling(&plain);
        let with_ceiling = PlanRequest {
            volume_ceiling: ceiling,
            ..plain.clone()
        };
        let away_day = weekday(
            *plan_generator::schedule(&plan_fixtures::spec(&with_ceiling))
                .run_days
                .iter()
                .find(|&&d| d != SUN)
                .expect("a run day not Sunday"),
        );
        let ranges: Vec<_> = (0..=3).map(|it| one(it, away_day)).collect();
        let away = away(&ranges);

        let spec = plan_fixtures::spec(&PlanRequest {
            availability: away,
            ..with_ceiling
        });
        let plan = generate(&spec);

        assert_eq!(
            vec![WorkoutKind::Easy],
            week_of(&plan, 0).iter().map(|w| w.kind).collect::<Vec<_>>()
        );
        assert_away_plan(&plan, &generate(&without_availability(&spec)));
    }
}

#[test]
fn a_singles_week_left_five_of_its_six_run_days_keeps_at_most_the_two_sessions_five_runs_allow_cor_3(
) {
    let method = TrainingMethod::Singles(SinglesMethod::default());
    let sessions = |p: &GeneratedPlan, week: i32| {
        p.workouts
            .iter()
            .filter(|w| w.week_index == week && w.kind == WorkoutKind::Quality)
            .count()
    };
    let full = generate(&plan_fixtures::spec(&athlete(&method, |a| a.runs = 6)));
    let week = (0..full.spec.weeks)
        .find(|&it| sessions(&full, it) == 3)
        .expect("a week of three sessions");
    let easy = full
        .workouts
        .iter()
        .find(|w| w.week_index == week && w.kind == WorkoutKind::Easy)
        .expect("an easy run");
    let easy_day = easy.date.weekday();

    let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| {
        a.runs = 6;
        a.availability = away(&[one(week, easy_day)]);
    }));

    assert_eq!(3, sessions(&no_away, week));
    assert_eq!(2, sessions(&plan, week), "{:?}", week_of(&plan, week));
    assert_away_plan(&plan, &no_away);
}

#[test]
fn no_down_week_falls_in_or_right_after_a_week_holding_an_away_day_and_the_next_candidate_is_placed_ac_96(
) {
    // Full weeks 4 and 7 (indexes 3 and 6 from a Monday start) each hold an away Tuesday.
    let away = away(&[one(3, Weekday::Tue), one(6, Weekday::Tue)]);
    let spec = plan_fixtures::spec(&athlete(
        &TrainingMethod::Daniels(DanielsMethod::default()),
        |a| {
            a.weeks = 18;
            a.down_week_every = Some(3);
            a.availability = away;
        },
    ));
    let plan = generate(&spec);
    let away_only = generate(&PlanSpec {
        down_week_every: None,
        ..spec.clone()
    });

    assert_eq!(vec![4, 8, 12], down_weeks::candidates(&spec));
    assert_eq!(
        vec![Some(12)],
        plan.weeks
            .iter()
            .filter(|w| w.down_week)
            .map(|w| w.full_week)
            .collect::<Vec<_>>()
    );
    for it in [3, 7] {
        assert_eq!(week_of(&away_only, it), week_of(&plan, it), "week {it}");
    }
    assert_away_plan(
        &plan,
        &generate(&PlanSpec {
            down_week_every: None,
            availability: PlanAvailability::none(),
            ..spec.clone()
        }),
    );
}

#[test]
fn an_away_period_over_the_whole_plan_but_race_day_leaves_only_the_race_unchanged_ac_25_40_208() {
    for method in plan_fixtures::methods() {
        let race_date = match plan_fixtures::spec(&plain(&method)).goal {
            PlanGoal::Race { date, .. } => date,
            other => panic!("not a race goal: {other:?}"),
        };
        let away = away(&[day(0, Weekday::Mon)..=race_date + Duration::days(1)]);
        let (plan, no_away) = plan_fixtures::plans(&athlete(&method, |a| a.availability = away));

        assert_eq!(
            vec![WorkoutKind::Race],
            plan.workouts.iter().map(|w| w.kind).collect::<Vec<_>>()
        );
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn a_lead_in_drops_only_its_away_day_s_run_its_long_run_included_ac_212() {
    for method in plan_fixtures::methods() {
        let request = athlete(&method, |a| {
            a.unavailable = BTreeSet::from([WED, FRI]);
            a.availability = away(&[one(0, Weekday::Sun)]);
        });
        let base = plan_fixtures::spec(&request);
        let thursday = PlanSpec {
            start_date: plan_fixtures::day(0, Weekday::Thu, base.start_date),
            ..base.clone()
        };
        let plan = generate(&thursday);
        let no_away = generate(&without_availability(&thursday));

        let lead_in_no_away = week_of(&no_away, 0);
        assert_eq!(
            vec![Weekday::Thu, Weekday::Sat, Weekday::Sun],
            lead_in_no_away
                .iter()
                .map(|w| w.date.weekday())
                .collect::<Vec<_>>()
        );
        assert_eq!(
            WorkoutKind::Long,
            lead_in_no_away.last().expect("a lead-in run").kind
        );
        assert_eq!(
            lead_in_no_away[..lead_in_no_away.len() - 1].to_vec(),
            week_of(&plan, 0)
        );
        assert_away_plan(&plan, &no_away);
    }
}

#[test]
fn the_daniels_shape_check_leaves_out_the_weeks_holding_away_days_ac_182() {
    // The peak (position 3) scaled under the weeks before it, and a taper week (4) no higher than the week after it.
    let volumes = [10.0, 12.0, 13.0, 8.0, 11.0, 11.0, 5.0];

    assert!(!DanielsPlanBuilder.shape_holds(&volumes, 3, &BTreeSet::new()));
    assert!(DanielsPlanBuilder.shape_holds(&volumes, 3, &BTreeSet::from([3, 4])));
    assert!(!DanielsPlanBuilder.shape_holds(&volumes, 3, &BTreeSet::from([3])));
}

#[test]
fn the_plan_s_intent_holds_the_away_stretches_over_its_days_and_those_before_it_the_request_names()
{
    let method = TrainingMethod::Daniels(DanielsMethod::default());
    let start = day(0, Weekday::Mon);
    let earlier = DateStretch::new(start - Duration::days(10), start - Duration::days(1));
    let away = PlanAvailability {
        earlier_stretches: vec![earlier],
        ..away(&[
            day(2, Weekday::Tue)..=day(2, Weekday::Thu),
            one(2, Weekday::Fri),
        ])
    };
    let request = athlete(&method, |a| a.availability = away);

    let plan = generate(&plan_fixtures::spec(&request));

    assert_eq!(
        vec![
            earlier,
            DateStretch::new(day(2, Weekday::Tue), day(2, Weekday::Fri))
        ],
        plan.intent.away_stretches
    );
    assert_eq!(
        None,
        generate(&plan_fixtures::spec(&plain(&method)))
            .intent
            .away_stretches
            .first()
    );
}
