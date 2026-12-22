//! A folder's workouts classified under a method — AnalysedPlan.kt.

use crate::num::KotlinSum;
use std::collections::HashMap;

use chrono::NaiveDate;

use crate::calendar_math;
use crate::classified_workout::ClassifiedWorkout;
use crate::folder_snapshot::FolderSnapshot;
use crate::training_method::{MethodBands, TrainingMethod};
use crate::workout_model::{DistanceUnit, PaceBand, Zone};

/// A folder's workouts classified under `method`, in folder order; week 0 starts on the folder start
/// date. `paces` are the plan's own paces by zone, which edits to it are written at.
#[derive(Debug, Clone, PartialEq)]
pub struct AnalysedPlan {
    pub folder: FolderSnapshot,
    pub method: TrainingMethod,
    pub paces: HashMap<Zone, PaceBand>,
    pub workouts: Vec<ClassifiedWorkout>,
    /// The bands the plan was classified against when a caller supplied them.
    pub bands: Option<MethodBands>,
    /// The stored start date, None when the plan starts on its folder start (SPEC AC 136).
    pub requested_start_date: Option<NaiveDate>,
    /// Whether the plan is external, not one RunningCoach generated (no `PlanIntent`), retaining the
    /// race-week fallback long run.
    pub external: bool,
    /// The unit the plan is written in: titles, steps, paces and reasons; absent records and external
    /// plans use miles (QA-6).
    pub distance_unit: DistanceUnit,
    /// Whether a walk's distance counts in the plan's volume: true for plans predating QA-24 and
    /// external plans, false for newer generated plans. Every read and edit measures it the same way
    /// (COR-1).
    pub walks_counted: bool,
    /// Whether calendar step labels take precedence over their pace when zoning.
    pub labels_first: bool,
}

impl AnalysedPlan {
    /// The number of weeks: the highest week index plus one, zero when the plan has no workouts.
    pub fn week_count(&self) -> i32 {
        self.workouts
            .iter()
            .map(|cw| cw.week_index)
            .max()
            .unwrap_or(-1)
            + 1
    }

    /// 1 when `requested_start_date` falls after the folder start within week 0, so week 0 is a
    /// partial lead-in before full week 1, else 0 (SPEC AC 134).
    pub fn lead_in_weeks(&self) -> i32 {
        self.folder
            .start_date
            .map(|start| calendar_math::lead_in_weeks(start, self.requested_start_date))
            .unwrap_or(0)
    }

    /// Week `i`'s workouts, in plan order; empty when the week holds none.
    pub fn week(&self, i: i32) -> Vec<ClassifiedWorkout> {
        self.workouts
            .iter()
            .filter(|cw| cw.week_index == i)
            .cloned()
            .collect()
    }

    /// Week `i`'s volume in the method's unit.
    pub fn week_volume(&self, i: i32) -> f64 {
        self.workouts
            .iter()
            .filter(|cw| cw.week_index == i)
            .map(|cw| cw.volume)
            .kotlin_sum()
    }
}

#[cfg(test)]
mod tests {
    use crate::rule_fixtures::{danjels, plan};

    /// Kotlin's `sumOf` folds from `0.0`; Rust's `f64` sum starts at `-0.0`, which would show an empty
    /// week as "-0.0 mi".
    #[test]
    fn an_empty_week_has_positive_zero_volume() {
        let empty = plan(&[], danjels(), None);
        assert_eq!(0.0f64.to_bits(), empty.week_volume(0).to_bits());
    }
}
