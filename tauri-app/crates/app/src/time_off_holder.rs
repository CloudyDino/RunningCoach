//! Slice 07's calendar-backed Settings time-off projection.
//!
//! This contract is intentionally read/project only. Checked row authority is supplied by 05 A;
//! no raw event ID, index, write command, journal path or recovery command is exposed here.

use chrono::NaiveDate;
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_span::CalendarSpan;
use serde::{Deserialize, Serialize};

use crate::availability_service::{CheckedSpanRowRef, SpanWriteResult};

pub const DAYS_AHEAD: i64 = 730;
pub const EVENTS_BACK_DAYS: i64 = 365;
pub const RECENT_DAYS: i64 = 90;
pub const CURRENT_HEADING: &str = "Current and upcoming";
pub const RECENT_HEADING: &str = "Past 90 days";

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum TimeOffRecoveryState {
    None,
    Pending {
        pending_id: String,
        allowed: Vec<TimeOffRecoveryAction>,
    },
    ConfirmedMissing {
        pending_id: String,
        allowed: Vec<TimeOffRecoveryAction>,
    },
    Stale {
        message: String,
    },
    Removed,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum TimeOffRecoveryAction {
    CheckAgain,
    Release,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum InjuryReportState {
    None,
    Active,
    Resolved { resolved_on: NaiveDate },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckedTimeOffSpan {
    pub checked_row_ref: CheckedSpanRowRef,
    pub span: TimeOffSpanV1,
    pub recovery: TimeOffRecoveryState,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TimeOffSpanV1 {
    pub kind: String,
    pub first: NaiveDate,
    pub last: NaiveDate,
    pub name: String,
    pub note: Option<String>,
    pub availability: String,
    pub cap_sec: Option<i32>,
    pub can_train_sports: Option<Vec<String>>,
    pub injury_report: InjuryReportState,
}

impl From<&CalendarSpan> for TimeOffSpanV1 {
    fn from(span: &CalendarSpan) -> Self {
        let injury_report = match span.injury_resolved_on() {
            Some(resolved_on) => InjuryReportState::Resolved { resolved_on },
            None if span.active_injury_report() => InjuryReportState::Active,
            None => InjuryReportState::None,
        };
        Self {
            kind: kind_name(span.kind).to_string(),
            first: span.first,
            last: span.last,
            name: span.name.clone(),
            note: span
                .note
                .as_deref()
                .map(str::trim)
                .filter(|note| !note.is_empty())
                .map(str::to_string),
            availability: availability_name(span.availability).to_string(),
            cap_sec: span.cap_sec,
            can_train_sports: span.can_train_sports.clone(),
            injury_report,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TimeOffGroupsV1 {
    pub current: Vec<CheckedTimeOffSpan>,
    pub recent: Vec<CheckedTimeOffSpan>,
    pub older: Vec<CheckedTimeOffSpan>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TimeOffSnapshotV1 {
    pub today: NaiveDate,
    pub groups: TimeOffGroupsV1,
    pub show_older: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub read_error: Option<String>,
}

#[derive(Clone, Debug)]
pub struct CheckedCalendarSpan {
    pub checked_row_ref: CheckedSpanRowRef,
    pub span: CalendarSpan,
    pub recovery: TimeOffRecoveryState,
}

pub struct TimeOffHolder {
    today: NaiveDate,
    rows: Vec<CheckedTimeOffSpan>,
    show_older: bool,
    read_error: Option<String>,
}

impl TimeOffHolder {
    /// Builds the Settings list from calendar-backed spans that 05 A has already checked. No
    /// caller-supplied event ID or index is retained.
    pub fn from_spans(today: NaiveDate, spans: Vec<CheckedCalendarSpan>) -> Self {
        let rows = spans
            .into_iter()
            .filter(|row| row.span.kind != runningcoach_domain::span_kind::SpanKind::Away)
            .map(|row| CheckedTimeOffSpan {
                checked_row_ref: row.checked_row_ref,
                span: TimeOffSpanV1::from(&row.span),
                recovery: row.recovery,
            })
            .collect();
        Self {
            today,
            rows,
            show_older: false,
            read_error: None,
        }
    }

    pub fn with_read_error(mut self, message: impl Into<String>) -> Self {
        self.read_error = Some(message.into());
        self
    }

    pub fn toggle_older(&mut self) {
        self.show_older = !self.show_older;
    }

    pub fn snapshot(&self) -> TimeOffSnapshotV1 {
        let mut rows = self.rows.clone();
        rows.sort_by(|left, right| {
            right
                .span
                .first
                .cmp(&left.span.first)
                .then_with(|| kind_order(&left.span.kind).cmp(&kind_order(&right.span.kind)))
        });
        let recent_from = self.today - chrono::Duration::days(RECENT_DAYS);
        let mut groups = TimeOffGroupsV1 {
            current: Vec::new(),
            recent: Vec::new(),
            older: Vec::new(),
        };
        for row in rows {
            if row.span.last >= self.today {
                groups.current.push(row);
            } else if row.span.last >= recent_from {
                groups.recent.push(row);
            } else {
                groups.older.push(row);
            }
        }
        TimeOffSnapshotV1 {
            today: self.today,
            groups,
            show_older: self.show_older,
            read_error: self.read_error.clone(),
        }
    }

    /// Attaches recovery/read-back state by checked ref. In particular, an uncertain write can be
    /// checked or released but can never be sent again through this contract.
    pub fn apply_write_result(
        &mut self,
        checked_row_ref: &CheckedSpanRowRef,
        result: &SpanWriteResult,
    ) -> bool {
        let Some(row) = self
            .rows
            .iter_mut()
            .find(|row| &row.checked_row_ref == checked_row_ref)
        else {
            return false;
        };
        row.recovery = match result {
            SpanWriteResult::Unconfirmed {
                pending_id: Some(pending_id),
                ..
            } => TimeOffRecoveryState::Pending {
                pending_id: pending_id.clone(),
                allowed: recovery_actions(),
            },
            SpanWriteResult::NotThere if has_pending_id(&row.recovery) => {
                TimeOffRecoveryState::ConfirmedMissing {
                    pending_id: pending_id(&row.recovery).to_string(),
                    allowed: recovery_actions(),
                }
            }
            SpanWriteResult::Changed { .. } | SpanWriteResult::Stale { .. } => {
                TimeOffRecoveryState::Stale {
                    message: "This row changed; open a fresh checked row before changing it."
                        .to_string(),
                }
            }
            SpanWriteResult::Gone | SpanWriteResult::Removed => TimeOffRecoveryState::Removed,
            _ => TimeOffRecoveryState::None,
        };
        true
    }
}

fn recovery_actions() -> Vec<TimeOffRecoveryAction> {
    vec![
        TimeOffRecoveryAction::CheckAgain,
        TimeOffRecoveryAction::Release,
    ]
}

fn pending_id(state: &TimeOffRecoveryState) -> &str {
    match state {
        TimeOffRecoveryState::Pending { pending_id, .. }
        | TimeOffRecoveryState::ConfirmedMissing { pending_id, .. } => pending_id,
        _ => "",
    }
}

fn has_pending_id(state: &TimeOffRecoveryState) -> bool {
    !pending_id(state).is_empty()
}

fn kind_order(kind: &str) -> u8 {
    match kind {
        "INJURED" => 0,
        "SICK" => 1,
        "HOLIDAY" => 2,
        _ => 3,
    }
}

fn kind_name(kind: runningcoach_domain::span_kind::SpanKind) -> &'static str {
    use runningcoach_domain::span_kind::SpanKind;
    match kind {
        SpanKind::Injured => "INJURED",
        SpanKind::Sick => "SICK",
        SpanKind::Holiday => "HOLIDAY",
        SpanKind::Away => "AWAY",
    }
}

fn availability_name(availability: Availability) -> &'static str {
    match availability {
        Availability::Unavailable => "UNAVAILABLE",
        Availability::Limited => "LIMITED",
        Availability::Normal => "NORMAL",
    }
}
