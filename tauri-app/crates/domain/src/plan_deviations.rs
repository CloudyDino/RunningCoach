//! The plan's accepted deviations — PlanDeviations.kt.

use std::collections::BTreeMap;

use chrono::NaiveDate;

use crate::accepted_deviation::{AcceptedDeviation, AcceptedDeviations};
use crate::analysed_plan::AnalysedPlan;
use crate::deviation_acknowledgement::acknowledges_deviation;
use crate::deviation_carry::{carry_deviations, DeviationCarry};
use crate::folder_workout::FolderWorkout;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::rule::Rule;

/// The plan's accepted deviations: what they store, what a revision preview says about them, and
/// which survive a move or an edit.
pub struct PlanDeviations;

/// The most characters a deviation's reason holds (move SPEC AC 66).
pub const MAX_REASON_LENGTH: usize = 200;

impl PlanDeviations {
    /// `reason` as it is stored: trimmed, and at most [`MAX_REASON_LENGTH`] characters.
    pub fn stored_reason(reason: &str) -> String {
        reason.trim().chars().take(MAX_REASON_LENGTH).collect()
    }

    /// A revision preview's line for `deviation`, which it drops (move SPEC AC 150–152).
    pub fn dropped_note(deviation: &AcceptedDeviation) -> String {
        format!(
            "Dropped accepted deviation: {} — {}",
            Rule::problem_of(&deviation.label),
            deviation.reason
        )
    }

    /// The reason a deleted workout's findings are accepted with (availability SPEC AC 110); no
    /// preview lists one it drops, as the user gave it no reason ([`dropped_notes`], AC 117).
    pub const DELETION_REASON: &'static str = "Deleted workout";

    /// A revision preview's lines for `dropped`, the deviations it drops, but those accepted for a
    /// deleted workout.
    pub fn dropped_notes(dropped: &[AcceptedDeviation]) -> Vec<String> {
        dropped
            .iter()
            .filter(|d| d.reason != Self::DELETION_REASON)
            .map(Self::dropped_note)
            .collect()
    }

    /// A move preview's line for `deviation`, which lapses as its session moves to another date
    /// (move SPEC AC 126).
    pub fn lapsed_note(deviation: &AcceptedDeviation) -> String {
        format!(
            "Accepted deviation \"{} — {}\" no longer applies on the new date",
            Rule::problem_of(&deviation.label),
            deviation.reason
        )
    }

    /// Those of `deviations` whose workouts are all still on the dates stored for them in `plan`; the
    /// rest have lapsed (AC 126).
    pub fn live(deviations: &[AcceptedDeviation], plan: &AnalysedPlan) -> Vec<AcceptedDeviation> {
        let dates: BTreeMap<i64, NaiveDate> = plan
            .workouts
            .iter()
            .map(|cw| (cw.workout.id, cw.date))
            .collect();
        AcceptedDeviations::live(deviations, &dates)
    }

    /// Those of `deviations` each workout of which ([`AcceptedDeviation::involved`]) is on its stored
    /// date by `dates`, workout id to date; one any of whose workouts left its date has lapsed, and
    /// applies again once it returns (AC 126).
    pub fn live_in_dates(
        deviations: &[AcceptedDeviation],
        dates: &BTreeMap<i64, NaiveDate>,
    ) -> Vec<AcceptedDeviation> {
        AcceptedDeviations::live(deviations, dates)
    }

    /// Those of `deviations` that involve workout `workout_id`, which an edit rewriting it drops
    /// (AC 150, 152).
    pub fn involving(
        deviations: &[AcceptedDeviation],
        workout_id: Option<i64>,
    ) -> Vec<AcceptedDeviation> {
        deviations
            .iter()
            .filter(|d| {
                workout_id.is_some() && workout_id.is_some_and(|id| d.involved().contains_key(&id))
            })
            .cloned()
            .collect()
    }

    /// Whether one of `live`, deviations that apply, acknowledges a finding of `rule` about the
    /// workout `workout_id` dated `date` (move SPEC AC 120–125, 145): rule 1's for any workout of the
    /// deviation's week, the others' for the workouts it covers
    /// ([`AcceptedDeviation::covered`]) only, each by the labels that answer for it. A plan-check
    /// finding about no workout (rule 5's, on the plan as a whole) is acknowledged by one of its rule's
    /// that targets none, for the same week, or for none when the finding has none (availability AC
    /// 110, COR-2). Rule 5's is acknowledged only by a deviation named exactly as the check of the
    /// plan's `intent` is, its own taper's, never another's (RR-2). A finding of any other rule is
    /// never acknowledged.
    pub fn acknowledges(
        live: &[AcceptedDeviation],
        rule: &Rule,
        workout_id: Option<i64>,
        date: Option<NaiveDate>,
        intent: Option<&PlanIntent>,
    ) -> bool {
        acknowledges_deviation(live, rule, workout_id, date, intent)
    }

    /// `plan`'s live `deviations` through a revision to `revised`: a deviation goes with its sessions
    /// when revised workouts hold each unchanged, on the same date with the same name and
    /// description, whose steps, classification and volume follow from them; a new workout id alone
    /// changes nothing (AC 147–149). A plan-wide one, rule 5's, whose sessions stand for no finding of
    /// their own, goes only while `keeps_plan_check` holds for its label, so a revision that changes
    /// the plan's intent or check drops it (RR-2). Every other live one is dropped (AC 150–152). The
    /// Kotlin default for `keeps_plan_check` is `{ true }`; use [`carry_default`] for it.
    pub fn carry(
        deviations: &[AcceptedDeviation],
        plan: &AnalysedPlan,
        revised: &[FolderWorkout],
        keeps_plan_check: &dyn Fn(&str) -> bool,
    ) -> DeviationCarry {
        let sessions: BTreeMap<i64, (PlanWorkout, NaiveDate)> = plan
            .workouts
            .iter()
            .map(|cw| (cw.workout.id, (cw.workout.clone(), cw.date)))
            .collect();
        carry_deviations(deviations, &sessions, revised, keeps_plan_check)
    }

    /// [`carry`] with the Kotlin default, keeping every plan check.
    pub fn carry_default(
        deviations: &[AcceptedDeviation],
        plan: &AnalysedPlan,
        revised: &[FolderWorkout],
    ) -> DeviationCarry {
        Self::carry(deviations, plan, revised, &|_| true)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::classified_workout::ClassifiedWorkout;
    use crate::deviation_carry::IndexedValue;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::hard_days::WorkoutKind;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use std::collections::HashMap;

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

    /// Mirrors `DeviationCarryTest.kt`'s `plan facade retains only live unchanged deviations`.
    #[test]
    fn plan_facade_retains_only_live_unchanged_deviations() {
        let plan = AnalysedPlan {
            folder: FolderSnapshot {
                id: 2,
                name: "Plan".to_string(),
                start_date: Some(date(2026, 12, 1)),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            method: TrainingMethod::Daniels(DanielsMethod::default()),
            paces: HashMap::new(),
            workouts: vec![ClassifiedWorkout {
                workout: session(),
                date: date(2026, 12, 1),
                week_index: 0,
                kind: WorkoutKind::Easy,
                zone_distance_m: HashMap::new(),
                zone_time_sec: HashMap::new(),
                volume: 0.0,
                has_hill_sprints: false,
                has_strides: false,
                fully_encodable: true,
            }],
            bands: None,
            requested_start_date: None,
            external: false,
            distance_unit: crate::workout_model::DistanceUnit::MI,
            walks_counted: false,
            labels_first: false,
        };
        let changed = AcceptedDeviation {
            date: date(2026, 12, 2),
            ..deviation()
        };
        assert_eq!(
            PlanDeviations::live(&[deviation(), changed], &plan),
            vec![deviation()]
        );
        assert_eq!(
            PlanDeviations::carry_default(&[deviation()], &plan, &[replacement()]).carried,
            vec![IndexedValue {
                index: 0,
                value: deviation()
            }]
        );
        assert_eq!(
            PlanDeviations::carry(
                &[deviation()],
                &plan,
                &[FolderWorkout {
                    description: "changed".to_string(),
                    ..replacement()
                }],
                &|_| true
            )
            .dropped,
            vec![deviation()]
        );
    }

    /// Mirrors `PlanDeviationTest.kt`'s COR-2 `involving` assertions (the live and carry parts of
    /// that test need the rules-engine fixtures and move with them).
    #[test]
    fn involving_keeps_deviations_that_involve_the_workout() {
        let targeted = AcceptedDeviation {
            workout_id: 1,
            date: date(2026, 12, 8),
            label: "Long run within its share of each week".to_string(),
            week_monday: Some(date(2026, 12, 7)),
            reason: "Short week".to_string(),
            targets: BTreeMap::from([(3, date(2026, 12, 13))]),
        };
        assert_eq!(
            PlanDeviations::involving(std::slice::from_ref(&targeted), Some(3)),
            vec![targeted.clone()]
        );
        assert!(PlanDeviations::involving(&[targeted], Some(2)).is_empty());
    }

    /// Mirrors `PlanDeviationTest.kt`'s `AC 66 a stored reason is trimmed and holds at most 200
    /// characters` and the AC 150–152 `droppedNote` assertion.
    #[test]
    fn stored_reason_is_trimmed_and_capped_and_dropped_notes_name_the_problem() {
        assert_eq!(PlanDeviations::stored_reason("  Work trip \n"), "Work trip");
        assert_eq!(
            PlanDeviations::stored_reason(&"x".repeat(250))
                .chars()
                .count(),
            MAX_REASON_LENGTH
        );
        let dropped = AcceptedDeviation {
            label: "Limited day".to_string(),
            reason: "Kept short".to_string(),
            ..deviation()
        };
        assert_eq!(
            PlanDeviations::dropped_note(&dropped),
            "Dropped accepted deviation: Limited day — Kept short"
        );
        let expected = PlanDeviations::dropped_note(&dropped);
        assert_eq!(
            PlanDeviations::dropped_notes(&[
                dropped.clone(),
                AcceptedDeviation {
                    reason: PlanDeviations::DELETION_REASON.to_string(),
                    ..dropped
                }
            ]),
            vec![expected]
        );
    }
}
