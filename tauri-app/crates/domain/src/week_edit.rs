//! One workout changed by a week card — WeekEdit.kt.

use chrono::NaiveDate;

use crate::hard_days::WorkoutKind;
use crate::suggestion_diff::WorkoutSnapshot;
use crate::workout_model::VolumeUnit;

/// One workout changed by a week card, with the exact before and after shown to the athlete.
#[derive(Debug, Clone, PartialEq)]
pub struct WeekEdit {
    pub workout_id: i64,
    pub date: NaiveDate,
    pub kind: WorkoutKind,
    pub before: WorkoutSnapshot,
    pub after: WorkoutSnapshot,
    pub cut: f64,
    pub volume_after: f64,
    pub volume_unit: VolumeUnit,
    pub writable: bool,
    /// Defaults to `cut`.
    pub shown_cut: f64,
}

impl WeekEdit {
    /// A new week edit; `shown_cut` defaults to `cut`.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        workout_id: i64,
        date: NaiveDate,
        kind: WorkoutKind,
        before: WorkoutSnapshot,
        after: WorkoutSnapshot,
        cut: f64,
        volume_after: f64,
        volume_unit: VolumeUnit,
        writable: bool,
    ) -> WeekEdit {
        WeekEdit {
            workout_id,
            date,
            kind,
            before,
            after,
            cut,
            volume_after,
            volume_unit,
            writable,
            shown_cut: cut,
        }
    }
}
