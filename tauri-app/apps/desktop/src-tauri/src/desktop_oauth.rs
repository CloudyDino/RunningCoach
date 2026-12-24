use std::collections::HashMap;
use std::time::{Duration, Instant};

use runningcoach_data::oauth_protocol::{authorization_code, OAuthProtocolError};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;
use tokio::time::{timeout, timeout_at};

const CALLBACK_LIMIT: usize = 16 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LoopbackError {
    message: String,
}

impl LoopbackError {
    pub fn message(&self) -> &str {
        &self.message
    }

    fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
        }
    }
}

pub struct OAuthLoopback {
    listener: TcpListener,
    timeout: Duration,
    connection_timeout: Duration,
}

impl OAuthLoopback {
    pub async fn bind() -> Result<Self, LoopbackError> {
        Self::bind_with_timeout(Duration::from_secs(120), Duration::from_secs(2)).await
    }

    async fn bind_with_timeout(
        timeout: Duration,
        connection_timeout: Duration,
    ) -> Result<Self, LoopbackError> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|_| LoopbackError::new("Could not open the sign-in callback port."))?;
        Ok(Self {
            listener,
            timeout,
            connection_timeout,
        })
    }

    pub fn redirect_uri(&self) -> Result<String, LoopbackError> {
        let address = self
            .listener
            .local_addr()
            .map_err(|_| LoopbackError::new("Could not determine the sign-in callback address."))?;
        Ok(format!("http://127.0.0.1:{}/", address.port()))
    }

    pub async fn receive(
        self,
        expected_state: &str,
        mut cancelled: watch::Receiver<bool>,
    ) -> Result<String, LoopbackError> {
        let deadline = Instant::now() + self.timeout;
        loop {
            let accepted = timeout_at(tokio::time::Instant::from_std(deadline), async {
                tokio::select! {
                    accepted = self.listener.accept() => accepted.map_err(|_| {
                        LoopbackError::new("The sign-in callback failed.")
                    }),
                    changed = cancelled.wait_for(|value| *value) => {
                        let _ = changed;
                        Err(LoopbackError::new("Sign-in cancelled."))
                    }
                }
            })
            .await;
            let (mut stream, _) = match accepted {
                Ok(Ok(accepted)) => accepted,
                Ok(Err(error)) => return Err(error),
                Err(_) => {
                    return Err(LoopbackError::new(
                        "Sign-in timed out. Try again, or use an API key.",
                    ))
                }
            };
            let read_deadline = (Instant::now() + self.connection_timeout).min(deadline);
            match read_callback(&mut stream, expected_state, read_deadline).await {
                Callback::Valid(code) => {
                    respond(&mut stream, true).await;
                    return Ok(code);
                }
                Callback::Malformed => {
                    respond(&mut stream, false).await;
                }
                Callback::Denied(message) => {
                    respond(&mut stream, false).await;
                    return Err(LoopbackError::new(message));
                }
            }
        }
    }
}

enum Callback {
    Valid(String),
    Malformed,
    Denied(String),
}

async fn read_callback(
    stream: &mut TcpStream,
    expected_state: &str,
    deadline: Instant,
) -> Callback {
    let remaining = deadline.saturating_duration_since(Instant::now());
    let read = timeout(remaining, async {
        let mut bytes = Vec::with_capacity(1024);
        let mut buffer = [0; 1024];
        while bytes.len() <= CALLBACK_LIMIT {
            let read = stream.read(&mut buffer).await.map_err(|_| ())?;
            if read == 0 {
                return Err(());
            }
            bytes.extend_from_slice(&buffer[..read]);
            if bytes.windows(4).any(|window| window == b"\r\n\r\n") {
                return Ok(bytes);
            }
            if bytes.len() > CALLBACK_LIMIT {
                return Err(());
            }
        }
        Err(())
    })
    .await;
    let Ok(Ok(bytes)) = read else {
        return Callback::Malformed;
    };
    let request = String::from_utf8(bytes).ok();
    let Some(request) = request else {
        return Callback::Malformed;
    };
    let Some(line) = request.lines().next() else {
        return Callback::Malformed;
    };
    let Some(target) = line.split(' ').collect::<Vec<_>>().get(1).copied() else {
        return Callback::Malformed;
    };
    if !line.starts_with("GET ") || line.split(' ').count() != 3 || !target.starts_with("/?") {
        return Callback::Malformed;
    }
    let Some(query) = target.strip_prefix("/?") else {
        return Callback::Malformed;
    };
    let Some(parameters) = parse_query(query) else {
        return Callback::Malformed;
    };
    match authorization_code(&parameters, expected_state) {
        Ok(code) => Callback::Valid(code),
        Err(OAuthProtocolError::Authorization(message)) => Callback::Denied(message),
        Err(OAuthProtocolError::Invalid(message)) => {
            if parameters.contains_key("error") {
                Callback::Denied(message)
            } else {
                Callback::Malformed
            }
        }
    }
}

fn parse_query(query: &str) -> Option<HashMap<String, Vec<String>>> {
    let mut values: HashMap<String, Vec<String>> = HashMap::new();
    for pair in query.split('&') {
        let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
        values
            .entry(form_decode(name)?)
            .or_default()
            .push(form_decode(value)?);
    }
    Some(values)
}

fn form_decode(value: &str) -> Option<String> {
    let bytes = value.as_bytes();
    let mut decoded = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'+' => {
                decoded.push(b' ');
                index += 1;
            }
            b'%' => {
                let high = hex(bytes.get(index + 1).copied()?)?;
                let low = hex(bytes.get(index + 2).copied()?)?;
                decoded.push(high << 4 | low);
                index += 3;
            }
            byte => {
                decoded.push(byte);
                index += 1;
            }
        }
    }
    String::from_utf8(decoded).ok()
}

fn hex(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

async fn respond(stream: &mut TcpStream, success: bool) {
    let message = if success {
        "Sign-in received. You can close this tab."
    } else {
        "Sign-in failed. Return to RunningCoach."
    };
    let body = format!("<!doctype html><title>RunningCoach</title><p>{message}</p>");
    let status = if success { "200 OK" } else { "400 Bad Request" };
    let response = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(response.as_bytes()).await;
}

#[cfg(test)]
mod tests {
    use std::future::ready;

    use runningcoach_data::intervals_auth::ApiCredentials;
    use runningcoach_data::intervals_client::IntervalsClient;
    use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
    use runningcoach_data::oauth_pkce::{oauth_authorize_url, pkce_s256_challenge};
    use runningcoach_data::transport_platform::oauth_encode;
    use runningcoach_test_upstream::{
        LoopbackUpstream, SyntheticIntervals, APPROVE_PATH, AUTHORIZE_PATH,
    };
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpStream;

    use super::*;

    #[tokio::test]
    async fn accepts_one_valid_ipv4_callback_without_echoing_it() {
        let loopback = OAuthLoopback::bind().await.unwrap();
        let uri = loopback.redirect_uri().unwrap();
        assert!(uri.starts_with("http://127.0.0.1:"));
        let address = uri.strip_prefix("http://").unwrap().trim_end_matches('/');
        let (_cancel, cancelled) = watch::channel(false);
        let receive = tokio::spawn(loopback.receive("state", cancelled));
        let mut stream = TcpStream::connect(address).await.unwrap();
        stream
            .write_all(b"GET /?code=code&state=state HTTP/1.1\r\nHost: localhost\r\n\r\n")
            .await
            .unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).await.unwrap();
        assert_eq!("code", receive.await.unwrap().unwrap());
        assert!(response.contains("You can close this tab"));
        assert!(!response.contains("code=code"));
        assert!(!response.contains("state=state"));
        assert!(TcpStream::connect(address).await.is_err());
    }

    #[tokio::test]
    async fn malformed_and_duplicate_callbacks_do_not_consume_the_attempt() {
        let loopback =
            OAuthLoopback::bind_with_timeout(Duration::from_secs(5), Duration::from_millis(100))
                .await
                .unwrap();
        let address = loopback
            .redirect_uri()
            .unwrap()
            .strip_prefix("http://")
            .unwrap()
            .trim_end_matches('/')
            .to_string();
        let (_cancel, cancelled) = watch::channel(false);
        let receive = tokio::spawn(loopback.receive("expected", cancelled));
        for request in [
            "POST /?code=code&state=expected HTTP/1.1",
            "GET /wrong?code=code&state=expected HTTP/1.1",
            "GET /?code=code&state=wrong HTTP/1.1",
            "GET /?code=code&state=expected&state=expected HTTP/1.1",
            "GET /?code=%zz&state=expected HTTP/1.1",
        ] {
            request_once(&address, request).await;
        }
        request_once(&address, "GET /?code=good&state=expected HTTP/1.1").await;
        assert_eq!("good", receive.await.unwrap().unwrap());
    }

    #[tokio::test]
    async fn cancellation_and_timeout_are_visible() {
        let listener =
            OAuthLoopback::bind_with_timeout(Duration::from_secs(5), Duration::from_secs(1))
                .await
                .unwrap();
        let (cancel, cancelled) = watch::channel(false);
        let task = tokio::spawn(listener.receive("state", cancelled));
        cancel.send(true).unwrap();
        assert!(task
            .await
            .unwrap()
            .unwrap_err()
            .message()
            .contains("cancelled"));

        let listener =
            OAuthLoopback::bind_with_timeout(Duration::from_millis(10), Duration::from_secs(1))
                .await
                .unwrap();
        let (_cancel, cancelled) = watch::channel(false);
        assert!(listener
            .receive("state", cancelled)
            .await
            .unwrap_err()
            .message()
            .contains("timed out"));
    }

    #[tokio::test]
    async fn fake_browser_approval_reaches_loopback_then_exchanges_verifies_and_revokes() {
        let upstream = LoopbackUpstream::start();
        let listener = OAuthLoopback::bind().await.unwrap();
        let redirect_uri = listener.redirect_uri().unwrap();
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        let state = "synthetic-state";
        let (_cancel, cancelled) = watch::channel(false);
        let receive = tokio::spawn(listener.receive(state, cancelled));
        let authorize = format!(
            "{}{}?{}",
            upstream.origin(),
            AUTHORIZE_PATH,
            oauth_authorize_url(
                "synthetic-client",
                &redirect_uri,
                state,
                &pkce_s256_challenge(verifier)
            )
            .split_once('?')
            .unwrap()
            .1
        );
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap();
        let page = http.get(authorize).send().await.unwrap();
        let html = page.text().await.unwrap();
        let approval_id = html
            .split("name=\"approval_id\" value=\"")
            .nth(1)
            .unwrap()
            .split('"')
            .next()
            .unwrap();
        let approved = http
            .post(format!("{}{}", upstream.origin(), APPROVE_PATH))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(format!("approval_id={}", oauth_encode(approval_id)))
            .send()
            .await
            .unwrap();
        let callback = approved.headers()["location"].to_str().unwrap();
        let browser = http.get(callback).send().await.unwrap();
        assert_eq!(200, browser.status());
        let code = receive.await.unwrap().unwrap();

        let client = |credentials| {
            IntervalsClient::new(
                Box::new(NativeTransport::new().unwrap()),
                credentials,
                upstream.api_base_url(),
                Box::new(|_| Box::pin(ready(()))),
                Box::new(|_| {}),
                Box::new(NativePlatform),
            )
        };
        let anonymous = client(ApiCredentials::new(String::new(), false));
        let token = anonymous
            .exchange_oauth_code("synthetic-client", &code, verifier)
            .await
            .unwrap();
        let bearer = client(ApiCredentials::new(token.access_token.clone(), true));
        assert_eq!(
            SyntheticIntervals::COACH,
            bearer
                .get_athlete(SyntheticIntervals::COACH)
                .await
                .unwrap()
                .id
        );
        bearer.revoke_oauth().await.unwrap();
        assert_eq!(
            Some(401),
            bearer
                .get_athlete(SyntheticIntervals::COACH)
                .await
                .unwrap_err()
                .status
        );
    }

    async fn request_once(address: &str, line: &str) {
        let mut stream = TcpStream::connect(address).await.unwrap();
        stream
            .write_all(format!("{line}\r\nHost: localhost\r\n\r\n").as_bytes())
            .await
            .unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).await.unwrap();
        if line.contains("good") {
            assert!(response.contains("200 OK"));
        } else {
            assert!(response.contains("400 Bad Request"));
        }
    }
}
