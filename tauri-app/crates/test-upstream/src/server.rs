use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::model::parse_form;
use crate::{
    FakeIntervalsUpstream, TestProfile, UpstreamOptions, UpstreamRequest, UpstreamResponse,
    UpstreamState,
};

/// A loopback-only HTTP adapter around [`FakeIntervalsUpstream`].
///
/// Each server owns its state machine and deterministic test profile. It never accepts a remote
/// base URL and never performs outbound requests.
pub struct LoopbackUpstream {
    origin: String,
    upstream: FakeIntervalsUpstream,
    stop: Arc<AtomicBool>,
    cancelled: Arc<AtomicBool>,
    workers: Arc<Mutex<Vec<JoinHandle<()>>>>,
    thread: Option<JoinHandle<()>>,
}

impl LoopbackUpstream {
    pub fn start() -> Self {
        Self::start_with_options(UpstreamOptions::default())
    }

    pub fn start_with_options(options: UpstreamOptions) -> Self {
        Self::start_with_state_and_options(crate::SyntheticIntervals::state(), options)
    }

    pub fn start_with_state(state: UpstreamState) -> Self {
        Self::start_with_state_and_options(state, UpstreamOptions::default())
    }

    pub fn start_with_state_and_options(state: UpstreamState, options: UpstreamOptions) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("loopback test server can bind");
        listener
            .set_nonblocking(true)
            .expect("loopback test server can be nonblocking");
        let address = listener.local_addr().expect("listener has a local address");
        let upstream = FakeIntervalsUpstream::from_state_with_options(state, options);
        let served = upstream.clone();
        let stop = Arc::new(AtomicBool::new(false));
        let cancelled = Arc::new(AtomicBool::new(false));
        let workers = Arc::new(Mutex::new(Vec::new()));
        let thread_stop = Arc::clone(&stop);
        let thread_cancelled = Arc::clone(&cancelled);
        let thread_workers = Arc::clone(&workers);
        let thread = thread::Builder::new()
            .name("test-upstream".to_string())
            .spawn(move || {
                serve_loop(
                    listener,
                    served,
                    thread_stop,
                    thread_cancelled,
                    thread_workers,
                )
            })
            .expect("loopback test server thread starts");
        Self {
            origin: format!("http://{}", address),
            upstream,
            stop,
            cancelled,
            workers,
            thread: Some(thread),
        }
    }

    pub fn origin(&self) -> &str {
        &self.origin
    }

    pub fn api_base_url(&self) -> String {
        format!("{}{}", self.origin, crate::API_PREFIX)
    }

    pub fn fake(&self) -> &FakeIntervalsUpstream {
        &self.upstream
    }

    pub fn profile(&self, config_dir: impl Into<PathBuf>) -> TestProfile {
        TestProfile::new(config_dir, self.api_base_url())
    }

    pub fn address(&self) -> SocketAddr {
        self.origin
            .strip_prefix("http://")
            .unwrap()
            .parse()
            .expect("loopback address is valid")
    }
}

impl Drop for LoopbackUpstream {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Release);
        self.stop.store(true, Ordering::Release);
        if let Ok(mut wake) = TcpStream::connect(self.address()) {
            let _ =
                wake.write_all(b"GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
        }
        if let Some(thread) = self.thread.take() {
            thread.join().expect("loopback test server stops cleanly");
        }
        let workers =
            std::mem::take(&mut *self.workers.lock().unwrap_or_else(PoisonError::into_inner));
        for worker in workers {
            worker
                .join()
                .expect("loopback request worker stops cleanly");
        }
    }
}

fn serve_loop(
    listener: TcpListener,
    upstream: FakeIntervalsUpstream,
    stop: Arc<AtomicBool>,
    cancelled: Arc<AtomicBool>,
    workers: Arc<Mutex<Vec<JoinHandle<()>>>>,
) {
    while !stop.load(Ordering::Acquire) {
        match listener.accept() {
            Ok((stream, _)) => {
                let upstream = upstream.clone();
                let cancelled = Arc::clone(&cancelled);
                let worker = thread::Builder::new()
                    .name("test-upstream-request".to_string())
                    .spawn(move || serve_connection(stream, upstream, cancelled))
                    .expect("loopback request worker starts");
                workers
                    .lock()
                    .unwrap_or_else(PoisonError::into_inner)
                    .push(worker);
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(2));
            }
            Err(_) if stop.load(Ordering::Acquire) => break,
            Err(error) => panic!("loopback accept failed: {error}"),
        }
    }
}

fn serve_connection(
    mut stream: TcpStream,
    upstream: FakeIntervalsUpstream,
    cancelled: Arc<AtomicBool>,
) {
    stream
        .set_nonblocking(false)
        .expect("accepted stream can be blocking");
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .expect("stream read timeout");
    let (response, origin) = match read_request(&mut stream) {
        Ok(request) => {
            let origin = loopback_origin(&request).map(str::to_string);
            match upstream.handle_with_timeout_and_cancel(
                request,
                Duration::from_secs(5),
                cancelled,
            ) {
                Ok(response) => (response, origin),
                Err(_) => {
                    let _ = stream.shutdown(Shutdown::Both);
                    return;
                }
            }
        }
        Err(status) => (UpstreamResponse::error(status), None),
    };
    if let Err(error) = write_response(&mut stream, response, origin.as_deref()) {
        let _ = stream.shutdown(Shutdown::Both);
        eprintln!("loopback response failed: {error}");
    }
}

fn read_request(stream: &mut TcpStream) -> Result<UpstreamRequest, u16> {
    let mut data = Vec::new();
    let mut buffer = [0; 4096];
    let header_end = loop {
        let count = stream.read(&mut buffer).map_err(|_| 400_u16)?;
        if count == 0 {
            return Err(400_u16);
        }
        data.extend_from_slice(&buffer[..count]);
        if let Some(index) = find_bytes(&data, b"\r\n\r\n") {
            break index + 4;
        }
        if data.len() > 64 * 1024 {
            return Err(431_u16);
        }
    };
    let head = std::str::from_utf8(&data[..header_end]).map_err(|_| 400_u16)?;
    let mut lines = head.split("\r\n");
    let mut request_line = lines.next().ok_or(400_u16)?.split_whitespace();
    let method = request_line.next().ok_or(400_u16)?.to_string();
    let target = request_line.next().ok_or(400_u16)?.to_string();
    let version = request_line.next();
    if version != Some("HTTP/1.1") && version != Some("HTTP/2") {
        return Err(505_u16);
    }
    let mut headers = BTreeMap::new();
    for line in lines {
        if line.is_empty() {
            break;
        }
        let (name, value) = line.split_once(':').ok_or(400_u16)?;
        headers.insert(name.trim().to_string(), value.trim().to_string());
    }
    let content_length = headers
        .iter()
        .find(|(name, _)| name.eq_ignore_ascii_case("content-length"))
        .and_then(|(_, value)| value.parse::<usize>().ok())
        .unwrap_or(0);
    if content_length > 1024 * 1024 {
        return Err(413_u16);
    }
    let total = header_end + content_length;
    while data.len() < total {
        let count = stream.read(&mut buffer).map_err(|_| 400_u16)?;
        if count == 0 {
            return Err(400_u16);
        }
        data.extend_from_slice(&buffer[..count]);
    }
    let body = String::from_utf8(data[header_end..total].to_vec()).map_err(|_| 400_u16)?;
    let (raw_path, query_text) = target.split_once('?').unwrap_or((&target, ""));
    let query = parse_form(query_text).into_iter().collect();
    Ok(UpstreamRequest {
        method,
        path: raw_path.to_string(),
        query,
        headers,
        body,
    })
}

fn write_response(
    stream: &mut TcpStream,
    mut response: UpstreamResponse,
    origin: Option<&str>,
) -> std::io::Result<()> {
    if let Some(origin) = origin {
        response.headers.insert(
            "Access-Control-Allow-Origin".to_string(),
            origin.to_string(),
        );
    }
    response
        .headers
        .entry("Access-Control-Allow-Headers".to_string())
        .or_insert_with(|| "authorization,content-type".to_string());
    response
        .headers
        .entry("Access-Control-Allow-Methods".to_string())
        .or_insert_with(|| "GET,POST,PUT,DELETE,OPTIONS".to_string());
    response
        .headers
        .entry("Access-Control-Expose-Headers".to_string())
        .or_insert_with(|| "location,retry-after".to_string());
    let reason = match response.status {
        200 => "OK",
        204 => "No Content",
        302 => "Found",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Payload Too Large",
        422 => "Unprocessable Content",
        431 => "Request Header Fields Too Large",
        505 => "HTTP Version Not Supported",
        _ => "Error",
    };
    let mut head = format!(
        "HTTP/1.1 {} {reason}\r\nContent-Length: {}\r\nConnection: close\r\n",
        response.status,
        response.body.len()
    );
    for (name, value) in response.headers {
        head.push_str(&format!("{name}: {value}\r\n"));
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    stream.write_all(response.body.as_bytes())?;
    stream.flush()?;
    stream.shutdown(Shutdown::Both)?;
    Ok(())
}

fn loopback_origin(request: &UpstreamRequest) -> Option<&str> {
    request.header("Origin").filter(|origin| {
        origin
            .strip_prefix("http://127.0.0.1:")
            .is_some_and(|port| port.parse::<u16>().is_ok())
            || origin
                .strip_prefix("http://localhost:")
                .is_some_and(|port| port.parse::<u16>().is_ok())
    })
}

fn find_bytes(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Faults;
    use serde_json::Value;

    #[test]
    fn loopback_server_has_a_test_profile_with_deterministic_date() {
        let server = LoopbackUpstream::start();
        assert!(server.origin().starts_with("http://127.0.0.1:"));
        assert!(server.api_base_url().ends_with("/api/v1"));
        let profile = server.profile("synthetic-config");
        assert_eq!(
            crate::SyntheticIntervals::today(),
            profile.synthetic_today()
        );
        assert_eq!(crate::SyntheticIntervals::today(), profile.clock.today());
    }

    #[test]
    fn loopback_preflight_echoes_a_distinct_loopback_origin() {
        let server = LoopbackUpstream::start();
        let mut stream = TcpStream::connect(server.address()).unwrap();
        stream
            .write_all(
                b"OPTIONS /api/v1/athlete/i900001 HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: http://127.0.0.1:4173\r\nAccess-Control-Request-Method: GET\r\nConnection: close\r\n\r\n",
            )
            .unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).unwrap();
        assert!(response.starts_with("HTTP/1.1 204 No Content\r\n"));
        assert!(
            response.contains("Access-Control-Allow-Origin: http://127.0.0.1:4173\r\n"),
            "{response}"
        );
        assert!(response.contains("Access-Control-Allow-Headers: authorization,content-type\r\n"));
    }

    #[test]
    fn loopback_server_accepts_optioned_fake_behavior() {
        let server = LoopbackUpstream::start_with_options(
            UpstreamOptions::default().leaking_other_folder_workouts(),
        );
        let credential = crate::SyntheticIntervals::api_key_credential();
        let request = UpstreamRequest {
            method: "GET".to_string(),
            path: format!(
                "{}/athlete/{}/workouts",
                crate::API_PREFIX,
                crate::SyntheticIntervals::COACH
            ),
            query: BTreeMap::from([(
                "folderId".to_string(),
                crate::SyntheticIntervals::PLAN_FOLDER.to_string(),
            )]),
            headers: BTreeMap::from([("Authorization".to_string(), credential.authorization())]),
            body: String::new(),
        };
        let response = server.fake().handle(request).unwrap();
        let workouts = serde_json::from_str::<Vec<Value>>(&response.body).unwrap();
        assert_eq!(6, workouts.len());
    }

    #[test]
    fn dropping_server_cancels_and_joins_hanging_request_workers() {
        let server = LoopbackUpstream::start();
        server.fake().script(
            Some("GET"),
            &format!("/athlete/{}", crate::SyntheticIntervals::RUNNER),
            0,
            1,
            Faults::hang(),
        );
        let mut stream = TcpStream::connect(server.address()).unwrap();
        stream
            .write_all(
                format!(
                    "GET {}/athlete/{} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
                    crate::API_PREFIX,
                    crate::SyntheticIntervals::RUNNER
                )
                .as_bytes(),
            )
            .unwrap();
        thread::sleep(Duration::from_millis(20));

        let started = std::time::Instant::now();
        drop(server);
        assert!(
            started.elapsed() < Duration::from_secs(1),
            "hanging worker delayed server shutdown"
        );
        let _ = stream.shutdown(Shutdown::Both);
    }
}
