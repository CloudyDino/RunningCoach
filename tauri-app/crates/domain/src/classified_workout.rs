//! A dated workout with its kind and per-zone volume — ClassifiedWorkout.kt.

use chrono::NaiveDate;
use indexmap::IndexMap;

use crate::hard_days::WorkoutKind;
use crate::plan_workout::PlanWorkout;
use crate::workout_model::Zone;

/// A dated workout with its kind and per-zone volume. `volume` is in the plan method's unit;
/// `zone_distance_m` and `zone_time_sec` hold only the zones the workout has leaves in, in the order the
/// workout's steps first reach each zone (Kotlin `groupBy`'s order), so summing their values is
/// deterministic and adds in the oracle's order.
#[derive(Debug, Clone, PartialEq)]
pub struct ClassifiedWorkout {
    pub workout: PlanWorkout,
    pub date: NaiveDate,
    pub week_index: i32,
    pub kind: WorkoutKind,
    pub zone_distance_m: IndexMap<Zone, f64>,
    pub zone_time_sec: IndexMap<Zone, f64>,
    pub volume: f64,
    pub has_hill_sprints: bool,
    pub has_strides: bool,
    pub fully_encodable: bool,
}
