use chrono::NaiveDate;
use runningcoach_app::availability_service::{CheckedSpanRowRef, SpanWriteResult};
use runningcoach_app::time_off_holder::{
    CheckedCalendarSpan, InjuryReportState, TimeOffHolder, TimeOffRecoveryAction,
    TimeOffRecoveryState,
};
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::span_kind::SpanKind;

fn date(value: &str) -> NaiveDate {
    NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
}

fn span(id: &str, kind: SpanKind, last: &str, external_id: Option<&str>) -> CheckedCalendarSpan {
    let last = date(last);
    CheckedCalendarSpan {
        checked_row_ref: serde_json::from_str(&format!("\"{id}\"")).unwrap(),
        span: CalendarSpan {
            external_id: external_id.map(str::to_string),
            ..CalendarSpan::new(
                id.bytes().map(i64::from).sum(),
                kind,
                last - chrono::Duration::days(1),
                last,
                id,
                None,
                Availability::Unavailable,
            )
        },
        recovery: TimeOffRecoveryState::None,
    }
}

#[test]
fn rows_are_latest_first_grouped_at_the_inclusive_ninety_day_boundary() {
    let today = date("2026-12-08");
    let holder = TimeOffHolder::from_spans(
        today,
        vec![
            span("older", SpanKind::Holiday, "2026-09-08", None),
            span("recent", SpanKind::Sick, "2026-09-09", None),
            span("current", SpanKind::Injured, "2026-12-08", None),
            span("future", SpanKind::Holiday, "2027-01-01", None),
        ],
    );
    let snapshot = holder.snapshot();
    assert_eq!(
        vec!["2027-01-01", "2026-12-08"],
        snapshot
            .groups
            .current
            .iter()
            .map(|row| row.span.last.to_string())
            .collect::<Vec<_>>()
    );
    assert_eq!("recent", snapshot.groups.recent[0].span.name);
    assert_eq!("older", snapshot.groups.older[0].span.name);
}

#[test]
fn strict_marker_codec_keeps_legacy_tags_as_ordinary_events() {
    let uuid = "123e4567-e89b-12d3-a456-426614174000";
    let legacy = span(
        "legacy",
        SpanKind::Injured,
        "2026-12-01",
        Some(&format!("runningcoach:injury:v1:active:{uuid}")),
    );
    let active = span(
        "active",
        SpanKind::Sick,
        "2026-12-01",
        Some(&format!("rc:injury:v1:active:{uuid}")),
    );
    let resolved = span(
        "resolved",
        SpanKind::Injured,
        "2026-12-01",
        Some(&format!("rc:injury:v1:resolved:2026-11-30:{uuid}")),
    );
    let snapshot =
        TimeOffHolder::from_spans(date("2026-12-08"), vec![legacy, active, resolved]).snapshot();
    let rows = snapshot.groups.recent;
    assert_eq!(
        InjuryReportState::None,
        rows.iter()
            .find(|row| row.span.name == "legacy")
            .unwrap()
            .span
            .injury_report
    );
    assert_eq!(
        InjuryReportState::Active,
        rows.iter()
            .find(|row| row.span.name == "active")
            .unwrap()
            .span
            .injury_report
    );
    assert_eq!(
        InjuryReportState::Resolved {
            resolved_on: date("2026-11-30")
        },
        rows.iter()
            .find(|row| row.span.name == "resolved")
            .unwrap()
            .span
            .injury_report
    );
}

#[test]
fn pending_rows_expose_check_again_and_release_but_never_send_again() {
    let reference: CheckedSpanRowRef = serde_json::from_str("\"checked-row\"").unwrap();
    let mut holder = TimeOffHolder::from_spans(
        date("2026-12-08"),
        vec![CheckedCalendarSpan {
            checked_row_ref: reference.clone(),
            span: CalendarSpan::new(
                1,
                SpanKind::Sick,
                date("2026-12-01"),
                date("2026-12-02"),
                "Sick",
                None,
                Availability::Unavailable,
            ),
            recovery: TimeOffRecoveryState::None,
        }],
    );
    assert!(holder.apply_write_result(
        &reference,
        &SpanWriteResult::Unconfirmed {
            message: "uncertain".to_string(),
            span: None,
            pending_id: Some("pending-1".to_string()),
            external_id: None,
        }
    ));
    let snapshot = holder.snapshot();
    let TimeOffRecoveryState::Pending {
        pending_id,
        allowed,
    } = &snapshot.groups.recent[0].recovery
    else {
        panic!("expected pending recovery");
    };
    assert_eq!("pending-1", pending_id);
    assert_eq!(
        vec![
            TimeOffRecoveryAction::CheckAgain,
            TimeOffRecoveryAction::Release
        ],
        *allowed
    );
    let serialized = serde_json::to_string(&snapshot).unwrap();
    assert!(!serialized.contains("sendAgain"));
}
