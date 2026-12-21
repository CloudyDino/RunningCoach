//! Port of `RacePlanFit.kt`.

use crate::constants::METERS_PER_MILE;
use crate::daniels_bands;
use crate::distance_band::DistanceBand;
use crate::hard_days::WorkoutKind;
use crate::plan_generator::GeneratedPlan;
use crate::plan_goal::PlanGoal;
use crate::planned_week::PlanPhaseName;
use crate::progression_rule;
use crate::training_method::MethodId;
use crate::volume_math;
use crate::workout_model::VolumeUnit;

/// What finishing a race needs of a generated plan: its peak week and its longest run, in metres.
#[derive(Debug, Clone, PartialEq)]
pub struct RaceNeeds {
    pub peak_week_m: f64,
    pub long_run_m: f64,
}

/// A generated race plan of `distance_m` against its race's needs, all in the plan's `unit`: its
/// `peak` week before the taper and its `longest` run, the long run where it has one (a 3-run week
/// labels none), against `needed_peak` and `needed_long_run`. Each is met once it reaches the need to
/// within `tolerance`, half the plan's rounding unit, so a figure shown as the need, 10.0 mi, meets
/// it. `pace_max_run` is, for a Daniels plan, the longest run Daniels allows a 40+ mi week in metres
/// (150 minutes at the slow end of its E band); None for another method. `run_cap` is the longest run
/// the plan's own Upper weeks hold ([`crate::plan_intent::PlanIntent::daniels_max_run`]; None with
/// none), which is longer than `pace_max_run` only where holding the `current_volume` over
/// `runs_per_week` runs needs it ([`PlanFit::cap_waived`]). `free_days` is the weekdays not marked
/// unavailable, the most runs a week the plan could take.
#[derive(Debug, Clone, PartialEq)]
pub struct PlanFit {
    pub distance_m: f64,
    pub unit: VolumeUnit,
    pub peak: f64,
    pub longest: f64,
    pub needed_peak: f64,
    pub needed_long_run: f64,
    pub tolerance: f64,
    pub pace_max_run: Option<f64>,
    pub run_cap: Option<f64>,
    pub current_volume: f64,
    pub runs_per_week: i32,
    pub free_days: i32,
}

impl PlanFit {
    pub fn peak_met(&self) -> bool {
        self.peak >= self.needed_peak - self.tolerance
    }

    pub fn long_run_met(&self) -> bool {
        self.longest >= self.needed_long_run - self.tolerance
    }

    pub fn meets(&self) -> bool {
        self.peak_met() && self.long_run_met()
    }

    /// Whether a run cap is what keeps the long run short of its need (user decision 2026-12-09):
    /// the plan's `run_cap` is under the need, so no more mileage, runs or weeks would lengthen the
    /// long run to it, wherever the long run is now.
    pub fn cap_limited(&self) -> bool {
        !self.long_run_met()
            && self.run_cap.is_some()
            && self.run_cap.expect("checked just above") < self.needed_long_run - self.tolerance
    }

    /// The long run the plan can aim for: its need, or, where its `run_cap` keeps it short
    /// ([`PlanFit::cap_limited`]), that cap.
    pub fn long_run_target(&self) -> f64 {
        if self.cap_limited() {
            self.needed_long_run
                .min(self.run_cap.expect("cap_limited implies a run cap"))
        } else {
            self.needed_long_run
        }
    }

    /// Whether the plan's long run falls short of its [`PlanFit::long_run_target`].
    pub fn long_run_target_missed(&self) -> bool {
        self.longest < self.long_run_target() - self.tolerance
    }

    /// Whether the plan's runs go past Daniels' 150 minutes to hold the current volume (`run_cap`
    /// past `pace_max_run`).
    pub fn cap_waived(&self) -> bool {
        self.run_cap.is_some()
            && self.pace_max_run.is_some()
            && self.run_cap.expect("checked just above")
                > self.pace_max_run.expect("checked just above") + self.tolerance
    }

    /// The fewest runs a week that would hold the current volume within Daniels' 150 minutes each;
    /// None without the cap.
    pub fn runs_within_cap(&self) -> Option<i32> {
        self.pace_max_run
            .map(|pace| (self.current_volume / pace - volume_math::UNIT_SLACK).ceil() as i32)
    }
}

/// Each distance band's peak week and long run in miles: the one table every plan-fit judgement
/// reads. The mile's and the 5K's 12 mi and 4 mi (Hudson, Run Faster ch. 12, the level-1 5K plan's
/// week 1, already the 5K's base threshold); the 10K's 20 mi and 6 mi (app default: a long run near
/// the race distance); the 15K's and the half's 30 mi and 10 mi (Humphrey, Hansons Half-Marathon
/// Method ch. 4, Table 4.4, Just Finish); the marathon's 40 mi (Daniels' Running Formula ch. 16,
/// Table 16.3, the lowest-mileage marathon plan) and 16 mi (user decision).
fn needs_miles(band: DistanceBand) -> (f64, f64) {
    match band {
        DistanceBand::UpTo5K => (12.0, 4.0),
        DistanceBand::TenK => (20.0, 6.0),
        DistanceBand::FifteenK => (30.0, 10.0),
        DistanceBand::HalfMarathon => (30.0, 10.0),
        DistanceBand::Marathon => (40.0, 16.0),
    }
}

/// A `distance_m` race's needs; the mile takes the 5K's and the 15K the half's.
pub fn needs(distance_m: f64) -> RaceNeeds {
    let (peak, long) = needs_miles(DistanceBand::of(distance_m));
    RaceNeeds {
        peak_week_m: peak * METERS_PER_MILE,
        long_run_m: long * METERS_PER_MILE,
    }
}

/// Kotlin's `maxOfOrNull`: the first maximum, a later equal value not replacing an earlier one.
fn first_max(values: impl Iterator<Item = f64>) -> Option<f64> {
    let mut best: Option<f64> = None;
    for value in values {
        if best.is_none_or(|b| value > b) {
            best = Some(value);
        }
    }
    best
}

/// `plan`'s peak: its largest week before the taper, the lead-in left out, in its method's unit.
pub fn peak(plan: &GeneratedPlan) -> f64 {
    first_max(
        plan.weeks
            .iter()
            .filter(|w| {
                matches!(
                    w.phase,
                    Some(PlanPhaseName::Base | PlanPhaseName::Build | PlanPhaseName::Peak)
                )
            })
            .map(|w| w.volume),
    )
    .unwrap_or(0.0)
}

/// `plan`'s longest long run, else, with none labelled, its longest run of any kind but a race.
pub fn longest(plan: &GeneratedPlan) -> f64 {
    first_max(
        plan.workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Long)
            .map(|w| w.volume),
    )
    .or_else(|| {
        first_max(
            plan.workouts
                .iter()
                .filter(|w| w.kind != WorkoutKind::Race)
                .map(|w| w.volume),
        )
    })
    .unwrap_or(0.0)
}

/// Whether a generated race plan builds to what finishing its race needs (user decision 2026-12-08:
/// race readiness judges the generated plan). A time-based plan's needs are the band's distances at
/// the middle of its E band (app default). They judge only the generated plan; the completion
/// check's weeks needed are unchanged.
///
/// `plan` against its race's needs; None for a plan without a race.
pub fn fit(plan: &GeneratedPlan) -> Option<PlanFit> {
    let PlanGoal::Race { distance_m, .. } = &plan.spec.goal else {
        return None;
    };
    let needs = needs(*distance_m);
    let method = &plan.spec.method;
    let unit = method.volume_unit();
    let in_unit = |metres: f64| match unit {
        VolumeUnit::DistanceM => metres,
        VolumeUnit::TimeSec => metres / METERS_PER_MILE * plan.bands.e.mid_sec_per_mi(),
    };
    Some(PlanFit {
        distance_m: *distance_m,
        unit,
        peak: peak(plan),
        longest: longest(plan),
        needed_peak: in_unit(needs.peak_week_m),
        needed_long_run: in_unit(needs.long_run_m),
        tolerance: progression_rule::rounding_unit(unit, plan.spec.distance_unit) / 2.0,
        pace_max_run: if method.id() == MethodId::Daniels {
            Some(daniels_bands::pace_max_run(plan.bands.e.slow_sec_per_mi))
        } else {
            None
        },
        run_cap: plan
            .intent
            .daniels_max_run
            .filter(|_| method.id() == MethodId::Daniels),
        current_volume: plan.spec.current_volume,
        runs_per_week: plan.spec.runs_per_week,
        free_days: 7 - plan.spec.unavailable_days.len() as i32,
    })
}

/// Whether `plan` meets its race's needs; a plan without a race has none to meet.
pub fn meets(plan: &GeneratedPlan) -> bool {
    fit(plan).map(|f| f.meets()).unwrap_or(true)
}

/// Whether `plan` builds further than `than` toward a need `than` misses: a larger peak where its
/// peak falls short, or a longer longest run where its long run falls short of what it can reach
/// ([`PlanFit::long_run_target`], the run cap where that is under the need). A gain on a need already
/// met, or on none, is no reason to change.
pub fn builds_further(plan: &GeneratedPlan, than: &GeneratedPlan) -> bool {
    let Some(fit) = fit(than) else {
        return false;
    };
    let tolerance = fit.tolerance;
    (!fit.peak_met() && peak(plan) > fit.peak + tolerance)
        || (fit.long_run_target_missed() && longest(plan) > fit.longest + tolerance)
}

#[cfg(test)]
mod tests {
    //! Mirrors of `RacePlanFitTest.kt`'s 16 tests. Test 16 (`the search for a fix yields between
    //! plans…`) is not mirrored: it exercises kotlinx-coroutine `yield()`/cancellation, and
    //! [`crate::plan_readiness::assess`] is deliberately synchronous here (Tauri runs it on a
    //! worker thread), a deviation recorded in that module's docstring and in
    //! `docs/DECISIONS.md` (2026-12-21). The other 15 are mirrored with identical inputs and
    //! expected values.

    use std::collections::{BTreeMap, BTreeSet};

    use chrono::{Duration, NaiveDate, Weekday};

    use super::{fit, longest, peak};
    use crate::availability::Availability;
    use crate::away_checks;
    use crate::constants::{FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M};
    use crate::decimal_format;
    use crate::new_territory;
    use crate::num;
    use crate::plan_availability::PlanAvailability;
    use crate::plan_fixtures;
    use crate::plan_generator::{self, DayNum, GeneratedPlan};
    use crate::plan_grid::{self, Case, Ceiling, Outcome};
    use crate::plan_readiness::{self, GeneratedPlanReadiness, PlanReadinessState};
    use crate::plan_request::PlanRequest;
    use crate::plan_request_validator;
    use crate::plan_spec::PlanSpec;
    use crate::plan_type::PlanType;
    use crate::progression_rule::{self, ProgressionBasis};
    use crate::race_readiness::{
        self, ReadinessLine, ReadinessNote, ReadinessSignal, ReadinessSignals,
    };
    use crate::run_spike_guard::RunVolume;
    use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
    use crate::workout_model::{DistanceUnit, VolumeUnit};
    use std::ops::RangeInclusive;

    /// The mile, as the Kotlin `mile`.
    const MILE: f64 = METERS_PER_MILE;

    /// `day` as a [`Weekday`], Monday first, as the Kotlin `DayOfWeek.valueOf(name)` conversions
    /// are.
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

    /// Kotlin's `single()`: exactly one item, or the assertion fails.
    fn single<T>(items: Vec<T>) -> T {
        let mut items = items.into_iter();
        let first = items.next().expect("exactly one item");
        assert!(items.next().is_none(), "more than one item");
        first
    }

    /// A grid case, as the Kotlin `case`. The Kotlin default `method` is `DanielsMethod()`, spelled
    /// out here.
    fn case(
        distance_m: f64,
        runs: i32,
        weeks: i32,
        miles: f64,
        longest_miles: f64,
        vdot: f64,
        method: TrainingMethod,
    ) -> Case {
        Case {
            method,
            distance_m,
            runs,
            weeks,
            miles,
            ceiling: Ceiling::Blank,
            vdot,
            unit: DistanceUnit::MI,
            down_weeks: false,
            past_peak: false,
            longest_miles: Some(longest_miles),
        }
    }

    /// The user's Daniels half: 19 weeks from 5.8 mi a week and a 7.1 mi longest run, VDOT 33.8,
    /// the ceiling blank, as the Kotlin `usersHalf`.
    fn users_half(runs: i32) -> Case {
        case(
            HALF_MARATHON_M,
            runs,
            19,
            5.8,
            7.1,
            33.8,
            TrainingMethod::Daniels(DanielsMethod::default()),
        )
    }

    /// `case`'s plan, as the Kotlin `plan`.
    fn plan(case: &Case) -> GeneratedPlan {
        match plan_grid::outcome(case) {
            Outcome::Plan { plan, .. } => *plan,
            other => panic!("the case is not a plan: {other:?}"),
        }
    }

    /// `request` and `plan`'s readiness, as the Kotlin `assess`. The Kotlin wraps this in
    /// `runBlocking`; the Rust port is synchronous (see [`crate::plan_readiness`]).
    fn assess(request: &PlanRequest, plan: &GeneratedPlan) -> Option<GeneratedPlanReadiness> {
        plan_readiness::assess(request, plan)
    }

    /// A signal's `v` read as the athlete's figure, as the Kotlin `value`.
    fn value(signal: ReadinessSignal, v: f64) -> String {
        match signal {
            ReadinessSignal::WeeklyDistance | ReadinessSignal::LongestRun => {
                format!(
                    "{} mi",
                    decimal_format::format_decimal(v / MILE).expect("a decimal")
                )
            }
            _ => decimal_format::format_decimal(v).expect("a decimal"),
        }
    }

    /// A signal's `v` read as its threshold, as the Kotlin `threshold`.
    fn threshold(signal: ReadinessSignal, v: f64) -> String {
        value(signal, v)
    }

    /// A race distance's name, as the Kotlin `raceName`.
    fn race_name(distance_m: f64) -> String {
        match distance_m {
            HALF_MARATHON_M => "half marathon".to_string(),
            MARATHON_M => "marathon".to_string(),
            TEN_K_M => "10K".to_string(),
            FIVE_K_M => "5K".to_string(),
            _ => "mile".to_string(),
        }
    }

    /// `case`'s note lines with its plan judged, from recent running that alone puts the athlete
    /// in a good spot, as the Kotlin `lines`.
    fn lines(case: &Case) -> Vec<ReadinessLine> {
        let plan = plan(case);
        let readiness = assess(&plan_grid::request(case), &plan).expect("assessed");
        note(case, &plan).lines_with_plan(
            &value,
            &threshold,
            &race_name,
            Some(&PlanReadinessState::Assessed(readiness)),
        )
    }

    /// `case`'s note with its plan, as the Kotlin `note`.
    fn note(case: &Case, plan: &GeneratedPlan) -> ReadinessNote {
        let signals = ReadinessSignals {
            weekly_distance_m: Some(case.miles * MILE),
            longest_run_m: Some(case.longest_miles.expect("a longest") * MILE),
            runs_per_week: Some(case.runs),
            weekly_time_sec: None,
            weeks_with_runs: race_readiness::HISTORY_WEEKS,
        };
        race_readiness::note(
            case.distance_m,
            &signals,
            case.method.id(),
            plan.spec.start_date,
            plan.spec.race_date().expect("a race date"),
            false,
        )
    }

    /// `case`'s plan held 4 weeks a level, at its own default ceiling, as the Kotlin `fourWeek`.
    fn four_week(case: &Case) -> GeneratedPlan {
        let unbounded = PlanSpec {
            build_hold_weeks: 4,
            ..plan_fixtures::spec(&PlanRequest {
                volume_ceiling: Some(plan_generator::LARGEST_CEILING),
                ..plan_grid::request(case)
            })
        };
        plan_generator::generate(&PlanSpec {
            volume_ceiling: plan_generator::safe_ramp_peak(&unbounded),
            ..unbounded
        })
        .expect("a four-week plan generates")
    }

    /// How many weeks each level of `levels` runs, in order, as the Kotlin `levelRuns`.
    fn level_runs(levels: &[f64]) -> Vec<i32> {
        let mut runs: Vec<(f64, i32)> = Vec::new();
        for &level in levels {
            if runs.last().is_some_and(|(last, _)| *last == level) {
                runs.last_mut().expect("checked just above").1 += 1;
            } else {
                runs.push((level, 1));
            }
        }
        runs.into_iter().map(|(_, count)| count).collect()
    }

    #[test]
    fn the_user_s_half_falls_short_at_4_and_5_runs_and_the_note_never_says_it_is_in_a_good_spot() {
        // Recent running alone reads a good spot: a beginner's plan takes 18 weeks and there are 19.
        let four = users_half(4);
        assert!(
            note(&four, &plan(&four))
                .lines(&value, &threshold, &race_name)
                .first()
                .expect("a first line")
                .good
        );

        let four_lines = lines(&four);
        assert!(four_lines.iter().all(|l| !l.good), "{four_lines:?}");
        let line = single(four_lines).text;
        assert!(
            line.starts_with("Not yet in a good spot to finish a half marathon with this plan."),
            "{line}"
        );
        assert!(
            line.contains("a finishing plan peaks at 30 mi a week and reaches a 10 mi long run"),
            "{line}"
        );
        assert!(
            line.contains("Consider a race on or after ") && line.contains(", or a shorter race."),
            "{line}"
        );

        // At 5 runs too: each rise is at most 30% of the week before (user decision 2026-12-14), so the fifth run adds no
        // volume and a sixth would not meet the needs either.
        let five_lines = lines(&users_half(5));
        assert!(five_lines.iter().all(|l| !l.good), "{five_lines:?}");
        let five = single(five_lines).text;
        assert!(
            five.starts_with("Not yet in a good spot to finish a half marathon with this plan."),
            "{five}"
        );
        assert!(
            !five.contains("runs a week, this plan would meet those needs"),
            "{five}"
        );
    }

    #[test]
    fn one_more_run_is_offered_only_when_its_plan_meets_the_needs_at_its_own_default_ceiling_within_7_runs_and_the_free_days(
    ) {
        // A 14-week half from 18 mi a week over 5 runs: its rises are the 5 runs' steps, under 30% of the week, so with a
        // sixth run each rise is a mile more and the plan meets the needs. (The user's half from 5.8 mi rises 30% a level
        // whatever its runs, so no run more helps it.)
        let five = case(
            HALF_MARATHON_M,
            5,
            14,
            18.0,
            6.3,
            40.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let request = plan_grid::request(&five);
        assert_eq!(
            Some(6),
            assess(&request, &plan(&five)).expect("assessed").more_runs
        );
        // The 5-run plan's own default typed in holds the 6-run plan to it, short of the needs.
        let typed = PlanRequest {
            volume_ceiling: plan_request_validator::default_ceiling(&request),
            ..request.clone()
        };
        let at_typed = plan_generator::generate(&plan_fixtures::spec(&typed)).expect("generates");
        assert!(assess(&typed, &at_typed)
            .expect("assessed")
            .more_runs
            .is_none());
        // Two days unavailable leave no sixth run day.
        let busy = PlanRequest {
            unavailable_days: BTreeSet::from([plan_generator::MON, plan_generator::FRI]),
            ..request.clone()
        };
        let busy_plan = plan_generator::generate(&plan_fixtures::spec(&PlanRequest {
            volume_ceiling: plan_request_validator::default_ceiling(&busy),
            ..busy.clone()
        }))
        .expect("generates");
        assert!(assess(&busy, &busy_plan)
            .expect("assessed")
            .more_runs
            .is_none());
        // No eighth run.
        let seven = case(
            MARATHON_M,
            7,
            12,
            20.0,
            6.0,
            40.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        assert!(assess(&plan_grid::request(&seven), &plan(&seven))
            .expect("assessed")
            .more_runs
            .is_none());
    }

    #[test]
    fn a_daniels_race_plan_short_of_its_needs_holds_its_levels_3_weeks_at_its_own_default_ceiling_and_only_then(
    ) {
        let four = users_half(4);
        let request = plan_grid::request(&four);
        let spec = plan(&four).spec;
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            spec.build_hold_weeks
        );
        let held4 = PlanSpec {
            build_hold_weeks: 4,
            ..plan_fixtures::spec(&PlanRequest {
                volume_ceiling: Some(plan_generator::LARGEST_CEILING),
                ..request.clone()
            })
        };
        assert!(
            spec.volume_ceiling > plan_generator::safe_ramp_peak(&held4) + MILE,
            "the blank ceiling's default is the 3-week plan's"
        );
        assert_eq!(
            vec![3, 3, 3, 3, 3],
            level_runs(&plan(&four).intent.levels.expect("levels").weeks)
                .iter()
                .take(5)
                .copied()
                .collect::<Vec<_>>()
        );

        // A plan that meets its needs, and every Singles plan, holds 4.
        assert_eq!(
            4,
            plan(&case(
                TEN_K_M,
                5,
                16,
                20.0,
                6.0,
                45.0,
                TrainingMethod::Daniels(DanielsMethod::default()),
            ))
            .spec
            .build_hold_weeks
        );
        assert_eq!(
            4,
            plan(&case(
                HALF_MARATHON_M,
                4,
                19,
                5.8,
                7.1,
                33.8,
                TrainingMethod::Singles(SinglesMethod::default()),
            ))
            .spec
            .build_hold_weeks
        );
        // A marathon whose long run only the 150-minute cap keeps short of 16 mi gains nothing from it.
        assert_eq!(
            4,
            plan(&case(
                MARATHON_M,
                5,
                18,
                60.0,
                18.0,
                33.8,
                TrainingMethod::Daniels(DanielsMethod::default()),
            ))
            .spec
            .build_hold_weeks
        );
    }

    #[test]
    fn a_plan_its_run_cap_keeps_short_of_a_long_run_need_keeps_its_4_week_hold_and_main_s_volumes()
    {
        // An experienced 40 mi runner's 18-week marathon at VDOT 45: the 40 mi peak need is met, and 150 minutes at easy
        // pace, 15.6 mi, keeps the long run under 16 mi whatever the hold, so 3-week holds would add volume for nothing.
        let experienced = case(
            MARATHON_M,
            5,
            18,
            40.0,
            13.0,
            45.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let experienced_plan = plan(&experienced);
        assert!(fit(&experienced_plan).expect("a fit").cap_limited());
        assert_eq!(4, experienced_plan.spec.build_hold_weeks);
        assert!(
            peak(&experienced_plan) <= 60.0 * MILE + 1e-6,
            "{}",
            peak(&experienced_plan) / MILE
        );
        // The 45 mi marathon builds to main's weekly volumes (main b131b522's plan for it).
        let main = vec![
            44.9, 44.9, 44.9, 44.9, 49.9, 49.9, 49.9, 49.9, 55.0, 55.0, 55.0, 55.0, 59.8, 59.9,
            59.9, 52.7, 45.5, 29.9,
        ];
        let at45 = plan(&case(
            MARATHON_M,
            5,
            18,
            45.0,
            13.5,
            45.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        ));
        assert_eq!(4, at45.spec.build_hold_weeks);
        assert_eq!(
            main,
            at45.weeks
                .iter()
                .map(|w| num::kotlin_round(w.volume / MILE * 10.0) / 10.0)
                .collect::<Vec<_>>()
        );
        // The user's half misses both needs, and 3-week holds build further toward both.
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            plan(&users_half(4)).spec.build_hold_weeks
        );
    }

    #[test]
    fn a_capped_plan_that_misses_its_peak_takes_the_3_week_hold_toward_the_peak_and_toward_the_cap()
    {
        // A 20 mi marathon on 4 runs at VDOT 33.8: 150 minutes is 12.4 mi, so the long run is capped; its 4-week peak,
        // about 32 mi, misses the 40 mi need, and 3-week holds take it to about 39.8 mi.
        let twenty = case(
            MARATHON_M,
            4,
            19,
            20.0,
            6.0,
            33.8,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let held = plan(&twenty);
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            held.spec.build_hold_weeks
        );
        let four = four_week(&twenty);
        assert!(fit(&four).expect("a fit").cap_limited());
        assert!(
            peak(&held) > peak(&four) + 5.0 * MILE,
            "{}",
            peak(&held) / MILE
        );
        // A 25 mi marathon on 5 runs: its long run, well under the 12.4 mi cap, grows toward it with the hold.
        let below = case(
            MARATHON_M,
            5,
            19,
            25.0,
            8.0,
            33.8,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let four_below = fit(&four_week(&below)).expect("a fit");
        assert!(
            four_below.cap_limited() && four_below.long_run_target_missed(),
            "{four_below:?}"
        );
        let held_below = plan(&below);
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            held_below.spec.build_hold_weeks
        );
        assert!(longest(&held_below) > four_below.longest + four_below.tolerance);
        assert!(longest(&held_below) <= four_below.run_cap.expect("a run cap") + 1e-6);
    }

    #[test]
    fn a_level_above_the_past_year_s_biggest_week_keeps_its_4_week_hold() {
        // From 20 mi, where 5 steps are under 30% of each level: past 26 mi a level holds 4 weeks.
        assert_eq!(
            vec![
                20.0, 20.0, 20.0, 25.0, 25.0, 25.0, 30.0, 30.0, 30.0, 30.0, 35.0, 35.0, 35.0, 35.0
            ]
            .iter()
            .map(|&m| m * MILE)
            .collect::<Vec<_>>(),
            progression_rule::levels_with(20.0 * MILE, 5, MILE, 14, 3, Some(26.0 * MILE), true)
        );
        // A 16 mi past-year peak: the user's levels to 12.7 mi hold 3 weeks, the first above it, 16.6 mi, 4.
        let request =
            plan_fixtures::request_with_basis(&plan_grid::request(&users_half(4)), |basis| {
                ProgressionBasis {
                    peak_week: Some(16.0 * MILE),
                    ..basis.clone()
                }
            });
        let plan = plan_generator::generate(&plan_fixtures::spec(&PlanRequest {
            volume_ceiling: plan_request_validator::default_ceiling(&request),
            ..request.clone()
        }))
        .expect("generates");
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            plan.spec.build_hold_weeks
        );
        let runs = level_runs(&plan.intent.levels.as_ref().expect("levels").weeks);
        assert_eq!(
            vec![3, 3, 3, 3, 4],
            runs.iter().take(5).copied().collect::<Vec<_>>()
        );
        assert!(new_territory::short_hold_week(&plan).is_none());
        plan_fixtures::assert_intent_holds(&plan);
    }

    #[test]
    fn a_5k_or_mile_plan_short_of_its_needs_never_suggests_a_shorter_race() {
        for distance in [FIVE_K_M, plan_grid::MILE_M] {
            let short = case(
                distance,
                3,
                6,
                3.0,
                1.5,
                33.8,
                TrainingMethod::Daniels(DanielsMethod::default()),
            );
            let line = single(lines(&short));
            assert!(!line.good);
            assert!(!line.text.contains("shorter"), "{}", line.text);
            assert!(!line.text.contains("later race"), "{}", line.text);
        }
    }

    #[test]
    fn a_long_run_a_run_cap_keeps_short_of_its_need_at_any_distance_advises_walk_breaks_a_shorter_race_or_later(
    ) {
        // The marathon at 45 mi a week, VDOT 45: 150 minutes at its easy pace is 15.6 mi, under 16. A slow half, VDOT 24
        // at 30 mi a week: 150 minutes is under 10 mi. A marathon at 25 mi on 4 runs, VDOT 30: 150 minutes is 11.3 mi,
        // and its 11.1 mi long run is under even that, yet nothing would take it to 16.
        let cases = vec![
            case(
                MARATHON_M,
                5,
                18,
                45.0,
                13.5,
                45.0,
                TrainingMethod::Daniels(DanielsMethod::default()),
            ),
            case(
                HALF_MARATHON_M,
                5,
                16,
                30.0,
                9.0,
                24.0,
                TrainingMethod::Daniels(DanielsMethod::default()),
            ),
            case(
                MARATHON_M,
                4,
                18,
                25.0,
                8.0,
                30.0,
                TrainingMethod::Daniels(DanielsMethod::default()),
            ),
        ];
        for case in &cases {
            let fit = fit(&plan(case)).expect("a fit");
            assert!(fit.cap_limited(), "{fit:?}");
            let readiness = assess(&plan_grid::request(case), &plan(case)).expect("assessed");
            assert!(readiness.more_runs.is_none());
            assert!(readiness.later_race_date.is_none());
            let line = single(lines(case));
            let race = race_name(case.distance_m);
            assert!(!line.good);
            assert!(
                line.text.starts_with(&format!(
                    "You may not be ready to finish a {race} comfortably with this plan."
                )),
                "{}",
                line.text
            );
            assert!(
                line.text.ends_with("plan walk breaks, choose a shorter race, or come back to this distance once your easy pace is faster."),
                "{}",
                line.text
            );
            for forbidden in [
                "Consider",
                "runs a week",
                "on or after",
                "weekly mileage",
                "ceiling",
            ] {
                assert!(!line.text.contains(forbidden), "{}", line.text);
            }
        }
    }

    #[test]
    fn a_long_run_a_waived_cap_keeps_short_names_the_plan_s_own_cap_not_the_150_minutes_it_went_past(
    ) {
        // 60 mi a week on 4 runs at VDOT 30: 150 minutes is about 11.3 mi; holding the volume waives it to 15 mi a run,
        // still under the marathon's 16.
        let case = case(
            MARATHON_M,
            4,
            18,
            60.0,
            15.0,
            30.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let fit = fit(&plan(&case)).expect("a fit");
        assert!(fit.cap_waived() && fit.cap_limited(), "{fit:?}");
        let text = lines(&case)
            .iter()
            .find(|l| !l.good && l.text.contains("long run"))
            .expect("a long-run line")
            .text
            .clone();
        assert!(
            text.contains("This plan's runs go to 15 mi, past Daniels' 150 minutes only to hold your current volume"),
            "{text}"
        );
        assert!(!text.contains("Daniels caps a long run at"), "{text}");
        assert!(
            text.ends_with("come back to this distance once your easy pace is faster."),
            "{text}"
        );
    }

    #[test]
    fn a_marathon_whose_volume_holds_its_long_run_back_keeps_the_levers_offering_more_runs_only_when_they_meet_the_needs(
    ) {
        // VDOT 65: 150 minutes is past 16 mi. 30 mi a week over 4 runs in 12 weeks falls short by volume, not by the cap.
        let fast = case(
            MARATHON_M,
            4,
            12,
            30.0,
            9.0,
            65.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let fit = fit(&plan(&fast)).expect("a fit");
        assert!(!fit.meets());
        assert!(!fit.cap_limited());
        let readiness = assess(&plan_grid::request(&fast), &plan(&fast)).expect("assessed");
        let text = single(lines(&fast)).text;
        assert!(
            text.starts_with(
                "You may not be ready to finish a marathon comfortably with this plan."
            ),
            "{text}"
        );
        assert!(!text.contains("weekly mileage"), "{text}");
        assert!(!text.contains("walk breaks"), "{text}");
        assert_eq!(
            readiness.more_runs.is_some(),
            text.contains("runs a week, this plan would meet those needs"),
            "{text}"
        );
        assert!(text.contains("Consider"), "{text}");
    }

    #[test]
    fn a_later_race_is_offered_only_where_one_meets_the_needs() {
        // VDOT 65 at 10 mi a week on 3 runs: 150 minutes is past 16 mi, but no plan within the 30-week longest builds to
        // the marathon's needs, so only a shorter race is left.
        let volume = case(
            MARATHON_M,
            3,
            26,
            10.0,
            5.0,
            65.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let readiness = assess(&plan_grid::request(&volume), &plan(&volume)).expect("assessed");
        assert!(!readiness.fit.cap_limited());
        assert!(readiness.later_race_date.is_none());
        let text = single(lines(&volume)).text;
        assert!(
            !text.contains("later race") && !text.contains("on or after"),
            "{text}"
        );
        assert!(text.ends_with("Consider a shorter race."), "{text}");
    }

    #[test]
    fn a_typed_ceiling_is_named_only_when_the_plan_at_the_default_builds_further_toward_a_missed_need(
    ) {
        let half = case(
            HALF_MARATHON_M,
            5,
            12,
            15.0,
            5.0,
            45.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let blank = assess(&plan_grid::request(&half), &plan(&half)).expect("assessed");
        assert!(blank.limiting_ceiling.is_none());
        let typed = PlanRequest {
            volume_ceiling: Some(18.0 * MILE),
            ..plan_grid::request(&half)
        };
        let readiness = assess(
            &typed,
            &plan_generator::generate(&plan_fixtures::spec(&typed)).expect("generates"),
        )
        .expect("assessed");
        assert_eq!(readiness.limiting_ceiling, Some(18.0 * MILE));
        let note = note(&half, &plan(&half)).lines_with_plan(
            &value,
            &threshold,
            &race_name,
            Some(&PlanReadinessState::Assessed(readiness)),
        );
        let text = single(note).text;
        assert!(
            text.contains("Your weekly ceiling of 18 mi holds this plan back"),
            "{text}"
        );

        // A marathon at 35 mi a week from a 3 mi long run: the per-run guard, not the ceiling, holds its 10 mi long run,
        // so the plan at the default builds no further toward the 16 mi it misses.
        let guarded = case(
            MARATHON_M,
            5,
            10,
            35.0,
            3.0,
            33.8,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let default = plan_request_validator::default_ceiling(&plan_grid::request(&guarded))
            .expect("a default");
        let at_typed = PlanRequest {
            volume_ceiling: Some(default - 4.0 * MILE),
            ..plan_grid::request(&guarded)
        };
        let held = assess(
            &at_typed,
            &plan_generator::generate(&plan_fixtures::spec(&at_typed)).expect("generates"),
        )
        .expect("assessed");
        assert!(!held.fit.meets());
        assert!(held.limiting_ceiling.is_none());
    }

    #[test]
    fn a_pending_preview_checks_instead_of_reading_a_good_spot_and_a_plan_meeting_the_needs_leaves_the_note_as_it_was(
    ) {
        let ten = case(
            TEN_K_M,
            5,
            16,
            20.0,
            6.0,
            45.0,
            TrainingMethod::Daniels(DanielsMethod::default()),
        );
        let note = note(&ten, &plan(&ten));
        let unjudged = note.lines(&value, &threshold, &race_name);
        assert!(unjudged.first().expect("a first line").good);

        let pending = note.lines_with_plan(
            &value,
            &threshold,
            &race_name,
            Some(&PlanReadinessState::Pending),
        );
        assert_eq!(
            race_readiness::CHECKING_LINE,
            pending.first().expect("a first line").text
        );
        assert!(pending.iter().all(|l| !l.good), "{pending:?}");

        let met = assess(&plan_grid::request(&ten), &plan(&ten)).expect("assessed");
        assert!(met.fit.meets());
        assert_eq!(
            unjudged,
            note.lines_with_plan(
                &value,
                &threshold,
                &race_name,
                Some(&PlanReadinessState::Assessed(met)),
            )
        );
    }

    #[test]
    fn a_singles_plan_s_needs_are_their_distances_at_the_middle_of_its_e_band() {
        let singles = case(
            HALF_MARATHON_M,
            5,
            16,
            20.0,
            6.0,
            45.0,
            TrainingMethod::Singles(SinglesMethod::default()),
        );
        let plan = plan(&singles);
        let fit = fit(&plan).expect("a fit");
        assert_eq!(VolumeUnit::TimeSec, fit.unit);
        assert!((10.0 * plan.bands.e.mid_sec_per_mi() - fit.needed_long_run).abs() <= 1e-6);
        assert!((30.0 * plan.bands.e.mid_sec_per_mi() - fit.needed_peak).abs() <= 1e-6);
    }

    #[test]
    fn a_3_week_plan_whose_time_away_would_take_a_week_past_n_minus_k_of_n_keeps_the_4_week_hold() {
        // 4 mi a week over 4 runs to a 5K: the 3-week plan's first rise lands in week 3, away its first run day each
        // of weeks 0 to 3, and its three runs left would hold more than three-quarters of the week without the time away.
        // (From 2.5 mi over 3 runs, its first rise, at most 30% of 2.5 mi, is now too small to.) The athlete ran their
        // 4 mi in one run the day before, so the spike guard holds none of the first weeks' runs: with no run to read, it
        // would hold the plan's runs to its own short ones, and the runs left would stay small.
        let plain = plan_fixtures::request_with_basis(
            &plan_fixtures::request(
                &TrainingMethod::Daniels(DanielsMethod::default()),
                12,
                4,
                &BTreeSet::new(),
                Weekday::Sun,
                FIVE_K_M,
                Weekday::Sat,
                None,
                Some(plan_fixtures::five_k_anchor()),
                Some(4.0 * MILE),
                None,
                None,
                &PlanAvailability::none(),
                &BTreeMap::new(),
                PlanType::Race,
                None,
                None,
                None,
            ),
            |basis| ProgressionBasis {
                recent_runs: vec![RunVolume {
                    date: plan_fixtures::start() - Duration::days(1),
                    volume: 4.0 * MILE,
                }],
                ..basis.clone()
            },
        );
        let ceiling = plan_request_validator::default_ceiling(&plain);
        let unheld = plan_fixtures::spec(&PlanRequest {
            volume_ceiling: ceiling,
            ..plain.clone()
        });
        assert_eq!(
            progression_rule::SHORT_BUILD_HOLD_WEEKS,
            unheld.build_hold_weeks
        );
        let away_day = plan_generator::schedule(&unheld)
            .run_days
            .iter()
            .copied()
            .find(|&day| day != plan_generator::SUN)
            .expect("a run day that is not Sunday");
        let ranges: Vec<RangeInclusive<NaiveDate>> = (0..=3)
            .map(|week| {
                let day = plan_fixtures::day(week, weekday(away_day), plan_fixtures::start());
                day..=day
            })
            .collect();
        let away = plan_fixtures::away(&ranges, Availability::Unavailable, None);
        let short_plan = plan_generator::generate(&PlanSpec {
            availability: away.clone(),
            ..unheld.clone()
        })
        .expect("a short plan generates");
        // Kotlin's `(0..3)` is inclusive of 3, so the time away covers four weeks, not three.
        assert!(!plan_generator::keeps_away_share(
            &short_plan,
            &plan_generator::generate(&unheld).expect("a plan generates")
        ));

        let spec = plan_fixtures::spec(&PlanRequest {
            volume_ceiling: ceiling,
            availability: away,
            ..plain.clone()
        });
        assert_eq!(progression_rule::BUILD_HOLD_WEEKS, spec.build_hold_weeks);
        let plan = plan_generator::generate(&spec).expect("a plan generates");
        away_checks::assert_away_plan(
            &plan,
            &plan_generator::generate(&PlanSpec {
                availability: PlanAvailability::none(),
                ..spec.clone()
            })
            .expect("a plan generates"),
        );
    }
}
