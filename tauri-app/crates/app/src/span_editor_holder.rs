//! Slice 07's shared, write-free Span editor policy.
//!
//! Authority comes exclusively from slice 05's [`SpanEditorTicket`]. This module never calls the
//! availability service and therefore cannot journal, reserve, or directly save a span.

use std::collections::BTreeMap;

use chrono::NaiveDate;
use runningcoach_data::dtos::AvailabilityCategory;
use runningcoach_domain::availability::Availability;
use serde::{Deserialize, Serialize};

use crate::availability_service::{
    CheckedSpanRowRef, CreateReportIntentRef, SpanEditorAction, SpanEditorRefusal,
    SpanEditorTicket, SpanFields, SpanSaveOperation, SpanWriteResult,
};

pub const FIELD_DATES: &str = "dates";
pub const FIELD_CATEGORY: &str = "category";
pub const FIELD_NAME: &str = "name";
pub const FIELD_MAX_MINUTES: &str = "maxMinutes";
pub const FIELD_NOTES: &str = "notes";

pub const DATES_ORDER_MESSAGE: &str = "The last day is before the first day.";
pub const TOO_MANY_DAYS: &str = "Keep it to 366 days or fewer.";
pub const MAX_MINUTES_MESSAGE: &str = "Enter whole minutes from 1 to 600, or leave it blank.";
pub const CATEGORY_MESSAGE: &str = "Choose Sick, Injured or Holiday.";
pub const NAME_MESSAGE: &str = "Enter a name.";
pub const NOTES_MESSAGE: &str = "Notes are invalid.";
pub const SPAN_CHANGED: &str = "This changed in intervals.icu; check it and save again.";
pub const SPAN_GONE: &str = "This entry is no longer in intervals.icu.";
pub const SPAN_NOT_THERE: &str =
    "It isn't in intervals.icu as sent; check the calendar, then save again.";

const MAX_SPAN_DAYS: i64 = 366;
const MINUTES_PER_HOUR: i32 = 60;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SpanSaveKind {
    Create,
    Report,
    Edit,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanEditorRequest {
    Save {
        save_kind: SpanSaveKind,
    },
    Delete,
    Resolve {
        resolved_on: NaiveDate,
        athlete_today: NaiveDate,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanEditorDraftV1 {
    pub category: Option<AvailabilityCategory>,
    pub first: NaiveDate,
    pub last: NaiveDate,
    #[serde(with = "availability_serde")]
    pub availability: Availability,
    /// The editable whole-minute representation. It is ignored while untouched, even when a
    /// legacy cap contains second precision.
    pub minutes: String,
    pub minutes_touched: bool,
    pub name: String,
    pub note: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanEditorRecovery {
    None,
    CheckAgain {
        #[serde(skip_serializing_if = "Option::is_none")]
        pending_id: Option<String>,
    },
    Release {
        pending_id: String,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanEditorStatus {
    Open,
    Stale {
        message: String,
        #[serde(default)]
        fresh: Option<SpanFields>,
    },
    Gone {
        message: String,
    },
    Removed,
    Refused {
        reason: String,
    },
    Failed {
        message: String,
    },
    Busy,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanEditorSnapshotV1 {
    pub draft: SpanEditorDraftV1,
    pub field_errors: BTreeMap<String, String>,
    pub allowed_actions: Vec<SpanEditorAction>,
    pub status: SpanEditorStatus,
    pub recovery: SpanEditorRecovery,
    pub notice: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum ValidatedSpanEditorAction {
    Save {
        operation: SpanSaveOperation,
    },
    Delete {
        checked_row_ref: CheckedSpanRowRef,
    },
    Resolve {
        checked_row_ref: CheckedSpanRowRef,
        resolved_on: NaiveDate,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanEditorValidationV1 {
    pub action: Option<ValidatedSpanEditorAction>,
    pub snapshot: SpanEditorSnapshotV1,
}

/// A holder for one ticket. Its authority is deliberately private: the frontend mutates only the
/// draft snapshot and receives typed operation DTOs back.
pub struct SpanEditorHolder {
    ticket: SpanEditorTicket,
    original: SpanFields,
    draft: SpanEditorDraftV1,
    field_errors: BTreeMap<String, String>,
    status: SpanEditorStatus,
    recovery: SpanEditorRecovery,
    notice: Option<String>,
}

impl SpanEditorHolder {
    /// Consumes a ticket issued by 05 A. Raw event IDs and independently invented refs are not
    /// accepted anywhere on this boundary.
    pub fn open_editor(ticket: SpanEditorTicket) -> Result<Self, SpanEditorRefusal> {
        if let Some(refusal) = ticket.refusal {
            return Err(refusal);
        }
        let original = ticket.fields.clone().ok_or_else(|| {
            SpanEditorRefusal::new(
                "INVALID_TICKET",
                "This editor is no longer valid; open it again.",
            )
        })?;
        let draft = SpanEditorDraftV1 {
            category: Some(original.category),
            first: original.first,
            last: original.last,
            availability: original.availability,
            minutes: original
                .cap_sec
                .map(|seconds| format!("{:.0}", f64::from(seconds) / MINUTES_PER_HOUR as f64))
                .unwrap_or_default(),
            minutes_touched: false,
            name: original.name.clone(),
            note: original.note.clone().unwrap_or_default(),
        };
        Ok(Self {
            ticket,
            original,
            draft,
            field_errors: BTreeMap::new(),
            status: SpanEditorStatus::Open,
            recovery: SpanEditorRecovery::None,
            notice: None,
        })
    }

    pub fn snapshot(&self) -> SpanEditorSnapshotV1 {
        SpanEditorSnapshotV1 {
            draft: self.draft.clone(),
            field_errors: self.field_errors.clone(),
            allowed_actions: self.ticket.allowed_actions.clone(),
            status: self.status.clone(),
            recovery: self.recovery.clone(),
            notice: self.notice.clone(),
        }
    }

    /// Replaces the editable fields while retaining the holder's private ticket authority.
    pub fn replace_draft(&mut self, draft: SpanEditorDraftV1) {
        self.draft = draft;
        self.field_errors.clear();
        self.notice = None;
    }

    pub fn draft_mut(&mut self) -> &mut SpanEditorDraftV1 {
        &mut self.draft
    }

    /// Validates one requested action and returns only checked 05 A operation DTOs/refs.
    pub fn validate_editor(&mut self, request: SpanEditorRequest) -> SpanEditorValidationV1 {
        self.field_errors.clear();
        let action = match request {
            SpanEditorRequest::Save { save_kind } => self.validated_save(save_kind),
            SpanEditorRequest::Delete => self
                .checked_existing(SpanEditorAction::Delete)
                .map(|checked_row_ref| ValidatedSpanEditorAction::Delete { checked_row_ref }),
            SpanEditorRequest::Resolve {
                resolved_on,
                athlete_today,
            } => self.validated_resolve(resolved_on, athlete_today),
        };
        SpanEditorValidationV1 {
            action,
            snapshot: self.snapshot(),
        }
    }

    /// Applies a result without writing or replaying anything. Pending results expose only the
    /// 00 recovery route's Check-again and Release controls.
    pub fn apply_write_result(&mut self, result: &SpanWriteResult) {
        self.notice = None;
        self.recovery = SpanEditorRecovery::None;
        self.status = match result {
            SpanWriteResult::Saved { .. } => SpanEditorStatus::Removed,
            SpanWriteResult::AlreadyThere => {
                self.notice = Some("Already on your calendar.".to_string());
                SpanEditorStatus::Open
            }
            SpanWriteResult::Changed { fresh } => {
                self.load_fresh(fresh);
                self.notice = Some(SPAN_CHANGED.to_string());
                SpanEditorStatus::Open
            }
            SpanWriteResult::Stale { message, fresh } => {
                if let Some(fresh) = fresh {
                    self.load_fresh(fresh);
                }
                SpanEditorStatus::Stale {
                    message: message.clone(),
                    fresh: fresh.as_ref().map(fields_from_span),
                }
            }
            SpanWriteResult::Gone => SpanEditorStatus::Gone {
                message: SPAN_GONE.to_string(),
            },
            SpanWriteResult::Removed => SpanEditorStatus::Removed,
            SpanWriteResult::Unconfirmed {
                message,
                span,
                pending_id,
                ..
            } => {
                self.recovery = pending_id.as_ref().map_or(
                    SpanEditorRecovery::CheckAgain { pending_id: None },
                    |pending_id| SpanEditorRecovery::Release {
                        pending_id: pending_id.clone(),
                    },
                );
                if let Some(fresh) = span {
                    self.load_fresh(fresh);
                }
                SpanEditorStatus::Stale {
                    message: message.clone(),
                    fresh: span.as_ref().map(fields_from_span),
                }
            }
            SpanWriteResult::NotThere => {
                self.notice = Some(SPAN_NOT_THERE.to_string());
                SpanEditorStatus::Open
            }
            SpanWriteResult::NotWritable { reason } | SpanWriteResult::Refused { reason } => {
                SpanEditorStatus::Refused {
                    reason: reason.clone(),
                }
            }
            SpanWriteResult::Failed { message } => SpanEditorStatus::Failed {
                message: message.clone(),
            },
            SpanWriteResult::Busy => SpanEditorStatus::Busy,
        };
    }

    fn validated_save(&mut self, save_kind: SpanSaveKind) -> Option<ValidatedSpanEditorAction> {
        let (category, category_action) = match save_kind {
            SpanSaveKind::Create => (Some(self.draft.category), SpanEditorAction::Create),
            SpanSaveKind::Report => (Some(self.draft.category), SpanEditorAction::Report),
            SpanSaveKind::Edit => (Some(self.draft.category), SpanEditorAction::Edit),
        };
        let Some(category) = category.flatten() else {
            self.field_errors
                .insert(FIELD_CATEGORY.to_string(), CATEGORY_MESSAGE.to_string());
            return None;
        };
        if !self.ticket.allowed_actions.contains(&category_action) {
            self.status = SpanEditorStatus::Refused {
                reason: "This editor action is not allowed; open it again.".to_string(),
            };
            return None;
        }

        if self.draft.last < self.draft.first {
            self.field_errors
                .insert(FIELD_DATES.to_string(), DATES_ORDER_MESSAGE.to_string());
        } else if self
            .draft
            .last
            .signed_duration_since(self.draft.first)
            .num_days()
            + 1
            > MAX_SPAN_DAYS
        {
            self.field_errors
                .insert(FIELD_DATES.to_string(), TOO_MANY_DAYS.to_string());
        }
        if self.draft.note.contains('\0') {
            self.field_errors
                .insert(FIELD_NOTES.to_string(), NOTES_MESSAGE.to_string());
        }
        if self.draft.name.trim().is_empty() {
            self.field_errors
                .insert(FIELD_NAME.to_string(), NAME_MESSAGE.to_string());
        }

        let untouched_cap = !self.draft.minutes_touched
            && self.original.availability == Availability::Limited
            && self.draft.availability == Availability::Limited;
        let cap_sec = if self.draft.availability != Availability::Limited {
            None
        } else if untouched_cap {
            self.original.cap_sec
        } else {
            let minutes = self.draft.minutes.trim();
            if minutes.is_empty() {
                None
            } else {
                match minutes.parse::<i32>() {
                    Ok(value) if (1..=600).contains(&value) => Some(value * 60),
                    _ => {
                        self.field_errors.insert(
                            FIELD_MAX_MINUTES.to_string(),
                            MAX_MINUTES_MESSAGE.to_string(),
                        );
                        None
                    }
                }
            }
        };
        if !self.field_errors.is_empty() {
            return None;
        }

        let name = renamed_type_default(&self.original, category, &self.draft.name);
        let fields = SpanFields {
            category,
            first: self.draft.first,
            last: self.draft.last,
            availability: self.draft.availability,
            cap_sec,
            name,
            note: normalize_note(&self.draft.note),
        };
        let operation = match save_kind {
            SpanSaveKind::Create => SpanSaveOperation::Create {
                intent_ref: self.create_ref()?,
                fields,
            },
            SpanSaveKind::Report => SpanSaveOperation::Report {
                intent_ref: self.create_ref()?,
                fields,
            },
            SpanSaveKind::Edit => SpanSaveOperation::Edit {
                checked_row_ref: self.checked_ref()?,
                fields,
            },
        };
        Some(ValidatedSpanEditorAction::Save { operation })
    }

    fn checked_existing(&mut self, action: SpanEditorAction) -> Option<CheckedSpanRowRef> {
        if !self.ticket.allowed_actions.contains(&action) {
            self.status = SpanEditorStatus::Refused {
                reason: "This editor action is not allowed; open it again.".to_string(),
            };
            return None;
        }
        self.checked_ref()
    }

    fn validated_resolve(
        &mut self,
        resolved_on: NaiveDate,
        athlete_today: NaiveDate,
    ) -> Option<ValidatedSpanEditorAction> {
        if resolved_on < self.original.first || resolved_on > athlete_today {
            self.field_errors.insert(
                FIELD_DATES.to_string(),
                "Choose a resolution date from the first day through the athlete's local today."
                    .to_string(),
            );
            return None;
        }
        self.checked_existing(SpanEditorAction::Resolve)
            .map(|checked_row_ref| ValidatedSpanEditorAction::Resolve {
                checked_row_ref,
                resolved_on,
            })
    }

    fn create_ref(&mut self) -> Option<CreateReportIntentRef> {
        let reference = self.ticket.create_report_intent_ref.clone();
        if reference.is_none() {
            self.status = SpanEditorStatus::Refused {
                reason: "This create editor has no checked intent; open it again.".to_string(),
            };
        }
        reference
    }

    fn checked_ref(&mut self) -> Option<CheckedSpanRowRef> {
        let reference = self.ticket.checked_row_ref.clone();
        if reference.is_none() {
            self.status = SpanEditorStatus::Refused {
                reason: "This row editor has no checked row; open it again.".to_string(),
            };
        }
        reference
    }

    fn load_fresh(&mut self, fresh: &runningcoach_domain::calendar_span::CalendarSpan) {
        self.original = fields_from_span(fresh);
        self.draft = SpanEditorDraftV1 {
            category: category_for_kind(fresh.kind),
            first: fresh.first,
            last: fresh.last,
            availability: fresh.availability,
            minutes: fresh
                .cap_sec
                .map(|seconds| format!("{:.0}", f64::from(seconds) / MINUTES_PER_HOUR as f64))
                .unwrap_or_default(),
            minutes_touched: false,
            name: fresh.name.clone(),
            note: fresh.note.clone().unwrap_or_default(),
        };
    }
}

fn renamed_type_default(
    original: &SpanFields,
    category: AvailabilityCategory,
    entered: &str,
) -> String {
    let trimmed = entered.trim();
    if category != original.category
        && original
            .name
            .trim()
            .eq_ignore_ascii_case(category_name(original.category))
    {
        category_name(category).to_string()
    } else {
        trimmed.to_string()
    }
}

fn category_name(category: AvailabilityCategory) -> &'static str {
    match category {
        AvailabilityCategory::Sick => "Sick",
        AvailabilityCategory::Injured => "Injured",
        AvailabilityCategory::Holiday => "Holiday",
    }
}

fn category_for_kind(
    kind: runningcoach_domain::span_kind::SpanKind,
) -> Option<AvailabilityCategory> {
    use runningcoach_domain::span_kind::SpanKind;
    match kind {
        SpanKind::Sick => Some(AvailabilityCategory::Sick),
        SpanKind::Injured => Some(AvailabilityCategory::Injured),
        SpanKind::Holiday => Some(AvailabilityCategory::Holiday),
        SpanKind::Away => None,
    }
}

fn fields_from_span(span: &runningcoach_domain::calendar_span::CalendarSpan) -> SpanFields {
    SpanFields {
        category: category_for_kind(span.kind)
            .expect("the editor only consumes sick, injured and holiday spans"),
        first: span.first,
        last: span.last,
        availability: span.availability,
        cap_sec: span.cap_sec,
        name: span.name.clone(),
        note: span.note.clone(),
    }
}

fn normalize_note(note: &str) -> Option<String> {
    let note = note.trim();
    (!note.is_empty()).then(|| note.to_string())
}

mod availability_serde {
    use runningcoach_domain::availability::Availability;
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S>(value: &Availability, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        serializer.serialize_str(match value {
            Availability::Unavailable => "UNAVAILABLE",
            Availability::Limited => "LIMITED",
            Availability::Normal => "NORMAL",
        })
    }

    pub fn deserialize<'de, D>(deserializer: D) -> Result<Availability, D::Error>
    where
        D: Deserializer<'de>,
    {
        match String::deserialize(deserializer)?.as_str() {
            "UNAVAILABLE" => Ok(Availability::Unavailable),
            "LIMITED" => Ok(Availability::Limited),
            "NORMAL" => Ok(Availability::Normal),
            _ => Err(serde::de::Error::custom("unknown availability")),
        }
    }
}
