//! A plan revised from the applied one — PlanRevision.kt.

use crate::num::KotlinSum;
use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::calendar_math;
use crate::changeable_day;
use crate::changed_longest_runs::{self, RevisionRun};
use crate::folder_workout::{self, FolderWorkout};
use crate::hard_days::WorkoutKind;
use crate::plan_intent::PlanIntent;
use crate::plan_levels;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::rebase_levels;
use crate::revision_op::RevisionOp;
use crate::run_activity::RunActivity;
use crate::week_levels::WeekLevels;
use crate::workout_model::Zone;

/// A replaced plan's intent by week, rebased onto the folder that replaces it (SPEC AC 72,
/// 219–221, 224): its down weeks, a down week that ended the week before the folder kept as
/// [`LAST_WEEK`]; the volumes and longest runs of the weeks they replaced; and the levels rule 1
/// holds the folder to.
#[derive(Debug, Clone, PartialEq)]
pub struct RebasedWeeks {
    pub down_week_indexes: BTreeSet<i32>,
    pub replaced_volumes: BTreeMap<i32, f64>,
    pub replaced_longest_runs: BTreeMap<i32, f64>,
    pub levels: Option<WeekLevels>,
    pub guard_held_weeks: BTreeSet<i32>,
}

/// The index, from a revised or realigned folder's start, of the calendar week before it.
pub const LAST_WEEK: i32 = -1;

/// The first day a revised or realigned plan holds; see [`changeable_day::first_changeable_day`].
pub fn first_changeable_day(today: NaiveDate, activities: &[RunActivity]) -> NaiveDate {
    changeable_day::first_changeable_day(today, activities)
}

/// The workouts of `dated` that fall after `after`, with `ops` applied; see
/// [`folder_workout::revision_workouts`].
pub fn workouts(
    dated: &[(PlanWorkout, NaiveDate)],
    ops: &[RevisionOp],
    after: NaiveDate,
    folder_start: NaiveDate,
) -> Vec<FolderWorkout> {
    folder_workout::revision_workouts(dated, ops, after, folder_start)
}

/// `rebased`, a revised plan's down weeks' longest runs, with the longest run the replaced plan held
/// for each week an Away card's `ops` change; see [`changed_longest_runs::with_changed_longest_runs`].
pub fn with_changed_longest_runs(
    rebased: &BTreeMap<i32, f64>,
    plan: &AnalysedPlan,
    ops: &[RevisionOp],
    start: NaiveDate,
) -> BTreeMap<i32, f64> {
    let runs: Vec<RevisionRun> = plan
        .workouts
        .iter()
        .filter(|cw| cw.kind != WorkoutKind::Race)
        .map(|cw| RevisionRun {
            workout_id: cw.workout.id,
            date: cw.date,
            volume: cw.volume,
        })
        .collect();
    changed_longest_runs::with_changed_longest_runs(rebased, &runs, ops, start)
}

/// The levels a revised plan is held to; see [`rebase_levels::rebase_levels`].
pub fn rebase_levels(
    replaced: &WeekLevels,
    replaced_week1: NaiveDate,
    revised_week1: NaiveDate,
    revised_weeks: i32,
    lead_in: bool,
) -> WeekLevels {
    rebase_levels::rebase_levels(
        replaced,
        replaced_week1,
        revised_week1,
        revised_weeks,
        lead_in,
    )
}

/// The weeks of `plan`, judged by `intent` and, without stored levels, by `basis`, moved `shift_days`
/// later onto a folder from the Monday `start` through `last`, requested from `requested_start`, its
/// first day (SPEC AC 72, 142, 219–221, 224).
#[allow(clippy::too_many_arguments)]
pub fn rebase(
    plan: &AnalysedPlan,
    intent: &PlanIntent,
    basis: Option<&ProgressionBasis>,
    todays: Option<&ProgressionBasis>,
    runs_per_week: i32,
    start: NaiveDate,
    requested_start: NaiveDate,
    last: NaiveDate,
    shift_days: i64,
) -> RebasedWeeks {
    // The replaced plan's calendar, moved with its workouts.
    let replaced_start =
        plan.folder.start_date.expect("a dated folder") + Duration::days(shift_days);
    let week = |index: i32| -> i32 {
        calendar_math::week_index_from(start, replaced_start + Duration::weeks(index as i64))
    };
    let moved = |by_week: &BTreeMap<i32, f64>| -> BTreeMap<i32, f64> {
        by_week
            .iter()
            .filter_map(|(&k, &v)| {
                let wk = week(k);
                if wk >= 0 {
                    Some((wk, v))
                } else {
                    None
                }
            })
            .collect()
    };
    let lead_in = calendar_math::lead_in_weeks(start, Some(requested_start));
    let full_weeks = calendar_math::week_index_from(start, last) + 1 - lead_in;
    // The replaced plan's week that the folder's first calendar week is.
    let first = calendar_math::week_index_from(replaced_start, start);
    let levels = plan_levels::plan_levels(plan, intent, basis, runs_per_week)
        .map(|levels| {
            let rebased = rebase_levels::rebase_levels(
                &levels,
                replaced_start + Duration::weeks(plan.lead_in_weeks() as i64),
                start + Duration::weeks(lead_in as i64),
                full_weeks.max(0),
                lead_in > 0,
            );
            if lead_in == 0 || first < 0 || first >= plan.lead_in_weeks() {
                return rebased;
            }
            let runs = plan
                .week(first)
                .iter()
                .filter(|cw| cw.kind != WorkoutKind::Race)
                .count() as i32;
            let held = levels.lead_in.unwrap_or_else(|| {
                let base = levels.weeks.first().copied().unwrap_or(levels.before_week1);
                base * runs as f64 / runs_per_week as f64
            });
            let mut out = rebased;
            out.lead_in = Some(held);
            out.before_lead_in = Some(levels.before_lead_in.unwrap_or(levels.before_week1));
            out
        })
        .or_else(|| {
            todays
                .and_then(|t| t.current_volume)
                .filter(|_| lead_in > 0 && first >= 0 && first < plan.week_count())
                .map(|current| {
                    let step = progression_rule::per_session_step(
                        plan.method.volume_unit(),
                        plan.paces.get(&Zone::E).map(|b| b.fast_sec_per_mi),
                    );
                    let planned: f64 = plan
                        .week(first)
                        .iter()
                        .filter(|cw| cw.kind != WorkoutKind::Race)
                        .map(|cw| cw.volume)
                        .kotlin_sum();
                    WeekLevels {
                        before_week1: current,
                        weeks: progression_rule::levels(
                            current,
                            runs_per_week,
                            step,
                            full_weeks.max(1),
                        ),
                        lead_in: Some(planned),
                        before_lead_in: None,
                    }
                })
        });
    RebasedWeeks {
        down_week_indexes: intent
            .down_week_indexes
            .iter()
            .map(|&i| week(i))
            .filter(|&w| w >= LAST_WEEK)
            .collect(),
        replaced_volumes: moved(&intent.replaced_volumes),
        replaced_longest_runs: moved(&intent.replaced_longest_runs),
        levels,
        guard_held_weeks: intent
            .guard_held_weeks
            .iter()
            .map(|&i| week(i))
            .filter(|&w| w >= 0)
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_model::DistanceUnit;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `PlanRevisionCommonTest.kt`.
    #[test]
    fn shifted_revision_rebases_retained_history_by_calendar_week() {
        let original_start = d(2027, 3, 1);
        let plan = AnalysedPlan {
            folder: FolderSnapshot {
                id: 7,
                name: "Plan".to_string(),
                start_date: Some(original_start),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            method: TrainingMethod::Daniels(DanielsMethod::default()),
            paces: std::collections::HashMap::new(),
            workouts: vec![],
            bands: None,
            requested_start_date: None,
            external: false,
            distance_unit: DistanceUnit::MI,
            walks_counted: false,
            labels_first: false,
        };
        let intent = PlanIntent {
            down_week_indexes: BTreeSet::from([0, 1, 3]),
            replaced_volumes: BTreeMap::from([(0, 10.0), (1, 20.0), (3, 30.0)]),
            replaced_longest_runs: BTreeMap::from([(0, 5.0), (3, 9.0)]),
            ..PlanIntent::NONE
        };

        let rebased = rebase(
            &plan,
            &intent,
            None,
            None,
            3,
            d(2027, 3, 22),
            d(2027, 3, 22),
            d(2027, 4, 11),
            14,
        );
        assert_eq!(BTreeSet::from([-1, 0, 2]), rebased.down_week_indexes);
        assert_eq!(
            BTreeMap::from([(0, 20.0), (2, 30.0)]),
            rebased.replaced_volumes
        );
        assert_eq!(BTreeMap::from([(2, 9.0)]), rebased.replaced_longest_runs);
        assert!(rebased.levels.is_none());
    }
}
