//! How a suggestion reads: its reason cut short, its value change, and a self-contained AI prompt.
//!
//! Mirrors Kotlin's `SuggestionText.kt`.

use runningcoach_domain::decimal_format::MISSING;
use runningcoach_domain::suggestion::Suggestion;

/// How a plan diff row shows a workout the revision removes (SPEC AC 62):
/// [`runningcoach_domain::suggestion_diff::PlanDiffLine::proposed`] is None.
pub const REMOVED_WORKOUT: &str = "(removed)";

/// `s`'s reason cut to its first sentence, without the full stop.
pub fn short_reason(s: &Suggestion) -> String {
    let head = s
        .reason
        .split_once(". ")
        .map_or(s.reason.as_str(), |(head, _)| head);
    head.strip_suffix('.').unwrap_or(head).to_string()
}

/// `s`'s value change as `current → proposed`; a missing side reads as a dash.
pub fn value_change(s: &Suggestion) -> String {
    format!(
        "{} → {}",
        s.current_value.as_deref().unwrap_or(MISSING),
        s.proposed_value.as_deref().unwrap_or(MISSING)
    )
}

/// A self-contained prompt for any AI assistant: the rule, its reason, and the workout before and
/// after or the plan rows it changes.
pub fn ai_prompt(s: &Suggestion) -> String {
    let mut out = String::new();
    out.push_str(
        "Explain this running-plan suggestion in plain words and say whether you agree.\n",
    );
    out.push_str(&format!("Rule: {}\n", s.rule_id));
    out.push_str(&format!("Reason: {}\n", s.reason));
    out.push_str(&format!("Source: {}\n", s.citation));
    if let Some(date) = s.target_date {
        out.push_str(&format!("Workout date: {date}\n"));
    }
    if let Some(before) = &s.before {
        out.push_str(&format!("Workout now:\n{}\n{}\n", before.name, before.text));
    }
    if let Some(after) = &s.after {
        out.push_str(&format!(
            "Proposed workout:\n{}\n{}\n",
            after.name, after.text
        ));
    }
    if s.current_value.is_some() || s.proposed_value.is_some() {
        out.push_str(&format!("Change: {}\n", value_change(s)));
    }
    for line in &s.plan_diff {
        out.push_str(&format!(
            "{}: {} → {}\n",
            line.label,
            line.now,
            line.proposed.as_deref().unwrap_or(REMOVED_WORKOUT)
        ));
    }
    for note in &s.notes {
        out.push_str(note);
        out.push('\n');
    }
    out.trim().to_string()
}

#[cfg(test)]
mod tests {
    use chrono::NaiveDate;
    use runningcoach_domain::suggestion::Suggestion;
    use runningcoach_domain::suggestion_diff::WorkoutSnapshot;

    use super::*;
    use crate::synthetic_suggestion::synthetic_suggestion;

    // Mirrors SuggestionTextTest's local `suggestion(before, after, current, proposed)`, which is
    // `syntheticSuggestion` with those four set; Kotlin's named defaults become the explicit
    // arguments of the ported helper.
    fn suggestion(
        before: Option<WorkoutSnapshot>,
        after: Option<WorkoutSnapshot>,
        current: Option<&str>,
        proposed: Option<&str>,
    ) -> Suggestion {
        synthetic_suggestion(
            "R4",
            "fp",
            "Too much threshold this week. Cut a rep.",
            "Synthetic citation",
            Some(12),
            Some(NaiveDate::from_ymd_opt(2027, 3, 4).expect("a valid date")),
            true,
            before,
            after,
            current,
            proposed,
            None,
            None,
        )
    }

    // Mirrors SuggestionTextTest.`a value change shows a dash for a missing side and the AI prompt
    // carries the rule, workouts and change`. Kotlin's `assertTrue("Rule: R4" in prompt)` becomes
    // `contains`.
    #[test]
    fn a_value_change_shows_a_dash_for_a_missing_side_and_the_ai_prompt_carries_the_rule_workouts_and_change(
    ) {
        assert_eq!(
            value_change(&suggestion(None, None, None, Some("36"))),
            "– → 36"
        );
        let prompt = ai_prompt(&suggestion(
            None,
            Some(WorkoutSnapshot::new("Easy", None, "- 5mi")),
            None,
            Some("36"),
        ));
        assert!(prompt.contains("Rule: R4"));
        assert!(prompt.contains("Workout date: 2027-03-04"));
        assert!(prompt.contains("Proposed workout:\nEasy\n- 5mi"));
        assert!(prompt.contains("Change: – → 36"));
    }
}
