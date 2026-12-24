//! PKCE (RFC 7636) and the intervals.icu authorize URL (`OAuthPkce.kt`).

use crate::encoding::{base64url_encode, sha256};
use crate::oauth_protocol::OAUTH_SCOPES;
use crate::transport_platform::oauth_encode;

/// The intervals.icu page that asks the user to grant access.
pub const OAUTH_AUTHORIZE_URL: &str = "https://intervals.icu/oauth/authorize";

/// A new unpredictable 256-bit value, base64url without padding: a PKCE verifier (RFC 7636 §4.1)
/// or an OAuth state.
pub fn new_oauth_secret() -> Result<String, getrandom::Error> {
    secure_random_bytes(32).map(|bytes| base64url_encode(&bytes))
}

/// The S256 code challenge of `verifier` (RFC 7636 §4.2).
pub fn pkce_s256_challenge(verifier: &str) -> String {
    base64url_encode(&sha256(verifier.as_bytes()))
}

/// The authorize URL for the public client `client_id`; every value is form-encoded, and no secret
/// is ever part of it.
pub fn oauth_authorize_url(
    client_id: &str,
    redirect_uri: &str,
    state: &str,
    challenge: &str,
) -> String {
    let values = [
        ("client_id", client_id),
        ("redirect_uri", redirect_uri),
        ("scope", OAUTH_SCOPES),
        ("state", state),
        ("code_challenge", challenge),
        ("code_challenge_method", "S256"),
    ];
    let query: Vec<String> = values
        .iter()
        .map(|(name, value)| format!("{name}={}", oauth_encode(value)))
        .collect();
    format!("{}?{}", OAUTH_AUTHORIZE_URL, query.join("&"))
}

/// `size` bytes from the platform's cryptographically secure generator; throws rather than fall
/// back to a weaker one. Kotlin's `secureRandomBytes` is `expect`/`actual` (SecureRandom on
/// desktop, `crypto.getRandomValues` on web); `getrandom` is the same seam on every Rust target,
/// so this is a pure function (DECISIONS batch 37).
pub fn secure_random_bytes(size: usize) -> Result<Vec<u8>, getrandom::Error> {
    let mut bytes = vec![0u8; size];
    getrandom::fill(&mut bytes)?;
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn challenge_matches_rfc7636_appendix_b() {
        // OAuthPkceTest.`challengeMatchesRfc7636AppendixB`
        assert_eq!(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkce_s256_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        );
    }

    #[test]
    fn secrets_are_256_bit_url_safe_and_distinct() {
        // OAuthPkceTest.`secretsAre256BitUrlSafeAndDistinct`
        let values: Vec<String> = (0..20)
            .map(|_| new_oauth_secret().expect("CSPRNG"))
            .collect();
        assert!(
            values.iter().all(|v| v.len() == 43
                && v.chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')),
            "{values:?}"
        );
        let unique: HashSet<&String> = values.iter().collect();
        assert_eq!(values.len(), unique.len());
        assert_ne!(values[0], pkce_s256_challenge(&values[0]));
    }

    #[test]
    fn authorize_url_is_form_encoded_identically_on_every_target() {
        // OAuthPkceTest.`authorizeUrlIsFormEncodedIdenticallyOnEveryTarget`
        assert_eq!(
            "https://intervals.icu/oauth/authorize?client_id=id+%26*%7E%21%27%28%29"
                .to_string()
                + "&redirect_uri=https%3A%2F%2Fcloudydino.github.io%2FRunningCoach%2F"
                + "&scope=ACTIVITY%3AREAD%2CWELLNESS%3AREAD%2CCALENDAR%3AWRITE%2CLIBRARY%3AWRITE%2CSETTINGS%3AWRITE"
                + "&state=a%2Bb%2Fc%3D&code_challenge=ch%C3%A9&code_challenge_method=S256",
            oauth_authorize_url("id &*~!'()", "https://cloudydino.github.io/RunningCoach/", "a+b/c=", "ché"),
        );
    }

    #[test]
    fn pkce_follows_rfc7636_and_generates_distinct_valid_verifiers() {
        // OAuthTest.`PKCE follows RFC 7636 and generates distinct valid verifiers` — its
        // `pkceChallenge`/`randomOAuthValue` are the desktop wrappers for
        // `pkceS256Challenge`/`newOAuthSecret`.
        assert_eq!(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkce_s256_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        );
        let first = new_oauth_secret().expect("CSPRNG");
        assert!(
            first.len() == 43
                && first
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-'),
            "{first}"
        );
        assert_ne!(first, new_oauth_secret().expect("CSPRNG"));
    }

    #[test]
    fn authorize_url_encodes_all_values_and_names_the_exact_scopes() {
        // OAuthTest.`authorize URL encodes all values and names the exact scopes`. Kotlin parses
        // the result as a `URI` (scheme/host/path) and form-decodes the query; the same checks
        // here, with the decode done by `form_decode` below.
        let url = oauth_authorize_url(
            "public id&",
            "http://127.0.0.1:1234/",
            "state+value",
            "challenge/value",
        );
        // Kotlin: scheme "https", host "intervals.icu", path "/oauth/authorize".
        assert!(url.starts_with("https://intervals.icu/oauth/authorize?"));
        let raw_query = url.split_once('?').map(|(_, query)| query).unwrap();
        assert!(!raw_query.contains(':'));
        assert!(!raw_query.contains('/'));
        assert!(!raw_query.contains(','));
        let query: Vec<(&str, String)> = raw_query
            .split('&')
            .map(|pair| {
                let (name, value) = pair.split_once('=').unwrap();
                (name, form_decode(value))
            })
            .collect();
        assert_eq!(
            vec![
                ("client_id", "public id&".to_string()),
                ("redirect_uri", "http://127.0.0.1:1234/".to_string()),
                ("scope", crate::oauth_protocol::OAUTH_SCOPES.to_string()),
                ("state", "state+value".to_string()),
                ("code_challenge", "challenge/value".to_string()),
                ("code_challenge_method", "S256".to_string()),
            ],
            query,
        );
    }

    /// Kotlin's `URLDecoder.decode(value, Charsets.UTF_8)`: `+` is a space, `%XX` a byte.
    fn form_decode(value: &str) -> String {
        let bytes = value.as_bytes();
        let mut out = Vec::with_capacity(bytes.len());
        let mut i = 0;
        while i < bytes.len() {
            match bytes[i] {
                b'+' => {
                    out.push(b' ');
                    i += 1;
                }
                b'%' if i + 2 < bytes.len() => {
                    let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap();
                    out.push(u8::from_str_radix(hex, 16).unwrap());
                    i += 3;
                }
                _ => {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
        }
        String::from_utf8(out).unwrap()
    }
}
