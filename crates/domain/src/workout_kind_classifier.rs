//! Classifies a workout's kind in priority order, using its labels and its race-day status —
//! WorkoutKindClassifier.kt.

use crate::hard_days::WorkoutKind;
use crate::plan_workout::PlanWorkout;
use crate::workout_model::{step_labels, Zone};

const LONG_RUN_TITLE: &str = "Long Run";
const TIME_TRIAL_MARKER: &str = "time trial";
const QUALITY_ZONES: [Zone; 4] = [Zone::T, Zone::I, Zone::R, Zone::SubT];

/// RACE (on race day, or `race` in the name or a leaf label) wins over LONG for a name starting
/// `Long Run`, then QUALITY (any T, I, R or sub-T zone, or `time trial` in the name or a leaf label),
/// then LONG (`long` name or leaf label), else EASY.
pub fn classify(workout: &PlanWorkout, zones: &[Zone], on_race_day: bool) -> WorkoutKind {
    let leaves = workout
        .doc
        .as_ref()
        .map(|doc| doc.leaves())
        .unwrap_or_default();
    if on_race_day || mentions(workout, step_labels::RACE) {
        WorkoutKind::Race
    } else if workout
        .name
        .trim_start()
        .to_lowercase()
        .starts_with(&LONG_RUN_TITLE.to_lowercase())
    {
        WorkoutKind::Long
    } else if zones
        .iter()
        .any(|zone| QUALITY_ZONES.contains(zone))
        || mentions(workout, TIME_TRIAL_MARKER)
    {
        WorkoutKind::Quality
    } else if workout.name.to_lowercase().contains(step_labels::LONG)
        || leaves
            .iter()
            .any(|leaf| leaf.has_label(step_labels::LONG))
    {
        WorkoutKind::Long
    } else {
        WorkoutKind::Easy
    }
}

/// Whether `workout`'s name or a leaf label contains `marker`, whatever its letter case.
pub fn mentions(workout: &PlanWorkout, marker: &str) -> bool {
    let marker = marker.to_lowercase();
    workout.name.to_lowercase().contains(&marker)
        || workout
            .doc
            .as_ref()
            .map(|doc| doc.leaves())
            .unwrap_or_default()
            .iter()
            .any(|leaf| {
                leaf.label
                    .as_deref()
                    .unwrap_or("")
                    .to_lowercase()
                    .contains(&marker)
            })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::workout_model::{LeafStep, StepIntensity, StepNode, WorkoutDoc};

    fn workout(name: &str, label: Option<&str>) -> PlanWorkout {
        PlanWorkout {
            id: 1,
            folder_id: 2,
            day: 0,
            name: name.to_string(),
            description: None,
            doc: label.map(|l| WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some(l),
                    Some(60),
                    None,
                    None,
                    None,
                    StepIntensity::Active,
                ))],
            }),
        }
    }

    /// Mirrors `WorkoutKindClassifierTest.kt`.
    #[test]
    fn race_then_titled_long_run_take_priority_over_quality() {
        let quality = [Zone::T];
        assert_eq!(
            WorkoutKind::Race,
            classify(&workout("Long Run", None), &quality, true)
        );
        assert_eq!(
            WorkoutKind::Race,
            classify(&workout("Long Run", Some("RACE")), &quality, false)
        );
        assert_eq!(
            WorkoutKind::Long,
            classify(&workout("  long run", None), &quality, false)
        );
        assert_eq!(
            WorkoutKind::Quality,
            classify(&workout("Long steady", None), &quality, false)
        );
    }

    #[test]
    fn time_trial_long_label_and_easy_fallback_are_classified() {
        assert_eq!(
            WorkoutKind::Quality,
            classify(&workout("Time Trial", None), &[], false)
        );
        assert_eq!(
            WorkoutKind::Long,
            classify(&workout("Easy", Some("Long")), &[], false)
        );
        assert_eq!(WorkoutKind::Easy, classify(&workout("Easy", None), &[], false));
    }
}