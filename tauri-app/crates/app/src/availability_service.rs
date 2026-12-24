//! Checked writes for the athlete's sick, injured and holiday calendar spans.
//!
//! This is deliberately a foundation-only service. Platform code owns the durable journal and
//! presents the tickets; this module exposes only a small pending-intent seam and never opens a
//! desktop journal or browser store itself.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{SystemTime, UNIX_EPOCH};

use chrono::{Duration, NaiveDate};
use runningcoach_data::dtos::{AvailabilityCategory, AvailabilityEventDto, EventDto};
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::pending_intent::{PendingIntent, CURRENT_INTENT_SCHEMA};
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_span::{
    AppSpanMarker, CalendarSpan, EventSpans, InjuryReportMarker, READ_LOOKBACK_DAYS,
};
use runningcoach_domain::span_kind::SpanKind;
use serde::{Deserialize, Serialize};
use serde_json::{Number, Value};

use crate::dto_mapping;
use crate::selected_athlete_session::{SelectedAthleteSession, SelectionCommitToken};
use crate::write_reservations;

pub const AVAILABILITY_CREATE_OPERATION: &str = "availability-create";
pub const AVAILABILITY_CHANGE_OPERATION: &str = "availability-change";
pub const AVAILABILITY_DETAIL_SCHEMA: u32 = 1;

pub const OTHER_SELECTED_ATHLETE: &str = "This was opened for another athlete; open it again.";
pub const NOT_A_SPAN: &str = "Only sick, injured and holiday entries can be changed here.";
pub const SPORT_LIMITS: &str = "Has sport limits; edit it in intervals.icu.";
pub const PENDING_CREATE: &str =
    "An earlier create may still arrive. Check intervals.icu and reconcile it before retrying.";
pub const PENDING_CHANGE: &str =
    "An earlier change may still arrive. Check intervals.icu and reconcile it before retrying.";
pub const NO_PENDING_CREATE: &str = "There is no pending create to reconcile.";
pub const NO_PENDING_CHANGE: &str = "There is no pending change to reconcile.";
pub const MISSING_INTENT: &str =
    "This browser write needs a stable recovery identity; no change was sent.";
pub const FOUND_NOT_A_SPAN: &str =
    "It reached intervals.icu, but was changed there into something other than a sick, injured or holiday entry. Check it in intervals.icu.";

const COULD_NOT_READ: &str = "Couldn't read intervals.icu: ";
const COULD_NOT_SAVE: &str = "Couldn't save: ";
const COULD_NOT_REMOVE: &str = "Couldn't delete: ";
const NOT_FOUND_BACK: &str = "Saved, but it wasn't found when read back.";
const NOT_CHECKED_SAVE: &str = "Saved, but it couldn't be read back: ";
const NOT_CHECKED: &str = "Deleted, but it couldn't be read back: ";
const STILL_THERE: &str = "Couldn't delete: it was still there when read back.";
const DIFFERS: &str = "Saved, but intervals.icu shows it differently: ";
const PENDING_ON_THESE_DAYS: &str = "A change on these days is still pending; check it first.";
const INVALID_TICKET: &str = "This editor is no longer valid; open it again.";
const STALE_TICKET: &str = "This editor is stale; review the current entry first.";
const MIDNIGHT: &str = "T00:00:00";

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

/// The fields an editor writes. `cap_sec` is a wire value only for `LIMITED`; names and notes are
/// trimmed at the service boundary.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SpanFields {
    pub category: AvailabilityCategory,
    pub first: NaiveDate,
    pub last: NaiveDate,
    pub availability: Availability,
    pub cap_sec: Option<i32>,
    pub name: String,
    pub note: Option<String>,
}

impl SpanFields {
    pub fn new(
        category: AvailabilityCategory,
        first: NaiveDate,
        last: NaiveDate,
        availability: Availability,
        cap_sec: Option<i32>,
        name: impl Into<String>,
        note: Option<impl Into<String>>,
    ) -> Result<Self, String> {
        Self {
            category,
            first,
            last,
            availability,
            cap_sec,
            name: name.into(),
            note: note.map(Into::into),
        }
        .normalized()
    }

    pub fn cap(&self) -> Option<i32> {
        (self.availability == Availability::Limited)
            .then_some(self.cap_sec)
            .flatten()
    }

    fn normalized(mut self) -> Result<Self, String> {
        if self.first > self.last {
            return Err("The end date must be on or after the start date.".to_string());
        }
        if self.cap_sec.is_some_and(|cap| cap < 0) {
            return Err("The training-time cap cannot be negative.".to_string());
        }
        self.name = self.name.trim().to_string();
        self.note = self
            .note
            .map(|note| note.trim().to_string())
            .filter(|note| !note.is_empty());
        if self.name.is_empty() {
            return Err("Enter a name.".to_string());
        }
        Ok(self)
    }
}

impl Serialize for SpanFields {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire<'a> {
            category: AvailabilityCategory,
            first: NaiveDate,
            last: NaiveDate,
            availability: &'static str,
            #[serde(skip_serializing_if = "Option::is_none")]
            cap_sec: Option<i32>,
            name: &'a str,
            #[serde(skip_serializing_if = "Option::is_none")]
            note: Option<&'a str>,
        }

        Wire {
            category: self.category,
            first: self.first,
            last: self.last,
            availability: availability_name(self.availability),
            cap_sec: self.cap_sec,
            name: &self.name,
            note: self.note.as_deref(),
        }
        .serialize(serializer)
    }
}

impl<'de> Deserialize<'de> for SpanFields {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase", deny_unknown_fields)]
        struct Wire {
            category: AvailabilityCategory,
            first: NaiveDate,
            last: NaiveDate,
            availability: String,
            #[serde(default)]
            cap_sec: Option<i32>,
            name: String,
            #[serde(default)]
            note: Option<String>,
        }

        let wire = Wire::deserialize(deserializer)?;
        let availability = parse_availability(&wire.availability)
            .ok_or_else(|| serde::de::Error::custom("unknown availability"))?;
        SpanFields {
            category: wire.category,
            first: wire.first,
            last: wire.last,
            availability,
            cap_sec: wire.cap_sec,
            name: wire.name,
            note: wire.note,
        }
        .normalized()
        .map_err(serde::de::Error::custom)
    }
}

/// What the editor is opening. Hints for an existing row are used only for the 365-day scoped
/// read; the returned ticket carries the live row, never these caller-provided values.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanEditorTarget {
    New {
        category: AvailabilityCategory,
        first: NaiveDate,
        last: NaiveDate,
    },
    Existing {
        checked_row_ref: CheckedSpanRowRef,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct SpanEditorTicketRef(String);

impl SpanEditorTicketRef {
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct CreateReportIntentRef(String);

impl CreateReportIntentRef {
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct CheckedSpanRowRef(String);

impl CheckedSpanRowRef {
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

pub type CheckedRowRef = CheckedSpanRowRef;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SpanEditorAction {
    Create,
    Report,
    Edit,
    Delete,
    Resolve,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanEditorRefusal {
    pub code: String,
    pub reason: String,
}

impl SpanEditorRefusal {
    pub fn new(code: impl Into<String>, reason: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            reason: reason.into(),
        }
    }
}

/// The only public editor capability. References are opaque. Their binding is retained in the
/// service's server-side ticket payload, and is checked again before every operation.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanEditorTicket {
    pub ticket_ref: SpanEditorTicketRef,
    pub fields: Option<SpanFields>,
    pub allowed_actions: Vec<SpanEditorAction>,
    pub create_report_intent_ref: Option<CreateReportIntentRef>,
    pub checked_row_ref: Option<CheckedSpanRowRef>,
    pub refusal: Option<SpanEditorRefusal>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanSaveOperation {
    Create {
        intent_ref: CreateReportIntentRef,
        fields: SpanFields,
    },
    Report {
        intent_ref: CreateReportIntentRef,
        fields: SpanFields,
    },
    Edit {
        checked_row_ref: CheckedSpanRowRef,
        fields: SpanFields,
    },
}

/// Persistable projection of a checked upstream row. The pending detail format is independent of
/// the domain row's non-serializable runtime representation.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PendingSpanSnapshotV1 {
    pub event_id: i64,
    pub fields: SpanFields,
    pub can_train_sports: Option<Vec<String>>,
    pub external_id: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct AvailabilityCreatePendingDetailV1 {
    pub schema_version: u32,
    pub athlete_id: String,
    pub intent_id: String,
    pub fields: SpanFields,
    pub external_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub progress: Option<Value>,
}

pub type PendingSpanCreateV1 = AvailabilityCreatePendingDetailV1;
pub type PendingSpanCreate = AvailabilityCreatePendingDetailV1;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct AvailabilityChangePendingDetailV1 {
    pub schema_version: u32,
    pub athlete_id: String,
    pub id: String,
    pub shown: PendingSpanSnapshotV1,
    pub fields: Option<SpanFields>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub progress: Option<Value>,
}

pub type PendingSpanChangeV1 = AvailabilityChangePendingDetailV1;
pub type PendingSpanChange = AvailabilityChangePendingDetailV1;

impl AvailabilityCreatePendingDetailV1 {
    pub fn resources(&self) -> ResourceSet {
        availability_create_resources(
            &self.athlete_id,
            self.fields.first,
            self.fields.last,
            &self.intent_id,
        )
    }
}

impl AvailabilityChangePendingDetailV1 {
    pub fn resources(&self) -> ResourceSet {
        availability_change_resources(
            &self.athlete_id,
            self.shown.event_id,
            self.shown.fields.first,
            self.shown.fields.last,
            self.fields
                .as_ref()
                .map(|fields| (fields.first, fields.last)),
        )
    }
}

/// Exact create reservation set: the inclusive target days and the stable editor intent.
pub fn availability_create_resources(
    athlete_id: &str,
    first: NaiveDate,
    last: NaiveDate,
    intent_id: &str,
) -> ResourceSet {
    ResourceSet::new([
        write_reservations::availability_span(athlete_id, first, last),
        write_reservations::event_intent(athlete_id, intent_id),
    ])
}

/// Exact edit/delete reservation set: the event plus the old and, for edits, new inclusive days.
pub fn availability_change_resources(
    athlete_id: &str,
    event_id: i64,
    shown_first: NaiveDate,
    shown_last: NaiveDate,
    changed_range: Option<(NaiveDate, NaiveDate)>,
) -> ResourceSet {
    let mut resources = vec![
        write_reservations::calendar_event(athlete_id, event_id),
        write_reservations::availability_span(athlete_id, shown_first, shown_last),
    ];
    if let Some((first, last)) = changed_range {
        resources.push(write_reservations::availability_span(
            athlete_id, first, last,
        ));
    }
    ResourceSet::new(resources)
}

pub fn availability_create_pending_intent(
    detail: AvailabilityCreatePendingDetailV1,
) -> Result<PendingIntent, String> {
    validate_create_detail(&detail)?;
    Ok(PendingIntent {
        schema_version: CURRENT_INTENT_SCHEMA,
        id: detail.external_id.clone(),
        operation: AVAILABILITY_CREATE_OPERATION.to_string(),
        details: serde_json::to_value(&detail)
            .map_err(|error| format!("could not encode availability create detail: {error}"))?,
        resources: detail.resources(),
    })
}

pub fn availability_change_pending_intent(
    detail: AvailabilityChangePendingDetailV1,
) -> Result<PendingIntent, String> {
    validate_change_detail(&detail)?;
    Ok(PendingIntent {
        schema_version: CURRENT_INTENT_SCHEMA,
        id: detail.id.clone(),
        operation: AVAILABILITY_CHANGE_OPERATION.to_string(),
        details: serde_json::to_value(&detail)
            .map_err(|error| format!("could not encode availability change detail: {error}"))?,
        resources: detail.resources(),
    })
}

/// Platform-independent operation boundary for browser/journal mutation. Native sessions may pass
/// `None`; journal-specific storage types never enter this module.
pub trait AvailabilityPendingMutations: MaybeSend + MaybeSync {
    fn pending<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<PendingIntent>, SpanRecoveryError>>;

    fn begin<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>>;

    fn advance<'a>(
        &'a self,
        intent: &'a PendingIntent,
        progress: Value,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>>;

    fn expand<'a>(
        &'a self,
        previous: &'a PendingIntent,
        next: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>>;

    fn with_pending<'a>(
        &'a self,
        intent: &'a PendingIntent,
        work: BoxFuture<'a, SpanWriteResult>,
    ) -> BoxFuture<'a, Result<SpanWriteResult, SpanRecoveryError>>;

    fn finish<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>>;
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SpanRecoveryError {
    pub message: String,
}

impl SpanRecoveryError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
        }
    }
}

impl std::fmt::Display for SpanRecoveryError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for SpanRecoveryError {}

#[derive(Clone, Debug, PartialEq)]
pub enum SpanWriteResult {
    Saved {
        span: CalendarSpan,
    },
    AlreadyThere,
    Changed {
        fresh: CalendarSpan,
    },
    Stale {
        message: String,
        fresh: Option<CalendarSpan>,
    },
    Gone,
    Removed,
    Unconfirmed {
        message: String,
        span: Option<CalendarSpan>,
        pending_id: Option<String>,
        external_id: Option<String>,
    },
    NotThere,
    NotWritable {
        reason: String,
    },
    Refused {
        reason: String,
    },
    Failed {
        message: String,
    },
    Busy,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanSnapshotV1 {
    pub event_id: String,
    pub category: AvailabilityCategory,
    pub first: NaiveDate,
    pub last: NaiveDate,
    pub availability: String,
    pub cap_sec: Option<i32>,
    pub name: String,
    pub note: Option<String>,
    pub external_id: Option<String>,
}

impl From<&CalendarSpan> for SpanSnapshotV1 {
    fn from(span: &CalendarSpan) -> Self {
        Self {
            event_id: span.event_id.to_string(),
            category: category_for_kind(span.kind)
                .expect("availability spans always have a writable category"),
            first: span.first,
            last: span.last,
            availability: availability_name(span.availability).to_string(),
            cap_sec: span.cap_sec,
            name: span.name.clone(),
            note: span.note.clone(),
            external_id: span.external_id.clone(),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SpanWriteResultV1 {
    Saved {
        span: SpanSnapshotV1,
    },
    AlreadyThere,
    Changed {
        fresh: SpanSnapshotV1,
    },
    Stale {
        message: String,
        #[serde(default)]
        fresh: Option<SpanSnapshotV1>,
    },
    Gone,
    Removed,
    Unconfirmed {
        message: String,
        #[serde(default)]
        span: Option<SpanSnapshotV1>,
        #[serde(default)]
        pending_id: Option<String>,
        #[serde(default)]
        external_id: Option<String>,
    },
    NotThere,
    NotWritable {
        reason: String,
    },
    Refused {
        reason: String,
    },
    Failed {
        message: String,
    },
    Busy,
}

impl From<&SpanWriteResult> for SpanWriteResultV1 {
    fn from(result: &SpanWriteResult) -> Self {
        match result {
            SpanWriteResult::Saved { span } => Self::Saved {
                span: SpanSnapshotV1::from(span),
            },
            SpanWriteResult::AlreadyThere => Self::AlreadyThere,
            SpanWriteResult::Changed { fresh } => Self::Changed {
                fresh: SpanSnapshotV1::from(fresh),
            },
            SpanWriteResult::Stale { message, fresh } => Self::Stale {
                message: message.clone(),
                fresh: fresh.as_ref().map(SpanSnapshotV1::from),
            },
            SpanWriteResult::Gone => Self::Gone,
            SpanWriteResult::Removed => Self::Removed,
            SpanWriteResult::Unconfirmed {
                message,
                span,
                pending_id,
                external_id,
            } => Self::Unconfirmed {
                message: message.clone(),
                span: span.as_ref().map(SpanSnapshotV1::from),
                pending_id: pending_id.clone(),
                external_id: external_id.clone(),
            },
            SpanWriteResult::NotThere => Self::NotThere,
            SpanWriteResult::NotWritable { reason } => Self::NotWritable {
                reason: reason.clone(),
            },
            SpanWriteResult::Refused { reason } => Self::Refused {
                reason: reason.clone(),
            },
            SpanWriteResult::Failed { message } => Self::Failed {
                message: message.clone(),
            },
            SpanWriteResult::Busy => Self::Busy,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AvailabilityRecoveryAction {
    Check,
    Release,
}

#[derive(Clone, Debug, PartialEq)]
struct TicketPayload {
    owner_id: String,
    athlete_id: String,
    selection: SelectionCommitToken,
    today: NaiveDate,
    create: Option<CreateTicket>,
    existing: Option<ExistingTicket>,
}

#[derive(Clone, Debug, PartialEq)]
struct CreateTicket {
    intent_ref: CreateReportIntentRef,
    intent_id: String,
    uuid: String,
}

#[derive(Clone, Debug, PartialEq)]
struct ExistingTicket {
    checked_row_ref: CheckedSpanRowRef,
    shown: CalendarSpan,
}

#[derive(Clone, Debug, PartialEq)]
struct CheckedRow {
    owner_id: String,
    athlete_id: String,
    selection: SelectionCommitToken,
    today: NaiveDate,
    shown: CalendarSpan,
}

#[derive(Clone)]
struct JournalIntent<T> {
    intent: PendingIntent,
    detail: T,
}

pub struct AvailabilityService {
    session: Arc<dyn SelectedAthleteSession>,
    pending: Option<Arc<dyn AvailabilityPendingMutations>>,
    tickets: Mutex<BTreeMap<String, TicketPayload>>,
    checked_rows: Mutex<BTreeMap<String, CheckedRow>>,
}

impl AvailabilityService {
    pub fn new(session: Arc<dyn SelectedAthleteSession>) -> Self {
        Self {
            session,
            pending: None,
            tickets: Mutex::new(BTreeMap::new()),
            checked_rows: Mutex::new(BTreeMap::new()),
        }
    }

    pub fn with_pending_mutations(
        session: Arc<dyn SelectedAthleteSession>,
        pending: Arc<dyn AvailabilityPendingMutations>,
    ) -> Self {
        Self {
            session,
            pending: Some(pending),
            tickets: Mutex::new(BTreeMap::new()),
            checked_rows: Mutex::new(BTreeMap::new()),
        }
    }

    /// Issues the checked row authority consumed by an Existing editor target. This is the only
    /// input bridge from a live row into the editor; callers never promote an event ID themselves.
    pub async fn issue_checked_row(
        &self,
        today: NaiveDate,
        event_id: i64,
        first: NaiveDate,
        last: NaiveDate,
    ) -> Result<CheckedSpanRowRef, SpanEditorRefusal> {
        let athlete_id = self.session.selected_athlete_id();
        let selection = self.session.selection_commit_token();
        let events = self
            .read_events_around(&athlete_id, first, last)
            .await
            .map_err(|error| {
                SpanEditorRefusal::new("READ_FAILED", format!("{COULD_NOT_READ}{error}"))
            })?;
        if !self.selection_current(&selection) {
            return Err(SpanEditorRefusal::new(
                "FOREIGN_SELECTION",
                OTHER_SELECTED_ATHLETE,
            ));
        }
        let event = events
            .into_iter()
            .find(|event| event.id == event_id)
            .ok_or_else(|| SpanEditorRefusal::new("GONE", "The entry is gone."))?;
        let shown =
            event_span(&event).ok_or_else(|| SpanEditorRefusal::new("NOT_A_SPAN", NOT_A_SPAN))?;
        let checked_row_ref = CheckedSpanRowRef(opaque_id("span-row"));
        lock(&self.checked_rows).insert(
            checked_row_ref.as_str().to_string(),
            CheckedRow {
                owner_id: self.owner_id(),
                athlete_id,
                selection,
                today,
                shown,
            },
        );
        Ok(checked_row_ref)
    }

    /// Re-reads an existing row and issues a short-lived, server-bound editor ticket. This does
    /// not reserve or mutate anything.
    pub async fn open_span_editor(
        &self,
        today: NaiveDate,
        target: SpanEditorTarget,
    ) -> SpanEditorTicket {
        let athlete_id = self.session.selected_athlete_id();
        let selection = self.session.selection_commit_token();
        if !self.selection_current(&selection) {
            return refused_ticket(SpanEditorRefusal::new(
                "FOREIGN_SELECTION",
                OTHER_SELECTED_ATHLETE,
            ));
        }

        let ticket_ref = SpanEditorTicketRef(opaque_id("span-ticket"));
        match target {
            SpanEditorTarget::New {
                category,
                first,
                last,
            } => {
                let Some(fields) = initial_fields(category, first, last) else {
                    return refused_ticket(SpanEditorRefusal::new(
                        "INVALID_RANGE",
                        "The end date must be on or after the start date.",
                    ));
                };
                let uuid = canonical_uuid();
                let intent_ref = CreateReportIntentRef(opaque_id("span-intent"));
                let mut allowed = vec![SpanEditorAction::Create];
                if matches!(
                    category,
                    AvailabilityCategory::Sick | AvailabilityCategory::Injured
                ) {
                    allowed.push(SpanEditorAction::Report);
                }
                self.insert_ticket(
                    ticket_ref.clone(),
                    TicketPayload {
                        owner_id: self.owner_id(),
                        athlete_id,
                        selection,
                        today,
                        create: Some(CreateTicket {
                            intent_ref: intent_ref.clone(),
                            intent_id: intent_ref.as_str().to_string(),
                            uuid,
                        }),
                        existing: None,
                    },
                );
                SpanEditorTicket {
                    ticket_ref,
                    fields: Some(fields),
                    allowed_actions: allowed,
                    create_report_intent_ref: Some(intent_ref),
                    checked_row_ref: None,
                    refusal: None,
                }
            }
            SpanEditorTarget::Existing { checked_row_ref } => {
                let Some(checked) = lock(&self.checked_rows)
                    .get(checked_row_ref.as_str())
                    .cloned()
                else {
                    return refused_ticket(SpanEditorRefusal::new("INVALID_REF", INVALID_TICKET));
                };
                if checked.owner_id != self.owner_id()
                    || checked.selection != selection
                    || checked.athlete_id != athlete_id
                    || checked.today != today
                {
                    return refused_ticket(SpanEditorRefusal::new(
                        "FOREIGN_SELECTION",
                        OTHER_SELECTED_ATHLETE,
                    ));
                }
                let events = match self
                    .read_events_around(&athlete_id, checked.shown.first, checked.shown.last)
                    .await
                {
                    Ok(events) => events,
                    Err(error) => {
                        return refused_ticket(SpanEditorRefusal::new(
                            "READ_FAILED",
                            format!("{COULD_NOT_READ}{error}"),
                        ))
                    }
                };
                if !self.selection_current(&selection) {
                    return refused_ticket(SpanEditorRefusal::new(
                        "FOREIGN_SELECTION",
                        OTHER_SELECTED_ATHLETE,
                    ));
                }
                let Some(event) = events
                    .into_iter()
                    .find(|event| event.id == checked.shown.event_id)
                else {
                    return refused_ticket(SpanEditorRefusal::new("GONE", "The entry is gone."));
                };
                let Some(shown) = event_span(&event) else {
                    return refused_ticket(SpanEditorRefusal::new("NOT_A_SPAN", NOT_A_SPAN));
                };
                if shown != checked.shown {
                    return refused_ticket(SpanEditorRefusal::new("STALE_ROW", STALE_TICKET));
                }
                lock(&self.checked_rows).remove(checked_row_ref.as_str());
                let mut allowed = Vec::new();
                if shown.can_train_sports.as_ref().is_none_or(Vec::is_empty) {
                    allowed.push(SpanEditorAction::Edit);
                }
                allowed.push(SpanEditorAction::Delete);
                if is_active_injury_report(&shown) {
                    allowed.push(SpanEditorAction::Resolve);
                }
                self.insert_ticket(
                    ticket_ref.clone(),
                    TicketPayload {
                        owner_id: self.owner_id(),
                        athlete_id,
                        selection,
                        today,
                        create: None,
                        existing: Some(ExistingTicket {
                            checked_row_ref: checked_row_ref.clone(),
                            shown: shown.clone(),
                        }),
                    },
                );
                SpanEditorTicket {
                    ticket_ref,
                    fields: Some(fields_from_span(&shown)),
                    allowed_actions: allowed,
                    create_report_intent_ref: None,
                    checked_row_ref: Some(checked_row_ref),
                    refusal: None,
                }
            }
        }
    }

    pub async fn save_span(&self, operation: SpanSaveOperation) -> SpanWriteResult {
        let Some((ticket_ref, payload)) = self.ticket_for_save(&operation) else {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        };
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let Some(_permit) = self.session.writes().try_acquire(&payload.athlete_id) else {
            return SpanWriteResult::Busy;
        };
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let payload = self
            .take_ticket(&ticket_ref)
            .expect("a checked ticket remains bound while its athlete permit is held");
        match operation {
            SpanSaveOperation::Create { intent_ref, fields } => {
                let Some(create) = payload.create.as_ref() else {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                };
                if create.intent_ref != intent_ref {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                }
                self.create(&payload, create, fields, false).await
            }
            SpanSaveOperation::Report { intent_ref, fields } => {
                let Some(create) = payload.create.as_ref() else {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                };
                if create.intent_ref != intent_ref {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                }
                if !matches!(
                    fields.category,
                    AvailabilityCategory::Sick | AvailabilityCategory::Injured
                ) {
                    return SpanWriteResult::Refused {
                        reason: "An injury report must be a sick or injured span.".to_string(),
                    };
                }
                self.create(&payload, create, fields, true).await
            }
            SpanSaveOperation::Edit {
                checked_row_ref,
                fields,
            } => {
                let Some(existing) = payload.existing.as_ref() else {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                };
                if existing.checked_row_ref != checked_row_ref {
                    return SpanWriteResult::Refused {
                        reason: INVALID_TICKET.to_string(),
                    };
                }
                self.update(&payload, existing, fields).await
            }
        }
    }

    pub async fn delete_span(&self, checked_row_ref: CheckedSpanRowRef) -> SpanWriteResult {
        let Some((ticket_ref, payload)) = self.ticket_for_row(&checked_row_ref) else {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        };
        let Some(existing) = payload.existing.as_ref() else {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        };
        if existing.checked_row_ref != checked_row_ref {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        }
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let Some(_permit) = self.session.writes().try_acquire(&payload.athlete_id) else {
            return SpanWriteResult::Busy;
        };
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let payload = self
            .take_ticket(&ticket_ref)
            .expect("a checked ticket remains bound while its athlete permit is held");
        let existing = payload
            .existing
            .as_ref()
            .expect("the existing operation was checked");
        self.remove(&payload, existing).await
    }

    pub async fn resolve_span(
        &self,
        checked_row_ref: CheckedSpanRowRef,
        resolved_on: NaiveDate,
    ) -> SpanWriteResult {
        let Some((ticket_ref, payload)) = self.ticket_for_row(&checked_row_ref) else {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        };
        let Some(existing) = payload.existing.as_ref() else {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        };
        if existing.checked_row_ref != checked_row_ref {
            return SpanWriteResult::Refused {
                reason: INVALID_TICKET.to_string(),
            };
        }
        if !is_active_injury_report(&existing.shown) {
            return SpanWriteResult::Refused {
                reason: "Only an active injury report can be resolved here.".to_string(),
            };
        }
        if resolved_on < existing.shown.first || resolved_on > payload.today {
            return SpanWriteResult::Refused {
                reason: "Choose a return date between the report's first day and today."
                    .to_string(),
            };
        }
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let Some(_permit) = self.session.writes().try_acquire(&payload.athlete_id) else {
            return SpanWriteResult::Busy;
        };
        if payload.owner_id != self.owner_id() || !self.selection_current(&payload.selection) {
            return SpanWriteResult::Stale {
                message: STALE_TICKET.to_string(),
                fresh: None,
            };
        }
        let payload = self
            .take_ticket(&ticket_ref)
            .expect("a checked ticket remains bound while its athlete permit is held");
        let existing = payload
            .existing
            .as_ref()
            .expect("the existing operation was checked");
        let mut fields = fields_from_span(&existing.shown);
        fields.last = if let Some(day_before) = resolved_on.pred_opt() {
            day_before.max(fields.first)
        } else {
            fields.first
        };
        let resolved_external =
            resolved_injury_id(existing.shown.external_id.as_deref(), resolved_on);
        let Some(resolved_external) = resolved_external else {
            return SpanWriteResult::Refused {
                reason: "The report marker is not valid.".to_string(),
            };
        };
        self.update_existing(&payload, existing, fields, Some(resolved_external))
            .await
    }

    /// A read-only upstream recheck of an uncertain create. It never sends a create. If a pending
    /// intent exists, reconciliation can release it through the narrow seam.
    pub async fn recheck(
        &self,
        fields: SpanFields,
        athlete_id: &str,
        selection_epoch: i64,
        intent_id: Option<&str>,
        external_id: Option<&str>,
    ) -> SpanWriteResult {
        self.recheck_against(
            None,
            fields,
            athlete_id,
            selection_epoch,
            intent_id,
            external_id,
        )
        .await
    }

    async fn recheck_against(
        &self,
        expected: Option<&PendingIntent>,
        fields: SpanFields,
        athlete_id: &str,
        selection_epoch: i64,
        intent_id: Option<&str>,
        external_id: Option<&str>,
    ) -> SpanWriteResult {
        let token = self.selection_token(athlete_id, selection_epoch);
        if !self.selection_current(&token) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        let Some(_permit) = self.session.writes().try_acquire(athlete_id) else {
            return SpanWriteResult::Busy;
        };
        let fields = match fields.normalized() {
            Ok(fields) => fields,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        let pending = match self
            .find_create_pending(athlete_id, fields.first, fields.last, intent_id, &token)
            .await
        {
            Ok(pending) => pending,
            Err(error) => return SpanWriteResult::NotWritable { reason: error },
        };
        if expected.is_some_and(|expected| {
            pending
                .as_ref()
                .is_none_or(|pending| pending.intent != *expected)
        }) {
            return SpanWriteResult::Stale {
                message: "The pending create was replaced; review the current operation."
                    .to_string(),
                fresh: None,
            };
        }
        if let Some(pending) = pending.as_ref() {
            if pending.detail.fields != fields
                || intent_id.is_some_and(|value| value != pending.detail.intent_id)
            {
                return SpanWriteResult::NotWritable {
                    reason: PENDING_CREATE.to_string(),
                };
            }
            return self.reconcile_create(pending, false, &token).await;
        }

        let events = match self
            .read_events_around(athlete_id, fields.first, fields.last)
            .await
        {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        if !self.selection_current(&token) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        if let Some(external_id) = external_id {
            let matches: Vec<_> = events
                .iter()
                .filter(|event| event.external_id.as_deref() == Some(external_id))
                .collect();
            if let [found] = matches.as_slice() {
                return arrived(found, &fields);
            }
            if !matches.is_empty() {
                return SpanWriteResult::Unconfirmed {
                    message: PENDING_CREATE.to_string(),
                    span: None,
                    pending_id: None,
                    external_id: Some(external_id.to_string()),
                };
            }
        }
        match identical(&events, &fields) {
            Some(span) => SpanWriteResult::Saved { span },
            None => SpanWriteResult::NotThere,
        }
    }

    /// Explicitly accepts a checked-missing create as releasable. No upstream write is sent.
    pub async fn confirm_checked_missing_create(
        &self,
        fields: SpanFields,
        athlete_id: &str,
        selection_epoch: i64,
        intent_id: &str,
    ) -> SpanWriteResult {
        self.confirm_checked_missing_create_against(
            None,
            fields,
            athlete_id,
            selection_epoch,
            intent_id,
        )
        .await
    }

    async fn confirm_checked_missing_create_against(
        &self,
        expected: Option<&PendingIntent>,
        fields: SpanFields,
        athlete_id: &str,
        selection_epoch: i64,
        intent_id: &str,
    ) -> SpanWriteResult {
        if intent_id.trim().is_empty() {
            return SpanWriteResult::NotWritable {
                reason: MISSING_INTENT.to_string(),
            };
        }
        let token = self.selection_token(athlete_id, selection_epoch);
        if !self.selection_current(&token) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        let Some(_permit) = self.session.writes().try_acquire(athlete_id) else {
            return SpanWriteResult::Busy;
        };
        let fields = match fields.normalized() {
            Ok(fields) => fields,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        let pending = match self
            .find_create_pending(
                athlete_id,
                fields.first,
                fields.last,
                Some(intent_id),
                &token,
            )
            .await
        {
            Ok(Some(pending)) => pending,
            Ok(None) => {
                return SpanWriteResult::NotWritable {
                    reason: NO_PENDING_CREATE.to_string(),
                }
            }
            Err(error) => return SpanWriteResult::NotWritable { reason: error },
        };
        if expected.is_some_and(|expected| pending.intent != *expected) {
            return SpanWriteResult::Stale {
                message: "The pending create was replaced; review the current operation."
                    .to_string(),
                fresh: None,
            };
        }
        if pending.detail.fields != fields || pending.detail.intent_id != intent_id {
            return SpanWriteResult::NotWritable {
                reason: PENDING_CREATE.to_string(),
            };
        }
        self.reconcile_create(&pending, true, &token).await
    }

    /// Reconciles a pending edit/delete. The only mutation is release of the local pending intent.
    pub async fn confirm_checked_change(
        &self,
        athlete_id: &str,
        event_id: i64,
        selection_epoch: i64,
    ) -> SpanWriteResult {
        self.confirm_checked_change_against(None, athlete_id, event_id, selection_epoch)
            .await
    }

    async fn confirm_checked_change_against(
        &self,
        expected: Option<&PendingIntent>,
        athlete_id: &str,
        event_id: i64,
        selection_epoch: i64,
    ) -> SpanWriteResult {
        let token = self.selection_token(athlete_id, selection_epoch);
        if !self.selection_current(&token) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        let Some(_permit) = self.session.writes().try_acquire(athlete_id) else {
            return SpanWriteResult::Busy;
        };
        let pending = match self.find_change_pending(athlete_id, event_id).await {
            Ok(Some(pending)) => pending,
            Ok(None) => {
                return SpanWriteResult::NotWritable {
                    reason: NO_PENDING_CHANGE.to_string(),
                }
            }
            Err(error) => return SpanWriteResult::NotWritable { reason: error },
        };
        if expected.is_some_and(|expected| pending.intent != *expected) {
            return SpanWriteResult::Stale {
                message: "The pending change was replaced; review the current operation."
                    .to_string(),
                fresh: None,
            };
        }
        let first = pending
            .detail
            .fields
            .as_ref()
            .map_or(pending.detail.shown.fields.first, |fields| {
                fields.first.min(pending.detail.shown.fields.first)
            });
        let last = pending
            .detail
            .fields
            .as_ref()
            .map_or(pending.detail.shown.fields.last, |fields| {
                fields.last.max(pending.detail.shown.fields.last)
            });
        let events = match self.read_events_around(athlete_id, first, last).await {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        if !self.selection_current(&token) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        let found = events.iter().find(|event| event.id == event_id);
        let span = found.and_then(event_span);
        if !self.finish_pending(&pending.intent).await {
            return SpanWriteResult::Unconfirmed {
                message: PENDING_CHANGE.to_string(),
                span,
                pending_id: Some(pending.intent.id.clone()),
                external_id: pending.detail.shown.external_id,
            };
        }
        match (found, span, pending.detail.fields.as_ref()) {
            (None, _, None) => SpanWriteResult::Removed,
            (None, _, Some(_)) => SpanWriteResult::Gone,
            (Some(_), None, _) => SpanWriteResult::NotWritable {
                reason: NOT_A_SPAN.to_string(),
            },
            (Some(_), Some(span), Some(fields)) if same_fields(&span, fields) => {
                SpanWriteResult::Saved { span }
            }
            (Some(_), Some(span), _) => SpanWriteResult::Changed { fresh: span },
        }
    }

    /// Read-only dispatch for the exact durable operation. Recovery never sends an upstream write.
    pub async fn recover_intent(
        &self,
        intent: &PendingIntent,
        action: AvailabilityRecoveryAction,
    ) -> SpanWriteResult {
        let epoch = self.session.selection_epoch();
        match intent.operation.as_str() {
            AVAILABILITY_CREATE_OPERATION => {
                let detail = match serde_json::from_value::<AvailabilityCreatePendingDetailV1>(
                    intent.details.clone(),
                ) {
                    Ok(detail) => detail,
                    Err(_) => {
                        return SpanWriteResult::Refused {
                            reason: "The pending create intent is invalid.".to_string(),
                        }
                    }
                };
                if let Err(error) = validate_pending_intent(intent, &detail.resources()) {
                    return SpanWriteResult::Refused { reason: error };
                }
                if let Err(error) = validate_create_detail(&detail) {
                    return SpanWriteResult::Refused { reason: error };
                }
                if detail.athlete_id != self.session.selected_athlete_id() {
                    return stale_result(OTHER_SELECTED_ATHLETE, None);
                }
                match action {
                    AvailabilityRecoveryAction::Check => {
                        self.recheck_against(
                            Some(intent),
                            detail.fields,
                            &detail.athlete_id,
                            epoch,
                            Some(&detail.intent_id),
                            Some(&detail.external_id),
                        )
                        .await
                    }
                    AvailabilityRecoveryAction::Release => {
                        self.confirm_checked_missing_create_against(
                            Some(intent),
                            detail.fields,
                            &detail.athlete_id,
                            epoch,
                            &detail.intent_id,
                        )
                        .await
                    }
                }
            }
            AVAILABILITY_CHANGE_OPERATION => {
                let detail = match serde_json::from_value::<AvailabilityChangePendingDetailV1>(
                    intent.details.clone(),
                ) {
                    Ok(detail) => detail,
                    Err(_) => {
                        return SpanWriteResult::Refused {
                            reason: "The pending change intent is invalid.".to_string(),
                        }
                    }
                };
                if let Err(error) = validate_pending_intent(intent, &detail.resources()) {
                    return SpanWriteResult::Refused { reason: error };
                }
                if let Err(error) = validate_change_detail(&detail) {
                    return SpanWriteResult::Refused { reason: error };
                }
                if detail.athlete_id != self.session.selected_athlete_id() {
                    return stale_result(OTHER_SELECTED_ATHLETE, None);
                }
                self.confirm_checked_change_against(
                    Some(intent),
                    &detail.athlete_id,
                    detail.shown.event_id,
                    epoch,
                )
                .await
            }
            _ => SpanWriteResult::Refused {
                reason: "This pending operation is not an availability write.".to_string(),
            },
        }
    }

    async fn create(
        &self,
        payload: &TicketPayload,
        ticket: &CreateTicket,
        fields: SpanFields,
        report: bool,
    ) -> SpanWriteResult {
        let fields = match fields.normalized() {
            Ok(fields) => fields,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        if report && fields.first > payload.today {
            return SpanWriteResult::Refused {
                reason: "An injury report cannot start after today.".to_string(),
            };
        }
        let external_id = if report {
            InjuryReportMarker::active(&ticket.uuid)
                .expect("the reserved report identity is canonical")
                .external_id()
        } else {
            AppSpanMarker::new(&ticket.uuid)
                .expect("the reserved span identity is canonical")
                .external_id()
        };
        let events = match self
            .read_events(&payload.athlete_id, fields.first, fields.last)
            .await
        {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        if !self.selection_current(&payload.selection) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        if events.iter().filter_map(event_span).any(|span| {
            span.external_id.as_deref() == Some(external_id.as_str())
                || (same_fields(&span, &fields) && (!report || is_active_injury_report(&span)))
        }) {
            return SpanWriteResult::AlreadyThere;
        }
        if has_overlap(&events, fields.first, fields.last) {
            return SpanWriteResult::Refused {
                reason: "Another time-off entry overlaps these days.".to_string(),
            };
        }
        let detail = AvailabilityCreatePendingDetailV1 {
            schema_version: AVAILABILITY_DETAIL_SCHEMA,
            athlete_id: payload.athlete_id.clone(),
            intent_id: ticket.intent_id.clone(),
            fields: fields.clone(),
            external_id: external_id.clone(),
            progress: None,
        };
        let mut pending = match self.begin_create(detail.clone()).await {
            Ok(pending) => pending,
            Err(reason) => return SpanWriteResult::NotWritable { reason },
        };
        if !self.selection_current(&payload.selection) {
            if let Some(pending) = pending.as_ref() {
                if !self.finish_pending(&pending.intent).await {
                    return SpanWriteResult::Unconfirmed {
                        message: PENDING_CREATE.to_string(),
                        span: None,
                        pending_id: Some(pending.intent.id.clone()),
                        external_id: Some(external_id),
                    };
                }
            }
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        if !self.advance_pending(&mut pending, "sending").await {
            return SpanWriteResult::NotWritable {
                reason: PENDING_CREATE.to_string(),
            };
        }
        let body = match availability_body(&fields, false, Some(external_id.clone())) {
            Ok(body) => body,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        let existing: BTreeSet<i64> = events.iter().map(|event| event.id).collect();
        let pending_for_work = pending.clone();
        let write_fields = fields.clone();
        let write_external_id = external_id.clone();
        let result = self
            .guarded_write(
                &pending,
                Box::pin(async move {
                    let written = match self
                        .session
                        .client()
                        .create_availability_event(&payload.athlete_id, &body, &existing)
                        .await
                    {
                        Ok(written) => written,
                        Err(error) => {
                            return self.create_failure(
                                payload,
                                pending_for_work.as_ref(),
                                write_external_id,
                                write_fields,
                                error,
                            );
                        }
                    };
                    let result = self
                        .read_back(
                            &payload.athlete_id,
                            &written,
                            &write_fields,
                            write_fields.first,
                            write_fields.last,
                            Some(write_external_id.clone()),
                        )
                        .await;
                    with_create_identity(result, pending_for_work.as_ref(), Some(write_external_id))
                }),
            )
            .await;
        let result = match result {
            Ok(result) => result,
            Err(_) => SpanWriteResult::Unconfirmed {
                message: PENDING_CREATE.to_string(),
                span: None,
                pending_id: pending.as_ref().map(|pending| pending.intent.id.clone()),
                external_id: Some(external_id.clone()),
            },
        };
        result
    }

    async fn update(
        &self,
        payload: &TicketPayload,
        existing: &ExistingTicket,
        fields: SpanFields,
    ) -> SpanWriteResult {
        self.update_existing(
            payload,
            existing,
            fields,
            existing.shown.external_id.clone(),
        )
        .await
    }

    async fn update_existing(
        &self,
        payload: &TicketPayload,
        existing: &ExistingTicket,
        fields: SpanFields,
        external_id: Option<String>,
    ) -> SpanWriteResult {
        if !existing
            .shown
            .can_train_sports
            .as_ref()
            .is_none_or(Vec::is_empty)
        {
            return SpanWriteResult::NotWritable {
                reason: SPORT_LIMITS.to_string(),
            };
        }
        let fields = match fields.normalized() {
            Ok(fields) => fields,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        let first = existing.shown.first.min(fields.first);
        let last = existing.shown.last.max(fields.last);
        let events = match self
            .read_events_around(&payload.athlete_id, first, last)
            .await
        {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        let Some(check) = unchanged(&events, &existing.shown, true, existing.shown.event_id) else {
            if events
                .iter()
                .find(|event| event.id == existing.shown.event_id)
                .and_then(event_span)
                .is_some_and(|fresh| same_fields(&fresh, &fields))
            {
                return SpanWriteResult::AlreadyThere;
            }
            return SpanWriteResult::Gone;
        };
        if let Some(result) = check {
            return result;
        }
        if !self.selection_current(&payload.selection) {
            return stale_result(OTHER_SELECTED_ATHLETE, Some(existing.shown.clone()));
        }
        if has_other_overlap(&events, existing.shown.event_id, fields.first, fields.last) {
            return SpanWriteResult::Refused {
                reason: "Another time-off entry overlaps these days.".to_string(),
            };
        }
        let expected_external = external_id.clone();
        let detail = AvailabilityChangePendingDetailV1 {
            schema_version: AVAILABILITY_DETAIL_SCHEMA,
            athlete_id: payload.athlete_id.clone(),
            id: opaque_id("span-change"),
            shown: snapshot(&existing.shown),
            fields: Some(fields.clone()),
            progress: None,
        };
        let mut pending = match self.begin_change(detail).await {
            Ok(pending) => pending,
            Err(reason) => return SpanWriteResult::NotWritable { reason },
        };
        if !self.selection_current(&payload.selection) {
            if let Some(pending) = pending.as_ref() {
                if !self.finish_pending(&pending.intent).await {
                    return SpanWriteResult::Unconfirmed {
                        message: PENDING_CHANGE.to_string(),
                        span: Some(existing.shown.clone()),
                        pending_id: Some(pending.intent.id.clone()),
                        external_id: existing.shown.external_id.clone(),
                    };
                }
            }
            return stale_result(OTHER_SELECTED_ATHLETE, Some(existing.shown.clone()));
        }
        if !self.advance_pending(&mut pending, "sending").await {
            return SpanWriteResult::NotWritable {
                reason: PENDING_CHANGE.to_string(),
            };
        }
        let body = match availability_body(&fields, true, expected_external.clone()) {
            Ok(body) => body,
            Err(reason) => return SpanWriteResult::Refused { reason },
        };
        let pending_for_work = pending.clone();
        let write_fields = fields.clone();
        let work_external = expected_external.clone();
        let result = self
            .guarded_write(
                &pending,
                Box::pin(async move {
                    let written = match self
                        .session
                        .client()
                        .update_availability_event(
                            &payload.athlete_id,
                            existing.shown.event_id,
                            &body,
                        )
                        .await
                    {
                        Ok(written) => written,
                        Err(error) => {
                            if pending_for_work.is_some() || error.write_outcome_uncertain {
                                return SpanWriteResult::Unconfirmed {
                                    message: format!("{PENDING_CHANGE} {error}"),
                                    span: Some(existing.shown.clone()),
                                    pending_id: pending_for_work
                                        .as_ref()
                                        .map(|pending| pending.intent.id.clone()),
                                    external_id: existing.shown.external_id.clone(),
                                };
                            }
                            return SpanWriteResult::Failed {
                                message: format!("{COULD_NOT_SAVE}{error}"),
                            };
                        }
                    };
                    if written.id != existing.shown.event_id {
                        return SpanWriteResult::Unconfirmed {
                            message: PENDING_CHANGE.to_string(),
                            span: Some(existing.shown.clone()),
                            pending_id: pending_for_work
                                .as_ref()
                                .map(|pending| pending.intent.id.clone()),
                            external_id: work_external,
                        };
                    }
                    let result = self
                        .read_back(
                            &payload.athlete_id,
                            &written,
                            &write_fields,
                            first,
                            last,
                            work_external.clone(),
                        )
                        .await;
                    with_change_identity(
                        result,
                        pending_for_work.as_ref(),
                        work_external.or_else(|| existing.shown.external_id.clone()),
                    )
                }),
            )
            .await;
        let result = match result {
            Ok(result) => result,
            Err(_) => SpanWriteResult::Unconfirmed {
                message: PENDING_CHANGE.to_string(),
                span: Some(existing.shown.clone()),
                pending_id: pending.as_ref().map(|pending| pending.intent.id.clone()),
                external_id: expected_external.clone(),
            },
        };
        result
    }

    async fn remove(&self, payload: &TicketPayload, existing: &ExistingTicket) -> SpanWriteResult {
        let events = match self
            .read_events_around(
                &payload.athlete_id,
                existing.shown.first,
                existing.shown.last,
            )
            .await
        {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        let Some(check) = unchanged(&events, &existing.shown, false, existing.shown.event_id)
        else {
            return SpanWriteResult::Gone;
        };
        if let Some(result) = check {
            return result;
        }
        if !self.selection_current(&payload.selection) {
            return stale_result(OTHER_SELECTED_ATHLETE, Some(existing.shown.clone()));
        }
        let detail = AvailabilityChangePendingDetailV1 {
            schema_version: AVAILABILITY_DETAIL_SCHEMA,
            athlete_id: payload.athlete_id.clone(),
            id: opaque_id("span-change"),
            shown: snapshot(&existing.shown),
            fields: None,
            progress: None,
        };
        let mut pending = match self.begin_change(detail).await {
            Ok(pending) => pending,
            Err(reason) => return SpanWriteResult::NotWritable { reason },
        };
        if !self.selection_current(&payload.selection) {
            if let Some(pending) = pending.as_ref() {
                if !self.finish_pending(&pending.intent).await {
                    return SpanWriteResult::Unconfirmed {
                        message: PENDING_CHANGE.to_string(),
                        span: Some(existing.shown.clone()),
                        pending_id: Some(pending.intent.id.clone()),
                        external_id: existing.shown.external_id.clone(),
                    };
                }
            }
            return stale_result(OTHER_SELECTED_ATHLETE, Some(existing.shown.clone()));
        }
        if !self.advance_pending(&mut pending, "sending").await {
            return SpanWriteResult::NotWritable {
                reason: PENDING_CHANGE.to_string(),
            };
        }
        let pending_for_work = pending.clone();
        let result = self
            .guarded_write(
                &pending,
                Box::pin(async move {
                    let failed = match self
                        .session
                        .client()
                        .delete_event(&payload.athlete_id, existing.shown.event_id)
                        .await
                    {
                        Ok(()) => None,
                        Err(error)
                            if pending_for_work.is_some() || error.write_outcome_uncertain =>
                        {
                            return SpanWriteResult::Unconfirmed {
                                message: format!("{PENDING_CHANGE} {error}"),
                                span: Some(existing.shown.clone()),
                                pending_id: pending_for_work
                                    .as_ref()
                                    .map(|pending| pending.intent.id.clone()),
                                external_id: existing.shown.external_id.clone(),
                            }
                        }
                        Err(error) => Some(error),
                    };
                    let there = match self
                        .read_events_around(
                            &payload.athlete_id,
                            existing.shown.first,
                            existing.shown.last,
                        )
                        .await
                    {
                        Ok(events) => events
                            .into_iter()
                            .any(|event| event.id == existing.shown.event_id),
                        Err(error) => {
                            if pending_for_work.is_some() {
                                return SpanWriteResult::Unconfirmed {
                                    message: PENDING_CHANGE.to_string(),
                                    span: Some(existing.shown.clone()),
                                    pending_id: pending_for_work
                                        .as_ref()
                                        .map(|pending| pending.intent.id.clone()),
                                    external_id: existing.shown.external_id.clone(),
                                };
                            }
                            return match failed {
                                Some(failed) => SpanWriteResult::Failed {
                                    message: format!("{COULD_NOT_REMOVE}{failed}"),
                                },
                                None => SpanWriteResult::Unconfirmed {
                                    message: format!("{NOT_CHECKED}{error}"),
                                    span: Some(existing.shown.clone()),
                                    pending_id: None,
                                    external_id: existing.shown.external_id.clone(),
                                },
                            };
                        }
                    };
                    if !there {
                        return SpanWriteResult::Removed;
                    }
                    if let Some(failed) = failed {
                        SpanWriteResult::Failed {
                            message: format!("{COULD_NOT_REMOVE}{failed}"),
                        }
                    } else if pending_for_work.is_some() {
                        SpanWriteResult::Unconfirmed {
                            message: PENDING_CHANGE.to_string(),
                            span: Some(existing.shown.clone()),
                            pending_id: pending_for_work.map(|pending| pending.intent.id),
                            external_id: existing.shown.external_id.clone(),
                        }
                    } else {
                        SpanWriteResult::Failed {
                            message: STILL_THERE.to_string(),
                        }
                    }
                }),
            )
            .await;
        let result = match result {
            Ok(result) => result,
            Err(_) => SpanWriteResult::Unconfirmed {
                message: PENDING_CHANGE.to_string(),
                span: Some(existing.shown.clone()),
                pending_id: pending.as_ref().map(|pending| pending.intent.id.clone()),
                external_id: existing.shown.external_id.clone(),
            },
        };
        result
    }

    async fn read_back(
        &self,
        athlete_id: &str,
        written: &EventDto,
        fields: &SpanFields,
        first: NaiveDate,
        last: NaiveDate,
        expected_external: Option<String>,
    ) -> SpanWriteResult {
        let answered = event_span(written);
        let first = answered
            .as_ref()
            .map_or(first, |span| first.min(span.first));
        let last = answered.as_ref().map_or(last, |span| last.max(span.last));
        let events = match self.read_events_around(athlete_id, first, last).await {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Unconfirmed {
                    message: format!("{NOT_CHECKED_SAVE}{error}"),
                    span: answered,
                    pending_id: None,
                    external_id: expected_external,
                }
            }
        };
        let Some(event) = events.iter().find(|event| event.id == written.id) else {
            return SpanWriteResult::Unconfirmed {
                message: NOT_FOUND_BACK.to_string(),
                span: answered,
                pending_id: None,
                external_id: expected_external,
            };
        };
        let span = event_span(event);
        let differs = match span.as_ref() {
            Some(span) => differences(span, fields, expected_external.as_deref()),
            None => vec!["type".to_string()],
        };
        if let Some(span) = span {
            if differs.is_empty() {
                return SpanWriteResult::Saved { span };
            }
            return SpanWriteResult::Unconfirmed {
                message: format!("{DIFFERS}{}.", differs.join(", ")),
                span: Some(span),
                pending_id: None,
                external_id: expected_external,
            };
        }
        SpanWriteResult::Unconfirmed {
            message: format!("{DIFFERS}{}.", differs.join(", ")),
            span: answered,
            pending_id: None,
            external_id: expected_external,
        }
    }

    async fn read_events(
        &self,
        athlete_id: &str,
        first: NaiveDate,
        last: NaiveDate,
    ) -> Result<Vec<EventDto>, IntervalsApiException> {
        self.session
            .client()
            .get_events(
                athlete_id,
                &first.to_string(),
                &last.to_string(),
                &BTreeSet::new(),
            )
            .await
    }

    async fn read_events_around(
        &self,
        athlete_id: &str,
        first: NaiveDate,
        last: NaiveDate,
    ) -> Result<Vec<EventDto>, IntervalsApiException> {
        let margin = Duration::days(READ_LOOKBACK_DAYS);
        let Some(from) = first.checked_sub_signed(margin) else {
            return self.read_events(athlete_id, NaiveDate::MIN, last).await;
        };
        let to = last.checked_add_signed(margin).unwrap_or(NaiveDate::MAX);
        self.read_events(athlete_id, from, to).await
    }

    async fn begin_create(
        &self,
        detail: AvailabilityCreatePendingDetailV1,
    ) -> Result<Option<JournalIntent<AvailabilityCreatePendingDetailV1>>, String> {
        let Some(journal) = self.pending.as_ref() else {
            return Ok(None);
        };
        let intent = availability_create_pending_intent(detail.clone())?;
        match journal.begin(&intent).await {
            Ok(true) => Ok(Some(JournalIntent { intent, detail })),
            Ok(false) => Err(PENDING_CREATE.to_string()),
            Err(error) => Err(error.message),
        }
    }

    async fn begin_change(
        &self,
        detail: AvailabilityChangePendingDetailV1,
    ) -> Result<Option<JournalIntent<AvailabilityChangePendingDetailV1>>, String> {
        let Some(journal) = self.pending.as_ref() else {
            return Ok(None);
        };
        let intent = availability_change_pending_intent(detail.clone())?;
        match journal.begin(&intent).await {
            Ok(true) => Ok(Some(JournalIntent { intent, detail })),
            Ok(false) => Err(PENDING_CHANGE.to_string()),
            Err(error) => Err(error.message),
        }
    }

    async fn finish_pending(&self, intent: &PendingIntent) -> bool {
        match self.pending.as_ref() {
            Some(journal) => journal.finish(intent).await.unwrap_or(false),
            None => true,
        }
    }

    async fn advance_pending<T>(
        &self,
        pending: &mut Option<JournalIntent<T>>,
        progress: &str,
    ) -> bool
    where
        T: Clone,
    {
        let Some(current) = pending.as_ref() else {
            return true;
        };
        let Some(journal) = self.pending.as_ref() else {
            return true;
        };
        let advanced = journal
            .advance(&current.intent, Value::String(progress.to_string()))
            .await;
        match advanced {
            Ok(Some(intent)) => {
                pending
                    .as_mut()
                    .expect("the pending intent is present")
                    .intent = intent;
                true
            }
            Ok(None) | Err(_) => false,
        }
    }

    async fn guarded_write<T>(
        &self,
        pending: &Option<JournalIntent<T>>,
        work: BoxFuture<'_, SpanWriteResult>,
    ) -> Result<SpanWriteResult, SpanRecoveryError> {
        match (pending.as_ref(), self.pending.as_ref()) {
            (Some(pending), Some(journal)) => journal.with_pending(&pending.intent, work).await,
            _ => Ok(work.await),
        }
    }

    async fn find_create_pending(
        &self,
        athlete_id: &str,
        first: NaiveDate,
        last: NaiveDate,
        intent_id: Option<&str>,
        _selection: &SelectionCommitToken,
    ) -> Result<Option<JournalIntent<AvailabilityCreatePendingDetailV1>>, String> {
        let Some(journal) = self.pending.as_ref() else {
            return Ok(None);
        };
        let intents = journal
            .pending(athlete_id)
            .await
            .map_err(|error| error.message)?;
        let mut requested = vec![write_reservations::availability_span(
            athlete_id, first, last,
        )];
        if let Some(intent_id) = intent_id {
            requested.push(write_reservations::event_intent(athlete_id, intent_id));
        }
        let requested = ResourceSet::new(requested);
        let mut found = Vec::new();
        for intent in intents {
            if !resources_conflict(&intent.resources, &requested) {
                continue;
            }
            if intent.operation != AVAILABILITY_CREATE_OPERATION {
                return Err(PENDING_ON_THESE_DAYS.to_string());
            }
            let detail: AvailabilityCreatePendingDetailV1 =
                serde_json::from_value(intent.details.clone())
                    .map_err(|_| "The saved create intent is invalid.".to_string())?;
            validate_pending_intent(&intent, &detail.resources())
                .map_err(|_| "The saved create intent is invalid.".to_string())?;
            validate_create_detail(&detail)?;
            if detail.athlete_id != athlete_id {
                return Err(PENDING_ON_THESE_DAYS.to_string());
            }
            found.push(JournalIntent { intent, detail });
        }
        if found.len() > 1 {
            return Err(PENDING_ON_THESE_DAYS.to_string());
        }
        Ok(found.pop())
    }

    async fn find_change_pending(
        &self,
        athlete_id: &str,
        event_id: i64,
    ) -> Result<Option<JournalIntent<AvailabilityChangePendingDetailV1>>, String> {
        let Some(journal) = self.pending.as_ref() else {
            return Ok(None);
        };
        let intents = journal
            .pending(athlete_id)
            .await
            .map_err(|error| error.message)?;
        let requested = write_reservations::calendar_event(athlete_id, event_id);
        let mut found = Vec::new();
        for intent in intents {
            if !intent
                .resources
                .iter()
                .any(|resource| write_reservations::conflicts(resource, &requested))
            {
                continue;
            }
            if intent.operation != AVAILABILITY_CHANGE_OPERATION {
                return Err(PENDING_ON_THESE_DAYS.to_string());
            }
            let detail: AvailabilityChangePendingDetailV1 =
                serde_json::from_value(intent.details.clone())
                    .map_err(|_| "The saved change intent is invalid.".to_string())?;
            validate_pending_intent(&intent, &detail.resources())
                .map_err(|_| "The saved change intent is invalid.".to_string())?;
            validate_change_detail(&detail)?;
            if detail.athlete_id != athlete_id || detail.shown.event_id != event_id {
                return Err(PENDING_ON_THESE_DAYS.to_string());
            }
            found.push(JournalIntent { intent, detail });
        }
        if found.len() > 1 {
            return Err(PENDING_ON_THESE_DAYS.to_string());
        }
        Ok(found.pop())
    }

    async fn reconcile_create(
        &self,
        pending: &JournalIntent<AvailabilityCreatePendingDetailV1>,
        allow_missing: bool,
        selection: &SelectionCommitToken,
    ) -> SpanWriteResult {
        let fields = &pending.detail.fields;
        let events = match self
            .read_events_around(&pending.detail.athlete_id, fields.first, fields.last)
            .await
        {
            Ok(events) => events,
            Err(error) => {
                return SpanWriteResult::Failed {
                    message: format!("{COULD_NOT_READ}{error}"),
                }
            }
        };
        if !self.selection_current(selection) {
            return stale_result(OTHER_SELECTED_ATHLETE, None);
        }
        let matches: Vec<_> = events
            .iter()
            .filter(|event| event.external_id.as_deref() == Some(&pending.detail.external_id))
            .collect();
        let span = matches.iter().filter_map(|event| event_span(event)).next();
        if let [found] = matches.as_slice() {
            let result = arrived(found, fields);
            if matches!(
                &result,
                SpanWriteResult::Saved { .. } | SpanWriteResult::Changed { .. }
            ) && !self.finish_pending(&pending.intent).await
            {
                return SpanWriteResult::Unconfirmed {
                    message: PENDING_CREATE.to_string(),
                    span,
                    pending_id: Some(pending.intent.id.clone()),
                    external_id: Some(pending.detail.external_id.clone()),
                };
            }
            return result;
        }
        if !matches.is_empty() || !allow_missing {
            return SpanWriteResult::Unconfirmed {
                message: PENDING_CREATE.to_string(),
                span: None,
                pending_id: Some(pending.intent.id.clone()),
                external_id: Some(pending.detail.external_id.clone()),
            };
        }
        if self.finish_pending(&pending.intent).await {
            SpanWriteResult::NotThere
        } else {
            SpanWriteResult::Unconfirmed {
                message: PENDING_CREATE.to_string(),
                span: None,
                pending_id: Some(pending.intent.id.clone()),
                external_id: Some(pending.detail.external_id.clone()),
            }
        }
    }

    fn create_failure(
        &self,
        payload: &TicketPayload,
        pending: Option<&JournalIntent<AvailabilityCreatePendingDetailV1>>,
        external_id: String,
        _fields: SpanFields,
        error: IntervalsApiException,
    ) -> SpanWriteResult {
        if pending.is_some() || error.write_outcome_uncertain {
            SpanWriteResult::Unconfirmed {
                message: format!("{PENDING_CREATE} {error}"),
                span: None,
                pending_id: pending.map(|pending| pending.intent.id.clone()),
                external_id: Some(external_id),
            }
        } else {
            let _ = payload;
            SpanWriteResult::Failed {
                message: format!("{COULD_NOT_SAVE}{error}"),
            }
        }
    }

    fn selection_token(&self, athlete_id: &str, epoch: i64) -> SelectionCommitToken {
        SelectionCommitToken {
            athlete_id: athlete_id.to_string(),
            epoch,
        }
    }

    fn selection_current(&self, token: &SelectionCommitToken) -> bool {
        self.session.is_selection_current(token)
    }

    fn owner_id(&self) -> String {
        self.session
            .selection_snapshot()
            .athlete_ids
            .into_iter()
            .next()
            .unwrap_or_default()
    }

    fn ticket_for_save(
        &self,
        operation: &SpanSaveOperation,
    ) -> Option<(SpanEditorTicketRef, TicketPayload)> {
        let tickets = lock(&self.tickets);
        tickets.iter().find_map(|(reference, payload)| {
            let matches = match operation {
                SpanSaveOperation::Create { intent_ref, .. }
                | SpanSaveOperation::Report { intent_ref, .. } => payload
                    .create
                    .as_ref()
                    .is_some_and(|create| create.intent_ref == *intent_ref),
                SpanSaveOperation::Edit {
                    checked_row_ref, ..
                } => payload
                    .existing
                    .as_ref()
                    .is_some_and(|existing| existing.checked_row_ref == *checked_row_ref),
            };
            matches.then(|| (SpanEditorTicketRef(reference.clone()), payload.clone()))
        })
    }

    fn ticket_for_row(
        &self,
        checked_row_ref: &CheckedSpanRowRef,
    ) -> Option<(SpanEditorTicketRef, TicketPayload)> {
        let tickets = lock(&self.tickets);
        tickets.iter().find_map(|(reference, payload)| {
            payload
                .existing
                .as_ref()
                .is_some_and(|existing| &existing.checked_row_ref == checked_row_ref)
                .then(|| (SpanEditorTicketRef(reference.clone()), payload.clone()))
        })
    }

    fn take_ticket(&self, reference: &SpanEditorTicketRef) -> Option<TicketPayload> {
        lock(&self.tickets).remove(reference.as_str())
    }

    fn insert_ticket(&self, reference: SpanEditorTicketRef, payload: TicketPayload) {
        let inserted = lock(&self.tickets).insert(reference.0, payload);
        debug_assert!(inserted.is_none(), "ticket identities must be unique");
    }
}

fn initial_fields(
    category: AvailabilityCategory,
    first: NaiveDate,
    last: NaiveDate,
) -> Option<SpanFields> {
    if first > last {
        return None;
    }
    Some(SpanFields {
        category,
        first,
        last,
        availability: Availability::Unavailable,
        cap_sec: None,
        name: match category {
            AvailabilityCategory::Sick => "Sick".to_string(),
            AvailabilityCategory::Injured => "Injured".to_string(),
            AvailabilityCategory::Holiday => "Holiday".to_string(),
        },
        note: None,
    })
}

fn fields_from_span(span: &CalendarSpan) -> SpanFields {
    SpanFields {
        category: match span.kind {
            SpanKind::Sick => AvailabilityCategory::Sick,
            SpanKind::Injured => AvailabilityCategory::Injured,
            SpanKind::Holiday => AvailabilityCategory::Holiday,
            SpanKind::Away => AvailabilityCategory::Holiday,
        },
        first: span.first,
        last: span.last,
        availability: span.availability,
        cap_sec: span.cap_sec,
        name: span.name.trim().to_string(),
        note: span
            .note
            .as_deref()
            .map(str::trim)
            .filter(|note| !note.is_empty())
            .map(str::to_string),
    }
}

fn snapshot(span: &CalendarSpan) -> PendingSpanSnapshotV1 {
    PendingSpanSnapshotV1 {
        event_id: span.event_id,
        fields: fields_from_span(span),
        can_train_sports: span.can_train_sports.clone(),
        external_id: span.external_id.clone(),
    }
}

fn event_span(event: &EventDto) -> Option<CalendarSpan> {
    let mapped = dto_mapping::event(event).ok()?;
    EventSpans::spans(&[mapped]).into_iter().next()
}

fn arrived(event: &EventDto, fields: &SpanFields) -> SpanWriteResult {
    if let Some(span) = identical(std::slice::from_ref(event), fields) {
        return SpanWriteResult::Saved { span };
    }
    match event_span(event) {
        Some(fresh) => SpanWriteResult::Changed { fresh },
        None => SpanWriteResult::NotWritable {
            reason: FOUND_NOT_A_SPAN.to_string(),
        },
    }
}

fn identical(events: &[EventDto], fields: &SpanFields) -> Option<CalendarSpan> {
    events
        .iter()
        .filter_map(event_span)
        .find(|span| span.name == fields.name && differences(span, fields, None).is_empty())
}

fn differences(
    span: &CalendarSpan,
    fields: &SpanFields,
    expected_external: Option<&str>,
) -> Vec<String> {
    let mut differs = Vec::new();
    if category_for_kind(span.kind) != Some(fields.category) {
        differs.push("type".to_string());
    }
    if span.first != fields.first || span.last != fields.last {
        differs.push("dates".to_string());
    }
    if span.name != fields.name {
        differs.push("name".to_string());
    }
    if span.availability != fields.availability {
        differs.push("availability".to_string());
    }
    if fields.availability == Availability::Limited && span.cap_sec != fields.cap() {
        differs.push("cap".to_string());
    }
    if span.note.as_deref().map(str::trim).unwrap_or("") != fields.note.as_deref().unwrap_or("") {
        differs.push("note".to_string());
    }
    if expected_external.is_some_and(|expected| span.external_id.as_deref() != Some(expected)) {
        differs.push("write identity".to_string());
    }
    differs
}

fn same_fields(span: &CalendarSpan, fields: &SpanFields) -> bool {
    differences(span, fields, None).is_empty()
}

fn unchanged(
    events: &[EventDto],
    shown: &CalendarSpan,
    editing: bool,
    event_id: i64,
) -> Option<Option<SpanWriteResult>> {
    let event = events.iter().find(|event| event.id == event_id)?;
    let fresh = match event_span(event) {
        Some(fresh) => fresh,
        None => {
            return Some(Some(SpanWriteResult::NotWritable {
                reason: NOT_A_SPAN.to_string(),
            }))
        }
    };
    if editing && !fresh.can_train_sports.as_ref().is_none_or(Vec::is_empty) {
        return Some(Some(SpanWriteResult::NotWritable {
            reason: SPORT_LIMITS.to_string(),
        }));
    }
    Some((fresh != *shown).then_some(SpanWriteResult::Changed { fresh }))
}

fn has_overlap(events: &[EventDto], first: NaiveDate, last: NaiveDate) -> bool {
    events
        .iter()
        .filter_map(event_span)
        .any(|span| span.first <= last && first <= span.last)
}

fn has_other_overlap(
    events: &[EventDto],
    event_id: i64,
    first: NaiveDate,
    last: NaiveDate,
) -> bool {
    events
        .iter()
        .filter_map(event_span)
        .any(|span| span.event_id != event_id && span.first <= last && first <= span.last)
}

fn availability_body(
    fields: &SpanFields,
    update: bool,
    external_id: Option<String>,
) -> Result<AvailabilityEventDto, String> {
    let end = fields
        .last
        .succ_opt()
        .ok_or_else(|| "The end date is too large.".to_string())?;
    let max_training_time = fields
        .cap()
        .map(|cap| Value::Number(Number::from(cap)))
        .or_else(|| update.then_some(Value::Null));
    Ok(AvailabilityEventDto {
        category: fields.category,
        start_date_local: format!("{}{MIDNIGHT}", fields.first),
        end_date_local: format!("{end}{MIDNIGHT}"),
        name: fields.name.clone(),
        training_availability: availability_name(fields.availability).to_string(),
        max_training_time,
        description: if update {
            Some(fields.note.clone().unwrap_or_default())
        } else {
            fields.note.clone()
        },
        external_id,
    })
}

fn availability_name(value: Availability) -> &'static str {
    match value {
        Availability::Normal => "NORMAL",
        Availability::Limited => "LIMITED",
        Availability::Unavailable => "UNAVAILABLE",
    }
}

fn parse_availability(value: &str) -> Option<Availability> {
    match value {
        "NORMAL" => Some(Availability::Normal),
        "LIMITED" => Some(Availability::Limited),
        "UNAVAILABLE" => Some(Availability::Unavailable),
        _ => None,
    }
}

fn category_for_kind(kind: SpanKind) -> Option<AvailabilityCategory> {
    match kind {
        SpanKind::Sick => Some(AvailabilityCategory::Sick),
        SpanKind::Injured => Some(AvailabilityCategory::Injured),
        SpanKind::Holiday => Some(AvailabilityCategory::Holiday),
        SpanKind::Away => None,
    }
}

fn is_active_injury_report(span: &CalendarSpan) -> bool {
    span.active_injury_report()
}

fn resolved_injury_id(id: Option<&str>, resolved_on: NaiveDate) -> Option<String> {
    InjuryReportMarker::parse(id?)?
        .resolve(resolved_on)
        .map(|marker| marker.external_id())
}

fn canonical_uuid() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos() as u64;
    let sequence = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let mut first = splitmix64(nanos ^ sequence.rotate_left(17));
    let mut second = splitmix64(first ^ sequence ^ 0xa076_1d64_78bd_642f);
    let bytes_a = first.to_be_bytes();
    let bytes_b = second.to_be_bytes();
    first = (first & !0x0000_0000_0000_f000) | 0x0000_0000_0000_4000;
    second = (second & !0xc000_0000_0000_0000) | 0x8000_0000_0000_0000;
    let _ = (bytes_a, bytes_b);
    format!(
        "{:08x}-{:04x}-{:04x}-{:04x}-{:012x}",
        (first >> 32) as u32,
        ((first >> 16) & 0xffff) as u16,
        (first & 0xffff) as u16,
        ((second >> 48) & 0xffff) as u16,
        second & 0x0000_ffff_ffff_ffff,
    )
}

fn splitmix64(mut value: u64) -> u64 {
    value = value.wrapping_add(0x9e37_79b9_7f4a_7c15);
    value = (value ^ (value >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    value = (value ^ (value >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
    value ^ (value >> 31)
}

fn opaque_id(prefix: &str) -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let sequence = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    format!("{prefix}-{nanos:x}-{sequence:x}")
}

fn refused_ticket(refusal: SpanEditorRefusal) -> SpanEditorTicket {
    SpanEditorTicket {
        ticket_ref: SpanEditorTicketRef(opaque_id("refused-span-ticket")),
        fields: None,
        allowed_actions: Vec::new(),
        create_report_intent_ref: None,
        checked_row_ref: None,
        refusal: Some(refusal),
    }
}

fn stale_result(message: &str, fresh: Option<CalendarSpan>) -> SpanWriteResult {
    SpanWriteResult::Stale {
        message: message.to_string(),
        fresh,
    }
}

fn with_create_identity(
    result: SpanWriteResult,
    pending: Option<&JournalIntent<AvailabilityCreatePendingDetailV1>>,
    external_id: Option<String>,
) -> SpanWriteResult {
    match result {
        SpanWriteResult::Unconfirmed { message, span, .. } => SpanWriteResult::Unconfirmed {
            message,
            span,
            pending_id: pending.map(|pending| pending.intent.id.clone()),
            external_id,
        },
        result => result,
    }
}

fn with_change_identity(
    result: SpanWriteResult,
    pending: Option<&JournalIntent<AvailabilityChangePendingDetailV1>>,
    external_id: Option<String>,
) -> SpanWriteResult {
    match result {
        SpanWriteResult::Unconfirmed { message, span, .. } => SpanWriteResult::Unconfirmed {
            message,
            span,
            pending_id: pending.map(|pending| pending.intent.id.clone()),
            external_id,
        },
        result => result,
    }
}

fn validate_create_detail(detail: &AvailabilityCreatePendingDetailV1) -> Result<(), String> {
    validate_common_detail(detail.schema_version, &detail.athlete_id, &detail.fields)?;
    if detail.intent_id.trim().is_empty() {
        return Err("pending create intent identity is blank".to_string());
    }
    if !is_create_external_id(&detail.external_id)
        && !is_active_report_external_id(&detail.external_id)
    {
        return Err("pending create external identity is invalid".to_string());
    }
    Ok(())
}

fn validate_change_detail(detail: &AvailabilityChangePendingDetailV1) -> Result<(), String> {
    validate_common_detail(
        detail.schema_version,
        &detail.athlete_id,
        &detail.shown.fields,
    )?;
    if detail.id.trim().is_empty() || detail.shown.event_id <= 0 {
        return Err("pending change identity is invalid".to_string());
    }
    if detail
        .fields
        .as_ref()
        .is_some_and(|fields| fields.clone().normalized().is_err())
    {
        return Err("pending change fields are invalid".to_string());
    }
    Ok(())
}

fn validate_common_detail(
    schema_version: u32,
    athlete_id: &str,
    fields: &SpanFields,
) -> Result<(), String> {
    if schema_version != AVAILABILITY_DETAIL_SCHEMA {
        return Err(format!(
            "availability pending detail schema version {schema_version} is not supported"
        ));
    }
    if athlete_id.trim().is_empty() {
        return Err("pending athlete identity is blank".to_string());
    }
    fields
        .clone()
        .normalized()
        .map(|_| ())
        .map_err(|error| format!("pending span fields are invalid: {error}"))
}

fn validate_pending_intent(intent: &PendingIntent, resources: &ResourceSet) -> Result<(), String> {
    intent.validate()?;
    if intent.resources != *resources {
        return Err("pending intent resources do not match its detail".to_string());
    }
    Ok(())
}

fn is_create_external_id(value: &str) -> bool {
    AppSpanMarker::parse(value).is_some()
}

fn is_active_report_external_id(value: &str) -> bool {
    InjuryReportMarker::parse(value).is_some_and(|marker| marker.is_active())
}

fn resources_conflict(first: &ResourceSet, second: &ResourceSet) -> bool {
    first.iter().any(|left| {
        second
            .iter()
            .any(|right| write_reservations::conflicts(left, right))
    })
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn day(day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(2026, 12, day).expect("valid test date")
    }

    #[test]
    fn span_fields_normalize_names_notes_and_cap_scope() {
        let fields = SpanFields::new(
            AvailabilityCategory::Holiday,
            day(20),
            day(21),
            Availability::Normal,
            Some(300),
            "  Holiday  ",
            Some("  family  "),
        )
        .unwrap();

        assert_eq!("Holiday", fields.name);
        assert_eq!(Some("family"), fields.note.as_deref());
        assert_eq!(None, fields.cap());
    }

    #[test]
    fn availability_body_uses_an_exclusive_midnight_end() {
        let fields = SpanFields::new(
            AvailabilityCategory::Sick,
            day(20),
            day(21),
            Availability::Limited,
            Some(1800),
            "Sick",
            Option::<String>::None,
        )
        .unwrap();

        let create = availability_body(&fields, false, None).unwrap();
        assert_eq!("2026-12-20T00:00:00", create.start_date_local);
        assert_eq!("2026-12-22T00:00:00", create.end_date_local);
        assert_eq!(
            Some(&Value::Number(Number::from(1800))),
            create.max_training_time.as_ref()
        );
        assert_eq!(None, create.description);

        let update = availability_body(
            &SpanFields {
                availability: Availability::Unavailable,
                cap_sec: None,
                ..fields
            },
            true,
            None,
        )
        .unwrap();
        assert_eq!(Some(&Value::Null), update.max_training_time.as_ref());
        assert_eq!(Some(""), update.description.as_deref());
    }

    #[test]
    fn pending_intent_constructors_keep_exact_resources_and_version() {
        let fields = SpanFields::new(
            AvailabilityCategory::Injured,
            day(20),
            day(21),
            Availability::Unavailable,
            None,
            "Injury",
            Option::<String>::None,
        )
        .unwrap();
        let detail = AvailabilityCreatePendingDetailV1 {
            schema_version: AVAILABILITY_DETAIL_SCHEMA,
            athlete_id: "runner".to_string(),
            intent_id: "intent-1".to_string(),
            fields,
            external_id: "rc:span:v1:12345678-1234-4234-8234-1234567890ab".to_string(),
            progress: None,
        };

        let intent = availability_create_pending_intent(detail.clone()).unwrap();
        assert_eq!(AVAILABILITY_CREATE_OPERATION, intent.operation);
        assert_eq!(CURRENT_INTENT_SCHEMA, intent.schema_version);
        assert_eq!(detail.resources(), intent.resources);
        assert_eq!(
            detail,
            serde_json::from_value::<AvailabilityCreatePendingDetailV1>(intent.details).unwrap()
        );
    }

    #[test]
    fn editor_target_uses_the_typescript_internally_tagged_shape() {
        let target = SpanEditorTarget::New {
            category: AvailabilityCategory::Holiday,
            first: day(20),
            last: day(21),
        };
        let encoded = serde_json::to_value(&target).unwrap();
        assert_eq!(
            serde_json::json!({
                "kind": "new",
                "category": "HOLIDAY",
                "first": "2026-12-20",
                "last": "2026-12-21"
            }),
            encoded
        );
        assert_eq!(target, serde_json::from_value(encoded).unwrap());
    }
}
