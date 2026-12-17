//! Whether a parsed workout can be written back out to intervals.icu text, ported from
//! `WorkoutEncodability.kt`. A workout is encodable when every leaf has an amount and a pace, unless its
//! label marks it as a timed stride or hill sprint (which intervals.icu writes without a target).

use crate::workout_model::{step_labels, LeafStep, WorkoutDoc, Zone};

/// Every leaf of `doc` has an amount and a pace (or is a timed stride / hill sprint); false for a null or
/// empty workout.
pub fn is_fully_encodable(doc: Option<&WorkoutDoc>) -> bool {
    let leaves: Vec<LeafStep> = match doc {
        Some(d) => d.leaves(),
        None => Vec::new(),
    };
    !leaves.is_empty()
        && leaves.iter().all(|it| {
            (it.duration_sec.is_some() || (it.distance_m.is_some() && it.distance_unit.is_some()))
                && (it.pace.is_some() || (it.duration_sec.is_some() && may_omit_pace(it)))
        })
}

/// Whether a leaf's label lets its pace target be omitted (a timed stride or hill sprint).
pub fn may_omit_pace(leaf: &LeafStep) -> bool {
    label_zone(leaf.label.as_deref().unwrap_or("")).is_some()
}

/// The zone a label names by substring (case-insensitive): a stride, a hill sprint, or none.
pub fn label_zone(label: &str) -> Option<Zone> {
    let lower = label.to_lowercase();
    if lower.contains(step_labels::STRIDE) {
        Some(Zone::Stride)
    } else if lower.contains("hill") {
        Some(Zone::Hill)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::workout_model::{DistanceUnit, PaceBand, StepIntensity, StepNode};

    fn leaf(
        label: &str,
        duration_sec: Option<i32>,
        distance_m: Option<f64>,
        distance_unit: Option<DistanceUnit>,
        pace: Option<PaceBand>,
    ) -> LeafStep {
        LeafStep {
            label: Some(label.to_string()),
            duration_sec,
            distance_m,
            distance_unit,
            pace,
            intensity: StepIntensity::Active,
            unread_pace_units: None,
            stated_pace: None,
        }
    }

    fn doc(steps: Vec<LeafStep>) -> WorkoutDoc {
        WorkoutDoc {
            steps: steps.into_iter().map(StepNode::Leaf).collect(),
        }
    }

    #[test]
    fn requires_amounts_and_paces_except_for_timed_strides_or_hills() {
        let stride = leaf("STRIDES", Some(20), None, None, None);
        let easy = leaf(
            "easy",
            Some(300),
            None,
            None,
            Some(PaceBand::new(600.0, 620.0)),
        );
        assert!(is_fully_encodable(Some(&doc(vec![
            stride.clone(),
            easy.clone()
        ]))));

        let mut hill = stride.clone();
        hill.label = Some("Hill Sprint".to_string());
        assert!(is_fully_encodable(Some(&doc(vec![hill]))));

        assert!(!is_fully_encodable(None));
        assert!(!is_fully_encodable(Some(&doc(vec![]))));

        let mut no_pace = easy.clone();
        no_pace.pace = None;
        assert!(!is_fully_encodable(Some(&doc(vec![no_pace]))));

        let mut stride_dist = stride.clone();
        stride_dist.duration_sec = None;
        stride_dist.distance_m = Some(100.0);
        assert!(!is_fully_encodable(Some(&doc(vec![stride_dist]))));

        let mut easy_dist = easy.clone();
        easy_dist.duration_sec = None;
        easy_dist.distance_m = Some(100.0);
        assert!(!is_fully_encodable(Some(&doc(vec![easy_dist]))));
    }

    #[test]
    fn label_zone_names_stride_and_hill() {
        assert_eq!(label_zone("STRIDES"), Some(Zone::Stride));
        assert_eq!(label_zone("Hill Sprint"), Some(Zone::Hill));
        assert_eq!(label_zone("hill sprints"), Some(Zone::Hill));
        assert_eq!(label_zone("easy"), None);
        assert_eq!(label_zone(""), None);
    }
}
