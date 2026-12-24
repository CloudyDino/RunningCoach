//! A SICK, INJURED or HOLIDAY event's covered days, or a preferences away period's, `first` through
//! `last` inclusive; `note` is its description. `availability`, `cap_sec` and `can_train_sports` are its
//! training availability (SPEC D12) — CalendarSpan.kt, with its `EventSpans` and `InjuryCalendarReport`
//! objects.

use chrono::{Duration, NaiveDate};
use std::fmt;
use std::str::FromStr;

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

    /// Whether this is an unresolved SICK or INJURED report created by RunningCoach.
    pub fn active_injury_report(&self) -> bool {
        self.kind.illness()
            && self
                .external_id
                .as_deref()
                .and_then(InjuryReportMarker::parse)
                .is_some_and(|marker| marker.is_active())
    }

    /// Whether this is any RunningCoach SICK or INJURED report, resolved or not.
    pub fn injury_report_event(&self) -> bool {
        self.kind.illness()
            && self
                .external_id
                .as_deref()
                .and_then(InjuryReportMarker::parse)
                .is_some()
    }

    /// The resolution date named by this SICK or INJURED report's marker.
    pub fn injury_resolved_on(&self) -> Option<NaiveDate> {
        if !self.kind.illness() {
            return None;
        }
        self.external_id
            .as_deref()
            .and_then(InjuryReportMarker::parse)
            .and_then(|marker| marker.resolved_on())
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
    KIND_ORDER.iter().position(|&k| k == kind).unwrap_or(0) as i32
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

const INJURY_ACTIVE_PREFIX: &str = "rc:injury:v1:active:";
const INJURY_RESOLVED_PREFIX: &str = "rc:injury:v1:resolved:";
const APP_SPAN_PREFIX: &str = "rc:span:v1:";

/// A complete, canonical external-ID marker for an app-created injury report.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InjuryReportMarker {
    Active { id: String },
    Resolved { id: String, resolved_on: NaiveDate },
}

impl InjuryReportMarker {
    /// Builds an active marker when `id` is a canonical UUID.
    pub fn active(id: &str) -> Option<Self> {
        is_canonical_uuid(id).then(|| Self::Active { id: id.to_string() })
    }

    /// Builds a resolved marker when `id` is a canonical UUID.
    pub fn resolved(id: &str, resolved_on: NaiveDate) -> Option<Self> {
        is_canonical_uuid(id).then(|| Self::Resolved {
            id: id.to_string(),
            resolved_on,
        })
    }

    /// Strictly parses a complete active or resolved marker.
    pub fn parse(value: &str) -> Option<Self> {
        if let Some(id) = value.strip_prefix(INJURY_ACTIVE_PREFIX) {
            return Self::active(id);
        }
        let value = value.strip_prefix(INJURY_RESOLVED_PREFIX)?;
        let (date, id) = value.split_once(':')?;
        let resolved_on = parse_marker_date(date)?;
        Self::resolved(id, resolved_on)
    }

    /// Resolves an active marker, retaining its canonical UUID.
    pub fn resolve(&self, resolved_on: NaiveDate) -> Option<Self> {
        match self {
            Self::Active { id } => Self::resolved(id, resolved_on),
            Self::Resolved { .. } => None,
        }
    }

    /// The marker's canonical UUID.
    pub fn id(&self) -> &str {
        match self {
            Self::Active { id } | Self::Resolved { id, .. } => id,
        }
    }

    pub fn is_active(&self) -> bool {
        matches!(self, Self::Active { .. })
    }

    /// The date named by a resolved marker.
    pub fn resolved_on(&self) -> Option<NaiveDate> {
        match self {
            Self::Resolved { resolved_on, .. } => Some(*resolved_on),
            Self::Active { .. } => None,
        }
    }

    pub fn external_id(&self) -> String {
        self.to_string()
    }
}

impl fmt::Display for InjuryReportMarker {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Active { id } => write!(f, "{INJURY_ACTIVE_PREFIX}{id}"),
            Self::Resolved { id, resolved_on } => {
                write!(f, "{INJURY_RESOLVED_PREFIX}{resolved_on}:{id}")
            }
        }
    }
}

impl FromStr for InjuryReportMarker {
    type Err = CalendarMarkerParseError;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        Self::parse(value).ok_or(CalendarMarkerParseError)
    }
}

/// A complete, canonical external-ID marker for an ordinary app-created calendar span.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppSpanMarker {
    id: String,
}

/// Describes an ordinary app-created span marker.
pub type CalendarSpanMarker = AppSpanMarker;

impl AppSpanMarker {
    /// Builds an ordinary span marker when `id` is a canonical UUID.
    pub fn new(id: &str) -> Option<Self> {
        is_canonical_uuid(id).then(|| Self { id: id.to_string() })
    }

    /// Strictly parses a complete ordinary span marker.
    pub fn parse(value: &str) -> Option<Self> {
        Self::new(value.strip_prefix(APP_SPAN_PREFIX)?)
    }

    /// The marker's canonical UUID.
    pub fn id(&self) -> &str {
        &self.id
    }

    pub fn external_id(&self) -> String {
        self.to_string()
    }
}

impl fmt::Display for AppSpanMarker {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{APP_SPAN_PREFIX}{}", self.id)
    }
}

impl FromStr for AppSpanMarker {
    type Err = CalendarMarkerParseError;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        Self::parse(value).ok_or(CalendarMarkerParseError)
    }
}

/// A complete external-ID marker did not match its required grammar.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CalendarMarkerParseError;

impl fmt::Display for CalendarMarkerParseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("invalid calendar external-ID marker")
    }
}

impl std::error::Error for CalendarMarkerParseError {}

/// Compatibility helpers over the strict fresh injury-report marker codec.
pub struct InjuryCalendarReport;

/// Reports older than ten years are outside the shared report-history window.
pub const MAX_REPORT_AGE_DAYS: i64 = 3650;

impl InjuryCalendarReport {
    /// The external id of an unresolved report for `id`.
    pub fn active_id(id: &str) -> String {
        format!("{INJURY_ACTIVE_PREFIX}{id}")
    }

    /// Replaces a valid active report marker with a resolved marker.
    pub fn resolved_id(id: Option<&str>, resolved_on: NaiveDate) -> Option<String> {
        let marker = InjuryReportMarker::parse(id?)?;
        marker
            .resolve(resolved_on)
            .map(|marker| marker.external_id())
    }

    /// Whether `id` is a complete unresolved fresh report marker.
    pub fn is_active(id: Option<&str>) -> bool {
        id.and_then(InjuryReportMarker::parse)
            .is_some_and(|marker| marker.is_active())
    }

    /// Whether `id` is a complete fresh report marker, resolved or not.
    pub fn is_report(id: Option<&str>) -> bool {
        id.and_then(InjuryReportMarker::parse).is_some()
    }

    /// The date a resolved fresh report marker names.
    pub fn resolved_on(id: Option<&str>) -> Option<NaiveDate> {
        id.and_then(InjuryReportMarker::parse)
            .and_then(|marker| marker.resolved_on())
    }
}

fn is_canonical_uuid(value: &str) -> bool {
    let bytes = value.as_bytes();
    bytes.len() == 36
        && bytes.iter().enumerate().all(|(index, byte)| match index {
            8 | 13 | 18 | 23 => *byte == b'-',
            _ => byte.is_ascii_digit() || (b'a'..=b'f').contains(byte),
        })
}

fn parse_marker_date(value: &str) -> Option<NaiveDate> {
    let bytes = value.as_bytes();
    if bytes.len() != 10
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || !bytes
            .iter()
            .enumerate()
            .all(|(index, byte)| matches!(index, 4 | 7) || byte.is_ascii_digit())
    {
        return None;
    }
    let date = NaiveDate::parse_from_str(value, "%Y-%m-%d").ok()?;
    (date.to_string() == value).then_some(date)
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
        let id = "123e4567-e89b-12d3-a456-426614174000";
        let active = InjuryReportMarker::active(id).expect("a canonical UUID");
        assert_eq!(
            active.external_id(),
            "rc:injury:v1:active:123e4567-e89b-12d3-a456-426614174000"
        );
        assert_eq!(
            InjuryReportMarker::parse(&active.external_id()),
            Some(active.clone())
        );
        let resolved = active.resolve(d(2027, 3, 1)).expect("an active marker");
        assert_eq!(
            resolved.external_id(),
            "rc:injury:v1:resolved:2027-03-01:123e4567-e89b-12d3-a456-426614174000"
        );
        assert_eq!(
            InjuryReportMarker::parse(&resolved.external_id()),
            Some(resolved.clone())
        );
        assert_eq!(resolved.resolved_on(), Some(d(2027, 3, 1)));
        assert!(resolved.resolve(d(2027, 3, 2)).is_none());
    }

    #[test]
    fn injury_report_marker_parser_rejects_every_non_canonical_form() {
        let id = "123e4567-e89b-12d3-a456-426614174000";
        let invalid = [
            "rc:injury:v1:active:123e4567-e89b-12d3-a456-42661417400",
            "rc:injury:v1:active:123e4567-e89b-12d3-a456-42661417400g",
            "rc:injury:v1:active:123E4567-e89b-12d3-a456-426614174000",
            "rc:injury:v1:active:123e4567e89b12d3a456426614174000",
            "rc:injury:v1:active:123e4567-e89b-12d3-a456-426614174000:extra",
            "rc:injury:v2:active:123e4567-e89b-12d3-a456-426614174000",
            "runningcoach:injury:v1:active:123e4567-e89b-12d3-a456-426614174000",
            "rc:other:v1:active:123e4567-e89b-12d3-a456-426614174000",
            "rc:injury:v1:resolved:2027-02-29:123e4567-e89b-12d3-a456-426614174000",
            "rc:injury:v1:resolved:2027-2-01:123e4567-e89b-12d3-a456-426614174000",
            "rc:injury:v1:resolved:2027-03-01:123e4567-e89b-12d3-a456-426614174000:extra",
        ];
        for marker in invalid {
            assert_eq!(InjuryReportMarker::parse(marker), None, "{marker}");
            assert!(marker.parse::<InjuryReportMarker>().is_err(), "{marker}");
        }

        assert!(InjuryReportMarker::active(&id.to_uppercase()).is_none());
        assert!(InjuryCalendarReport::resolved_id(
            Some("runningcoach:injury:v1:active:123e4567-e89b-12d3-a456-426614174000"),
            d(2027, 3, 1),
        )
        .is_none());
    }

    #[test]
    fn ordinary_app_span_markers_round_trip_strictly() {
        let id = "123e4567-e89b-12d3-a456-426614174000";
        let marker = AppSpanMarker::new(id).expect("a canonical UUID");
        assert_eq!(
            marker.external_id(),
            "rc:span:v1:123e4567-e89b-12d3-a456-426614174000"
        );
        assert_eq!(AppSpanMarker::parse(&marker.external_id()), Some(marker));

        for invalid in [
            "rc:span:v1:123e4567-e89b-12d3-a456-426614174000:extra",
            "rc:span:v2:123e4567-e89b-12d3-a456-426614174000",
            "rc:span:v1:123E4567-e89b-12d3-a456-426614174000",
            "rc:injury:v1:active:123e4567-e89b-12d3-a456-426614174000",
        ] {
            assert_eq!(AppSpanMarker::parse(invalid), None, "{invalid}");
        }
    }

    #[test]
    fn legacy_injury_tags_are_ordinary_calendar_events() {
        let active_day = d(2027, 3, 1);
        let resolved_day = d(2027, 3, 10);
        let events = [
            CalendarEvent {
                last_date: active_day + Duration::days(2),
                training_availability: Some("LIMITED".to_string()),
                external_id: Some(
                    "runningcoach:injury:v1:active:123e4567-e89b-12d3-a456-426614174000"
                        .to_string(),
                ),
                ..CalendarEvent::new(1, "SICK", active_day, "Legacy active tag", None, None)
            },
            CalendarEvent {
                last_date: resolved_day,
                training_availability: Some("NORMAL".to_string()),
                external_id: Some(
                    "runningcoach:injury:v1:resolved:2027-03-08:123e4567-e89b-12d3-a456-426614174001"
                        .to_string(),
                ),
                ..CalendarEvent::new(
                    2,
                    "INJURED",
                    resolved_day - Duration::days(2),
                    "Legacy resolved tag",
                    None,
                    None,
                )
            },
        ];

        let spans = EventSpans::spans(&events);
        assert_eq!(2, spans.len());
        assert_eq!(active_day, spans[0].first);
        assert_eq!(active_day + Duration::days(2), spans[0].last);
        assert_eq!(Availability::Limited, spans[0].effective_availability());
        assert_eq!(resolved_day - Duration::days(2), spans[1].first);
        assert_eq!(resolved_day, spans[1].last);
        assert_eq!(Availability::Normal, spans[1].effective_availability());
        for span in spans {
            assert!(!span.active_injury_report());
            assert!(!span.injury_report_event());
            assert_eq!(span.injury_resolved_on(), None);
        }
    }

    #[test]
    fn injury_markers_only_belong_to_sick_or_injured_spans() {
        let id = "123e4567-e89b-12d3-a456-426614174000";
        let active = InjuryCalendarReport::active_id(id);
        let resolved =
            InjuryCalendarReport::resolved_id(Some(&active), d(2027, 3, 2)).expect("an active id");
        let holiday = CalendarSpan {
            external_id: Some(active.clone()),
            ..CalendarSpan::new(
                1,
                SpanKind::Holiday,
                d(2027, 3, 1),
                d(2027, 3, 5),
                "Holiday",
                None,
                Availability::Normal,
            )
        };
        assert!(!holiday.active_injury_report());
        assert!(!holiday.injury_report_event());
        assert_eq!(holiday.injury_resolved_on(), None);

        let sick = CalendarSpan {
            kind: SpanKind::Sick,
            external_id: Some(active),
            ..holiday.clone()
        };
        assert!(sick.active_injury_report());
        assert!(sick.injury_report_event());
        assert_eq!(sick.injury_resolved_on(), None);

        let injured = CalendarSpan {
            kind: SpanKind::Injured,
            external_id: Some(resolved),
            ..holiday
        };
        assert!(injured.injury_report_event());
        assert!(!injured.active_injury_report());
        assert_eq!(injured.injury_resolved_on(), Some(d(2027, 3, 2)));
        assert_ne!(injured.injury_resolved_on(), Some(injured.last));
    }
}
