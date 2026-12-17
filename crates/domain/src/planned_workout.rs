//! One generated workout; `day` is its offset from the folder start and `volume` is in the method's unit,
//! ported from `PlannedWorkout.kt`.

use chrono::NaiveDate;

use crate::hard_days::WorkoutKind;
use crate::workout_model::StepNode;

#[derive(Debug, Clone, PartialEq)]
pub struct PlannedWorkout {
    pub day: i32,
    pub date: NaiveDate,
    pub week_index: i32,
    pub kind: WorkoutKind,
    pub steps: Vec<StepNode>,
    pub name: String,
    pub description: String,
    pub volume: f64,
}
