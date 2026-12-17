//! A workout to write to a plan folder — FolderWorkout.kt.

use std::collections::BTreeMap;

use chrono::NaiveDate;

use crate::analysed_plan::AnalysedPlan;
use crate::date_stretch;
use crate::plan_workout::PlanWorkout;
use crate::revision_op::RevisionOp;

/// A workout to write to a plan folder, including its date and offset from the folder's start.
#[derive(Debug, Clone, PartialEq)]
pub struct FolderWorkout {
    pub day: i32,
    pub date: NaiveDate,
    pub name: String,
    pub description: String,
}

/// This plan's workouts as a folder holds them, in its order; one without text holds an empty one.
pub fn folder_workouts(plan: &AnalysedPlan) -> Vec<FolderWorkout> {
    plan.workouts
        .iter()
        .map(|cw| FolderWorkout {
            day: cw.workout.day,
            date: cw.date,
            name: cw.workout.name.clone(),
            description: cw.workout.description.clone().unwrap_or_default(),
        })
        .collect()
}

/// Applies reviewed operations only to workouts strictly after the protected date.
pub fn revision_workouts(
    dated: &[(PlanWorkout, NaiveDate)],
    ops: &[RevisionOp],
    after: NaiveDate,
    folder_start: NaiveDate,
) -> Vec<FolderWorkout> {
    // byId = ops.associateBy { it.workoutId }
    let by_id: BTreeMap<i64, &RevisionOp> = ops.iter().map(|op| (op.workout_id(), op)).collect();
    // dated.filter { date > after }.sortedBy { date } — Kotlin's sortedBy is stable.
    let mut filtered: Vec<&(PlanWorkout, NaiveDate)> =
        dated.iter().filter(|(_, date)| *date > after).collect();
    filtered.sort_by_key(|(_, date)| *date);
    filtered
        .iter()
        .filter_map(|(workout, date)| {
            let day = date_stretch::days_between_long(folder_start, *date) as i32;
            match by_id.get(&workout.id) {
                None => Some(FolderWorkout {
                    day,
                    date: *date,
                    name: workout.name.clone(),
                    description: workout.description.clone().unwrap_or_default(),
                }),
                Some(RevisionOp::Remove { .. }) => None,
                Some(RevisionOp::Replace {
                    name, description, ..
                }) => Some(FolderWorkout {
                    day,
                    date: *date,
                    name: name.clone(),
                    description: description.clone(),
                }),
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `RevisionWorkoutsTest.kt`.
    #[test]
    fn only_future_workouts_are_kept_replaced_or_removed_in_date_order() {
        let workout = |id: i64, name: &str, description: Option<&str>| PlanWorkout {
            id,
            folder_id: 1,
            day: 0,
            name: name.to_string(),
            description: description.map(|s| s.to_string()),
            doc: None,
        };
        let today = d(2027, 3, 8);
        let dated = vec![
            (workout(3, "Remove", Some("old")), d(2027, 3, 11)),
            (workout(2, "Old", Some("text")), d(2027, 3, 10)),
            (workout(1, "Protected", Some("text")), today),
            (workout(4, "Keep", None), d(2027, 3, 9)),
        ];
        let ops = vec![
            RevisionOp::Remove { workout_id: 1 },
            RevisionOp::Replace {
                workout_id: 2,
                name: "New".to_string(),
                description: "new text".to_string(),
            },
            RevisionOp::Remove { workout_id: 3 },
        ];
        assert_eq!(
            vec![
                FolderWorkout {
                    day: 1,
                    date: d(2027, 3, 9),
                    name: "Keep".to_string(),
                    description: "".to_string(),
                },
                FolderWorkout {
                    day: 2,
                    date: d(2027, 3, 10),
                    name: "New".to_string(),
                    description: "new text".to_string(),
                },
            ],
            revision_workouts(&dated, &ops, today, today)
        );
    }
}
