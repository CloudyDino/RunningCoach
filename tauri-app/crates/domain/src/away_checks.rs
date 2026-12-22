//! A mirror of the `AwayChecks` object in `AwayChecks.kt` (test-only, as in the Kotlin: the object
//! lives in the test source set).
//!
//! SPEC AC 25, 29–43, 46, 50–53, 58, 182, 208, 209, 212 and 213 on a plan built around time away
//! and limited days, measured from its steps against the same spec without them, never from the
//! generator's own figures.
//!
//! Deviation: Kotlin's `desktopSchedule` (DesktopScheduleTestAdapter.kt, a test-source adapter
//! mapping kotlinx `DayOfWeek` to `java.time.DayOfWeek`) becomes [`plan_generator::schedule`]
//! directly: the Rust port collapses both `DayOfWeek` types to `DayNum`, so the adapter is the
//! identity. Kotlin's `java.time.LocalDate` and `kotlinx.datetime.LocalDate` collapse to
//! [`chrono::NaiveDate`].

use crate::num::KotlinSum;
use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate, Weekday};

use crate::availability::Availability;
use crate::calendar_math;
use crate::graded_return::{self, ReturnKind, ReturnWindow};
use crate::hard_days::WorkoutKind;
use crate::plan_fixtures;
use crate::plan_generator::{self, DayNum, GeneratedPlan};
use crate::plan_intent::PlanIntent;
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule;
use crate::training_method::MethodId;
use crate::verification_report::{CheckNames, CheckStatus};
use crate::workout_model::{step_labels, DistanceUnit};

const EPSILON: f64 = 1e-6;

// The steps a return-window run may carry after its easy step: strides, only in a Daniels thirds
// window's last third (SPEC AC 34).
const STRIDE_LABELS: [&str; 2] = [step_labels::STRIDES, step_labels::WALK_BACK];

/// `day` as a [`Weekday`], the identity the Kotlin `valueOf(name)` conversions are.
fn weekday(day: DayNum) -> Weekday {
    WEEK_DAYS[day as usize]
}

/// Every week day of the week, Monday first, as `DayOfWeek.entries` is.
const WEEK_DAYS: [Weekday; 7] = [
    Weekday::Mon,
    Weekday::Tue,
    Weekday::Wed,
    Weekday::Thu,
    Weekday::Fri,
    Weekday::Sat,
    Weekday::Sun,
];

/// The AC above on `plan` against `no_away`, the same spec without away days or limited days, plus
/// no plan-check finding (AC 178), no pre-write FAIL and a passing race-date check (AC 179, 195). A
/// plan without a race keeps the same away rules and shows no later-race note (AC 49); the race and
/// the race plan's shape (AC 182) are left out.
pub fn assert_away_plan(plan: &GeneratedPlan, no_away: &GeneratedPlan) {
    let spec = &plan.spec;
    let method = &spec.method;
    let unit = method.volume_unit();
    let schedule = plan_generator::schedule(spec);
    let availability = &spec.availability;
    let unavailable: BTreeSet<NaiveDate> = availability
        .days
        .iter()
        .filter(|(_, day)| day.availability == Availability::Unavailable)
        .map(|(date, _)| *date)
        .collect();
    let race_date = spec.race_date();
    let away_dates: BTreeSet<NaiveDate> = unavailable
        .iter()
        .copied()
        .filter(|date| Some(*date) != race_date)
        .collect();
    let dated_limited: BTreeSet<NaiveDate> = availability
        .days
        .iter()
        .filter(|(_, day)| day.availability == Availability::Limited)
        .map(|(date, _)| *date)
        .filter(|date| Some(*date) != race_date)
        .collect();
    let windows = PlanIntent {
        away_stretches: availability.away_stretches(),
        ..Default::default()
    }
    .return_windows(Some(spec.start_date));
    let in_window = |date: NaiveDate| windows.iter().any(|w| w.covers(date));
    let limited = |date: NaiveDate| {
        dated_limited.contains(&date)
            || (Some(date) != race_date
                && spec
                    .limited_weekdays
                    .contains_key(&(plan_generator::day_num(date))))
    };
    let blocked = |date: NaiveDate| away_dates.contains(&date) || limited(date) || in_window(date);
    // A run held to a cap: on a capped limited weekday or dated limited day, or in a halves or
    // thirds window (AC 33, 51, 58).
    let capped = |date: NaiveDate| {
        spec.limited_weekdays
            .get(&(plan_generator::day_num(date)))
            .is_some_and(|cap| cap.is_some())
            || {
                let day = availability.at(date);
                day.availability == Availability::Limited && day.cap_sec.is_some()
            }
            || windows
                .iter()
                .any(|w| graded_return::share(w, date).is_some())
    };
    let race_week = spec.weeks - 1;
    let dates_of = |week: i32| {
        WEEK_DAYS
            .iter()
            .map(|&day| plan_fixtures::day(week, day, spec.folder_start()))
            .collect::<Vec<_>>()
    };
    // A week built around time away, which AC 39 holds and AC 182 leaves out; a weekday-limited
    // date is none (AC 233).
    let held = |week: i32| {
        dates_of(week).iter().any(|date| {
            away_dates.contains(date) || dated_limited.contains(date) || in_window(*date)
        })
    };
    fn others(p: &GeneratedPlan, week: i32) -> Vec<&PlannedWorkout> {
        p.workouts
            .iter()
            .filter(|w| w.week_index == week && w.kind != WorkoutKind::Race)
            .collect()
    }
    let volume = |workouts: &[&PlannedWorkout]| -> f64 {
        workouts
            .iter()
            .map(|w| plan_fixtures::step_volume(w, unit))
            .kotlin_sum()
    };
    // The plan with down weeks Off: a down week stands for the week it replaced (AC 35), and a week
    // `noAway` makes a down week that this plan's held weeks keep from being one (AC 96) is
    // measured against the week it replaced.
    let off = if plan.weeks.iter().any(|w| w.down_week) || no_away.weeks.iter().any(|w| w.down_week)
    {
        off_plans(plan, no_away)
    } else {
        (plan.clone(), no_away.clone())
    };
    let target = |week: i32| -> &GeneratedPlan {
        if no_away.weeks[week as usize].down_week && !plan.weeks[week as usize].down_week {
            &off.1
        } else {
            no_away
        }
    };

    for run in plan.workouts.iter().filter(|w| w.kind != WorkoutKind::Race) {
        assert!(!away_dates.contains(&run.date), "AC 25 {run:?}");
    }
    let raced = race_date.is_some();
    if raced {
        let race = single(
            plan.workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Race)
                .cloned()
                .collect(),
        );
        let no_away_race = single(
            no_away
                .workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Race)
                .cloned()
                .collect(),
        );
        assert_eq!(
            (
                no_away_race.date,
                no_away_race.name.clone(),
                no_away_race.description.clone()
            ),
            (race.date, race.name.clone(), race.description.clone()),
            "AC 208"
        );
        assert_eq!(
            CheckStatus::Pass,
            single(
                PlanVerifier::pre_write_generated(plan, plan_fixtures::today())
                    .checks
                    .iter()
                    .filter(|c| c.name == CheckNames::RACE_DATE)
                    .cloned()
                    .collect(),
            )
            .status
        );
    }
    assert_eq!(
        no_away
            .weeks
            .iter()
            .map(|w| (w.index, w.full_week, w.phase))
            .collect::<Vec<_>>(),
        plan.weeks
            .iter()
            .map(|w| (w.index, w.full_week, w.phase))
            .collect::<Vec<_>>(),
        "AC 43"
    );

    for week in spec.lead_in_weeks()..=race_week {
        let days = if raced && week == race_week {
            schedule.race_week_easy_days.clone()
        } else {
            schedule.run_days.clone()
        };
        let away: BTreeSet<DayNum> = days
            .iter()
            .copied()
            .filter(|&day| {
                away_dates.contains(&plan_fixtures::day(week, weekday(day), spec.folder_start()))
            })
            .collect();
        if !away.is_empty() {
            let bound = volume(&others(target(week), week))
                * (days.len() as f64 - away.len() as f64)
                / days.len() as f64;
            assert!(
                volume(&others(plan, week)) <= bound + EPSILON,
                "AC 29, 209 week {week} {} over {bound}",
                volume(&others(plan, week))
            );
            let away = &away;
            others(plan, week).iter().for_each(|w| {
                let day = plan_generator::day_num(w.date);
                assert!(
                    days.contains(&day) && !away.contains(&day),
                    "AC 29 week {week} {w:?}"
                );
            });
            if away.len() == days.len() {
                assert!(others(plan, week).is_empty(), "AC 40 week {week}");
            }
        }
        if (!raced || week < race_week) && others(plan, week).len() == 1 {
            assert_eq!(
                WorkoutKind::Easy,
                single(others(plan, week)).kind,
                "AC 40 week {week}"
            );
        }
        if !held(week) {
            continue;
        }
        assert!(
            volume(&others(plan, week)) <= spec.volume_ceiling + EPSILON,
            "AC 39 ceiling week {week}"
        );
        others(plan, week)
            .iter()
            .filter(|w| w.kind == WorkoutKind::Easy || w.kind == WorkoutKind::Long)
            .for_each(|w| {
                assert!(
                    plan_fixtures::leaves(w)
                        .first()
                        .expect("a first step")
                        .volume(unit, false)
                        >= method.easy_run_minimum() - EPSILON,
                    "AC 39 minimum {w:?}"
                );
            });
        // Only the last training week may take the share exception the taper allows. A run capped
        // by its limited day or return window counts as a run fewer (the share ruling of batch D).
        let longs: Vec<&PlannedWorkout> = others(plan, week)
            .into_iter()
            .filter(|w| w.kind == WorkoutKind::Long)
            .collect();
        assert!(
            longs.len() <= 1,
            "AC 39 more than one long run in week {week}"
        );
        if let Some(long) = longs.first().copied() {
            if week < race_week - 1 {
                let capped = others(plan, week)
                    .iter()
                    .filter(|w| w.kind == WorkoutKind::Easy && capped(w.date))
                    .count();
                let week_runs: Vec<f64> = others(plan, week).iter().map(|w| w.volume).collect();
                assert!(
                    method.long_run_passes_share(long.volume, &week_runs, capped as i32),
                    "AC 39 share week {week}"
                );
            }
        }
    }

    // AC 53: a full week whose held days are dated limited days only keeps its target less what
    // their caps take; a cap under the method minimum takes the whole run (AC 52).
    for week in spec.lead_in_weeks()..race_week {
        let dates = dates_of(week);
        let limited_dates: Vec<NaiveDate> = dates
            .iter()
            .copied()
            .filter(|date| dated_limited.contains(date))
            .collect();
        if limited_dates.is_empty()
            || dates
                .iter()
                .any(|date| away_dates.contains(date) || in_window(*date))
        {
            continue;
        }
        let removed: f64 = limited_dates
            .iter()
            .map(|date| {
                let run: f64 = no_away
                    .workouts
                    .iter()
                    .filter(|w| w.date == *date && w.kind != WorkoutKind::Race)
                    .map(|w| plan_fixtures::step_volume(w, unit))
                    .kotlin_sum();
                let cap_sec = [
                    availability.at(*date).cap_sec,
                    spec.limited_weekdays
                        .get(&plan_generator::day_num(*date))
                        .copied()
                        .flatten(),
                ]
                .into_iter()
                .flatten()
                .min();
                let cap = cap_sec.map(|cap_sec| {
                    let cap = progression_rule::cap_volume(
                        cap_sec,
                        unit,
                        plan.bands.e.slow_sec_per_mi,
                        DistanceUnit::MI,
                    ) as f64
                        * progression_rule::rounding_unit(unit, DistanceUnit::MI);
                    if cap < method.easy_run_minimum() - EPSILON {
                        0.0
                    } else {
                        cap
                    }
                });
                (run - cap.unwrap_or(run)).max(0.0)
            })
            .kotlin_sum();
        let kept = volume(&others(target(week), week))
            - removed
            - progression_rule::rounding_tolerance(unit);
        assert!(
            volume(&others(plan, week)) >= kept - EPSILON,
            "AC 53 week {week} {} under {kept}",
            volume(&others(plan, week))
        );
    }

    // AC 182: the weeks not held stay under the unscaled peak, and the taper ones fall strictly.
    let peak = spec.peak_week_index();
    if spec.goal.r#type() == PlanType::Race {
        let volumes: Vec<f64> = (0..=race_week)
            .map(|week| plan_fixtures::week_step_volume(plan, week, unit))
            .collect();
        let unscaled_peak = plan_fixtures::week_step_volume(no_away, peak, unit);
        (0..race_week).filter(|week| !held(*week)).for_each(|week| {
            assert!(
                volumes[week as usize] <= unscaled_peak + EPSILON,
                "AC 182 week {week}"
            );
        });
        ((peak + 1)..race_week)
            .filter(|week| !held(*week) && !held(week - 1))
            .for_each(|week| {
                assert!(
                    volumes[week as usize] < volumes[(week - 1) as usize],
                    "AC 182 taper week {week}"
                );
            });
    }

    // AC 41, 42, 50: no long run or session on a blocked day; a moved long run takes the nearest
    // open run day.
    for workout in plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Long || w.kind == WorkoutKind::Quality)
    {
        assert!(
            !blocked(workout.date),
            "AC 41, 42, 50 {:?} on a held day: {workout:?}",
            workout.kind
        );
    }
    for long in plan
        .workouts
        .iter()
        .filter(|w| w.kind == WorkoutKind::Long && w.week_index >= spec.lead_in_weeks())
    {
        let own_day = plan_fixtures::day(
            long.week_index,
            weekday(spec.long_run_day),
            spec.folder_start(),
        );
        if long.date == own_day {
            continue;
        }
        assert!(
            blocked(own_day),
            "AC 41 long run moved off an open day: {long:?}"
        );
        let open: Vec<DayNum> = schedule
            .run_days
            .iter()
            .copied()
            .filter(|&day| {
                !blocked(plan_fixtures::day(
                    long.week_index,
                    weekday(day),
                    spec.folder_start(),
                ))
            })
            .collect();
        let nearest = open.iter().copied().min_by_key(|&day| {
            let day = day as i32;
            ((day - spec.long_run_day as i32).abs(), day)
        });
        assert_eq!(
            nearest,
            Some(plan_generator::day_num(long.date)),
            "AC 41 nearest open day in week {}",
            long.week_index
        );
    }

    // AC 46: the later-race note shows exactly when a return window reaches the peak week, a taper
    // week or race week.
    if raced {
        let peak_monday = spec.folder_start() + Duration::weeks(peak as i64);
        let race_week_sunday =
            spec.folder_start() + Duration::weeks(race_week as i64) + Duration::days(6);
        let into_peak = windows
            .iter()
            .any(|w| w.last() >= peak_monday && w.first() <= race_week_sunday);
        assert_eq!(
            into_peak,
            plan.later_race_note.is_some(),
            "AC 46 later-race note {:?}",
            plan.later_race_note
        );
    } else {
        assert!(plan.later_race_note.is_none(), "AC 49 later-race note");
    }

    assert_return_runs(plan, &off.0, &windows, &held, &limited);
    assert_limited_runs(plan, &limited);
    assert_easy_only_keeps_volume(plan, no_away, &windows, &held, &away_dates, &dated_limited);

    // AC 212: in the lead-in only its away and held days differ from the plan without them.
    if spec.lead_in_weeks() == 1 {
        let lead_in = |p: &GeneratedPlan| -> Vec<(i32, String, String, f64)> {
            p.workouts
                .iter()
                .filter(|w| w.week_index == 0 && !limited(w.date) && !in_window(w.date))
                .map(|w| (w.day, w.name.clone(), w.description.clone(), w.volume))
                .collect()
        };
        let no_away_lead_in: Vec<(i32, String, String, f64)> = no_away
            .workouts
            .iter()
            .filter(|w| {
                w.week_index == 0
                    && !away_dates.contains(&w.date)
                    && !limited(w.date)
                    && !in_window(w.date)
            })
            .map(|w| (w.day, w.name.clone(), w.description.clone(), w.volume))
            .collect();
        assert_eq!(no_away_lead_in, lead_in(plan), "AC 212");
    }

    plan_fixtures::assert_intent_holds(plan);
}

/// AC 32–37: every run in a return window, the race aside, is one easy step at the E band, within
/// the lowest cap of the windows covering its day; only a Daniels thirds window's last third may
/// carry strides, on one run a week.
fn assert_return_runs(
    plan: &GeneratedPlan,
    off: &GeneratedPlan,
    windows: &[ReturnWindow],
    held: &dyn Fn(i32) -> bool,
    limited: &dyn Fn(NaiveDate) -> bool,
) {
    let spec = &plan.spec;
    let unit = spec.method.volume_unit();
    let runs: Vec<&PlannedWorkout> = plan
        .workouts
        .iter()
        .filter(|w| {
            w.kind != WorkoutKind::Race && windows.iter().any(|window| window.covers(w.date))
        })
        .collect();
    for run in &runs {
        let covering: Vec<&ReturnWindow> = windows.iter().filter(|w| w.covers(run.date)).collect();
        let leaves = plan_fixtures::leaves(run);
        assert_eq!(WorkoutKind::Easy, run.kind, "AC 32-34 {run:?}");
        assert!(
            leaves
                .first()
                .expect("a first step")
                .has_label(step_labels::EASY),
            "AC 32-34 {run:?}"
        );
        assert_eq!(
            Some(plan.bands.e),
            leaves.first().expect("a first step").pace,
            "AC 36 {run:?}"
        );
        let strides = spec.method.id() == MethodId::Daniels
            && !limited(run.date)
            && covering
                .iter()
                .all(|w| graded_return::strides_allowed(w, run.date));
        for leaf in leaves.iter().skip(1) {
            assert!(
                strides && STRIDE_LABELS.iter().any(|label| leaf.has_label(label)),
                "AC 32-34 step {leaf:?} in {run:?}"
            );
        }
        let cap = covering
            .iter()
            .filter_map(|w| {
                graded_return::cap(
                    w,
                    run.date,
                    v_pre(plan, off, w, held),
                    spec.runs_per_week,
                    unit,
                    DistanceUnit::MI,
                )
            })
            .map(|cap| cap as f64 * progression_rule::rounding_unit(unit, DistanceUnit::MI))
            .reduce(f64::min);
        if let Some(cap) = cap {
            assert!(
                plan_fixtures::step_volume(run, unit) <= cap + EPSILON,
                "AC 33, 34, 37 {run:?} over {cap}"
            );
        }
    }
    let mut by_week: BTreeMap<i32, Vec<&PlannedWorkout>> = BTreeMap::new();
    for run in runs.iter().filter(|run| {
        plan_fixtures::leaves(run)
            .iter()
            .any(|leaf| leaf.has_label(step_labels::STRIDES))
    }) {
        by_week.entry(run.week_index).or_default().push(run);
    }
    for (week, with_strides) in by_week {
        assert!(
            with_strides.len() <= 1,
            "AC 34 week {week} strides on {with_strides:?}"
        );
    }
}

/// AC 50–52, 58: a limited day's run is one easy step at the E band, within its cap, and none
/// under the minimum.
fn assert_limited_runs(plan: &GeneratedPlan, limited: &dyn Fn(NaiveDate) -> bool) {
    let spec = &plan.spec;
    let method = &spec.method;
    let mut by_date: BTreeMap<NaiveDate, Vec<&PlannedWorkout>> = BTreeMap::new();
    for workout in plan.workouts.iter().filter(|w| limited(w.date)) {
        by_date.entry(workout.date).or_default().push(workout);
    }
    for (date, runs) in by_date {
        let cap_sec = [
            spec.availability.at(date).cap_sec,
            spec.limited_weekdays
                .get(&(plan_generator::day_num(date)))
                .copied()
                .flatten(),
        ]
        .into_iter()
        .flatten()
        .min();
        let cap = cap_sec.map(|cap_sec| {
            progression_rule::cap_volume(
                cap_sec,
                method.volume_unit(),
                plan.bands.e.slow_sec_per_mi,
                DistanceUnit::MI,
            ) as f64
                * progression_rule::rounding_unit(method.volume_unit(), DistanceUnit::MI)
        });
        let run = single(runs);
        assert!(
            cap.is_none_or(|cap| cap >= method.easy_run_minimum() - EPSILON),
            "AC 52 a run on {date} capped at {cap:?}: {run:?}"
        );
        assert_eq!(WorkoutKind::Easy, run.kind, "AC 50 {run:?}");
        let leaves = plan_fixtures::leaves(run);
        assert_eq!(1, leaves.len(), "AC 50 one step: {run:?}");
        assert_eq!(
            Some(plan.bands.e),
            leaves.first().expect("a first step").pace,
            "AC 50 E band: {run:?}"
        );
        if let Some(cap) = cap {
            assert!(
                plan_fixtures::step_volume(run, method.volume_unit()) <= cap + EPSILON,
                "AC 50 {run:?} over {cap}"
            );
        }
    }
}

/// AC 32: a full week before race week whose only held days are easy-only window days, with no
/// other window, away or limited day, keeps its volume: the plan's without them, or its runs each
/// at the per-run guard the weeks before it set, when that is less.
fn assert_easy_only_keeps_volume(
    plan: &GeneratedPlan,
    no_away: &GeneratedPlan,
    windows: &[ReturnWindow],
    held: &dyn Fn(i32) -> bool,
    away_dates: &BTreeSet<NaiveDate>,
    dated_limited: &BTreeSet<NaiveDate>,
) {
    let spec = &plan.spec;
    let unit = spec.method.volume_unit();
    let guards = plan_fixtures::per_run_guards(plan, plan);
    for week in spec.lead_in_weeks()..spec.weeks - 1 {
        let dates: Vec<NaiveDate> = WEEK_DAYS
            .iter()
            .map(|&day| plan_fixtures::day(week, day, spec.folder_start()))
            .collect();
        let covering: Vec<&ReturnWindow> = windows
            .iter()
            .filter(|w| dates.iter().any(|date| w.covers(*date)))
            .collect();
        if !held(week) || covering.iter().any(|w| w.kind() != ReturnKind::EasyOnly) {
            continue;
        }
        if dates.iter().any(|date| {
            away_dates.contains(date)
                || dated_limited.contains(date)
                || spec
                    .limited_weekdays
                    .contains_key(&plan_generator::day_num(*date))
        }) {
            continue;
        }
        let loss = progression_rule::rounding_tolerance(unit);
        let actual = plan_fixtures::week_step_volume(plan, week, unit);
        let expected = plan_fixtures::week_step_volume(no_away, week, unit)
            .min(spec.runs_per_week as f64 * guards[week as usize]);
        assert!(
            actual >= expected - loss - EPSILON,
            "AC 32 week {week} {actual} under {expected}"
        );
    }
}

/// V_pre (AC 35): the planned volume of the last full week ending before `window`'s stretch that
/// is not `held`, a down week's the week it replaced, read from `off`, the plan with down weeks
/// Off; else the plan's current volume.
fn v_pre(
    plan: &GeneratedPlan,
    off: &GeneratedPlan,
    window: &ReturnWindow,
    held: &dyn Fn(i32) -> bool,
) -> f64 {
    let spec = &plan.spec;
    let before = calendar_math::week_index_from(spec.folder_start(), window.stretch.first);
    let week = match (spec.lead_in_weeks()..before)
        .rev()
        .find(|week| !held(*week))
    {
        Some(week) => week,
        None => return spec.current_volume,
    };
    let source = if plan.weeks[week as usize].down_week {
        off
    } else {
        plan
    };
    plan_fixtures::planned_week_volume(source, week, spec.method.volume_unit())
}

/// `plan` and `noAway` with down weeks Off.
fn off_plans(plan: &GeneratedPlan, no_away: &GeneratedPlan) -> (GeneratedPlan, GeneratedPlan) {
    (
        plan_generator::generate(&PlanSpec {
            down_week_every: None,
            ..plan.spec.clone()
        })
        .expect("a down-weeks-Off plan generates"),
        plan_generator::generate(&PlanSpec {
            down_week_every: None,
            ..no_away.spec.clone()
        })
        .expect("a down-weeks-Off plan generates"),
    )
}

/// Kotlin's `single()`: exactly one item, or the assertion fails.
fn single<T>(items: Vec<T>) -> T {
    let mut items = items.into_iter();
    let first = items.next().expect("exactly one item");
    assert!(items.next().is_none(), "more than one item");
    first
}
