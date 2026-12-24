use std::collections::btree_map::Entry;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, RwLock, RwLockReadGuard, RwLockWriteGuard, Weak};
use std::time::Duration;

use chrono::Utc;
use runningcoach_app::app_events::Unsubscribe;
use runningcoach_app::athlete_reads::AthleteReads;
use runningcoach_app::athlete_selection::AthleteSelection;
use runningcoach_app::calendar_holder::{
    CalendarCommandErrorV1, CalendarHolder, CalendarSelectEntryRequestV1,
    CalendarSelectFolderRequestV1, CalendarShowMonthRequestV1,
};
use runningcoach_app::calendar_state::{CalendarStateRevisionV1, CalendarStateV1};
use runningcoach_app::connected_session::ConnectedSession;
use runningcoach_app::preferences_services::PreferencesServices;
use runningcoach_app::session_graph::{ServiceSlot, SessionGraph, SessionGraphSlots};
use runningcoach_app::write_coordinator::{WriteCoordinator, WriteState, WriteSubscription};
use runningcoach_app::{app_session::AppSession, app_session::SessionPolicy};
use runningcoach_data::credentials::{SecretStoreAccess, API_KEY_ACCOUNT, OAUTH_TOKEN_ACCOUNT};
use runningcoach_data::desktop_preferences_access::DesktopCredentialPorts;
use runningcoach_data::intervals_auth::{ApiCredentials, ConnectionStatus};
use runningcoach_data::intervals_client::{IntervalsClient, BASE_URL};
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preferences_access::{PreferencesAccess, PreferencesStartupSnapshot};
use runningcoach_data::secret_store::KeyringSecretStore;
use runningcoach_data::transport_platform::TransportFailure;
use runningcoach_domain::workout_model::DistanceUnit;
use serde::{Deserialize, Serialize};

pub const SESSION_STATE_EVENT: &str = "runningcoach:session-state";
pub const SESSION_SNAPSHOT_SCHEMA: u32 = 1;

type CalendarGraphSlots = SessionGraphSlots<(), (), (), (), (), (), (), (), (), (), CalendarHolder>;
type CalendarGraph = SessionGraph<CalendarGraphSlots>;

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
pub struct RecoveryAttestationV1 {
    pub confirmed: bool,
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
}

/// The narrow journal read used before a recovery handler is selected.
pub trait PendingIntentLookup: Send + Sync {
    fn find<'a>(
        &'a self,
        pending_id: &'a str,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, RecoveryPortFailure>>;
}

/// A future slice's operation-specific recovery. The runtime derives and supplies the stored
/// intent; clients cannot choose its operation or resources.
pub trait RecoveryHandler: Send + Sync {
    fn recover<'a>(
        &'a self,
        intent: &'a PendingIntent,
        action: RecoveryActionV1,
        attestation: Option<RecoveryAttestationV1>,
    ) -> BoxFuture<'a, Result<(), RecoveryPortFailure>>;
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
    journal: Option<Arc<dyn PendingIntentLookup>>,
    handlers: RwLock<BTreeMap<String, Arc<dyn RecoveryHandler>>>,
}

impl RecoveryRouter {
    pub fn new(journal: Option<Arc<dyn PendingIntentLookup>>) -> Self {
        Self {
            journal,
            handlers: RwLock::new(BTreeMap::new()),
        }
    }

    pub fn register_handler(
        &self,
        operation: impl Into<String>,
        handler: Arc<dyn RecoveryHandler>,
    ) -> Result<(), CommandErrorV1> {
        let operation = operation.into();
        if operation.trim().is_empty() {
            return Err(CommandErrorV1::invalid_input(
                "Recovery operation is blank.",
            ));
        }
        match write_lock(&self.handlers).entry(operation) {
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

    async fn recover(&self, request: RecoverRequestV1) -> Result<(), CommandErrorV1> {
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
        let handler = read_lock(&self.handlers)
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

struct RuntimeSession {
    graph: Option<Arc<CalendarGraph>>,
    availability: SessionAvailabilityV1,
    subscriptions: Option<SessionSubscriptions>,
}

type SnapshotPublisher = dyn Fn(SessionSnapshotV1) + Send + Sync + 'static;

struct RuntimeInner {
    session: RwLock<RuntimeSession>,
    revision: AtomicU64,
    publisher: Mutex<Option<Arc<SnapshotPublisher>>>,
    recovery: Arc<RecoveryRouter>,
    credential_ports: Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>>,
}

#[derive(Clone)]
pub struct ApplicationRuntime {
    inner: Arc<RuntimeInner>,
}

impl ApplicationRuntime {
    pub fn disconnected() -> Self {
        Self::new(None, Arc::new(RecoveryRouter::default()))
    }

    #[cfg(test)]
    pub(crate) fn for_test(
        recovery: Arc<RecoveryRouter>,
        graph: Option<Arc<CalendarGraph>>,
    ) -> Self {
        let runtime = Self::new(None, recovery);
        if let Some(graph) = graph {
            runtime.attach_graph(graph);
        }
        runtime
    }

    fn new(
        credential_ports: Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>>,
        recovery: Arc<RecoveryRouter>,
    ) -> Self {
        Self {
            inner: Arc::new(RuntimeInner {
                session: RwLock::new(RuntimeSession {
                    graph: None,
                    availability: SessionAvailabilityV1::Disconnected,
                    subscriptions: None,
                }),
                revision: AtomicU64::new(0),
                publisher: Mutex::new(None),
                recovery,
                credential_ports,
            }),
        }
    }

    pub async fn from_desktop(
        credential_ports: DesktopCredentialPorts<KeyringSecretStore>,
        transport: Result<NativeTransport, TransportFailure>,
    ) -> Self {
        let credential_ports = Arc::new(credential_ports);
        let runtime = Self::new(
            Some(Arc::clone(&credential_ports)),
            Arc::new(RecoveryRouter::default()),
        );
        let Ok(transport) = transport else {
            runtime.mark_unavailable();
            return runtime;
        };
        let preferences = credential_ports.preferences();
        let Ok(stored) = preferences.load_startup().await else {
            runtime.mark_unavailable();
            return runtime;
        };
        let Some(owner_id) = stored.owner_athlete_id.filter(|id| !id.trim().is_empty()) else {
            return runtime;
        };
        let account = if stored.oauth_sign_in {
            OAUTH_TOKEN_ACCOUNT
        } else {
            API_KEY_ACCOUNT
        };
        let secret = match credential_ports.secret_store().read(account).await {
            Ok(Some(secret)) if !secret.trim().is_empty() => secret,
            _ => {
                runtime.mark_unavailable();
                return runtime;
            }
        };
        let athletes =
            AthleteSelection::athlete_ids_from(&owner_id, stored.coached_athlete_ids.iter());
        let client = Arc::new(IntervalsClient::new(
            Box::new(transport),
            ApiCredentials::new(secret, stored.oauth_sign_in),
            BASE_URL.to_string(),
            Box::new(|millis| Box::pin(tokio::time::sleep(Duration::from_millis(millis)))),
            Box::new(|_| {}),
            Box::new(NativePlatform),
        ));
        let Ok(reads) =
            AthleteReads::try_new(client, &owner_id, athletes, Utc::now, local_device_date)
        else {
            runtime.mark_unavailable();
            return runtime;
        };
        let unit = match stored.display.units.as_deref() {
            Some("MILES") => Some(DistanceUnit::MI),
            Some("KILOMETRES") => Some(DistanceUnit::KM),
            _ => None,
        };
        let preferences_access: Arc<dyn PreferencesAccess> = preferences.clone();
        let session = Arc::new(AppSession::new(
            reads,
            Arc::new(WriteCoordinator::new()),
            PreferencesServices::new(preferences_access),
            Utc::now,
            local_device_date,
            SessionPolicy::default(),
            unit,
        ));
        let calendar = Arc::new(CalendarHolder::from_session(Arc::clone(&session)));
        let slots = CalendarGraphSlots {
            calendar: ServiceSlot::registered(Arc::clone(&calendar)),
            ..Default::default()
        };
        let graph = SessionGraph::new(session).with_typed_slots(slots);
        runtime.attach_graph(Arc::new(graph));
        runtime
    }

    pub fn credential_ports(&self) -> Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>> {
        self.inner.credential_ports.clone()
    }

    pub fn register_recovery_handler(
        &self,
        operation: impl Into<String>,
        handler: Arc<dyn RecoveryHandler>,
    ) -> Result<(), CommandErrorV1> {
        self.inner.recovery.register_handler(operation, handler)
    }

    pub fn install_publisher(&self, publisher: impl Fn(SessionSnapshotV1) + Send + Sync + 'static) {
        *mutex_lock(&self.inner.publisher) = Some(Arc::new(publisher));
    }

    pub fn snapshot(&self) -> SessionSnapshotV1 {
        self.snapshot_at(self.inner.revision.load(Ordering::Acquire))
    }

    pub async fn recover(
        &self,
        request: RecoverRequestV1,
    ) -> Result<RecoveryReceiptV1, CommandErrorV1> {
        self.inner.recovery.recover(request.clone()).await?;
        let snapshot = self.publish();
        Ok(RecoveryReceiptV1 {
            pending_id: request.pending_id,
            action: request.action,
            revision: snapshot.revision,
        })
    }

    pub async fn calendar_refresh(
        &self,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.calendar()?.refresh_calendar().await
    }

    pub async fn calendar_show_month(
        &self,
        request: CalendarShowMonthRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.calendar()?.show_month(request).await
    }

    pub async fn calendar_select_folder(
        &self,
        request: CalendarSelectFolderRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.calendar()?.select_folder(request).await
    }

    pub async fn calendar_select_entry(
        &self,
        request: CalendarSelectEntryRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.calendar()?.select_entry(request).await
    }

    fn calendar(&self) -> Result<Arc<CalendarHolder>, CalendarCommandErrorV1> {
        read_lock(&self.inner.session)
            .graph
            .as_ref()
            .and_then(|graph| graph.slots.calendar.get_shared())
            .ok_or_else(CalendarCommandErrorV1::unavailable)
    }

    fn mark_unavailable(&self) {
        write_lock(&self.inner.session).availability = SessionAvailabilityV1::Unavailable;
        self.publish();
    }

    fn attach_graph(&self, graph: Arc<CalendarGraph>) {
        if let Some(calendar) = graph.slots.calendar.get_shared() {
            let weak = Arc::downgrade(&self.inner);
            calendar.set_listener(move || publish_weak(&weak));
        }
        {
            let mut state = write_lock(&self.inner.session);
            state.graph = Some(Arc::clone(&graph));
            state.availability = SessionAvailabilityV1::Connected;
        }
        let weak = Arc::downgrade(&self.inner);
        let events = graph.events.subscribe(move |_| publish_weak(&weak));
        let weak = Arc::downgrade(&self.inner);
        let writes = graph
            .writes
            .subscribe(Arc::new(move |_: WriteState| publish_weak(&weak)));
        write_lock(&self.inner.session).subscriptions = Some(SessionSubscriptions {
            _events: events,
            _writes: writes,
        });
        self.publish();
    }

    fn publish(&self) -> SessionSnapshotV1 {
        let revision = self.inner.revision.fetch_add(1, Ordering::AcqRel) + 1;
        let snapshot = self.snapshot_at(revision);
        if let Some(publisher) = mutex_lock(&self.inner.publisher).clone() {
            publisher(snapshot.clone());
        }
        snapshot
    }

    fn snapshot_at(&self, revision: u64) -> SessionSnapshotV1 {
        let state = read_lock(&self.inner.session);
        if let Some(graph) = state.graph.as_ref() {
            SessionSnapshotV1 {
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
            }
        } else {
            SessionSnapshotV1 {
                schema_version: SESSION_SNAPSHOT_SCHEMA,
                revision,
                generation: 0,
                availability: state.availability.clone(),
                connection_status: ConnectionStatusV1::Disconnected,
                owner_id: None,
                athlete_ids: Vec::new(),
                selected_athlete_id: None,
                selection_epoch: None,
                in_flight_athletes: Vec::new(),
                finished_writes: 0,
                calendar: None,
            }
        }
    }
}

fn local_device_date(at: chrono::DateTime<chrono::Utc>) -> chrono::NaiveDate {
    at.with_timezone(&chrono::Local).date_naive()
}

fn map_status(status: ConnectionStatus) -> ConnectionStatusV1 {
    match status {
        ConnectionStatus::Unknown => ConnectionStatusV1::Unknown,
        ConnectionStatus::Connected => ConnectionStatusV1::Connected,
        ConnectionStatus::Reconnecting => ConnectionStatusV1::Reconnecting,
        ConnectionStatus::Offline => ConnectionStatusV1::Offline,
    }
}

fn publish_weak(weak: &Weak<RuntimeInner>) {
    let Some(inner) = weak.upgrade() else {
        return;
    };
    let runtime = ApplicationRuntime { inner };
    runtime.publish();
}

fn read_lock<T>(lock: &RwLock<T>) -> RwLockReadGuard<'_, T> {
    lock.read()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn write_lock<T>(lock: &RwLock<T>) -> RwLockWriteGuard<'_, T> {
    lock.write()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn mutex_lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use runningcoach_data::reservation::ResourceSet;
    use serde_json::json;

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
    struct RecordingHandler {
        seen: Mutex<Vec<(String, Vec<String>, RecoveryActionV1)>>,
    }

    impl RecoveryHandler for RecordingHandler {
        fn recover<'a>(
            &'a self,
            intent: &'a PendingIntent,
            action: RecoveryActionV1,
            attestation: Option<RecoveryAttestationV1>,
        ) -> BoxFuture<'a, Result<(), RecoveryPortFailure>> {
            let resources = intent
                .resources
                .iter()
                .map(|resource| format!("{resource:?}"))
                .collect();
            self.seen
                .lock()
                .unwrap()
                .push((intent.operation.clone(), resources, action));
            Box::pin(std::future::ready(
                if action == RecoveryActionV1::Check
                    || attestation.is_some_and(|attestation| attestation.confirmed)
                {
                    Ok(())
                } else {
                    Err(RecoveryPortFailure::failed())
                },
            ))
        }
    }

    fn intent() -> PendingIntent {
        PendingIntent {
            schema_version: runningcoach_data::pending_intent::CURRENT_INTENT_SCHEMA,
            id: "pending-7".to_string(),
            operation: "plan".to_string(),
            details: json!({"schemaVersion": 1, "folderId": 7}),
            resources: ResourceSet::new([runningcoach_data::reservation::Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            }]),
        }
    }

    #[test]
    fn disconnected_snapshot_is_sanitized_and_versioned() {
        assert_eq!(
            serde_json::to_value(ApplicationRuntime::disconnected().snapshot()).unwrap(),
            json!({
                "schemaVersion": 1,
                "revision": 0,
                "generation": 0,
                "availability": "disconnected",
                "connectionStatus": "disconnected",
                "ownerId": null,
                "athleteIds": [],
                "selectedAthleteId": null,
                "selectionEpoch": null,
                "inFlightAthletes": [],
                "finishedWrites": 0
                ,"calendar": null
            })
        );
    }

    #[test]
    fn recovery_derives_operation_and_scope_and_requires_attestation() {
        tauri::async_runtime::block_on(async {
            let router = Arc::new(RecoveryRouter::new(Some(Arc::new(FakeJournal {
                intent: intent(),
            }))));
            let handler = Arc::new(RecordingHandler::default());
            router
                .register_handler("plan", Arc::clone(&handler) as Arc<dyn RecoveryHandler>)
                .unwrap();
            let runtime = ApplicationRuntime::for_test(router, None);

            let missing = runtime
                .recover(RecoverRequestV1 {
                    pending_id: "pending-7".to_string(),
                    action: RecoveryActionV1::Release,
                    attestation: None,
                })
                .await
                .expect_err("release needs an attestation");
            assert_eq!("ATTESTATION_REQUIRED", missing.code);
            let receipt = runtime
                .recover(RecoverRequestV1 {
                    pending_id: "pending-7".to_string(),
                    action: RecoveryActionV1::Release,
                    attestation: Some(RecoveryAttestationV1 { confirmed: true }),
                })
                .await
                .expect("registered recovery");

            assert_eq!(1, receipt.revision);
            let calls = handler.seen.lock().unwrap();
            assert_eq!(1, calls.len());
            assert_eq!("plan", calls[0].0);
            assert_eq!(1, calls[0].1.len());
            assert_eq!(RecoveryActionV1::Release, calls[0].2);
        });
    }

    #[test]
    fn an_unregistered_operation_is_unsupported_without_accepting_operation_input() {
        tauri::async_runtime::block_on(async {
            let runtime = ApplicationRuntime::for_test(
                Arc::new(RecoveryRouter::new(Some(Arc::new(FakeJournal {
                    intent: intent(),
                })))),
                None,
            );
            let error = runtime
                .recover(RecoverRequestV1 {
                    pending_id: "pending-7".to_string(),
                    action: RecoveryActionV1::Check,
                    attestation: None,
                })
                .await
                .expect_err("no handler");
            assert_eq!("UNSUPPORTED", error.code);
        });
    }
}
