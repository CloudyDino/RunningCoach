//! The keyring-backed [`SecretStore`] (slice 00 F2), mirroring `main/data/SecretStore.kt`.
//!
//! Kotlin's `KeyringSecretStore` wraps the java-keyring facade; this is the Rust counterpart over
//! the `keyring` crate's `Entry` API. The [`SecretStore`] seam, [`Secret`], [`SecretStoreException`]
//! and the account constants live in [`credentials`](crate::credentials) (ported from
//! `Credentials.kt`); this module is the one implementation that talks to the OS.
//!
//! Behaviour mirrors the Kotlin oracle and the F2 brief:
//!
//! - the keychain **service** is the Tauri bundle identifier, *not* Kotlin's `RunningCoach`, so the
//!   two apps never share or overwrite entries (slice 00: "a new keychain service equal to the
//!   Tauri bundle identifier"); the accounts are the existing named constants;
//! - a **missing entry** is a normal result — `read` gives `Ok(None)` and `delete` does nothing —
//!   while denied, locked, unavailable and ambiguous entries are [`SecretStoreException`]s;
//! - the error **message never contains the secret** and the cause is dropped, because keyring's
//!   `BadEncoding` and `Ambiguous` variants carry the stored bytes / matching credentials in their
//!   `Debug`, so chaining them could put a secret into a log or an IPC result;
//! - operations are **serialized** against one store: the OS secret stores (especially the
//!   dbus-based Secret Service) are not reliable under concurrent access from several threads;
//! - the `keyring` dependency is declared once per platform with exactly one real backend, so the
//!   in-memory mock keyring uses when no backend feature applies can never be the fallback.
//!
//! Synchronous keyring I/O is the caller's to bound (run it on a blocking task); this module owns
//! the store, not the executor.

use crate::credentials::{SecretStore, SecretStoreException};
use std::sync::{Mutex, MutexGuard};

/// The keychain service the secrets are kept under: the Tauri bundle identifier
/// (`apps/desktop/src-tauri/tauri.conf.json`), deliberately *not* Kotlin's `RunningCoach` service,
/// so the two apps never share or overwrite entries.
pub const SECRET_STORE_SERVICE: &str = "com.cloudydino.runningcoach";

/// The OS secret store `os` uses, as the user knows it (Kotlin's `secretStoreLocation`).
fn secret_store_location(os: &str) -> &'static str {
    let os = os.to_lowercase();
    if os.starts_with("mac") {
        "macOS Keychain"
    } else if os.starts_with("windows") {
        "Windows Credential Manager"
    } else {
        "Secret Service"
    }
}

/// Whether a keyring failure means the entry simply does not exist (Kotlin's `isMissingEntry`).
///
/// java-keyring threw one `PasswordAccessException` for both a missing entry and a denied access, so
/// Kotlin classified by matching the backend's message text. keyring's typed [`keyring::Error`]
/// names the case directly: only [`keyring::Error::NoEntry`] is a missing entry.
fn is_missing_entry(error: &keyring::Error) -> bool {
    matches!(error, keyring::Error::NoEntry)
}

/// The redacted error for a denied, locked, unavailable or otherwise failed operation.
///
/// The message names the operation but never the secret, and the cause is dropped: keyring's
/// `BadEncoding` (stored bytes) and `Ambiguous` (matching credentials) variants expose secret
/// material through their `Debug`, so keeping the cause could leak a secret into a log or an IPC
/// result. The Kotlin oracle chains its cause safely only because its platform exception never
/// carries the secret; that guarantee does not transfer to keyring's error type.
fn unavailable(operation: &str) -> SecretStoreException {
    SecretStoreException::new(
        format!("OS secret store unavailable: {operation} failed"),
        None,
    )
}

/// [`SecretStore`] backed by the OS keychain, Windows Credential Manager or freedesktop Secret
/// Service (Kotlin's `KeyringSecretStore`).
pub struct KeyringSecretStore {
    /// Serializes operations against this store: the underlying stores are not reliable under
    /// concurrent access from several threads (keyring's own caveat, and the F2 brief's
    /// "serialize same-store operations"). The payload is unit — the mutex protects serialisation,
    /// not shared state, so a poisoned lock is recovered rather than failed.
    serial: Mutex<()>,
}

impl KeyringSecretStore {
    pub fn new() -> Self {
        Self {
            serial: Mutex::new(()),
        }
    }

    /// Takes the serialisation guard for one operation, recovering a poisoned lock (the payload is
    /// unit, so there is no shared state a panic could have corrupted).
    fn serialised(&self) -> MutexGuard<'_, ()> {
        self.serial
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Default for KeyringSecretStore {
    fn default() -> Self {
        Self::new()
    }
}

impl SecretStore for KeyringSecretStore {
    fn location_label(&self) -> String {
        secret_store_location(std::env::consts::OS).to_string()
    }

    fn read(&self, account: &str) -> Result<Option<String>, SecretStoreException> {
        let _serial = self.serialised();
        let entry =
            keyring::Entry::new(SECRET_STORE_SERVICE, account).map_err(|_| unavailable("read"))?;
        match entry.get_password() {
            Ok(password) => Ok(Some(password)),
            Err(error) if is_missing_entry(&error) => Ok(None),
            Err(_) => Err(unavailable("read")),
        }
    }

    fn write(&self, account: &str, secret: &str) -> Result<(), SecretStoreException> {
        let _serial = self.serialised();
        let entry =
            keyring::Entry::new(SECRET_STORE_SERVICE, account).map_err(|_| unavailable("write"))?;
        // The secret is handed to the OS store and never echoed: a failure is the same redacted
        // error, with no cause, so nothing on this path can carry the secret out.
        entry.set_password(secret).map_err(|_| unavailable("write"))
    }

    fn delete(&self, account: &str) -> Result<(), SecretStoreException> {
        let _serial = self.serialised();
        let entry = keyring::Entry::new(SECRET_STORE_SERVICE, account)
            .map_err(|_| unavailable("delete"))?;
        match entry.delete_credential() {
            Ok(()) => Ok(()),
            // Deleting a missing entry does nothing (idempotent), as the trait documents.
            Err(error) if is_missing_entry(&error) => Ok(()),
            Err(_) => Err(unavailable("delete")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Kotlin: `Settings names the OS store the key is kept in (SPEC AC 121)`.
    #[test]
    fn settings_names_the_os_store_the_key_is_kept_in() {
        assert_eq!(secret_store_location("Mac OS X"), "macOS Keychain");
        assert_eq!(
            secret_store_location("Windows 11"),
            "Windows Credential Manager"
        );
        assert_eq!(secret_store_location("Linux"), "Secret Service");
    }

    // The service is the bundle identifier, never Kotlin's `RunningCoach` (slice 00 F2).
    #[test]
    fn the_service_is_the_tauri_bundle_identifier_not_kt_service() {
        assert_eq!(SECRET_STORE_SERVICE, "com.cloudydino.runningcoach");
        assert_ne!(SECRET_STORE_SERVICE, "RunningCoach");
    }

    // Kotlin: `a missing entry reads as null` vs `a denied or failed read is a secret store error`.
    // Only `NoEntry` is a missing entry; every other failure is an error.
    #[test]
    fn only_a_missing_entry_is_a_normal_result() {
        assert!(is_missing_entry(&keyring::Error::NoEntry));
        assert!(!is_missing_entry(&keyring::Error::BadEncoding(vec![
            1, 2, 3
        ])));
        assert!(!is_missing_entry(&keyring::Error::TooLong(
            "service".to_string(),
            100
        )));
        assert!(!is_missing_entry(&keyring::Error::Invalid(
            "account".to_string(),
            "empty".to_string()
        )));
        assert!(!is_missing_entry(&keyring::Error::NoStorageAccess(
            Box::new(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "locked"
            ))
        )));
        assert!(!is_missing_entry(&keyring::Error::PlatformFailure(
            Box::new(std::io::Error::other("failed"))
        )));
    }

    // Kotlin: `a failed write is a secret store error without the secret` — the redaction guarantee.
    #[test]
    fn a_failed_operation_is_a_redacted_error_naming_no_secret() {
        const SECRET: &str = "synthetic-secret-value";
        let error = unavailable("write");
        assert!(
            error.message.starts_with("OS secret store unavailable"),
            "{}",
            error.message
        );
        assert!(!error.message.contains(SECRET));
        // The cause is dropped, so nothing on the error chain can carry the secret out.
        assert!(error.cause.is_none());
    }
}
