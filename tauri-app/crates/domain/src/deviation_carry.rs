//! Carrying accepted deviations into a replacement folder — DeviationCarry.kt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::accepted_deviation::{AcceptedDeviation, AcceptedDeviations};
use crate::folder_workout::FolderWorkout;
use crate::plan_workout::PlanWorkout;
use crate::rule::Rule;

/// A value at an index — `kotlin.collections.IndexedValue`.
#[derive(Debug, Clone, PartialEq)]
pub struct IndexedValue<T> {
    pub index: usize,
    pub value: T,
}

/// Accepted deviations carried to a replacement folder, or dropped, with the index of each unchanged
/// session.
#[derive(Debug, Clone, PartialEq)]
pub struct DeviationCarry {
    pub carried: Vec<IndexedValue<AcceptedDeviation>>,
    pub dropped: Vec<AcceptedDeviation>,
    pub held_at: BTreeMap<i64, usize>,
}

/// Match live accepted deviations to unchanged sessions, claiming each replacement session at most
/// once.
pub fn carry_deviations(
    deviations: &[AcceptedDeviation],
    sessions: &BTreeMap<i64, (PlanWorkout, NaiveDate)>,
    revised: &[FolderWorkout],
    keeps_plan_check: &dyn Fn(&str) -> bool,
) -> DeviationCarry {
    let dates: BTreeMap<i64, NaiveDate> = sessions
        .iter()
        .map(|(id, (_, date))| (*id, *date))
        .collect();
    let live = AcceptedDeviations::live(deviations, &dates);
    let mut claimed: BTreeMap<i64, Option<usize>> = BTreeMap::new();
    let mut taken: BTreeSet<usize> = BTreeSet::new();
    let mut carried: Vec<IndexedValue<AcceptedDeviation>> = Vec::new();
    let mut dropped: Vec<AcceptedDeviation> = Vec::new();
    let mut held_at: BTreeMap<i64, usize> = BTreeMap::new();

    // `held`, lazily: each workout id's session index is computed once and remembered, whether or
    // not a session matched, exactly as `claimed.getOrPut` in Kotlin.
    let mut held = |id: i64| -> Option<usize> {
        if let Some(found) = claimed.get(&id) {
            return *found;
        }
        let (workout, date) = sessions.get(&id).expect("an involved workout is a session");
        let found = revised
            .iter()
            .enumerate()
            .find(|(i, w)| {
                !taken.contains(i)
                    && w.date == *date
                    && w.name == workout.name
                    && w.description == workout.description.as_deref().unwrap_or("")
            })
            .map(|(i, _)| i);
        if let Some(i) = found {
            taken.insert(i);
        }
        claimed.insert(id, found);
        found
    };

    for d in &live {
        if Rule::names_peak_check(&d.label) && !keeps_plan_check(&d.label) {
            dropped.push(d.clone());
            continue;
        }
        let keys: Vec<i64> = d.involved().keys().copied().collect();
        let indexes: BTreeMap<i64, Option<usize>> =
            keys.iter().map(|id| (*id, held(*id))).collect();
        // Kotlin's safe `indexes[d.workoutId]` returns null for a missing key, so read it the same
        // way rather than indexing.
        let index = indexes.get(&d.workout_id).copied().flatten();
        if index.is_none() || indexes.values().any(|i| i.is_none()) {
            dropped.push(d.clone());
        } else if let Some(index) = index {
            carried.push(IndexedValue {
                index,
                value: d.clone(),
            });
            for (id, i) in &indexes {
                held_at.insert(*id, i.expect("every involved workout matched"));
            }
        }
    }
    DeviationCarry {
        carried,
        dropped,
        held_at,
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::plan_intent::PlanIntent;

    fn date(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn session() -> PlanWorkout {
        PlanWorkout {
            id: 1,
            folder_id: 2,
            day: 0,
            name: "Easy".to_string(),
            description: Some("text".to_string()),
            doc: None,
        }
    }

    fn replacement() -> FolderWorkout {
        FolderWorkout {
            day: 0,
            date: date(2026, 12, 1),
            name: "Easy".to_string(),
            description: "text".to_string(),
        }
    }

    fn deviation() -> AcceptedDeviation {
        AcceptedDeviation {
            workout_id: 1,
            date: date(2026, 12, 1),
            label: "check".to_string(),
            week_monday: None,
            reason: "reason".to_string(),
            targets: BTreeMap::new(),
        }
    }

    /// Mirrors `DeviationCarryTest.kt`'s `only live unchanged sessions are carried`.
    #[test]
    fn only_live_unchanged_sessions_are_carried() {
        let sessions: BTreeMap<i64, (PlanWorkout, NaiveDate)> =
            BTreeMap::from([(1, (session(), date(2026, 12, 1)))]);
        let other_day = date(2026, 12, 2);
        let result = carry_deviations(
            &[
                deviation(),
                AcceptedDeviation {
                    date: other_day,
                    ..deviation()
                },
            ],
            &sessions,
            &[replacement()],
            &|_| true,
        );
        assert_eq!(
            result.carried,
            vec![IndexedValue {
                index: 0,
                value: deviation()
            }]
        );
        assert_eq!(result.held_at, BTreeMap::from([(1, 0)]));
        assert!(result.dropped.is_empty());
        assert_eq!(
            carry_deviations(
                &[deviation()],
                &sessions,
                &[FolderWorkout {
                    description: "changed".to_string(),
                    ..replacement()
                }],
                &|_| true
            )
            .dropped,
            vec![deviation()]
        );
        let intent = PlanIntent {
            taper_weeks: Some(1),
            ..PlanIntent::NONE
        };
        let peak = AcceptedDeviation {
            label: Rule::R5
                .check_name_for(&intent)
                .expect("rule 5 names its check"),
            ..deviation()
        };
        let dropped = carry_deviations(
            std::slice::from_ref(&peak),
            &sessions,
            &[replacement()],
            &|_| false,
        )
        .dropped;
        assert_eq!(dropped, vec![peak]);
        assert_eq!(
            carry_deviations(&[deviation()], &sessions, &[replacement()], &|_| false).carried,
            vec![IndexedValue {
                index: 0,
                value: deviation()
            }]
        );
    }

    /// Mirrors `DeviationCarryTest.kt`'s `identical replacement sessions cannot be claimed by two
    /// different workouts`.
    #[test]
    fn identical_replacement_sessions_cannot_be_claimed_by_two_different_workouts() {
        let sessions: BTreeMap<i64, (PlanWorkout, NaiveDate)> = BTreeMap::from([
            (1, (session(), date(2026, 12, 1))),
            (2, (PlanWorkout { id: 2, ..session() }, date(2026, 12, 1))),
        ]);
        let another = AcceptedDeviation {
            workout_id: 2,
            ..deviation()
        };
        let result = carry_deviations(
            &[deviation(), another.clone()],
            &sessions,
            &[replacement()],
            &|_| true,
        );
        assert_eq!(
            result.carried,
            vec![IndexedValue {
                index: 0,
                value: deviation()
            }]
        );
        assert_eq!(result.dropped, vec![another]);
        assert_eq!(result.held_at, BTreeMap::from([(1, 0)]));
    }

    /// Mirrors `DeviationCarryTest.kt`'s `all target sessions must remain unchanged and retain
    /// their new indexes`.
    #[test]
    fn all_target_sessions_must_remain_unchanged_and_retain_their_new_indexes() {
        let next = date(2026, 12, 2);
        let second = PlanWorkout {
            id: 2,
            name: "Long".to_string(),
            description: None,
            ..session()
        };
        let sessions: BTreeMap<i64, (PlanWorkout, NaiveDate)> =
            BTreeMap::from([(1, (session(), date(2026, 12, 1))), (2, (second, next))]);
        let targeted = AcceptedDeviation {
            targets: BTreeMap::from([(2, next)]),
            ..deviation()
        };
        let revised = vec![
            FolderWorkout {
                day: 1,
                date: next,
                name: "Long".to_string(),
                description: String::new(),
            },
            replacement(),
        ];
        let result = carry_deviations(
            std::slice::from_ref(&targeted),
            &sessions,
            &revised,
            &|_| true,
        );
        assert_eq!(
            result.carried,
            vec![IndexedValue {
                index: 1,
                value: targeted.clone()
            }]
        );
        assert_eq!(result.held_at, BTreeMap::from([(1, 1), (2, 0)]));
        let dropped = carry_deviations(
            std::slice::from_ref(&targeted),
            &sessions,
            &[replacement()],
            &|_| true,
        )
        .dropped;
        assert_eq!(dropped, vec![targeted]);
    }
}
