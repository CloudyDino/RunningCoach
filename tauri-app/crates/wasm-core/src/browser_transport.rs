//! Browser transport for the Rust [`IntervalsClient`](runningcoach_data::intervals_client::IntervalsClient).
//!
//! Fetch owns browser CORS and credential policy; this adapter supplies only the request shape
//! produced by the client. A fetch `TypeError` is deliberately classified as `NetworkOrCors`,
//! because the browser does not reveal whether the failure was networking or a CORS rejection.

use std::cell::Cell;
use std::rc::Rc;
#[cfg(test)]
use std::time::Duration;

use js_sys::Promise;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::transport_platform::{
    oauth_encode, Platform, Transport, TransportBody, TransportFailure, TransportRequest,
    TransportResponse,
};
use wasm_bindgen::prelude::*;
use wasm_bindgen::JsCast;
use wasm_bindgen_futures::JsFuture;
use web_sys::{
    AbortController, AbortSignal, Headers, ReferrerPolicy, Request, RequestCredentials,
    RequestInit, RequestMode, RequestRedirect, Response,
};

const TOTAL_TIMEOUT_MILLIS: i32 = 30_000;

#[wasm_bindgen]
extern "C" {
    #[wasm_bindgen(catch, js_name = fetch)]
    fn fetch(request: &Request) -> Result<Promise, JsValue>;

    #[wasm_bindgen(js_name = setTimeout)]
    fn set_timeout(callback: &js_sys::Function, milliseconds: i32) -> JsValue;

    #[wasm_bindgen(js_name = clearTimeout)]
    fn clear_timeout(handle: &JsValue);
}

/// A browser fetch transport. It sends each request once and never interprets HTTP errors as
/// transport failures: status and body are returned to `IntervalsClient` for its policy.
pub struct BrowserTransport {
    timeout_millis: i32,
    abort_signal: Option<AbortSignal>,
}

impl BrowserTransport {
    pub fn new() -> Self {
        Self {
            timeout_millis: TOTAL_TIMEOUT_MILLIS,
            abort_signal: None,
        }
    }

    pub fn with_abort_signal(signal: Option<AbortSignal>) -> Self {
        Self {
            timeout_millis: TOTAL_TIMEOUT_MILLIS,
            abort_signal: signal,
        }
    }

    #[cfg(test)]
    fn with_timeout(timeout: Duration) -> Self {
        Self {
            timeout_millis: duration_millis(timeout),
            abort_signal: None,
        }
    }
}

impl Default for BrowserTransport {
    fn default() -> Self {
        Self::new()
    }
}

impl Transport for BrowserTransport {
    fn send<'a>(
        &'a self,
        request: &'a TransportRequest<'a>,
    ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
        Box::pin(async move { self.send_once(request).await })
    }
}

impl BrowserTransport {
    async fn send_once(
        &self,
        request: &TransportRequest<'_>,
    ) -> Result<TransportResponse, TransportFailure> {
        let mut deadline = AbortDeadline::new(self.timeout_millis)?;
        let abort_relay = self.abort_signal.as_ref().map(|signal| {
            let controller = deadline.controller.clone();
            if signal.aborted() {
                controller.abort();
            }
            let closure = Closure::wrap(Box::new(move || controller.abort()) as Box<dyn FnMut()>);
            let _ =
                signal.add_event_listener_with_callback("abort", closure.as_ref().unchecked_ref());
            (signal.clone(), closure)
        });
        let browser_request =
            build_request(request, &deadline.controller.signal()).map_err(request_failure)?;
        let result = JsFuture::from(
            fetch(&browser_request).map_err(|cause| classify_fetch_failure(cause, &deadline))?,
        )
        .await;
        let result = match result {
            Ok(value) => consume_response(value, &deadline).await,
            Err(cause) => Err(classify_fetch_failure(cause, &deadline)),
        };
        deadline.finish();
        if let Some((signal, closure)) = abort_relay {
            let _ = signal
                .remove_event_listener_with_callback("abort", closure.as_ref().unchecked_ref());
        }
        result
    }
}

/// Browser platform constants. User agents are forbidden in browser request code and uncertain
/// write outcomes must not be automatically replayed by the client.
pub struct BrowserPlatform;

impl Platform for BrowserPlatform {
    fn outgoing_user_agent(&self) -> Option<String> {
        None
    }

    fn replay_uncertain_writes(&self) -> bool {
        false
    }
}

struct AbortDeadline {
    controller: AbortController,
    timer_handle: JsValue,
    timed_out: Rc<Cell<bool>>,
    _callback: Closure<dyn FnMut()>,
    active: bool,
}

impl AbortDeadline {
    fn new(milliseconds: i32) -> Result<Self, TransportFailure> {
        let controller = AbortController::new().map_err(|_| TransportFailure {
            kind: "Abort".to_string(),
            message: "the browser could not create an abort controller".to_string(),
        })?;
        let timed_out = Rc::new(Cell::new(false));
        let callback_timed_out = Rc::clone(&timed_out);
        let callback_controller = controller.clone();
        let callback = Closure::wrap(Box::new(move || {
            callback_timed_out.set(true);
            callback_controller.abort();
        }) as Box<dyn FnMut()>);
        let timer_handle = set_timeout(callback.as_ref().unchecked_ref(), milliseconds);
        Ok(Self {
            controller,
            timer_handle,
            timed_out,
            _callback: callback,
            active: true,
        })
    }

    fn timed_out(&self) -> bool {
        self.timed_out.get()
    }

    fn finish(&mut self) {
        if self.active {
            self.active = false;
            clear_timeout(&self.timer_handle);
        }
    }
}

impl Drop for AbortDeadline {
    fn drop(&mut self) {
        if self.active {
            self.active = false;
            clear_timeout(&self.timer_handle);
            // A dropped transport future may correspond to a write whose caller moved on. Stop
            // the fetch rather than allowing a background request to continue unobserved.
            self.controller.abort();
        }
    }
}

fn build_request(request: &TransportRequest<'_>, signal: &AbortSignal) -> Result<Request, JsValue> {
    let url = build_url(&request.url, &request.query);
    if contains_authorization(&request.headers) && !is_api_v1_route(&url) {
        return Err(JsValue::from_str(
            "Authorization is only valid for /api/v1 routes",
        ));
    }

    let headers = Headers::new()?;
    for (name, value) in &request.headers {
        if is_forbidden_browser_header(name) {
            return Err(JsValue::from_str(
                "the browser controls the forbidden request header",
            ));
        }
        headers.append(name, value)?;
    }

    let init = RequestInit::new();
    init.set_method(request.method);
    init.set_mode(RequestMode::Cors);
    init.set_credentials(RequestCredentials::Omit);
    init.set_redirect(RequestRedirect::Error);
    init.set_referrer_policy(ReferrerPolicy::NoReferrer);
    init.set_signal(Some(signal));
    init.set_headers(&headers);
    if let Some(body) = &request.body {
        match body {
            TransportBody::Form(text) => {
                headers.append("Content-Type", "application/x-www-form-urlencoded")?;
                init.set_body(&JsValue::from_str(text));
            }
            TransportBody::Json(text) => {
                headers.append("Content-Type", "application/json")?;
                init.set_body(&JsValue::from_str(text));
            }
        }
    }
    Request::new_with_str_and_init(&url, &init)
}

async fn consume_response(
    value: JsValue,
    deadline: &AbortDeadline,
) -> Result<TransportResponse, TransportFailure> {
    let response: Response = value.dyn_into().map_err(|_| TransportFailure {
        kind: "Response".to_string(),
        message: "fetch did not return an HTTP response".to_string(),
    })?;
    let status = response.status();
    let text = response.text().map_err(|_| TransportFailure {
        kind: "Response".to_string(),
        message: "the response body could not be opened".to_string(),
    })?;
    let body = JsFuture::from(text)
        .await
        .map_err(|cause| classify_response_failure(cause, deadline))?
        .as_string()
        .ok_or_else(|| TransportFailure {
            kind: "Response".to_string(),
            message: "the response body was not text".to_string(),
        })?;
    Ok(TransportResponse { status, body })
}

fn classify_fetch_failure(cause: JsValue, deadline: &AbortDeadline) -> TransportFailure {
    if deadline.timed_out() {
        return timeout_failure();
    }
    if error_name(&cause).as_deref() == Some("AbortError") {
        return TransportFailure {
            kind: "Abort".to_string(),
            message: "the request was aborted".to_string(),
        };
    }
    if cause.is_instance_of::<js_sys::TypeError>() {
        return TransportFailure {
            kind: "NetworkOrCors".to_string(),
            message: "the request failed in fetch; the cause may be network or CORS".to_string(),
        };
    }
    TransportFailure {
        kind: "Network".to_string(),
        message: "the browser request could not be completed".to_string(),
    }
}

fn classify_response_failure(cause: JsValue, deadline: &AbortDeadline) -> TransportFailure {
    if deadline.timed_out() {
        return timeout_failure();
    }
    if error_name(&cause).as_deref() == Some("AbortError") {
        return TransportFailure {
            kind: "Abort".to_string(),
            message: "the response was aborted while it was being consumed".to_string(),
        };
    }
    TransportFailure {
        kind: "Response".to_string(),
        message: "the response body could not be consumed".to_string(),
    }
}

fn timeout_failure() -> TransportFailure {
    TransportFailure {
        kind: "Timeout".to_string(),
        message: "the request or response exceeded its per-attempt deadline".to_string(),
    }
}

fn request_failure(_cause: JsValue) -> TransportFailure {
    TransportFailure {
        kind: "Request".to_string(),
        message: "the browser request could not be built".to_string(),
    }
}

fn error_name(cause: &JsValue) -> Option<String> {
    js_sys::Reflect::get(cause, &JsValue::from_str("name"))
        .ok()?
        .as_string()
}

fn contains_authorization(headers: &[(String, String)]) -> bool {
    headers
        .iter()
        .any(|(name, _)| name.eq_ignore_ascii_case("authorization"))
}

fn is_forbidden_browser_header(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "cookie" | "proxy-authorization" | "referer" | "user-agent" | "origin"
    )
}

fn is_api_v1_route(url: &str) -> bool {
    let without_fragment = url.split_once('#').map_or(url, |(base, _)| base);
    let without_query = without_fragment
        .split_once('?')
        .map_or(without_fragment, |(base, _)| base);
    let Some((_scheme, rest)) = without_query.split_once("://") else {
        return false;
    };
    let path = rest.split_once('/').map(|(_, path)| path).unwrap_or("");
    path == "api/v1" || path.starts_with("api/v1/")
}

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

#[cfg(test)]
fn duration_millis(duration: Duration) -> i32 {
    duration.as_millis().clamp(1, i32::MAX as u128) as i32
}

#[cfg(all(test, target_arch = "wasm32"))]
mod tests {
    use runningcoach_data::intervals_auth::ApiCredentials;
    use runningcoach_data::intervals_client::IntervalsClient;
    use runningcoach_data::maybe_send::BoxFuture;
    use wasm_bindgen_test::*;

    use super::*;

    #[wasm_bindgen(inline_js = r#"
        let originalFetch;
        let capturedRequest;
        let responseStatus = 200;
        let responseBody = "{}";
        let responseMode = "response";
        let bodyAborted = false;

        export function installSyntheticFetch(status, body, mode) {
            originalFetch = globalThis.fetch;
            capturedRequest = undefined;
            responseStatus = status;
            responseBody = body;
            responseMode = mode;
            bodyAborted = false;
            globalThis.fetch = async request => {
                capturedRequest = request;
                if (responseMode === "network") {
                    throw new TypeError("synthetic network/CORS failure");
                }
                if (responseMode === "abort") {
                    throw new DOMException("synthetic caller abort", "AbortError");
                }
                if (responseMode === "stalled-body") {
                    const stream = new ReadableStream({
                        start(controller) {
                            request.signal.addEventListener("abort", () => {
                                bodyAborted = true;
                                controller.error(
                                    new DOMException("synthetic response abort", "AbortError")
                                );
                            }, { once: true });
                        }
                    });
                    return new Response(stream, { status: responseStatus });
                }
                return new Response(responseBody, { status: responseStatus });
            };
        }

        export function restoreSyntheticFetch() {
            if (originalFetch !== undefined) {
                globalThis.fetch = originalFetch;
            }
            capturedRequest = undefined;
        }

        export function syntheticRequest() {
            return capturedRequest;
        }

        export function syntheticBodyWasAborted() {
            return bodyAborted;
        }
    "#)]
    extern "C" {
        #[wasm_bindgen(js_name = installSyntheticFetch)]
        fn install_synthetic_fetch(status: u16, body: &str, mode: &str);

        #[wasm_bindgen(js_name = restoreSyntheticFetch)]
        fn restore_synthetic_fetch();

        #[wasm_bindgen(js_name = syntheticRequest)]
        pub(super) fn synthetic_request() -> JsValue;

        #[wasm_bindgen(js_name = syntheticBodyWasAborted)]
        fn synthetic_body_was_aborted() -> bool;
    }

    pub(super) struct SyntheticFetch;

    impl SyntheticFetch {
        pub(super) fn install(status: u16, body: &str, mode: &str) -> Self {
            install_synthetic_fetch(status, body, mode);
            Self
        }

        fn request() -> Request {
            synthetic_request().dyn_into().expect("captured request")
        }
    }

    impl Drop for SyntheticFetch {
        fn drop(&mut self) {
            restore_synthetic_fetch();
        }
    }

    fn client(base_url: String, transport: BrowserTransport) -> IntervalsClient {
        IntervalsClient::new(
            Box::new(transport),
            ApiCredentials::new("synthetic-browser-token".to_string(), true),
            base_url,
            Box::new(|_| Box::pin(std::future::ready(())) as BoxFuture<'static, ()>),
            Box::new(|_| ()),
            Box::new(BrowserPlatform),
        )
    }

    #[wasm_bindgen_test]
    async fn synthetic_cors_fetch_shape_preserves_policy_and_error_status() {
        let _fetch = SyntheticFetch::install(401, r#"{"error":"unauthorized"}"#, "response");
        let transport = BrowserTransport::new();
        let request = TransportRequest {
            method: "GET",
            url: "http://127.0.0.1:43100/api/v1/athlete/i900001".to_string(),
            query: vec![
                ("note".to_string(), "a b&c".to_string()),
                ("page".to_string(), "2".to_string()),
            ],
            headers: vec![
                (
                    "Authorization".to_string(),
                    "Bearer synthetic-browser-token".to_string(),
                ),
                ("Accept".to_string(), "application/json".to_string()),
            ],
            body: None,
        };

        let response = transport.send(&request).await.expect("HTTP response");
        assert_eq!(401, response.status);
        assert_eq!(r#"{"error":"unauthorized"}"#, response.body);
        let seen = SyntheticFetch::request();
        assert_eq!(
            "http://127.0.0.1:43100/api/v1/athlete/i900001?note=a+b%26c&page=2",
            seen.url()
        );
        assert_eq!("GET", seen.method());
        assert_eq!(RequestMode::Cors, seen.mode());
        assert_eq!(RequestCredentials::Omit, seen.credentials());
        assert_eq!(RequestRedirect::Error, seen.redirect());
        assert_eq!(ReferrerPolicy::NoReferrer, seen.referrer_policy());
        assert_eq!(
            Some("Bearer synthetic-browser-token".to_string()),
            seen.headers().get("authorization").expect("headers")
        );
        assert!(!seen.signal().aborted());
    }

    #[wasm_bindgen_test]
    async fn intervals_client_token_exchange_is_a_simple_form_post_without_authorization() {
        let _fetch = SyntheticFetch::install(
            200,
            r#"{"token_type":"Bearer","access_token":"synthetic-result","scope":"ACTIVITY:READ","athlete":{"id":"i900001"}}"#,
            "response",
        );
        let browser_client = client(
            "http://127.0.0.1:43100/api/v1".to_string(),
            BrowserTransport::new(),
        );

        let token = browser_client
            .exchange_oauth_code("client id", "code+/=", "verifier &")
            .await
            .expect("token exchange");
        assert_eq!("i900001", token.athlete.id);
        let seen = SyntheticFetch::request();
        assert_eq!("http://127.0.0.1:43100/api/oauth/token", seen.url());
        assert_eq!("POST", seen.method());
        assert_eq!(None, seen.headers().get("authorization").expect("headers"));
        assert_eq!(
            Some("application/x-www-form-urlencoded".to_string()),
            seen.headers().get("content-type").expect("headers")
        );
        let body = JsFuture::from(
            seen.clone()
                .expect("clone request")
                .text()
                .expect("request body"),
        )
        .await
        .expect("request body")
        .as_string()
        .expect("text body");
        assert_eq!(
            "client_id=client+id&code=code%2B%2F%3D&code_verifier=verifier+%26",
            body
        );
    }

    #[wasm_bindgen_test]
    async fn intervals_client_preserves_an_http_error_status() {
        let _fetch = SyntheticFetch::install(401, r#"{"error":"bad key"}"#, "response");
        let browser_client = client(
            "http://127.0.0.1:43100/api/v1".to_string(),
            BrowserTransport::new(),
        );

        let error = browser_client
            .get_athlete("i900001")
            .await
            .expect_err("HTTP rejection");
        assert_eq!(Some(401), error.status);
    }

    #[wasm_bindgen_test]
    async fn intervals_client_revokes_with_an_authenticated_v1_delete() {
        let _fetch = SyntheticFetch::install(200, "{}", "response");
        let browser_client = client(
            "http://127.0.0.1:43100/api/v1".to_string(),
            BrowserTransport::new(),
        );

        browser_client.revoke_oauth().await.expect("revoke");
        let seen = SyntheticFetch::request();
        assert_eq!("http://127.0.0.1:43100/api/v1/disconnect-app", seen.url());
        assert_eq!("DELETE", seen.method());
        assert_eq!(
            Some("Bearer synthetic-browser-token".to_string()),
            seen.headers().get("authorization").expect("headers")
        );
    }

    #[wasm_bindgen_test]
    async fn a_synthetic_cors_rejection_is_not_reported_as_offline() {
        let _fetch = SyntheticFetch::install(0, "", "network");
        let transport = BrowserTransport::new();
        let request = TransportRequest {
            method: "GET",
            url: "http://127.0.0.1:43100/api/v1/athlete".to_string(),
            query: Vec::new(),
            headers: Vec::new(),
            body: None,
        };

        let failure = transport
            .send(&request)
            .await
            .expect_err("synthetic CORS failure");
        assert_eq!("NetworkOrCors", failure.kind);
        assert!(failure.message.contains("network or CORS"));
    }

    #[wasm_bindgen_test]
    async fn timeout_aborts_response_consumption_and_abort_is_typed() {
        let _fetch = SyntheticFetch::install(200, "", "stalled-body");
        let transport = BrowserTransport::with_timeout(Duration::from_millis(25));
        let request = TransportRequest {
            method: "GET",
            url: "http://127.0.0.1:43100/api/v1/athlete".to_string(),
            query: Vec::new(),
            headers: Vec::new(),
            body: None,
        };

        let failure = transport.send(&request).await.expect_err("body deadline");
        assert_eq!("Timeout", failure.kind);
        assert!(synthetic_body_was_aborted());

        let _abort_fetch = SyntheticFetch::install(0, "", "abort");
        let failure = BrowserTransport::new()
            .send(&request)
            .await
            .expect_err("abort");
        assert_eq!("Abort", failure.kind);
    }

    #[wasm_bindgen_test]
    fn browser_platform_has_no_user_agent_and_never_replays_writes() {
        assert_eq!(None, BrowserPlatform.outgoing_user_agent());
        assert!(!BrowserPlatform.replay_uncertain_writes());
    }

    #[wasm_bindgen_test]
    async fn authorization_never_reaches_the_oauth_route() {
        let fetch = SyntheticFetch::install(200, "{}", "response");
        let transport = BrowserTransport::new();
        let request = TransportRequest {
            method: "POST",
            url: "http://127.0.0.1:43100/api/oauth/token".to_string(),
            query: Vec::new(),
            headers: vec![(
                "Authorization".to_string(),
                "Bearer must-not-leak".to_string(),
            )],
            body: Some(TransportBody::Form("code=x".to_string())),
        };

        let failure = transport
            .send(&request)
            .await
            .expect_err("invalid auth placement");
        assert_eq!("Request", failure.kind);
        assert!(synthetic_request().is_undefined(), "fetch was not called");
        drop(fetch);
    }
}

#[cfg(all(test, target_arch = "wasm32", feature = "browser-tests"))]
mod browser_tests {
    use super::tests::{synthetic_request, SyntheticFetch};
    use super::*;
    use wasm_bindgen_test::*;

    wasm_bindgen_test_configure!(run_in_browser);

    #[wasm_bindgen_test]
    async fn real_browser_applies_synthetic_loopback_cors_request_policy() {
        let _fetch = SyntheticFetch::install(422, "{}", "response");
        let transport = BrowserTransport::new();
        let request = TransportRequest {
            method: "POST",
            url: "http://127.0.0.1:43101/api/oauth/token".to_string(),
            query: Vec::new(),
            headers: Vec::new(),
            body: Some(TransportBody::Form("code=".to_string())),
        };

        let response = transport.send(&request).await.expect("422 response");
        assert_eq!(422, response.status);
        let seen: Request = synthetic_request().dyn_into().expect("captured request");
        assert_eq!(RequestMode::Cors, seen.mode());
        assert_eq!(RequestCredentials::Omit, seen.credentials());
        assert_eq!(RequestRedirect::Error, seen.redirect());
        assert_eq!(ReferrerPolicy::NoReferrer, seen.referrer_policy());
        assert_eq!(None, seen.headers().get("authorization").expect("headers"));
    }
}
