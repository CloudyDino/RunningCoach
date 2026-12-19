//! Render the first distinct finding clauses under a move violation's tag — MoveViolationLine.kt.

use chrono::NaiveDate;

use crate::english_date_format::format_english_weekday_date;

/// Render the first distinct finding clauses under a move violation's tag (QA-22): the week it is
/// in, then the figures behind it, the first clause of each of its findings' reasons (at most two);
/// a reason that names its week stands alone, and a finding on the plan as a whole is "Across the
/// plan's weeks".
pub fn move_violation_line(monday: Option<NaiveDate>, reasons: &[String]) -> String {
    let week = monday
        .map(|m| format!("In the week of {}", format_english_weekday_date(m)))
        .unwrap_or_else(|| "Across the plan's weeks".to_string());
    // Kotlin's `substringBefore(": ")` keeps the whole string when the separator is absent.
    let mut figures: Vec<String> = Vec::new();
    for reason in reasons {
        let figure = match reason.split_once(": ") {
            Some((before, _)) => before,
            None => reason.as_str(),
        };
        if !figures.iter().any(|f| f == figure) {
            figures.push(figure.to_string());
        }
        if figures.len() >= 2 {
            break;
        }
    }
    let figures = figures.join("; ");
    if figures.is_empty() {
        week
    } else if figures.starts_with("Week of") {
        figures
    } else {
        format!("{}: {}", week, first_char_lowercase(&figures))
    }
}

/// Kotlin's `String.replaceFirstChar(Char::lowercase)`, keeping a multi-char lowercase (ß → ss).
fn first_char_lowercase(text: &str) -> String {
    let mut chars = text.chars();
    match chars.next() {
        Some(c) => c.to_lowercase().collect::<String>() + chars.as_str(),
        None => String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `MoveViolationLineTest.kt`.
    #[test]
    fn summarises_distinct_finding_clauses_with_the_week() {
        assert_eq!(
            "In the week of Mon 30 Nov 2026: too long; Too fast",
            move_violation_line(
                Some(d(2026, 11, 30)),
                &[
                    "Too long: explanation".to_string(),
                    "Too long: another".to_string(),
                    "Too fast: explanation".to_string(),
                    "Third".to_string(),
                ],
            )
        );
    }

    #[test]
    fn preserves_a_named_week_and_handles_no_findings() {
        assert_eq!(
            "Week of 30 Nov plans too much",
            move_violation_line(
                None,
                &["Week of 30 Nov plans too much: details".to_string()],
            )
        );
        assert_eq!("Across the plan's weeks", move_violation_line(None, &[]));
    }
}
