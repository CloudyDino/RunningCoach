//! Secrets held outside app preferences (`Credentials.kt`).

use crate::maybe_send::{BoxFuture, MaybeSend, MaybeSync};

/// Secret-store account under which the intervals.icu API key is kept.
pub const API_KEY_ACCOUNT: &str = "intervals-api-key";

/// Secret-store account under which an OAuth token is kept.
pub const OAUTH_TOKEN_ACCOUNT: &str = "intervals-oauth-token";

/// Holds secrets outside app preferences.
///
/// Kotlin's methods return the value or throw [`SecretStoreException`]; the Rust mirror returns
/// `Result`, with a missing entry a normal `Ok(None)` / `Ok(())` rather than an error.
pub trait SecretStore {
    /// Where the secrets are kept, as Settings names it.
    fn location_label(&self) -> String;

    /// Returns the secret stored for `account`, or `None` when there is none.
    fn read(&self, account: &str) -> Result<Option<String>, SecretStoreException>;

    fn write(&self, account: &str, secret: &str) -> Result<(), SecretStoreException>;

    /// Removes the secret stored for `account`; does nothing when there is none.
    fn delete(&self, account: &str) -> Result<(), SecretStoreException>;
}

/// The target-aware asynchronous face of a synchronous native secret store. Implementations may
/// keep browser work local, while desktop runs blocking OS credential I/O off the async executor.
pub trait SecretStoreAccess: MaybeSend + MaybeSync {
    fn location_label(&self) -> String;

    fn read(&self, account: &str) -> BoxFuture<'_, Result<Option<String>, SecretStoreException>>;

    fn write(
        &self,
        account: &str,
        secret: Secret,
    ) -> BoxFuture<'_, Result<(), SecretStoreException>>;

    fn delete(&self, account: &str) -> BoxFuture<'_, Result<(), SecretStoreException>>;
}

/// A secret held in memory; `Debug` and `Display` never reveal it, so a struct holding one
/// never logs it (Kotlin's `toString()` override).
#[derive(Clone)]
pub struct Secret {
    pub value: String,
}

impl Secret {
    pub fn new(value: impl Into<String>) -> Self {
        Self {
            value: value.into(),
        }
    }
}

impl std::fmt::Display for Secret {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("***")
    }
}

impl std::fmt::Debug for Secret {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("***")
    }
}

/// The secret store could not be used; the message never contains the secret.
#[derive(Debug)]
pub struct SecretStoreException {
    pub message: String,
    /// Kotlin's `Throwable.cause`; `None` when there is none.
    pub cause: Option<crate::maybe_send::DynError>,
}

impl SecretStoreException {
    /// Kotlin's constructor takes both; Kotlin's `cause` has no default here.
    pub fn new(message: String, cause: Option<crate::maybe_send::DynError>) -> Self {
        Self { message, cause }
    }
}

impl std::fmt::Display for SecretStoreException {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for SecretStoreException {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.cause
            .as_deref()
            .map(|cause| cause as &(dyn std::error::Error + 'static))
    }
}
