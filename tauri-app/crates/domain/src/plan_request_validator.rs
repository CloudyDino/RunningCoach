//! Port of `PlanRequestValidator.kt`.

use std::ops::RangeInclusive;

use chrono::NaiveDate;

use crate::anchor::{self, AnchorSource};
use crate::calendar_math;
use crate::constants::{MARATHON_M, METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::decimal_format::{format_decimal, format_one_decimal, kotlin_double_to_string};
use crate::english_date_format::format_english_weekday_date;
use crate::new_territory;
use crate::plan_availability::PlanAvailability;
use crate::plan_generator::{self, DayNum, GeneratedPlan};
use crate::plan_goal::{PlanGoal, PlanGoalInput};
use crate::plan_request::PlanRequest;
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::progression_rule::{self, ProgressionBasis};
use crate::race_plan_fit;
use crate::recent_run_pattern::plan_runs_per_week;
use crate::safe_build_warning::SafeBuildWarning;
use crate::training_method::{MethodId, TrainingMethod};
use crate::vdot;
use crate::workout_model::{DistanceUnit, VolumeUnit};

/// A rejected input; `field` is one of the `FIELD_` names below.
#[derive(Debug, Clone, PartialEq)]
pub struct ValidationError {
    pub field: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq)]
#[allow(clippy::large_enum_variant)] // Validation returns the spec by value, matching the Kotlin API.
pub enum PlanValidation {
    Ok {
        spec: PlanSpec,
    },
    Invalid {
        errors: Vec<ValidationError>,
    },
    /// Generation cannot start until the user supplies what `message` asks for.
    Blocked {
        message: String,
    },
}

pub const FIELD_RUNS_PER_WEEK: &str = "runsPerWeek";
pub const FIELD_RACE_DATE: &str = "raceDate";
pub const FIELD_START_DATE: &str = "startDate";
pub const FIELD_LONG_RUN_DAY: &str = "longRunDay";
pub const FIELD_RACE_DISTANCE: &str = "raceDistanceM";
pub const FIELD_VOLUME_CEILING: &str = "volumeCeiling";
pub const FIELD_ANCHOR: &str = "anchor";
pub const FIELD_DOWN_WEEKS: &str = "downWeeks";
pub const FIELD_WEEKS: &str = "weeks";
pub const FIELD_RACE_DAY: &str = "raceDay";

/// The race-date and race-day errors while each is still to be chosen; the form reports them before validating.
pub const RACE_DATE_MISSING: &str = "Choose a race date.";
pub const RACE_DAY_MISSING: &str = "Choose a race day.";

/// A Post-race plan's start-date error once its recovery has ended (SPEC AC 110).
pub const RECOVERY_OVER_MESSAGE: &str = "Recovery from this race is over";

pub const NO_ANCHOR_MESSAGE: &str =
    "Mark an activity as a hard effort or enter a recent race result, so the plan has a fitness anchor.";
pub const NO_CEILING_MESSAGE: &str =
    "Enter a weekly volume ceiling, so the plan knows how much volume it may build to.";
pub const NO_CURRENT_VOLUME_MESSAGE: &str = "Enter your starting weekly volume to build this plan.";
pub const NO_FITTING_CEILING_MESSAGE: &str = "No weekly volume ceiling fits this plan.";

/// The runs per week a plan may have (SPEC "Generator input limits and constraints"); Kotlin's
/// `val RUNS_PER_WEEK = PLAN_RUNS_PER_WEEK`, from [`crate::recent_run_pattern`].
pub fn runs_per_week() -> RangeInclusive<i32> {
    plan_runs_per_week()
}

/// The weeks a plan may run, as [`plan_weeks`] counts them (SPEC "Generator input limits and
/// constraints"); Kotlin's `val PLAN_WEEKS`, from `calendar_math`.
pub fn plan_weeks_range() -> RangeInclusive<i32> {
    calendar_math::PLAN_WEEKS_MIN..=calendar_math::PLAN_WEEKS_MAX
}

pub const BASE_WEEKS_MIN: i32 = 6;
pub const BASE_WEEKS_MAX: i32 = 30;

/// The full weeks a Base plan may run (SPEC AC 110).
pub fn base_weeks() -> RangeInclusive<i32> {
    BASE_WEEKS_MIN..=BASE_WEEKS_MAX
}

/// The Base plan's default (app default, no book source).
pub const DEFAULT_BASE_WEEKS: i32 = calendar_math::DEFAULT_BASE_WEEKS;

/// The weeks field's error for a number outside [`base_weeks`].
pub fn base_weeks_message() -> String {
    format!(
        "Choose {} to {} weeks.",
        base_weeks().start(),
        base_weeks().end()
    )
}

/// A Maintenance plan's blocks and their weeks (SPEC AC 107, 118).
pub const MAINTENANCE_BLOCKS: i32 = calendar_math::MAINTENANCE_BLOCKS;
pub const MAINTENANCE_BLOCK_WEEKS: i32 = calendar_math::MAINTENANCE_BLOCK_WEEKS;

/// The full weeks of a Maintenance plan: [`MAINTENANCE_BLOCKS`] blocks of [`MAINTENANCE_BLOCK_WEEKS`]
/// (SPEC AC 118).
pub const MAINTENANCE_WEEKS: i32 = MAINTENANCE_BLOCKS * MAINTENANCE_BLOCK_WEEKS;

/// The most weeks any plan runs, [`plan_weeks`] counting a Base plan's lead-in week.
pub const LONGEST_PLAN_WEEKS: i32 = {
    let plan_last = calendar_math::PLAN_WEEKS_MAX;
    let base_last_plus_one = BASE_WEEKS_MAX + 1;
    if plan_last > base_last_plus_one {
        plan_last
    } else {
        base_last_plus_one
    }
};

/// The down-week intervals a plan may have; None is Off (SPEC AC 86). Sorted, as the select and its
/// error name them.
pub fn down_week_intervals() -> [i32; 3] {
    [3, 4, 5]
}

/// The down week's place in its cycle for the interval `every`: N build weeks then the down week, so
/// N = 3 is the "4th" week, as the Down weeks select and its error name it.
pub fn down_week_ordinal(every: i32) -> String {
    let n = every + 1;
    let suffix = if (11..=13).contains(&(n % 100)) {
        "th"
    } else if n % 10 == 1 {
        "st"
    } else if n % 10 == 2 {
        "nd"
    } else if n % 10 == 3 {
        "rd"
    } else {
        "th"
    };
    format!("{n}{suffix}")
}

/// The down-week field's error, naming every one of [`down_week_intervals`]: "every 4th, 5th or 6th
/// week, or Off".
pub fn down_weeks_message() -> String {
    let ordinals: Vec<String> = down_week_intervals()
        .iter()
        .map(|&every| down_week_ordinal(every))
        .collect();
    let last = ordinals.len() - 1;
    format!(
        "Choose down weeks every {} or {} week, or Off.",
        ordinals[..last].join(", "),
        ordinals[last]
    )
}

// The standard race distances anchors normalise to (SPEC AC 45), a mile through a marathon.
const TENTHS: f64 = 10.0;

/// The first Monday strictly after `today`, so a Monday's default is the next week.
pub fn default_start_date(today: NaiveDate) -> NaiveDate {
    calendar_math::default_plan_start(today)
}

/// Weeks from the Monday on or before `start` through the race week, inclusive; past `i32`'s range,
/// its bound.
pub fn plan_weeks(start: NaiveDate, race_date: NaiveDate) -> i32 {
    calendar_math::plan_weeks(start, race_date)
}

/// [`plan_weeks`] counted whole, so a race date however far off never wraps into the plan range
/// (SPEC AC 139).
pub fn weeks_between(start: NaiveDate, race_date: NaiveDate) -> i64 {
    calendar_math::plan_weeks_between(start, race_date)
}

/// Why a race on `race_date`, `weeks` plan weeks away, is out of [`plan_weeks_range`]. A None renders
/// as the desktop's `"null"`.
pub fn plan_weeks_message(race_date: Option<NaiveDate>, weeks: Option<i64>) -> String {
    let date_text = race_date
        .map(format_english_weekday_date)
        .unwrap_or_else(|| "null".to_string());
    let weeks_text = weeks
        .map(|w| w.to_string())
        .unwrap_or_else(|| "null".to_string());
    format!(
        "The race date {date_text} makes a {weeks_text}-week plan; plans run {} to {} weeks.",
        calendar_math::PLAN_WEEKS_MIN,
        calendar_math::PLAN_WEEKS_MAX
    )
}

/// Full weeks F from `start` to `race_date`, race week included: [`plan_weeks`] less the partial
/// lead-in a start after its Monday opens with (SPEC AC 144, 159, 160, 168).
pub fn full_weeks(start: NaiveDate, race_date: NaiveDate) -> i32 {
    plan_weeks(start, race_date)
        - calendar_math::lead_in_weeks(calendar_math::monday_on_or_before(start), Some(start))
}

/// A missing anchor or current volume blocks; then every invalid field is reported at once; then a
/// missing ceiling blocks, and so does a plan no ceiling fits. Whether the ceiling fits the plan is
/// checked only once every other field is valid, because the plan must be built to know.
pub fn validate(req: &PlanRequest) -> PlanValidation {
    let unbounded = match check(req) {
        PlanValidation::Ok { spec } => spec,
        other => return other,
    };
    let ceiling = match req.goal.r#type() {
        // A Post-race plan has no ceiling field: its volume is set by V_race (SPEC AC 108, 124).
        PlanType::PostRace => unbounded.current_volume,
        PlanType::Race | PlanType::Base | PlanType::Maintenance => {
            match req.volume_ceiling.filter(|v| *v > 0.0) {
                Some(ceiling) => ceiling,
                None => {
                    return PlanValidation::Blocked {
                        message: NO_CEILING_MESSAGE.to_string(),
                    }
                }
            }
        }
    };
    let spec = PlanSpec {
        volume_ceiling: ceiling,
        ..unbounded
    };
    if let Some(plan) = fitted(&spec) {
        return PlanValidation::Ok {
            spec: with_hold(&spec, &plan, &|_| ceiling).spec,
        };
    }
    let unheld = PlanSpec {
        availability: PlanAvailability::none(),
        ..spec.clone()
    };
    // Too low a ceiling leaves runs under the method minimum or no room to taper (a marathon on a low ceiling).
    let minimum = match minimum_ceiling(&unheld) {
        Some(minimum) => minimum,
        None => {
            let message = plan_generator::spike_blocked_limit(&unheld)
                .map(|limit| spike_blocked_message(limit, &req.method, req.distance_unit))
                .unwrap_or_else(|| NO_FITTING_CEILING_MESSAGE.to_string());
            return PlanValidation::Blocked { message };
        }
    };
    let message = ceiling_message(
        ceiling,
        minimum,
        req.runs_per_week,
        req.method.volume_unit(),
        req.distance_unit,
    );
    PlanValidation::Invalid {
        errors: vec![ValidationError {
            field: FIELD_VOLUME_CEILING.to_string(),
            message,
        }],
    }
}

/// Why no plan fits when the spike guard holds a run to `limit`, under `method`'s shortest run
/// (DOMAIN "Single-run spike guard"): the most the athlete's recent runs allow, rounded down, beside
/// that shortest run, rounded up.
pub fn spike_blocked_message(
    limit: f64,
    method: &TrainingMethod,
    distance_unit: DistanceUnit,
) -> String {
    let most = match method.volume_unit() {
        VolumeUnit::DistanceM => format!(
            "{} {}",
            format_one_decimal((limit / distance_unit.metres() * TENTHS).floor() / TENTHS),
            distance_unit.label()
        ),
        VolumeUnit::TimeSec => {
            format!("{} min", (limit / SECONDS_PER_MINUTE as f64).floor() as i32)
        }
    };
    format!(
        "Your runs of the past 30 days allow no run longer than {most}, as no run may be more than 1.3 times the longest of the 30 days before it, and this method's shortest run is {}. Run a little longer first.",
        volume_text(
            method.easy_run_minimum(),
            method.volume_unit(),
            distance_unit
        )
    )
}

/// Why a `ceiling` the plan does not fit is rejected, naming the `minimum` ceiling it fits at. A
/// ceiling at or above the minimum gets its own wording; no known input reaches it, as sessions and
/// easy runs drop before a week fails, so a plan fits at every grid value from its minimum to its
/// safe-ramp peak. A distance is in `distance_unit`.
pub fn ceiling_message(
    ceiling: f64,
    minimum: f64,
    runs_per_week: i32,
    unit: VolumeUnit,
    distance_unit: DistanceUnit,
) -> String {
    let for_plan = format!("for {runs_per_week} runs a week and this race");
    if minimum > ceiling {
        format!(
            "The weekly volume ceiling must be at least {} {for_plan}.",
            volume_text(minimum, unit, distance_unit)
        )
    } else {
        format!(
            "This plan does not fit a weekly volume ceiling of {} {for_plan}; it fits at {}.",
            volume_text(ceiling, unit, distance_unit),
            volume_text(minimum, unit, distance_unit)
        )
    }
}

/// The ceiling a blank ceiling field stands for: the safe-ramp peak of `req`'s plan, whatever `req`'s
/// own ceiling (SPEC AC 59), held to the new-territory cap ([`new_territory::default_ceiling`]).
/// None while `req` lacks an anchor or a current volume or has an invalid field, so its plan cannot be
/// built.
pub fn default_ceiling(req: &PlanRequest) -> Option<f64> {
    Some(
        resolve(&PlanRequest {
            volume_ceiling: None,
            ..req.clone()
        })?
        .spec
        .volume_ceiling,
    )
}

/// The plan `req` builds as the plan builder builds it, a blank ceiling at its default
/// ([`default_ceiling`]); None when it does not validate. Each plan it weighs is generated once.
pub fn plan(req: &PlanRequest) -> Option<GeneratedPlan> {
    resolve(req)?.plan
}

/// A spec with its plan, when it fits.
struct Resolved {
    spec: PlanSpec,
    plan: Option<GeneratedPlan>,
}

/// `req`'s spec and plan, a blank ceiling (None) at the default the spec's own build hold gives it,
/// as [`default_ceiling`] and [`validate`] at that ceiling resolve it; None when `req` has an invalid
/// field or its plan does not fit.
fn resolve(req: &PlanRequest) -> Option<Resolved> {
    let unbounded = match check(&PlanRequest {
        volume_ceiling: None,
        ..req.clone()
    }) {
        PlanValidation::Ok { spec } => spec,
        _ => return None,
    };
    let typed = req.volume_ceiling.filter(|v| *v > 0.0);
    let ceiling_for: Box<dyn Fn(&PlanSpec) -> f64> = if req.goal.r#type() == PlanType::PostRace {
        Box::new(|spec| spec.current_volume)
    } else if let Some(typed) = typed {
        Box::new(move |_| typed)
    } else {
        Box::new(|spec| new_territory::default_ceiling(spec, plan_generator::safe_ramp_peak(spec)))
    };
    let spec = PlanSpec {
        volume_ceiling: ceiling_for(&unbounded),
        ..unbounded
    };
    let plan = match fitted(&spec) {
        Some(plan) => plan,
        None => return typed.is_none().then_some(Resolved { spec, plan: None }),
    };
    Some(with_hold(&spec, &plan, ceiling_for.as_ref()))
}

/// `spec`'s plan when it fits its ceiling, else None. No time away or dated limited day makes a plan
/// Invalid or Blocked (SPEC AC 48), so the fit is judged without them; the run pattern's limited
/// weekdays shape every week, as its run days do, so it is judged with them (AC 233).
///
/// A spec from [`check`] always has agreeing dates, so the generator's own consistency error is
/// unreachable here; the desktop throws on it, this panics.
fn fitted(spec: &PlanSpec) -> Option<GeneratedPlan> {
    if spec.availability == PlanAvailability::none() {
        plan_generator::generate_if_fits(spec).expect("a validated spec's dates agree")
    } else {
        let unbounded = PlanSpec {
            availability: PlanAvailability::none(),
            ..spec.clone()
        };
        if !plan_generator::fits_at(&unbounded, spec.volume_ceiling) {
            return None;
        }
        Some(plan_generator::generate(spec).expect("a validated spec's dates agree"))
    }
}

/// `spec`, whose plan `held4` fits its ceiling, with the build hold its plan takes: a Daniels race
/// plan whose 4-week holds fall short of the race's needs ([`race_plan_fit`]) holds each level
/// [`progression_rule::SHORT_BUILD_HOLD_WEEKS`] weeks instead, a level above the past year's biggest
/// week still 4 (`new_territory`), when that plan, at the ceiling `ceiling_for` gives it (its own
/// default for a blank field), fits, builds further toward a need `held4` misses, never where a run
/// cap keeps `held4`'s long run short of its need ([`race_plan_fit::PlanFit::cap_limited`]) and its
/// peak is met, and keeps each week its time away touches within n − k of n of the plan without it
/// ([`plan_generator::keeps_away_share`]), as every 4-week plan does; else `spec` with `held4`.
fn with_hold(
    spec: &PlanSpec,
    held4: &GeneratedPlan,
    ceiling_for: &dyn Fn(&PlanSpec) -> f64,
) -> Resolved {
    let kept = Resolved {
        spec: spec.clone(),
        plan: Some(held4.clone()),
    };
    if spec.method.id() != MethodId::Daniels
        || !matches!(spec.goal, PlanGoal::Race { .. })
        || spec.build_weeks() == 0
    {
        return kept;
    }
    let Some(fit) = race_plan_fit::fit(held4) else {
        return kept;
    };
    // With the peak met, more volume only lengthens a long run its run cap keeps short of the need
    // anyway (user decision 2026-12-09); with the peak missed, the hold may build toward it and
    // toward the cap.
    if fit.meets() || (fit.cap_limited() && fit.peak_met()) {
        return kept;
    }
    let unbounded = PlanSpec {
        volume_ceiling: plan_generator::LARGEST_CEILING,
        build_hold_weeks: progression_rule::SHORT_BUILD_HOLD_WEEKS,
        ..spec.clone()
    };
    let short = PlanSpec {
        volume_ceiling: ceiling_for(&unbounded),
        ..unbounded
    };
    let Some(short_plan) = fitted(&short) else {
        return kept;
    };
    if !race_plan_fit::builds_further(&short_plan, held4) {
        return kept;
    }
    if short.availability != PlanAvailability::none() {
        let unheld = plan_generator::generate(&PlanSpec {
            availability: PlanAvailability::none(),
            ..short.clone()
        })
        .expect("a validated spec's dates agree");
        if !plan_generator::keeps_away_share(&short_plan, &unheld) {
            return kept;
        }
    }
    Resolved {
        spec: short,
        plan: Some(short_plan),
    }
}

/// The notice for a `plan` whose ceiling is above `peak`, its spec's safe-ramp peak
/// ([`plan_generator::safe_ramp_peak`]) (SPEC AC 60, 61). None for a ceiling at or below the peak, or
/// within [`progression_rule::rounding_tolerance`] of it, where the plan peaks at the ceiling as far
/// as the generator's rounding can tell (AC 62), and for a plan that builds to no ceiling
/// ([`PlanType::builds_to_ceiling`]): a Maintenance plan holds at the current volume whatever its
/// ceiling.
pub fn safe_build_warning(plan: &GeneratedPlan, peak: f64) -> Option<SafeBuildWarning> {
    let spec = &plan.spec;
    if !spec.goal.r#type().builds_to_ceiling() {
        return None;
    }
    if spec.volume_ceiling <= peak + progression_rule::rounding_tolerance(spec.method.volume_unit())
    {
        return None;
    }
    // Kotlin's `maxOfOrNull`: the first maximum.
    let mut built_peak: Option<f64> = None;
    for week in &plan.weeks {
        if built_peak.is_none_or(|b| week.volume > b) {
            built_peak = Some(week.volume);
        }
    }
    Some(SafeBuildWarning {
        ceiling: spec.volume_ceiling,
        current_volume: spec.current_volume,
        build_weeks: spec.build_weeks(),
        peak,
        longest_week1_run: plan.longest_week1_run,
        recent_longest_run: spec.basis.recent_longest_run,
        built_peak,
    })
}

/// `req` as a spec with no ceiling yet ([`plan_generator::LARGEST_CEILING`]), or why it has none: a
/// missing anchor or current volume, or every invalid field, a too-large ceiling among them. Whether
/// the plan fits the ceiling is left to the caller.
fn check(req: &PlanRequest) -> PlanValidation {
    let Some(anchor) = &req.anchor else {
        return PlanValidation::Blocked {
            message: NO_ANCHOR_MESSAGE.to_string(),
        };
    };
    let v_race = match &req.goal {
        PlanGoalInput::PostRace { v_race, .. } => *v_race,
        _ => None,
    };
    let Some(current_volume) = (match req.goal.r#type() {
        // A Post-race plan's V_race is the current volume as of race day, else one the user typed
        // (SPEC AC 127).
        PlanType::PostRace => v_race.or_else(|| {
            req.basis
                .current_volume
                .filter(|_| req.basis.current_volume_edited)
        }),
        PlanType::Race | PlanType::Base | PlanType::Maintenance => req.basis.current_volume,
    }) else {
        return PlanValidation::Blocked {
            message: NO_CURRENT_VOLUME_MESSAGE.to_string(),
        };
    };
    let today = req.today;
    let start = req
        .start_date
        .unwrap_or_else(|| calendar_math::default_plan_start(today));
    let available_days = 7 - req.unavailable_days.len() as i32;
    let race = match &req.goal {
        PlanGoalInput::Race { date, distance_m } => Some((*date, *distance_m)),
        _ => None,
    };
    // Maintenance and Post-race plans have no down weeks, so they ignore the setting (SPEC AC 118, 126).
    let down_weeks = req.goal.r#type().has_down_weeks();
    // None while a race date or race day is still to be chosen.
    let goal = req.goal.goal();
    let weeks = goal.as_ref().map(|goal| goal.weeks(start));
    let anchor_vdot = anchor::anchor_vdot(anchor);
    let mut errors: Vec<ValidationError> = Vec::new();
    let runs = runs_per_week();
    if !runs.contains(&req.runs_per_week) {
        errors.push(ValidationError {
            field: FIELD_RUNS_PER_WEEK.to_string(),
            message: format!(
                "Runs per week must be {} to {}, not {}.",
                runs.start(),
                runs.end(),
                req.runs_per_week
            ),
        });
    } else if req.runs_per_week > available_days {
        errors.push(ValidationError {
            field: FIELD_RUNS_PER_WEEK.to_string(),
            message: format!(
                "Runs per week ({}) exceeds the {} weekdays not marked unavailable.",
                req.runs_per_week, available_days
            ),
        });
    }
    if start < today {
        errors.push(ValidationError {
            field: FIELD_START_DATE.to_string(),
            message: format!(
                "The start date {} is before today ({}).",
                format_english_weekday_date(start),
                format_english_weekday_date(today)
            ),
        });
    }
    if let Some((_, _)) = &race {
        if let Some(weeks) = weeks {
            if !plan_weeks_range().contains(&weeks) {
                errors.push(ValidationError {
                    field: FIELD_RACE_DATE.to_string(),
                    message: plan_weeks_message(
                        race.as_ref().expect("checked just above").0,
                        Some(weeks as i64),
                    ),
                });
            }
        } else {
            errors.push(ValidationError {
                field: FIELD_RACE_DATE.to_string(),
                message: RACE_DATE_MISSING.to_string(),
            });
        }
    }
    match &req.goal {
        PlanGoalInput::Base { weeks: input_weeks } => {
            if !base_weeks().contains(input_weeks) {
                errors.push(ValidationError {
                    field: FIELD_WEEKS.to_string(),
                    message: base_weeks_message(),
                });
            }
        }
        PlanGoalInput::PostRace {
            race: input_race, ..
        } => match input_race {
            None => errors.push(ValidationError {
                field: FIELD_RACE_DAY.to_string(),
                message: RACE_DAY_MISSING.to_string(),
            }),
            Some(race_day) if race_day.race_date > start => errors.push(ValidationError {
                field: FIELD_RACE_DAY.to_string(),
                message: "The race day is after the start date.".to_string(),
            }),
            Some(race_day) if start > race_day.last_recovery_day() => {
                errors.push(ValidationError {
                    field: FIELD_START_DATE.to_string(),
                    message: RECOVERY_OVER_MESSAGE.to_string(),
                })
            }
            _ => {}
        },
        PlanGoalInput::Race { .. } | PlanGoalInput::Maintenance => {}
    }
    // A plan without a race needs no race distance (SPEC AC 110).
    if let Some((_, distance_m)) = &race {
        if !distance_m.is_finite() || !(METERS_PER_MILE..=MARATHON_M).contains(distance_m) {
            errors.push(ValidationError {
                field: FIELD_RACE_DISTANCE.to_string(),
                message: format!(
                    "The race distance must be {} m to {} m, not {} m.",
                    format_decimal(METERS_PER_MILE).expect("a mile is finite"),
                    format_decimal(MARATHON_M).expect("a marathon is finite"),
                    kotlin_double_to_string(*distance_m)
                ),
            });
        } else if vdot::race_time_sec_or_null(anchor_vdot, *distance_m).is_none() {
            errors.push(ValidationError {
                field: FIELD_RACE_DISTANCE.to_string(),
                message: format!(
                    "The fitness anchor predicts no race time over {} m.",
                    kotlin_double_to_string(*distance_m)
                ),
            });
        } else if req
            .method
            .band_race_distances_m()
            .iter()
            .any(|&d| vdot::race_time_sec_or_null(anchor_vdot, d).is_none())
        {
            // Generation would throw on the first band whose race distance the anchor cannot pace.
            errors.push(ValidationError {
                field: FIELD_ANCHOR.to_string(),
                message: format!(
                    "The fitness anchor (VDOT {}) is outside the range this method can pace.",
                    format_one_decimal(anchor_vdot)
                ),
            });
        } else if !vdot::is_plausible(anchor_vdot) {
            errors.push(ValidationError {
                field: FIELD_ANCHOR.to_string(),
                message: format!(
                    "The fitness anchor (VDOT {}) is no runner's: RunningCoach paces VDOT {}–{}.",
                    format_one_decimal(anchor_vdot),
                    vdot::MIN_PLAUSIBLE_VDOT as i32,
                    vdot::MAX_PLAUSIBLE_VDOT as i32
                ),
            });
        }
    }
    if (req.volume_ceiling.unwrap_or(0.0)) > plan_generator::LARGEST_CEILING {
        errors.push(ValidationError {
            field: FIELD_VOLUME_CEILING.to_string(),
            message: "The weekly volume ceiling is too large to build a plan for.".to_string(),
        });
    }
    if down_weeks
        && req.down_week_every.is_some()
        && !down_week_intervals().contains(&req.down_week_every.expect("checked just above"))
    {
        errors.push(ValidationError {
            field: FIELD_DOWN_WEEKS.to_string(),
            message: down_weeks_message(),
        });
    }
    if req.unavailable_days.contains(&req.long_run_day) {
        errors.push(ValidationError {
            field: FIELD_LONG_RUN_DAY.to_string(),
            message: format!(
                "The long-run day, {}, is marked unavailable.",
                weekday_name(req.long_run_day)
            ),
        });
    }
    if !errors.is_empty() {
        return PlanValidation::Invalid { errors };
    }
    // A goal without its race date or race day is an error above, so the goal and its weeks are set.
    let goal = goal.expect("a goal without its race date or race day is an error above");
    let weeks = weeks.expect("a race goal without its weeks is an error above");
    let mut spec = PlanSpec::new(
        req.name.clone(),
        req.method.clone(),
        start,
        goal,
        weeks,
        req.runs_per_week,
        req.unavailable_days.clone(),
        req.long_run_day,
        plan_generator::LARGEST_CEILING,
        anchor_vdot,
        current_volume,
        ProgressionBasis {
            current_volume: Some(current_volume),
            current_volume_edited: req.basis.current_volume_edited && v_race.is_none(),
            ..req.basis.clone()
        },
    );
    spec.goal_time_sec = req.goal_time_sec;
    spec.down_week_every = req.down_week_every.filter(|_| down_weeks);
    spec.availability = req.availability.clone();
    spec.limited_weekdays = req.limited_weekdays.clone();
    spec.built_on = Some(req.today);
    spec.anchor_estimated = anchor.source == AnchorSource::EasyRuns;
    spec.anchor_projected = req.anchor_projected;
    spec.anchor = Some(anchor.clone());
    spec.distance_unit = req.distance_unit;
    PlanValidation::Ok { spec }
}

/// The smallest ceiling on the [`progression_rule::volume_step`] grid, from the generator's
/// [`plan_generator::ceiling_floor`] up to the safe-ramp peak, at which `spec`'s plan fits; the peak
/// itself when no grid value below it fits (SPEC AC 12). None, without scanning, when the plan does
/// not fit even at the safe-ramp peak (AC 13).
pub fn minimum_ceiling(spec: &PlanSpec) -> Option<f64> {
    let peak = plan_generator::safe_ramp_peak(spec);
    if !plan_generator::fits_at(spec, peak) {
        return None;
    }
    let step = progression_rule::volume_step(spec.method.volume_unit());
    // Grid values under the floor cannot fit; starting a step at or below it skips none that can.
    let first = ((plan_generator::ceiling_floor(spec) / step) as i32).max(1);
    // Kotlin walks `first, first+1, …` while the grid value is under the peak; each value is the
    // step times the counter, so the float product is taken per value, not accumulated.
    let mut counter = 0i32;
    loop {
        let value = (first + counter) as f64 * step;
        if value >= peak {
            return Some(peak);
        }
        if plan_generator::fits_at(spec, value) {
            return Some(value);
        }
        counter += 1;
    }
}

/// `volume` rounded up to the unit the user enters it in, so entering the text clears the check.
fn volume_text(volume: f64, unit: VolumeUnit, distance_unit: DistanceUnit) -> String {
    match unit {
        VolumeUnit::DistanceM => format!(
            "{} {}",
            format_one_decimal((volume / distance_unit.metres() * TENTHS).ceil() / TENTHS),
            distance_unit.label()
        ),
        VolumeUnit::TimeSec => {
            format!("{} min", (volume / SECONDS_PER_MINUTE as f64).ceil() as i32)
        }
    }
}

const WEEKDAY_NAMES: [&str; 7] = [
    "Monday",
    "Tuesday",
    "Wednesday",
    "Thursday",
    "Friday",
    "Saturday",
    "Sunday",
];

/// Kotlin's `day.name.lowercase().replaceFirstChar { it.uppercase() }`.
fn weekday_name(day: DayNum) -> &'static str {
    WEEKDAY_NAMES[day as usize]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::anchor::{AnchorCandidate, AnchorSource};
    use crate::plan_generator::{generate, SUN};
    use crate::training_method::DanielsMethod;
    use std::collections::BTreeSet;

    use crate::constants::METERS_PER_MILE;

    fn date(y: i32, m: u32, d: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
    }

    /// Mirrors `PlanRequestValidatorCommonTest.kt` (desktop JVM copy).
    #[test]
    fn valid_request_builds_and_invalid_dates_keep_their_desktop_copy() {
        let today = date(2026, 3, 4);
        let request = PlanRequest::new(
            "Synthetic plan".to_string(),
            TrainingMethod::Daniels(DanielsMethod::default()),
            Some(AnchorCandidate {
                source: AnchorSource::Manual,
                date: today,
                distance_m: 5000.0,
                time_sec: 1500.0,
                activity_id: None,
            }),
            PlanGoalInput::Race {
                date: Some(date(2026, 5, 23)),
                distance_m: 10000.0,
            },
            Some(date(2026, 3, 9)),
            5,
            BTreeSet::new(),
            SUN,
            Some(60.0 * METERS_PER_MILE),
            today,
        );
        let request = PlanRequest {
            basis: ProgressionBasis {
                current_volume: Some(40.0 * METERS_PER_MILE),
                ..ProgressionBasis::default()
            },
            ..request
        };
        let result = validate(&request);
        let PlanValidation::Ok { spec } = &result else {
            panic!("expected Ok, got {result:?}");
        };
        assert!(!generate(spec)
            .expect("a validated spec generates")
            .workouts
            .is_empty());

        let invalid_request = PlanRequest {
            start_date: Some(date(2026, 3, 3)),
            unavailable_days: BTreeSet::from([SUN]),
            ..request.clone()
        };
        let invalid = validate(&invalid_request);
        let PlanValidation::Invalid { errors } = &invalid else {
            panic!("expected Invalid, got {invalid:?}");
        };
        let messages: Vec<&str> = errors.iter().map(|e| e.message.as_str()).collect();
        assert_eq!(
            messages,
            vec![
                "The start date Tue 3 Mar 2026 is before today (Wed 4 Mar 2026).",
                "The long-run day, Sunday, is marked unavailable.",
            ]
        );
    }
}
