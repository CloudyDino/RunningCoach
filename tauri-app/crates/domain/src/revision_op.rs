//! What a revised plan does to its workout — RevisionOp.kt.

/// What a revised plan does to its workout `workout_id` (SPEC AC 63–67).
#[derive(Debug, Clone, PartialEq)]
pub enum RevisionOp {
    /// Drops the workout.
    Remove { workout_id: i64 },
    /// Keeps the workout's date with `name` and the workout text `description` in its place.
    Replace {
        workout_id: i64,
        name: String,
        description: String,
    },
}

impl RevisionOp {
    /// The workout this op targets.
    pub fn workout_id(&self) -> i64 {
        match self {
            RevisionOp::Remove { workout_id } => *workout_id,
            RevisionOp::Replace { workout_id, .. } => *workout_id,
        }
    }
}
