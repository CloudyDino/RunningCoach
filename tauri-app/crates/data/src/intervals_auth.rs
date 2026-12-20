//! The intervals.icu credentials and the OAuth token response (`IntervalsAuth.kt`).

use serde::{Deserialize, Serialize};

use crate::encoding::base64_encode;

/// The intervals.icu API key or OAuth token; `Display` and `Debug` never reveal it.
///
/// Kotlin's second constructor parameter defaults to `false`; Rust has no default arguments, so
/// [`ApiCredentials::new`] takes both explicitly.
#[derive(Clone)]
pub struct ApiCredentials {
    pub api_key: String,
    pub oauth: bool,
}

impl ApiCredentials {
    pub fn new(api_key: String, oauth: bool) -> Self {
        Self { api_key, oauth }
    }

    /// Kotlin's `internal fun authorizationHeader()`: the bearer token for an OAuth session,
    /// otherwise the Basic header intervals.icu expects (`API_KEY:` plus the key, base64).
    pub fn authorization_header(&self) -> String {
        if self.oauth {
            format!("Bearer {}", self.api_key)
        } else {
            format!(
                "Basic {}",
                base64_encode(format!("API_KEY:{}", self.api_key).as_bytes()),
            )
        }
    }
}

impl std::fmt::Display for ApiCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "ApiCredentials(secret=***, oauth={})", self.oauth)
    }
}

impl std::fmt::Debug for ApiCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "ApiCredentials(secret=***, oauth={})", self.oauth)
    }
}

/// The token exchange response; `Display` and `Debug` never reveal the access token.
#[derive(Clone, Serialize, Deserialize)]
pub struct OAuthTokenResponse {
    #[serde(rename = "token_type")]
    pub token_type: String,
    #[serde(rename = "access_token")]
    pub access_token: String,
    pub scope: String,
    pub athlete: OAuthAthlete,
}

impl std::fmt::Display for OAuthTokenResponse {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("OAuthTokenResponse(accessToken=***)")
    }
}

impl std::fmt::Debug for OAuthTokenResponse {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("OAuthTokenResponse(accessToken=***)")
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct OAuthAthlete {
    pub id: String,
    /// Kotlin's `val name: String? = null`: left out when null, as `explicitNulls = false` does.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
}

/// How the client's last request went, for the sidebar's connection line.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConnectionStatus {
    /// No request has finished yet.
    Unknown,
    /// The last request got a response, whatever its HTTP status.
    Connected,
    /// A request failed and waits to be retried.
    Reconnecting,
    /// The last request failed on the network with no retry left.
    Offline,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn authorization_header_is_basic_for_an_api_key_and_bearer_for_oauth() {
        // IntervalsClientTest's fake server asserts the exact header for both credential kinds.
        let api_key = ApiCredentials::new("synthetic-test-key-7f3a".to_string(), false);
        assert_eq!(
            "Basic QVBJX0tFWTpzeW50aGV0aWMtdGVzdC1rZXktN2YzYQ==",
            api_key.authorization_header(),
        );
        let oauth = ApiCredentials::new("synthetic-token".to_string(), true);
        assert_eq!("Bearer synthetic-token", oauth.authorization_header());
        // The secret never surfaces in Display or Debug.
        assert_eq!(
            "ApiCredentials(secret=***, oauth=false)",
            api_key.to_string()
        );
        assert_eq!(
            "ApiCredentials(secret=***, oauth=false)",
            format!("{api_key:?}")
        );
        assert_eq!(
            "OAuthTokenResponse(accessToken=***)",
            OAuthTokenResponse {
                token_type: "Bearer".to_string(),
                access_token: "synthetic-token".to_string(),
                scope: "ACTIVITY:READ".to_string(),
                athlete: OAuthAthlete {
                    id: "i123".to_string(),
                    name: None,
                },
            }
            .to_string()
        );
    }

    #[test]
    fn token_response_round_trips_and_omits_a_null_name() {
        // OAuthTest.`token exchange sends no secret and bearer is used for revocation` decodes
        // this exact shape.
        let response: OAuthTokenResponse = serde_json::from_str(
            r#"{"token_type":"Bearer","access_token":"synthetic-token","scope":"ACTIVITY:READ","athlete":{"id":"i123","name":"Runner"}}"#,
        )
        .unwrap();
        assert_eq!("i123", response.athlete.id);
        assert_eq!("synthetic-token", response.access_token);
        assert_eq!(Some("Runner"), response.athlete.name.as_deref());
        // explicitNulls = false: a null name is left out of the encoding.
        let without_name = OAuthAthlete {
            id: "i123".to_string(),
            name: None,
        };
        assert_eq!(
            r#"{"id":"i123"}"#,
            serde_json::to_string(&without_name).unwrap(),
        );
    }
}
