//! Rule 1's week cards among a list of suggestions, and the workouts they change.
//!
//! Mirrors `WeekCards.kt` (test-only, as in the Kotlin: the file lives in the test source set). Its
//! extension functions become free functions taking the list (or the edit) as their first argument.

use crate::rule_ids::RuleIds;
use crate::suggestion::Suggestion;
use crate::week_edit::WeekEdit;
use crate::workout_model::{LeafStep, WorkoutDoc};

/// Rule 1's week cards among `suggestions` (DOMAIN "§6 rule 1"): one per over-limit week, titled by
/// it, as the Kotlin `weekCards`.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn week_cards(suggestions: &[Suggestion]) -> Vec<Suggestion> {
    suggestions
        .iter()
        .filter(|s| {
            s.rule_id == RuleIds::rule(1)
                && s.title
                    .as_ref()
                    .is_some_and(|title| title.starts_with("Week of "))
        })
        .cloned()
        .collect()
}

/// Every workout rule 1's week cards among `suggestions` change, card by card, as the Kotlin
/// `weekEdits`.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn week_edits(suggestions: &[Suggestion]) -> Vec<WeekEdit> {
    week_cards(suggestions)
        .iter()
        .flat_map(|card| card.week_edits.clone())
        .collect()
}

/// The ids of the workouts rule 1's week cards among `suggestions` change, as the Kotlin
/// `weekEditIds`.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn week_edit_ids(suggestions: &[Suggestion]) -> Vec<i64> {
    week_edits(suggestions)
        .iter()
        .map(|edit| edit.workout_id)
        .collect()
}

/// The edited workout's steps in execution order, as the Kotlin `WeekEdit.afterLeaves`.
pub fn week_edit_after_leaves(edit: &WeekEdit) -> Vec<LeafStep> {
    let steps = edit.after.steps.as_ref().expect("an edit states its steps");
    WorkoutDoc {
        steps: steps.clone(),
    }
    .leaves()
}
