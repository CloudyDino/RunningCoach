//! Browser composition for the platform-independent A1 sign-in holder.
#![cfg_attr(target_arch = "wasm32", allow(clippy::arc_with_non_send_sync))]

use std::cell::RefCell;
use std::collections::BTreeSet;
use std::rc::Rc;
use std::sync::Arc;

use chrono::{DateTime, NaiveDate, Utc};
use js_sys::{Function, Object, Promise, Reflect};
use runningcoach_app::app_session::{AppSession, SessionPolicy};
use runningcoach_app::availability_probe::{
    AvailabilityCommissioningProbe, AvailabilityProbeReads,
};
use runningcoach_app::calendar_edit_gate::CalendarEditReadiness;
use runningcoach_app::calendar_holder::CalendarHolder;
use runningcoach_app::dashboard_holder::DashboardHolder;
use runningcoach_app::plan_write_session::{PlanWriteSession, VerificationSession};
use runningcoach_app::plan_writer::PlanWriter;
use runningcoach_app::preferences_services::PreferencesServices;
use runningcoach_app::session_graph::{ServiceSlot, SessionGraph};
use runningcoach_app::sign_in_holder::{
    ApiKeyInput, AuthError, AuthErrorKind, ClearInspection, ClearInspectionPermit, ConnectPlatform,
    SignInHolder,
};
use runningcoach_app::verification_runner::VerificationRunner;
use runningcoach_app::write_coordinator::WriteCoordinator;
use runningcoach_data::credentials::{Secret, SecretStoreAccess, SecretStoreException};
use runningcoach_data::dtos::EventDto;
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::{IntervalsClient, BASE_URL};
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::{
    AccountPreferencesAccess, PreferencesAccessException, SharedPreferencesTransform,
};
use runningcoach_domain::workout_model::DistanceUnit;
use serde::{Deserialize, Serialize};
use wasm_bindgen::prelude::*;
use wasm_bindgen::JsCast;
use wasm_bindgen_futures::JsFuture;
use web_sys::AbortSignal;

use crate::browser_plan::BrowserPlanRecovery;
use crate::browser_store::{BrowserClearInspection, BrowserClearPermit, BrowserOwnerStore};
use crate::browser_transport::{BrowserPlatform, BrowserTransport};
use crate::session::{self, AuthSnapshotV1, RecoveryRouter};

thread_local! {
    static BROWSER_SIGN_IN: RefCell<Option<Rc<BrowserSignIn>>> = const { RefCell::new(None) };
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BrowserAccount {
    owner_id: Option<String>,
    coached_ids: Vec<String>,
    names: std::collections::BTreeMap<String, String>,
    oauth: bool,
}

impl BrowserAccount {
    fn preferences(&self) -> AppPreferences {
        AppPreferences {
            owner_athlete_id: self.owner_id.clone(),
            coached_athlete_ids: self.coached_ids.clone(),
            athlete_names: self.names.clone().into_iter().collect(),
            oauth_sign_in: self.oauth,
            ..Default::default()
        }
    }

    fn from_preferences(preferences: &AppPreferences) -> Self {
        Self {
            owner_id: preferences.owner_athlete_id.clone(),
            coached_ids: preferences.coached_athlete_ids.clone(),
            names: preferences.athlete_names.clone().into_iter().collect(),
            oauth: preferences.oauth_sign_in,
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SignInErrorV1 {
    code: String,
    message: String,
    can_logout_keep: bool,
}

struct BrowserCredentialAccess {
    port: Object,
}

impl BrowserCredentialAccess {
    fn new(port: JsValue) -> Result<Self, JsValue> {
        let port = port
            .dyn_into::<Object>()
            .map_err(|_| browser_error("The browser credential adapter is invalid."))?;
        for name in [
            "locationLabel",
            "remember",
            "setRemember",
            "readSecret",
            "writeSecret",
            "deleteSecret",
            "loadAccount",
            "saveAccount",
        ] {
            let value = Reflect::get(&port, &JsValue::from_str(name))
                .map_err(|_| browser_error("The browser credential adapter is incomplete."))?;
            if !value.is_function() {
                return Err(browser_error(
                    "The browser credential adapter is incomplete.",
                ));
            }
        }
        Ok(Self { port })
    }

    fn callback(&self, name: &str) -> Function {
        Reflect::get(&self.port, &JsValue::from_str(name))
            .expect("configured callback exists")
            .unchecked_into()
    }

    fn call_no_args(&self, name: &str) -> Result<JsValue, ()> {
        self.callback(name).call0(&self.port).map_err(|_| ())
    }

    fn secret_failure() -> SecretStoreException {
        SecretStoreException::new(
            "The browser secret store could not be used.".to_string(),
            None,
        )
    }

    fn remember(&self) -> bool {
        self.call_no_args("remember")
            .ok()
            .and_then(|value| value.as_bool())
            .unwrap_or(false)
    }

    fn preferences_failure() -> PreferencesAccessException {
        PreferencesAccessException::without_cause(
            "The saved browser account could not be read or updated.",
            true,
        )
    }
}

impl SecretStoreAccess for BrowserCredentialAccess {
    fn location_label(&self) -> String {
        self.call_no_args("locationLabel")
            .ok()
            .and_then(|value| value.as_string())
            .unwrap_or_else(|| "browser storage".to_string())
    }

    fn read(&self, account: &str) -> BoxFuture<'_, Result<Option<String>, SecretStoreException>> {
        session::publish();
        let result = self
            .callback("readSecret")
            .call1(&self.port, &JsValue::from_str(account))
            .map_err(|_| Self::secret_failure())
            .and_then(|value| {
                if value.is_null() {
                    Ok(None)
                } else {
                    value.as_string().map(Some).ok_or_else(Self::secret_failure)
                }
            });
        Box::pin(async move { result })
    }

    fn write(
        &self,
        account: &str,
        secret: Secret,
    ) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        session::publish();
        let result = self
            .callback("writeSecret")
            .call2(
                &self.port,
                &JsValue::from_str(account),
                &JsValue::from_str(&secret.value),
            )
            .map(|_| ())
            .map_err(|_| Self::secret_failure());
        Box::pin(async move { result })
    }

    fn delete(&self, account: &str) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        session::publish();
        let result = self
            .callback("deleteSecret")
            .call1(&self.port, &JsValue::from_str(account))
            .map(|_| ())
            .map_err(|_| Self::secret_failure());
        Box::pin(async move { result })
    }
}

impl AccountPreferencesAccess for BrowserCredentialAccess {
    fn load_account(&self) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        session::publish();
        let result = self
            .call_no_args("loadAccount")
            .and_then(|value| {
                serde_wasm_bindgen::from_value::<BrowserAccount>(value).map_err(|_| ())
            })
            .map(|account| account.preferences())
            .map_err(|_| Self::preferences_failure());
        Box::pin(async move { result })
    }

    fn update_account(
        &self,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        session::publish();
        let result = self
            .call_no_args("loadAccount")
            .and_then(|value| {
                serde_wasm_bindgen::from_value::<BrowserAccount>(value).map_err(|_| ())
            })
            .map(|account| account.preferences())
            .and_then(|preferences| {
                let next = transform(preferences);
                let encoded = BrowserAccount::from_preferences(&next)
                    .serialize(
                        &serde_wasm_bindgen::Serializer::new().serialize_maps_as_objects(true),
                    )
                    .map_err(|_| ())?;
                self.callback("saveAccount")
                    .call1(&self.port, &encoded)
                    .map_err(|_| ())?;
                Ok(next)
            })
            .map_err(|_| Self::preferences_failure());
        Box::pin(async move { result })
    }
}

struct BrowserConnectPlatform {
    credentials: Arc<BrowserCredentialAccess>,
    abort_signal: RefCell<Option<AbortSignal>>,
    base_url: String,
}

impl BrowserConnectPlatform {
    fn set_abort_signal(&self, signal: Option<AbortSignal>) {
        *self.abort_signal.borrow_mut() = signal;
    }
}

impl ClearInspectionPermit for BrowserClearPermit {}

impl ConnectPlatform<AppSession> for BrowserConnectPlatform {
    fn secret_store(&self) -> &dyn SecretStoreAccess {
        self.credentials.as_ref()
    }

    fn account_preferences(&self) -> &dyn AccountPreferencesAccess {
        self.credentials.as_ref()
    }

    fn remember_credentials(&self) -> Option<bool> {
        Some(self.credentials.remember())
    }

    fn set_remember_credentials(&self, remember: bool) -> BoxFuture<'_, Result<(), AuthError>> {
        let result = self
            .credentials
            .callback("setRemember")
            .call1(&self.credentials.port, &JsValue::from_bool(remember))
            .map_err(|_| {
                platform_error(
                    AuthErrorKind::Storage,
                    "Could not change where your sign-in is kept. Allow site data and try again.",
                )
            });
        Box::pin(async move {
            result?;
            Ok(())
        })
    }

    fn client_for(&self, credentials: ApiCredentials) -> Arc<IntervalsClient> {
        session::publish();
        let transport = BrowserTransport::with_abort_signal(self.abort_signal.borrow().clone());
        Arc::new(IntervalsClient::new(
            Box::new(transport),
            credentials,
            self.base_url.clone(),
            Box::new(|millis| browser_delay(millis)),
            Box::new(|_| {}),
            Box::new(BrowserPlatform),
        ))
    }

    fn open_session(
        &self,
        client: Arc<IntervalsClient>,
        owner_id: String,
        athlete_ids: Vec<String>,
    ) -> Arc<AppSession> {
        let probe = Arc::new(BrowserAvailabilityProbeReads {
            client: Arc::clone(&client),
            owner_id: owner_id.clone(),
            athlete_ids: athlete_ids.clone(),
        });
        let mut store = BrowserOwnerStore::new(owner_id.clone()).expect("valid owner");
        store
            .register_availability_commissioning(
                true,
                Box::new(AvailabilityCommissioningProbe::new(probe)),
            )
            .expect("availability probe registration");
        let store = Arc::new(store);
        let preference_store: Arc<dyn runningcoach_data::preferences_access::PreferencesAccess> =
            Arc::<BrowserOwnerStore>::clone(&store);
        let session = runningcoach_app::sign_in_holder::new_app_session(
            client,
            &owner_id,
            athlete_ids,
            Arc::new(WriteCoordinator::new()),
            PreferencesServices::new(preference_store),
            browser_now,
            local_date,
            SessionPolicy::default(),
            None::<DistanceUnit>,
        )
        .expect("holder validates the athlete roster before opening a session");
        let readiness: Arc<dyn CalendarEditReadiness> = store;
        let calendar = Arc::new(CalendarHolder::from_session_with_readiness(
            Arc::clone(&session),
            readiness,
        ));
        let dashboard = DashboardHolder::from_session(Arc::clone(&session));
        let graph = Rc::new(SessionGraph::new(Arc::clone(&session)).with_typed_slots(
            session::CalendarGraphSlots {
                calendar: ServiceSlot::registered(calendar),
                dashboard: ServiceSlot::registered(dashboard),
            },
        ));
        let plan_recovery: Arc<dyn runningcoach_app::plan_write_recovery::PlanWriteRecovery> =
            Arc::new(BrowserOwnerStore::new(owner_id.clone()).expect("valid recovery owner"));
        let plan_session: Arc<dyn PlanWriteSession> = session.clone();
        let verification_session: Arc<dyn VerificationSession> = session.clone();
        let writer = Rc::new(PlanWriter::new(
            plan_session,
            Arc::new(VerificationRunner::new(verification_session)),
            Some(plan_recovery),
        ));
        let journal = Rc::new(BrowserOwnerStore::new(owner_id).expect("valid recovery owner"));
        let router = Rc::new(RecoveryRouter::new(Some(
            journal.clone() as Rc<dyn crate::session::PendingIntentLookup>
        )));
        BrowserPlanRecovery::new(writer)
            .register(&router)
            .expect("plan recovery operation is unique");
        session::attach_graph_with_recovery(graph, router);
        session
    }

    fn close_and_drain<'a>(&'a self, session: &'a AppSession) -> BoxFuture<'a, bool> {
        Box::pin(async move {
            let drained = session.close_and_drain().await;
            session::detach_graph();
            drained
        })
    }

    fn inspect_clear(&self, owner_id: &str) -> BoxFuture<'_, Result<ClearInspection, AuthError>> {
        session::publish();
        let owner_id = owner_id.to_string();
        Box::pin(async move {
            let store = BrowserOwnerStore::new(owner_id).map_err(|_| {
                platform_error(
                    AuthErrorKind::ClearLostOrUnreadable,
                    "Local plan history could not be inspected.",
                )
            })?;
            Ok(
                match store.inspect_for_clear().await.map_err(clear_error)? {
                    BrowserClearInspection::Ready(permit) => {
                        ClearInspection::Ready(Box::new(permit))
                    }
                    BrowserClearInspection::Busy => ClearInspection::Busy,
                    BrowserClearInspection::Pending(operation) => {
                        ClearInspection::Pending(operation)
                    }
                    BrowserClearInspection::LostOrUnreadable => ClearInspection::LostOrUnreadable,
                },
            )
        })
    }

    fn delete_safety_data<'a>(
        &'a self,
        owner_id: &'a str,
        permit: Box<dyn ClearInspectionPermit>,
    ) -> BoxFuture<'a, Result<(), AuthError>> {
        Box::pin(async move {
            let _permit = permit;
            let store = BrowserOwnerStore::new(owner_id.to_string()).map_err(|_| {
                platform_error(
                    AuthErrorKind::DeleteFailed,
                    "Local plan history could not be deleted.",
                )
            })?;
            store.delete_after_inspection().await.map_err(|_| {
                platform_error(
                    AuthErrorKind::DeleteFailed,
                    "Local plan history could not be deleted.",
                )
            })
        })
    }
}

struct BrowserSignIn {
    platform: Arc<BrowserConnectPlatform>,
    holder: SignInHolder<AppSession>,
}

impl BrowserSignIn {
    fn new(port: JsValue, base_url: String) -> Result<Self, JsValue> {
        let platform = Arc::new(BrowserConnectPlatform {
            credentials: Arc::new(BrowserCredentialAccess::new(port)?),
            abort_signal: RefCell::new(None),
            base_url,
        });
        let holder = SignInHolder::new(platform.clone());
        Ok(Self { platform, holder })
    }
}

/// Installs the JavaScript credential-store callback port. No credential is retained in a Rust
/// snapshot; the adapter remains in JavaScript storage.
#[wasm_bindgen(js_name = browser_configure)]
pub fn browser_configure(port: JsValue) -> Result<(), JsValue> {
    configure(port, BASE_URL.to_string())
}

/// Configures the A1 browser composition with the loopback URL embedded by the wasm-test build.
/// This export and its endpoint are absent from production Wasm.
#[cfg(feature = "browser-tests")]
#[wasm_bindgen(js_name = browser_configure_test)]
pub fn browser_configure_test(port: JsValue) -> Result<(), JsValue> {
    let base_url = test_base_url()?;
    configure(port, base_url)
}

fn configure(port: JsValue, base_url: String) -> Result<(), JsValue> {
    BROWSER_SIGN_IN.with(|slot| {
        let composition = Rc::new(BrowserSignIn::new(port, base_url)?);
        let weak = Rc::downgrade(&composition);
        session::set_auth_source(Rc::new(move || {
            let Some(composition) = weak.upgrade() else {
                return (AuthSnapshotV1::default(), Default::default());
            };
            let state = composition.holder.state();
            let error = state.error.as_ref();
            let key_error = state.key_error.as_ref();
            (
                AuthSnapshotV1 {
                    starting: state.starting,
                    saving: state.saving,
                    replacing_key: state.replacing_key,
                    logging_out: state.logging_out,
                    oauth_connecting: state.oauth_connecting,
                    oauth: state.oauth,
                    oauth_revoke_warning: state.oauth_revoke_warning.clone(),
                    owner_id: state.owner_id.clone(),
                    remember: state.remember_credentials,
                    key_replaced: state.key_replaced,
                    error: error.map(|value| value.message.clone()),
                    key_error: key_error.map(|value| value.message.clone()),
                    can_logout_keep: error
                        .or(key_error)
                        .is_some_and(|value| value.can_logout_keep),
                },
                state.athlete_names.clone(),
            )
        }));
        slot.replace(Some(composition));
        session::detach_graph();
        Ok(())
    })
}

#[cfg(feature = "browser-tests")]
fn test_base_url() -> Result<String, JsValue> {
    let base_url = option_env!("RUNNINGCOACH_TEST_UPSTREAM_URL")
        .ok_or_else(|| browser_error("The wasm-test loopback URL was not compiled in."))?;
    if !(base_url.starts_with("http://127.0.0.1:") || base_url.starts_with("http://localhost:"))
        || base_url.contains('@')
        || !base_url.ends_with("/api/v1")
    {
        return Err(browser_error(
            "The wasm-test loopback URL is not a safe loopback API URL.",
        ));
    }
    Ok(base_url.to_string())
}

#[wasm_bindgen(js_name = restore)]
pub async fn restore() -> Result<(), JsValue> {
    let composition = composition()?;
    session::publish();
    let result = composition.holder.restore().await;
    session::publish();
    result.map_err(export_error)
}

#[wasm_bindgen(js_name = connect_key)]
pub async fn connect_key(
    owner_id: String,
    key: String,
    signal: Option<AbortSignal>,
) -> Result<(), JsValue> {
    let composition = composition()?;
    composition.platform.set_abort_signal(signal.clone());
    let result = composition
        .holder
        .connect_key(ApiKeyInput {
            owner_id,
            key: Secret::new(key),
        })
        .await;
    composition.platform.set_abort_signal(None);
    if signal.as_ref().is_some_and(AbortSignal::aborted) {
        session::publish();
        return Err(export_cancelled());
    }
    session::publish();
    result.map_err(export_error)
}

#[wasm_bindgen(js_name = replace_key)]
pub async fn replace_key(key: String) -> Result<(), JsValue> {
    let composition = composition()?;
    let result = composition.holder.replace_key(Secret::new(key)).await;
    session::publish();
    result.map_err(export_error)
}

#[wasm_bindgen(js_name = logout)]
pub async fn logout(clear_local_data: bool) -> Result<(), JsValue> {
    let composition = composition()?;
    let result = composition.holder.logout(clear_local_data).await;
    session::publish();
    result.map_err(export_error)
}

#[wasm_bindgen(js_name = finish_oauth)]
pub async fn finish_oauth(code: String, verifier: String) -> Result<(), JsValue> {
    let composition = composition()?;
    let result = composition
        .holder
        .finish_oauth(
            runningcoach_data::oauth_authorization::OAuthAuthorization::new(code, verifier),
        )
        .await;
    session::publish();
    result.map_err(export_error)
}

#[wasm_bindgen(js_name = refuse_oauth)]
pub fn refuse_oauth(message: String) -> Result<(), JsValue> {
    composition()?.holder.refuse_oauth_callback(message);
    session::publish();
    Ok(())
}

#[wasm_bindgen(js_name = set_remember_credentials)]
pub async fn set_remember_credentials(remember: bool) -> Result<(), JsValue> {
    let composition = composition()?;
    let result = composition.holder.set_remember_credentials(remember).await;
    session::publish();
    result.map_err(export_error)
}

fn composition() -> Result<Rc<BrowserSignIn>, JsValue> {
    BROWSER_SIGN_IN
        .with(|slot| slot.borrow().clone())
        .ok_or_else(|| browser_error("The browser sign-in adapter is not configured."))
}

fn browser_now() -> DateTime<Utc> {
    DateTime::from_timestamp_millis(js_sys::Date::now() as i64)
        .expect("the browser clock is a representable instant")
}

struct BrowserAvailabilityProbeReads {
    client: Arc<IntervalsClient>,
    owner_id: String,
    athlete_ids: Vec<String>,
}

impl AvailabilityProbeReads for BrowserAvailabilityProbeReads {
    fn owner_id(&self) -> &str {
        &self.owner_id
    }

    fn athlete_ids(&self) -> Vec<String> {
        self.athlete_ids.clone()
    }

    fn today(&self) -> NaiveDate {
        browser_today()
    }

    fn events<'a>(
        &'a self,
        athlete_id: &'a str,
        first: &'a str,
        last: &'a str,
    ) -> BoxFuture<'a, Result<Vec<EventDto>, IntervalsApiException>> {
        let categories = BTreeSet::from([
            "SICK".to_string(),
            "INJURED".to_string(),
            "HOLIDAY".to_string(),
        ]);
        Box::pin(async move {
            self.client
                .get_events(athlete_id, first, last, &categories)
                .await
        })
    }
}

fn browser_today() -> NaiveDate {
    let now = js_sys::Date::new_0();
    NaiveDate::from_ymd_opt(
        now.get_full_year() as i32,
        now.get_month() + 1,
        now.get_date(),
    )
    .expect("browser date components are valid")
}

fn local_date(instant: DateTime<Utc>) -> NaiveDate {
    let milliseconds = (instant.timestamp_millis()) as f64;
    let date = js_sys::Date::new(&JsValue::from_f64(milliseconds));
    NaiveDate::from_ymd_opt(
        date.get_full_year() as i32,
        date.get_month() + 1,
        date.get_date(),
    )
    .unwrap_or_else(|| instant.date_naive())
}

fn browser_delay(milliseconds: u64) -> BoxFuture<'static, ()> {
    Box::pin(async move {
        let promise = Promise::new(&mut |resolve, _reject| {
            let delay = Closure::once(move || {
                let _ = resolve.call0(&JsValue::UNDEFINED);
            });
            set_timeout(delay.as_ref().unchecked_ref(), milliseconds as i32);
            delay.forget();
        });
        let _ = JsFuture::from(promise).await;
    })
}

#[wasm_bindgen]
extern "C" {
    #[wasm_bindgen(js_name = setTimeout)]
    fn set_timeout(callback: &Function, milliseconds: i32);
}

fn clear_error(_cause: crate::browser_store::BrowserStoreError) -> AuthError {
    platform_error(
        AuthErrorKind::ClearLostOrUnreadable,
        "Local plan history could not be inspected.",
    )
}

fn platform_error(kind: AuthErrorKind, message: impl Into<String>) -> AuthError {
    AuthError {
        kind,
        message: message.into(),
        can_logout_keep: true,
    }
}

fn export_error(error: AuthError) -> JsValue {
    let value = SignInErrorV1 {
        code: auth_code(error.kind).to_string(),
        message: error.message,
        can_logout_keep: error.can_logout_keep,
    };
    serde_wasm_bindgen::to_value(&value).unwrap_or_else(|_| browser_error("Sign-in failed."))
}

fn export_cancelled() -> JsValue {
    serde_wasm_bindgen::to_value(&SignInErrorV1 {
        code: "CANCELLED".to_string(),
        message: "The sign-in operation was cancelled.".to_string(),
        can_logout_keep: false,
    })
    .unwrap_or_else(|_| browser_error("The sign-in operation was cancelled."))
}

fn auth_code(kind: AuthErrorKind) -> &'static str {
    match kind {
        AuthErrorKind::InvalidInput => "INVALID_INPUT",
        AuthErrorKind::Busy => "REJECTED",
        AuthErrorKind::ActiveWrite => "ACTIVE_WRITE",
        AuthErrorKind::ClearBusy => "CLEAR_BUSY",
        AuthErrorKind::ClearPending => "CLEAR_PENDING",
        AuthErrorKind::Cancelled => "CANCELLED",
        AuthErrorKind::WrongOwner
        | AuthErrorKind::Unauthorized
        | AuthErrorKind::Forbidden
        | AuthErrorKind::NotFound => "REJECTED",
        AuthErrorKind::Network
        | AuthErrorKind::Storage
        | AuthErrorKind::Persistence
        | AuthErrorKind::PersistenceRisk
        | AuthErrorKind::DeleteFailed => "SERVICE_ERROR",
        AuthErrorKind::ClearLostOrUnreadable => "CLEAR_LOST_OR_UNREADABLE",
    }
}

fn browser_error(message: &str) -> JsValue {
    JsValue::from_str(message)
}

#[cfg(all(test, target_arch = "wasm32"))]
mod wasm_tests {
    use super::*;
    use wasm_bindgen_test::*;

    #[wasm_bindgen_test]
    fn sign_in_error_never_contains_input_material() {
        let input = "super-secret-api-key";
        let encoded = export_error(platform_error(
            AuthErrorKind::Network,
            "Could not check athlete owner.",
        ));
        let error: SignInErrorV1 = serde_wasm_bindgen::from_value(encoded).unwrap();
        assert!(!error.message.contains(input));
        assert_eq!(error.code, "SERVICE_ERROR");
    }

    #[wasm_bindgen_test]
    fn account_port_excludes_secret_fields() {
        let account = BrowserAccount::from_preferences(&AppPreferences {
            owner_athlete_id: Some("owner".to_string()),
            ..Default::default()
        });
        let value = serde_wasm_bindgen::to_value(&account).unwrap();
        assert!(Reflect::get(&value, &JsValue::from_str("secret"))
            .unwrap()
            .is_undefined());
        assert!(Reflect::get(&value, &JsValue::from_str("pending"))
            .unwrap()
            .is_undefined());
    }
}
