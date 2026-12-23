//! The native (desktop) `Transport` and `Platform` for intervals.icu (slice 00 F1).
//!
//! Kotlin's desktop actual (`main/data/TransportPlatform.desktop.kt`) supplies
//! `outgoingUserAgent = AppInfo.USER_AGENT` and `replayUncertainWrites = true`, and its Ktor CIO
//! engine does the I/O. This module is the Rust counterpart: one reusable `reqwest::Client` behind
//! the existing [`Transport`] seam plus the native [`Platform`] constants. It compiles only for
//! native targets with the `native-transport` feature; the Wasm transport is slice 00 F4 and the
//! fake upstream is F5, so neither belongs here.
//!
//! Behaviour mirrors `IntervalsClient.kt`'s request building and the F1 brief:
//!
//! - the client owns the URL (base + already-encoded path) and the ordered query pairs; this
//!   transport appends the query with the crate's form encoder, sets the body content type and
//!   sends the already-encoded body **exactly once**. It adds no retries and follows no redirects
//!   — the client owns the retry policy (`intervals_client.rs`);
//! - the deadlines are new bounds, not Ktor parity constants: 10 s connect, 15 s idle-body/read
//!   and a 30 s per-attempt total that also bounds response consumption. An expired deadline is a
//!   typed [`TransportFailure`]; a cancelled or dropped future is the caller's concern (F3) and is
//!   never proof that a mutation did not land;
//! - errors are sanitised to a typed cause and UI-safe wording — never raw headers, bodies or
//!   credential-bearing URLs;
//! - the production base is [`BASE_URL`](crate::intervals_client::BASE_URL); a loopback base is
//!   reachable only through test composition, never an IPC setting, and Tauri proxies no URLs.
//!
//! The returned future must be polled on a tokio runtime (the total deadline uses
//! `tokio::time::timeout`); Tauri's async commands and the `#[tokio::test]` golden tests both
//! provide one.

use std::time::Duration;

use crate::app_info;
use crate::maybe_send::BoxFuture;
use crate::transport_platform::{
    oauth_encode, Platform, Transport, TransportBody, TransportFailure, TransportRequest,
    TransportResponse,
};

/// Connect deadline for each attempt.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// Idle-body/read deadline for each attempt.
const READ_TIMEOUT: Duration = Duration::from_secs(15);
/// Total per-attempt deadline; it also bounds response consumption.
const TOTAL_TIMEOUT: Duration = Duration::from_secs(30);

/// The native intervals.icu transport: one reusable [`reqwest::Client`] behind the [`Transport`]
/// seam. Build it with [`NativeTransport::new`]; the per-attempt deadlines are the constants above.
pub struct NativeTransport {
    client: reqwest::Client,
    total: Duration,
}

impl NativeTransport {
    /// Build the production transport with the 10 s / 15 s / 30 s deadlines.
    ///
    /// The only failure is the TLS backend refusing to initialise, which is a typed transport
    /// failure rather than a panic; there is no insecure fallback.
    pub fn new() -> Result<Self, TransportFailure> {
        Self::with_timeouts(CONNECT_TIMEOUT, READ_TIMEOUT, TOTAL_TIMEOUT)
    }

    /// Build with explicit deadlines. Production uses [`NativeTransport::new`]; the golden tests
    /// compose short ones so the deadline path is exercised without waiting 30 s. This is a code
    /// seam for test composition, not an IPC setting.
    fn with_timeouts(
        connect: Duration,
        read: Duration,
        total: Duration,
    ) -> Result<Self, TransportFailure> {
        let client = reqwest::Client::builder()
            .connect_timeout(connect)
            .read_timeout(read)
            // The client owns retry and read-back; the transport follows nothing and re-sends
            // nothing, so an uncertain write is never silently replayed here.
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|_| TransportFailure {
                kind: "Io".to_string(),
                message: "the HTTP client could not be built".to_string(),
            })?;
        Ok(Self { client, total })
    }
}

impl Transport for NativeTransport {
    fn send<'a>(
        &'a self,
        request: &'a TransportRequest<'a>,
    ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
        Box::pin(async move {
            // The per-attempt deadline also bounds response consumption; everything below is one
            // attempt: the request is sent exactly once and nothing is re-sent on failure.
            match tokio::time::timeout(self.total, attempt(&self.client, request)).await {
                Ok(result) => result,
                Err(_elapsed) => Err(TransportFailure {
                    kind: "Timeout".to_string(),
                    message: "the request exceeded its per-attempt deadline".to_string(),
                }),
            }
        })
    }
}

/// One attempt: append the ordered query, set the body content type, pass the headers through, and
/// return the status and body. Network failures are sanitised by [`classify`]. This is a free
/// function rather than a method so the borrowed request and client tie to the boxed `'a` lifetime.
async fn attempt(
    client: &reqwest::Client,
    request: &TransportRequest<'_>,
) -> Result<TransportResponse, TransportFailure> {
    let url = build_url(&request.url, &request.query);
    let method = request
        .method
        .parse::<reqwest::Method>()
        .map_err(|_| TransportFailure {
            kind: "Request".to_string(),
            message: "the HTTP method is not supported".to_string(),
        })?;
    let mut builder = client.request(method, url);
    for (name, value) in &request.headers {
        builder = builder.header(name.as_str(), value.as_str());
    }
    if let Some(body) = &request.body {
        // Clone into an owned body: reqwest's `Body` from a borrowed str must outlive the call,
        // and these payloads are small.
        builder = match body {
            TransportBody::Form(text) => builder
                .header(
                    reqwest::header::CONTENT_TYPE,
                    "application/x-www-form-urlencoded",
                )
                .body(text.clone()),
            TransportBody::Json(text) => builder
                .header(reqwest::header::CONTENT_TYPE, "application/json")
                .body(text.clone()),
        };
    }
    let response = builder.send().await.map_err(classify)?;
    let status = response.status().as_u16();
    let body = response.text().await.map_err(classify)?;
    Ok(TransportResponse { status, body })
}

/// The native platform constants (Kotlin `TransportPlatform.desktop.kt`): the app user agent and
/// uncertain-write replay allowed. The Wasm platform (F4) sends no User-Agent and never replays.
pub struct NativePlatform;

impl Platform for NativePlatform {
    fn outgoing_user_agent(&self) -> Option<String> {
        Some(app_info::USER_AGENT.to_string())
    }

    fn replay_uncertain_writes(&self) -> bool {
        true
    }
}

/// Append the ordered query pairs to `url` with the crate's form encoder, preserving order and
/// adding them exactly once. The path is already encoded by the client; this only adds the query.
fn build_url(url: &str, query: &[(String, String)]) -> String {
    if query.is_empty() {
        return url.to_string();
    }
    let mut out = String::with_capacity(url.len() + query.len() * 16 + 1);
    out.push_str(url);
    out.push(if url.contains('?') { '&' } else { '?' });
    for (index, (name, value)) in query.iter().enumerate() {
        if index > 0 {
            out.push('&');
        }
        out.push_str(&oauth_encode(name));
        out.push('=');
        out.push_str(&oauth_encode(value));
    }
    out
}

/// Map a reqwest error to a sanitised [`TransportFailure`]: a typed cause and UI-safe wording,
/// never the raw error, which can carry the URL, headers or body.
fn classify(error: reqwest::Error) -> TransportFailure {
    let (kind, message) = if error.is_timeout() {
        ("Timeout", "the request exceeded its deadline")
    } else if error.is_connect() {
        ("Connection", "the server could not be reached")
    } else if error.is_request() {
        ("Request", "the request could not be completed")
    } else {
        ("Io", "the network operation failed")
    };
    TransportFailure {
        kind: kind.to_string(),
        message: message.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, Read, Write};
    use std::net::{Shutdown, TcpListener, TcpStream};
    use std::sync::{Arc, Mutex};
    use std::thread;
    use std::time::Instant;

    /// A request as the loopback server received it on the wire.
    #[derive(Clone, Debug, PartialEq, Eq)]
    struct WireRequest {
        method: String,
        target: String,
        headers: Vec<(String, String)>,
        body: String,
    }

    impl WireRequest {
        fn header(&self, name: &str) -> Option<&str> {
            self.headers
                .iter()
                .find(|(header, _)| header.eq_ignore_ascii_case(name))
                .map(|(_, value)| value.as_str())
        }
    }

    /// The response the loopback server sends.
    #[derive(Clone)]
    struct WireResponse {
        status: u16,
        body: String,
        headers: Vec<(String, String)>,
        /// When set, the server sleeps this long before responding (deadline tests).
        delay: Option<Duration>,
        /// When true, the server closes the connection without responding (network-failure tests).
        drop: bool,
    }

    impl WireResponse {
        fn ok(body: &str) -> Self {
            Self {
                status: 200,
                body: body.to_string(),
                headers: Vec::new(),
                delay: None,
                drop: false,
            }
        }
    }

    struct ServerState {
        recorded: Vec<WireRequest>,
        response: WireResponse,
    }

    /// A minimal HTTP/1.1 loopback server: one request per connection, plain HTTP on 127.0.0.1. It
    /// records what it received and sends a configurable response. It is test infrastructure only
    /// — not the F5 fake upstream, and it never leaves the process.
    struct Loopback {
        base_url: String,
        state: Arc<Mutex<ServerState>>,
    }

    impl Loopback {
        fn start() -> Self {
            Self::start_with(WireResponse::ok("{}"))
        }

        fn start_with(response: WireResponse) -> Self {
            let listener = TcpListener::bind("127.0.0.1:0").expect("bind loopback");
            let port = listener.local_addr().expect("loopback port").port();
            let state = Arc::new(Mutex::new(ServerState {
                recorded: Vec::new(),
                response,
            }));
            let thread_state = Arc::clone(&state);
            thread::spawn(move || {
                for stream in listener.incoming() {
                    let Ok(mut stream) = stream else { continue };
                    let Ok(request) = read_request(&mut stream) else {
                        continue;
                    };
                    let response = {
                        let mut guard = thread_state.lock().expect("server state");
                        guard.recorded.push(request);
                        guard.response.clone()
                    };
                    if response.drop {
                        let _ = stream.shutdown(Shutdown::Both);
                        continue;
                    }
                    if let Some(delay) = response.delay {
                        thread::sleep(delay);
                    }
                    let _ = write_response(&mut stream, &response);
                    let _ = stream.shutdown(Shutdown::Both);
                }
            });
            Self {
                base_url: format!("http://127.0.0.1:{port}"),
                state,
            }
        }

        fn recorded(&self) -> Vec<WireRequest> {
            self.state.lock().expect("server state").recorded.clone()
        }
    }

    /// Read one HTTP/1.1 request: request line, headers, and a `Content-Length` body.
    fn read_request(stream: &mut TcpStream) -> std::io::Result<WireRequest> {
        let mut reader = std::io::BufReader::new(stream.try_clone()?);
        let mut head = Vec::new();
        let mut line = Vec::new();
        loop {
            line.clear();
            let read = reader.read_until(b'\n', &mut line)?;
            if read == 0 {
                if head.is_empty() {
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::UnexpectedEof,
                        "connection closed before the request",
                    ));
                }
                break;
            }
            head.extend_from_slice(&line);
            if line == b"\r\n" {
                break;
            }
        }
        let head = String::from_utf8_lossy(&head).into_owned();
        let mut lines = head.split("\r\n");
        let mut parts = lines.next().unwrap_or_default().split(' ');
        let method = parts.next().unwrap_or_default().to_string();
        let target = parts.next().unwrap_or_default().to_string();
        let mut headers = Vec::new();
        let mut content_length = 0usize;
        for line in lines {
            if line.is_empty() {
                break;
            }
            if let Some((name, value)) = line.split_once(':') {
                let name = name.trim().to_string();
                let value = value.trim().to_string();
                if name.eq_ignore_ascii_case("content-length") {
                    content_length = value.parse().unwrap_or(0);
                }
                headers.push((name, value));
            }
        }
        let mut body = vec![0u8; content_length];
        if content_length > 0 {
            reader.read_exact(&mut body)?;
        }
        Ok(WireRequest {
            method,
            target,
            headers,
            body: String::from_utf8_lossy(&body).into_owned(),
        })
    }

    /// Write the configured response and close the connection.
    fn write_response(stream: &mut TcpStream, response: &WireResponse) -> std::io::Result<()> {
        let mut out = format!(
            "HTTP/1.1 {} {}\r\n",
            response.status,
            reason(response.status)
        );
        for (name, value) in &response.headers {
            out.push_str(&format!("{name}: {value}\r\n"));
        }
        out.push_str(&format!("Content-Length: {}\r\n", response.body.len()));
        out.push_str("Connection: close\r\n\r\n");
        out.push_str(&response.body);
        stream.write_all(out.as_bytes())?;
        stream.flush()
    }

    fn reason(status: u16) -> &'static str {
        match status {
            200 => "OK",
            201 => "Created",
            302 => "Found",
            400 => "Bad Request",
            401 => "Unauthorized",
            404 => "Not Found",
            429 => "Too Many Requests",
            500 => "Internal Server Error",
            503 => "Service Unavailable",
            _ => "Status",
        }
    }

    /// Synthetic credentials, matching the client tests; never a real key.
    const SYNTHETIC_KEY: &str = "synthetic-test-key-7f3a";

    fn get_request(server: &Loopback, path: &str) -> TransportRequest<'static> {
        TransportRequest {
            method: "GET",
            url: format!("{}{path}", server.base_url),
            query: Vec::new(),
            headers: Vec::new(),
            body: None,
        }
    }

    // The client already encodes the path segment (`segment`) and the form body (`oauth_encode`);
    // the transport must pass them through and add only the ordered query, exactly once.
    #[tokio::test]
    async fn ordered_query_pairs_are_form_encoded_and_appended_once() {
        let server = Loopback::start();
        let transport = NativeTransport::new().expect("transport");
        let request = TransportRequest {
            method: "GET",
            url: format!("{}/athlete/i900001/folders", server.base_url),
            query: vec![
                ("category".to_string(), "WORKOUT,RACE".to_string()),
                ("start".to_string(), "2026-01-01".to_string()),
                ("note".to_string(), "a b&c=d".to_string()),
            ],
            headers: vec![("Accept".to_string(), "application/json".to_string())],
            body: None,
        };
        let response = transport.send(&request).await.expect("response");
        assert_eq!(200, response.status);
        let recorded = server.recorded();
        assert_eq!(1, recorded.len(), "the request was sent exactly once");
        assert_eq!("GET", recorded[0].method);
        assert_eq!(
            "/athlete/i900001/folders?category=WORKOUT%2CRACE&start=2026-01-01&note=a+b%26c%3Dd",
            recorded[0].target,
        );
    }

    #[tokio::test]
    async fn form_body_sets_form_content_type_and_sends_exactly_once() {
        let server = Loopback::start();
        let transport = NativeTransport::new().expect("transport");
        let request = TransportRequest {
            method: "POST",
            url: format!("{}/oauth/token", server.base_url),
            query: Vec::new(),
            headers: vec![("Accept".to_string(), "application/json".to_string())],
            body: Some(TransportBody::Form(
                "code=abc&code_verifier=xyz".to_string(),
            )),
        };
        let response = transport.send(&request).await.expect("response");
        assert_eq!(200, response.status);
        let recorded = server.recorded();
        assert_eq!(1, recorded.len());
        assert_eq!("POST", recorded[0].method);
        assert_eq!(
            Some("application/x-www-form-urlencoded"),
            recorded[0].header("content-type"),
        );
        assert_eq!("code=abc&code_verifier=xyz", recorded[0].body);
    }

    #[tokio::test]
    async fn json_body_sets_json_content_type_and_auth_header_passes_through() {
        let server = Loopback::start();
        let transport = NativeTransport::new().expect("transport");
        let request = TransportRequest {
            method: "PUT",
            url: format!("{}/athlete/i900001/folders/700", server.base_url),
            query: Vec::new(),
            headers: vec![
                (
                    "Authorization".to_string(),
                    format!("Bearer {SYNTHETIC_KEY}"),
                ),
                ("Accept".to_string(), "application/json".to_string()),
            ],
            body: Some(TransportBody::Json(r#"{"name":"Test Plan"}"#.to_string())),
        };
        let response = transport.send(&request).await.expect("response");
        assert_eq!(200, response.status);
        let recorded = server.recorded();
        assert_eq!(1, recorded.len());
        assert_eq!(Some("application/json"), recorded[0].header("content-type"));
        assert_eq!(r#"{"name":"Test Plan"}"#, recorded[0].body);
        let expected_auth = format!("Bearer {SYNTHETIC_KEY}");
        assert_eq!(
            Some(expected_auth.as_str()),
            recorded[0].header("authorization"),
        );
    }

    #[tokio::test]
    async fn native_platform_sends_the_app_user_agent_and_replays() {
        let platform = NativePlatform;
        assert_eq!(
            Some(app_info::USER_AGENT.to_string()),
            platform.outgoing_user_agent()
        );
        assert!(platform.replay_uncertain_writes());
    }

    // The redaction is case-insensitive (`is_sensitive_header` lowercases), so a credential in any
    // capitalisation never reaches a Debug log.
    #[test]
    fn sensitive_headers_are_redacted_case_insensitively() {
        for name in [
            "authorization",
            "Authorization",
            "AUTHORIZATION",
            "Proxy-Authorization",
        ] {
            let request = TransportRequest {
                method: "GET",
                url: "https://intervals.icu/api/v1/athlete".to_string(),
                query: Vec::new(),
                headers: vec![(name.to_string(), format!("Bearer {SYNTHETIC_KEY}"))],
                body: None,
            };
            let debug = format!("{request:?}");
            assert!(!debug.contains(SYNTHETIC_KEY), "{name}: {debug}");
            assert!(debug.contains("<redacted>"), "{name}: {debug}");
        }
    }

    #[tokio::test]
    async fn expired_total_deadline_is_a_typed_timeout_failure() {
        let server = Loopback::start_with(WireResponse {
            delay: Some(Duration::from_secs(4)),
            ..WireResponse::ok("{}")
        });
        let transport = NativeTransport::with_timeouts(
            Duration::from_secs(5),
            Duration::from_secs(5),
            Duration::from_millis(300),
        )
        .expect("transport");
        let request = get_request(&server, "/athlete/i900001");
        let started = Instant::now();
        let result = transport.send(&request).await;
        let elapsed = started.elapsed();
        let failure = result.expect_err("the deadline fires before the 4 s response");
        assert_eq!("Timeout", failure.kind);
        assert!(
            elapsed < Duration::from_secs(3),
            "the total deadline bounded the attempt, elapsed {elapsed:?}",
        );
    }

    #[tokio::test]
    async fn redirects_are_not_followed() {
        let server = Loopback::start_with(WireResponse {
            status: 302,
            headers: vec![("Location".to_string(), "/elsewhere".to_string())],
            ..WireResponse::ok("")
        });
        let transport = NativeTransport::new().expect("transport");
        let request = get_request(&server, "/athlete/i900001");
        let response = transport.send(&request).await.expect("response");
        assert_eq!(302, response.status);
        assert_eq!(1, server.recorded().len(), "the redirect was not followed");
    }

    #[tokio::test]
    async fn http_error_status_passes_through_as_a_response() {
        let server = Loopback::start_with(WireResponse {
            status: 500,
            body: "boom".to_string(),
            ..WireResponse::ok("")
        });
        let transport = NativeTransport::new().expect("transport");
        let request = get_request(&server, "/athlete/i900001");
        let response = transport
            .send(&request)
            .await
            .expect("the status is returned");
        assert_eq!(500, response.status);
    }

    #[tokio::test]
    async fn network_failure_is_a_typed_failure_without_url_or_headers() {
        let server = Loopback::start_with(WireResponse {
            drop: true,
            ..WireResponse::ok("{}")
        });
        let transport = NativeTransport::new().expect("transport");
        let request = TransportRequest {
            method: "GET",
            url: format!("{}/athlete/i900001", server.base_url),
            query: Vec::new(),
            headers: vec![(
                "Authorization".to_string(),
                format!("Bearer {SYNTHETIC_KEY}"),
            )],
            body: None,
        };
        let failure = transport
            .send(&request)
            .await
            .expect_err("the dropped connection fails");
        assert!(!failure.kind.is_empty(), "a typed cause is reported");
        assert!(
            !failure.message.contains("127.0.0.1"),
            "no URL in the message: {}",
            failure.message,
        );
        assert!(
            !failure.message.contains(SYNTHETIC_KEY),
            "no credential in the message: {}",
            failure.message,
        );
        assert!(
            !failure.message.contains("/athlete"),
            "no path in the message: {}",
            failure.message,
        );
    }
}
