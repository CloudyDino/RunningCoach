//! A workout read back from a plan folder; `day` is its offset from the folder start, `doc` None when unparsed,
//! ported from `PlanWorkout.kt`.

use crate::workout_model::WorkoutDoc;

#[derive(Debug, Clone, PartialEq)]
pub struct PlanWorkout {
    pub id: i64,
    pub folder_id: i64,
    pub day: i32,
    pub name: String,
    pub description: Option<String>,
    pub doc: Option<WorkoutDoc>,
}
