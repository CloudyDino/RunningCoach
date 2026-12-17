//! Keep the largest pre-change run for each week touched by revision operations —
//! ChangedLongestRuns.kt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::calendar_math;
use crate::revision_op::RevisionOp;

/// A non-race workout and its volume in the plan being revised.
#[derive(Debug, Clone, PartialEq)]
pub struct RevisionRun {
    pub workout_id: i64,
    pub date: NaiveDate,
    pub volume: f64,
}

/// Keep the largest pre-change run for each week touched by revision operations.
pub fn with_changed_longest_runs(
    rebased: &BTreeMap<i32, f64>,
    runs: &[RevisionRun],
    ops: &[RevisionOp],
    start: NaiveDate,
) -> BTreeMap<i32, f64> {
    // changed = ops.mapNotNull { runs.firstOrNull { workoutId == op.workoutId } }.map { weekIndexFrom }
    let changed: Vec<i32> = ops
        .iter()
        .filter_map(|op| runs.iter().find(|r| r.workout_id == op.workout_id()))
        .map(|r| calendar_math::week_index_from(start, r.date))
        .collect();
    // longest = changed.toSet().associateWith { i -> runs.filter { week == i }.maxOf { volume } }
    let mut longest: BTreeMap<i32, f64> = BTreeMap::new();
    let changed_set: BTreeSet<i32> = changed.into_iter().collect();
    for &i in &changed_set {
        // Kotlin's maxOf keeps the first maximum: a strict `>` keeps the first.
        let mut best: Option<f64> = None;
        for r in runs
            .iter()
            .filter(|r| calendar_math::week_index_from(start, r.date) == i)
        {
            let better = match best {
                None => true,
                Some(m) => r.volume > m,
            };
            if better {
                best = Some(r.volume);
            }
        }
        if let Some(best) = best {
            longest.insert(i, best);
        }
    }
    // (rebased.keys + longest.keys).associateWith { maxOf(rebased[it] ?: 0.0, longest[it] ?: 0.0) }
    let mut out: BTreeMap<i32, f64> = BTreeMap::new();
    let all_keys: BTreeSet<i32> = rebased.keys().chain(longest.keys()).copied().collect();
    for &k in &all_keys {
        let rv = rebased.get(&k).copied().unwrap_or(0.0);
        let lv = longest.get(&k).copied().unwrap_or(0.0);
        out.insert(k, rv.max(lv));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `ChangedLongestRunsTest.kt`.
    #[test]
    fn keeps_the_original_longest_run_for_each_changed_week() {
        let start = d(2026, 12, 7);
        let runs = vec![
            RevisionRun {
                workout_id: 1,
                date: d(2026, 12, 7),
                volume: 3.0,
            },
            RevisionRun {
                workout_id: 2,
                date: d(2026, 12, 13),
                volume: 9.0,
            },
            RevisionRun {
                workout_id: 3,
                date: d(2026, 12, 14),
                volume: 5.0,
            },
        ];
        let ops = vec![
            RevisionOp::Remove { workout_id: 1 },
            RevisionOp::Remove { workout_id: 3 },
            RevisionOp::Remove { workout_id: 999 },
        ];
        let rebased = BTreeMap::from([(0, 10.0), (2, 4.0)]);
        assert_eq!(
            BTreeMap::from([(0, 10.0), (1, 5.0), (2, 4.0)]),
            with_changed_longest_runs(&rebased, &runs, &ops, start)
        );
    }
}
