//! A browser's choice of how long credentials are kept (`CredentialChoice.kt`).

use crate::credentials::SecretStoreException;

/// A browser's choice of how long credentials are kept: by default only for the tab's session,
/// or, once the user opts in, until they disconnect. Turning it off removes every remembered
/// copy.
pub trait CredentialChoice {
    fn remember(&self) -> bool;

    /// Returns [`SecretStoreException`] when browser storage refuses the change.
    fn set_remember(&self, remember: bool) -> Result<(), SecretStoreException>;
}
