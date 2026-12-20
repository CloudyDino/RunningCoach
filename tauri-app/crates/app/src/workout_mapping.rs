//! Maps server-parsed workout steps, retaining unread pace units for verification — WorkoutMapping.kt.

use std::sync::LazyLock;

use regex::Regex;
use runningcoach_data::dtos::{PaceTargetDto, StepDto, WorkoutDocDto, WorkoutDto};
use runningcoach_domain::constants::{METERS_PER_KM, METERS_PER_MILE};
use runningcoach_domain::num::kotlin_round;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::workout_model::{
    DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, WorkoutDoc,
};

use crate::MappingError;

/// A distance close to a whole 100 m is treated as kilometres; other distances as miles.
const KM_GRID_M: f64 = 100.0;
const KM_GRID_TOLERANCE_M: f64 = 0.5;
const METERS_PER_YARD: f64 = 0.9144;

/// A single pace read back as a calendar workout widens into a band this far either side of it.
pub(crate) const SINGLE_PACE_SPREAD: f64 = 0.01;

/// `secs?/<count><unit>`, case-insensitive: the pace targets a read-back may name a distance in.
static PACE_UNITS: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^secs?/(\d+(?:\.\d+)?)?\s*(km|mi|m|y|yd)$").expect("a valid pattern")
});

/// A folder workout; [`WorkoutDto::folder_id`] is always set on workouts listed by folder, and a
/// workout without one is the Kotlin `requireNotNull` throwing.
pub(crate) fn workout(dto: &WorkoutDto) -> Result<PlanWorkout, MappingError> {
    let folder_id = dto.folder_id.ok_or(MappingError::MissingFolderId(dto.id))?;
    Ok(PlanWorkout {
        id: dto.id,
        folder_id,
        day: dto.day.unwrap_or(0),
        name: dto.name.clone().unwrap_or_default(),
        description: dto.description.clone(),
        doc: doc(dto.workout_doc.as_ref(), false),
    })
}

/// The server-parsed steps of a workout; the doc's own `distance` total is not mapped, volume comes
/// from the steps.
pub(crate) fn doc(dto: Option<&WorkoutDocDto>, single_paces: bool) -> Option<WorkoutDoc> {
    dto.map(|dto| WorkoutDoc {
        steps: dto
            .steps
            .iter()
            .map(|step| node(step, single_paces))
            .collect(),
    })
}

fn node(step: &StepDto, single_paces: bool) -> StepNode {
    match step.reps {
        Some(reps) => {
            let steps = step
                .steps
                .as_ref()
                .map(|steps| steps.iter().map(|s| leaf(s, single_paces)).collect())
                .unwrap_or_default();
            StepNode::Repeat(RepeatBlock { reps, steps })
        }
        None => StepNode::Leaf(leaf(step, single_paces)),
    }
}

/// A paced read-back may have both amounts with no indication of which was written.
fn leaf(step: &StepDto, single_paces: bool) -> LeafStep {
    let pace = pace(step, single_paces);
    let target = step.pace.as_ref();
    // A target is "set" when it carries a range end, or (for a calendar workout) a single value.
    let set = target.is_some_and(|t| {
        t.start.is_some() || t.end.is_some() || (single_paces && t.value.is_some())
    });
    let distance_unit = step
        .distance
        .filter(|_| step.duration.is_none())
        .map(distance_unit_for);
    let intensity = step_intensity(step.intensity.as_deref());
    let unread_pace_units = target
        .filter(|_| pace.is_none() && set)
        .map(|t| t.units.clone().unwrap_or_else(|| "(none)".to_string()));
    let stated_pace = single_value(target).filter(|_| single_paces && pace.is_some());
    LeafStep {
        label: step.text.clone(),
        duration_sec: step.duration.map(|d| kotlin_round(d) as i32),
        distance_m: step.distance,
        distance_unit,
        pace,
        intensity,
        unread_pace_units,
        stated_pace,
    }
}

/// `StepIntensity.entries.firstOrNull { it.wire == step.intensity } ?: StepIntensity.ACTIVE`, without
/// restating the wire strings: each variant answers its own [`StepIntensity::wire`].
fn step_intensity(wire: Option<&str>) -> StepIntensity {
    [
        StepIntensity::Warmup,
        StepIntensity::Active,
        StepIntensity::Interval,
        StepIntensity::Rest,
        StepIntensity::Cooldown,
    ]
    .into_iter()
    .find(|it| Some(it.wire()) == wire)
    .unwrap_or(StepIntensity::Active)
}

/// A distance close to a whole 100 m is treated as kilometres; other distances as miles.
fn distance_unit_for(distance_m: f64) -> DistanceUnit {
    let off_grid = (distance_m - kotlin_round(distance_m / KM_GRID_M) * KM_GRID_M).abs();
    if off_grid <= KM_GRID_TOLERANCE_M {
        DistanceUnit::KM
    } else {
        DistanceUnit::MI
    }
}

fn pace(step: &StepDto, single_paces: bool) -> Option<PaceBand> {
    let target = step.pace.as_ref()?;
    let per_mile = seconds_per_mile_factor(target.units.as_deref()?)?;
    let mut bounds = Vec::new();
    if let Some(start) = target.start {
        bounds.push(start * per_mile);
    }
    if let Some(end) = target.end {
        bounds.push(end * per_mile);
    }
    let single = single_value(Some(target)).filter(|_| single_paces);
    if !bounds.is_empty() {
        let fast = bounds.iter().cloned().fold(f64::INFINITY, f64::min);
        let slow = bounds.iter().cloned().fold(f64::NEG_INFINITY, f64::max);
        Some(PaceBand::new(fast, slow))
    } else {
        single.map(|single| {
            PaceBand::new(
                single * (1.0 - SINGLE_PACE_SPREAD),
                single * (1.0 + SINGLE_PACE_SPREAD),
            )
        })
    }
}

/// The one pace in sec/mi a target states when it carries a single `value` and no range end.
fn single_value(target: Option<&PaceTargetDto>) -> Option<f64> {
    let target = target?;
    if target.start.is_some() || target.end.is_some() {
        return None;
    }
    let per_mile = seconds_per_mile_factor(target.units.as_deref()?)?;
    target.value.map(|v| v * per_mile)
}

/// What a pace in `units` is multiplied by to give seconds per mile: `secs/km` × 1.609,
/// `secs/500m` × 3.219; null for units that name no distance this reads (a percentage of threshold,
/// say), whose target is then reported unread.
pub(crate) fn seconds_per_mile_factor(units: &str) -> Option<f64> {
    let caps = PACE_UNITS.captures(units.trim())?;
    // An absent count group reads as Kotlin's empty `groupValues[1]`, which `ifEmpty` turns into 1.
    let count_text = caps.get(1).map_or("", |m| m.as_str());
    let count = if count_text.is_empty() {
        1.0
    } else {
        count_text.parse().ok()?
    };
    let unit = caps.get(2)?.as_str().to_ascii_lowercase();
    let metres_per_unit = match unit.as_str() {
        "km" => METERS_PER_KM,
        "mi" => METERS_PER_MILE,
        "m" => 1.0,
        "y" | "yd" => METERS_PER_YARD,
        _ => return None,
    };
    let metres = count * metres_per_unit;
    if metres > 0.0 {
        Some(METERS_PER_MILE / metres)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors `WorkoutMappingTest.kt`.
    #[test]
    fn readback_retains_unitless_and_unread_pace_information() {
        let dto = WorkoutDto {
            id: 7,
            folder_id: Some(2),
            day: None,
            name: None,
            description: None,
            r#type: None,
            workout_doc: Some(WorkoutDocDto {
                distance: None,
                duration: None,
                steps: vec![
                    StepDto {
                        text: None,
                        distance: Some(5000.0),
                        duration: Some(1800.0),
                        reps: None,
                        steps: None,
                        intensity: None,
                        pace: Some(PaceTargetDto {
                            start: Some(90.0),
                            end: Some(100.0),
                            units: Some("percent".to_string()),
                            value: None,
                        }),
                    },
                    StepDto {
                        text: None,
                        distance: None,
                        duration: None,
                        reps: Some(2),
                        steps: Some(vec![StepDto {
                            text: None,
                            distance: Some(1000.0),
                            duration: None,
                            reps: None,
                            steps: None,
                            intensity: None,
                            pace: Some(PaceTargetDto {
                                start: Some(300.0),
                                end: Some(320.0),
                                units: Some("secs/km".to_string()),
                                value: None,
                            }),
                        }]),
                        intensity: None,
                        pace: None,
                    },
                ],
            }),
        };
        let workout = workout(&dto).unwrap();
        let doc = workout.doc.as_ref().unwrap();
        let first = match &doc.steps[0] {
            StepNode::Leaf(leaf) => leaf,
            _ => panic!("a leaf step"),
        };
        assert_eq!(first.distance_unit, None);
        assert_eq!(first.pace, None);
        assert_eq!(first.unread_pace_units.as_deref(), Some("percent"));
        let repeated = match &doc.steps[1] {
            StepNode::Repeat(block) => block,
            _ => panic!("a repeat block"),
        };
        let repeated = repeated.steps.first().expect("a single step");
        assert_eq!(repeated.distance_unit, Some(DistanceUnit::KM));
        let pace = repeated.pace.as_ref().unwrap();
        assert!(
            (pace.fast_sec_per_mi - 300.0 * METERS_PER_MILE / 1000.0).abs() < 1e-9,
            "{}",
            pace.fast_sec_per_mi
        );
        assert_eq!(workout.day, 0);
        assert_eq!(workout.name, "");
    }

    /// Mirrors `WorkoutMappingTest.kt`.
    #[test]
    fn unknown_pace_units_and_missing_folder_are_not_silently_accepted() {
        assert_eq!(seconds_per_mile_factor("percent"), None);
        assert_eq!(seconds_per_mile_factor("secs/0m"), None);
        let dto = WorkoutDto {
            id: 7,
            folder_id: None,
            day: None,
            name: None,
            description: None,
            r#type: None,
            workout_doc: None,
        };
        assert!(workout(&dto).is_err());
    }
}
