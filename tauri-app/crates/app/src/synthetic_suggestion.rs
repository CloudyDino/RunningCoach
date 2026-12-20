//! A synthetic [`Suggestion`] for tests that only read it (test-only, as in the Kotlin: the
//! `syntheticSuggestion` helper lives in the test source set, `com.runningcoach.testing`).
//!
//! Mirrors Kotlin's `SyntheticSuggestion.kt`. Its named-default parameters become explicit
//! arguments, in the Kotlin file's own order; a test sets the few it reads and passes the rest as
//! the defaults documented per parameter.

use chrono::NaiveDate;
use runningcoach_domain::suggestion::Suggestion;
use runningcoach_domain::suggestion_action::SuggestionAction;
use runningcoach_domain::suggestion_diff::WorkoutSnapshot;

/// A synthetic suggestion for tests that only read it: rule `rule_id`, workout `target_workout_id`
/// on `target_date`, and whatever else a test sets; every other field empty.
///
/// The Kotlin defaults: `rule_id = "R4"`, `fingerprint = "fp"`,
/// `reason = "Synthetic reason. More."`, `citation = "Synthetic citation"`,
/// `target_workout_id = 12`, `target_date = 2027-03-04`, `writable = true`, `before = null`,
/// `after = null`, `current_value = null`, `proposed_value = null`, `action = null`,
/// `advisory_reason = null`.
#[allow(clippy::too_many_arguments)]
pub(crate) fn synthetic_suggestion(
    rule_id: &str,
    fingerprint: &str,
    reason: &str,
    citation: &str,
    target_workout_id: Option<i64>,
    target_date: Option<NaiveDate>,
    writable: bool,
    before: Option<WorkoutSnapshot>,
    after: Option<WorkoutSnapshot>,
    current_value: Option<&str>,
    proposed_value: Option<&str>,
    action: Option<SuggestionAction>,
    advisory_reason: Option<&str>,
) -> Suggestion {
    let mut s = Suggestion::new(
        rule_id,
        reason,
        citation,
        target_workout_id,
        target_date,
        // `groupId = null` in the Kotlin helper.
        None,
        writable,
        before,
        after,
        current_value,
        proposed_value,
        fingerprint,
    );
    s.action = action;
    s.advisory_reason = advisory_reason.map(str::to_string);
    s
}
