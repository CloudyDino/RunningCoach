//! Desktop `PreferencesAccess` (`DesktopPreferencesAccess.kt`).
//!
//! File operations run on Tokio's bounded blocking pool. Scoped preference access, the read-only
//! startup snapshot and credential metadata are intentionally separate ports over one serialized
//! store.

use std::path::PathBuf;
use std::sync::Arc;

use crate::desktop_secret_store::DesktopSecretStore;
use crate::maybe_send::BoxFuture;
use crate::preference_records::AppPreferences;
use crate::preferences_access::{
    AccountPreferencesAccess, PreferencesAccess, PreferencesAccessException,
    PreferencesStartupSnapshot, SharedPreferencesTransform,
};
use crate::preferences_store::{PreferencesStore, PreferencesStoreError};
use crate::reservation::ResourceSet;

/// The asynchronous desktop adapter. The same `Arc<PreferencesStore>` serializes all paths in one
/// runtime; the store's lock file serializes them with other processes too.
pub struct DesktopPreferencesAccess {
    store: Arc<PreferencesStore>,
}

impl DesktopPreferencesAccess {
    pub fn from_app_config_dir(config_dir: impl Into<PathBuf>) -> Self {
        Self {
            store: Arc::new(PreferencesStore::from_app_config_dir(config_dir)),
        }
    }

    pub fn from_store(store: PreferencesStore) -> Self {
        Self {
            store: Arc::new(store),
        }
    }

    pub fn state_path(&self) -> &std::path::Path {
        self.store.path()
    }

    pub fn store(&self) -> &Arc<PreferencesStore> {
        &self.store
    }

    pub fn clear_all(&self) -> BoxFuture<'_, Result<(), PreferencesAccessException>> {
        let store = self.store.clone();
        Box::pin(async move { spawn("clear stored preferences", move || store.clear_all()).await })
    }
}

impl PreferencesAccess for DesktopPreferencesAccess {
    fn load_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        let store = self.store.clone();
        let resources = resources.clone();
        Box::pin(async move {
            spawn("read scoped preferences", move || {
                store.load_scoped(&resources)
            })
            .await
        })
    }

    fn update_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        let store = self.store.clone();
        let resources = resources.clone();
        Box::pin(async move {
            spawn("save scoped preferences", move || {
                store.update_scoped(&resources, move |preferences| transform(preferences))
            })
            .await
        })
    }
}

impl PreferencesStartupSnapshot for DesktopPreferencesAccess {
    fn load_startup(&self) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        let store = self.store.clone();
        Box::pin(
            async move { spawn("read startup preferences", move || store.load_startup()).await },
        )
    }
}

impl AccountPreferencesAccess for DesktopPreferencesAccess {
    fn load_account(&self) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        let store = self.store.clone();
        Box::pin(
            async move { spawn("read credential metadata", move || store.load_account()).await },
        )
    }

    fn update_account(
        &self,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'_, Result<AppPreferences, PreferencesAccessException>> {
        let store = self.store.clone();
        Box::pin(async move {
            spawn("save credential metadata", move || {
                store.update_account(move |preferences| transform(preferences))
            })
            .await
        })
    }
}

/// The complete desktop credential wiring: account metadata in `state.json`, secrets only behind
/// [`SecretStore`](crate::credentials::SecretStore). This type itself never stores or formats a
/// secret.
pub struct DesktopCredentialPorts<S> {
    preferences: Arc<DesktopPreferencesAccess>,
    secret_store: DesktopSecretStore<S>,
}

impl<S> DesktopCredentialPorts<S> {
    pub fn new(preferences: DesktopPreferencesAccess, secret_store: S) -> Self {
        Self {
            preferences: Arc::new(preferences),
            secret_store: DesktopSecretStore::new(secret_store),
        }
    }

    pub fn preferences(&self) -> &Arc<DesktopPreferencesAccess> {
        &self.preferences
    }

    pub fn secret_store(&self) -> &DesktopSecretStore<S> {
        &self.secret_store
    }
}

async fn spawn<T>(
    operation: &str,
    action: impl FnOnce() -> Result<T, PreferencesStoreError> + Send + 'static,
) -> Result<T, PreferencesAccessException>
where
    T: Send + 'static,
{
    let result = tokio::task::spawn_blocking(action).await.map_err(|_| {
        PreferencesAccessException::without_cause(
            &format!("Could not {operation}: the blocking task stopped"),
            false,
        )
    })?;
    result.map_err(|error| {
        PreferencesAccessException::new(
            format!("{operation}: {error}"),
            Some(Box::new(error)),
            false,
        )
    })
}
