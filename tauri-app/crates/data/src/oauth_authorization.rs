//! The OAuth authorization result (`OAuthAuthorization.kt`).

/// Public identifier of the registered intervals.icu application; the client has no secret.
pub const OAUTH_CLIENT_ID: &str = "2225";

/// An authorization code and the PKCE verifier its exchange needs; `Display` and `Debug`
/// reveal neither (Kotlin's `toString()` override).
#[derive(Clone)]
pub struct OAuthAuthorization {
    pub code: String,
    pub verifier: String,
}

impl OAuthAuthorization {
    pub fn new(code: String, verifier: String) -> Self {
        Self { code, verifier }
    }
}

impl std::fmt::Display for OAuthAuthorization {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("OAuthAuthorization(***)")
    }
}

impl std::fmt::Debug for OAuthAuthorization {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("OAuthAuthorization(***)")
    }
}
