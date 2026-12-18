//! The workout-editing helpers of RulesEngine.kt — the workout text a suggestion or an Away card shows
//! and the text Accept writes.
//!
//! The rest of RulesEngine.kt (`analyse`, `suggestion`, `droppedDeviations`, `shownPanes`,
//! `withoutWeekCovered`, `displayOrder`) is pending; see `docs/MIGRATION.md`. AwayRule needs [`snapshot`]
//! and [`edited_plan_workout`], so this helper cluster is ported first and the engine proper follows.

use crate::classified_workout::ClassifiedWorkout;
use crate::plan_workout::PlanWorkout;
use crate::suggestion_diff::{WorkoutSnapshot, INCOMPLETE_STEP};
use crate::training_method::TrainingMethod;
use crate::workout_classifier;
use crate::workout_encoder::{self, EncodeError};
use crate::workout_model::{DistanceUnit, LeafStep, StepNode, WorkoutDoc};
use crate::{title_deriver, workout_text_editor};

/// A workout edit as [`edited_workout`] builds it: its `name`, the `text` a card shows, the workout's own
/// description edited line by line (`preview`, None without one), and the text Accept writes (`written`),
/// None when the edit cannot be written and so is advisory.
#[derive(Debug, Clone, PartialEq)]
pub struct EditedWorkout {
    pub name: String,
    pub text: String,
    pub preview: Option<String>,
    pub written: Option<String>,
}

/// `workout` as read, the `before` of a suggestion on it: its own description, which an edit rewrites, or
/// its encoded steps when it has steps but no description.
pub fn snapshot(workout: &PlanWorkout) -> WorkoutSnapshot {
    let description = workout.description.as_deref();
    let text = if description.is_some_and(|d| !d.trim().is_empty()) {
        description.unwrap_or_default().to_string()
    } else if let Some(doc) = workout.doc.as_ref() {
        if workout_classifier::is_fully_encodable(Some(doc)) {
            workout_encoder::encode(&doc.steps, DistanceUnit::MI)
                .expect("a fully encodable doc encodes")
        } else {
            description.unwrap_or_default().to_string()
        }
    } else {
        description.unwrap_or_default().to_string()
    };
    let steps = workout.doc.as_ref().map(|doc| doc.steps.clone());
    WorkoutSnapshot::new(&workout.name, steps, &text)
}

/// `target` edited to `after_steps` as Accept writes it. The read-back steps carry no unit, so the proposed
/// workout is the workout's own description edited line by line, each line keeping its unit, and unchanged
/// lines and steps the encoder cannot write copied as they are ([`EditedWorkout::preview`], SPEC AC 119); a
/// workout with steps but no description has no text to keep. Accept writes the edit, so both the workout
/// read and the proposed steps must encode ([`EditedWorkout::written`], AC 62, 63); any other edit is
/// advisory (AC 8), and the incomplete-step marker of [`steps_text`] is only ever previewed, never written
/// (AC 10). The workout keeps its own name (an external builder's title included) unless the edit changes
/// its title. A title states a distance in the plan's `unit` (QA-6), and the steps an edit inserts write
/// their paces per it where no line beside them says otherwise.
pub fn edited_workout(
    target: &ClassifiedWorkout,
    after_steps: &[StepNode],
    method: &TrainingMethod,
    unit: DistanceUnit,
) -> EditedWorkout {
    let read_back = target.workout.doc.as_ref().map(|doc| &doc.steps);
    let description = target.workout.description.as_deref();
    let preview = match (read_back, description) {
        (Some(steps), Some(d)) if !d.trim().is_empty() => {
            workout_text_editor::edit_in_unit(d, steps, after_steps, unit)
        }
        _ => None,
    };
    let after_doc = WorkoutDoc {
        steps: after_steps.to_vec(),
    };
    let written = preview.clone().filter(|_| {
        target.fully_encodable && workout_classifier::is_fully_encodable(Some(&after_doc))
    });
    let derived = title_deriver::derive(&after_doc, None, method.title_style(), unit)
        .expect("a finite distance to format");
    let read_back_title = read_back.map(|steps| {
        title_deriver::derive(
            &WorkoutDoc {
                steps: steps.to_vec(),
            },
            None,
            method.title_style(),
            unit,
        )
        .expect("a finite distance to format")
    });
    let name = if read_back_title.as_ref() == Some(&derived) {
        target.workout.name.clone()
    } else {
        derived
    };
    // A description that cannot be edited still gets a preview of the proposed steps; it is never written.
    let text = preview
        .clone()
        .unwrap_or_else(|| steps_text(after_steps, unit, workout_encoder::amount));
    EditedWorkout {
        name,
        text,
        preview,
        written,
    }
}

/// `target`'s workout edited to `after_steps` ([`edited_workout`]): named and described as the edit is
/// shown, with `after_steps` as its steps; and the text Accept writes for it, None when the edit can only
/// be previewed.
pub fn edited_plan_workout(
    target: &ClassifiedWorkout,
    after_steps: &[StepNode],
    method: &TrainingMethod,
    unit: DistanceUnit,
) -> (PlanWorkout, Option<String>) {
    let edit = edited_workout(target, after_steps, method, unit);
    (
        PlanWorkout {
            name: edit.name,
            description: Some(edit.text),
            doc: Some(WorkoutDoc {
                steps: after_steps.to_vec(),
            }),
            ..target.workout.clone()
        },
        edit.written,
    )
}

/// An edited `workout` as Accept writes it: with its `written` text; None without one, as the preview text
/// is never written (SPEC AC 62, 63), which leaves what changes it advisory only.
pub fn written_workout(workout: &PlanWorkout, written: Option<&str>) -> Option<PlanWorkout> {
    written.map(|w| PlanWorkout {
        description: Some(w.to_string()),
        ..workout.clone()
    })
}

/// `steps` as workout text, laid out as [`workout_encoder::encode`] does with each step's `amount` and
/// paces per `pace_unit`, marking each step it cannot write.
fn steps_text(
    steps: &[StepNode],
    pace_unit: DistanceUnit,
    amount: fn(&LeafStep) -> Result<String, EncodeError>,
) -> String {
    steps
        .iter()
        .map(|node| match node {
            StepNode::Leaf(leaf) => leaf_text(leaf, amount, pace_unit),
            StepNode::Repeat(block) => {
                let mut lines = vec![format!("{}x", block.reps)];
                lines.extend(
                    block
                        .steps
                        .iter()
                        .map(|leaf| leaf_text(leaf, amount, pace_unit)),
                );
                lines.join("\n")
            }
        })
        .collect::<Vec<String>>()
        .join("\n\n")
}

fn leaf_text(
    leaf: &LeafStep,
    amount: fn(&LeafStep) -> Result<String, EncodeError>,
    pace_unit: DistanceUnit,
) -> String {
    if workout_classifier::is_fully_encodable(Some(&WorkoutDoc {
        steps: vec![StepNode::Leaf(leaf.clone())],
    })) {
        let written = amount(leaf).expect("a fully encodable leaf has an amount");
        workout_encoder::encode_leaf_with_amount(leaf, &written, pace_unit)
            .expect("a fully encodable leaf encodes")
    } else {
        format!(
            "- {} {}",
            leaf.label.as_deref().unwrap_or(""),
            INCOMPLETE_STEP
        )
    }
}
