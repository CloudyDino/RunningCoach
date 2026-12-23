//! Bounded blocking-I/O adapter for the synchronous native [`SecretStore`].

use std::sync::Arc;

use crate::credentials::{Secret, SecretStore, SecretStoreAccess, SecretStoreException};
use crate::maybe_send::BoxFuture;

/// Runs all operations on Tokio's bounded blocking pool and never exposes the concrete keyring
/// implementation to Tauri commands.
pub struct DesktopSecretStore<S> {
    store: Arc<S>,
}

impl<S> DesktopSecretStore<S> {
    pub fn new(store: S) -> Self {
        Self {
            store: Arc::new(store),
        }
    }

    fn task_error(operation: &str) -> SecretStoreException {
        SecretStoreException::new(
            format!("OS secret store unavailable: {operation} worker stopped"),
            None,
        )
    }
}

impl<S> SecretStoreAccess for DesktopSecretStore<S>
where
    S: SecretStore + Send + Sync + 'static,
{
    fn location_label(&self) -> String {
        self.store.location_label()
    }

    fn read(&self, account: &str) -> BoxFuture<'_, Result<Option<String>, SecretStoreException>> {
        let store = self.store.clone();
        let account = account.to_string();
        Box::pin(async move {
            tokio::task::spawn_blocking(move || store.read(&account))
                .await
                .map_err(|_| Self::task_error("read"))?
        })
    }

    fn write(
        &self,
        account: &str,
        secret: Secret,
    ) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        let store = self.store.clone();
        let account = account.to_string();
        Box::pin(async move {
            tokio::task::spawn_blocking(move || store.write(&account, &secret.value))
                .await
                .map_err(|_| Self::task_error("write"))?
        })
    }

    fn delete(&self, account: &str) -> BoxFuture<'_, Result<(), SecretStoreException>> {
        let store = self.store.clone();
        let account = account.to_string();
        Box::pin(async move {
            tokio::task::spawn_blocking(move || store.delete(&account))
                .await
                .map_err(|_| Self::task_error("delete"))?
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::sync::Mutex;

    struct MemorySecretStore {
        values: Mutex<HashMap<String, String>>,
    }

    impl SecretStore for MemorySecretStore {
        fn location_label(&self) -> String {
            "test secret store".to_string()
        }

        fn read(&self, account: &str) -> Result<Option<String>, SecretStoreException> {
            Ok(self.values.lock().expect("values").get(account).cloned())
        }

        fn write(&self, account: &str, secret: &str) -> Result<(), SecretStoreException> {
            self.values
                .lock()
                .expect("values")
                .insert(account.to_string(), secret.to_string());
            Ok(())
        }

        fn delete(&self, account: &str) -> Result<(), SecretStoreException> {
            self.values.lock().expect("values").remove(account);
            Ok(())
        }
    }

    #[tokio::test]
    async fn secret_operations_are_async_and_secrets_stay_out_of_state() {
        let store = DesktopSecretStore::new(MemorySecretStore {
            values: Mutex::new(HashMap::new()),
        });
        const ACCOUNT: &str = "synthetic-account";
        const VALUE: &str = "synthetic-value";

        assert_eq!(store.location_label(), "test secret store");
        store
            .write(ACCOUNT, Secret::new(VALUE))
            .await
            .expect("write");
        assert_eq!(
            store.read(ACCOUNT).await.expect("read").as_deref(),
            Some(VALUE)
        );
        store.delete(ACCOUNT).await.expect("delete");
        assert_eq!(store.read(ACCOUNT).await.expect("read"), None);
        assert_eq!(format!("{:?}", Secret::new(VALUE)), "***");
    }
}
