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
