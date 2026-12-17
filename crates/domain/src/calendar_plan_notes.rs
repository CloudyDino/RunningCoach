//! Calendar-related plan notices shared by the desktop and browser — CalendarPlanNotes.kt.

use chrono::NaiveDate;

use crate::availability::Availability;
use crate::calendar_span::{CalendarSpan, EventSpans};
use crate::english_date_format::format_english_day_month;

/// The race-day notice for a span that covers race day.
pub fn race_day_inside(span: &CalendarSpan) -> String {
    format!(
        "Race day is inside {} ({} – {}); the race stays on race day.",
        span.note_name(),
        format_english_day_month(span.first),
        format_english_day_month(span.last)
    )
}

/// The first covering span that is UNAVAILABLE, or None when none is.
pub fn race_day_note(spans: &[CalendarSpan], race_date: NaiveDate) -> Option<String> {
    EventSpans::covering(spans, race_date)
        .into_iter()
        .find(|s| s.effective_availability() == Availability::Unavailable)
        .map(race_day_inside)
}

/// The hand-off notice naming the last day of recovery.
pub fn hand_off(last_recovery_day: NaiveDate) -> String {
    format!(
        "Your recovery runs to {}. Continue with a new plan from then.",
        format_english_day_month(last_recovery_day)
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::span_kind::SpanKind;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `CalendarPlanNotesTest.kt`.
    #[test]
    fn race_day_notes_use_the_first_unavailable_covering_span() {
        let first = d(2026, 12, 30);
        let last = d(2027, 1, 2);
        let normal = CalendarSpan::new(
            1,
            SpanKind::Sick,
            first,
            last,
            "Cold",
            None,
            Availability::Normal,
        );
        let away = CalendarSpan::new(
            2,
            SpanKind::Away,
            first,
            last,
            "",
            Some("Travel".to_string()),
            Availability::Unavailable,
        );
        let sick = CalendarSpan::new(
            3,
            SpanKind::Sick,
            first,
            last,
            "Flu",
            None,
            Availability::Unavailable,
        );
        assert_eq!(
            "Race day is inside Flu (30 Dec – 2 Jan); the race stays on race day.",
            race_day_note(&[normal.clone(), away.clone(), sick.clone()], last).unwrap()
        );
        assert!(race_day_note(std::slice::from_ref(&normal), first).is_none());
        assert!(race_day_note(std::slice::from_ref(&sick), d(2027, 1, 3)).is_none());
        assert_eq!(
            "Race day is inside your away period (30 Dec – 2 Jan); the race stays on race day.",
            race_day_inside(&away)
        );
    }

    #[test]
    fn recovery_handoff_names_the_last_day() {
        assert_eq!(
            "Your recovery runs to 29 Feb. Continue with a new plan from then.",
            hand_off(d(2028, 2, 29))
        );
    }
}
