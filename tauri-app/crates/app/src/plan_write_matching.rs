//! Exact checks that decide whether an uncertain Plan request landed.

use runningcoach_domain::plan_workout::PlanWorkout;

use crate::plan_write_recovery::PendingPlanWrite;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FolderCandidate {
    pub id: i64,
    pub workout_count: usize,
    pub applied: bool,
    pub recorded: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlanWriteMatch {
    Found(i64),
    Missing,
    Unclear(String),
}

#[derive(Default, Debug, Clone, Copy)]
pub struct SafePlanWriteMatching;

impl SafePlanWriteMatching {
    pub fn folder(pending: &PendingPlanWrite, candidates: &[FolderCandidate]) -> PlanWriteMatch {
        match candidates {
            [] => PlanWriteMatch::Missing,
            [only] if only.workout_count == 0 && !only.applied && !only.recorded => {
                PlanWriteMatch::Found(only.id)
            }
            [only] if only.workout_count > 0 || only.applied || only.recorded => {
                PlanWriteMatch::Unclear(format!(
                    "a folder named {} already holds a plan",
                    pending.folder_name
                ))
            }
            _ => PlanWriteMatch::Unclear(format!(
                "several folders are named {}",
                pending.folder_name
            )),
        }
    }

    pub fn workout(pending: &PendingPlanWrite, extra: &[PlanWorkout]) -> PlanWriteMatch {
        let Some(expected) = pending.workouts.get(pending.progress.workout_ids.len()) else {
            return PlanWriteMatch::Unclear(
                "the next workout is no longer part of the plan".into(),
            );
        };
        match extra {
            [] => PlanWriteMatch::Missing,
            [only] if only.day == expected.day && only.name == expected.name => {
                PlanWriteMatch::Found(only.id)
            }
            _ => PlanWriteMatch::Unclear(format!(
                "folder {} holds other workouts",
                pending.progress.folder_id.unwrap_or_default()
            )),
        }
    }

    pub fn kept(left: &[i64], eligible: Option<&[i64]>) -> Vec<i64> {
        let Some(eligible) = eligible else {
            return left.to_vec();
        };
        left.iter()
            .filter(|id| !eligible.contains(id))
            .copied()
            .collect()
    }

    pub fn removals(pending: &PendingPlanWrite, replaced: &[i64]) -> Vec<i64> {
        replaced
            .iter()
            .filter(|id| pending.confirmed_events.contains(id))
            .copied()
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::plan_write_recovery::{
        PendingPlanProgress, PendingPlanWorkout, PendingPlanWrite, PLAN_WRITE_DETAIL_SCHEMA,
    };
    use chrono::NaiveDate;
    use runningcoach_data::preference_records::PlanRecord;
    use runningcoach_domain::plan_workout::PlanWorkout;

    fn pending() -> PendingPlanWrite {
        PendingPlanWrite {
            schema_version: PLAN_WRITE_DETAIL_SCHEMA,
            id: "plan".to_string(),
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            selection_epoch: 1,
            draft_revision: 1,
            folder_name: "New plan".to_string(),
            folder_start: NaiveDate::from_ymd_opt(2026, 12, 7).unwrap(),
            start_date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
            apply: false,
            method: "DANIELS".to_string(),
            race_date: None,
            confirmed_plan: None,
            confirmed_events: vec![31, 32],
            confirmed_event_dates: std::collections::BTreeMap::new(),
            replacement_start_date: None,
            workouts: vec![PendingPlanWorkout {
                day: 2,
                date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
                name: "Easy".to_string(),
                description: "5 km easy".to_string(),
            }],
            record: PlanRecord::default(),
            starting_ctl: None,
            starting_atl: None,
            progress: PendingPlanProgress::default(),
        }
    }

    #[test]
    fn folder_match_accepts_one_empty_unapplied_unrecorded_candidate() {
        let candidate = FolderCandidate {
            id: 9,
            workout_count: 0,
            applied: false,
            recorded: false,
        };
        assert_eq!(
            PlanWriteMatch::Found(9),
            SafePlanWriteMatching::folder(&pending(), &[candidate])
        );
    }

    #[test]
    fn folder_match_never_adopts_conflicting_or_multiple_candidates() {
        let pending = pending();
        let used = FolderCandidate {
            id: 9,
            workout_count: 1,
            applied: false,
            recorded: false,
        };
        assert!(matches!(
            SafePlanWriteMatching::folder(&pending, std::slice::from_ref(&used)),
            PlanWriteMatch::Unclear(_)
        ));
        assert!(matches!(
            SafePlanWriteMatching::folder(
                &pending,
                &[
                    used.clone(),
                    FolderCandidate {
                        workout_count: 0,
                        ..used
                    }
                ]
            ),
            PlanWriteMatch::Unclear(_)
        ));
    }

    #[test]
    fn workout_match_adopts_only_the_exact_next_workout() {
        let pending = pending();
        let workout = PlanWorkout {
            id: 7,
            folder_id: 9,
            day: 2,
            name: "Easy".to_string(),
            description: Some("5 km easy".to_string()),
            doc: None,
        };
        assert_eq!(
            PlanWriteMatch::Found(7),
            SafePlanWriteMatching::workout(&pending, std::slice::from_ref(&workout))
        );
        assert!(matches!(
            SafePlanWriteMatching::workout(
                &pending,
                &[PlanWorkout {
                    name: "Different".to_string(),
                    ..workout
                }]
            ),
            PlanWriteMatch::Unclear(_)
        ));
    }

    #[test]
    fn removal_matching_stays_inside_the_reviewed_set() {
        let pending = pending();
        assert_eq!(
            vec![32],
            SafePlanWriteMatching::removals(&pending, &[32, 99])
        );
        assert_eq!(
            vec![31, 33],
            SafePlanWriteMatching::kept(&[31, 32, 33], Some(&[32]))
        );
    }
}
