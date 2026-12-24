use std::cell::{Cell, RefCell};
use std::collections::btree_map::Entry;
use std::collections::BTreeMap;
use std::rc::{Rc, Weak};
use std::sync::Arc;

use js_sys::Function;
use runningcoach_app::app_events::Unsubscribe;
use runningcoach_app::availability_service::{
    CheckedSpanRowRef, SpanEditorTarget, SpanSaveOperation,
};
use runningcoach_app::calendar_edit_gate::{
    CalendarChooseMethodRequestV1, CalendarEditCapabilityV1, CalendarPrepareEditRequestV1,
};
use runningcoach_app::calendar_holder::{
    CalendarCommandErrorV1, CalendarHolder, CalendarSelectEntryRequestV1,
    CalendarSelectFolderRequestV1, CalendarShowMonthRequestV1,
};
use runningcoach_app::calendar_state::{CalendarStateRevisionV1, CalendarStateV1};
use runningcoach_app::connected_session::ConnectedSession;
use runningcoach_app::dashboard_holder::{
    dashboard_state::DashboardStateV1, DashboardHolder, DashboardRefreshError,
};
use runningcoach_app::session_graph::{ServiceSlot, SessionGraph};
use runningcoach_app::settings_holder::{
    self, CeilingEdit, DisplayPreferencePatch, SettingsCommandErrorV1,
};
use runningcoach_app::write_coordinator::WriteSubscription;
use runningcoach_data::intervals_auth::ConnectionStatus;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::pending_intent::PendingIntent;
use serde::{Deserialize, Serialize};
use wasm_bindgen::prelude::*;

pub const SESSION_SNAPSHOT_SCHEMA: u32 = 1;

#[derive(Default)]
pub struct CalendarGraphSlots {
    pub calendar: ServiceSlot<CalendarHolder>,
    pub dashboard: ServiceSlot<DashboardHolder>,
}

pub(crate) type CalendarGraph = SessionGraph<CalendarGraphSlots>;

thread_local! {
    static SESSION_CORE: Rc<SessionCore> =
        SessionCore::new(Rc::new(RecoveryRouter::default()));
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CommandErrorV1 {
    pub code: String,
    pub message: String,
}

impl CommandErrorV1 {
    pub fn invalid_input(message: impl Into<String>) -> Self {
        Self {
            code: "INVALID_INPUT".to_string(),
            message: message.into(),
        }
    }

    pub fn unsupported() -> Self {
        Self {
            code: "UNSUPPORTED".to_string(),
            message: "Recovery is not available for this operation.".to_string(),
        }
    }

    pub fn not_found() -> Self {
        Self {
            code: "NOT_FOUND".to_string(),
            message: "The pending operation was not found.".to_string(),
        }
    }

    pub fn attestation_required() -> Self {
        Self {
            code: "ATTESTATION_REQUIRED".to_string(),
            message: "Confirm the warning before sending again or releasing the operation."
                .to_string(),
        }
    }

    pub fn unavailable() -> Self {
        Self {
            code: "UNAVAILABLE".to_string(),
            message: "The pending operation could not be read safely.".to_string(),
        }
    }

    pub fn failed() -> Self {
        Self {
            code: "RECOVERY_FAILED".to_string(),
            message: "The recovery action did not complete.".to_string(),
        }
    }

    pub fn dashboard(error: DashboardRefreshError) -> Self {
        match error {
            DashboardRefreshError::Read(_) => Self {
                code: "READ".to_string(),
                message: "The Dashboard could not be read.".to_string(),
            },
            DashboardRefreshError::Preferences(_) => Self {
                code: "PREFERENCES".to_string(),
                message: "The Dashboard preferences could not be read.".to_string(),
            },
            DashboardRefreshError::Stale => Self {
                code: "STALE_SESSION".to_string(),
                message: "The Dashboard request belongs to an older selection.".to_string(),
            },
        }
    }

    pub fn disposed() -> Self {
        Self {
            code: "DISPOSED".to_string(),
            message: "This session handle has been disposed.".to_string(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SessionAvailabilityV1 {
    Disconnected,
    Connected,
    Unavailable,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ConnectionStatusV1 {
    Disconnected,
    Unknown,
    Connected,
    Reconnecting,
    Offline,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSnapshotV1 {
    pub schema_version: u32,
    pub revision: u64,
    pub generation: u64,
    pub availability: SessionAvailabilityV1,
    pub connection_status: ConnectionStatusV1,
    pub owner_id: Option<String>,
    pub athlete_ids: Vec<String>,
    pub selected_athlete_id: Option<String>,
    pub selection_epoch: Option<i64>,
    pub in_flight_athletes: Vec<String>,
    pub finished_writes: u64,
    pub calendar: Option<CalendarStateV1>,
    pub dashboard: Option<DashboardStateV1>,
    pub dashboard_generation: u64,
    pub dashboard_selection_epoch: Option<i64>,
    pub auth: AuthSnapshotV1,
    pub athlete_names: BTreeMap<String, String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthSnapshotV1 {
    pub starting: bool,
    pub saving: bool,
    pub replacing_key: bool,
    pub logging_out: bool,
    pub oauth_connecting: bool,
    pub oauth: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub oauth_revoke_warning: Option<String>,
    pub owner_id: String,
    pub remember: bool,
    pub key_replaced: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub key_error: Option<String>,
    pub can_logout_keep: bool,
}

impl Default for AuthSnapshotV1 {
    fn default() -> Self {
        Self {
            starting: true,
            saving: false,
            replacing_key: false,
            logging_out: false,
            oauth_connecting: false,
            oauth: false,
            oauth_revoke_warning: None,
            owner_id: String::new(),
            remember: false,
            key_replaced: false,
            error: None,
            key_error: None,
            can_logout_keep: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum RecoveryActionV1 {
    Check,
    SendAgain,
    Release,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RecoveryChallengeV1 {
    pub step: String,
    pub fingerprint: String,
    pub warning: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RecoveryAttestationV1 {
    pub confirmed: bool,
    #[serde(default)]
    pub challenge: Option<RecoveryChallengeV1>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RecoverRequestV1 {
    pub pending_id: String,
    pub action: RecoveryActionV1,
    #[serde(default)]
    pub attestation: Option<RecoveryAttestationV1>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecoveryReceiptV1 {
    pub pending_id: String,
    pub action: RecoveryActionV1,
    pub revision: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub challenge: Option<RecoveryChallengeV1>,
}

pub trait PendingIntentLookup {
    fn find<'a>(
        &'a self,
        pending_id: &'a str,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, RecoveryPortFailure>>;
}

pub trait RecoveryHandler {
    fn recover<'a>(
        &'a self,
        intent: &'a PendingIntent,
        action: RecoveryActionV1,
        attestation: Option<RecoveryAttestationV1>,
    ) -> BoxFuture<'a, Result<Option<RecoveryChallengeV1>, RecoveryPortFailure>>;
}

#[derive(Debug, Clone)]
pub struct RecoveryPortFailure {
    pub unavailable: bool,
}

impl RecoveryPortFailure {
    pub fn unavailable() -> Self {
        Self { unavailable: true }
    }

    pub fn failed() -> Self {
        Self { unavailable: false }
    }
}

pub struct RecoveryRouter {
    journal: Option<Rc<dyn PendingIntentLookup>>,
    handlers: RefCell<BTreeMap<String, Rc<dyn RecoveryHandler>>>,
}

impl RecoveryRouter {
    pub fn new(journal: Option<Rc<dyn PendingIntentLookup>>) -> Self {
        Self {
            journal,
            handlers: RefCell::new(BTreeMap::new()),
        }
    }

    pub fn register_handler(
        &self,
        operation: impl Into<String>,
        handler: Rc<dyn RecoveryHandler>,
    ) -> Result<(), CommandErrorV1> {
        let operation = operation.into();
        if operation.trim().is_empty() {
            return Err(CommandErrorV1::invalid_input(
                "Recovery operation is blank.",
            ));
        }
        match self.handlers.borrow_mut().entry(operation) {
            Entry::Vacant(entry) => {
                entry.insert(handler);
            }
            Entry::Occupied(_) => {
                return Err(CommandErrorV1::invalid_input(
                    "Recovery operation is already registered.",
                ));
            }
        }
        Ok(())
    }

    async fn recover(
        &self,
        request: RecoverRequestV1,
    ) -> Result<Option<RecoveryChallengeV1>, CommandErrorV1> {
        let pending_id = request.pending_id.trim();
        if pending_id.is_empty() {
            return Err(CommandErrorV1::invalid_input(
                "The pending operation identity is required.",
            ));
        }
        let journal = self
            .journal
            .as_ref()
            .ok_or_else(CommandErrorV1::unsupported)?;
        let intent = journal
            .find(pending_id)
            .await
            .map_err(|failure| {
                if failure.unavailable {
                    CommandErrorV1::unavailable()
                } else {
                    CommandErrorV1::failed()
                }
            })?
            .ok_or_else(CommandErrorV1::not_found)?;
        let handler = self
            .handlers
            .borrow()
            .get(&intent.operation)
            .cloned()
            .ok_or_else(CommandErrorV1::unsupported)?;
        if matches!(
            request.action,
            RecoveryActionV1::SendAgain | RecoveryActionV1::Release
        ) && !request
            .attestation
            .as_ref()
            .is_some_and(|attestation| attestation.confirmed)
        {
            return Err(CommandErrorV1::attestation_required());
        }
        handler
            .recover(&intent, request.action, request.attestation)
            .await
            .map_err(|failure| {
                if failure.unavailable {
                    CommandErrorV1::unavailable()
                } else {
                    CommandErrorV1::failed()
                }
            })
    }
}

impl Default for RecoveryRouter {
    fn default() -> Self {
        Self::new(None)
    }
}

struct SessionSubscriptions {
    _events: Unsubscribe,
    _writes: WriteSubscription,
}

struct SessionCore {
    graph: RefCell<Option<Rc<CalendarGraph>>>,
    availability: RefCell<SessionAvailabilityV1>,
    subscriptions: RefCell<Option<SessionSubscriptions>>,
    revision: Cell<u64>,
    next_listener: Cell<u32>,
    listeners: RefCell<BTreeMap<u32, Function>>,
    disposed: Cell<bool>,
    recovery: RefCell<Rc<RecoveryRouter>>,
    auth_source: RefCell<Option<AuthSource>>,
}

type AuthSource = Rc<dyn Fn() -> (AuthSnapshotV1, BTreeMap<String, String>)>;

impl SessionCore {
    fn new(recovery: Rc<RecoveryRouter>) -> Rc<Self> {
        Rc::new(Self {
            graph: RefCell::new(None),
            availability: RefCell::new(SessionAvailabilityV1::Disconnected),
            subscriptions: RefCell::new(None),
            revision: Cell::new(0),
            next_listener: Cell::new(0),
            listeners: RefCell::new(BTreeMap::new()),
            disposed: Cell::new(false),
            recovery: RefCell::new(recovery),
            auth_source: RefCell::new(None),
        })
    }

    #[allow(clippy::arc_with_non_send_sync)]
    fn attach_graph(self: &Rc<Self>, graph: Rc<CalendarGraph>) {
        self.disposed.set(false);
        if let Some(calendar) = graph.slots.calendar.get_shared() {
            let weak = Rc::downgrade(self);
            calendar.set_listener(move || {
                if let Some(core) = weak.upgrade() {
                    core.publish();
                }
            });
        }
        *self.graph.borrow_mut() = Some(Rc::clone(&graph));
        *self.availability.borrow_mut() = SessionAvailabilityV1::Connected;
        if let Some(dashboard) = graph.slots.dashboard.get_shared() {
            let weak = Rc::downgrade(self);
            dashboard.set_listener(move || {
                if let Some(core) = weak.upgrade() {
                    core.publish();
                }
            });
        }
        let weak = Rc::downgrade(self);
        let events = graph.events.subscribe(move |_| {
            if let Some(core) = weak.upgrade() {
                core.publish();
            }
        });
        let weak = Rc::downgrade(self);
        let writes = graph.writes.subscribe(Arc::new(move |_| {
            if let Some(core) = weak.upgrade() {
                core.publish();
            }
        }));
        *self.subscriptions.borrow_mut() = Some(SessionSubscriptions {
            _events: events,
            _writes: writes,
        });
        self.publish();
    }

    fn snapshot(&self) -> Result<SessionSnapshotV1, CommandErrorV1> {
        if self.disposed.get() {
            return Err(CommandErrorV1::disposed());
        }
        self.snapshot_at(self.revision.get())
    }

    fn snapshot_at(&self, revision: u64) -> Result<SessionSnapshotV1, CommandErrorV1> {
        let (auth, athlete_names) = self
            .auth_source
            .borrow()
            .as_ref()
            .map(|source| source())
            .unwrap_or_default();
        let graph = self.graph.borrow();
        if let Some(graph) = graph.as_ref() {
            let dashboard = graph.slots.dashboard.get();
            Ok(SessionSnapshotV1 {
                schema_version: SESSION_SNAPSHOT_SCHEMA,
                revision,
                generation: graph.session.connection_generation(),
                availability: SessionAvailabilityV1::Connected,
                connection_status: map_status(graph.session.reads.status()),
                owner_id: Some(graph.session.owner_id().to_string()),
                athlete_ids: graph.session.athlete_ids(),
                selected_athlete_id: Some(graph.session.reads.selected_athlete_id()),
                selection_epoch: Some(graph.session.reads.selection_epoch()),
                in_flight_athletes: graph.writes.in_flight().into_iter().collect(),
                finished_writes: graph.writes.finished_writes(),
                calendar: graph.slots.calendar.get().map(CalendarHolder::snapshot),
                dashboard: dashboard.and_then(DashboardHolder::snapshot),
                dashboard_generation: dashboard.map_or(
                    graph.session.connection_generation(),
                    |holder| {
                        holder
                            .connection_generation()
                            .unwrap_or_else(|| graph.session.connection_generation())
                    },
                ),
                dashboard_selection_epoch: dashboard.map_or(
                    Some(graph.session.reads.selection_epoch()),
                    |holder| {
                        holder
                            .selection_epoch()
                            .or_else(|| Some(graph.session.reads.selection_epoch()))
                    },
                ),
                auth,
                athlete_names,
            })
        } else {
            Ok(SessionSnapshotV1 {
                schema_version: SESSION_SNAPSHOT_SCHEMA,
                revision,
                generation: 0,
                availability: self.availability.borrow().clone(),
                connection_status: ConnectionStatusV1::Disconnected,
                owner_id: (!auth.owner_id.trim().is_empty()).then(|| auth.owner_id.clone()),
                athlete_ids: Vec::new(),
                selected_athlete_id: None,
                selection_epoch: None,
                in_flight_athletes: Vec::new(),
                finished_writes: 0,
                calendar: None,
                dashboard: None,
                dashboard_generation: 0,
                dashboard_selection_epoch: None,
                auth,
                athlete_names,
            })
        }
    }

    fn publish(&self) -> SessionSnapshotV1 {
        if self.disposed.get() {
            return self
                .snapshot_at(self.revision.get())
                .unwrap_or_else(|_| SessionSnapshotV1 {
                    schema_version: SESSION_SNAPSHOT_SCHEMA,
                    revision: self.revision.get(),
                    generation: 0,
                    availability: SessionAvailabilityV1::Disconnected,
                    connection_status: ConnectionStatusV1::Disconnected,
                    owner_id: None,
                    athlete_ids: Vec::new(),
                    selected_athlete_id: None,
                    selection_epoch: None,
                    in_flight_athletes: Vec::new(),
                    finished_writes: 0,
                    calendar: None,
                    dashboard: None,
                    dashboard_generation: 0,
                    dashboard_selection_epoch: None,
                    auth: AuthSnapshotV1::default(),
                    athlete_names: BTreeMap::new(),
                });
        }
        self.revision.set(self.revision.get().wrapping_add(1));
        let snapshot = self
            .snapshot_at(self.revision.get())
            .expect("undisposed session snapshots are representable");
        if let Ok(value) = snapshot_to_js(&snapshot) {
            let listeners = self
                .listeners
                .borrow()
                .values()
                .cloned()
                .collect::<Vec<_>>();
            for listener in listeners {
                let _ = listener.call1(&JsValue::UNDEFINED, &value);
            }
        }
        snapshot
    }

    fn subscribe(&self, listener: Function) -> Result<u32, CommandErrorV1> {
        if self.disposed.get() {
            return Err(CommandErrorV1::disposed());
        }
        let id = self.next_listener.get();
        self.next_listener.set(id.wrapping_add(1));
        self.listeners.borrow_mut().insert(id, listener);
        Ok(id)
    }

    fn unsubscribe(&self, id: u32) {
        self.listeners.borrow_mut().remove(&id);
    }

    fn dispose(&self) {
        if self.disposed.replace(true) {
            return;
        }
        self.listeners.borrow_mut().clear();
        self.subscriptions.borrow_mut().take();
    }

    fn calendar(&self) -> Result<Arc<CalendarHolder>, CommandErrorV1> {
        self.graph
            .borrow()
            .as_ref()
            .and_then(|graph| graph.slots.calendar.get_shared())
            .ok_or_else(CommandErrorV1::unavailable)
    }

    fn settings_session(
        &self,
    ) -> Result<Arc<runningcoach_app::app_session::AppSession>, CommandErrorV1> {
        self.graph
            .borrow()
            .as_ref()
            .map(|graph| Arc::clone(&graph.session))
            .ok_or_else(CommandErrorV1::unavailable)
    }

    fn dashboard(&self) -> Result<Arc<DashboardHolder>, CommandErrorV1> {
        self.graph
            .borrow()
            .as_ref()
            .and_then(|graph| graph.slots.dashboard.get_shared())
            .ok_or_else(CommandErrorV1::unavailable)
    }

    fn detach_graph(&self) {
        self.subscriptions.borrow_mut().take();
        self.graph.borrow_mut().take();
        *self.availability.borrow_mut() = SessionAvailabilityV1::Disconnected;
        self.publish();
    }

    async fn recover(
        &self,
        request: RecoverRequestV1,
    ) -> Result<RecoveryReceiptV1, CommandErrorV1> {
        if self.disposed.get() {
            return Err(CommandErrorV1::disposed());
        }

        let recovery = Rc::clone(&self.recovery.borrow());
        let challenge = recovery.recover(request.clone()).await?;
        let snapshot = self.publish();
        Ok(RecoveryReceiptV1 {
            pending_id: request.pending_id,
            action: request.action,
            revision: snapshot.revision,
            challenge,
        })
    }
}

#[wasm_bindgen]
pub struct SessionHandle {
    core: Rc<SessionCore>,
}

#[wasm_bindgen]
impl SessionHandle {
    #[wasm_bindgen(constructor)]
    pub fn new() -> SessionHandle {
        Self {
            core: SessionCore::new(Rc::new(RecoveryRouter::default())),
        }
    }

    #[wasm_bindgen(js_name = snapshot)]
    pub fn snapshot(&self) -> Result<JsValue, JsValue> {
        self.core
            .snapshot()
            .and_then(|snapshot| snapshot_to_js(&snapshot).map_err(|_| CommandErrorV1::failed()))
            .map_err(export_error)
    }

    #[wasm_bindgen]
    pub fn subscribe(&self, listener: Function) -> Result<SessionSubscription, JsValue> {
        self.core
            .subscribe(listener)
            .map(|id| SessionSubscription {
                core: Rc::downgrade(&self.core),
                id,
            })
            .map_err(export_error)
    }

    #[wasm_bindgen]
    pub fn dispose(&self) {
        self.core.dispose();
    }

    #[wasm_bindgen]
    pub async fn recover(&self, request: JsValue) -> Result<JsValue, JsValue> {
        let request: RecoverRequestV1 = serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_error(CommandErrorV1::invalid_input(
                "The recovery request is invalid.",
            ))
        })?;
        self.core
            .recover(request)
            .await
            .and_then(|receipt| {
                serde_wasm_bindgen::to_value(&receipt).map_err(|_| CommandErrorV1::failed())
            })
            .map_err(export_error)
    }
}

impl Default for SessionHandle {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionHandle {
    pub fn from_graph(graph: Rc<CalendarGraph>) -> Self {
        let core = SESSION_CORE.with(Rc::clone);
        core.attach_graph(graph);
        Self { core }
    }

    pub fn from_graph_with_recovery(
        graph: Rc<CalendarGraph>,
        recovery: Rc<RecoveryRouter>,
    ) -> Self {
        let core = SESSION_CORE.with(Rc::clone);
        *core.recovery.borrow_mut() = recovery;
        core.attach_graph(graph);
        Self { core }
    }
}

impl Drop for SessionHandle {
    fn drop(&mut self) {
        self.dispose();
    }
}

#[wasm_bindgen]
pub struct SessionSubscription {
    core: Weak<SessionCore>,
    id: u32,
}

#[wasm_bindgen]
impl SessionSubscription {
    #[wasm_bindgen]
    pub fn dispose(&self) {
        if let Some(core) = self.core.upgrade() {
            core.unsubscribe(self.id);
        }
    }
}

impl Drop for SessionSubscription {
    fn drop(&mut self) {
        self.dispose();
    }
}

/// The module-level Wasm bridge expected by the web adapter. The handle remains process-local
/// and can be replaced during composition without changing the generated export names.
#[wasm_bindgen(js_name = session_snapshot)]
pub fn session_snapshot() -> Result<JsValue, JsValue> {
    SESSION_CORE.with(|core| {
        core.snapshot()
            .and_then(|snapshot| snapshot_to_js(&snapshot).map_err(|_| CommandErrorV1::failed()))
            .map_err(export_error)
    })
}

#[wasm_bindgen(js_name = session_subscribe)]
pub fn session_subscribe(listener: Function) -> Result<JsValue, JsValue> {
    let subscription = SESSION_CORE
        .with(|core| {
            core.subscribe(listener).map(|id| SessionSubscription {
                core: Rc::downgrade(core),
                id,
            })
        })
        .map_err(export_error)?;
    let mut subscription = Some(subscription);
    let dispose = Closure::wrap(Box::new(move || {
        if let Some(subscription) = subscription.take() {
            subscription.dispose();
        }
    }) as Box<dyn FnMut()>);
    Ok(dispose.into_js_value())
}

#[wasm_bindgen(js_name = session_recover)]
pub async fn session_recover(request: JsValue) -> Result<JsValue, JsValue> {
    let request: RecoverRequestV1 = serde_wasm_bindgen::from_value(request).map_err(|_| {
        export_error(CommandErrorV1::invalid_input(
            "The recovery request is invalid.",
        ))
    })?;
    let core = SESSION_CORE.with(Rc::clone);
    core.recover(request)
        .await
        .and_then(|receipt| {
            serde_wasm_bindgen::to_value(&receipt).map_err(|_| CommandErrorV1::failed())
        })
        .map_err(export_error)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct AvailabilityDeleteRequestV1 {
    checked_row_ref: CheckedSpanRowRef,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct AvailabilityResolveRequestV1 {
    checked_row_ref: CheckedSpanRowRef,
    end: chrono::NaiveDate,
}

#[wasm_bindgen(js_name = availabilityOpenSpanEditor)]
pub async fn availability_open_span_editor(target: JsValue) -> Result<JsValue, JsValue> {
    let _target: SpanEditorTarget = serde_wasm_bindgen::from_value(target).map_err(|_| {
        export_error(CommandErrorV1::invalid_input(
            "The span editor target is invalid.",
        ))
    })?;
    Err(export_error(CommandErrorV1::unavailable()))
}

#[wasm_bindgen(js_name = availabilitySaveSpan)]
pub async fn availability_save_span(operation: JsValue) -> Result<JsValue, JsValue> {
    let _operation: SpanSaveOperation =
        serde_wasm_bindgen::from_value(operation).map_err(|_| {
            export_error(CommandErrorV1::invalid_input(
                "The span save operation is invalid.",
            ))
        })?;
    Err(export_error(CommandErrorV1::unavailable()))
}

#[wasm_bindgen(js_name = availabilityDeleteSpan)]
pub async fn availability_delete_span(request: JsValue) -> Result<JsValue, JsValue> {
    let request: AvailabilityDeleteRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_error(CommandErrorV1::invalid_input(
                "The checked span row reference is invalid.",
            ))
        })?;
    let _checked = request.checked_row_ref.as_str();
    Err(export_error(CommandErrorV1::unavailable()))
}

#[wasm_bindgen(js_name = availabilityResolveSpan)]
pub async fn availability_resolve_span(request: JsValue) -> Result<JsValue, JsValue> {
    let request: AvailabilityResolveRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_error(CommandErrorV1::invalid_input(
                "The span resolution request is invalid.",
            ))
        })?;
    let _checked = (request.checked_row_ref.as_str(), request.end);
    Err(export_error(CommandErrorV1::unavailable()))
}

#[wasm_bindgen(js_name = settingsSnapshot)]
pub async fn settings_snapshot() -> Result<JsValue, JsValue> {
    let session = SESSION_CORE
        .with(|core| core.settings_session())
        .map_err(export_error)?;
    settings_holder::read(session.as_ref())
        .await
        .map_err(export_settings_error)
        .and_then(|snapshot| {
            serde_wasm_bindgen::to_value(&snapshot)
                .map_err(|_| export_error(CommandErrorV1::failed()))
        })
}

#[wasm_bindgen(js_name = settingsSetPreferences)]
pub async fn settings_set_preferences(patch: JsValue) -> Result<JsValue, JsValue> {
    let patch: DisplayPreferencePatch = serde_wasm_bindgen::from_value(patch).map_err(|_| {
        export_error(CommandErrorV1::invalid_input(
            "The display preference patch is invalid.",
        ))
    })?;
    let session = SESSION_CORE
        .with(|core| core.settings_session())
        .map_err(export_error)?;
    settings_holder::set_preferences(session.as_ref(), patch)
        .await
        .map_err(export_settings_error)
        .and_then(|snapshot| {
            serde_wasm_bindgen::to_value(&snapshot)
                .map_err(|_| export_error(CommandErrorV1::failed()))
        })
}

#[wasm_bindgen(js_name = settingsSetCeiling)]
pub async fn settings_set_ceiling(edit: JsValue) -> Result<JsValue, JsValue> {
    let _edit: CeilingEdit = serde_wasm_bindgen::from_value(edit).map_err(|_| {
        export_error(CommandErrorV1::invalid_input(
            "The volume ceiling edit is invalid.",
        ))
    })?;
    Err(export_settings_error(SettingsCommandErrorV1::unavailable()))
}

#[wasm_bindgen(js_name = calendarRefresh)]
pub async fn calendar_refresh() -> Result<JsValue, JsValue> {
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .refresh_calendar()
        .await
        .map_err(export_calendar_error)
        .and_then(|revision| {
            serde_wasm_bindgen::to_value(&revision)
                .map_err(|_| export_error(CommandErrorV1::failed()))
        })
}

#[wasm_bindgen(js_name = dashboardRefresh)]
pub async fn dashboard_refresh() -> Result<(), JsValue> {
    let dashboard = SESSION_CORE
        .with(|core| core.dashboard())
        .map_err(export_error)?;
    dashboard
        .refresh()
        .await
        .map_err(|error| export_error(CommandErrorV1::dashboard(error)))
        .map(|_| ())
}

#[wasm_bindgen(js_name = calendarShowMonth)]
pub async fn calendar_show_month(request: JsValue) -> Result<JsValue, JsValue> {
    let request: CalendarShowMonthRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_calendar_error(CalendarCommandErrorV1 {
                code: "INVALID_INPUT".to_string(),
                message: "The Calendar month request is invalid.".to_string(),
            })
        })?;
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .show_month(request)
        .await
        .map_err(export_calendar_error)
        .and_then(encode_calendar_revision)
}

#[wasm_bindgen(js_name = calendarSelectFolder)]
pub async fn calendar_select_folder(request: JsValue) -> Result<JsValue, JsValue> {
    let request: CalendarSelectFolderRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_calendar_error(CalendarCommandErrorV1 {
                code: "INVALID_INPUT".to_string(),
                message: "The Calendar folder request is invalid.".to_string(),
            })
        })?;
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .select_folder(request)
        .await
        .map_err(export_calendar_error)
        .and_then(encode_calendar_revision)
}

#[wasm_bindgen(js_name = calendarSelectEntry)]
pub async fn calendar_select_entry(request: JsValue) -> Result<JsValue, JsValue> {
    let request: CalendarSelectEntryRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_calendar_error(CalendarCommandErrorV1 {
                code: "INVALID_INPUT".to_string(),
                message: "The Calendar entry request is invalid.".to_string(),
            })
        })?;
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .select_entry(request)
        .await
        .map_err(export_calendar_error)
        .and_then(encode_calendar_revision)
}

#[wasm_bindgen(js_name = calendarPrepareEdit)]
pub async fn calendar_prepare_edit(request: JsValue) -> Result<JsValue, JsValue> {
    let request: CalendarPrepareEditRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_calendar_error(CalendarCommandErrorV1 {
                code: "INVALID_INPUT".to_string(),
                message: "The Calendar edit request is invalid.".to_string(),
            })
        })?;
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .prepare_edit(request)
        .await
        .map_err(export_calendar_error)
        .and_then(encode_calendar_capability)
}

#[wasm_bindgen(js_name = calendarChooseMethod)]
pub async fn calendar_choose_method(request: JsValue) -> Result<JsValue, JsValue> {
    let request: CalendarChooseMethodRequestV1 =
        serde_wasm_bindgen::from_value(request).map_err(|_| {
            export_calendar_error(CalendarCommandErrorV1 {
                code: "INVALID_INPUT".to_string(),
                message: "The Calendar method request is invalid.".to_string(),
            })
        })?;
    let calendar = SESSION_CORE
        .with(|core| core.calendar())
        .map_err(export_error)?;
    calendar
        .choose_method(request)
        .map_err(export_calendar_error)
        .and_then(encode_calendar_capability)
}

fn encode_calendar_revision(revision: CalendarStateRevisionV1) -> Result<JsValue, JsValue> {
    serde_wasm_bindgen::to_value(&revision).map_err(|_| export_error(CommandErrorV1::failed()))
}

fn encode_calendar_capability(capability: CalendarEditCapabilityV1) -> Result<JsValue, JsValue> {
    serde_wasm_bindgen::to_value(&capability).map_err(|_| export_error(CommandErrorV1::failed()))
}

fn export_calendar_error(error: CalendarCommandErrorV1) -> JsValue {
    serde_wasm_bindgen::to_value(&error).unwrap_or_else(|_| JsValue::from_str(&error.message))
}

fn export_settings_error(error: SettingsCommandErrorV1) -> JsValue {
    let error = CommandErrorV1 {
        code: error.code,
        message: error.message,
    };
    export_error(error)
}

pub(crate) fn detach_graph() {
    SESSION_CORE.with(|core| core.detach_graph());
}

pub(crate) fn attach_graph_with_recovery(graph: Rc<CalendarGraph>, recovery: Rc<RecoveryRouter>) {
    SESSION_CORE.with(|core| {
        *core.recovery.borrow_mut() = recovery;
        core.attach_graph(graph);
    });
}

pub(crate) fn set_auth_source(source: Rc<dyn Fn() -> (AuthSnapshotV1, BTreeMap<String, String>)>) {
    SESSION_CORE.with(|core| {
        *core.auth_source.borrow_mut() = Some(source);
        core.publish();
    });
}

fn snapshot_to_js(snapshot: &SessionSnapshotV1) -> Result<JsValue, serde_wasm_bindgen::Error> {
    snapshot.serialize(&serde_wasm_bindgen::Serializer::new().serialize_maps_as_objects(true))
}

pub(crate) fn publish() {
    SESSION_CORE.with(|core| {
        core.publish();
    });
}

fn map_status(status: ConnectionStatus) -> ConnectionStatusV1 {
    match status {
        ConnectionStatus::Unknown => ConnectionStatusV1::Unknown,
        ConnectionStatus::Connected => ConnectionStatusV1::Connected,
        ConnectionStatus::Reconnecting => ConnectionStatusV1::Reconnecting,
        ConnectionStatus::Offline => ConnectionStatusV1::Offline,
    }
}

fn export_error(error: CommandErrorV1) -> JsValue {
    serde_wasm_bindgen::to_value(&error).unwrap_or_else(|_| JsValue::from_str(&error.message))
}

#[cfg(test)]
mod tests {
    use std::cell::RefCell;

    use js_sys::{Function, Object, Reflect};
    use runningcoach_data::pending_intent::CURRENT_INTENT_SCHEMA;
    use runningcoach_data::reservation::{Resource, ResourceSet};
    use serde_json::json;
    use wasm_bindgen::closure::Closure;
    use wasm_bindgen_test::*;

    use super::*;

    struct FakeJournal {
        intent: PendingIntent,
    }

    impl PendingIntentLookup for FakeJournal {
        fn find<'a>(
            &'a self,
            pending_id: &'a str,
        ) -> BoxFuture<'a, Result<Option<PendingIntent>, RecoveryPortFailure>> {
            Box::pin(std::future::ready(Ok(
                (pending_id == self.intent.id).then(|| self.intent.clone())
            )))
        }
    }

    #[derive(Default)]
    struct FakeHandler {
        seen: RefCell<Vec<(String, usize, RecoveryActionV1)>>,
    }

    impl RecoveryHandler for FakeHandler {
        fn recover<'a>(
            &'a self,
            intent: &'a PendingIntent,
            action: RecoveryActionV1,
            _attestation: Option<RecoveryAttestationV1>,
        ) -> BoxFuture<'a, Result<Option<RecoveryChallengeV1>, RecoveryPortFailure>> {
            self.seen
                .borrow_mut()
                .push((intent.operation.clone(), intent.resources.len(), action));
            Box::pin(std::future::ready(Ok(None)))
        }
    }

    #[wasm_bindgen_test]
    fn session_snapshot_has_the_shared_sanitized_shape() {
        let handle = SessionHandle::new();
        let value = handle.snapshot().expect("snapshot");
        assert_eq!(
            1,
            Reflect::get(&value, &JsValue::from_str("schemaVersion"))
                .unwrap()
                .as_f64()
                .unwrap() as i32
        );
        assert_eq!(
            "disconnected",
            Reflect::get(&value, &JsValue::from_str("availability"))
                .unwrap()
                .as_string()
                .unwrap()
        );
        assert!(Reflect::get(&value, &JsValue::from_str("credentials"))
            .unwrap()
            .is_undefined());
        let auth = Reflect::get(&value, &JsValue::from_str("auth")).unwrap();
        assert!(Reflect::get(&auth, &JsValue::from_str("starting"))
            .unwrap()
            .as_bool()
            .unwrap());
        assert!(Reflect::get(&auth, &JsValue::from_str("key"))
            .unwrap()
            .is_undefined());
        assert!(Reflect::get(&value, &JsValue::from_str("athleteNames"))
            .unwrap()
            .is_object());
        let dashboard = Reflect::get(&value, &JsValue::from_str("dashboard")).unwrap();
        assert!(dashboard.is_null() || dashboard.is_undefined());
        assert_eq!(
            0,
            Reflect::get(&value, &JsValue::from_str("dashboardGeneration"))
                .unwrap()
                .as_f64()
                .unwrap() as i32
        );
        let dashboard_selection_epoch =
            Reflect::get(&value, &JsValue::from_str("dashboardSelectionEpoch")).unwrap();
        assert!(dashboard_selection_epoch.is_null() || dashboard_selection_epoch.is_undefined());
        handle.dispose();
        let error: CommandErrorV1 =
            serde_wasm_bindgen::from_value(handle.snapshot().expect_err("disposed"))
                .expect("error DTO");
        assert_eq!("DISPOSED", error.code);
    }

    #[wasm_bindgen_test]
    fn module_exports_match_the_web_adapter_contract() {
        let snapshot = session_snapshot().expect("module snapshot");
        assert_eq!(
            1,
            Reflect::get(&snapshot, &JsValue::from_str("schemaVersion"))
                .unwrap()
                .as_f64()
                .unwrap() as i32
        );
        let callback = Closure::wrap(Box::new(|_: JsValue| {}) as Box<dyn FnMut(JsValue)>);
        let callback: Function = callback.as_ref().unchecked_ref::<Function>().clone();
        let dispose = session_subscribe(callback).expect("module subscription");
        let dispose: Function = dispose.dyn_into().expect("disposer function");
        dispose.call0(&JsValue::UNDEFINED).expect("dispose");
    }

    #[wasm_bindgen_test]
    async fn recovery_is_server_derived_and_unsupported_until_registered() {
        let intent = PendingIntent {
            schema_version: CURRENT_INTENT_SCHEMA,
            id: "pending-7".to_string(),
            operation: "plan".to_string(),
            details: json!({"schemaVersion": 1, "folderId": 7}),
            resources: ResourceSet::new([Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            }]),
        };
        let router = Rc::new(RecoveryRouter::new(Some(Rc::new(FakeJournal { intent }))));
        let handler = Rc::new(FakeHandler::default());
        router
            .register_handler("plan", Rc::clone(&handler) as Rc<dyn RecoveryHandler>)
            .unwrap();
        let handle = SessionHandle {
            core: SessionCore::new(router),
        };
        let request = serde_wasm_bindgen::to_value(&RecoverRequestV1 {
            pending_id: "pending-7".to_string(),
            action: RecoveryActionV1::Release,
            attestation: Some(RecoveryAttestationV1 {
                confirmed: true,
                challenge: None,
            }),
        })
        .unwrap();
        let receipt: RecoveryReceiptV1 =
            serde_wasm_bindgen::from_value(handle.recover(request).await.unwrap()).unwrap();
        assert_eq!(1, receipt.revision);
        assert_eq!(None, receipt.challenge);
        assert_eq!(
            vec![("plan".to_string(), 1, RecoveryActionV1::Release)],
            *handler.seen.borrow()
        );
    }

    #[wasm_bindgen_test]
    fn subscribe_delivers_only_new_monotonic_revisions_and_disposes() {
        let handle = SessionHandle::new();
        let seen = Rc::new(RefCell::new(Vec::new()));
        let seen_by_callback = Rc::clone(&seen);
        let callback = Closure::wrap(Box::new(move |snapshot: JsValue| {
            let snapshot: SessionSnapshotV1 = serde_wasm_bindgen::from_value(snapshot).unwrap();
            seen_by_callback.borrow_mut().push(snapshot.revision);
        }) as Box<dyn FnMut(JsValue)>);
        let callback_function: Function = callback.as_ref().unchecked_ref::<Function>().clone();
        let subscription = handle.subscribe(callback_function).unwrap();
        handle.core.publish();
        handle.core.publish();
        assert_eq!(vec![1, 2], *seen.borrow());
        subscription.dispose();
        handle.core.publish();
        assert_eq!(vec![1, 2], *seen.borrow());
        drop(callback);
        handle.dispose();
    }

    #[wasm_bindgen_test]
    async fn unregistered_recovery_is_unsupported() {
        let handle = SessionHandle::new();
        let request = Object::new();
        Reflect::set(
            &request,
            &JsValue::from_str("pendingId"),
            &JsValue::from_str("pending-7"),
        )
        .unwrap();
        Reflect::set(
            &request,
            &JsValue::from_str("action"),
            &JsValue::from_str("check"),
        )
        .unwrap();
        let error: CommandErrorV1 = serde_wasm_bindgen::from_value(
            handle
                .recover(request.into())
                .await
                .expect_err("unsupported"),
        )
        .unwrap();
        assert_eq!("UNSUPPORTED", error.code);
    }

    #[wasm_bindgen_test]
    async fn calendar_exports_fail_closed_before_session_composition() {
        let error: CommandErrorV1 = serde_wasm_bindgen::from_value(
            calendar_refresh().await.expect_err("disconnected Calendar"),
        )
        .unwrap();
        assert_eq!("UNAVAILABLE", error.code);
        let prepare = serde_wasm_bindgen::to_value(&CalendarPrepareEditRequestV1 {
            entry_key: "event:42".to_string(),
            revision: 7,
        })
        .unwrap();
        let error: CommandErrorV1 = serde_wasm_bindgen::from_value(
            calendar_prepare_edit(prepare)
                .await
                .expect_err("disconnected edit preparation"),
        )
        .unwrap();
        assert_eq!("UNAVAILABLE", error.code);
        let error: CommandErrorV1 =
            serde_wasm_bindgen::from_value(dashboard_refresh().await.expect_err("no Dashboard"))
                .unwrap();
        assert_eq!("UNAVAILABLE", error.code);

        let invalid = Object::new();
        Reflect::set(
            &invalid,
            &JsValue::from_str("month"),
            &JsValue::from_f64(42.0),
        )
        .unwrap();
        let error: CalendarCommandErrorV1 = serde_wasm_bindgen::from_value(
            calendar_show_month(invalid.into())
                .await
                .expect_err("invalid month request"),
        )
        .unwrap();
        assert_eq!("INVALID_INPUT", error.code);
    }
}
