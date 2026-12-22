//! The transport seam (`TransportPlatform.kt`, plus the Ktor engine `IntervalsClient.kt` takes).
//!
//! Kotlin's `oauthEncode`, `outgoingUserAgent`, `replayUncertainWrites` and `transportFailure` are
//! `expect`/`actual` per target. In Rust:
//!
//! - [`oauth_encode`] is a **pure function**: desktop's `URLEncoder` and the web's
//!   `encodeURIComponent` + patch produce byte-identical output, pinned by the common test
//!   `authorizeUrlIsFormEncodedIdenticallyOnEveryTarget` (DECISIONS batch 37).
//! - [`Platform`] carries the two per-target constants (`outgoingUserAgent`, `replayUncertainWrites`);
//!   the data crate ships no target impl, so it compiles for every target and tests inject a fake.
//! - [`Transport`] is the injectable HTTP engine (Kotlin takes a Ktor `HttpClientEngine`; tests use
//!   a `MockEngine`). Kotlin's `transportFailure` folds into the app layer's `Transport` impl: the
//!   app layer decides which of its errors are safe transport failures, and the client treats every
//!   `Err` as one. Its method returns a **boxed** future, not `impl Future`: an RPITIT method is
//!   not dyn-compatible (rustc E0038, verified by probe), and [`IntervalsClient`](crate::intervals_client::IntervalsClient)
//!   holds the engine as `Box<dyn Transport>`. The future is still fully asynchronous.
//! - [`encode_url_path_part`] mirrors Ktor's `encodeURLPathPart`, which `IntervalsClient.segment`
//!   calls; it keeps the RFC 3986 `pchar` set (unreserved, sub-delims, `:` and `@`) and percent-encodes
//!   every other byte. Ktor's exact character set is not pinned by any Kotlin test; every id the
//!   Kotlin tests use stays one segment and round-trips through a percent-decoder either way
//!   (DECISIONS batch 37).

use crate::maybe_send::{BoxFuture, MaybeSend, MaybeSync};

/// Percent-encodes `value` as an `application/x-www-form-urlencoded` value.
///
/// Keeps alphanumerics and `.` `-` `*` `_`; a space becomes `+`; every other byte becomes `%XX`
/// with uppercase hex. This is what both targets' `oauthEncode` actuals reduce to.
pub fn oauth_encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for &byte in value.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(byte as char);
            }
            b' ' => out.push('+'),
            _ => {
                out.push('%');
                out.push(HEX[(byte >> 4) as usize] as char);
                out.push(HEX[(byte & 0x0f) as usize] as char);
            }
        }
    }
    out
}

const HEX: &[u8; 16] = b"0123456789ABCDEF";

/// Percent-encodes `value` as exactly one URL path segment (Ktor's `encodeURLPathPart`, which
/// `IntervalsClient.segment` calls), so no id can change which endpoint is called.
///
/// Keeps the RFC 3986 `pchar` set — unreserved (`A-Za-z0-9-._~`), sub-delims (`!$&'()*+,;=`),
/// `:` and `@` — and percent-encodes every other byte with uppercase hex.
pub fn encode_url_path_part(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for &byte in value.as_bytes() {
        match byte {
            b'A'..=b'Z'
            | b'a'..=b'z'
            | b'0'..=b'9'
            | b'-'
            | b'.'
            | b'_'
            | b'~'
            | b'!'
            | b'$'
            | b'&'
            | b'\''
            | b'('
            | b')'
            | b'*'
            | b'+'
            | b','
            | b';'
            | b'='
            | b':'
            | b'@' => {
                out.push(byte as char);
            }
            _ => {
                out.push('%');
                out.push(HEX[(byte >> 4) as usize] as char);
                out.push(HEX[(byte & 0x0f) as usize] as char);
            }
        }
    }
    out
}

/// The per-target platform constants (Kotlin's `expect val`s in `TransportPlatform.kt`).
///
/// The desktop (Tauri) and web (wasm) app layers each provide one; the data crate ships no target
/// impl. Kotlin's `transportFailure` is not a method here: the app layer's [`Transport`] impl owns
/// the mapping from its errors to [`TransportFailure`].
pub trait Platform: MaybeSend + MaybeSync {
    /// Desktop: `Some(AppInfo::USER_AGENT)`; web: `None`.
    fn outgoing_user_agent(&self) -> Option<String>;

    /// Desktop: `true`; web: `false`. A browser cannot assume a failed write request has stopped
    /// running at the server.
    fn replay_uncertain_writes(&self) -> bool;
}

/// The body of a request the client sends.
#[derive(Clone, PartialEq, Eq)]
pub enum TransportBody {
    /// `application/x-www-form-urlencoded` — the OAuth token exchange.
    Form(String),
    /// `application/json` — every other write.
    Json(String),
}

impl std::fmt::Debug for TransportBody {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Form(value) => f
                .debug_tuple("Form")
                .field(&format!("<redacted, {} bytes>", value.len()))
                .finish(),
            Self::Json(value) => f
                .debug_tuple("Json")
                .field(&format!("<redacted, {} bytes>", value.len()))
                .finish(),
        }
    }
}

/// One HTTP request. The client builds the URL (base + path) and the query separately; the app
/// layer appends the query with its own percent-encoding when it sends.
pub struct TransportRequest<'a> {
    /// `"GET"`, `"PUT"`, `"POST"` or `"DELETE"`.
    pub method: &'a str,
    /// The full URL: base + path, query *not* appended.
    pub url: String,
    /// Query parameters, in the order the client added them.
    pub query: Vec<(String, String)>,
    /// The headers the client set (Authorization, User-Agent, Accept).
    pub headers: Vec<(String, String)>,
    /// The request body, when there is one.
    pub body: Option<TransportBody>,
}

impl std::fmt::Debug for TransportRequest<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let headers: Vec<_> = self
            .headers
            .iter()
            .map(|(name, value)| {
                let safe_value = if is_sensitive_header(name) {
                    "<redacted>"
                } else {
                    value.as_str()
                };
                (name.as_str(), safe_value)
            })
            .collect();
        f.debug_struct("TransportRequest")
            .field("method", &self.method)
            .field("url", &self.url)
            .field("query", &self.query)
            .field("headers", &headers)
            .field("body", &self.body)
            .finish()
    }
}

fn is_sensitive_header(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "authorization" | "proxy-authorization" | "cookie" | "set-cookie"
    )
}

/// An HTTP response: the status and the body as text.
#[derive(Clone)]
pub struct TransportResponse {
    pub status: u16,
    pub body: String,
}

impl std::fmt::Debug for TransportResponse {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TransportResponse")
            .field("status", &self.status)
            .field("body", &format!("<redacted, {} bytes>", self.body.len()))
            .finish()
    }
}

/// A transport failure. `kind` is the error's simple name and `message` its text, together the
/// client's `"$cause::class.simpleName: $cause.message"` summary (e.g. `IOException: connection
/// reset`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransportFailure {
    pub kind: String,
    pub message: String,
}

impl TransportFailure {
    /// Kotlin's `Outcome.Failure.summary` for a transport cause: `"$kind: $message"`.
    pub fn summary(&self) -> String {
        format!("{}: {}", self.kind, self.message)
    }
}

impl std::fmt::Display for TransportFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.summary())
    }
}

impl std::error::Error for TransportFailure {}

/// The injectable HTTP engine. Every `Err` is a transport failure the client may retry.
///
/// The returned future is boxed, not `impl Future`: an RPITIT method is not dyn-compatible, and
/// the client holds the engine as `Box<dyn Transport>` (see the module doc). The engine and its
/// future are `Send` (and the engine `Sync`) on native targets, so a Tauri command can await the
/// client (`maybe_send`).
pub trait Transport: MaybeSend + MaybeSync {
    fn send<'a>(
        &'a self,
        request: &'a TransportRequest<'a>,
    ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>>;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oauth_encode_is_form_encoding() {
        // OAuthPkceTest.`authorizeUrlIsFormEncodedIdenticallyOnEveryTarget` pins the exact bytes
        // both targets produce; the client_id/redirect_uri/state/challenge fragments here are its
        // per-value pieces.
        assert_eq!(oauth_encode("id &*~!'()"), "id+%26*%7E%21%27%28%29");
        assert_eq!(
            oauth_encode("https://cloudydino.github.io/RunningCoach/"),
            "https%3A%2F%2Fcloudydino.github.io%2FRunningCoach%2F",
        );
        assert_eq!(
            oauth_encode("ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"),
            "ACTIVITY%3AREAD%2CWELLNESS%3AREAD%2CCALENDAR%3AWRITE%2CLIBRARY%3AWRITE%2CSETTINGS%3AWRITE",
        );
        assert_eq!(oauth_encode("a+b/c="), "a%2Bb%2Fc%3D");
        assert_eq!(oauth_encode("ché"), "ch%C3%A9");
        // Unreserved characters survive untouched; a space is `+`, never `%20`.
        assert_eq!(oauth_encode("a-b.c_d*E 9"), "a-b.c_d*E+9");
        assert_eq!(oauth_encode(""), "");
    }

    #[test]
    fn path_part_encoding_keeps_one_segment_and_round_trips() {
        // IntervalsClientTest.`an id with path or query characters is sent as one encoded path segment`
        // registers `/athlete/[^/]+/folders` and decodes the recorded segment back to the id.
        for id in [
            "i1/../../athlete/i2/workouts/5?",
            "i1?limit=1",
            "i1#x",
            "i1/folders",
            "i 1",
            "i900001",
        ] {
            let encoded = encode_url_path_part(id);
            assert!(!encoded.contains('/'), "{encoded}");
            // Every test id round-trips through a percent-decoder; the non-ASCII and control
            // bytes below are the general case.
            assert_eq!(id, percent_decode(&encoded));
        }
        assert_eq!(encode_url_path_part("a b/c?d#e%f"), "a%20b%2Fc%3Fd%23e%25f");
        // The pchar set survives: sub-delims, `:` and `@` are legal in a path segment.
        assert_eq!(
            encode_url_path_part("a-b.c_d~E!$&'()*+,;=:@9"),
            "a-b.c_d~E!$&'()*+,;=:@9"
        );
    }

    fn percent_decode(text: &str) -> String {
        let bytes = text.as_bytes();
        let mut out = Vec::new();
        let mut index = 0;
        while index < bytes.len() {
            if bytes[index] == b'%' && index + 2 < bytes.len() {
                let hex = std::str::from_utf8(&bytes[index + 1..index + 3]).unwrap();
                out.push(u8::from_str_radix(hex, 16).unwrap());
                index += 3;
            } else {
                out.push(bytes[index]);
                index += 1;
            }
        }
        String::from_utf8(out).unwrap()
    }

    #[test]
    fn request_debug_redacts_credentials_and_bodies() {
        let request = TransportRequest {
            method: "POST",
            url: "https://intervals.icu/oauth/token".to_string(),
            query: vec![],
            headers: vec![
                ("Authorization".to_string(), "Bearer top-secret".to_string()),
                ("Accept".to_string(), "application/json".to_string()),
            ],
            body: Some(TransportBody::Form(
                "code=authorization-code&code_verifier=pkce-verifier".to_string(),
            )),
        };

        let debug = format!("{request:?}");
        assert!(!debug.contains("top-secret"), "{debug}");
        assert!(!debug.contains("authorization-code"), "{debug}");
        assert!(!debug.contains("pkce-verifier"), "{debug}");
        assert!(debug.contains("<redacted"), "{debug}");

        let response = TransportResponse {
            status: 200,
            body: r#"{"access_token":"oauth-top-secret"}"#.to_string(),
        };
        let debug = format!("{response:?}");
        assert!(!debug.contains("oauth-top-secret"), "{debug}");
        assert!(debug.contains("<redacted"), "{debug}");
    }
}
