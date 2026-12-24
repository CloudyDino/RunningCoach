//! An injury the athlete reported, or a calendar span of one — InjuryReport.kt.

use chrono::NaiveDate;

use crate::calendar_span::CalendarSpan;

/// Wellness `injury` at or above this, on intervals.icu's 1–4 scale, counts as a niggle worth
/// reporting.
pub const INJURY_NIGGLE_THRESHOLD: f64 = 2.0;

/// An injury the athlete reported in the app, or a SICK or INJURED span of their calendar when
/// `from_calendar`; it stays active until `resolved_on` is set (AC 68).
#[derive(Debug, Clone, PartialEq)]
pub struct InjuryReport {
    pub start_date: NaiveDate,
    pub note: String,
    pub resolved_on: Option<NaiveDate>,
    pub from_calendar: bool,
    /// The source calendar event when this report was derived from a span.
    pub calendar_event_id: Option<i64>,
}

impl InjuryReport {
    /// A new local report; `from_calendar` and `calendar_event_id` default to false and None.
    pub fn new(start_date: NaiveDate, note: &str, resolved_on: Option<NaiveDate>) -> InjuryReport {
        InjuryReport {
            start_date,
            note: note.to_string(),
            resolved_on,
            from_calendar: false,
            calendar_event_id: None,
        }
    }

    /// Whether the report is still active: no resolution date.
    pub fn active(&self) -> bool {
        self.resolved_on.is_none()
    }
}

/// Merges tagged calendar reports over local reports with the same start date.
pub fn merge_injury_reports(
    local: &[InjuryReport],
    calendar: &[InjuryReport],
) -> Vec<InjuryReport> {
    let mut out: Vec<InjuryReport> = local
        .iter()
        .filter(|report| !calendar.iter().any(|it| it.start_date == report.start_date))
        .cloned()
        .collect();
    out.extend(calendar.iter().cloned());
    out
}

/// Tagged injury events are shared reports; their marker, not availability or event end, determines
/// resolution.
pub fn calendar_injury_reports(spans: &[CalendarSpan]) -> Vec<InjuryReport> {
    spans
        .iter()
        .filter(|it| it.injury_report_event())
        .map(|it| InjuryReport {
            start_date: it.first,
            note: it.name.clone(),
            resolved_on: it.injury_resolved_on(),
            from_calendar: true,
            calendar_event_id: Some(it.event_id),
        })
        .collect()
}

/// A plan workout the athlete has completed on `date`.
#[derive(Debug, Clone, PartialEq)]
pub struct CompletedWorkout {
    pub workout_id: i64,
    pub date: NaiveDate,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::availability::Availability;
    use crate::calendar_span::{CalendarSpan, InjuryCalendarReport};
    use crate::span_kind::SpanKind;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    #[test]
    fn calendar_reports_win_the_same_start_date_and_local_ones_survive() {
        let local_a = InjuryReport::new(d(2027, 3, 1), "calf", None);
        let local_b = InjuryReport::new(d(2027, 3, 8), "knee", None);
        let calendar = InjuryReport {
            start_date: d(2027, 3, 1),
            note: "Knee".to_string(),
            resolved_on: None,
            from_calendar: true,
            calendar_event_id: Some(5),
        };
        let merged = merge_injury_reports(&[local_a, local_b], &[calendar]);
        assert_eq!(2, merged.len());
        // The local report on the calendar's start date loses; the others keep their order, the
        // calendar reports coming last.
        assert_eq!(d(2027, 3, 8), merged[0].start_date);
        assert!(!merged[0].from_calendar);
        assert_eq!(d(2027, 3, 1), merged[1].start_date);
        assert!(merged[1].from_calendar);
    }

    #[test]
    fn tagged_spans_become_reports_and_plain_spans_do_not() {
        let plain = CalendarSpan::new(
            1,
            SpanKind::Sick,
            d(2027, 3, 1),
            d(2027, 3, 2),
            "Flu",
            None,
            Availability::Unavailable,
        );
        let tagged = CalendarSpan {
            external_id: Some(InjuryCalendarReport::active_id(
                "00000000-0000-0000-0000-000000000009",
            )),
            ..plain.clone()
        };
        let reports = calendar_injury_reports(&[plain, tagged]);
        assert_eq!(1, reports.len());
        assert!(reports[0].from_calendar);
        assert_eq!(Some(1), reports[0].calendar_event_id);
        assert!(reports[0].active());
    }
}
