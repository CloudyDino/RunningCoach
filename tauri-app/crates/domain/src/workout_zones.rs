//! Classifies workout steps by their labels, intensity or pace without platform dependencies —
//! WorkoutZones.kt.

use std::collections::HashMap;

use crate::plan_workout::PlanWorkout;
use crate::training_method::MethodBands;
use crate::workout_encodability::label_zone;
use crate::workout_model::{step_labels, LeafStep, PaceBand, StepIntensity, Zone};

pub const INJURY_CUT_LABEL: &str = "injury cut";

/// The zones in the order `mainZoneOf` reads them: the hardest first.
const MAIN_ZONE_ORDER: [Zone; 5] = [Zone::I, Zone::R, Zone::T, Zone::SubT, Zone::M];

/// The label-exact zone table, in Kotlin's `mapOf` insertion order.
const LABELLED_ZONES: &[(&str, Zone)] = &[
    (step_labels::EASY, Zone::E),
    (step_labels::LONG, Zone::E),
    (step_labels::WARM_UP, Zone::E),
    (step_labels::COOL_DOWN, Zone::E),
    (step_labels::JOG, Zone::E),
    (step_labels::WALK, Zone::E),
    (step_labels::WALK_BACK, Zone::E),
    (step_labels::T, Zone::T),
    (step_labels::I, Zone::I),
    (step_labels::R, Zone::R),
    (step_labels::SUB_T, Zone::SubT),
];

/// Whether the leaf's label names a race, by substring and letter case.
pub fn is_race_leaf(leaf: &LeafStep) -> bool {
    leaf.label
        .as_deref()
        .unwrap_or("")
        .to_lowercase()
        .contains(step_labels::RACE)
}

/// The zone a leaf's intensity or fixed label names (REST recovery, stride, hill), or None.
fn fixed_zone(leaf: &LeafStep) -> Option<Zone> {
    if leaf.intensity == StepIntensity::Rest {
        Some(Zone::Rest)
    } else {
        label_zone(leaf.label.as_deref().unwrap_or(""))
    }
}

/// The zone the leaf's label names exactly, or one starting with the injury-cut label; None when the
/// label names no zone.
fn labelled_zone(leaf: &LeafStep) -> Option<Zone> {
    LABELLED_ZONES
        .iter()
        .find(|(label, _)| leaf.has_label(label))
        .map(|(_, zone)| *zone)
        .or_else(|| {
            leaf.label
                .as_deref()
                .is_some_and(|l| l.trim().to_lowercase().starts_with(INJURY_CUT_LABEL))
                .then_some(Zone::E)
        })
}

/// Whether the leaf is labelled: a race leaf, or one whose zone its intensity or label names.
pub fn is_labelled(leaf: &LeafStep) -> bool {
    is_race_leaf(leaf) || stated_zone(leaf).is_some()
}

/// Whether every `workouts` leaf is labelled and measured (a duration or a distance), and no workout
/// is step-less.
pub fn is_fully_labelled(workouts: &[PlanWorkout]) -> bool {
    workouts.iter().all(|workout| {
        let leaves = workout
            .doc
            .as_ref()
            .map(|doc| doc.leaves())
            .unwrap_or_default();
        !leaves.is_empty()
            && leaves.iter().all(|leaf| {
                is_labelled(leaf) && (leaf.duration_sec.is_some() || leaf.distance_m.is_some())
            })
    })
}

/// Each zone's most frequent labelled pace among `workouts`' unmeasured-zone leaves, first-seen on a
/// tie, as Kotlin's `maxBy` keeps the first maximum.
pub fn labelled_paces(workouts: &[PlanWorkout]) -> HashMap<Zone, PaceBand> {
    // Zone, then that zone's leaves' paces, in first-seen order.
    let mut groups: Vec<(Zone, Vec<PaceBand>)> = Vec::new();
    for workout in workouts {
        let leaves = workout
            .doc
            .as_ref()
            .map(|doc| doc.leaves())
            .unwrap_or_default();
        for leaf in leaves.iter().filter(|leaf| fixed_zone(leaf).is_none()) {
            if let (Some(pace), Some(zone)) = (leaf.pace, labelled_zone(leaf)) {
                match groups.iter_mut().find(|(z, _)| *z == zone) {
                    Some((_, paces)) => paces.push(pace),
                    None => groups.push((zone, vec![pace])),
                }
            }
        }
    }
    let mut out = HashMap::new();
    for (zone, paces) in groups {
        let mut counts: Vec<(PaceBand, usize)> = Vec::new();
        for pace in paces {
            match counts.iter_mut().find(|(p, _)| *p == pace) {
                Some((_, count)) => *count += 1,
                None => counts.push((pace, 1)),
            }
        }
        // Kotlin's maxBy keeps the first maximum: a strict `>` keeps the first.
        let mut best: Option<(PaceBand, usize)> = None;
        for entry in counts {
            let better = match &best {
                None => true,
                Some((_, best_count)) => entry.1 > *best_count,
            };
            if better {
                best = Some(entry);
            }
        }
        if let Some((pace, _)) = best {
            out.insert(zone, pace);
        }
    }
    out
}

/// The zone the leaf's intensity or label states, or None when it states none.
pub fn stated_zone(leaf: &LeafStep) -> Option<Zone> {
    fixed_zone(leaf).or_else(|| labelled_zone(leaf))
}

/// The leaf's stated zone, E when it states none.
pub fn leaf_zone(leaf: &LeafStep) -> Zone {
    stated_zone(leaf).unwrap_or(Zone::E)
}

/// The hardest of `zones` in the main-zone order, E when none of them is one.
pub fn main_zone_of(zones: &[Zone]) -> Zone {
    MAIN_ZONE_ORDER
        .iter()
        .find(|zone| zones.contains(zone))
        .copied()
        .unwrap_or(Zone::E)
}

/// Kotlin's second `leafZone` overload: the leaf's stated zone, else the band of `bands` whose middle
/// is nearest the leaf's pace, E without bands or a pace. Kotlin's `minBy` keeps the first minimum, as
/// Rust's `min_by` does.
pub fn leaf_zone_with_bands(leaf: &LeafStep, bands: Option<&MethodBands>) -> Zone {
    if let Some(zone) = fixed_zone(leaf) {
        return zone;
    }
    let (Some(bands), Some(pace)) = (bands, leaf.pace.as_ref()) else {
        return Zone::E;
    };
    let mid = pace.mid_sec_per_mi();
    bands
        .by_zone()
        .iter()
        .min_by(|(_, band), (_, other)| {
            (band.mid_sec_per_mi() - mid)
                .abs()
                .partial_cmp(&(other.mid_sec_per_mi() - mid).abs())
                .unwrap_or(std::cmp::Ordering::Equal)
        })
        .map(|(zone, _)| *zone)
        .unwrap_or(Zone::E)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::workout_model::{StepNode, WorkoutDoc};

    fn step(label: Option<&str>, intensity: StepIntensity, pace: Option<PaceBand>) -> LeafStep {
        LeafStep::new(label, Some(60), None, None, pace, intensity)
    }

    fn workout(doc: Option<WorkoutDoc>) -> PlanWorkout {
        PlanWorkout {
            id: 1,
            folder_id: 1,
            day: 0,
            name: "Workout".to_string(),
            description: None,
            doc,
        }
    }

    /// Mirrors `WorkoutZonesTest.kt`.
    #[test]
    fn fixed_zones_take_precedence_over_labels_and_the_hardest_zone_wins() {
        assert_eq!(
            Zone::Rest,
            leaf_zone(&step(Some("T stride"), StepIntensity::Rest, None))
        );
        assert_eq!(
            Zone::Stride,
            leaf_zone(&step(Some("T stride"), StepIntensity::Active, None))
        );
        assert_eq!(
            Zone::E,
            leaf_zone(&step(
                Some("  Injury cut 8 Mar"),
                StepIntensity::Active,
                None
            ))
        );
        assert!(!is_labelled(&step(
            Some("unknown"),
            StepIntensity::Active,
            None
        )));
        assert!(is_labelled(&step(
            Some("Race effort"),
            StepIntensity::Active,
            None
        )));
        assert_eq!(Zone::I, main_zone_of(&[Zone::E, Zone::T, Zone::I]));
    }

    #[test]
    fn labelled_pace_chooses_the_most_frequent_and_keeps_first_on_a_tie() {
        let first = PaceBand::new(400.0, 410.0);
        let second = PaceBand::new(420.0, 430.0);
        let doc = WorkoutDoc {
            steps: vec![
                StepNode::Leaf(step(Some("T"), StepIntensity::Active, Some(first))),
                StepNode::Leaf(step(Some("T"), StepIntensity::Active, Some(second))),
                StepNode::Leaf(step(Some("stride"), StepIntensity::Active, Some(second))),
            ],
        };
        let workout = workout(Some(doc));
        let mut expected = HashMap::new();
        expected.insert(Zone::T, first);
        assert_eq!(expected, labelled_paces(std::slice::from_ref(&workout)));
    }

    #[test]
    fn fully_labelled_workouts_require_readable_measured_steps() {
        let easy = step(Some("easy"), StepIntensity::Active, None);
        let recovery = step(None, StepIntensity::Rest, None);
        assert!(is_fully_labelled(&[workout(Some(WorkoutDoc {
            steps: vec![
                StepNode::Leaf(easy.clone()),
                StepNode::Leaf(recovery.clone())
            ],
        }))]));
        assert!(!is_fully_labelled(&[workout(None)]));
        assert!(!is_fully_labelled(&[workout(Some(WorkoutDoc {
            steps: vec![]
        }))]));
        assert!(!is_fully_labelled(&[workout(Some(WorkoutDoc {
            steps: vec![
                StepNode::Leaf(easy.clone()),
                StepNode::Leaf(step(Some("unknown"), StepIntensity::Active, None)),
            ],
        }))]));
        assert!(!is_fully_labelled(&[workout(Some(WorkoutDoc {
            steps: vec![
                StepNode::Leaf(easy.clone()),
                StepNode::Leaf(LeafStep {
                    duration_sec: None,
                    ..easy.clone()
                }),
            ],
        }))]));
    }
}
