//! The shared API-key sign-in, restore, replacement and logout state machine.
//!
//! Platform details (keychain, IndexedDB, transports and clocks) stay behind [`ConnectPlatform`].
//! This module deliberately contains no browser or Tauri types and never publishes a credential.

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, MutexGuard};

use chrono::{DateTime, NaiveDate, Utc};
use runningcoach_data::credentials::{
    Secret, SecretStoreAccess, API_KEY_ACCOUNT, OAUTH_TOKEN_ACCOUNT,
};
use runningcoach_data::dtos::AthleteDto;
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::oauth_authorization::OAuthAuthorization;
use runningcoach_data::oauth_protocol::OAUTH_SCOPES;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::AccountPreferencesAccess;
use runningcoach_domain::workout_model::DistanceUnit;

use crate::app_session::{AppSession, SessionPolicy};
use crate::athlete_reads::AthleteReads;
use crate::athlete_selection::AthleteSelection;
use crate::connected_session::ConnectedSession;
use crate::preferences_services::PreferencesServices;
use crate::write_coordinator::WriteAccess;

pub const WRITE_RUNNING_LOGOUT_MESSAGE: &str =
    "A plan write is still running. Log out once it finishes.";
pub const REPLACING_KEY_LOGOUT_MESSAGE: &str =
    "The API key is being replaced. Log out once it finishes.";
pub const WRITE_RUNNING_KEY_MESSAGE: &str =
    "A plan write is still running. Replace the key once it finishes.";
pub const UNREADABLE_KEY_MESSAGE: &str =
    "Could not read the API key already in the secret store, so the new key was not saved.";

/// Values intentionally accepted by the connect form. `Secret` keeps the key out of diagnostics.
#[derive(Clone)]
pub struct ApiKeyInput {
    pub owner_id: String,
    pub key: Secret,
}

impl std::fmt::Debug for ApiKeyInput {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("ApiKeyInput(***)")
    }
}

/// Stable, redacted failure categories. The messages never contain a key or raw client error.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AuthErrorKind {
    InvalidInput,
    Busy,
    Cancelled,
    WrongOwner,
    Unauthorized,
    Forbidden,
    NotFound,
    Network,
    Storage,
    Persistence,
    PersistenceRisk,
    ActiveWrite,
    ClearBusy,
    ClearPending,
    ClearLostOrUnreadable,
    DeleteFailed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthError {
    pub kind: AuthErrorKind,
    pub message: String,
    pub can_logout_keep: bool,
}

impl AuthError {
    pub fn new(kind: AuthErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            can_logout_keep: false,
        }
    }

    fn clear(kind: AuthErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            can_logout_keep: true,
        }
    }
}

impl std::fmt::Display for AuthError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for AuthError {}

/// A publishable sign-in snapshot. It contains no credential material.
pub struct SignInState<S> {
    pub owner_id: String,
    pub athlete_names: BTreeMap<String, String>,
    pub session: Option<Arc<S>>,
    pub starting: bool,
    pub saving: bool,
    pub replacing_key: bool,
    pub logging_out: bool,
    pub oauth: bool,
    pub oauth_connecting: bool,
    pub oauth_revoke_warning: Option<String>,
    pub remember_credentials: bool,
    pub error: Option<AuthError>,
    pub key_error: Option<AuthError>,
    pub key_replaced: bool,
    pub local_data_clear_count: u64,
}

impl<S> Clone for SignInState<S> {
    fn clone(&self) -> Self {
        Self {
            owner_id: self.owner_id.clone(),
            athlete_names: self.athlete_names.clone(),
            session: self.session.clone(),
            starting: self.starting,
            saving: self.saving,
            replacing_key: self.replacing_key,
            logging_out: self.logging_out,
            oauth: self.oauth,
            oauth_connecting: self.oauth_connecting,
            oauth_revoke_warning: self.oauth_revoke_warning.clone(),
            remember_credentials: self.remember_credentials,
            error: self.error.clone(),
            key_error: self.key_error.clone(),
            key_replaced: self.key_replaced,
            local_data_clear_count: self.local_data_clear_count,
        }
    }
}

impl<S> Default for SignInState<S> {
    fn default() -> Self {
        Self {
            owner_id: String::new(),
            athlete_names: BTreeMap::new(),
            session: None,
            starting: true,
            saving: false,
            replacing_key: false,
            logging_out: false,
            oauth: false,
            oauth_connecting: false,
            oauth_revoke_warning: None,
            remember_credentials: false,
            error: None,
            key_error: None,
            key_replaced: false,
            local_data_clear_count: 0,
        }
    }
}

impl<S> std::fmt::Debug for SignInState<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SignInState")
            .field("owner_id", &self.owner_id)
            .field("athlete_names", &self.athlete_names)
            .field("connected", &self.session.is_some())
            .field("starting", &self.starting)
            .field("saving", &self.saving)
            .field("replacing_key", &self.replacing_key)
            .field("logging_out", &self.logging_out)
            .field("oauth", &self.oauth)
            .field("oauth_connecting", &self.oauth_connecting)
            .finish()
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Operation {
    Restore,
    Connect,
    OAuth,
    Replace,
    Logout,
}

struct Inner<S> {
    state: SignInState<S>,
    active: Option<(u64, Operation)>,
    active_commit_started: bool,
    next_generation: u64,
}

pub struct SignInHolder<S> {
    platform: Arc<dyn ConnectPlatform<S>>,
    inner: Arc<Mutex<Inner<S>>>,
}

impl<S> SignInHolder<S>
where
    S: ConnectedSession + 'static,
{
    pub fn new(platform: Arc<dyn ConnectPlatform<S>>) -> Self {
        let remember_credentials = platform.remember_credentials().unwrap_or(false);
        Self {
            platform,
            inner: Arc::new(Mutex::new(Inner {
                state: SignInState {
                    remember_credentials,
                    ..Default::default()
                },
                active: None,
                active_commit_started: false,
                next_generation: 1,
            })),
        }
    }

    pub fn state(&self) -> SignInState<S> {
        lock(&self.inner).state.clone()
    }

    /// Runs a no-network saved-connection restore. A missing owner or credential is signed out.
    pub async fn restore(&self) -> Result<(), AuthError> {
        let claim = self.claim(Operation::Restore)?;
        let account = match self.platform.account_preferences().load_account().await {
            Ok(account) => account,
            Err(_) => {
                return self.fail(claim, storage_error("Could not read the saved account."));
            }
        };
        let Some(owner_id) = account.owner_athlete_id.clone() else {
            return self.finish_signed_out(claim);
        };
        if !valid_owner(&owner_id) {
            return self.fail(
                claim,
                AuthError::new(AuthErrorKind::WrongOwner, "The saved account is invalid."),
            );
        }
        let oauth = account.oauth_sign_in;
        let account_name = if oauth {
            OAUTH_TOKEN_ACCOUNT
        } else {
            API_KEY_ACCOUNT
        };
        let stored = match self.platform.secret_store().read(account_name).await {
            Ok(stored) => stored,
            Err(_) => {
                return self.fail(
                    claim,
                    storage_error(if oauth {
                        "Could not read the saved OAuth token from the secret store."
                    } else {
                        "Could not read the saved API key from the secret store."
                    }),
                );
            }
        };
        let Some(key) = stored else {
            return self.finish_signed_out(claim);
        };
        if key.trim().is_empty() {
            return self.finish_signed_out(claim);
        }
        if !claim.is_current(&self.inner) {
            return Err(cancelled());
        }
        let client = self.platform.client_for(ApiCredentials::new(key, oauth));
        let athlete_ids = AthleteSelection::athlete_ids_from(
            &owner_id,
            account.coached_athlete_ids.iter().cloned(),
        );
        let session = self
            .platform
            .open_session(client, owner_id.clone(), athlete_ids);
        let names = ordered_names(&account.athlete_names);
        self.publish(&claim, |state| {
            state.session = Some(session);
            state.owner_id = owner_id;
            state.athlete_names = names;
            state.starting = false;
            state.oauth = oauth;
        });
        Ok(())
    }

    /// Kotlin's `save`: validates, verifies the owner, commits credential/account and opens a session.
    pub async fn save(&self, input: ApiKeyInput) -> Result<(), AuthError> {
        self.connect_key(input).await
    }

    pub async fn connect_key(&self, input: ApiKeyInput) -> Result<(), AuthError> {
        let owner_id = input.owner_id.trim().to_string();
        let key = input.key.value.trim().to_string();
        if let Err(error) = validate_input(&owner_id, &key) {
            let mut inner = lock(&self.inner);
            if inner.active.is_none() {
                inner.state.error = Some(error.clone());
                inner.state.starting = false;
            }
            return Err(error);
        }
        self.cancel_uncommitted_oauth();
        let claim = self.claim(Operation::Connect)?;
        let client = self
            .platform
            .client_for(ApiCredentials::new(key.clone(), false));
        let profile = match self.platform.profile(&client, &owner_id).await {
            Ok(profile) => profile,
            Err(error) => {
                let mapped = profile_error(&owner_id, error, false);
                return self.fail(claim, mapped);
            }
        };
        if profile.id.trim() != owner_id {
            return self.fail(
                claim,
                AuthError::new(
                    AuthErrorKind::WrongOwner,
                    "intervals.icu returned a different athlete for the supplied owner id.",
                ),
            );
        }
        if !claim.is_current(&self.inner) {
            return Err(cancelled());
        }
        let previous = match self.read_previous_secret(&claim, API_KEY_ACCOUNT).await {
            Ok(previous) => previous,
            Err(error) => return self.fail(claim, error),
        };
        let committed = self
            .persist_commit(
                &claim,
                &client,
                &owner_id,
                profile.name.as_deref(),
                Secret::new(key),
                previous,
                None,
                API_KEY_ACCOUNT,
                false,
            )
            .await;
        match committed {
            Ok(()) => Ok(()),
            Err(error) => self.fail(claim, error),
        }
    }

    /// Claims a redirect round trip so a platform adapter can open a system browser or navigate.
    pub fn begin_oauth(&self) -> Result<u64, AuthError> {
        let mut inner = lock(&self.inner);
        if inner.active.is_some() {
            return Err(AuthError::new(
                AuthErrorKind::Busy,
                "Another sign-in operation is already running.",
            ));
        }
        let generation = inner.next_generation;
        inner.next_generation = inner.next_generation.wrapping_add(1);
        inner.active = Some((generation, Operation::OAuth));
        inner.active_commit_started = false;
        inner.state.oauth_connecting = true;
        inner.state.error = None;
        inner.state.oauth_revoke_warning = None;
        inner.state.starting = false;
        Ok(generation)
    }

    /// Finishes one platform-owned redirect attempt. Stale or cancelled attempts cannot exchange.
    pub async fn finish_oauth_claimed(
        &self,
        generation: u64,
        authorization: OAuthAuthorization,
    ) -> Result<(), AuthError> {
        let claim = OperationClaim {
            inner: Arc::clone(&self.inner),
            generation,
            operation: Operation::OAuth,
        };
        if !claim.is_current(&self.inner) {
            return Err(cancelled());
        }
        self.finish_oauth_claim(claim, authorization).await
    }

    /// Exchanges and commits a callback supplied by a browser redirect adapter.
    pub async fn finish_oauth(&self, authorization: OAuthAuthorization) -> Result<(), AuthError> {
        let generation = self.begin_oauth()?;
        self.finish_oauth_claimed(generation, authorization).await
    }

    pub async fn set_remember_credentials(&self, remember: bool) -> Result<(), AuthError> {
        let result = self.platform.set_remember_credentials(remember).await;
        let mut inner = lock(&self.inner);
        match result {
            Ok(()) => {
                inner.state.remember_credentials = remember;
                Ok(())
            }
            Err(error) => {
                inner.state.error = Some(error.clone());
                Err(error)
            }
        }
    }

    pub fn refuse_oauth_callback(&self, message: impl Into<String>) {
        let mut inner = lock(&self.inner);
        if inner.state.session.is_none() && inner.state.error.is_none() {
            inner.state.error = Some(AuthError::new(AuthErrorKind::InvalidInput, message));
        }
    }

    /// Cancels only the portion of the current OAuth attempt that has not committed a token.
    pub fn cancel_oauth(&self) -> bool {
        let mut inner = lock(&self.inner);
        if inner
            .active
            .is_some_and(|(_, operation)| operation == Operation::OAuth)
            && !inner.active_commit_started
        {
            inner.active = None;
            inner.active_commit_started = false;
            inner.state.oauth_connecting = false;
            inner.state.saving = false;
            return true;
        }
        false
    }

    /// Publishes a terminal redirect error for one still-current platform attempt.
    pub fn fail_oauth_attempt(&self, generation: u64, message: impl Into<String>) -> AuthError {
        let error = AuthError::new(AuthErrorKind::InvalidInput, message);
        let claim = OperationClaim {
            inner: Arc::clone(&self.inner),
            generation,
            operation: Operation::OAuth,
        };
        self.publish(&claim, |state| state.error = Some(error.clone()));
        error
    }

    /// Replaces an API key while retaining the selected athlete only when the new key can read it.
    pub async fn replace_key(&self, new_key: Secret) -> Result<(), AuthError> {
        let key = new_key.value.trim().to_string();
        if key.is_empty() {
            let error = AuthError::new(AuthErrorKind::InvalidInput, "API key must not be empty");
            let mut inner = lock(&self.inner);
            if inner.active.is_none() {
                inner.state.key_error = Some(error.clone());
            }
            return Err(error);
        }
        let (claim, session) = self.claim_session(Operation::Replace)?;
        if lock(&self.inner).state.oauth {
            drop(claim);
            let error = AuthError::new(
                AuthErrorKind::InvalidInput,
                "Disconnect OAuth before using an API key.",
            );
            let mut inner = lock(&self.inner);
            inner.state.key_error = Some(error.clone());
            return Err(error);
        }
        if !session.writes().in_flight().is_empty() || !session.writes().close() {
            self.publish(&claim, |state| {
                state.key_error = Some(AuthError::new(
                    AuthErrorKind::ActiveWrite,
                    WRITE_RUNNING_KEY_MESSAGE,
                ));
            });
            return Err(AuthError::new(
                AuthErrorKind::ActiveWrite,
                WRITE_RUNNING_KEY_MESSAGE,
            ));
        }
        let token = session.commit_token();
        let owner_id = session.owner_id().to_string();
        let selected = session.selected_athlete_id();
        let client = self
            .platform
            .client_for(ApiCredentials::new(key.clone(), false));
        let checked = self.platform.profile(&client, &owner_id).await;
        if !session.is_commit_current(&token) || !claim.is_current(&self.inner) {
            session.writes().reopen();
            return Err(cancelled());
        }
        let profile = match checked {
            Ok(profile) if profile.id.trim() == owner_id => profile,
            Ok(_) => {
                session.writes().reopen();
                let error = AuthError::new(
                    AuthErrorKind::WrongOwner,
                    "intervals.icu returned a different athlete for the supplied owner id.",
                );
                self.publish(&claim, |state| state.key_error = Some(error.clone()));
                return Err(error);
            }
            Err(error) => {
                session.writes().reopen();
                let error = profile_error(&owner_id, error, true);
                self.publish(&claim, |state| state.key_error = Some(error.clone()));
                return Err(error);
            }
        };

        let keep = if selected == owner_id {
            None
        } else {
            match self.platform.profile(&client, &selected).await {
                Ok(profile) if profile.id.trim() == selected => Some(selected),
                _ => None,
            }
        };
        if !session.is_commit_current(&token) || !claim.is_current(&self.inner) {
            session.writes().reopen();
            return Err(cancelled());
        }
        let previous = match self.read_previous_secret(&claim, API_KEY_ACCOUNT).await {
            Ok(previous) => previous,
            Err(error) => {
                session.writes().reopen();
                return self.replace_failure(claim, error);
            }
        };
        let replace_session = Arc::clone(&session);
        match self
            .persist_commit(
                &claim,
                &client,
                &owner_id,
                profile.name.as_deref(),
                Secret::new(key),
                previous,
                Some((replace_session.clone(), keep)),
                API_KEY_ACCOUNT,
                false,
            )
            .await
        {
            Ok(()) => Ok(()),
            Err(error) => {
                replace_session.writes().reopen();
                self.replace_failure(claim, error)
            }
        }
    }

    /// Logs out and optionally clears local safety data.
    pub async fn logout(&self, clear_local_data: bool) -> Result<(), AuthError> {
        let (claim, session) = self.claim_session(Operation::Logout)?;
        if !session.writes().in_flight().is_empty() || !session.writes().close() {
            let error = AuthError::new(AuthErrorKind::ActiveWrite, WRITE_RUNNING_LOGOUT_MESSAGE);
            self.publish(&claim, |state| state.error = Some(error.clone()));
            return Err(error);
        }
        let token = session.commit_token();
        let owner_id = session.owner_id().to_string();
        let oauth = lock(&self.inner).state.oauth;

        let clear_permit = if clear_local_data {
            match self.platform.inspect_clear(&owner_id).await {
                Ok(ClearInspection::Ready(permit)) => Some(permit),
                Ok(ClearInspection::Busy) => {
                    session.writes().reopen();
                    let error = AuthError::clear(
                        AuthErrorKind::ClearBusy,
                        "Local data is busy in another tab. Finish or recover that work, or log out and keep local data.",
                    );
                    self.publish(&claim, |state| state.error = Some(error.clone()));
                    return Err(error);
                }
                Ok(ClearInspection::Pending(operation)) => {
                    session.writes().reopen();
                    let error = AuthError::clear(
                        AuthErrorKind::ClearPending,
                        format!(
                            "Local data has a pending write ({operation}). Recover it before clearing, or log out and keep local data."
                        ),
                    );
                    self.publish(&claim, |state| state.error = Some(error.clone()));
                    return Err(error);
                }
                Ok(ClearInspection::LostOrUnreadable) => {
                    session.writes().reopen();
                    let error = AuthError::clear(
                        AuthErrorKind::ClearLostOrUnreadable,
                        "Local plan history is lost or unreadable. It was not deleted; log out and keep local data, or recover access.",
                    );
                    self.publish(&claim, |state| state.error = Some(error.clone()));
                    return Err(error);
                }
                Err(_) => {
                    session.writes().reopen();
                    let error = AuthError::clear(
                        AuthErrorKind::ClearLostOrUnreadable,
                        "Local plan history could not be inspected. It was not deleted; log out and keep local data.",
                    );
                    self.publish(&claim, |state| state.error = Some(error.clone()));
                    return Err(error);
                }
            }
        } else {
            None
        };
        if !session.is_commit_current(&token) || !claim.is_current(&self.inner) {
            session.writes().reopen();
            return Err(cancelled());
        }

        if let Some(permit) = clear_permit {
            if self
                .platform
                .delete_safety_data(&owner_id, permit)
                .await
                .is_err()
            {
                session.writes().reopen();
                let error = AuthError::clear(
                    AuthErrorKind::DeleteFailed,
                    "Local plan history could not be deleted. It was kept for recovery; close other tabs and try again, or log out and keep local data.",
                );
                self.publish(&claim, |state| state.error = Some(error.clone()));
                return Err(error);
            }
            if self
                .platform
                .account_preferences()
                .update_account(Arc::new(|_| AppPreferences::default()))
                .await
                .is_err()
            {
                session.writes().reopen();
                let error = AuthError::clear(
                    AuthErrorKind::Persistence,
                    "Local history was deleted, but the saved account could not be cleared. Try clear again, or log out and keep local data.",
                );
                self.publish(&claim, |state| state.error = Some(error.clone()));
                return Err(error);
            }
        }

        let revoke_failed = oauth && self.platform.revoke_oauth(session.client()).await.is_err();
        let revoke_warning = if revoke_failed {
            Some(
                "Sign-in stopped without revoking the access it granted. Revoke RunningCoach in intervals.icu Settings → Apps.".to_string(),
            )
        } else {
            None
        };
        let credential_account = if oauth {
            OAUTH_TOKEN_ACCOUNT
        } else {
            API_KEY_ACCOUNT
        };
        if self
            .platform
            .secret_store()
            .delete(credential_account)
            .await
            .is_err()
        {
            if !oauth || revoke_failed {
                session.writes().reopen();
            }
            let error = AuthError::new(
                AuthErrorKind::Storage,
                if oauth {
                    "Could not remove the OAuth token from the secret store. Try again."
                } else {
                    "Could not remove the API key from the secret store. Try again."
                },
            );
            self.publish(&claim, |state| {
                state.error = Some(error.clone());
                state.oauth_revoke_warning = revoke_warning.clone();
            });
            return Err(error);
        }

        let drained = self.platform.close_and_drain(&session).await;
        let names = lock(&self.inner).state.athlete_names.clone();
        self.publish(&claim, |state| {
            state.session = None;
            state.owner_id = if clear_local_data {
                String::new()
            } else {
                owner_id.clone()
            };
            state.athlete_names = if clear_local_data {
                BTreeMap::new()
            } else {
                names.clone()
            };
            state.error = None;
            state.key_error = None;
            state.key_replaced = false;
            state.starting = false;
            state.local_data_clear_count += u64::from(clear_local_data);
            state.oauth = false;
            state.oauth_revoke_warning = revoke_warning.clone();
        });
        if !drained {
            if !oauth || revoke_failed {
                session.writes().reopen();
            }
            return Err(AuthError::new(
                AuthErrorKind::PersistenceRisk,
                "Signed out, but the previous session did not finish closing.",
            ));
        }
        Ok(())
    }

    fn claim(&self, operation: Operation) -> Result<OperationClaim<S>, AuthError> {
        let mut inner = lock(&self.inner);
        if inner.active.is_some() {
            return Err(AuthError::new(
                AuthErrorKind::Busy,
                "Another sign-in operation is already running.",
            ));
        }
        let generation = inner.next_generation;
        inner.next_generation = inner.next_generation.wrapping_add(1);
        inner.active = Some((generation, operation));
        inner.active_commit_started = false;
        match operation {
            Operation::Restore => inner.state.starting = true,
            Operation::Connect => {
                inner.state.saving = true;
                inner.state.error = None;
                inner.state.starting = false;
            }
            Operation::OAuth => {
                inner.state.oauth_connecting = true;
                inner.state.error = None;
                inner.state.oauth_revoke_warning = None;
                inner.state.starting = false;
            }
            Operation::Replace => {
                if inner.state.logging_out {
                    inner.active = None;
                    return Err(AuthError::new(
                        AuthErrorKind::Busy,
                        "Log out is already running.",
                    ));
                }
                inner.state.replacing_key = true;
                inner.state.key_error = None;
                inner.state.key_replaced = false;
            }
            Operation::Logout => {
                if inner.state.replacing_key {
                    inner.active = None;
                    return Err(AuthError::new(
                        AuthErrorKind::Busy,
                        REPLACING_KEY_LOGOUT_MESSAGE,
                    ));
                }
                inner.state.logging_out = true;
                inner.state.error = None;
            }
        }
        Ok(OperationClaim {
            inner: Arc::clone(&self.inner),
            generation,
            operation,
        })
    }

    fn claim_session(
        &self,
        operation: Operation,
    ) -> Result<(OperationClaim<S>, Arc<S>), AuthError> {
        let claim = self.claim(operation)?;
        let Some(session) = lock(&self.inner).state.session.clone() else {
            drop(claim);
            return Err(AuthError::new(
                AuthErrorKind::InvalidInput,
                "There is no connected account.",
            ));
        };
        Ok((claim, session))
    }

    async fn finish_oauth_claim(
        &self,
        claim: OperationClaim<S>,
        authorization: OAuthAuthorization,
    ) -> Result<(), AuthError> {
        let client_id = option_env!("RUNNINGCOACH_OAUTH_CLIENT_ID")
            .unwrap_or(runningcoach_data::oauth_authorization::OAUTH_CLIENT_ID);
        if client_id.trim().is_empty() {
            return self.fail(
                claim,
                AuthError::new(
                    AuthErrorKind::InvalidInput,
                    "OAuth is not configured in this build. Use an API key, or ask the app distributor to configure its public client id.",
                ),
            );
        }
        let anonymous = self
            .platform
            .client_for(ApiCredentials::new(String::new(), false));
        let exchanged = anonymous
            .exchange_oauth_code(client_id, &authorization.code, &authorization.verifier)
            .await;
        let token = match exchanged {
            Ok(token) => token,
            Err(error) => {
                let message = if error.status.is_some() {
                    "Sign-in failed. Try again, or use an API key."
                } else {
                    "Could not complete sign-in. Check your connection and try again."
                };
                return self.fail(claim, AuthError::new(AuthErrorKind::Network, message));
            }
        };
        let mut connected = false;
        let result = async {
            if !has_all_oauth_scopes(&token.scope) {
                return Err(AuthError::new(
                    AuthErrorKind::InvalidInput,
                    "Not all required permissions were granted. Reconnect and allow every requested permission.",
                ));
            }
            let owner_id = token.athlete.id.trim().to_string();
            if !valid_owner(&owner_id) {
                return Err(AuthError::new(
                    AuthErrorKind::InvalidInput,
                    "intervals.icu did not return a valid signed-in account.",
                ));
            }
            if !claim.is_current(&self.inner) {
                return Err(cancelled());
            }
            let client = self
                .platform
                .client_for(ApiCredentials::new(token.access_token.clone(), true));
            let profile = self
                .platform
                .profile(&client, &owner_id)
                .await
                .map_err(|error| {
                    let status = error.status;
                    if matches!(status, Some(401 | 403 | 404)) {
                        AuthError::new(
                            match status {
                                Some(401) => AuthErrorKind::Unauthorized,
                                Some(403) => AuthErrorKind::Forbidden,
                                _ => AuthErrorKind::NotFound,
                            },
                            format!(
                                "intervals.icu refused the signed-in account (HTTP {}). Try again, or use an API key.",
                                status.unwrap()
                            ),
                        )
                    } else {
                        AuthError::new(
                            AuthErrorKind::Network,
                            "Could not check the signed-in account.",
                        )
                    }
                })?;
            if profile.id.trim() != owner_id {
                return Err(AuthError::new(
                    AuthErrorKind::WrongOwner,
                    "intervals.icu returned a different signed-in account.",
                ));
            }
            if !claim.is_current(&self.inner) {
                return Err(cancelled());
            }
            let previous = self
                .read_previous_secret(&claim, OAUTH_TOKEN_ACCOUNT)
                .await?;
            let previous_session = lock(&self.inner)
                .state
                .session
                .clone()
                .map(|session| (session, None));
            self.persist_commit(
                &claim,
                &client,
                &owner_id,
                profile.name.as_deref(),
                Secret::new(token.access_token.clone()),
                previous,
                previous_session,
                OAUTH_TOKEN_ACCOUNT,
                true,
            )
            .await?;
            connected = true;
            Ok(())
        }
        .await;

        if !connected {
            let revoke_client = self
                .platform
                .client_for(ApiCredentials::new(token.access_token, true));
            if self.platform.revoke_oauth(&revoke_client).await.is_err() {
                self.publish_oauth_revoke_warning();
            }
        }
        match result {
            Ok(()) => Ok(()),
            Err(error) => self.fail(claim, error),
        }
    }

    fn cancel_uncommitted_oauth(&self) {
        let mut inner = lock(&self.inner);
        if inner
            .active
            .is_some_and(|(_, operation)| operation == Operation::OAuth)
            && !inner.active_commit_started
        {
            inner.active = None;
            inner.active_commit_started = false;
            inner.state.oauth_connecting = false;
        }
    }

    fn begin_durable_commit(&self, claim: &OperationClaim<S>) -> bool {
        let mut inner = lock(&self.inner);
        if inner.active != Some((claim.generation, claim.operation)) {
            return false;
        }
        inner.active_commit_started = true;
        inner.state.saving = true;
        inner.state.oauth_connecting = false;
        true
    }

    async fn read_previous_secret(
        &self,
        claim: &OperationClaim<S>,
        account: &str,
    ) -> Result<Option<String>, AuthError> {
        let result = self
            .platform
            .secret_store()
            .read(account)
            .await
            .map_err(|_| {
                storage_error(if account == OAUTH_TOKEN_ACCOUNT {
                    "Could not read the OAuth token already in the secret store, so the new token was not saved."
                } else {
                    UNREADABLE_KEY_MESSAGE
                })
            })?;
        if !claim.is_current(&self.inner) {
            return Err(cancelled());
        }
        Ok(result)
    }

    #[allow(clippy::too_many_arguments)]
    async fn persist_commit(
        &self,
        claim: &OperationClaim<S>,
        client: &Arc<IntervalsClient>,
        owner_id: &str,
        owner_name: Option<&str>,
        key: Secret,
        previous: Option<String>,
        previous_session: Option<(Arc<S>, Option<String>)>,
        credential_account: &str,
        oauth: bool,
    ) -> Result<(), AuthError> {
        if let Some((old, _)) = &previous_session {
            if !self.platform.close_and_drain(old).await {
                return Err(AuthError::new(
                    AuthErrorKind::ActiveWrite,
                    WRITE_RUNNING_KEY_MESSAGE,
                ));
            }
        }
        if !self.begin_durable_commit(claim) {
            return Err(cancelled());
        }
        self.platform
            .secret_store()
            .write(credential_account, key)
            .await
            .map_err(|_| {
                storage_error(if oauth {
                    "Could not save the OAuth token to the secret store."
                } else {
                    "Could not save the API key to the secret store."
                })
            })?;

        let owner = owner_id.to_string();
        let name = owner_name
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .map(str::to_string);
        let transformed = self
            .platform
            .account_preferences()
            .update_account(Arc::new(move |mut prefs| {
                let coached = if prefs.owner_athlete_id.as_deref() == Some(owner.as_str()) {
                    prefs.coached_athlete_ids.clone()
                } else {
                    Vec::new()
                };
                prefs.owner_athlete_id = Some(owner.clone());
                prefs.coached_athlete_ids = AthleteSelection::athlete_ids_from(&owner, coached)
                    .into_iter()
                    .skip(1)
                    .collect();
                if let Some(name) = &name {
                    prefs.athlete_names.insert(owner.clone(), name.clone());
                }
                prefs.oauth_sign_in = oauth;
                prefs
            }))
            .await;
        let account = match transformed {
            Ok(account) => account,
            Err(_) => {
                let credential = if oauth { "OAuth token" } else { "API key" };
                return match self.rollback_secret(credential_account, previous).await {
                    Ok(()) => Err(AuthError::new(
                        AuthErrorKind::Persistence,
                        format!(
                            "The account could not be saved. The previous {credential} was restored."
                        ),
                    )),
                    Err(_) => Err(AuthError::new(
                        AuthErrorKind::PersistenceRisk,
                        format!(
                            "The account could not be saved, and restoring the previous {credential} in the secret store also failed."
                        ),
                    )),
                };
            }
        };
        let athlete_ids = AthleteSelection::athlete_ids_from(owner_id, account.coached_athlete_ids);
        let session =
            self.platform
                .open_session(Arc::clone(client), owner_id.to_string(), athlete_ids);
        if let Some(keep) = previous_session.and_then(|(_, keep)| keep) {
            if session.athlete_ids().iter().any(|id| id == &keep) {
                session.select(&keep).map_err(|_| {
                    AuthError::new(
                        AuthErrorKind::Persistence,
                        "Could not retain the selected athlete.",
                    )
                })?;
            }
        }
        let names = ordered_names(&account.athlete_names);
        let replacing = claim.operation == Operation::Replace;
        self.publish(claim, |state| {
            state.session = Some(session);
            state.owner_id = owner_id.to_string();
            state.athlete_names = names;
            state.saving = false;
            state.starting = false;
            state.error = None;
            state.key_error = None;
            state.key_replaced = replacing;
            state.oauth = oauth;
            state.oauth_connecting = false;
        });
        Ok(())
    }

    async fn rollback_secret(
        &self,
        credential_account: &str,
        previous: Option<String>,
    ) -> Result<(), AuthError> {
        let result = match previous {
            Some(secret) => {
                self.platform
                    .secret_store()
                    .write(credential_account, Secret::new(secret))
                    .await
            }
            None => {
                self.platform
                    .secret_store()
                    .delete(credential_account)
                    .await
            }
        };
        result.map_err(|_| {
            let credential = if credential_account == OAUTH_TOKEN_ACCOUNT {
                "OAuth token"
            } else {
                "API key"
            };
            AuthError::new(
                AuthErrorKind::PersistenceRisk,
                format!("Restoring the previous {credential} in the secret store also failed."),
            )
        })
    }

    fn publish(&self, claim: &OperationClaim<S>, update: impl FnOnce(&mut SignInState<S>)) {
        let mut inner = lock(&self.inner);
        if inner.active == Some((claim.generation, claim.operation)) {
            update(&mut inner.state);
        }
    }

    fn publish_oauth_revoke_warning(&self) {
        lock(&self.inner).state.oauth_revoke_warning = Some(
            "Sign-in stopped without revoking the access it granted. Revoke RunningCoach in intervals.icu Settings → Apps.".to_string(),
        );
    }

    fn fail(&self, claim: OperationClaim<S>, error: AuthError) -> Result<(), AuthError> {
        self.publish(&claim, |state| {
            if claim.operation == Operation::Replace {
                state.key_error = Some(error.clone());
            } else {
                state.error = Some(error.clone());
            }
        });
        Err(error)
    }

    fn replace_failure(&self, claim: OperationClaim<S>, error: AuthError) -> Result<(), AuthError> {
        let reported = if error.kind == AuthErrorKind::PersistenceRisk {
            AuthError::new(
                error.kind,
                format!(
                    "{} The current key may be lost when the app restarts; connect again if asked.",
                    error.message.trim_end_matches('.')
                ),
            )
        } else if error.message.contains("so the new key was not saved") {
            error
        } else {
            AuthError::new(
                error.kind,
                format!(
                    "{}. The current key is kept.",
                    error.message.trim_end_matches('.')
                ),
            )
        };
        self.publish(&claim, |state| {
            state.key_error = Some(reported.clone());
        });
        Err(reported)
    }

    fn finish_signed_out(&self, claim: OperationClaim<S>) -> Result<(), AuthError> {
        self.publish(&claim, |state| {
            state.session = None;
            state.starting = false;
            state.error = None;
        });
        Ok(())
    }

    #[cfg(test)]
    fn invalidate_active(&self) {
        let mut inner = lock(&self.inner);
        if let Some((generation, _)) = inner.active.take() {
            inner.next_generation = inner.next_generation.max(generation.wrapping_add(1));
        }
        inner.state.saving = false;
        inner.state.replacing_key = false;
        inner.state.logging_out = false;
    }
}

struct OperationClaim<S> {
    inner: Arc<Mutex<Inner<S>>>,
    generation: u64,
    operation: Operation,
}

impl<S> OperationClaim<S> {
    fn is_current(&self, actual: &Mutex<Inner<S>>) -> bool {
        lock(actual).active == Some((self.generation, self.operation))
    }
}

impl<S> Drop for OperationClaim<S> {
    fn drop(&mut self) {
        let mut inner = lock(&self.inner);
        if inner.active == Some((self.generation, self.operation)) {
            inner.active = None;
            inner.active_commit_started = false;
            inner.state.starting = false;
            inner.state.saving = false;
            inner.state.replacing_key = false;
            inner.state.logging_out = false;
            inner.state.oauth_connecting = false;
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn valid_owner(owner: &str) -> bool {
    !owner.is_empty() && owner.chars().any(|character| character != '.')
}

fn has_all_oauth_scopes(scope: &str) -> bool {
    let granted: std::collections::BTreeSet<&str> = scope
        .split(',')
        .map(str::trim)
        .filter(|scope| !scope.is_empty())
        .collect();
    OAUTH_SCOPES.split(',').all(|required| {
        granted.contains(required)
            || (required.ends_with(":READ") && {
                let write = required.replace(":READ", ":WRITE");
                granted.contains(write.as_str())
            })
    })
}

fn validate_input(owner: &str, key: &str) -> Result<(), AuthError> {
    if key.is_empty() {
        return Err(AuthError::new(
            AuthErrorKind::InvalidInput,
            "API key must not be empty",
        ));
    }
    if !valid_owner(owner) {
        return Err(AuthError::new(
            AuthErrorKind::InvalidInput,
            "Own athlete id must not be empty, \".\", \"..\" or only dots",
        ));
    }
    Ok(())
}

fn profile_error(owner: &str, error: IntervalsApiException, replacing: bool) -> AuthError {
    let status = error.status;
    let (kind, message) = match status {
        Some(401) => (
            AuthErrorKind::Unauthorized,
            if replacing {
                "intervals.icu refused this key (HTTP 401)".to_string()
            } else {
                format!("intervals.icu refused these athlete ids: {owner} (HTTP 401)")
            },
        ),
        Some(403) => (
            AuthErrorKind::Forbidden,
            if replacing {
                "intervals.icu refused this key (HTTP 403)".to_string()
            } else {
                format!("intervals.icu refused these athlete ids: {owner} (HTTP 403)")
            },
        ),
        Some(404) => (
            AuthErrorKind::NotFound,
            if replacing {
                "intervals.icu refused this key (HTTP 404)".to_string()
            } else {
                format!("intervals.icu refused these athlete ids: {owner} (HTTP 404)")
            },
        ),
        _ => (
            AuthErrorKind::Network,
            if replacing {
                "Could not check the new key.".to_string()
            } else {
                format!("Could not check athlete {owner}.")
            },
        ),
    };
    AuthError::new(kind, message)
}

fn storage_error(message: &str) -> AuthError {
    AuthError::new(AuthErrorKind::Storage, message)
}

fn cancelled() -> AuthError {
    AuthError::new(
        AuthErrorKind::Cancelled,
        "The sign-in operation was cancelled.",
    )
}

fn ordered_names(names: &indexmap::IndexMap<String, String>) -> BTreeMap<String, String> {
    names
        .iter()
        .filter_map(|(id, name)| {
            let trimmed = name.trim();
            (!trimmed.is_empty()).then(|| (id.clone(), trimmed.to_string()))
        })
        .collect()
}

/// A successful owner-library lock inspection for clear-local-data.
pub trait ClearInspectionPermit: MaybeSend + MaybeSync {}

pub enum ClearInspection {
    Ready(Box<dyn ClearInspectionPermit>),
    Busy,
    Pending(String),
    LostOrUnreadable,
}

/// Platform composition for sign-in. All state mutations and publication remain in the holder.
pub trait ConnectPlatform<S>: MaybeSend + MaybeSync
where
    S: ConnectedSession,
{
    fn secret_store(&self) -> &dyn SecretStoreAccess;

    fn account_preferences(&self) -> &dyn AccountPreferencesAccess;

    fn remember_credentials(&self) -> Option<bool> {
        None
    }

    fn set_remember_credentials(&self, _remember: bool) -> BoxFuture<'_, Result<(), AuthError>> {
        Box::pin(std::future::ready(Err(AuthError::new(
            AuthErrorKind::Storage,
            "Remembering credentials is not available on this device.",
        ))))
    }

    /// Constructs the existing data-layer client; this seam does not duplicate its transport.
    fn client_for(&self, credentials: ApiCredentials) -> Arc<IntervalsClient>;

    /// One best-effort revocation for a token that was delivered but not handed off.
    fn revoke_oauth<'a>(
        &'a self,
        client: &'a IntervalsClient,
    ) -> BoxFuture<'a, Result<(), IntervalsApiException>> {
        Box::pin(client.revoke_oauth())
    }

    /// Reads one profile with the supplied client.
    fn profile<'a>(
        &'a self,
        client: &'a IntervalsClient,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, IntervalsApiException>> {
        Box::pin(client.get_athlete(athlete_id))
    }

    /// Opens the session that owns `client` and the connection's shared graph state.
    fn open_session(
        &self,
        client: Arc<IntervalsClient>,
        owner_id: String,
        athlete_ids: Vec<String>,
    ) -> Arc<S>;

    /// Cancels and drains the connection before its client/session is discarded.
    fn close_and_drain<'a>(&'a self, session: &'a S) -> BoxFuture<'a, bool>;

    /// Acquires the owner-library lock and inspects pending work/store status without deleting.
    fn inspect_clear(&self, owner_id: &str) -> BoxFuture<'_, Result<ClearInspection, AuthError>>;

    /// Deletes only safety data while the permit from `inspect_clear` is still held.
    fn delete_safety_data<'a>(
        &'a self,
        owner_id: &'a str,
        permit: Box<dyn ClearInspectionPermit>,
    ) -> BoxFuture<'a, Result<(), AuthError>>;
}

/// Convenience compositor for an adapter that already supplies F2/F3 dependencies.
#[allow(clippy::too_many_arguments)]
#[cfg_attr(target_arch = "wasm32", allow(clippy::arc_with_non_send_sync))]
pub fn new_app_session(
    client: Arc<IntervalsClient>,
    owner_id: &str,
    athlete_ids: Vec<String>,
    writes: Arc<dyn WriteAccess>,
    preferences: PreferencesServices,
    now: impl Fn() -> DateTime<Utc> + MaybeSend + MaybeSync + 'static,
    device_date: impl Fn(DateTime<Utc>) -> NaiveDate + MaybeSend + MaybeSync + 'static,
    policy: SessionPolicy,
    display_unit: Option<DistanceUnit>,
) -> Result<Arc<AppSession>, AuthError> {
    let now = Arc::new(now);
    let reads_now = Arc::clone(&now);
    let device_date = Arc::new(device_date);
    let reads_device_date = Arc::clone(&device_date);
    let reads = AthleteReads::try_new(
        client,
        owner_id,
        athlete_ids,
        move || reads_now(),
        move |at| reads_device_date(at),
    )
    .map_err(|_| {
        AuthError::new(
            AuthErrorKind::Persistence,
            "The saved athlete roster is invalid.",
        )
    })?;
    Ok(Arc::new(AppSession::new(
        reads,
        writes,
        preferences,
        move || now(),
        move |at| device_date(at),
        policy,
        display_unit,
    )))
}

#[cfg(test)]
mod tests {
    use std::collections::VecDeque;
    use std::future::Future;
    use std::pin::Pin;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::task::{Context, Poll, Waker};

    use runningcoach_data::credentials::SecretStoreException;
    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::preference_records::AppPreferences;
    use runningcoach_data::preferences_access::{
        PreferencesAccess, PreferencesAccessException, SharedPreferencesTransform,
    };
    use runningcoach_data::reservation::ResourceSet;
    use runningcoach_data::transport_platform::{
        Platform, Transport, TransportFailure, TransportRequest, TransportResponse,
    };

    use crate::selected_athlete_session::SelectedAthleteSession;
    use crate::write_coordinator::WriteCoordinator;

    use super::*;

    const OWNER: &str = "i900001";
    const COACHED: &str = "i900002";
    const KEY: &str = "synthetic-key";
    const NEW_KEY: &str = "synthetic-new-key";

    #[derive(Default)]
    struct OAuthWire {
        scope: Mutex<Option<String>>,
        revoke_fails: AtomicBool,
        exchange_count: Mutex<usize>,
        revoke_count: Mutex<usize>,
        requests: Mutex<Vec<String>>,
    }

    struct OAuthTransport {
        wire: Arc<OAuthWire>,
    }

    impl Transport for OAuthTransport {
        fn send<'a>(
            &'a self,
            request: &'a TransportRequest<'a>,
        ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
            self.wire.requests.lock().unwrap().push(request.url.clone());
            let response = if request.url.ends_with("/api/oauth/token") {
                *self.wire.exchange_count.lock().unwrap() += 1;
                let scope = self
                    .wire
                    .scope
                    .lock()
                    .unwrap()
                    .clone()
                    .unwrap_or_else(|| OAUTH_SCOPES.to_string());
                TransportResponse {
                    status: 200,
                    body: format!(
                        r#"{{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"{scope}","athlete":{{"id":"{OWNER}","name":"Owner"}}}}"#
                    ),
                }
            } else if request.url.ends_with("/api/v1/disconnect-app") {
                *self.wire.revoke_count.lock().unwrap() += 1;
                TransportResponse {
                    status: if self.wire.revoke_fails.load(Ordering::SeqCst) {
                        503
                    } else {
                        200
                    },
                    body: "{}".to_string(),
                }
            } else {
                return Box::pin(std::future::ready(Err(TransportFailure {
                    kind: "Unexpected".to_string(),
                    message: "unexpected request".to_string(),
                })));
            };
            Box::pin(std::future::ready(Ok(response)))
        }
    }

    struct TestPlatform;

    impl Platform for TestPlatform {
        fn outgoing_user_agent(&self) -> Option<String> {
            None
        }

        fn replay_uncertain_writes(&self) -> bool {
            false
        }
    }

    struct PreferenceBackend;

    impl PreferencesAccess for PreferenceBackend {
        fn load_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            Box::pin(std::future::ready(Ok(AppPreferences::default())))
        }

        fn update_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
            transform: SharedPreferencesTransform,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            Box::pin(std::future::ready(Ok(transform(AppPreferences::default()))))
        }
    }

    #[derive(Default)]
    struct SecretState {
        value: Mutex<Option<String>>,
        read_fails: AtomicBool,
        writes_remaining: Mutex<Option<usize>>,
        delete_fails: AtomicBool,
        writes: Mutex<Vec<String>>,
    }

    struct FakeSecrets {
        state: Arc<SecretState>,
        order: Arc<Mutex<Vec<&'static str>>>,
    }

    impl SecretStoreAccess for FakeSecrets {
        fn location_label(&self) -> String {
            "test secret store".to_string()
        }

        fn read(
            &self,
            _account: &str,
        ) -> BoxFuture<'_, Result<Option<String>, SecretStoreException>> {
            self.order.lock().unwrap().push("secret-read");
            let result = if self.state.read_fails.load(Ordering::SeqCst) {
                Err(secret_error())
            } else {
                Ok(self.state.value.lock().unwrap().clone())
            };
            Box::pin(std::future::ready(result))
        }

        fn write(
            &self,
            _account: &str,
            secret: Secret,
        ) -> BoxFuture<'_, Result<(), SecretStoreException>> {
            self.order.lock().unwrap().push("secret-write");
            let mut remaining = self.state.writes_remaining.lock().unwrap();
            if remaining.is_some_and(|remaining| remaining == 0) {
                return Box::pin(std::future::ready(Err(secret_error())));
            }
            if let Some(count) = remaining.as_mut() {
                *count -= 1;
            }
            drop(remaining);
            self.state.writes.lock().unwrap().push(secret.value.clone());
            *self.state.value.lock().unwrap() = Some(secret.value);
            Box::pin(std::future::ready(Ok(())))
        }

        fn delete(&self, _account: &str) -> BoxFuture<'_, Result<(), SecretStoreException>> {
            self.order.lock().unwrap().push("secret-delete");
            if self.state.delete_fails.load(Ordering::SeqCst) {
                return Box::pin(std::future::ready(Err(secret_error())));
            }
            self.state.value.lock().unwrap().take();
            Box::pin(std::future::ready(Ok(())))
        }
    }

    struct AccountState {
        value: Mutex<AppPreferences>,
        read_fails: AtomicBool,
        update_fails: AtomicBool,
    }

    struct FakeAccounts {
        state: Arc<AccountState>,
        order: Arc<Mutex<Vec<&'static str>>>,
    }

    impl AccountPreferencesAccess for FakeAccounts {
        fn load_account(
            &self,
        ) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
            self.order.lock().unwrap().push("account-read");
            let result = if self.state.read_fails.load(Ordering::SeqCst) {
                Err(PreferencesAccessException::without_cause(
                    "account unavailable",
                    false,
                ))
            } else {
                Ok(self.state.value.lock().unwrap().clone())
            };
            Box::pin(std::future::ready(result))
        }

        fn update_account(
            &self,
            transform: SharedPreferencesTransform,
        ) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
            let next = transform(self.state.value.lock().unwrap().clone());
            self.order.lock().unwrap().push("account-write");
            if self.state.update_fails.load(Ordering::SeqCst) {
                return Box::pin(std::future::ready(Err(
                    PreferencesAccessException::without_cause("account write failed", false),
                )));
            }
            *self.state.value.lock().unwrap() = next.clone();
            Box::pin(std::future::ready(Ok(next)))
        }
    }

    #[derive(Clone)]
    enum ProfileReply {
        Athlete(String, Option<String>),
        Http(i32),
    }

    #[derive(Clone, Copy, Debug)]
    enum ClearMode {
        Ready,
        Busy,
        Pending,
        Lost,
    }

    struct ClearPermit {
        _description: &'static str,
    }

    impl ClearInspectionPermit for ClearPermit {}

    struct FakeConnectPlatform {
        secrets: FakeSecrets,
        accounts: FakeAccounts,
        profile_replies: Mutex<BTreeMap<String, VecDeque<ProfileReply>>>,
        profile_reads: Mutex<Vec<String>>,
        opened: Mutex<Vec<String>>,
        closed: Mutex<Vec<String>>,
        clear: Mutex<ClearMode>,
        clear_delete_fails: AtomicBool,
        pause_profile: AtomicBool,
        profile_gate: Arc<AtomicBool>,
        order: Arc<Mutex<Vec<&'static str>>>,
        oauth_wire: Arc<OAuthWire>,
    }

    impl FakeConnectPlatform {
        fn new() -> Self {
            let order = Arc::new(Mutex::new(Vec::new()));
            Self {
                secrets: FakeSecrets {
                    state: Arc::new(SecretState::default()),
                    order: Arc::clone(&order),
                },
                accounts: FakeAccounts {
                    state: Arc::new(AccountState {
                        value: Mutex::new(AppPreferences::default()),
                        read_fails: AtomicBool::new(false),
                        update_fails: AtomicBool::new(false),
                    }),
                    order: Arc::clone(&order),
                },
                profile_replies: Mutex::new(BTreeMap::new()),
                profile_reads: Mutex::new(Vec::new()),
                opened: Mutex::new(Vec::new()),
                closed: Mutex::new(Vec::new()),
                clear: Mutex::new(ClearMode::Ready),
                clear_delete_fails: AtomicBool::new(false),
                pause_profile: AtomicBool::new(false),
                profile_gate: Arc::new(AtomicBool::new(false)),
                order,
                oauth_wire: Arc::new(OAuthWire::default()),
            }
        }

        fn reply(&self, id: &str, reply: ProfileReply) {
            self.profile_replies
                .lock()
                .unwrap()
                .entry(id.to_string())
                .or_default()
                .push_back(reply);
        }

        fn store_account(&self, account: AppPreferences) {
            *self.accounts.state.value.lock().unwrap() = account;
        }

        fn store_key(&self, key: &str) {
            *self.secrets.state.value.lock().unwrap() = Some(key.to_string());
        }
    }

    impl ConnectPlatform<AppSession> for FakeConnectPlatform {
        fn secret_store(&self) -> &dyn SecretStoreAccess {
            &self.secrets
        }

        fn account_preferences(&self) -> &dyn AccountPreferencesAccess {
            &self.accounts
        }

        fn client_for(&self, credentials: ApiCredentials) -> Arc<IntervalsClient> {
            Arc::new(IntervalsClient::new(
                Box::new(OAuthTransport {
                    wire: Arc::clone(&self.oauth_wire),
                }),
                credentials,
                "https://test.invalid/api/v1".to_string(),
                Box::new(|_| Box::pin(std::future::ready(()))),
                Box::new(|_| {}),
                Box::new(TestPlatform),
            ))
        }

        fn profile<'a>(
            &'a self,
            _client: &'a IntervalsClient,
            athlete_id: &'a str,
        ) -> BoxFuture<'a, Result<AthleteDto, IntervalsApiException>> {
            self.profile_reads
                .lock()
                .unwrap()
                .push(athlete_id.to_string());
            let reply = self
                .profile_replies
                .lock()
                .unwrap()
                .get_mut(athlete_id)
                .and_then(VecDeque::pop_front)
                .unwrap_or_else(|| ProfileReply::Athlete(athlete_id.to_string(), None));
            let result = match reply {
                ProfileReply::Athlete(id, name) => Ok(athlete(id, name)),
                ProfileReply::Http(status) => Err(IntervalsApiException::without_cause(
                    "GET",
                    "athlete",
                    Some(status),
                    "redacted failure".to_string(),
                )),
            };
            if self.pause_profile.swap(false, Ordering::SeqCst) {
                Box::pin(GatedProfile {
                    ready: Arc::clone(&self.profile_gate),
                    result: Some(result),
                })
            } else {
                Box::pin(std::future::ready(result))
            }
        }

        fn open_session(
            &self,
            client: Arc<IntervalsClient>,
            owner_id: String,
            athlete_ids: Vec<String>,
        ) -> Arc<AppSession> {
            self.opened.lock().unwrap().push(owner_id.clone());
            let preferences = PreferencesServices::new(Arc::new(PreferenceBackend));
            new_app_session(
                client,
                &owner_id,
                athlete_ids,
                Arc::new(WriteCoordinator::new()),
                preferences,
                Utc::now,
                |at| at.date_naive(),
                SessionPolicy::default(),
                None,
            )
            .expect("valid test roster")
        }

        fn close_and_drain<'a>(&'a self, session: &'a AppSession) -> BoxFuture<'a, bool> {
            self.closed
                .lock()
                .unwrap()
                .push(session.owner_id().to_string());
            Box::pin(async move { session.close_and_drain().await })
        }

        fn inspect_clear(
            &self,
            _owner_id: &str,
        ) -> BoxFuture<'_, Result<ClearInspection, AuthError>> {
            self.order.lock().unwrap().push("clear-inspect");
            let result = match *self.clear.lock().unwrap() {
                ClearMode::Ready => ClearInspection::Ready(Box::new(ClearPermit {
                    _description: "owner-library",
                })),
                ClearMode::Busy => ClearInspection::Busy,
                ClearMode::Pending => ClearInspection::Pending("move workout".to_string()),
                ClearMode::Lost => ClearInspection::LostOrUnreadable,
            };
            Box::pin(std::future::ready(Ok(result)))
        }

        fn delete_safety_data<'a>(
            &'a self,
            _owner_id: &'a str,
            _permit: Box<dyn ClearInspectionPermit>,
        ) -> BoxFuture<'a, Result<(), AuthError>> {
            self.order.lock().unwrap().push("safety-delete");
            let result = if self.clear_delete_fails.load(Ordering::SeqCst) {
                Err(AuthError::new(AuthErrorKind::DeleteFailed, "delete failed"))
            } else {
                Ok(())
            };
            Box::pin(std::future::ready(result))
        }
    }

    struct GatedProfile {
        ready: Arc<AtomicBool>,
        result: Option<Result<AthleteDto, IntervalsApiException>>,
    }

    impl Future for GatedProfile {
        type Output = Result<AthleteDto, IntervalsApiException>;

        fn poll(mut self: Pin<&mut Self>, _context: &mut Context<'_>) -> Poll<Self::Output> {
            if self.ready.load(Ordering::SeqCst) {
                Poll::Ready(self.result.take().expect("profile completes once"))
            } else {
                Poll::Pending
            }
        }
    }

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = Context::from_waker(Waker::noop());
        loop {
            match future.as_mut().poll(&mut context) {
                Poll::Ready(value) => return value,
                Poll::Pending => std::thread::yield_now(),
            }
        }
    }

    fn athlete(id: String, name: Option<String>) -> AthleteDto {
        AthleteDto {
            id,
            name,
            sport_settings: Vec::new(),
            measurement_preference: None,
            form_as_percent: None,
            training_availability: None,
            timezone: None,
        }
    }

    fn secret_error() -> SecretStoreException {
        SecretStoreException::new("secret store unavailable".to_string(), None)
    }

    fn input(owner_id: &str, key: &str) -> ApiKeyInput {
        ApiKeyInput {
            owner_id: owner_id.to_string(),
            key: Secret::new(key),
        }
    }

    fn restored(platform: &Arc<FakeConnectPlatform>) -> SignInHolder<AppSession> {
        platform.store_account(AppPreferences {
            owner_athlete_id: Some(OWNER.to_string()),
            coached_athlete_ids: vec![COACHED.to_string()],
            ..Default::default()
        });
        platform.store_key(KEY);
        let holder = SignInHolder::new(platform.clone());
        block_on(holder.restore()).expect("restore");
        holder
    }

    #[test]
    fn connect_trims_inputs_verifies_and_commits_secret_before_account() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.reply(
            OWNER,
            ProfileReply::Athlete(OWNER.to_string(), Some("  Synthetic Runner  ".to_string())),
        );
        let holder = SignInHolder::new(platform.clone());

        block_on(holder.connect_key(input("  i900001  ", "  synthetic-key  "))).expect("connect");

        let state = holder.state();
        assert!(state.session.is_some());
        assert_eq!(OWNER, state.owner_id);
        assert_eq!(
            Some("Synthetic Runner"),
            state.athlete_names.get(OWNER).map(String::as_str)
        );
        assert_eq!(
            Some(KEY),
            platform.secrets.state.value.lock().unwrap().as_deref()
        );
        let order = platform.order.lock().unwrap();
        assert!(order
            .windows(2)
            .any(|pair| pair == ["secret-read", "secret-write"]));
        assert!(order
            .windows(2)
            .any(|pair| pair == ["secret-write", "account-write"]));
        assert!(!format!("{state:?}").contains(KEY));
    }

    #[test]
    fn invalid_owner_or_empty_key_sends_no_request_and_leaks_no_key() {
        let platform = Arc::new(FakeConnectPlatform::new());
        let holder = SignInHolder::new(platform.clone());
        for owner in ["", " ", ".", "..."] {
            let error = block_on(holder.connect_key(input(owner, KEY))).unwrap_err();
            assert_eq!(AuthErrorKind::InvalidInput, error.kind);
            assert!(!error.to_string().contains(KEY));
        }
        assert_eq!(
            AuthErrorKind::InvalidInput,
            block_on(holder.connect_key(input(OWNER, "  ")))
                .unwrap_err()
                .kind
        );
        assert!(platform.profile_reads.lock().unwrap().is_empty());
        assert!(platform.secrets.state.writes.lock().unwrap().is_empty());
    }

    #[test]
    fn wrong_owner_is_rejected_without_persisting() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.reply(OWNER, ProfileReply::Athlete("i999999".to_string(), None));
        let holder = SignInHolder::new(platform.clone());

        let error = block_on(holder.connect_key(input(OWNER, KEY))).unwrap_err();

        assert_eq!(AuthErrorKind::WrongOwner, error.kind);
        assert!(platform.secrets.state.writes.lock().unwrap().is_empty());
        assert!(holder.state().session.is_none());
    }

    #[test]
    fn rejected_statuses_are_distinct_and_safe() {
        for (status, kind) in [
            (401, AuthErrorKind::Unauthorized),
            (403, AuthErrorKind::Forbidden),
            (404, AuthErrorKind::NotFound),
        ] {
            let platform = Arc::new(FakeConnectPlatform::new());
            platform.reply(OWNER, ProfileReply::Http(status));
            let holder = SignInHolder::new(platform.clone());
            let error = block_on(holder.connect_key(input(OWNER, KEY))).unwrap_err();
            assert_eq!(kind, error.kind);
            assert!(error.message.contains(&format!("HTTP {status}")));
            assert!(!error.message.contains(KEY));
        }
    }

    #[test]
    fn restore_is_network_free_for_offline_signed_in_and_signed_out_states() {
        let platform = Arc::new(FakeConnectPlatform::new());
        let holder = SignInHolder::new(platform.clone());
        block_on(holder.restore()).unwrap();
        assert!(holder.state().session.is_none());
        assert!(!holder.state().starting);
        assert!(platform.profile_reads.lock().unwrap().is_empty());

        platform.store_account(AppPreferences {
            owner_athlete_id: Some(OWNER.to_string()),
            coached_athlete_ids: vec![COACHED.to_string()],
            ..Default::default()
        });
        platform.store_key(KEY);
        let restored = SignInHolder::new(platform.clone());
        block_on(restored.restore()).unwrap();
        assert_eq!(
            vec![OWNER, COACHED],
            restored.state().session.unwrap().athlete_ids()
        );
        assert!(platform.profile_reads.lock().unwrap().is_empty());
    }

    #[test]
    fn unreadable_restore_reports_storage_without_connecting() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.store_account(AppPreferences {
            owner_athlete_id: Some(OWNER.to_string()),
            ..Default::default()
        });
        platform
            .secrets
            .state
            .read_fails
            .store(true, Ordering::SeqCst);
        let holder = SignInHolder::new(platform.clone());

        assert_eq!(
            AuthErrorKind::Storage,
            block_on(holder.restore()).unwrap_err().kind
        );
        assert!(holder.state().session.is_none());
    }

    #[test]
    fn account_failure_restores_the_old_secret() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.store_key("synthetic-old-key");
        platform
            .accounts
            .state
            .update_fails
            .store(true, Ordering::SeqCst);
        let holder = SignInHolder::new(platform.clone());

        let error = block_on(holder.connect_key(input(OWNER, NEW_KEY))).unwrap_err();

        assert_eq!(AuthErrorKind::Persistence, error.kind);
        assert_eq!(
            Some("synthetic-old-key"),
            platform.secrets.state.value.lock().unwrap().as_deref()
        );
        assert_eq!(2, platform.secrets.state.writes.lock().unwrap().len());
        assert!(holder.state().session.is_none());
    }

    #[test]
    fn rollback_failure_is_reported_as_persistence_risk() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.store_key(KEY);
        *platform.secrets.state.writes_remaining.lock().unwrap() = Some(1);
        platform
            .accounts
            .state
            .update_fails
            .store(true, Ordering::SeqCst);
        let holder = SignInHolder::new(platform.clone());

        let error = block_on(holder.connect_key(input(OWNER, NEW_KEY))).unwrap_err();
        assert_eq!(AuthErrorKind::PersistenceRisk, error.kind);
        assert!(!error.to_string().contains(NEW_KEY));
    }

    #[test]
    fn replacement_retains_a_readable_selection_and_falls_back_for_refused_selection() {
        for keep in [true, false] {
            let platform = Arc::new(FakeConnectPlatform::new());
            let holder = restored(&platform);
            let old = holder.state().session.expect("old session");
            old.select(COACHED).unwrap();
            if keep {
                platform.reply(OWNER, ProfileReply::Athlete(OWNER.to_string(), None));
                platform.reply(COACHED, ProfileReply::Athlete(COACHED.to_string(), None));
            } else {
                platform.reply(OWNER, ProfileReply::Athlete(OWNER.to_string(), None));
                platform.reply(COACHED, ProfileReply::Http(403));
            }

            block_on(holder.replace_key(Secret::new(NEW_KEY))).expect("replace");

            let new = holder.state().session.expect("new session");
            assert_eq!(
                if keep { COACHED } else { OWNER },
                new.selected_athlete_id()
            );
            assert!(Arc::ptr_eq(&new, &holder.state().session.unwrap()));
            assert!(holder.state().key_replaced);
            assert_eq!(
                Some(NEW_KEY),
                platform.secrets.state.value.lock().unwrap().as_deref()
            );
        }
    }

    #[test]
    fn replacement_unreadable_or_store_failure_keeps_session_and_reopens_gate() {
        for unreadable in [true, false] {
            let platform = Arc::new(FakeConnectPlatform::new());
            let holder = restored(&platform);
            let old = holder.state().session.expect("old session");
            platform.reply(OWNER, ProfileReply::Athlete(OWNER.to_string(), None));
            if unreadable {
                platform
                    .secrets
                    .state
                    .read_fails
                    .store(true, Ordering::SeqCst);
            } else {
                *platform.secrets.state.writes_remaining.lock().unwrap() = Some(0);
            }

            assert!(block_on(holder.replace_key(Secret::new(NEW_KEY))).is_err());

            assert!(Arc::ptr_eq(&old, &holder.state().session.unwrap()));
            assert_eq!(
                Some(KEY),
                platform.secrets.state.value.lock().unwrap().as_deref()
            );
            assert!(old.writes().try_acquire(OWNER).is_some());
        }
    }

    #[test]
    fn replacement_refuses_an_active_write_before_reading_a_key() {
        let platform = Arc::new(FakeConnectPlatform::new());
        let holder = restored(&platform);
        let session = holder.state().session.unwrap();
        let permit = session.writes().try_acquire(OWNER).expect("permit");

        let error = block_on(holder.replace_key(Secret::new(NEW_KEY))).unwrap_err();

        assert_eq!(AuthErrorKind::ActiveWrite, error.kind);
        assert!(platform.profile_reads.lock().unwrap().is_empty());
        drop(permit);
        assert!(session.writes().try_acquire(OWNER).is_some());
    }

    #[test]
    fn clear_refuses_busy_pending_and_lost_before_any_deletion() {
        for mode in [ClearMode::Busy, ClearMode::Pending, ClearMode::Lost] {
            let platform = Arc::new(FakeConnectPlatform::new());
            *platform.clear.lock().unwrap() = mode;
            let holder = restored(&platform);
            let old = holder.state().session.expect("session");
            platform.order.lock().unwrap().clear();

            let error = block_on(holder.logout(true)).unwrap_err();

            assert!(error.can_logout_keep);
            assert!(Arc::ptr_eq(&old, &holder.state().session.unwrap()));
            assert!(old.writes().try_acquire(OWNER).is_some());
            let order = platform.order.lock().unwrap();
            assert_eq!(vec!["clear-inspect"], *order);
        }
    }

    #[test]
    fn keep_retains_history_and_clear_inspects_then_deletes_in_order() {
        let keep_platform = Arc::new(FakeConnectPlatform::new());
        let keep = restored(&keep_platform);
        let before = keep_platform.accounts.state.value.lock().unwrap().clone();
        block_on(keep.logout(false)).unwrap();
        assert_eq!(before, *keep_platform.accounts.state.value.lock().unwrap());
        assert!(keep.state().session.is_none());
        assert_eq!(OWNER, keep.state().owner_id);
        assert!(keep.state().athlete_names.is_empty());

        let clear_platform = Arc::new(FakeConnectPlatform::new());
        let clear = restored(&clear_platform);
        clear_platform.order.lock().unwrap().clear();
        block_on(clear.logout(true)).unwrap();
        let order = clear_platform.order.lock().unwrap();
        let inspect = order
            .iter()
            .position(|item| *item == "clear-inspect")
            .unwrap();
        let secret = order
            .iter()
            .position(|item| *item == "secret-delete")
            .unwrap();
        let safety = order
            .iter()
            .position(|item| *item == "safety-delete")
            .unwrap();
        let account = order
            .iter()
            .position(|item| *item == "account-write")
            .unwrap();
        assert!(inspect < safety && safety < account && account < secret);
        assert_eq!(1, clear.state().local_data_clear_count);
    }

    #[test]
    fn failed_clear_delete_keeps_the_session_and_credential_for_retry() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.clear_delete_fails.store(true, Ordering::SeqCst);
        let holder = restored(&platform);
        let session = holder.state().session.expect("session");

        let error = block_on(holder.logout(true)).unwrap_err();

        assert_eq!(AuthErrorKind::DeleteFailed, error.kind);
        assert!(Arc::ptr_eq(&session, &holder.state().session.unwrap()));
        assert_eq!(
            Some(KEY),
            platform.secrets.state.value.lock().unwrap().as_deref()
        );
        assert_eq!(0, holder.state().local_data_clear_count);
        assert!(holder.state().error.is_some());
        assert!(session.writes().try_acquire(OWNER).is_some());
    }

    #[test]
    fn logout_secret_delete_failure_keeps_session_and_reopens_gate() {
        let platform = Arc::new(FakeConnectPlatform::new());
        let holder = restored(&platform);
        let session = holder.state().session.expect("session");
        platform
            .secrets
            .state
            .delete_fails
            .store(true, Ordering::SeqCst);

        let error = block_on(holder.logout(false)).unwrap_err();

        assert_eq!(AuthErrorKind::Storage, error.kind);
        assert!(Arc::ptr_eq(&session, &holder.state().session.unwrap()));
        assert!(session.writes().try_acquire(OWNER).is_some());
    }

    #[test]
    fn claim_conflicts_once_and_a_stale_completion_never_publishes_or_persists() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.pause_profile.store(true, Ordering::SeqCst);
        let holder = SignInHolder::new(platform.clone());
        let mut first = Box::pin(holder.connect_key(input(OWNER, KEY)));
        let mut context = Context::from_waker(Waker::noop());
        assert_eq!(Poll::Pending, first.as_mut().poll(&mut context));

        assert_eq!(
            AuthErrorKind::Busy,
            block_on(holder.connect_key(input(OWNER, NEW_KEY)))
                .unwrap_err()
                .kind
        );
        holder.invalidate_active();
        platform.profile_gate.store(true, Ordering::SeqCst);
        assert_eq!(
            AuthErrorKind::Cancelled,
            match first.as_mut().poll(&mut context) {
                Poll::Ready(result) => result.unwrap_err().kind,
                Poll::Pending => panic!("the gated profile is ready"),
            }
        );
        assert!(holder.state().session.is_none());
        assert!(platform.secrets.state.writes.lock().unwrap().is_empty());
    }

    #[test]
    fn oauth_exchanges_once_verifies_bearer_and_commits_oauth_account() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform.reply(
            OWNER,
            ProfileReply::Athlete(OWNER.to_string(), Some("Owner".to_string())),
        );
        let holder = SignInHolder::new(platform.clone());

        block_on(holder.finish_oauth(oauth_authorization())).expect("OAuth connect");

        assert_eq!(1, *platform.oauth_wire.exchange_count.lock().unwrap());
        assert_eq!(0, *platform.oauth_wire.revoke_count.lock().unwrap());
        assert!(holder.state().oauth);
        assert!(holder.state().session.is_some());
        assert!(platform.accounts.state.value.lock().unwrap().oauth_sign_in);
        assert_eq!(
            Some("synthetic-oauth-token"),
            platform.secrets.state.value.lock().unwrap().as_deref()
        );
    }

    #[test]
    fn oauth_write_scope_satisfies_read_and_rejects_missing_permission() {
        let platform = Arc::new(FakeConnectPlatform::new());
        *platform.oauth_wire.scope.lock().unwrap() = Some(
            "ACTIVITY:WRITE,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE".to_string(),
        );
        let holder = SignInHolder::new(platform.clone());
        block_on(holder.finish_oauth(oauth_authorization())).expect("WRITE satisfies READ");
        assert!(holder.state().oauth);

        let platform = Arc::new(FakeConnectPlatform::new());
        *platform.oauth_wire.scope.lock().unwrap() =
            Some("ACTIVITY:READ,WELLNESS:READ".to_string());
        let holder = SignInHolder::new(platform.clone());
        let error = block_on(holder.finish_oauth(oauth_authorization())).unwrap_err();
        assert!(error.message.contains("Not all required permissions"));
        assert_eq!(1, *platform.oauth_wire.revoke_count.lock().unwrap());
        assert!(holder.state().session.is_none());
        assert!(platform.secrets.state.value.lock().unwrap().is_none());
    }

    #[test]
    fn oauth_cancel_after_exchange_revokes_and_suppresses_stale_success() {
        for revoke_fails in [false, true] {
            let platform = Arc::new(FakeConnectPlatform::new());
            platform.pause_profile.store(true, Ordering::SeqCst);
            platform
                .oauth_wire
                .revoke_fails
                .store(revoke_fails, Ordering::SeqCst);
            let holder = SignInHolder::new(platform.clone());
            let mut future = Box::pin(holder.finish_oauth(oauth_authorization()));
            let mut context = Context::from_waker(Waker::noop());
            assert_eq!(Poll::Pending, future.as_mut().poll(&mut context));

            assert!(holder.cancel_oauth());
            platform.profile_gate.store(true, Ordering::SeqCst);
            let result = match future.as_mut().poll(&mut context) {
                Poll::Ready(result) => result,
                Poll::Pending => panic!("the profile is ready"),
            };
            assert_eq!(AuthErrorKind::Cancelled, result.unwrap_err().kind);
            assert_eq!(1, *platform.oauth_wire.exchange_count.lock().unwrap());
            assert_eq!(1, *platform.oauth_wire.revoke_count.lock().unwrap());
            assert_eq!(revoke_fails, holder.state().oauth_revoke_warning.is_some());
            assert!(holder.state().session.is_none());
            assert!(platform.secrets.state.value.lock().unwrap().is_none());
        }
    }

    #[test]
    fn oauth_save_failure_revokes_and_revoke_failure_is_visible() {
        let platform = Arc::new(FakeConnectPlatform::new());
        platform
            .accounts
            .state
            .update_fails
            .store(true, Ordering::SeqCst);
        platform
            .oauth_wire
            .revoke_fails
            .store(true, Ordering::SeqCst);
        let holder = SignInHolder::new(platform.clone());

        let error = block_on(holder.finish_oauth(oauth_authorization())).unwrap_err();

        assert_eq!(AuthErrorKind::Persistence, error.kind);
        assert_eq!(1, *platform.oauth_wire.revoke_count.lock().unwrap());
        assert!(holder
            .state()
            .oauth_revoke_warning
            .as_deref()
            .is_some_and(|warning| warning.contains("Settings → Apps")));
        assert!(holder.state().session.is_none());
    }

    #[test]
    fn oauth_logout_revokes_and_restores_oauth_offline() {
        let platform = Arc::new(FakeConnectPlatform::new());
        let account = AppPreferences {
            owner_athlete_id: Some(OWNER.to_string()),
            oauth_sign_in: true,
            ..Default::default()
        };
        platform.store_account(account);
        platform.store_key("saved-oauth-token");
        let holder = SignInHolder::new(platform.clone());
        block_on(holder.restore()).expect("restore");
        assert!(holder.state().oauth);

        block_on(holder.logout(false)).expect("logout");

        assert_eq!(1, *platform.oauth_wire.revoke_count.lock().unwrap());
        assert!(holder.state().session.is_none());
        assert!(!holder.state().oauth);
        assert!(platform.secrets.state.value.lock().unwrap().is_none());
    }

    #[test]
    fn oauth_logout_reopens_only_when_a_failed_revoke_left_access_valid() {
        for revoke_fails in [false, true] {
            let platform = Arc::new(FakeConnectPlatform::new());
            platform
                .oauth_wire
                .revoke_fails
                .store(revoke_fails, Ordering::SeqCst);
            platform
                .secrets
                .state
                .delete_fails
                .store(true, Ordering::SeqCst);
            let account = AppPreferences {
                owner_athlete_id: Some(OWNER.to_string()),
                oauth_sign_in: true,
                ..Default::default()
            };
            platform.store_account(account);
            platform.store_key("saved-oauth-token");
            let holder = SignInHolder::new(platform.clone());
            block_on(holder.restore()).expect("restore");
            let session = holder.state().session.expect("session");

            assert_eq!(
                AuthErrorKind::Storage,
                block_on(holder.logout(false)).unwrap_err().kind
            );

            assert_eq!(
                revoke_fails,
                session.writes().try_acquire(OWNER).is_some(),
                "a successfully revoked OAuth session stays closed"
            );
            assert_eq!(revoke_fails, holder.state().oauth_revoke_warning.is_some());
        }
    }

    fn oauth_authorization() -> OAuthAuthorization {
        OAuthAuthorization::new(
            "synthetic-code".to_string(),
            "synthetic-verifier".to_string(),
        )
    }
}
