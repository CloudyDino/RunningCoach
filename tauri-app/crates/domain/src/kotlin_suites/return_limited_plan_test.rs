//! Mirrors `ReturnLimitedPlanTest.kt`: return windows, limited days, limited weekdays and the
//! later-race note in the generator (SPEC AC 28, 30–38, 46–48, 50–53, 58, 96, 213), measured
//! against the same plan without them.
//!
//! Kotlin's named arguments to `athleteRequest` become the [`Athlete`] builder; its weekday keys
//! become [`DayNum`]s, as the Rust fixtures take them.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::ops::RangeInclusive;

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::availability::{Availability, DayAvailability};
use crate::away_checks::assert_away_plan;
use crate::constants::{FIVE_K_M, METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::date_stretch::DateStretch;
use crate::graded_return::{self, ReturnKind, ReturnWindow};
use crate::hard_days::WorkoutKind;
use crate::later_race_note::LaterRaceNote;
use crate::num::KotlinSum;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, DayNum, GeneratedPlan, SUN, THU, TUE};
use crate::plan_goal::{PlanGoal, PlanGoalInput};
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule;
use crate::rule::Rule;
use crate::suggestion::Suggestion;
use crate::training_method::{DanielsMethod, MethodId, SinglesMethod, TrainingMethod};
use crate::verification_report::{CheckNames, CheckResult, CheckStatus};
use crate::workout_model::{step_labels, DistanceUnit, VolumeUnit};

const EPSILON: f64 = 1e-6;
const UNCAPPED: f64 = 1e6;
const TEN_MINUTES: i32 = 600;
const TWENTY_FIVE_MINUTES: i32 = 1500;
const HALF_HOUR: i32 = 1800;
const THREE_QUARTER_HOUR: i32 = 2700;
const TWO_AND_A_HALF_HOURS: i32 = 9000;
const THIRTY_FIVE_MINUTES: i32 = 2100;

/// The Kotlin `athleteRequest`'s named arguments, at its defaults.
struct Athlete {
    runs: i32,
    weeks: i32,
    ceiling_factor: f64,
    down_week_every: Option<i32>,
    availability: PlanAvailability,
    limited_weekdays: BTreeMap<DayNum, Option<i32>>,
}

fn athlete(method: &TrainingMethod, configure: impl FnOnce(&mut Athlete)) -> PlanRequest {
    let mut a = Athlete {
        runs: 5,
        weeks: 12,
        ceiling_factor: 1.0,
        down_week_every: None,
        availability: PlanAvailability::none(),
        limited_weekdays: BTreeMap::new(),
    };
    configure(&mut a);
    plan_fixtures::athlete_request(
        method,
        a.runs,
        a.weeks,
        a.ceiling_factor,
        a.down_week_every,
        &a.availability,
        &a.limited_weekdays,
        &BTreeSet::new(),
        Weekday::Sat,
        Weekday::Sun,
    )
}

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn ymd(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
}

/// The Kotlin `PlanFixtures.day`, from the default start's Monday.
fn day(week: i32, day_of_week: Weekday) -> NaiveDate {
    plan_fixtures::day(week, day_of_week, plan_fixtures::start())
}

fn unavailable(ranges: &[RangeInclusive<NaiveDate>]) -> PlanAvailability {
    plan_fixtures::away(ranges, Availability::Unavailable, None)
}

fn limited(ranges: &[RangeInclusive<NaiveDate>], cap_sec: Option<i32>) -> PlanAvailability {
    plan_fixtures::away(ranges, Availability::Limited, cap_sec)
}

fn of_days(days: HashMap<NaiveDate, DayAvailability>) -> PlanAvailability {
    PlanAvailability {
        days,
        earlier_stretches: vec![],
        earlier_v_pre: HashMap::new(),
    }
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

fn windows(plan: &GeneratedPlan) -> Vec<ReturnWindow> {
    plan.intent.return_windows(Some(plan.spec.start_date))
}

fn single_window(plan: &GeneratedPlan) -> ReturnWindow {
    let windows = windows(plan);
    assert_eq!(1, windows.len(), "{windows:?}");
    windows[0]
}

fn week(plan: &GeneratedPlan, index: i32) -> Vec<PlannedWorkout> {
    plan.workouts
        .iter()
        .filter(|w| w.week_index == index)
        .cloned()
        .collect()
}

fn cap_of(plan: &GeneratedPlan, cap_sec: i32, unit: VolumeUnit) -> f64 {
    progression_rule::cap_volume(
        cap_sec,
        unit,
        plan.bands.e.slow_sec_per_mi,
        DistanceUnit::MI,
    ) as f64
        * progression_rule::rounding_unit(unit, DistanceUnit::MI)
}

fn max_of(values: impl Iterator<Item = f64>) -> f64 {
    values.fold(f64::NEG_INFINITY, f64::max)
}

fn analyse(plan: &GeneratedPlan, intent: PlanIntent) -> Vec<Suggestion> {
    plan_fixtures::analyse(plan, intent, plan.spec.race_date(), &[], &plan.written())
}

fn flags(suggestions: &[Suggestion], rule: Rule) -> bool {
    suggestions.iter().any(|it| it.rule_id == rule.id())
}

fn long_run(plan: &GeneratedPlan) -> CheckResult {
    let checks: Vec<CheckResult> = PlanVerifier::pre_write_generated(plan, plan_fixtures::today())
        .checks
        .into_iter()
        .filter(|it| it.name == CheckNames::LONG_RUN)
        .collect();
    assert_eq!(1, checks.len());
    checks.into_iter().next().expect("the long-run check")
}

fn with_intent(plan: &GeneratedPlan, intent: PlanIntent) -> GeneratedPlan {
    GeneratedPlan {
        intent,
        ..plan.clone()
    }
}

/// Every run in `window` at most its share of `v_pre` ÷ runs per week; the largest run in the
/// window's first part exactly at its cap, so that cap, from that V_pre, is the one that binds; and
/// the largest run of every later part above the part before's cap, so each later tier lifts its
/// runs past the one before (AC 33, 34). A later tier's own cap may sit above what the week's other
/// bounds (the per-run guard) leave its runs.
fn assert_caps(plan: &GeneratedPlan, window: &ReturnWindow, v_pre: f64, shares: &[f64]) {
    let unit = plan.spec.method.volume_unit();
    let mut by_share: Vec<(f64, Vec<&PlannedWorkout>)> = vec![];
    for run in plan
        .workouts
        .iter()
        .filter(|it| window.covers(it.date) && it.kind != WorkoutKind::Race)
    {
        let share = graded_return::share(window, run.date).expect("a share in the window");
        match by_share.iter_mut().find(|(s, _)| *s == share) {
            Some((_, runs)) => runs.push(run),
            None => by_share.push((share, vec![run])),
        }
    }

    let keys: Vec<f64> = by_share.iter().map(|(s, _)| *s).collect();
    assert!(
        keys.len() == shares.len() && shares.iter().all(|s| keys.contains(s)),
        "every part of the window holds a run: {shares:?} vs {keys:?}"
    );
    let cap = |share: f64| {
        graded_return::cap_from_share(
            share,
            v_pre,
            plan.spec.runs_per_week,
            unit,
            DistanceUnit::MI,
        ) as f64
            * progression_rule::rounding_unit(unit, DistanceUnit::MI)
    };
    for (share, in_part) in &by_share {
        for it in in_part {
            assert!(
                plan_fixtures::step_volume(it, unit) <= cap(*share) + EPSILON,
                "{it:?} over {}",
                cap(*share)
            );
        }
    }
    let largest = |share: f64| {
        let (_, runs) = by_share
            .iter()
            .find(|(s, _)| *s == share)
            .expect("a part of the window");
        max_of(runs.iter().map(|it| plan_fixtures::step_volume(it, unit)))
    };
    assert!(
        (cap(shares[0]) - largest(shares[0])).abs() <= EPSILON,
        "the {} cap binds: {} vs {}",
        shares[0],
        cap(shares[0]),
        largest(shares[0])
    );
    for pair in shares.windows(2) {
        let (earlier, later) = (pair[0], pair[1]);
        assert!(
            largest(later) > cap(earlier) + EPSILON,
            "the {later} part's runs {} pass the {earlier} cap {}",
            largest(later),
            cap(earlier)
        );
    }
}

/// Each of `weeks` holds as many sessions in `plan` as in `off`, the same plan without its limits.
fn assert_sessions_kept(
    plan: &GeneratedPlan,
    off: &GeneratedPlan,
    weeks: impl IntoIterator<Item = i32>,
) {
    for w in weeks {
        let sessions = |p: &GeneratedPlan| {
            week(p, w)
                .iter()
                .filter(|it| it.kind == WorkoutKind::Quality)
                .count()
        };
        assert_eq!(sessions(off), sessions(plan), "week {w} keeps its sessions");
    }
}

/// No easy or long run of `weeks` off a `limited` day is longer than `off`'s run that day plus its
/// share of what the limited days lost against `off`, and none above the long-run share of `off`'s
/// week (SPEC AC 42, 50, 53).
fn assert_no_run_lengthened(
    plan: &GeneratedPlan,
    off: &GeneratedPlan,
    weeks: impl IntoIterator<Item = i32>,
    limited: impl Fn(NaiveDate) -> bool,
) {
    let unit = plan.spec.method.volume_unit();
    let on = |p: &GeneratedPlan, date: NaiveDate| {
        p.workouts
            .iter()
            .filter(|it| it.date == date)
            .map(|it| plan_fixtures::step_volume(it, unit))
            .kotlin_sum()
    };
    for w in weeks {
        let runs: Vec<PlannedWorkout> = week(plan, w)
            .into_iter()
            .filter(|it| {
                !limited(it.date) && (it.kind == WorkoutKind::Easy || it.kind == WorkoutKind::Long)
            })
            .collect();
        let lost = week(off, w)
            .iter()
            .map(|it| it.date)
            .filter(|&d| limited(d))
            .map(|d| (on(off, d) - on(plan, d)).max(0.0))
            .kotlin_sum();
        let share =
            plan.spec.method.long_run_max_share() * plan_fixtures::week_step_volume(off, w, unit);
        let others = week(plan, w).iter().filter(|it| !limited(it.date)).count();
        for run in &runs {
            let bound = (on(off, run.date) + lost / others as f64).min(share);
            assert!(
                plan_fixtures::step_volume(run, unit) <= bound + EPSILON,
                "week {w} {run:?} over {bound}"
            );
        }
    }
}

#[test]
fn a_limited_or_normal_race_day_keeps_the_race_unchanged_ac_28() {
    for method in plan_fixtures::methods() {
        let race_date = match plan_fixtures::spec(&athlete(&method, |_| {})).goal {
            PlanGoal::Race { date, .. } => date,
            other => panic!("not a race goal: {other:?}"),
        };
        for availability in [Availability::Limited, Availability::Normal] {
            let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
                a.availability =
                    plan_fixtures::away(&[race_date..=race_date], availability, Some(HALF_HOUR))
            }));
            let race = |p: &GeneratedPlan| {
                let races: Vec<PlannedWorkout> = p
                    .workouts
                    .iter()
                    .filter(|it| it.kind == WorkoutKind::Race)
                    .cloned()
                    .collect();
                assert_eq!(1, races.len());
                races[0].clone()
            };

            assert_eq!(race(&plain), race(&plan), "{availability:?}");
            assert_away_plan(&plan, &plain);
        }
    }
}

#[test]
fn back_to_back_periods_form_one_7_day_stretch_whose_return_window_runs_17_23_mar_ac_30() {
    let first = ymd(2027, 3, 10)..=ymd(2027, 3, 12);
    let second = ymd(2027, 3, 13)..=ymd(2027, 3, 16);
    let (plan, plain) = plan_fixtures::plans(&athlete(&daniels(), |a| {
        a.availability = unavailable(&[first.clone(), second.clone()])
    }));

    assert_eq!(
        vec![DateStretch::new(*first.start(), *second.end())],
        plan.intent.away_stretches
    );
    let window = single_window(&plan);
    assert_eq!(
        (ymd(2027, 3, 17), ymd(2027, 3, 23)),
        (window.first(), window.last())
    );
    assert_eq!(
        vec![3],
        unavailable(&[first])
            .away_stretches()
            .iter()
            .map(|it| it.days())
            .collect::<Vec<_>>()
    );
    assert_eq!(
        vec![4],
        unavailable(&[second])
            .away_stretches()
            .iter()
            .map(|it| it.days())
            .collect::<Vec<_>>()
    );
    assert_away_plan(&plan, &plain);
}

#[test]
fn a_2_day_stretch_adds_no_return_window_so_the_week_after_it_is_as_without_it_ac_31() {
    for method in plan_fixtures::methods() {
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.availability = unavailable(&[day(3, Weekday::Tue)..=day(3, Weekday::Wed)])
        }));

        assert_eq!(Vec::<ReturnWindow>::new(), windows(&plan));
        assert_eq!(week(&plain, 4), week(&plan, 4));
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn the_window_after_a_4_day_stretch_runs_easy_only_its_session_moved_off_it_ac_32_42() {
    for method in plan_fixtures::methods() {
        // Thursday to Sunday of week 3: the window runs Monday to Thursday of week 4.
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.availability = unavailable(&[day(3, Weekday::Thu)..=day(3, Weekday::Sun)])
        }));
        let window = single_window(&plan);
        let in_window = |p: &GeneratedPlan| -> Vec<PlannedWorkout> {
            p.workouts
                .iter()
                .filter(|it| window.covers(it.date))
                .cloned()
                .collect()
        };

        assert_eq!(ReturnKind::EasyOnly, window.kind());
        assert!(
            in_window(&plain)
                .iter()
                .any(|it| it.kind == WorkoutKind::Quality),
            "the plan without it has a session in the window"
        );
        for it in in_window(&plan) {
            assert_eq!(WorkoutKind::Easy, it.kind, "{it:?}");
            assert_eq!(
                vec![Some(step_labels::EASY.to_string())],
                plan_fixtures::leaves(&it)
                    .into_iter()
                    .map(|leaf| leaf.label)
                    .collect::<Vec<_>>(),
                "{it:?}"
            );
        }
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn the_window_after_a_10_day_stretch_caps_its_runs_at_halves_of_the_clean_week_before_it_ac_33_35_36(
) {
    for method in plan_fixtures::methods() {
        // Monday of week 5 to Wednesday of week 6; week 4 is the last clean week, above the current volume on the ramp.
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.ceiling_factor = UNCAPPED;
            a.availability = unavailable(&[day(5, Weekday::Mon)..=day(6, Weekday::Wed)]);
        }));
        let v_pre = plan_fixtures::week_step_volume(&plan, 4, method.volume_unit());

        assert!(
            v_pre > plan.spec.current_volume,
            "week 4 is above the current volume"
        );
        assert_caps(&plan, &single_window(&plan), v_pre, &[0.50, 0.75]);
        assert_eq!(plain.bands, plan.bands, "AC 36");
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn the_window_after_a_35_day_stretch_caps_its_runs_in_thirds_with_daniels_strides_only_in_the_last_ac_34(
) {
    for method in plan_fixtures::methods() {
        let away = unavailable(&[day(1, Weekday::Mon)..=day(5, Weekday::Sun)]);
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.weeks = 18;
            a.ceiling_factor = UNCAPPED;
            a.availability = away;
        }));
        let window = single_window(&plan);

        assert_eq!(ReturnKind::Thirds, window.kind());
        assert_caps(
            &plan,
            &window,
            plan_fixtures::week_step_volume(&plan, 0, method.volume_unit()),
            &[0.33, 0.50, 0.75],
        );
        let with_strides: Vec<&PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|it| {
                window.covers(it.date)
                    && plan_fixtures::leaves(it)
                        .iter()
                        .any(|leaf| leaf.has_label(step_labels::STRIDES))
            })
            .collect();
        for it in &with_strides {
            assert!(
                graded_return::strides_allowed(&window, it.date),
                "strides outside the last third: {it:?}"
            );
        }
        let indexes: Vec<i32> = with_strides.iter().map(|it| it.week_index).collect();
        let mut distinct: Vec<i32> = vec![];
        for i in &indexes {
            if !distinct.contains(i) {
                distinct.push(*i);
            }
        }
        assert_eq!(distinct, indexes, "one run a week with strides");
        assert_eq!(
            method.id() == MethodId::Daniels,
            !with_strides.is_empty(),
            "strides in the last third"
        );
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn a_down_week_right_before_the_stretch_stands_for_the_week_it_replaced_in_v_pre_ac_35_96() {
    for method in plan_fixtures::methods() {
        // Full week 5 (index 4) away; full week 4, the clean week before it, is a down week.
        let away = unavailable(&[day(4, Weekday::Mon)..=day(4, Weekday::Sun)]);
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.weeks = 18;
            a.ceiling_factor = UNCAPPED;
            a.down_week_every = Some(3);
            a.availability = away;
        }));
        let off = generate(&PlanSpec {
            down_week_every: None,
            ..plan.spec.clone()
        });
        let unit = method.volume_unit();
        let v_pre = plan_fixtures::week_step_volume(&off, 3, unit);

        assert_eq!(Some(4), plan.weeks[3].full_week);
        assert!(plan.weeks[3].down_week, "full week 4 is a down week");
        assert!(
            plan_fixtures::week_step_volume(&plan, 3, unit) < v_pre,
            "the down week is under the week it replaced"
        );
        assert_caps(&plan, &single_window(&plan), v_pre, &[0.50, 0.75]);
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn with_no_clean_full_week_before_the_stretch_v_pre_is_the_current_volume_ac_35() {
    for method in plan_fixtures::methods() {
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.ceiling_factor = UNCAPPED;
            a.availability = unavailable(&[day(0, Weekday::Mon)..=day(0, Weekday::Sun)]);
        }));

        assert_caps(
            &plan,
            &single_window(&plan),
            plan.spec.current_volume,
            &[0.50, 0.75],
        );
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn v_pre_skips_a_week_holding_a_limited_day_for_the_clean_week_before_it_ac_35() {
    for method in plan_fixtures::methods() {
        // Week 4, the first above the current volume on the ramp, holds the limited day; week 3 is the clean week.
        let limited_tuesday = limited(&[day(4, Weekday::Tue)..=day(4, Weekday::Tue)], None);
        let away = unavailable(&[day(5, Weekday::Mon)..=day(5, Weekday::Sun)]);
        let mut days = limited_tuesday.days.clone();
        days.extend(away.days.clone());
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.ceiling_factor = UNCAPPED;
            a.availability = of_days(days);
        }));
        let unit = method.volume_unit();
        let v_pre = plan_fixtures::week_step_volume(&plan, 3, unit);

        assert!(
            plan_fixtures::week_step_volume(&plan, 4, unit) > v_pre,
            "the limited week is above the clean week"
        );
        assert_caps(&plan, &single_window(&plan), v_pre, &[0.50, 0.75]);
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn a_day_in_two_return_windows_takes_the_lower_cap_and_the_later_stretch_starts_its_own_window_ac_37(
) {
    for method in plan_fixtures::methods() {
        // A 30-day stretch from week 1; a 6-day one on its window's days 21-26, whose own window's days 1-3 (50%) fall
        // on the first window's days 27-29 (75%).
        let first = day(1, Weekday::Mon)..=day(1, Weekday::Mon) + Duration::days(29);
        let first_window = ReturnWindow {
            stretch: DateStretch::new(*first.start(), *first.end()),
        };
        let second =
            first_window.first() + Duration::days(20)..=first_window.first() + Duration::days(25);
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.weeks = 18;
            a.ceiling_factor = UNCAPPED;
            a.availability = unavailable(&[first.clone(), second.clone()]);
        }));
        let windows = windows(&plan);
        let unit = method.volume_unit();
        let v_pre = plan_fixtures::week_step_volume(&plan, 0, unit);
        let overlap: Vec<NaiveDate> = (26..=28)
            .map(|it| first_window.first() + Duration::days(it))
            .collect();
        let runs: Vec<&PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|it| overlap.contains(&it.date))
            .collect();

        assert_eq!(
            vec![
                first_window,
                ReturnWindow {
                    stretch: DateStretch::new(*second.start(), *second.end())
                }
            ],
            windows
        );
        assert!(!runs.is_empty(), "runs on the overlapping days");
        let lower = graded_return::cap_from_share(
            0.50,
            v_pre,
            plan.spec.runs_per_week,
            unit,
            DistanceUnit::MI,
        ) as f64
            * progression_rule::rounding_unit(unit, DistanceUnit::MI);
        for it in &runs {
            assert!(
                plan_fixtures::step_volume(it, unit) <= lower + EPSILON,
                "{it:?} over {lower}"
            );
        }
        let max = max_of(runs.iter().map(|it| plan_fixtures::step_volume(it, unit)));
        assert!(
            (lower - max).abs() <= EPSILON,
            "the lower cap binds: {lower} vs {max}"
        );
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn a_10_day_run_of_limited_days_adds_no_return_window_and_holds_its_weeks_ac_38_96() {
    for method in plan_fixtures::methods() {
        let limited = limited(&[day(2, Weekday::Mon)..=day(3, Weekday::Wed)], None);
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| a.availability = limited));

        assert_eq!(Vec::<ReturnWindow>::new(), windows(&plan));
        assert_eq!(
            vec![DateStretch::new(day(2, Weekday::Mon), day(3, Weekday::Wed))],
            plan.intent.limited_stretches
        );
        assert_eq!(
            BTreeSet::from([2, 3]),
            plan.intent
                .exempt_week_indexes(plan.spec.folder_start(), Some(plan.spec.start_date))
        );
        let after: Vec<NaiveDate> = (1..=7)
            .map(|it| day(3, Weekday::Wed) + Duration::days(it))
            .collect();
        assert!(
            plan.workouts
                .iter()
                .any(|it| after.contains(&it.date) && it.kind != WorkoutKind::Easy),
            "a long run or session right after"
        );
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn a_35_day_stretch_ending_2_may_before_a_5_jun_10k_gives_the_later_race_note_for_19_jun_ac_46_47()
{
    let away = unavailable(&[ymd(2027, 3, 29)..=ymd(2027, 5, 2)]);
    let request = athlete(&daniels(), |a| {
        a.weeks = 13;
        a.availability = away;
    });
    let (plan, plain) = plan_fixtures::plans(&request);

    match &request.goal {
        PlanGoalInput::Race { date, .. } => assert_eq!(Some(ymd(2027, 6, 5)), *date),
        other => panic!("not a race goal: {other:?}"),
    }
    assert_eq!(ymd(2027, 6, 6), single_window(&plan).last());
    // The 10K peaks the week before race week, so the peak week of 7 Jun, after the window, races on 19 Jun.
    assert_eq!(
        Some(LaterRaceNote {
            earliest_race_date: ymd(2027, 6, 19)
        }),
        plan.later_race_note
    );
    assert_eq!(
        Some(
            "Your return from time away runs into the peak and taper; consider a later race, on or after Sat 19 Jun 2027."
                .to_string()
        ),
        plan.later_race_note.as_ref().map(|it| it.message())
    );
    assert_eq!(None, plain.later_race_note);
    assert_away_plan(&plan, &plain);
}

#[test]
fn a_return_window_ending_before_the_peak_week_gives_no_later_race_note_ac_46() {
    let (plan, plain) = plan_fixtures::plans(&athlete(&daniels(), |a| {
        a.weeks = 18;
        a.availability = unavailable(&[day(2, Weekday::Mon)..=day(3, Weekday::Sun)]);
    }));

    assert_eq!(None, plan.later_race_note);
    assert_away_plan(&plan, &plain);
}

#[test]
fn a_60_day_period_from_full_week_2_of_an_18_week_race_plan_validates_ok_and_generates_ac_48() {
    for method in plan_fixtures::methods() {
        let away = unavailable(&[day(1, Weekday::Mon)..=day(1, Weekday::Mon) + Duration::days(59)]);
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
            a.weeks = 18;
            a.availability = away;
        }));

        assert!(plan.later_race_note.is_some());
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn validation_judges_the_ceiling_without_the_time_away_which_neither_blocks_nor_rescues_a_plan_ac_48(
) {
    // 50 min a week over 3 runs to a 5K, under a 35 min ceiling, away its first 4 weeks.
    let ceiling = 35.0 * SECONDS_PER_MINUTE as f64;
    let away = unavailable(&[ymd(2027, 3, 8)..=ymd(2027, 4, 4)]);
    let request = plan_fixtures::request(
        &TrainingMethod::Singles(SinglesMethod::default()),
        8,
        3,
        &BTreeSet::new(),
        Weekday::Sun,
        FIVE_K_M,
        Weekday::Sat,
        Some(ceiling),
        Some(plan_fixtures::five_k_anchor()),
        Some(50.0 * SECONDS_PER_MINUTE as f64),
        None,
        None,
        &away,
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    let spec = PlanSpec {
        volume_ceiling: ceiling,
        ..plan_fixtures::spec(&PlanRequest {
            volume_ceiling: Some(plan_fixtures::GENEROUS_CEILING),
            ..request.clone()
        })
    };

    // The weeks away decide: built around them, which keep runs at the minimum under any ceiling, the plan fits the
    // ceiling; without them it does not.
    assert!(
        plan_generator::fits_at(&spec, ceiling),
        "fits with its away days"
    );
    assert!(
        !plan_generator::fits_at(&without_availability(&spec), ceiling),
        "does not fit without them"
    );
    assert!(matches!(
        plan_request_validator::validate(&request),
        PlanValidation::Invalid { .. }
    ));
    assert_eq!(
        plan_request_validator::validate(&PlanRequest {
            availability: PlanAvailability::none(),
            ..request.clone()
        }),
        plan_request_validator::validate(&request)
    );
}

#[test]
fn a_limited_day_s_cap_converts_to_whole_minutes_or_to_tenths_of_a_mile_at_the_e_band_s_slow_edge_ac_51(
) {
    let distance =
        progression_rule::cap_volume(2700, VolumeUnit::DistanceM, 630.0, DistanceUnit::MI) as f64
            * progression_rule::rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI);
    assert!(
        (4.2 * METERS_PER_MILE - distance).abs() <= EPSILON,
        "{distance}"
    );
    assert_eq!(
        2700.0,
        progression_rule::cap_volume(2759, VolumeUnit::TimeSec, 630.0, DistanceUnit::MI) as f64
            * progression_rule::rounding_unit(VolumeUnit::TimeSec, DistanceUnit::MI)
    );
}

#[test]
fn a_limited_week_runs_one_easy_step_a_day_within_its_cap_with_no_long_run_or_session_ac_50_51() {
    for method in plan_fixtures::methods() {
        let limited = limited(
            &[day(4, Weekday::Mon)..=day(4, Weekday::Sun)],
            Some(THREE_QUARTER_HOUR),
        );
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| a.availability = limited));
        let unit = method.volume_unit();
        let cap = cap_of(&plan, THREE_QUARTER_HOUR, unit);
        let week = week(&plan, 4);

        assert!(!week.is_empty());
        for it in &week {
            assert_eq!(WorkoutKind::Easy, it.kind, "{it:?}");
            assert_eq!(1, plan_fixtures::leaves(it).len(), "{it:?}");
            assert!(
                plan_fixtures::step_volume(it, unit) <= cap + EPSILON,
                "{it:?} over {cap}"
            );
        }
        let max = max_of(week.iter().map(|it| plan_fixtures::step_volume(it, unit)));
        assert!(
            (cap - max).abs() <= EPSILON,
            "the cap binds: {cap} vs {max}"
        );
        assert_away_plan(&plan, &plain);
    }
}

#[test]
fn a_limited_day_capped_under_the_method_minimum_holds_no_run_ac_52() {
    for method in plan_fixtures::methods() {
        let run_day = *plan_generator::schedule(&plan_fixtures::spec(&athlete(&method, |_| {})))
            .run_days
            .iter()
            .find(|&&d| d != SUN)
            .expect("a run day not Sunday");
        let date = plan_fixtures::day(4, weekday(run_day), plan_fixtures::start());
        let limited = limited(&[date..=date], Some(TEN_MINUTES));
        let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| a.availability = limited));

        assert!(plain.workouts.iter().any(|it| it.date == date));
        assert!(plan.workouts.iter().all(|it| it.date != date));
        assert_away_plan(&plan, &plain);
    }
}

/// Kotlin's `with(TemporalAdjusters.nextOrSame(TUESDAY))`.
fn next_or_same_tuesday(date: NaiveDate) -> NaiveDate {
    let ahead =
        (7 + Weekday::Tue.num_days_from_monday() - date.weekday().num_days_from_monday()) % 7;
    date + Duration::days(i64::from(ahead))
}

fn weekday(day: DayNum) -> Weekday {
    [
        Weekday::Mon,
        Weekday::Tue,
        Weekday::Wed,
        Weekday::Thu,
        Weekday::Fri,
        Weekday::Sat,
        Weekday::Sun,
    ][day as usize]
}

#[test]
fn limited_days_keep_their_week_s_unscaled_volume_less_what_their_caps_take_ac_53() {
    for method in plan_fixtures::methods() {
        for cap_sec in [None, Some(HALF_HOUR)] {
            let run_days: Vec<NaiveDate> =
                plan_generator::schedule(&plan_fixtures::spec(&athlete(&method, |_| {})))
                    .run_days
                    .into_iter()
                    .filter(|&d| d != SUN)
                    .take(2)
                    .map(|d| day(4, weekday(d)))
                    .collect();
            let limited = of_days(
                run_days
                    .iter()
                    .map(|&d| {
                        (
                            d,
                            DayAvailability {
                                availability: Availability::Limited,
                                cap_sec,
                            },
                        )
                    })
                    .collect(),
            );
            let (plan, plain) =
                plan_fixtures::plans(&athlete(&method, |a| a.availability = limited));
            let unit = method.volume_unit();
            let cap = cap_sec
                .map(|it| cap_of(&plan, it, unit))
                .unwrap_or(f64::INFINITY);
            let removed = run_days
                .iter()
                .map(|&d| {
                    week(&plain, 4)
                        .iter()
                        .filter(|it| it.date == d)
                        .map(|it| plan_fixtures::step_volume(it, unit) - cap)
                        .kotlin_sum()
                        .max(0.0)
                })
                .kotlin_sum();
            let volume = plan_fixtures::week_step_volume(&plan, 4, unit);
            let kept = plan_fixtures::week_step_volume(&plain, 4, unit) - removed;

            assert_eq!(
                cap_sec.is_some(),
                removed > 0.0,
                "the caps bind ({cap_sec:?})"
            );
            assert!(
                volume >= kept - progression_rule::rounding_tolerance(unit) - EPSILON,
                "{volume} under {kept}"
            );
            assert_away_plan(&plan, &plain);
        }
    }
}

#[test]
fn a_limited_thursday_holds_one_capped_easy_run_each_week_the_smaller_cap_where_a_span_also_covers_it_ac_13_58_233(
) {
    for method in plan_fixtures::methods() {
        for dated_sec in [THIRTY_FIVE_MINUTES, TWENTY_FIVE_MINUTES] {
            let dated = limited(
                &[day(5, Weekday::Thu)..=day(5, Weekday::Thu)],
                Some(dated_sec),
            );
            let request = athlete(&method, |a| {
                a.down_week_every = Some(if method.id() == MethodId::Daniels {
                    3
                } else {
                    4
                });
                a.availability = dated;
                a.limited_weekdays = BTreeMap::from([(THU, Some(HALF_HOUR))]);
            });
            let plan = generate(&plan_fixtures::spec(&request));
            let unlimited = generate(&plan_fixtures::spec(&PlanRequest {
                availability: PlanAvailability::none(),
                limited_weekdays: BTreeMap::new(),
                ..request.clone()
            }));
            let unit = method.volume_unit();
            let thursdays: Vec<&PlannedWorkout> = plan
                .workouts
                .iter()
                .filter(|it| it.date.weekday() == Weekday::Thu && it.kind != WorkoutKind::Race)
                .collect();

            assert!(!thursdays.is_empty());
            for it in &thursdays {
                assert_eq!(WorkoutKind::Easy, it.kind, "{it:?}");
                // The smaller of the dated span's cap and the weekday's binds, whichever it is (AC 13).
                let sec = if it.date == day(5, Weekday::Thu) {
                    dated_sec.min(HALF_HOUR)
                } else {
                    HALF_HOUR
                };
                let cap = cap_of(&plan, sec, unit);
                let volume = plan_fixtures::step_volume(it, unit);
                assert!((cap - volume).abs() <= EPSILON, "{it:?} at {cap}");
            }
            // Only the dated span's week is held; the limited weekday holds none and moves no down week.
            assert_eq!(
                BTreeSet::from([5]),
                plan.intent
                    .held_week_indexes(plan.spec.folder_start(), Some(plan.spec.start_date))
            );
            let down = |p: &GeneratedPlan| -> Vec<i32> {
                p.weeks
                    .iter()
                    .filter(|w| w.down_week)
                    .map(|w| w.index)
                    .collect()
            };
            assert_eq!(down(&unlimited), down(&plan));
            assert_away_plan(&plan, &generate(&without_availability(&plan.spec)));
        }
    }
}

#[test]
fn a_limited_weekday_capped_under_the_method_minimum_holds_no_run_in_any_week_ac_52_58() {
    for method in plan_fixtures::methods() {
        let request = athlete(&method, |a| {
            a.limited_weekdays = BTreeMap::from([(THU, Some(TEN_MINUTES))])
        });
        let plan = generate(&plan_fixtures::spec(&request));
        let unlimited = generate(&plan_fixtures::spec(&PlanRequest {
            limited_weekdays: BTreeMap::new(),
            ..request.clone()
        }));
        let thursdays = |p: &GeneratedPlan| -> Vec<PlannedWorkout> {
            p.workouts
                .iter()
                .filter(|it| it.date.weekday() == Weekday::Thu)
                .cloned()
                .collect()
        };

        assert!(
            !thursdays(&unlimited).is_empty(),
            "the plan without the limit runs on Thursdays"
        );
        assert!(thursdays(&plan).is_empty(), "{:?}", thursdays(&plan));
        assert_away_plan(&plan, &generate(&without_availability(&plan.spec)));
    }
}

#[test]
fn a_3_run_week_keeps_its_capped_limited_thursday_and_its_session_lengthening_no_other_run_ac_42_50_53_58(
) {
    for method in plan_fixtures::methods() {
        let request = athlete(&method, |a| {
            a.runs = 3;
            a.limited_weekdays = BTreeMap::from([(THU, Some(HALF_HOUR))]);
        });
        let plan = generate(&plan_fixtures::spec(&request));
        let off = generate(&plan_fixtures::spec(&PlanRequest {
            limited_weekdays: BTreeMap::new(),
            ..request.clone()
        }));
        let unit = method.volume_unit();
        let cap = cap_of(&plan, HALF_HOUR, unit);
        let build = plan.spec.lead_in_weeks()..=plan.spec.peak_week_index();

        assert_eq!(
            vec![TUE, THU, SUN],
            plan_generator::schedule(&plan.spec).run_days
        );
        for w in build.clone() {
            let thursdays: Vec<PlannedWorkout> = week(&plan, w)
                .into_iter()
                .filter(|it| it.date.weekday() == Weekday::Thu)
                .collect();
            assert_eq!(1, thursdays.len(), "week {w}");
            let thursday = &thursdays[0];
            assert_eq!(WorkoutKind::Easy, thursday.kind, "week {w} {thursday:?}");
            assert!(
                plan_fixtures::step_volume(thursday, unit) <= cap + EPSILON,
                "week {w} {thursday:?} over {cap}"
            );
        }
        assert_sessions_kept(&plan, &off, build.clone());
        assert_no_run_lengthened(&plan, &off, build, |it| it.weekday() == Weekday::Thu);
        plan_fixtures::assert_intent_holds(&plan);
    }
}

#[test]
fn a_3_run_week_with_a_capped_thursday_is_judged_as_a_2_run_week_so_it_keeps_the_off_week_less_the_cap_s_loss_batch_d_ruling(
) {
    for method in plan_fixtures::methods() {
        // 60 mi (420 min) a week over Tue, Thu and Sun, Thursday limited to 30 min: the long run and the other uncapped run
        // split the rest evenly within the share of the week's target, instead of a 35% share over the whole week.
        let request = athlete(&method, |a| {
            a.runs = 3;
            a.limited_weekdays = BTreeMap::from([(THU, Some(HALF_HOUR))]);
        });
        let plan = generate(&plan_fixtures::spec(&request));
        let off = generate(&plan_fixtures::spec(&PlanRequest {
            limited_weekdays: BTreeMap::new(),
            ..request.clone()
        }));
        let unit = method.volume_unit();
        let step = progression_rule::per_session_step(unit, Some(plan.bands.e.fast_sec_per_mi));
        let guards = plan_fixtures::per_run_guards(&plan, &plan);
        let training = plan.spec.lead_in_weeks()..plan.spec.weeks - 1;
        let thursday = |p: &GeneratedPlan, w: i32| {
            week(p, w)
                .iter()
                .filter(|it| it.date.weekday() == Weekday::Thu)
                .map(|it| it.volume)
                .kotlin_sum()
        };

        for w in training.clone() {
            let volume = plan.week_volume(w);
            let less_the_cap = off.week_volume(w) - (thursday(&off, w) - thursday(&plan, w));
            assert!(
                (less_the_cap - volume).abs() <= step,
                "week {w}: the Off week less the cap's loss: {less_the_cap} vs {volume}"
            );
            assert!(
                volume <= off.week_volume(w) + EPSILON,
                "week {w} stays under its target"
            );
            for it in week(&plan, w) {
                assert!(
                    it.volume <= guards[w as usize] + EPSILON,
                    "week {w} {it:?} over the per-run guard {}",
                    guards[w as usize]
                );
            }
        }
        // The session the Off plan puts on Thursday moves to an open day: every week keeps the Off week's sessions.
        assert_sessions_kept(&plan, &off, training);
        plan_fixtures::assert_intent_holds(&plan);
        // The analysis exempts the week only knowing Thursday is capped: without it, rule 2 and the verifier flag it.
        let uncapped = PlanIntent {
            run_caps: Some(BTreeMap::new()),
            ..plan.intent.clone()
        };
        assert!(
            flags(&analyse(&plan, uncapped.clone()), Rule::R2),
            "rule 2 without the capped Thursday"
        );
        assert_eq!(
            CheckStatus::Fail,
            long_run(&with_intent(&plan, uncapped)).status,
            "the verifier without the capped Thursday"
        );
        assert_eq!(CheckStatus::Pass, long_run(&plan).status);
        let own = analyse(&plan, plan.intent.clone());
        assert!(!flags(&own, Rule::R1) && !flags(&own, Rule::R2));
        // A record written before run caps were stored judges its capped days by date: its limited Thursday.
        let legacy = PlanIntent {
            run_caps: None,
            ..plan.intent.clone()
        };
        let on_legacy = analyse(&plan, legacy.clone());
        assert!(
            !flags(&on_legacy, Rule::R1) && !flags(&on_legacy, Rule::R2),
            "the legacy record"
        );
        assert_eq!(
            CheckStatus::Pass,
            long_run(&with_intent(&plan, legacy.clone())).status,
            "the verifier on the legacy record"
        );
        let legacy_uncapped = PlanIntent {
            limited_weekdays: BTreeMap::new(),
            ..legacy
        };
        assert!(
            flags(&analyse(&plan, legacy_uncapped), Rule::R2),
            "rule 2 on the legacy record without the limit"
        );
    }
}

#[test]
fn a_capped_thursday_edited_past_its_cap_counts_as_a_run_like_any_other_so_rule_2_and_the_verifier_flag_its_weeks(
) {
    for method in plan_fixtures::methods() {
        let plan = generate(&plan_fixtures::spec(&athlete(&method, |a| {
            a.runs = 3;
            a.limited_weekdays = BTreeMap::from([(THU, Some(HALF_HOUR))]);
        })));
        let unit = method.volume_unit();
        let cap = cap_of(&plan, HALF_HOUR, unit);
        // Every training week's Thursday past its cap and the rounding tolerance, too many weeks for the method's exceptions.
        let over = cap + 2.0 * progression_rule::rounding_tolerance(unit);
        let training = plan.spec.lead_in_weeks()..plan.spec.weeks - 1;
        let thursdays: Vec<PlannedWorkout> = plan
            .workouts
            .iter()
            .filter(|it| it.date.weekday() == Weekday::Thu && training.contains(&it.week_index))
            .cloned()
            .collect();
        let edited = thursdays.iter().fold(plan.clone(), |p, thursday| {
            plan_fixtures::with_run(&p, thursday.date, over)
        });

        assert_eq!(
            CheckStatus::Pass,
            long_run(&plan).status,
            "the generated plan"
        );
        assert!(
            flags(&analyse(&edited, plan.intent.clone()), Rule::R2),
            "rule 2 on the edited plan"
        );
        assert_eq!(
            CheckStatus::Fail,
            long_run(&edited).status,
            "the verifier on the edited plan"
        );
        // The boundary: each Thursday at its recorded cap plus the rounding tolerance is still capped; a unit more is not.
        let caps = plan
            .intent
            .run_caps
            .clone()
            .expect("the plan records its run caps");
        let at = |extra: f64| {
            thursdays.iter().fold(plan.clone(), |p, thursday| {
                plan_fixtures::with_run(&p, thursday.date, caps[&thursday.date] + extra)
            })
        };
        let tolerance = progression_rule::rounding_tolerance(unit);
        let at_tolerance = at(tolerance);
        assert!(
            !flags(&analyse(&at_tolerance, plan.intent.clone()), Rule::R2),
            "rule 2 at the cap plus the tolerance"
        );
        assert_eq!(
            CheckStatus::Pass,
            long_run(&at_tolerance).status,
            "the verifier at the cap plus the tolerance"
        );
        let past = at(tolerance + progression_rule::rounding_unit(unit, DistanceUnit::MI));
        assert!(
            flags(&analyse(&past, plan.intent.clone()), Rule::R2),
            "rule 2 a unit past the tolerance"
        );
        assert_eq!(
            CheckStatus::Fail,
            long_run(&past).status,
            "the verifier a unit past the tolerance"
        );
    }
}

#[test]
fn limited_monday_and_tuesday_in_a_5_run_week_keep_their_capped_runs_the_session_and_the_rest_of_the_week_ac_50_53(
) {
    let method = daniels();
    let limited = limited(
        &[day(4, Weekday::Mon)..=day(4, Weekday::Tue)],
        Some(HALF_HOUR),
    );
    let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| a.availability = limited));
    let unit = method.volume_unit();
    let cap = cap_of(&plan, HALF_HOUR, unit);
    let capped = [day(4, Weekday::Mon), day(4, Weekday::Tue)];
    let single_on = |p: &GeneratedPlan, date: NaiveDate| -> PlannedWorkout {
        let on: Vec<PlannedWorkout> = week(p, 4)
            .into_iter()
            .filter(|it| it.date == date)
            .collect();
        assert_eq!(1, on.len(), "{date}");
        on[0].clone()
    };

    for date in capped {
        let volume = plan_fixtures::step_volume(&single_on(&plan, date), unit);
        assert!(
            (cap - volume).abs() <= EPSILON,
            "the cap binds on {date}: {cap} vs {volume}"
        );
    }
    assert_sessions_kept(&plan, &plain, [4]);
    assert_no_run_lengthened(&plan, &plain, [4], |it| capped.contains(&it));
    // AC 53: only the caps take volume.
    let removed = capped
        .iter()
        .map(|&date| plan_fixtures::step_volume(&single_on(&plain, date), unit) - cap)
        .kotlin_sum();
    let volume = plan_fixtures::week_step_volume(&plan, 4, unit);
    let kept = plan_fixtures::week_step_volume(&plain, 4, unit) - removed;
    assert!(
        volume >= kept - progression_rule::rounding_tolerance(unit) - EPSILON,
        "AC 53 week 4 {volume} under {kept}"
    );
    assert_away_plan(&plan, &plain);
}

#[test]
fn a_week_left_two_runs_one_capped_by_its_limited_day_splits_them_evenly_at_the_cap_ac_39_50() {
    let method = daniels();
    // Runs Tue, Thu and Sun: Tuesday away and Thursday limited to 150 min leave the long run and one capped easy run.
    let week4 = of_days(HashMap::from([
        (
            day(4, Weekday::Tue),
            DayAvailability {
                availability: Availability::Unavailable,
                cap_sec: None,
            },
        ),
        (
            day(4, Weekday::Thu),
            DayAvailability {
                availability: Availability::Limited,
                cap_sec: Some(TWO_AND_A_HALF_HOURS),
            },
        ),
    ]));
    let (plan, plain) = plan_fixtures::plans(&athlete(&method, |a| {
        a.runs = 3;
        a.availability = week4;
    }));
    let unit = method.volume_unit();
    let cap = cap_of(&plan, TWO_AND_A_HALF_HOURS, unit);
    let runs = week(&plan, 4);

    assert_eq!(
        vec![TUE, THU, SUN],
        plan_generator::schedule(&plan.spec).run_days
    );
    assert_eq!(
        vec![WorkoutKind::Easy, WorkoutKind::Long],
        runs.iter().map(|it| it.kind).collect::<Vec<_>>()
    );
    let volumes: Vec<f64> = runs
        .iter()
        .map(|it| plan_fixtures::step_volume(it, unit))
        .collect();
    let (first, last) = (volumes[0], volumes[volumes.len() - 1]);
    assert!(
        (first - last).abs() <= EPSILON,
        "an even split: {volumes:?}"
    );
    assert!(
        (cap - progression_rule::rounding_tolerance(unit)..=cap + EPSILON).contains(&first),
        "{volumes:?} at {cap}"
    );
    assert_away_plan(&plan, &plain);
}

#[test]
fn no_down_week_falls_in_or_right_after_a_week_holding_a_limited_day_ac_96() {
    let limited = limited(&[day(3, Weekday::Tue)..=day(3, Weekday::Tue)], None);
    let plan = generate(&plan_fixtures::spec(&athlete(&daniels(), |a| {
        a.weeks = 18;
        a.down_week_every = Some(3);
        a.availability = limited;
    })));

    assert_eq!(
        vec![Some(8), Some(12)],
        plan.weeks
            .iter()
            .filter(|it| it.down_week)
            .map(|it| it.full_week)
            .collect::<Vec<_>>()
    );
}

#[test]
fn no_down_week_falls_right_after_a_week_holding_only_return_window_days_ac_96() {
    // Thursday to Sunday of full week 2 away: its easy-only window holds Monday to Thursday of full week 3 and nothing else.
    let away = unavailable(&[day(1, Weekday::Thu)..=day(1, Weekday::Sun)]);
    let (plan, plain) = plan_fixtures::plans(&athlete(&daniels(), |a| {
        a.weeks = 18;
        a.down_week_every = Some(3);
        a.availability = away;
    }));
    let window = single_window(&plan);
    let down = |p: &GeneratedPlan| -> Vec<Option<i32>> {
        p.weeks
            .iter()
            .filter(|it| it.down_week)
            .map(|it| it.full_week)
            .collect()
    };

    assert_eq!(
        (day(2, Weekday::Mon), day(2, Weekday::Thu)),
        (window.first(), window.last())
    );
    assert_eq!(
        vec![Some(4), Some(8), Some(12)],
        down(&plain),
        "candidate 4 is a down week without it"
    );
    assert_eq!(vec![Some(8), Some(12)], down(&plan));
    assert_away_plan(&plan, &plain);
}

#[test]
fn a_stretch_in_a_tuesday_start_lead_in_adds_a_window_only_at_6_days_or_when_it_runs_into_full_week_1_ac_213(
) {
    for method in plan_fixtures::methods() {
        let cases = [
            (day(0, Weekday::Wed)..=day(0, Weekday::Sat), None),
            (
                day(0, Weekday::Tue)..=day(0, Weekday::Sun),
                Some(ReturnKind::Halves),
            ),
            (
                day(0, Weekday::Fri)..=day(1, Weekday::Tue),
                Some(ReturnKind::EasyOnly),
            ),
        ];
        for (stretch, kind) in cases {
            let base = plan_fixtures::spec(&athlete(&method, |a| {
                a.availability = unavailable(std::slice::from_ref(&stretch))
            }));
            let spec = PlanSpec {
                start_date: next_or_same_tuesday(base.start_date),
                ..base.clone()
            };
            let plan = generate(&spec);
            let plain = generate(&without_availability(&spec));

            let windows = plan.intent.return_windows(Some(spec.start_date));
            let single = if windows.len() == 1 {
                Some(windows[0].kind())
            } else {
                None
            };
            assert_eq!(kind, single, "{stretch:?}");
            if kind.is_none() {
                assert_eq!(
                    week(&plain, 1),
                    week(&plan, 1),
                    "{stretch:?}: full week 1 as without it"
                );
            }
            assert_away_plan(&plan, &plain);
        }
    }
}
