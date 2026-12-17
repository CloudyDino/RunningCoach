//! A SICK, INJURED or HOLIDAY event's covered days, or a preferences away period's, `first` through
//! `last` inclusive; `note` is its description. `availability`, `cap_sec` and `can_train_sports` are its
//! training availability (SPEC D12) — CalendarSpan.kt, with its `EventSpans` and `InjuryCalendarReport`
//! objects.

use chrono::{Duration, NaiveDate};

use crate::availability::Availability;
use crate::availability_rules;
use crate::calendar_event::CalendarEvent;
use crate::span_kind::SpanKind;

/// A SICK, INJURED or HOLIDAY event's covered days, or a preferences away period's, `first` through
/// `last` inclusive.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarSpan {
    pub event_id: i64,
    pub kind: SpanKind,
    pub first: NaiveDate,
    pub last: NaiveDate,
    pub name: String,
    pub note: Option<String>,
    /// Defaults to UNAVAILABLE.
    pub availability: Availability,
    pub cap_sec: Option<i32>,
    pub can_train_sports: Option<Vec<String>>,
    pub external_id: Option<String>,
}

/// How notes name an away period, which has no event name.
const AWAY_NOTE_NAME: &str = "your away period";

impl CalendarSpan {
    /// A new span; `cap_sec`, `can_train_sports` and `external_id` default to None. Set them with
    /// struct update, as the Kotlin named arguments do.
    pub fn new(
        event_id: i64,
        kind: SpanKind,
        first: NaiveDate,
        last: NaiveDate,
        name: &str,
        note: Option<String>,
        availability: Availability,
    ) -> CalendarSpan {
        CalendarSpan {
            event_id,
            kind,
            first,
            last,
            name: name.to_string(),
            note,
            availability,
            cap_sec: None,
            can_train_sports: None,
            external_id: None,
        }
    }

    /// `availability` as it applies to running (AC 12).
    pub fn effective_availability(&self) -> Availability {
        availability_rules::effective(self.availability, self.can_train_sports.as_deref())
    }

    /// Whether the span is an illness that stops training: SICK or INJURED and UNAVAILABLE (AC 17, 18).
    pub fn stops_training(&self) -> bool {
        self.kind.illness() && self.effective_availability() == Availability::Unavailable
    }

    /// Whether the span restricts training on its days: LIMITED or UNAVAILABLE (AC 15, 16, 19).
    pub fn restricts(&self) -> bool {
        self.effective_availability() != Availability::Normal
    }

    /// How the calendar names the span after its category: the event's name, or an away period's note,
    /// as it has no name.
    pub fn label_name(&self) -> Option<String> {
        if self.kind == SpanKind::Away {
            self.note.clone()
        } else {
            Some(self.name.clone())
        }
    }

    /// Whether planned workouts on the span's days show dimmed: an illness span that restricts training,
    /// LIMITED or UNAVAILABLE (SPEC AC 20). A NORMAL illness span, a holiday and an away period dim
    /// nothing.
    pub fn dims_planned_work(&self) -> bool {
        self.kind.illness() && self.restricts()
    }

    /// How notes name the span: an away period has no event name.
    pub fn note_name(&self) -> String {
        if self.kind == SpanKind::Away {
            AWAY_NOTE_NAME.to_string()
        } else {
            self.name.clone()
        }
    }

    /// Whether this is an unresolved report created by RunningCoach.
    pub fn active_injury_report(&self) -> bool {
        InjuryCalendarReport::is_active(self.external_id.as_deref())
    }

    /// Whether this is any RunningCoach injury report, resolved or not.
    pub fn injury_report_event(&self) -> bool {
        InjuryCalendarReport::is_report(self.external_id.as_deref())
    }

    /// The shared resolution date; old resolved markers used the event's last day as an approximation.
    pub fn injury_resolved_on(&self) -> Option<NaiveDate> {
        InjuryCalendarReport::resolved_on(self.external_id.as_deref()).or_else(|| {
            if self.injury_report_event() && !self.active_injury_report() {
                Some(self.last)
            } else {
                None
            }
        })
    }

    /// Whether `date` is one of the covered days.
    pub fn covers(&self, date: NaiveDate) -> bool {
        self.first <= date && date <= self.last
    }

    /// The covered days from `from` through `to`, in order; empty when the span lies outside them.
    pub fn days(&self, from: NaiveDate, to: NaiveDate) -> Vec<NaiveDate> {
        let last = self.last.min(to);
        let mut out = Vec::new();
        let mut date = self.first.max(from);
        while date <= last {
            out.push(date);
            date += Duration::days(1);
        }
        out
    }
}

/// Covered ranges of multi-day calendar events.
pub struct EventSpans;

/// How far before a window's start events are read, so a long span that began earlier is still seen
/// (AC 148).
pub const READ_LOOKBACK_DAYS: i64 = 365;

/// Which of several spans on one day comes first: INJURED, then SICK, then HOLIDAY, then AWAY, then the
/// latest to start.
const KIND_ORDER: [SpanKind; 4] = [
    SpanKind::Injured,
    SpanKind::Sick,
    SpanKind::Holiday,
    SpanKind::Away,
];

fn kind_order_index(kind: SpanKind) -> i32 {
    KIND_ORDER
        .iter()
        .position(|&k| k == kind)
        .unwrap_or(0) as i32
}

impl EventSpans {
    /// The `spans` covering `date`, INJURED first, then SICK, then HOLIDAY, then AWAY, each kind latest
    /// start first. Borrows from `spans`, as Kotlin's filtered list holds the same objects.
    pub fn covering(spans: &[CalendarSpan], date: NaiveDate) -> Vec<&CalendarSpan> {
        let mut covering: Vec<&CalendarSpan> = spans.iter().filter(|s| s.covers(date)).collect();
        covering.sort_by(|a, b| {
            kind_order_index(a.kind)
                .cmp(&kind_order_index(b.kind))
                .then_with(|| b.first.cmp(&a.first))
        });
        covering
    }

    /// One span per SICK, INJURED or HOLIDAY event, in event order, carrying the event's training
    /// availability (AC 8, 9); no event category is ever an AWAY span.
    pub fn spans(events: &[CalendarEvent]) -> Vec<CalendarSpan> {
        events
            .iter()
            .filter_map(|event| {
                let kind = SpanKind::from_category(&event.category)?;
                Some(CalendarSpan {
                    event_id: event.id,
                    kind,
                    first: event.date,
                    last: event.last_date,
                    name: event.name.clone(),
                    note: event.description.clone(),
                    availability: availability_rules::parse(event.training_availability.as_deref()),
                    cap_sec: event.max_training_time_sec,
                    can_train_sports: event.can_train_sports.clone(),
                    external_id: event.external_id.clone(),
                })
            })
            .collect()
    }
}

/// External-ID markers distinguish app-created reports from ordinary calendar spans and resolved reports.
pub struct InjuryCalendarReport;

const PREFIX: &str = "runningcoach:injury:v1:";
const ACTIVE: &str = "runningcoach:injury:v1:active:";
const RESOLVED: &str = "runningcoach:injury:v1:resolved:";

/// Reports older than ten years are outside the shared report-history window.
pub const MAX_REPORT_AGE_DAYS: i64 = 3650;

impl InjuryCalendarReport {
    /// The external id of an unresolved report for `id`.
    pub fn active_id(id: &str) -> String {
        format!("{ACTIVE}{id}")
    }

    /// The external id of a resolved report for `id`, resolved on `resolved_on`; None when `id` is not
    /// an active report.
    pub fn resolved_id(id: Option<&str>, resolved_on: NaiveDate) -> Option<String> {
        let id = id?;
        let suffix = id.strip_prefix(ACTIVE)?;
        Some(format!("{RESOLVED}{resolved_on}:{suffix}"))
    }

    /// Whether `id` is an unresolved report's external id.
    pub fn is_active(id: Option<&str>) -> bool {
        id.is_some_and(|s| s.starts_with(ACTIVE))
    }

    /// Whether `id` is any report's external id, resolved or not.
    pub fn is_report(id: Option<&str>) -> bool {
        id.is_some_and(|s| s.starts_with(PREFIX))
    }

    /// The date a resolved report's external id names, or None when `id` is not one or its date does
    /// not parse.
    pub fn resolved_on(id: Option<&str>) -> Option<NaiveDate> {
        let value = id?.strip_prefix(RESOLVED)?;
        let date = value.split(':').next().unwrap_or("");
        NaiveDate::parse_from_str(date, "%Y-%m-%d").ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `CalendarSpanTest.kt`.
    #[test]
    fn spans_carry_event_availability_and_sort_by_category_then_newest_start() {
        let day = d(2027, 3, 10);
        let events = vec![
            CalendarEvent {
                last_date: day,
                ..CalendarEvent::new(1, "SICK", d(2027, 3, 1), "Flu", None, None)
            },
            CalendarEvent {
                last_date: day,
                ..CalendarEvent::new(2, "INJURED", d(2027, 3, 3), "Injury", None, None)
            },
            CalendarEvent {
                training_availability: Some("LIMITED".to_string()),
                can_train_sports: Some(vec!["Ride".to_string()]),
                ..CalendarEvent::new(3, "INJURED", day, "Injury", None, None)
            },
            CalendarEvent::new(4, "WORKOUT", day, "Run", None, None),
        ];
        let spans = EventSpans::spans(&events);
        let covering = EventSpans::covering(&spans, day);
        assert_eq!(
            vec![3i64, 2, 1],
            covering.iter().map(|s| s.event_id).collect::<Vec<_>>()
        );
        assert_eq!(
            Availability::Unavailable,
            covering.first().unwrap().effective_availability()
        );
        assert_eq!(
            vec![day],
            covering
                .first()
                .unwrap()
                .days(d(2027, 3, 1), d(2027, 3, 11))
        );
    }

    #[test]
    fn injury_report_markers_round_trip() {
        let active = InjuryCalendarReport::active_id("42");
        assert!(InjuryCalendarReport::is_active(Some(&active)));
        assert!(InjuryCalendarReport::is_report(Some(&active)));
        let resolved = InjuryCalendarReport::resolved_id(Some(&active), d(2027, 3, 1)).unwrap();
        assert_eq!(
            resolved,
            "runningcoach:injury:v1:resolved:2027-03-01:42"
        );
        assert!(InjuryCalendarReport::is_report(Some(&resolved)));
        assert!(!InjuryCalendarReport::is_active(Some(&resolved)));
        assert_eq!(
            InjuryCalendarReport::resolved_on(Some(&resolved)),
            Some(d(2027, 3, 1))
        );
        // A non-active id resolves to nothing, and a bad date parses to nothing.
        assert!(InjuryCalendarReport::resolved_id(Some("other"), d(2027, 3, 1)).is_none());
        assert!(InjuryCalendarReport::resolved_on(Some("runningcoach:injury:v1:resolved:bad:x"))
            .is_none());
    }
}