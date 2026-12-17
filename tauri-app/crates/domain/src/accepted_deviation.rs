//! A move's violation the user accepted — AcceptedDeviation.kt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

/// A move's violation the user accepted with their `reason` (move SPEC AC 110): stored for the plan
/// slot `workout_id` holding the moved session, on its `date` when accepted, with the violation's
/// `label` and, for a rule-table violation, its week's Monday and the `targets` its rule targets, each
/// on its date then (empty: the moved session itself). It applies while every workout it involves
/// (`involved`) is on its stored date (AC 126).
#[derive(Debug, Clone, PartialEq)]
pub struct AcceptedDeviation {
    pub workout_id: i64,
    pub date: NaiveDate,
    pub label: String,
    pub week_monday: Option<NaiveDate>,
    pub reason: String,
    pub targets: BTreeMap<i64, NaiveDate>,
}

impl AcceptedDeviation {
    /// Each workout the deviation involves, the moved session's slot and the rule's targets, with its
    /// stored date.
    pub fn involved(&self) -> BTreeMap<i64, NaiveDate> {
        let mut involved = self.targets.clone();
        involved.insert(self.workout_id, self.date);
        involved
    }

    /// The workouts whose findings the deviation answers for: the rule's `targets`, else the moved
    /// session's slot.
    pub fn covered(&self) -> BTreeSet<i64> {
        if self.targets.is_empty() {
            BTreeSet::from([self.workout_id])
        } else {
            self.targets.keys().copied().collect()
        }
    }
}

/// Whether accepted deviations still apply to the currently dated plan workouts.
pub struct AcceptedDeviations;

impl AcceptedDeviations {
    /// The `deviations` whose every involved workout is still on its stored date in `dates`.
    pub fn live(
        deviations: &[AcceptedDeviation],
        dates: &BTreeMap<i64, NaiveDate>,
    ) -> Vec<AcceptedDeviation> {
        deviations
            .iter()
            .filter(|d| {
                d.involved()
                    .iter()
                    .all(|(id, date)| dates.get(id) == Some(date))
            })
            .cloned()
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `AcceptedDeviationsTest.kt`.
    #[test]
    fn a_deviation_lapses_when_any_involved_workout_moves_or_disappears_and_revives_when_restored()
    {
        let first = d(2027, 3, 1);
        let other = d(2027, 3, 4);
        let accepted = AcceptedDeviation {
            workout_id: 1,
            date: first,
            label: "label".to_string(),
            week_monday: None,
            reason: "reason".to_string(),
            targets: BTreeMap::from([(2, other)]),
        };
        let matching = BTreeMap::from([(1, first), (2, other)]);
        assert_eq!(
            vec![accepted.clone()],
            AcceptedDeviations::live(std::slice::from_ref(&accepted), &matching)
        );
        // The target's slot disappears.
        let without_two = BTreeMap::from([(1, first)]);
        assert!(AcceptedDeviations::live(std::slice::from_ref(&accepted), &without_two).is_empty());
        // The target's slot moves to a different date.
        let two_moved = BTreeMap::from([(1, first), (2, first)]);
        assert!(AcceptedDeviations::live(std::slice::from_ref(&accepted), &two_moved).is_empty());
        // Restored.
        assert_eq!(
            vec![accepted.clone()],
            AcceptedDeviations::live(std::slice::from_ref(&accepted), &matching)
        );
    }
}
