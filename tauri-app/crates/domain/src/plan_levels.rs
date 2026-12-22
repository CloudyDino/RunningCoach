//! The levels rule 1 holds a plan to — PlanLevels.kt.

use crate::analysed_plan::AnalysedPlan;
use crate::plan_intent::PlanIntent;
use crate::plan_levels_core;
use crate::progression_rule::ProgressionBasis;
use crate::week_levels::WeekLevels;
use crate::workout_model::Zone;

/// The levels rule 1 holds `plan` to (SPEC AC 218, 187, 219): those its `intent` stores, else those
/// of a plan built from `basis` at `runs_per_week` over its full weeks, the basis's current volume the
/// level before week 1; None with neither, when rule 1 walks the plan's weeks instead. A revision
/// stores the same levels it would be judged by.
pub fn plan_levels(
    plan: &AnalysedPlan,
    intent: &PlanIntent,
    basis: Option<&ProgressionBasis>,
    runs_per_week: i32,
) -> Option<WeekLevels> {
    plan_levels_core::plan_levels_core(
        intent,
        basis,
        runs_per_week,
        &plan.method,
        plan.paces.get(&Zone::E).copied(),
        plan.week_count(),
        plan.lead_in_weeks(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::classified_workout::ClassifiedWorkout;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::hard_days::WorkoutKind;
    use crate::plan_workout::PlanWorkout;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_model::DistanceUnit;
    use chrono::NaiveDate;
    use std::collections::HashMap;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `PlanLevelsCoreTest.kt`'s third case, which exercises this four-argument overload.
    #[test]
    fn analysed_plan_excludes_partial_lead_in_from_derived_levels() {
        let start = d(2027, 3, 1);
        let workout = ClassifiedWorkout {
            workout: PlanWorkout {
                id: 1,
                folder_id: 1,
                day: 0,
                name: "Easy".to_string(),
                description: None,
                doc: None,
            },
            date: start,
            week_index: 2,
            kind: WorkoutKind::Easy,
            zone_distance_m: indexmap::IndexMap::new(),
            zone_time_sec: indexmap::IndexMap::new(),
            volume: 0.0,
            has_hill_sprints: false,
            has_strides: false,
            fully_encodable: true,
        };
        let plan = AnalysedPlan {
            folder: FolderSnapshot {
                id: 1,
                name: "Plan".to_string(),
                start_date: Some(start),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            method: TrainingMethod::Daniels(DanielsMethod::default()),
            paces: HashMap::new(),
            workouts: vec![workout],
            bands: None,
            requested_start_date: Some(d(2027, 3, 4)),
            external: false,
            distance_unit: DistanceUnit::MI,
            walks_counted: false,
            labels_first: false,
        };
        let basis = ProgressionBasis {
            current_volume: Some(20_000.0),
            ..Default::default()
        };
        assert_eq!(
            plan_levels_core::plan_levels_core(
                &PlanIntent::NONE,
                Some(&basis),
                3,
                &plan.method,
                None,
                3,
                1
            ),
            plan_levels(&plan, &PlanIntent::NONE, Some(&basis), 3)
        );
    }
}
