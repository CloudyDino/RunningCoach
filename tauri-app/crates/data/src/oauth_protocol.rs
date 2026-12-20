//! The OAuth authorization redirect protocol (`OAuthProtocol.kt`).

use std::collections::HashMap;

/// The permissions used by the desktop app; WRITE includes READ on intervals.icu.
pub const OAUTH_SCOPES: &str =
    "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE";

/// A failure validating the authorization redirect.
///
/// Kotlin throws either a plain `IllegalArgumentException` (a bad state or response shape) or an
/// `OAuthAuthorizationError` — a subclass of `IllegalArgumentException` — for a declined or failed
/// sign-in. The two variants mirror that; `Authorization` is the subclass.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OAuthProtocolError {
    /// Kotlin's `IllegalArgumentException`.
    Invalid(String),
    /// Kotlin's `OAuthAuthorizationError`, an `IllegalArgumentException` subclass.
    Authorization(String),
}

impl OAuthProtocolError {
    /// The exception message Kotlin would carry.
    pub fn message(&self) -> &str {
        match self {
            Self::Invalid(message) | Self::Authorization(message) => message,
        }
    }
}

/// Validates the redirect before any authorization code can be exchanged.
///
/// `parameters` maps each query name to every value it carried; `expected_state` is the state this
/// session generated. Returns the authorization code, or the error Kotlin would throw.
pub fn authorization_code(
    parameters: &HashMap<String, Vec<String>>,
    expected_state: &str,
) -> Result<String, OAuthProtocolError> {
    let states = parameters.get("state");
    let errors = parameters.get("error");
    if let Some(errors) = errors {
        // require(states == null || states.singleOrNull() == expectedState)
        let state_ok = match states {
            None => true,
            Some(values) => single_or_none(values) == Some(expected_state),
        };
        if !state_ok {
            return Err(OAuthProtocolError::Invalid(
                "Sign-in state did not match. Try again.".to_string(),
            ));
        }
        // errors.singleOrNull()?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException(...)
        let error = match single_or_none(errors) {
            Some(error) if !error.trim().is_empty() => error,
            _ => {
                return Err(OAuthProtocolError::Invalid(
                    "Invalid sign-in response. Try again.".to_string(),
                ))
            }
        };
        return Err(OAuthProtocolError::Authorization(
            if error == "access_denied" {
                "Sign-in was declined.".to_string()
            } else {
                "Sign-in failed at intervals.icu.".to_string()
            },
        ));
    }
    // require(states?.singleOrNull() == expectedState)
    let state_ok = match states {
        // A null state never equals the expected (non-null) state.
        None => false,
        Some(values) => single_or_none(values) == Some(expected_state),
    };
    if !state_ok {
        return Err(OAuthProtocolError::Invalid(
            "Sign-in state did not match. Try again.".to_string(),
        ));
    }
    // parameters["code"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: throw ...
    match parameters
        .get("code")
        .and_then(|values| single_or_none(values))
    {
        Some(code) if !code.trim().is_empty() => Ok(code.to_string()),
        _ => Err(OAuthProtocolError::Invalid(
            "The sign-in response did not contain a code. Try again.".to_string(),
        )),
    }
}

/// Kotlin's `List.singleOrNull()`: the one element, or null when the list is empty or repeated.
fn single_or_none(values: &[String]) -> Option<&str> {
    match values {
        [only] => Some(only.as_str()),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params(pairs: &[(&str, &[&str])]) -> HashMap<String, Vec<String>> {
        pairs
            .iter()
            .map(|(name, values)| {
                (
                    (*name).to_string(),
                    values.iter().map(|v| (*v).to_string()).collect(),
                )
            })
            .collect()
    }

    #[test]
    fn state_and_code_must_each_appear_exactly_once() {
        // OAuthTest.`state and code must each appear exactly once`
        assert_eq!(
            "synthetic-code",
            authorization_code(
                &params(&[("state", &["state"]), ("code", &["synthetic-code"])]),
                "state",
            )
            .unwrap(),
        );
        assert_eq!(
            OAuthProtocolError::Invalid("Sign-in state did not match. Try again.".to_string()),
            authorization_code(
                &params(&[("state", &["wrong"]), ("code", &["code"])]),
                "state"
            )
            .unwrap_err(),
        );
        assert!(authorization_code(
            &params(&[("state", &["state", "state"]), ("code", &["code"])]),
            "state"
        )
        .is_err());
        let error =
            authorization_code(&params(&[("error", &["access_denied"])]), "state").unwrap_err();
        assert_eq!(
            OAuthProtocolError::Authorization("Sign-in was declined.".to_string()),
            error
        );
        assert!(authorization_code(
            &params(&[("state", &["wrong"]), ("error", &["access_denied"])]),
            "state"
        )
        .is_err());
        assert_eq!(
            OAuthProtocolError::Authorization("Sign-in failed at intervals.icu.".to_string()),
            authorization_code(&params(&[("error", &["unknown"])]), "state").unwrap_err(),
        );
    }

    #[test]
    fn scopes_are_the_desktop_app_permissions() {
        assert_eq!(
            OAUTH_SCOPES,
            "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"
        );
    }
}
