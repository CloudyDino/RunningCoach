use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use runningcoach_test_upstream::{Faults, LoopbackUpstream, SyntheticIntervals};
use serde_json::json;

fn main() {
    let upstream = LoopbackUpstream::start();
    let control = TcpListener::bind("127.0.0.1:0").expect("control listener binds");
    let control_url = format!(
        "http://{}",
        control
            .local_addr()
            .expect("control listener has an address")
    );
    println!(
        "{}",
        json!({
            "upstreamUrl": upstream.api_base_url(),
            "controlUrl": control_url,
        })
    );
    std::io::stdout().flush().expect("readiness is flushed");

    let stop = Arc::new(AtomicBool::new(false));
    let thread_stop = Arc::clone(&stop);
    let fake = upstream.fake().clone();
    let control_thread = thread::Builder::new()
        .name("test-upstream-control".to_string())
        .spawn(move || {
            control
                .set_nonblocking(true)
                .expect("control listener becomes nonblocking");
            while !thread_stop.load(Ordering::Acquire) {
                match control.accept() {
                    Ok((stream, _)) => {
                        let request_fake = fake.clone();
                        thread::spawn(move || serve_control(stream, &request_fake));
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) if thread_stop.load(Ordering::Acquire) => break,
                    Err(error) => panic!("control listener failed: {error}"),
                }
            }
        })
        .expect("control server starts");

    let mut input = Vec::new();
    let _ = std::io::stdin().read_to_end(&mut input);
    stop.store(true, Ordering::Release);
    let _ = TcpStream::connect(control_url.strip_prefix("http://").unwrap());
    control_thread.join().expect("control server stops");
}

fn serve_control(mut stream: TcpStream, fake: &runningcoach_test_upstream::FakeIntervalsUpstream) {
    stream
        .set_read_timeout(Some(Duration::from_secs(2)))
        .expect("control stream has a read timeout");
    let mut data = Vec::new();
    let mut buffer = [0; 1024];
    while !data.windows(4).any(|bytes| bytes == b"\r\n\r\n") && data.len() < 16 * 1024 {
        match stream.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => data.extend_from_slice(&buffer[..count]),
            Err(_) => break,
        }
    }
    let request = String::from_utf8_lossy(&data);
    let (method, path) = request
        .lines()
        .next()
        .and_then(|line| {
            let mut parts = line.split_whitespace();
            Some((parts.next()?, parts.next()?))
        })
        .unwrap_or(("", ""));
    if method.is_empty() || path.is_empty() {
        return;
    }
    let (status, body) = match (method, path) {
        ("GET", "/status") => (
            200,
            json!({
                "requestCount": fake.requests().len(),
                "profileRequests": fake.requests().iter().filter(|request| {
                    request.method == "GET"
                        && request.path == format!(
                            "/api/v1/athlete/{}",
                            SyntheticIntervals::COACH
                        )
                }).count(),
                "tokenRequests": fake.requests().iter().filter(|request| {
                    request.method == "POST" && request.path == "/api/oauth/token"
                }).count(),
                "requests": fake.exchanges().iter().map(|exchange| json!({
                    "method": exchange.request.method,
                    "path": exchange.request.path,
                    "status": exchange.status,
                })).collect::<Vec<_>>(),
            }),
        ),
        ("POST", "/fault/profile") => {
            fake.script(
                Some("GET"),
                &format!("/api/v1/athlete/{}", SyntheticIntervals::COACH),
                0,
                1,
                Faults::server_error(),
            );
            (204, json!({}))
        }
        ("POST", "/fault/all") => {
            fake.script_all(Faults::server_error());
            (204, json!({}))
        }
        ("POST", "/fault/oauth-scope") => {
            fake.edit(|state| {
                let grant = state
                    .oauth_grants
                    .last_mut()
                    .expect("an approved OAuth grant");
                grant.scope = "ACTIVITY:READ".to_string();
            });
            (204, json!({}))
        }
        ("POST", "/fault/revoke") => {
            fake.script(
                Some("DELETE"),
                "/disconnect-app",
                0,
                1,
                Faults::server_error(),
            );
            (204, json!({}))
        }
        ("POST", "/fault/clear") => {
            fake.clear_scripts();
            (204, json!({}))
        }
        ("POST", "/reset") => {
            fake.reset_for_test();
            (204, json!({}))
        }
        _ => (
            404,
            json!({"error": "not found", "method": method, "path": path}),
        ),
    };
    let reason = if status == 200 {
        "OK"
    } else if status == 204 {
        "No Content"
    } else {
        "Not Found"
    };
    let encoded = body.to_string();
    let payload = if status == 204 { "" } else { encoded.as_str() };
    let content = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{payload}",
        payload.len()
    );
    let _ = stream.write_all(content.as_bytes());
}
