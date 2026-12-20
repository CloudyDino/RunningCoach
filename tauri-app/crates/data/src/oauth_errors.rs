//! What a 401 means for an OAuth session (`OAuthErrors.kt`).

/// The token expired or the user revoked it, so it must be replaced.
pub const OAUTH_SIGN_IN_EXPIRED: &str =
    "Your sign-in expired or was revoked. Disconnect in Settings → Account, then sign in again.";
