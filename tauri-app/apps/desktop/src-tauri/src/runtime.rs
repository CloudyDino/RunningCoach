use std::collections::btree_map::Entry;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, RwLock, RwLockReadGuard, RwLockWriteGuard, Weak};
use std::time::Duration;

use chrono::Utc;
use runningcoach_app::app_events::Unsubscribe;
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
use runningcoach_app::preferences_services::PreferencesServices;
use runningcoach_app::session_graph::{ServiceSlot, SessionGraph};
use runningcoach_app::settings_holder::{
    self, CeilingEdit, DisplayPreferencePatch, SettingsCommandErrorV1, SettingsSnapshotV1,
};
use runningcoach_app::sign_in_holder::{
    ApiKeyInput, AuthError, AuthErrorKind, ClearInspection, ClearInspectionPermit, ConnectPlatform,
    SignInHolder,
};
use runningcoach_app::write_coordinator::{WriteCoordinator, WriteState, WriteSubscription};
use runningcoach_app::{app_session::AppSession, app_session::SessionPolicy};
use runningcoach_data::credentials::{Secret, SecretStoreAccess, SecretStoreException};
use runningcoach_data::desktop_preferences_access::DesktopCredentialPorts;
use runningcoach_data::intervals_auth::{ApiCredentials, ConnectionStatus};
use runningcoach_data::intervals_client::{IntervalsClient, BASE_URL};
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::oauth_authorization::{OAuthAuthorization, OAUTH_CLIENT_ID};
use runningcoach_data::oauth_pkce::{new_oauth_secret, oauth_authorize_url, pkce_s256_challenge};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::{
    AccountPreferencesAccess, PreferencesAccess, PreferencesAccessException,
};
use runningcoach_data::secret_store::KeyringSecretStore;
use runningcoach_data::transport_platform::{
    Transport, TransportFailure, TransportRequest, TransportResponse,
};
use serde::{Deserialize, Serialize};
use tokio::sync::watch;

pub const SESSION_STATE_EVENT: &str = "runningcoach:session-state";
pub const SESSION_SNAPSHOT_SCHEMA: u32 = 1;

#[derive(Default)]
struct RuntimeGraphSlots {
    calendar: ServiceSlot<CalendarHolder>,
    dashboard: ServiceSlot<DashboardHolder>,
}

type CalendarGraphSlots = RuntimeGraphSlots;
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

    fn auth(error: AuthError) -> Self {
        let code = match error.kind {
            AuthErrorKind::InvalidInput => "INVALID_INPUT",
            AuthErrorKind::Busy => "BUSY",
            AuthErrorKind::Cancelled => "CANCELLED",
            AuthErrorKind::WrongOwner => "WRONG_OWNER",
            AuthErrorKind::Unauthorized => "UNAUTHORIZED",
            AuthErrorKind::Forbidden => "FORBIDDEN",
            AuthErrorKind::NotFound => "NOT_FOUND",
            AuthErrorKind::Network => "NETWORK",
            AuthErrorKind::Storage => "STORAGE",
            AuthErrorKind::Persistence => "PERSISTENCE",
            AuthErrorKind::PersistenceRisk => "PERSISTENCE_RISK",
            AuthErrorKind::ActiveWrite => "ACTIVE_WRITE",
            AuthErrorKind::ClearBusy => "CLEAR_BUSY",
            AuthErrorKind::ClearPending => "CLEAR_PENDING",
            AuthErrorKind::ClearLostOrUnreadable => "CLEAR_LOST_OR_UNREADABLE",
            AuthErrorKind::DeleteFailed => "DELETE_FAILED",
        };
        Self {
            code: code.to_string(),
            message: error.message,
        }
    }

    fn settings(error: SettingsCommandErrorV1) -> Self {
        Self {
            code: error.code,
            message: error.message,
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
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub key_error: Option<String>,
    pub key_replaced: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub can_logout_keep: Option<bool>,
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

struct SharedNativeTransport(Option<Arc<NativeTransport>>);

impl Transport for SharedNativeTransport {
    fn send<'a>(
        &'a self,
        request: &'a TransportRequest<'a>,
    ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
        match &self.0 {
            Some(transport) => transport.send(request),
            None => Box::pin(std::future::ready(Err(TransportFailure {
                kind: "Unavailable".to_string(),
                message: "the native transport is unavailable".to_string(),
            }))),
        }
    }
}

struct DesktopConnectPlatform {
    ports: DesktopConnectPorts,
    transport: Option<Arc<NativeTransport>>,
}

enum DesktopConnectPorts {
    Desktop(Arc<DesktopCredentialPorts<KeyringSecretStore>>),
    Unavailable(Arc<UnavailableConnectPorts>),
}

impl DesktopConnectPlatform {
    fn production(
        ports: Arc<DesktopCredentialPorts<KeyringSecretStore>>,
        transport: Option<NativeTransport>,
    ) -> Self {
        Self {
            ports: DesktopConnectPorts::Desktop(ports),
            transport: transport.map(Arc::new),
        }
    }

    fn disconnected() -> Self {
        Self {
            ports: DesktopConnectPorts::Unavailable(Arc::new(UnavailableConnectPorts)),
            transport: None,
        }
    }
}

struct DesktopClearPermit;

impl ClearInspectionPermit for DesktopClearPermit {}

impl ConnectPlatform<AppSession> for DesktopConnectPlatform {
    fn secret_store(&self) -> &dyn SecretStoreAccess {
        match &self.ports {
            DesktopConnectPorts::Desktop(ports) => ports.secret_store(),
            DesktopConnectPorts::Unavailable(ports) => ports.as_ref(),
        }
    }

    fn account_preferences(&self) -> &dyn AccountPreferencesAccess {
        match &self.ports {
            DesktopConnectPorts::Desktop(ports) => ports.preferences().as_ref(),
            DesktopConnectPorts::Unavailable(ports) => ports.as_ref(),
        }
    }

    fn client_for(&self, credentials: ApiCredentials) -> Arc<IntervalsClient> {
        Arc::new(IntervalsClient::new(
            Box::new(SharedNativeTransport(self.transport.clone())),
            credentials,
            BASE_URL.to_string(),
            Box::new(|millis| Box::pin(tokio::time::sleep(Duration::from_millis(millis)))),
            Box::new(|_| {}),
            Box::new(NativePlatform),
        ))
    }

    fn revoke_oauth<'a>(
        &'a self,
        client: &'a IntervalsClient,
    ) -> BoxFuture<'a, Result<(), runningcoach_data::intervals_api_exception::IntervalsApiException>>
    {
        Box::pin(async {
            tokio::time::timeout(Duration::from_secs(3), client.revoke_oauth())
                .await
                .unwrap_or_else(|_| {
                    Err(
                        runningcoach_data::intervals_api_exception::IntervalsApiException::without_cause(
                            "DELETE",
                            "disconnect-app",
                            None,
                            "OAuth revocation timed out.".to_string(),
                        ),
                    )
                })
        })
    }

    fn open_session(
        &self,
        client: Arc<IntervalsClient>,
        owner_id: String,
        athlete_ids: Vec<String>,
    ) -> Arc<AppSession> {
        runningcoach_app::sign_in_holder::new_app_session(
            client,
            &owner_id,
            athlete_ids,
            Arc::new(WriteCoordinator::new()),
            PreferencesServices::new(match &self.ports {
                DesktopConnectPorts::Desktop(ports) => ports.preferences().clone(),
                DesktopConnectPorts::Unavailable(ports) => ports.clone(),
            }),
            Utc::now,
            local_device_date,
            SessionPolicy::default(),
            None,
        )
        .expect("the holder supplied a valid owner and athlete roster")
    }

    fn close_and_drain<'a>(&'a self, session: &'a AppSession) -> BoxFuture<'a, bool> {
        Box::pin(session.close_and_drain())
    }

    fn inspect_clear(&self, _owner_id: &str) -> BoxFuture<'_, Result<ClearInspection, AuthError>> {
        Box::pin(std::future::ready(Ok(ClearInspection::Ready(Box::new(
            DesktopClearPermit,
        )))))
    }

    fn delete_safety_data<'a>(
        &'a self,
        _owner_id: &'a str,
        _permit: Box<dyn ClearInspectionPermit>,
    ) -> BoxFuture<'a, Result<(), AuthError>> {
        match &self.ports {
            DesktopConnectPorts::Desktop(ports) => Box::pin(async move {
                ports
                    .preferences()
                    .clear_all()
                    .await
                    .map_err(|_| AuthError {
                        kind: AuthErrorKind::DeleteFailed,
                        message: "Local application data could not be cleared.".to_string(),
                        can_logout_keep: true,
                    })
            }),
            DesktopConnectPorts::Unavailable(_) => Box::pin(std::future::ready(Err(AuthError {
                kind: AuthErrorKind::DeleteFailed,
                message: "Local application data could not be cleared.".to_string(),
                can_logout_keep: true,
            }))),
        }
    }
}

struct UnavailableConnectPorts;

impl SecretStoreAccess for UnavailableConnectPorts {
    fn location_label(&self) -> String {
        "unavailable".to_string()
    }

    fn read(&self, _account: &str) -> BoxFuture<'_, Result<Option<String>, SecretStoreException>> {
        Box::pin(std::future::ready(Err(SecretStoreException::new(
            "the desktop credential store is unavailable".to_string(),
            None,
        ))))
    }

    fn write(
        &self,
        _account: &str,
        _secret: Secret,
    ) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        Box::pin(std::future::ready(Err(SecretStoreException::new(
            "the desktop credential store is unavailable".to_string(),
            None,
        ))))
    }

    fn delete(&self, _account: &str) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        Box::pin(std::future::ready(Err(SecretStoreException::new(
            "the desktop credential store is unavailable".to_string(),
            None,
        ))))
    }
}

impl AccountPreferencesAccess for UnavailableConnectPorts {
    fn load_account(&self) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready(Ok(AppPreferences::default())))
    }

    fn update_account(
        &self,
        _transform: runningcoach_data::preferences_access::SharedPreferencesTransform,
    ) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready(Err(
            PreferencesAccessException::without_cause(
                "the desktop preferences store is unavailable",
                false,
            ),
        )))
    }
}

impl PreferencesAccess for UnavailableConnectPorts {
    fn load_scoped<'a>(
        &'a self,
        _resources: &'a runningcoach_data::reservation::ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready(Err(
            PreferencesAccessException::without_cause(
                "the desktop preferences store is unavailable",
                false,
            ),
        )))
    }

    fn update_scoped<'a>(
        &'a self,
        _resources: &'a runningcoach_data::reservation::ResourceSet,
        _transform: runningcoach_data::preferences_access::SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready(Err(
            PreferencesAccessException::without_cause(
                "the desktop preferences store is unavailable",
                false,
            ),
        )))
    }
}

struct RuntimeInner {
    session: RwLock<RuntimeSession>,
    revision: AtomicU64,
    publisher: Mutex<Option<Arc<SnapshotPublisher>>>,
    recovery: Arc<RecoveryRouter>,
    credential_ports: Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>>,
    sign_in: Arc<SignInHolder<AppSession>>,
    oauth_attempt: Mutex<Option<OAuthAttempt>>,
}

struct OAuthAttempt {
    id: String,
    cancel: watch::Sender<bool>,
}

#[derive(Clone)]
pub struct ApplicationRuntime {
    inner: Arc<RuntimeInner>,
}

impl ApplicationRuntime {
    pub fn disconnected() -> Self {
        Self::new(
            None,
            Arc::new(RecoveryRouter::default()),
            Arc::new(DesktopConnectPlatform::disconnected()),
        )
    }

    #[cfg(test)]
    fn for_test(recovery: Arc<RecoveryRouter>, graph: Option<Arc<CalendarGraph>>) -> Self {
        let runtime = Self::new(
            None,
            recovery,
            Arc::new(DesktopConnectPlatform::disconnected()),
        );
        if let Some(graph) = graph {
            runtime.attach_graph(graph);
        }
        runtime
    }

    fn new(
        credential_ports: Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>>,
        recovery: Arc<RecoveryRouter>,
        platform: Arc<dyn ConnectPlatform<AppSession>>,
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
                sign_in: Arc::new(SignInHolder::new(platform)),
                oauth_attempt: Mutex::new(None),
            }),
        }
    }

    pub async fn from_desktop(
        credential_ports: DesktopCredentialPorts<KeyringSecretStore>,
        transport: Result<NativeTransport, TransportFailure>,
    ) -> Self {
        let credential_ports = Arc::new(credential_ports);
        let transport = match transport {
            Ok(transport) => Some(transport),
            Err(_) => {
                let runtime = Self::new(
                    Some(Arc::clone(&credential_ports)),
                    Arc::new(RecoveryRouter::default()),
                    Arc::new(DesktopConnectPlatform::production(
                        Arc::clone(&credential_ports),
                        None,
                    )),
                );
                runtime.mark_unavailable();
                return runtime;
            }
        };
        let runtime = Self::new(
            Some(Arc::clone(&credential_ports)),
            Arc::new(RecoveryRouter::default()),
            Arc::new(DesktopConnectPlatform::production(
                Arc::clone(&credential_ports),
                transport,
            )),
        );
        if runtime.inner.sign_in.restore().await.is_err() {
            runtime.mark_unavailable();
        }
        if let Some(session) = runtime.inner.sign_in.state().session {
            runtime.attach_graph(Arc::new(calendar_graph(session)));
        }
        runtime
    }

    pub fn credential_ports(&self) -> Option<Arc<DesktopCredentialPorts<KeyringSecretStore>>> {
        self.inner.credential_ports.clone()
    }

    pub async fn auth_connect_key(
        &self,
        owner_id: String,
        key: String,
    ) -> Result<(), CommandErrorV1> {
        self.cancel_current_oauth();
        let result = self
            .inner
            .sign_in
            .connect_key(ApiKeyInput {
                owner_id,
                key: Secret::new(key),
            })
            .await;
        self.sync_auth_graph();
        result.map_err(CommandErrorV1::auth)
    }

    pub async fn auth_oauth_start(&self, attempt_id: String) -> Result<(), CommandErrorV1> {
        let attempt_id = attempt_id.trim().to_string();
        if attempt_id.is_empty() {
            return Err(CommandErrorV1::invalid_input(
                "The OAuth attempt identity is required.",
            ));
        }
        let (cancel, cancelled) = watch::channel(false);
        {
            let mut active = mutex_lock(&self.inner.oauth_attempt);
            if active.is_some() {
                return Err(CommandErrorV1::auth(AuthError::new(
                    AuthErrorKind::Busy,
                    "Another sign-in operation is already running.",
                )));
            }
            *active = Some(OAuthAttempt {
                id: attempt_id.clone(),
                cancel,
            });
        }
        let result = self.oauth_start_inner(cancelled).await;
        let mut active = mutex_lock(&self.inner.oauth_attempt);
        if active
            .as_ref()
            .is_some_and(|attempt| attempt.id == attempt_id)
        {
            *active = None;
        }
        self.sync_auth_graph();
        result
    }

    async fn oauth_start_inner(
        &self,
        cancelled: watch::Receiver<bool>,
    ) -> Result<(), CommandErrorV1> {
        let client_id = option_env!("RUNNINGCOACH_OAUTH_CLIENT_ID").unwrap_or(OAUTH_CLIENT_ID);
        if client_id.trim().is_empty() {
            return Err(CommandErrorV1::invalid_input(
                "OAuth is not configured in this build. Use an API key.",
            ));
        }
        let generation = self
            .inner
            .sign_in
            .begin_oauth()
            .map_err(CommandErrorV1::auth)?;
        self.publish();
        let loopback = match crate::desktop_oauth::OAuthLoopback::bind().await {
            Ok(loopback) => loopback,
            Err(error) => {
                let error = self
                    .inner
                    .sign_in
                    .fail_oauth_attempt(generation, error.message());
                return Err(CommandErrorV1::auth(error));
            }
        };
        let verifier = new_oauth_secret().map_err(|_| {
            let error = self.inner.sign_in.fail_oauth_attempt(
                generation,
                "The secure random generator is unavailable. Try again.",
            );
            CommandErrorV1::auth(error)
        })?;
        let state = new_oauth_secret().map_err(|_| {
            let error = self.inner.sign_in.fail_oauth_attempt(
                generation,
                "The secure random generator is unavailable. Try again.",
            );
            CommandErrorV1::auth(error)
        })?;
        let redirect = loopback.redirect_uri().map_err(|error| {
            let error = self
                .inner
                .sign_in
                .fail_oauth_attempt(generation, error.message());
            CommandErrorV1::auth(error)
        })?;
        let authorize = oauth_authorize_url(
            client_id,
            &redirect,
            &state,
            &pkce_s256_challenge(&verifier),
        );
        if open::that(authorize).is_err() {
            let error = self
                .inner
                .sign_in
                .fail_oauth_attempt(generation, "Could not open a browser for sign-in.");
            return Err(CommandErrorV1::auth(error));
        }
        let code = match loopback.receive(&state, cancelled).await {
            Ok(code) => code,
            Err(error) => {
                let error = self
                    .inner
                    .sign_in
                    .fail_oauth_attempt(generation, error.message());
                self.publish();
                return Err(CommandErrorV1::auth(error));
            }
        };
        let result = self
            .inner
            .sign_in
            .finish_oauth_claimed(generation, OAuthAuthorization::new(code, verifier))
            .await
            .map_err(CommandErrorV1::auth);
        self.publish();
        result
    }

    pub fn auth_oauth_cancel(&self, attempt_id: String) -> Result<(), CommandErrorV1> {
        let cancel = {
            let active = mutex_lock(&self.inner.oauth_attempt);
            active
                .as_ref()
                .filter(|attempt| attempt.id == attempt_id.trim())
                .map(|attempt| attempt.cancel.clone())
        };
        if let Some(cancel) = cancel {
            if self.inner.sign_in.cancel_oauth() {
                let _ = cancel.send(true);
                self.publish();
            }
        }
        Ok(())
    }

    fn cancel_current_oauth(&self) {
        let cancel = mutex_lock(&self.inner.oauth_attempt)
            .as_ref()
            .map(|attempt| attempt.cancel.clone());
        if self.inner.sign_in.cancel_oauth() {
            if let Some(cancel) = cancel {
                let _ = cancel.send(true);
            }
        }
    }

    pub async fn auth_logout(&self, clear_local_data: bool) -> Result<(), CommandErrorV1> {
        let result = self.inner.sign_in.logout(clear_local_data).await;
        self.sync_auth_graph();
        result.map_err(CommandErrorV1::auth)
    }

    pub async fn auth_replace_key(&self, key: String) -> Result<(), CommandErrorV1> {
        let result = self.inner.sign_in.replace_key(Secret::new(key)).await;
        self.sync_auth_graph();
        result.map_err(CommandErrorV1::auth)
    }

    fn sync_auth_graph(&self) {
        let session = self.inner.sign_in.state().session;
        let replace = session.as_ref().is_some_and(|session| {
            read_lock(&self.inner.session)
                .graph
                .as_ref()
                .is_some_and(|graph| !Arc::ptr_eq(&graph.session, session))
        });
        if let Some(session) = session {
            let absent = read_lock(&self.inner.session).graph.is_none();
            if absent || replace {
                self.attach_graph(Arc::new(calendar_graph(session)));
            } else {
                self.publish();
            }
        } else {
            if !self.detach_graph() {
                self.publish();
            }
        }
    }

    fn detach_graph(&self) -> bool {
        let changed = {
            let mut state = write_lock(&self.inner.session);
            let changed = state.graph.is_some();
            state.graph = None;
            state.subscriptions = None;
            state.availability = SessionAvailabilityV1::Disconnected;
            changed
        };
        if changed {
            self.publish();
        }
        changed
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
        let challenge = self.inner.recovery.recover(request.clone()).await?;
        let snapshot = self.publish();
        Ok(RecoveryReceiptV1 {
            pending_id: request.pending_id,
            action: request.action,
            revision: snapshot.revision,
            challenge,
        })
    }

    pub async fn calendar_refresh(
        &self,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.calendar()?.refresh_calendar().await
    }

    pub async fn dashboard_refresh(&self) -> Result<(), CommandErrorV1> {
        self.dashboard()?
            .refresh()
            .await
            .map_err(CommandErrorV1::dashboard)
            .map(|_| ())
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

    pub async fn settings_snapshot(&self) -> Result<SettingsSnapshotV1, CommandErrorV1> {
        let session = self.settings_session()?;
        settings_holder::read(session.as_ref())
            .await
            .map_err(CommandErrorV1::settings)
    }

    pub async fn settings_set_preferences(
        &self,
        patch: DisplayPreferencePatch,
    ) -> Result<SettingsSnapshotV1, CommandErrorV1> {
        let session = self.settings_session()?;
        settings_holder::set_preferences(session.as_ref(), patch)
            .await
            .map_err(CommandErrorV1::settings)
    }

    pub fn settings_set_ceiling(
        &self,
        _edit: CeilingEdit,
    ) -> Result<SettingsSnapshotV1, CommandErrorV1> {
        Err(CommandErrorV1::settings(
            SettingsCommandErrorV1::unavailable(),
        ))
    }

    fn settings_session(&self) -> Result<Arc<AppSession>, CommandErrorV1> {
        read_lock(&self.inner.session)
            .graph
            .as_ref()
            .map(|graph| Arc::clone(&graph.session))
            .ok_or_else(CommandErrorV1::unavailable)
    }

    pub async fn calendar_prepare_edit(
        &self,
        request: CalendarPrepareEditRequestV1,
    ) -> Result<CalendarEditCapabilityV1, CalendarCommandErrorV1> {
        self.calendar()?.prepare_edit(request).await
    }

    pub fn calendar_choose_method(
        &self,
        request: CalendarChooseMethodRequestV1,
    ) -> Result<CalendarEditCapabilityV1, CalendarCommandErrorV1> {
        self.calendar()?.choose_method(request)
    }

    fn calendar(&self) -> Result<Arc<CalendarHolder>, CalendarCommandErrorV1> {
        read_lock(&self.inner.session)
            .graph
            .as_ref()
            .and_then(|graph| graph.slots.calendar.get_shared())
            .ok_or_else(CalendarCommandErrorV1::unavailable)
    }

    fn dashboard(&self) -> Result<Arc<DashboardHolder>, CommandErrorV1> {
        read_lock(&self.inner.session)
            .graph
            .as_ref()
            .and_then(|graph| graph.slots.dashboard.get_shared())
            .ok_or_else(CommandErrorV1::unavailable)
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
        if let Some(dashboard) = graph.slots.dashboard.get_shared() {
            let weak = Arc::downgrade(&self.inner);
            dashboard.set_listener(move || publish_weak(&weak));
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
        let sign_in = self.inner.sign_in.state();
        let auth = AuthSnapshotV1 {
            starting: sign_in.starting,
            saving: sign_in.saving,
            replacing_key: sign_in.replacing_key,
            logging_out: sign_in.logging_out,
            oauth_connecting: sign_in.oauth_connecting,
            oauth: sign_in.oauth,
            oauth_revoke_warning: sign_in.oauth_revoke_warning.clone(),
            owner_id: sign_in.owner_id.clone(),
            remember: false,
            error: sign_in.error.as_ref().map(|error| error.message.clone()),
            key_error: sign_in
                .key_error
                .as_ref()
                .map(|error| error.message.clone()),
            key_replaced: sign_in.key_replaced,
            can_logout_keep: sign_in
                .error
                .as_ref()
                .or(sign_in.key_error.as_ref())
                .map(|error| error.can_logout_keep),
        };
        let snapshot_owner_id = (!sign_in.owner_id.is_empty()).then_some(sign_in.owner_id.clone());
        if let Some(graph) = state.graph.as_ref() {
            let dashboard = graph.slots.dashboard.get();
            SessionSnapshotV1 {
                schema_version: SESSION_SNAPSHOT_SCHEMA,
                revision,
                generation: graph.session.connection_generation(),
                availability: SessionAvailabilityV1::Connected,
                connection_status: map_status(graph.session.reads.status()),
                owner_id: snapshot_owner_id.or_else(|| Some(graph.session.owner_id().to_string())),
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
                athlete_names: sign_in.athlete_names,
            }
        } else {
            SessionSnapshotV1 {
                schema_version: SESSION_SNAPSHOT_SCHEMA,
                revision,
                generation: 0,
                availability: state.availability.clone(),
                connection_status: ConnectionStatusV1::Disconnected,
                owner_id: snapshot_owner_id,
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
                athlete_names: sign_in.athlete_names,
            }
        }
    }
}

fn local_device_date(at: chrono::DateTime<chrono::Utc>) -> chrono::NaiveDate {
    at.with_timezone(&chrono::Local).date_naive()
}

fn calendar_graph(session: Arc<AppSession>) -> CalendarGraph {
    let calendar = Arc::new(CalendarHolder::from_session(Arc::clone(&session)));
    let dashboard = DashboardHolder::from_session(Arc::clone(&session));
    SessionGraph::new(session).with_typed_slots(CalendarGraphSlots {
        calendar: ServiceSlot::registered(calendar),
        dashboard: ServiceSlot::registered(dashboard),
    })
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
    use std::future::Future;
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
        ) -> BoxFuture<'a, Result<Option<RecoveryChallengeV1>, RecoveryPortFailure>> {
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
                    Ok(None)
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
                "finishedWrites": 0,
                "calendar": null,
                "dashboard": null,
                "dashboardGeneration": 0,
                "dashboardSelectionEpoch": null,
                "auth": {
                    "starting": true,
                    "saving": false,
                    "replacingKey": false,
                    "loggingOut": false,
                    "oauthConnecting": false,
                    "oauth": false,
                    "ownerId": "",
                    "remember": false,
                    "keyReplaced": false
                },
                "athleteNames": {}
            })
        );
    }

    #[test]
    fn disconnected_snapshot_keeps_holder_prefill_and_sanitized_errors() {
        tauri::async_runtime::block_on(async {
            let runtime = ApplicationRuntime::disconnected();
            runtime
                .auth_connect_key("owner".to_string(), String::new())
                .await
                .expect_err("empty key");
            let snapshot = runtime.snapshot();
            assert_eq!(None, snapshot.owner_id);
            assert_eq!("", snapshot.auth.owner_id);
            assert_eq!(
                Some("API key must not be empty"),
                snapshot.auth.error.as_deref()
            );
            assert_eq!(Some(false), snapshot.auth.can_logout_keep);
            assert!(serde_json::to_string(&snapshot)
                .expect("serialize snapshot")
                .contains("auth"));
        });
    }

    #[test]
    fn disconnected_dashboard_refresh_fails_closed() {
        tauri::async_runtime::block_on(async {
            let error = ApplicationRuntime::disconnected()
                .dashboard_refresh()
                .await
                .expect_err("disconnected Dashboard");
            assert_eq!("UNAVAILABLE", error.code);
        });
    }

    #[test]
    fn auth_commands_are_send_and_scrub_their_failures() {
        tauri::async_runtime::block_on(async {
            let runtime = ApplicationRuntime::disconnected();
            let future = runtime.auth_replace_key("top-secret-key".to_string());
            fn assert_send<T: Future + Send>(future: T) -> T {
                future
            }
            let future = assert_send(future);
            let error = future.await.expect_err("no connected account");
            assert_eq!("INVALID_INPUT", error.code);
            assert_eq!("There is no connected account.", error.message);
            assert!(!error.message.contains("top-secret-key"));

            let error = runtime
                .auth_connect_key(String::new(), String::new())
                .await
                .expect_err("invalid key");
            assert_eq!("INVALID_INPUT", error.code);
            assert!(!error.message.contains("top-secret-key"));
        });
    }

    #[test]
    fn desktop_clear_inspection_is_ready_and_refuses_unavailable_deletion() {
        tauri::async_runtime::block_on(async {
            let platform = DesktopConnectPlatform::disconnected();
            let inspection = platform.inspect_clear("owner").await.expect("inspection");
            let ClearInspection::Ready(permit) = inspection else {
                panic!("desktop has no journal");
            };
            platform
                .delete_safety_data("owner", permit)
                .await
                .expect_err("unavailable ports cannot delete data");
        });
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
                    attestation: Some(RecoveryAttestationV1 {
                        confirmed: true,
                        challenge: None,
                    }),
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
