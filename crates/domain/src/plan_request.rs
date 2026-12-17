//! Port of `PlanRequest.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::anchor::AnchorCandidate;
use crate::plan_availability::PlanAvailability;
use crate::plan_generator::DayNum;
use crate::plan_goal::PlanGoalInput;
use crate::progression_rule::ProgressionBasis;
use crate::training_method::TrainingMethod;
use crate::workout_model::DistanceUnit;

/// What the user asked for; `start_date` None means the default start, `volume_ceiling` is in the
/// method's unit. `basis` holds the athlete volumes the progression builds from, in the method's
/// unit too (SPEC AC 40, 43, 56, 150): its current volume is the one typed when
/// [`ProgressionBasis::current_volume_edited`], else the computed one, and its recent longest run is
/// likewise the typed value or computed history. `goal_time_sec` is the optional race goal, which only
/// the plan's record keeps (SPEC AC 83). `down_week_every` is the down-week interval N, None for Off
/// (AC 87). `availability` is each plan date's resolved availability (SPEC AC 24); `limited_weekdays`
/// are the run pattern's LIMITED weekdays, each with its cap in seconds or None for none (AC 58). The
/// `goal` says what the plan builds toward, with what its type needs (SPEC AC 110, 122–128).
#[derive(Debug, Clone, PartialEq)]
pub struct PlanRequest {
    pub name: String,
    pub method: TrainingMethod,
    pub anchor: Option<AnchorCandidate>,
    pub goal: PlanGoalInput,
    pub start_date: Option<NaiveDate>,
    pub runs_per_week: i32,
    pub unavailable_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
    pub volume_ceiling: Option<f64>,
    pub today: NaiveDate,
    pub basis: ProgressionBasis,
    pub goal_time_sec: Option<i32>,
    pub down_week_every: Option<i32>,
    pub availability: PlanAvailability,
    pub limited_weekdays: BTreeMap<u32, Option<i32>>,
    /// The unit the plan is written in, the athlete's display unit (QA-6).
    pub distance_unit: DistanceUnit,
    /// Whether the selected VDOT is projected from future planned quality training, not a measured result.
    pub anchor_projected: bool,
}

impl PlanRequest {
    /// Kotlin's constructor: the ten required fields, with the defaulted ones at their Kotlin defaults.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        name: String,
        method: TrainingMethod,
        anchor: Option<AnchorCandidate>,
        goal: PlanGoalInput,
        start_date: Option<NaiveDate>,
        runs_per_week: i32,
        unavailable_days: BTreeSet<DayNum>,
        long_run_day: DayNum,
        volume_ceiling: Option<f64>,
        today: NaiveDate,
    ) -> PlanRequest {
        PlanRequest {
            name,
            method,
            anchor,
            goal,
            start_date,
            runs_per_week,
            unavailable_days,
            long_run_day,
            volume_ceiling,
            today,
            basis: ProgressionBasis::default(),
            goal_time_sec: None,
            down_week_every: None,
            availability: PlanAvailability::none(),
            limited_weekdays: BTreeMap::new(),
            distance_unit: DistanceUnit::MI,
            anchor_projected: false,
        }
    }
}
