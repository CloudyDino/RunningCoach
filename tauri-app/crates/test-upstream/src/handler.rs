use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, PoisonError};
use std::thread;
use std::time::{Duration, Instant};

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use chrono::{Duration as ChronoDuration, NaiveDate};
use regex::Regex;
use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};

use crate::model::{
    form_encode, parse_form, percent_decode, ApplyPlan, Event, FakeCredential, FakeOAuthGrant,
    Folder, FolderCreate, SyntheticIntervals, UpstreamExchange, UpstreamFailure, UpstreamOptions,
    UpstreamRequest, UpstreamResponse, UpstreamState, WireFields, Workout, API_PREFIX,
    APPROVE_PATH, AUTHORIZE_PATH, DISCONNECT_PATH, OAUTH_TOKEN_PATH, SYNTHETIC_ECHOED_KEY,
};

pub const ANY_WRITE: &str = "WRITE";

#[derive(Clone, Debug)]
struct PendingAuthorization {
    client_id: String,
    redirect_uri: String,
    state: String,
    challenge: String,
}

#[derive(Debug, Default)]
struct RuleStats {
    matched: usize,
    applied: usize,
    answered: Vec<usize>,
}

type BehaviorFn =
    dyn Fn(&UpstreamCall) -> Result<UpstreamResponse, UpstreamFailure> + Send + Sync + 'static;

#[derive(Clone)]
pub struct UpstreamBehavior {
    behavior: Arc<BehaviorFn>,
}

impl UpstreamBehavior {
    pub fn new(
        behavior: impl Fn(&UpstreamCall) -> Result<UpstreamResponse, UpstreamFailure>
            + Send
            + Sync
            + 'static,
    ) -> Self {
        Self {
            behavior: Arc::new(behavior),
        }
    }

    fn respond(&self, call: &UpstreamCall) -> Result<UpstreamResponse, UpstreamFailure> {
        (self.behavior)(call)
    }
}

impl std::fmt::Debug for UpstreamBehavior {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("UpstreamBehavior")
    }
}

#[derive(Clone, Debug)]
struct ScriptRuleInner {
    method: Option<String>,
    route: Regex,
    skip: usize,
    times: usize,
    behavior: UpstreamBehavior,
    stats: Arc<Mutex<RuleStats>>,
}

#[derive(Clone, Debug)]
pub struct ScriptRule {
    inner: Arc<ScriptRuleInner>,
}

impl ScriptRule {
    pub fn matched(&self) -> usize {
        self.inner.stats.lock().unwrap().matched
    }

    pub fn applied(&self) -> usize {
        self.inner.stats.lock().unwrap().applied
    }

    pub fn applied_to(&self) -> Vec<usize> {
        self.inner.stats.lock().unwrap().answered.clone()
    }

    fn offer(&self, request: &UpstreamRequest, sequence: usize) -> bool {
        let method_matches = match self.inner.method.as_deref() {
            None => true,
            Some(ANY_WRITE) => request.is_write(),
            Some(method) => request.method == method,
        };
        if !method_matches || !self.inner.route.is_match(request.route()) {
            return false;
        }
        let mut stats = self.inner.stats.lock().unwrap();
        stats.matched += 1;
        if stats.matched <= self.inner.skip || stats.applied >= self.inner.times {
            return false;
        }
        stats.applied += 1;
        stats.answered.push(sequence);
        true
    }
}

type NextFn = dyn Fn(bool) -> Result<UpstreamResponse, UpstreamFailure> + Send + Sync + 'static;

#[derive(Clone)]
pub struct UpstreamCall {
    pub request: UpstreamRequest,
    pub upstream: FakeIntervalsUpstream,
    committing: bool,
    cancelled: Arc<AtomicBool>,
    next: Arc<NextFn>,
}

impl UpstreamCall {
    pub fn proceed(&self) -> Result<UpstreamResponse, UpstreamFailure> {
        (self.next)(self.committing)
    }

    pub fn proceed_without_committing(&self) -> Result<UpstreamResponse, UpstreamFailure> {
        (self.next)(false)
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
    }
}

#[derive(Clone, Debug)]
pub struct PauseGate {
    state: Arc<(Mutex<(bool, bool)>, Condvar)>,
}

impl Default for PauseGate {
    fn default() -> Self {
        Self::new()
    }
}

impl PauseGate {
    pub fn new() -> Self {
        Self {
            state: Arc::new((Mutex::new((false, false)), Condvar::new())),
        }
    }

    pub fn entered(&self) -> bool {
        self.state.0.lock().unwrap().0
    }

    pub fn wait_until_entered(&self) -> bool {
        let (lock, condition) = &*self.state;
        let entered = lock.lock().unwrap();
        let (state, _) = condition
            .wait_timeout_while(entered, Duration::from_secs(5), |state| !state.0)
            .unwrap();
        state.0
    }

    pub fn release(&self) {
        self.state.0.lock().unwrap().1 = true;
        self.state.1.notify_all();
    }

    fn behavior(&self, call: &UpstreamCall) -> Result<UpstreamResponse, UpstreamFailure> {
        self.state.0.lock().unwrap().0 = true;
        self.state.1.notify_all();
        loop {
            if call.is_cancelled() {
                return Err(UpstreamFailure::Cancelled);
            }
            let (lock, condition) = &*self.state;
            let released = lock.lock().unwrap();
            let (released, _) = condition
                .wait_timeout_while(released, Duration::from_millis(10), |released| !released.1)
                .unwrap();
            if released.1 {
                break;
            }
        }
        call.proceed()
    }
}

pub struct Faults;

impl Faults {
    pub fn status(status: u16) -> UpstreamBehavior {
        Self::status_with(status, UpstreamResponse::error(status))
    }

    pub fn status_with(status: u16, response: UpstreamResponse) -> UpstreamBehavior {
        debug_assert_eq!(status, response.status);
        UpstreamBehavior::new(move |_| Ok(response.clone()))
    }

    pub fn unauthorized() -> UpstreamBehavior {
        Self::status(401)
    }

    pub fn forbidden() -> UpstreamBehavior {
        Self::status(403)
    }

    pub fn not_found() -> UpstreamBehavior {
        Self::status(404)
    }

    pub fn rate_limited() -> UpstreamBehavior {
        Self::rate_limited_after(2)
    }

    pub fn rate_limited_after(retry_after_seconds: u16) -> UpstreamBehavior {
        let mut response = UpstreamResponse::error(429);
        response
            .headers
            .insert("Retry-After".to_string(), retry_after_seconds.to_string());
        UpstreamBehavior::new(move |_| Ok(response.clone()))
    }

    pub fn server_error() -> UpstreamBehavior {
        Self::server_error_with(503)
    }

    pub fn server_error_with(status: u16) -> UpstreamBehavior {
        Self::status(status)
    }

    pub fn cloudflare() -> UpstreamBehavior {
        Self::cloudflare_with(522)
    }

    pub fn cloudflare_with(status: u16) -> UpstreamBehavior {
        let mut response = UpstreamResponse::html_status(
            status,
            format!("<html><body>synthetic cloudflare {status}</body></html>"),
        );
        response
            .headers
            .insert("Server".to_string(), "cloudflare".to_string());
        UpstreamBehavior::new(move |_| Ok(response.clone()))
    }

    pub fn transport_failure() -> UpstreamBehavior {
        Self::transport_failure_with("synthetic connection reset")
    }

    pub fn transport_failure_with(message: impl Into<String>) -> UpstreamBehavior {
        let message = message.into();
        UpstreamBehavior::new(move |_| Err(UpstreamFailure::Transport(message.clone())))
    }

    pub fn delay(delay: Duration) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            let started = Instant::now();
            while started.elapsed() < delay {
                if call.is_cancelled() {
                    return Err(UpstreamFailure::Cancelled);
                }
                thread::sleep(Duration::from_millis(2));
            }
            call.proceed()
        })
    }

    pub fn hang() -> UpstreamBehavior {
        UpstreamBehavior::new(|call| loop {
            if call.is_cancelled() {
                return Err(UpstreamFailure::Cancelled);
            }
            thread::park_timeout(Duration::from_millis(10));
        })
    }

    pub fn pause(gate: PauseGate) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| gate.behavior(call))
    }

    pub fn land_then_fail() -> UpstreamBehavior {
        Self::land_then_fail_with(503)
    }

    pub fn land_then_fail_with(status: u16) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            call.proceed()?;
            Ok(UpstreamResponse::error(status))
        })
    }

    pub fn land_then_cloudflare() -> UpstreamBehavior {
        Self::land_then_cloudflare_with(524)
    }

    pub fn land_then_cloudflare_with(status: u16) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            call.proceed()?;
            Ok(UpstreamResponse::html_status(
                status,
                format!("<html><body>synthetic cloudflare {status}</body></html>"),
            ))
        })
    }

    pub fn land_then_disconnect() -> UpstreamBehavior {
        Self::land_then_disconnect_with("synthetic disconnect after commit")
    }

    pub fn land_then_disconnect_with(message: impl Into<String>) -> UpstreamBehavior {
        let message = message.into();
        UpstreamBehavior::new(move |call| {
            call.proceed()?;
            Err(UpstreamFailure::Transport(message.clone()))
        })
    }

    pub fn unreadable_body() -> UpstreamBehavior {
        Self::unreadable_body_with(true)
    }

    pub fn unreadable_body_with(land: bool) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            let mut response = if land {
                call.proceed()?
            } else {
                UpstreamResponse::json(200, "")
            };
            response.status = 200;
            response.body = "<synthetic unreadable body>".to_string();
            Ok(response)
        })
    }

    pub fn drop_write() -> UpstreamBehavior {
        UpstreamBehavior::new(UpstreamCall::proceed_without_committing)
    }

    pub fn external_edit_before(
        change: impl Fn(&mut UpstreamState) + Send + Sync + 'static,
    ) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            call.upstream.edit(&change);
            call.proceed()
        })
    }

    pub fn external_edit_after(
        change: impl Fn(&mut UpstreamState) + Send + Sync + 'static,
    ) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            let response = call.proceed()?;
            call.upstream.edit(&change);
            Ok(response)
        })
    }

    pub fn rewrite_json(
        transform: impl Fn(Value) -> Value + Send + Sync + 'static,
    ) -> UpstreamBehavior {
        UpstreamBehavior::new(move |call| {
            let response = call.proceed()?;
            if !response.is_success() || response.body.is_empty() {
                return Ok(response);
            }
            let Ok(value) = serde_json::from_str::<Value>(&response.body) else {
                return Ok(response);
            };
            let mut rewritten = response;
            rewritten.body = transform(value).to_string();
            Ok(rewritten)
        })
    }
}

#[derive(Debug)]
struct Inner {
    state: UpstreamState,
    options: UpstreamOptions,
    exchanges: Vec<UpstreamExchange>,
    rules: Vec<ScriptRule>,
    in_flight_writes: BTreeMap<usize, BTreeSet<String>>,
    overlaps: Vec<(usize, usize)>,
    pending: BTreeMap<String, PendingAuthorization>,
    next_approval: usize,
    next_code: usize,
}

impl Inner {
    fn new(state: UpstreamState, options: UpstreamOptions) -> Self {
        Self {
            state,
            options,
            exchanges: Vec::new(),
            rules: Vec::new(),
            in_flight_writes: BTreeMap::new(),
            overlaps: Vec::new(),
            pending: BTreeMap::new(),
            next_approval: 1,
            next_code: 1,
        }
    }
}

/// The single mutable synthetic intervals.icu state machine.
#[derive(Clone, Debug)]
pub struct FakeIntervalsUpstream {
    inner: Arc<Mutex<Inner>>,
}

impl FakeIntervalsUpstream {
    pub fn new() -> Self {
        Self::with_options(UpstreamOptions::default())
    }

    pub fn with_options(options: UpstreamOptions) -> Self {
        Self::from_state_with_options(SyntheticIntervals::state(), options)
    }

    pub fn from_state(state: UpstreamState) -> Self {
        Self::from_state_with_options(state, UpstreamOptions::default())
    }

    pub fn from_state_with_options(state: UpstreamState, options: UpstreamOptions) -> Self {
        Self {
            inner: Arc::new(Mutex::new(Inner::new(state, options))),
        }
    }

    pub fn state(&self) -> UpstreamState {
        self.lock().state.clone()
    }

    pub fn edit(&self, change: impl FnOnce(&mut UpstreamState)) -> UpstreamState {
        let mut inner = self.lock();
        change(&mut inner.state);
        inner.state.clone()
    }

    pub fn exchanges(&self) -> Vec<UpstreamExchange> {
        self.lock().exchanges.clone()
    }

    pub fn requests(&self) -> Vec<UpstreamRequest> {
        self.exchanges()
            .into_iter()
            .map(|exchange| exchange.request)
            .collect()
    }

    pub fn reset_for_test(&self) {
        let mut inner = self.lock();
        let options = inner.options.clone();
        *inner = Inner::new(SyntheticIntervals::state(), options);
    }

    pub fn writes(&self) -> Vec<UpstreamRequest> {
        self.exchanges()
            .into_iter()
            .filter(|exchange| exchange.request.is_write())
            .map(|exchange| exchange.request)
            .collect()
    }

    pub fn landed_writes(&self) -> Vec<UpstreamExchange> {
        self.exchanges()
            .into_iter()
            .filter(UpstreamExchange::landed)
            .collect()
    }

    pub fn overlapping_writes(&self) -> Vec<(usize, usize)> {
        self.lock().overlaps.clone()
    }

    pub fn unknown_write_fields(&self) -> BTreeMap<usize, Vec<String>> {
        self.exchanges()
            .into_iter()
            .filter(|exchange| !exchange.unknown_fields.is_empty())
            .map(|exchange| (exchange.sequence, exchange.unknown_fields))
            .collect()
    }

    pub fn script(
        &self,
        method: Option<&str>,
        route: &str,
        skip: usize,
        times: usize,
        behavior: UpstreamBehavior,
    ) -> ScriptRule {
        let rule = ScriptRule {
            inner: Arc::new(ScriptRuleInner {
                method: method.map(str::to_string),
                route: Regex::new(&format!("^(?:{route})$")).expect("script route regex is valid"),
                skip,
                times,
                behavior,
                stats: Arc::new(Mutex::new(RuleStats::default())),
            }),
        };
        self.lock().rules.push(rule.clone());
        rule
    }

    pub fn script_all(&self, behavior: UpstreamBehavior) -> ScriptRule {
        self.script(None, ".*", 0, 1, behavior)
    }

    pub fn clear_scripts(&self) {
        self.lock().rules.clear();
    }

    pub fn add_oauth_grant(&self, grant: FakeOAuthGrant) {
        self.edit(|state| state.oauth_grants.push(grant));
    }

    pub fn handle(&self, request: UpstreamRequest) -> Result<UpstreamResponse, UpstreamFailure> {
        self.handle_cancellable(request, Arc::new(AtomicBool::new(false)))
    }

    pub fn handle_with_timeout(
        &self,
        request: UpstreamRequest,
        timeout: Duration,
    ) -> Result<UpstreamResponse, UpstreamFailure> {
        self.handle_with_timeout_and_cancel(request, timeout, Arc::new(AtomicBool::new(false)))
    }

    pub(crate) fn handle_with_timeout_and_cancel(
        &self,
        request: UpstreamRequest,
        timeout: Duration,
        cancelled: Arc<AtomicBool>,
    ) -> Result<UpstreamResponse, UpstreamFailure> {
        let upstream = self.clone();
        let worker_cancelled = Arc::clone(&cancelled);
        let (result_sender, result_receiver) = mpsc::channel();
        thread::spawn(move || {
            let _ = result_sender.send(upstream.handle_cancellable(request, worker_cancelled));
        });
        match result_receiver.recv_timeout(timeout) {
            Ok(result) => result,
            Err(mpsc::RecvTimeoutError::Timeout) => {
                cancelled.store(true, Ordering::Release);
                let _ = result_receiver
                    .recv()
                    .unwrap_or(Err(UpstreamFailure::Cancelled));
                Err(UpstreamFailure::Cancelled)
            }
            Err(error) => panic!("upstream request worker disconnected: {error}"),
        }
    }

    fn handle_cancellable(
        &self,
        request: UpstreamRequest,
        cancelled: Arc<AtomicBool>,
    ) -> Result<UpstreamResponse, UpstreamFailure> {
        let (sequence, rules) = {
            let mut inner = self.lock();
            let sequence = inner.exchanges.len();
            let resources = write_resources(&inner, &request);
            if !resources.is_empty() {
                let conflicts = inner
                    .in_flight_writes
                    .iter()
                    .filter_map(|(existing, active)| {
                        active.intersection(&resources).next().map(|_| *existing)
                    })
                    .collect::<Vec<_>>();
                for existing in conflicts {
                    inner.overlaps.push((existing, sequence));
                }
                inner.in_flight_writes.insert(sequence, resources);
            }
            inner.exchanges.push(UpstreamExchange {
                sequence,
                request: request.clone(),
                status: None,
                response_body: None,
                failure: None,
                completed: false,
                served_status: None,
                committed: false,
                unknown_fields: WireFields::unknown(&request),
            });
            (sequence, inner.rules.clone())
        };
        let result = chain(self, request, sequence, &rules, 0, true, cancelled);
        let mut inner = self.lock();
        inner.in_flight_writes.remove(&sequence);
        match &result {
            Ok(response) => {
                let exchange = &mut inner.exchanges[sequence];
                exchange.status = Some(response.status);
                exchange.response_body = Some(response.body.clone());
                exchange.completed = true;
            }
            Err(failure) => {
                let exchange = &mut inner.exchanges[sequence];
                exchange.failure = Some(failure.message());
                exchange.completed = true;
            }
        }
        result
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

impl Default for FakeIntervalsUpstream {
    fn default() -> Self {
        Self::new()
    }
}

fn chain(
    upstream: &FakeIntervalsUpstream,
    request: UpstreamRequest,
    sequence: usize,
    rules: &[ScriptRule],
    from: usize,
    commit: bool,
    cancelled: Arc<AtomicBool>,
) -> Result<UpstreamResponse, UpstreamFailure> {
    for (index, rule) in rules.iter().enumerate().skip(from) {
        if !rule.offer(&request, sequence) {
            continue;
        }
        let next_upstream = upstream.clone();
        let next_request = request.clone();
        let next_rules = rules.to_vec();
        let next_cancelled = Arc::clone(&cancelled);
        let next = Arc::new(move |next_commit| {
            chain(
                &next_upstream,
                next_request.clone(),
                sequence,
                &next_rules,
                index + 1,
                next_commit,
                Arc::clone(&next_cancelled),
            )
        }) as Arc<NextFn>;
        let call = UpstreamCall {
            request: request.clone(),
            upstream: upstream.clone(),
            committing: commit,
            cancelled,
            next,
        };
        return rule.inner.behavior.respond(&call);
    }
    if cancelled.load(Ordering::Acquire) {
        return Err(UpstreamFailure::Cancelled);
    }
    let mut inner = upstream.lock();
    let before = (!commit).then(|| inner.state.clone());
    let response = serve(&mut inner, &request);
    let served_status = response.status;
    let committed = commit
        && request.is_write()
        && (response.is_success()
            || request.path == APPROVE_PATH && request.method == "POST" && response.status == 302);
    if let Some(before) = before {
        inner.state = before;
    }
    let exchange = &mut inner.exchanges[sequence];
    exchange.served_status = Some(served_status);
    exchange.committed = committed;
    Ok(response)
}

fn write_resources(inner: &Inner, request: &UpstreamRequest) -> BTreeSet<String> {
    if !request.is_write() {
        return BTreeSet::new();
    }
    let segments: Vec<_> = request.route().trim_start_matches('/').split('/').collect();
    let mut resources = BTreeSet::new();
    if segments.len() >= 2 && segments[0] == "athlete" {
        resources.insert(format!("athlete:{}", segments[1]));
    } else {
        resources.insert(format!("route:{}", request.route()));
    }
    if let Some(owner) = inner
        .state
        .credential(request.header("Authorization"))
        .map(|credential| credential.owner_id)
    {
        resources.insert(format!("owner:{owner}"));
    }
    resources
}

fn serve(inner: &mut Inner, request: &UpstreamRequest) -> UpstreamResponse {
    if request.method == "OPTIONS" {
        return UpstreamResponse {
            status: 204,
            body: String::new(),
            headers: BTreeMap::new(),
        };
    }
    if request.path == AUTHORIZE_PATH {
        return authorize(inner, request);
    }
    if request.path == APPROVE_PATH {
        return approve(inner, request);
    }
    if request.path == OAUTH_TOKEN_PATH {
        return exchange(inner, request);
    }
    if !request.path.starts_with(&format!("{API_PREFIX}/")) {
        return UpstreamResponse::error(404);
    }

    let Some(credential) = inner.state.credential(request.header("Authorization")) else {
        return UpstreamResponse::error(401);
    };
    let segments: Vec<_> = request
        .path
        .strip_prefix(API_PREFIX)
        .unwrap_or("")
        .trim_start_matches('/')
        .split('/')
        .map(percent_decode)
        .collect();
    if request.path == DISCONNECT_PATH {
        return if request.method == "DELETE" {
            inner
                .state
                .credentials
                .retain(|stored| stored != &credential);
            UpstreamResponse::json(200, "")
        } else {
            UpstreamResponse::error(405)
        };
    }
    if segments.len() < 2 || segments[0] != "athlete" {
        return UpstreamResponse::error(404);
    }
    let athlete_id = &segments[1];
    if athlete_id != &credential.owner_id && !credential.coached.iter().any(|id| id == athlete_id) {
        return UpstreamResponse::error(403);
    }
    let Some(athlete) = inner.state.athletes.get(athlete_id).cloned() else {
        return UpstreamResponse::error(404);
    };
    if credential.oauth && athlete_id != &credential.owner_id && !athlete.allows_coach_apps {
        return UpstreamResponse::error(403);
    }

    athlete_route(inner, request, &credential, &athlete, &segments[2..])
}

fn athlete_route(
    inner: &mut Inner,
    request: &UpstreamRequest,
    credential: &FakeCredential,
    athlete: &crate::FakeAthlete,
    rest: &[String],
) -> UpstreamResponse {
    if rest.len() > 2 {
        return UpstreamResponse::error(404);
    }
    let item = rest.get(1).map(String::as_str).unwrap_or("");
    let method = request.method.as_str();
    let resource = rest.first().map(String::as_str);
    let with_id = rest.len() == 2;
    match (method, resource, with_id) {
        ("GET", None, false) => profile(inner, athlete),
        ("GET", Some("activities"), false) => activities(inner, request, &athlete.id),
        ("GET", Some("activities"), true) => activity_details(inner, request, &athlete.id, item),
        ("GET", Some("wellness"), false) => wellness(inner, request, &athlete.id),
        ("GET", Some("events"), false) => events(inner, request, &athlete.id),
        ("POST", Some("events"), false) => create_event(inner, request, &athlete.id),
        ("PUT", Some("events"), true) => update_event(inner, request, &athlete.id, item),
        ("DELETE", Some("events"), true) => delete_event(inner, &athlete.id, item),
        ("GET", Some("training-plan"), false) => training_plan(inner, athlete),
        ("PUT", Some("training-plan"), false) => apply_plan(inner, request, credential, athlete),
        ("GET", Some("sport-settings"), false) => json_response(
            inner
                .state
                .sport_settings
                .get(&athlete.id)
                .cloned()
                .unwrap_or_default(),
        ),
        ("PUT", Some("sport-settings"), true) => {
            update_sport_settings(inner, request, &athlete.id, item)
        }
        ("GET", Some("folders"), false) => {
            let documents = folder_documents(inner, &athlete.id);
            raw_json_value(Value::Array(documents))
        }
        ("POST", Some("folders"), false) => create_folder(inner, request, &athlete.id),
        ("PUT", Some("folders"), true) => update_folder(inner, request, &athlete.id, item),
        ("GET", Some("workouts"), false) => workouts(inner, request, &athlete.id),
        ("POST", Some("workouts"), false) => create_workout(inner, request, &athlete.id),
        ("PUT", Some("workouts"), true) => update_workout(inner, request, &athlete.id, item),
        ("DELETE", Some("workouts"), true) => delete_workout(inner, &athlete.id, item),
        _ => UpstreamResponse::error(404),
    }
}

fn activities(inner: &Inner, request: &UpstreamRequest, athlete_id: &str) -> UpstreamResponse {
    let Some(oldest) = request.query.get("oldest") else {
        return UpstreamResponse::error(400);
    };
    let Ok(oldest) = parse_date(oldest) else {
        return UpstreamResponse::error(422);
    };
    let newest = request.query.get("newest").map(|newest| newest.as_str());
    let newest_date = newest.and_then(|newest| (newest.len() <= 10).then(|| parse_date(newest)));
    if newest_date.as_ref().is_some_and(Result::is_err) {
        return UpstreamResponse::error(422);
    }
    let mut values = inner
        .state
        .activities
        .get(athlete_id)
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter(|activity| {
            let Ok(day) = parse_date(&activity.start_date_local) else {
                return false;
            };
            day >= oldest
                && match newest {
                    None => true,
                    Some(newest) if newest.len() > 10 => {
                        activity.start_date_local.as_str() <= newest
                    }
                    Some(_) => day <= *newest_date.as_ref().unwrap().as_ref().unwrap(),
                }
        })
        .collect::<Vec<_>>();
    values.sort_by(|left, right| {
        right
            .start_date_local
            .cmp(&left.start_date_local)
            .then(left.id.cmp(&right.id))
    });
    let limit = request
        .query
        .get("limit")
        .and_then(|limit| limit.parse::<usize>().ok())
        .unwrap_or(usize::MAX);
    values.truncate(limit);
    json_response(values)
}

fn activity_details(
    inner: &Inner,
    request: &UpstreamRequest,
    athlete_id: &str,
    ids: &str,
) -> UpstreamResponse {
    let known: BTreeSet<_> = inner
        .state
        .activities
        .get(athlete_id)
        .into_iter()
        .flat_map(|activities| activities.iter().map(|activity| activity.id.as_str()))
        .collect();
    let with_intervals = request
        .query
        .get("intervals")
        .is_some_and(|value| value == "true");
    let details = ids
        .split(',')
        .filter(|id| known.contains(*id))
        .map(|id| {
            let mut detail = json!({"id": id});
            if with_intervals {
                if let Some(intervals) = inner.state.activity_intervals.get(id) {
                    detail["icu_intervals"] = serde_json::to_value(intervals).unwrap();
                }
            }
            detail
        })
        .collect::<Vec<_>>();
    json_value(Value::Array(details))
}

fn wellness(inner: &Inner, request: &UpstreamRequest, athlete_id: &str) -> UpstreamResponse {
    let Ok((oldest, newest)) = request_range(request) else {
        return range_error(request);
    };
    let records = inner
        .state
        .wellness
        .get(athlete_id)
        .into_iter()
        .flatten()
        .filter(|record| {
            record
                .get("id")
                .and_then(Value::as_str)
                .and_then(|value| parse_date(value).ok())
                .is_some_and(|day| (oldest..=newest).contains(&day))
        })
        .cloned()
        .collect();
    raw_json_value(Value::Array(records))
}

fn events(inner: &Inner, request: &UpstreamRequest, athlete_id: &str) -> UpstreamResponse {
    let Ok((oldest, newest)) = request_range(request) else {
        return range_error(request);
    };
    let events = inner
        .state
        .events_of(athlete_id)
        .into_iter()
        .filter(|event| {
            let Ok(start) = parse_date(&event.start_date_local) else {
                return false;
            };
            let end = event
                .end_date_local
                .as_deref()
                .and_then(|value| parse_date(value).ok())
                .unwrap_or(start + ChronoDuration::days(1));
            start <= newest && end > oldest
        })
        .collect::<Vec<_>>();
    json_response(events)
}

fn create_event(
    inner: &mut Inner,
    request: &UpstreamRequest,
    athlete_id: &str,
) -> UpstreamResponse {
    let Ok(Value::Object(mut body)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    if body.get("category").and_then(Value::as_str).is_none()
        || body
            .get("start_date_local")
            .and_then(Value::as_str)
            .is_none_or(|value| parse_date(value).is_err())
    {
        return UpstreamResponse::error(422);
    }
    let id = next_id(inner);
    body.insert("id".to_string(), Value::from(id));
    match serde_json::from_value::<Event>(Value::Object(body)) {
        Ok(event) => {
            inner
                .state
                .events
                .entry(athlete_id.to_string())
                .or_default()
                .insert(id, event.clone());
            json_response(event)
        }
        Err(_) => UpstreamResponse::error(422),
    }
}

fn update_event(
    inner: &mut Inner,
    request: &UpstreamRequest,
    athlete_id: &str,
    id: &str,
) -> UpstreamResponse {
    let Some(id) = id.parse::<i64>().ok() else {
        return UpstreamResponse::error(404);
    };
    let Some(existing) = inner
        .state
        .events
        .get(athlete_id)
        .and_then(|events| events.get(&id))
        .cloned()
    else {
        return UpstreamResponse::error(404);
    };
    let Ok(Value::Object(patch)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    let Ok(updated) = merge(existing, patch) else {
        return UpstreamResponse::error(422);
    };
    inner
        .state
        .events
        .get_mut(athlete_id)
        .unwrap()
        .insert(id, updated.clone());
    json_response(updated)
}

fn delete_event(inner: &mut Inner, athlete_id: &str, id: &str) -> UpstreamResponse {
    let Some(id) = id.parse::<i64>().ok() else {
        return UpstreamResponse::error(404);
    };
    let Some(events) = inner.state.events.get_mut(athlete_id) else {
        return UpstreamResponse::error(404);
    };
    if events.remove(&id).is_none() {
        return UpstreamResponse::error(404);
    }
    UpstreamResponse::json(200, "")
}

fn profile(inner: &Inner, athlete: &crate::FakeAthlete) -> UpstreamResponse {
    let mut response = serde_json::json!({
        "id": athlete.id,
        "name": athlete.name,
        "sportSettings": inner.state.sport_settings.get(&athlete.id).cloned().unwrap_or_default(),
        "icu_api_key": SYNTHETIC_ECHOED_KEY,
        "timezone": athlete.timezone
    });
    if let Some(availability) = &athlete.training_availability {
        response["training_availability"] = serde_json::to_value(availability).unwrap();
    }
    json_value(response)
}

fn training_plan(inner: &Inner, athlete: &crate::FakeAthlete) -> UpstreamResponse {
    let applied = inner.state.training_plans.get(&athlete.id);
    let folder = applied.and_then(|plan| inner.state.folder(plan.folder_id));
    json_value(json!({
        "athlete_id": athlete.id,
        "training_plan_id": applied.map(|plan| plan.folder_id),
        "training_plan_start_date": applied.map(|plan| plan.start_date.clone()),
        "timezone": athlete.timezone,
        "training_plan": folder.map(folder_json)
    }))
}

fn apply_plan(
    inner: &mut Inner,
    request: &UpstreamRequest,
    credential: &FakeCredential,
    athlete: &crate::FakeAthlete,
) -> UpstreamResponse {
    let Ok(apply) = serde_json::from_str::<ApplyPlan>(&request.body) else {
        return UpstreamResponse::error(if request.body.parse::<Value>().is_ok() {
            422
        } else {
            400
        });
    };
    let Ok(start) = parse_date(&apply.training_plan_start_date) else {
        return UpstreamResponse::error(422);
    };
    let Some(owner) = inner
        .state
        .folder_owner(apply.training_plan_id)
        .map(str::to_string)
    else {
        return UpstreamResponse::error(404);
    };
    if owner != credential.owner_id && !credential.coached.iter().any(|athlete| athlete == &owner) {
        return UpstreamResponse::error(404);
    }
    inner.state.training_plans.insert(
        athlete.id.clone(),
        crate::AppliedPlan {
            folder_id: apply.training_plan_id,
            start_date: start.to_string(),
        },
    );
    if inner.options.materialize_applied_plans {
        let workouts = inner.state.workouts_in(&owner, apply.training_plan_id);
        for workout in workouts {
            let id = next_id(inner);
            let day = start + ChronoDuration::days(i64::from(workout.day.unwrap_or(0)));
            inner
                .state
                .events
                .entry(athlete.id.clone())
                .or_default()
                .insert(
                    id,
                    Event {
                        id,
                        category: "WORKOUT".to_string(),
                        start_date_local: format!("{day}T00:00:00"),
                        name: workout.name,
                        plan_folder_id: Some(apply.training_plan_id),
                        plan_workout_id: Some(workout.id),
                        end_date_local: None,
                        description: workout.description,
                        training_availability: None,
                        max_training_time: None,
                        can_train_sports: None,
                        kind: workout.kind,
                        distance: None,
                        distance_target: None,
                        external_id: None,
                        workout_doc: None,
                    },
                );
        }
    }
    training_plan(inner, athlete)
}

fn update_sport_settings(
    inner: &mut Inner,
    request: &UpstreamRequest,
    athlete_id: &str,
    id: &str,
) -> UpstreamResponse {
    let Ok(id) = id.parse::<i64>() else {
        return UpstreamResponse::error(404);
    };
    let Some(settings) = inner.state.sport_settings.get_mut(athlete_id) else {
        return UpstreamResponse::error(404);
    };
    let Some(index) = settings.iter().position(|settings| settings.id == Some(id)) else {
        return UpstreamResponse::error(404);
    };
    let Ok(Value::Object(patch)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    let Ok(updated) = merge(settings[index].clone(), patch) else {
        return UpstreamResponse::error(422);
    };
    settings[index] = updated.clone();
    json_response(updated)
}

fn folder_documents(inner: &Inner, owner_id: &str) -> Vec<Value> {
    inner
        .state
        .folders
        .get(owner_id)
        .into_iter()
        .flat_map(|folders| folders.values())
        .map(|folder| folder_document(inner, owner_id, folder))
        .collect()
}

fn folder_document(inner: &Inner, owner_id: &str, folder: &Folder) -> Value {
    let mut document = serde_json::Map::new();
    if let Some(extra) = inner
        .state
        .folder_extra_fields
        .get(owner_id)
        .and_then(|folders| folders.get(&folder.id))
    {
        document.extend(extra.clone());
    }
    let Value::Object(known) = serde_json::to_value(folder).unwrap() else {
        unreachable!()
    };
    document.extend(known);
    Value::Object(document)
}

fn folder_json(folder: &Folder) -> Value {
    serde_json::to_value(folder).expect("folder serializes")
}

fn create_folder(inner: &mut Inner, request: &UpstreamRequest, owner_id: &str) -> UpstreamResponse {
    let Ok(create) = serde_json::from_str::<FolderCreate>(&request.body) else {
        return UpstreamResponse::error(if request.body.parse::<Value>().is_ok() {
            422
        } else {
            400
        });
    };
    if parse_date(&create.start_date_local).is_err() {
        return UpstreamResponse::error(422);
    }
    let folder = Folder {
        id: next_id(inner),
        name: create.name,
        kind: Some(create.kind),
        start_date_local: Some(create.start_date_local),
        athlete_id: Some(owner_id.to_string()),
        description: create.description,
        starting_ctl: create.starting_ctl,
        starting_atl: create.starting_atl,
    };
    inner
        .state
        .folders
        .entry(owner_id.to_string())
        .or_default()
        .insert(folder.id, folder.clone());
    json_response(folder)
}

fn update_folder(
    inner: &mut Inner,
    request: &UpstreamRequest,
    owner_id: &str,
    id: &str,
) -> UpstreamResponse {
    let Ok(id) = id.parse::<i64>() else {
        return UpstreamResponse::error(404);
    };
    let Some(existing) = inner
        .state
        .folders
        .get(owner_id)
        .and_then(|folders| folders.get(&id))
        .cloned()
    else {
        return UpstreamResponse::error(404);
    };
    let Ok(Value::Object(body)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    let typed_keys = ["name", "type", "start_date_local", "description"];
    let typed = body
        .iter()
        .filter(|(key, _)| typed_keys.contains(&key.as_str()))
        .map(|(key, value)| (key.clone(), value.clone()))
        .collect();
    let Ok(updated) = merge::<Folder>(existing, typed) else {
        return UpstreamResponse::error(422);
    };
    let extras = body
        .into_iter()
        .filter(|(key, _)| {
            !matches!(
                key.as_str(),
                "id" | "athlete_id" | "name" | "type" | "start_date_local" | "description"
            )
        })
        .collect::<Map<_, _>>();
    let stored = inner
        .state
        .folder_extra_fields
        .entry(owner_id.to_string())
        .or_default()
        .entry(id)
        .or_default();
    stored.extend(extras);
    inner
        .state
        .folders
        .get_mut(owner_id)
        .unwrap()
        .insert(id, updated.clone());
    raw_json_value(folder_document(inner, owner_id, &updated))
}

fn workouts(inner: &Inner, request: &UpstreamRequest, owner_id: &str) -> UpstreamResponse {
    let folder_id = request
        .query
        .get("folderId")
        .and_then(|value| value.parse::<i64>().ok());
    let values = inner
        .state
        .workouts
        .get(owner_id)
        .into_iter()
        .flat_map(|workouts| workouts.values().cloned())
        .filter(|workout| {
            folder_id.is_none()
                || inner.options.leak_other_folder_workouts
                || workout.folder_id == folder_id
        })
        .collect::<Vec<_>>();
    json_response(values)
}

fn create_workout(
    inner: &mut Inner,
    request: &UpstreamRequest,
    owner_id: &str,
) -> UpstreamResponse {
    let Ok(Value::Object(mut body)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    let Some(folder_id) = body.get("folder_id").and_then(Value::as_i64) else {
        return UpstreamResponse::error(422);
    };
    if !inner
        .state
        .folders
        .get(owner_id)
        .is_some_and(|folders| folders.contains_key(&folder_id))
    {
        return UpstreamResponse::error(404);
    }
    let id = next_id(inner);
    body.insert("id".to_string(), Value::from(id));
    let Ok(mut workout) = serde_json::from_value::<Workout>(Value::Object(body)) else {
        return UpstreamResponse::error(422);
    };
    workout.workout_doc = inner
        .options
        .parse_workout_doc(workout.description.as_deref());
    inner
        .state
        .workouts
        .entry(owner_id.to_string())
        .or_default()
        .insert(id, workout.clone());
    json_response(workout)
}

fn update_workout(
    inner: &mut Inner,
    request: &UpstreamRequest,
    owner_id: &str,
    id: &str,
) -> UpstreamResponse {
    let Ok(id) = id.parse::<i64>() else {
        return UpstreamResponse::error(404);
    };
    let Some(existing) = inner
        .state
        .workouts
        .get(owner_id)
        .and_then(|workouts| workouts.get(&id))
        .cloned()
    else {
        return UpstreamResponse::error(404);
    };
    let Ok(Value::Object(mut patch)) = serde_json::from_str(&request.body) else {
        return UpstreamResponse::error(400);
    };
    patch.remove("folder_id");
    let Ok(mut updated) = merge::<Workout>(existing.clone(), patch) else {
        return UpstreamResponse::error(422);
    };
    if updated.description != existing.description {
        updated.workout_doc = inner
            .options
            .parse_workout_doc(updated.description.as_deref());
    }
    inner
        .state
        .workouts
        .get_mut(owner_id)
        .unwrap()
        .insert(id, updated.clone());
    json_response(updated)
}

fn delete_workout(inner: &mut Inner, owner_id: &str, id: &str) -> UpstreamResponse {
    let Ok(id) = id.parse::<i64>() else {
        return UpstreamResponse::error(404);
    };
    let Some(workouts) = inner.state.workouts.get_mut(owner_id) else {
        return UpstreamResponse::error(404);
    };
    if workouts.remove(&id).is_none() {
        return UpstreamResponse::error(404);
    }
    UpstreamResponse::json(200, "")
}

fn authorize(inner: &mut Inner, request: &UpstreamRequest) -> UpstreamResponse {
    if request.method != "GET" {
        return UpstreamResponse::error(405);
    }
    let required = ["client_id", "redirect_uri", "state", "code_challenge"];
    if required
        .iter()
        .any(|name| request.query.get(*name).is_none_or(String::is_empty))
        || request
            .query
            .get("code_challenge_method")
            .map(String::as_str)
            != Some("S256")
    {
        return UpstreamResponse::error(400);
    }
    let approval_id = format!("synthetic-approval-{}", inner.next_approval);
    inner.next_approval += 1;
    inner.pending.insert(
        approval_id.clone(),
        PendingAuthorization {
            client_id: request.query["client_id"].clone(),
            redirect_uri: request.query["redirect_uri"].clone(),
            state: request.query["state"].clone(),
            challenge: request.query["code_challenge"].clone(),
        },
    );
    let body = format!(
        r#"<!doctype html><html><body><h1>Approve synthetic access</h1><form method="post" action="{APPROVE_PATH}"><input type="hidden" name="approval_id" value="{}"><button type="submit">Approve</button></form></body></html>"#,
        html_escape(&approval_id)
    );
    let mut response = UpstreamResponse::html(body);
    response.headers.insert(
        "Content-Security-Policy".to_string(),
        "default-src 'none'; form-action 'self'".to_string(),
    );
    response
}

fn approve(inner: &mut Inner, request: &UpstreamRequest) -> UpstreamResponse {
    if request.method != "POST" {
        return UpstreamResponse::error(405);
    }
    let form = parse_form(&request.body);
    let Some(approval_id) = form.get("approval_id") else {
        return UpstreamResponse::error(400);
    };
    let Some(authorization) = inner.pending.remove(approval_id) else {
        return UpstreamResponse::error(400);
    };
    let code = format!("synthetic-code-{}", inner.next_code);
    inner.next_code += 1;
    inner.state.oauth_grants.push(FakeOAuthGrant {
        client_id: authorization.client_id,
        code: code.clone(),
        challenge: authorization.challenge,
        credential: FakeCredential::new(
            SyntheticIntervals::EXCHANGED_OAUTH_TOKEN,
            SyntheticIntervals::COACH,
            [
                SyntheticIntervals::RUNNER,
                SyntheticIntervals::BLOCKING_RUNNER,
            ],
            false,
        ),
        scope: "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"
            .to_string(),
    });
    let separator = if authorization.redirect_uri.contains('?') {
        '&'
    } else {
        '?'
    };
    UpstreamResponse::redirect(format!(
        "{}{separator}code={}&state={}",
        authorization.redirect_uri,
        form_encode(&code),
        form_encode(&authorization.state)
    ))
}

fn exchange(inner: &mut Inner, request: &UpstreamRequest) -> UpstreamResponse {
    if request.method != "POST" {
        return UpstreamResponse::error(405);
    }
    let form = parse_form(&request.body);
    let grant_index = inner.state.oauth_grants.iter().position(|grant| {
        form.get("client_id") == Some(&grant.client_id) && form.get("code") == Some(&grant.code)
    });
    let Some(index) = grant_index else {
        return UpstreamResponse::json(400, r#"{"error":"invalid_grant"}"#);
    };
    let grant = inner.state.oauth_grants.remove(index);
    let verified = form
        .get("code_verifier")
        .is_some_and(|verifier| pkce_s256_challenge(verifier) == grant.challenge);
    if !verified {
        return UpstreamResponse::json(400, r#"{"error":"invalid_grant"}"#);
    }
    let mut credential = grant.credential;
    credential.oauth = true;
    let owner = inner.state.athletes.get(&credential.owner_id);
    let response = json!({
        "token_type": "Bearer",
        "access_token": credential.secret,
        "scope": grant.scope,
        "athlete": {
            "id": credential.owner_id,
            "name": owner.and_then(|athlete| athlete.name.clone())
        }
    });
    inner.state.credentials.push(credential);
    json_value(response)
}

fn next_id(inner: &mut Inner) -> i64 {
    let id = inner.state.next_id;
    inner.state.next_id += 1;
    id
}

fn request_range(request: &UpstreamRequest) -> Result<(NaiveDate, NaiveDate), ()> {
    let oldest = request.query.get("oldest").ok_or(())?;
    let newest = request.query.get("newest").ok_or(())?;
    Ok((parse_date(oldest)?, parse_date(newest)?))
}

fn range_error(request: &UpstreamRequest) -> UpstreamResponse {
    if !request.query.contains_key("oldest") || !request.query.contains_key("newest") {
        UpstreamResponse::error(400)
    } else {
        UpstreamResponse::error(422)
    }
}

fn parse_date(text: &str) -> Result<NaiveDate, ()> {
    NaiveDate::parse_from_str(text.get(..10).unwrap_or(text), "%Y-%m-%d").map_err(|_| ())
}

fn merge<T>(existing: T, patch: Map<String, Value>) -> Result<T, serde_json::Error>
where
    T: Serialize + DeserializeOwned,
{
    let Value::Object(mut base) = serde_json::to_value(existing)? else {
        unreachable!()
    };
    for (key, value) in patch {
        if key != "id" {
            base.insert(key, value);
        }
    }
    serde_json::from_value(Value::Object(base))
}

fn json_response<T: Serialize>(value: T) -> UpstreamResponse {
    UpstreamResponse::json(200, serde_json::to_string(&value).unwrap())
}

fn json_value(value: Value) -> UpstreamResponse {
    fn without_nulls(value: &mut Value) {
        match value {
            Value::Array(values) => {
                for value in values {
                    without_nulls(value);
                }
            }
            Value::Object(values) => {
                values.retain(|_, value| !value.is_null());
                for value in values.values_mut() {
                    without_nulls(value);
                }
            }
            _ => {}
        }
    }
    let mut value = value;
    without_nulls(&mut value);
    UpstreamResponse::json(200, value.to_string())
}

fn raw_json_value(value: Value) -> UpstreamResponse {
    UpstreamResponse::json(200, value.to_string())
}

fn html_escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('"', "&quot;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

pub fn upstream_request(
    method: &str,
    route: &str,
    credential: Option<&FakeCredential>,
) -> UpstreamRequest {
    UpstreamRequest {
        method: method.to_string(),
        path: if route.starts_with("/api/") || route.starts_with("/oauth/") {
            route.to_string()
        } else {
            format!("{API_PREFIX}{route}")
        },
        query: BTreeMap::new(),
        headers: credential
            .map(|credential| {
                BTreeMap::from([
                    ("Authorization".to_string(), credential.authorization()),
                    ("Accept".to_string(), "application/json".to_string()),
                ])
            })
            .unwrap_or_default(),
        body: String::new(),
    }
}

/// RFC 7636 S256: base64url without padding over SHA-256 of the verifier.
pub fn pkce_s256_challenge(verifier: &str) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeSet;

    use serde_json::Value;

    use super::*;
    use crate::{
        FakeCredential, SyntheticIntervals as S, UpstreamRequest, WireFields, API_PREFIX,
        APPROVE_PATH, AUTHORIZE_PATH, OAUTH_TOKEN_PATH,
    };

    fn request(method: &str, route: &str) -> UpstreamRequest {
        upstream_request(method, route, Some(&S::api_key_credential()))
    }

    fn body_request(method: &str, route: &str, body: &str) -> UpstreamRequest {
        request(method, route).with_body(body)
    }

    fn value(response: &UpstreamResponse) -> Value {
        serde_json::from_str(&response.body).unwrap()
    }

    #[test]
    fn folder_update_preserves_other_fields_and_only_targets_the_owner() {
        let upstream = FakeIntervalsUpstream::new();
        let original = upstream.state().folders[S::COACH][&S::PLAN_FOLDER].clone();
        let description =
            "My notes\n<!-- runningcoach:v1\n{\"example\":\"é\"}\n/runningcoach -->\nMore notes";
        let body = json!({"description": description}).to_string();
        let response = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/folders/{}", S::COACH, S::PLAN_FOLDER),
                &body,
            ))
            .unwrap();
        assert_eq!(200, response.status);
        let stored = upstream.state().folders[S::COACH][&S::PLAN_FOLDER].clone();
        assert_eq!(description, stored.description.as_deref().unwrap());
        assert_eq!(original.id, stored.id);
        assert_eq!(stored, serde_json::from_value(value(&response)).unwrap());
        assert_eq!(
            404,
            upstream
                .handle(body_request(
                    "PUT",
                    &format!("/athlete/{}/folders/{}", S::RUNNER, S::PLAN_FOLDER),
                    &body,
                ))
                .unwrap()
                .status
        );
    }

    #[test]
    fn full_folder_document_round_trips_additional_fields() {
        let upstream = FakeIntervalsUpstream::new();
        let extras = serde_json::from_str::<Map<String, Value>>(
            r#"{"visibility":"PRIVATE","children":[{"id":321}],"starting_ctl":42.0}"#,
        )
        .unwrap();
        upstream.edit(|state| {
            state
                .folder_extra_fields
                .entry(S::COACH.to_string())
                .or_default()
                .insert(S::PLAN_FOLDER, extras);
        });
        let listed = upstream
            .handle(request("GET", &format!("/athlete/{}/folders", S::COACH)))
            .unwrap();
        let original = value(&listed)
            .as_array()
            .unwrap()
            .iter()
            .find(|folder| folder["id"] == S::PLAN_FOLDER)
            .unwrap()
            .clone();
        let mut document = original.as_object().unwrap().clone();
        document.insert("description".into(), Value::String("New notes".into()));
        let updated = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/folders/{}", S::COACH, S::PLAN_FOLDER),
                &Value::Object(document.clone()).to_string(),
            ))
            .unwrap();
        assert_eq!(200, updated.status);
        assert_eq!(Value::Object(document.clone()), value(&updated));
        let read = upstream
            .handle(request("GET", &format!("/athlete/{}/folders", S::COACH)))
            .unwrap();
        let folder = value(&read)
            .as_array()
            .unwrap()
            .iter()
            .find(|folder| folder["id"] == S::PLAN_FOLDER)
            .unwrap()
            .clone();
        assert_eq!(Value::Object(document), folder);
        assert!(upstream.unknown_write_fields().is_empty());
    }

    #[test]
    fn folder_creation_preserves_description_exactly() {
        let upstream = FakeIntervalsUpstream::new();
        let description =
            "My notes\n<!-- runningcoach:v1\n{\"example\":\"é\"}\n/runningcoach -->\nMore notes";
        let create = json!({
            "type": "PLAN",
            "name": "Description test",
            "start_date_local": "2027-01-04",
            "description": description,
            "starting_ctl": 52,
            "starting_atl": 47
        });
        let response = upstream
            .handle(body_request(
                "POST",
                &format!("/athlete/{}/folders", S::COACH),
                &create.to_string(),
            ))
            .unwrap();
        assert_eq!(200, response.status);
        let created = value(&response);
        assert_eq!(52, created["starting_ctl"]);
        assert_eq!(47, created["starting_atl"]);
        let listed = upstream
            .handle(request("GET", &format!("/athlete/{}/folders", S::COACH)))
            .unwrap();
        let folder = value(&listed)
            .as_array()
            .unwrap()
            .iter()
            .find(|folder| folder["id"] == created["id"])
            .unwrap()
            .clone();
        assert_eq!(description, folder["description"]);
    }

    #[test]
    fn access_follows_credentials_coaching_and_coach_app_permission() {
        let upstream = FakeIntervalsUpstream::new();
        let anonymous = UpstreamRequest::new("GET", &format!("/athlete/{}", S::COACH));
        assert_eq!(401, upstream.handle(anonymous).unwrap().status);
        assert_eq!(
            401,
            upstream
                .handle(
                    UpstreamRequest::new("GET", &format!("/athlete/{}", S::COACH)).with_credential(
                        &FakeCredential::new("wrong", S::COACH, std::iter::empty::<&str>(), false,)
                    )
                )
                .unwrap()
                .status
        );
        assert_eq!(
            200,
            upstream
                .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
                .unwrap()
                .status
        );
        assert_eq!(
            403,
            upstream
                .handle(request("GET", &format!("/athlete/{}", S::STRANGER)))
                .unwrap()
                .status
        );
        assert_eq!(
            200,
            upstream
                .handle(request("GET", &format!("/athlete/{}", S::BLOCKING_RUNNER)))
                .unwrap()
                .status
        );
        assert_eq!(
            403,
            upstream
                .handle(
                    UpstreamRequest::new("GET", &format!("/athlete/{}", S::BLOCKING_RUNNER))
                        .with_credential(&S::oauth_credential())
                )
                .unwrap()
                .status
        );
        assert_eq!(6, upstream.requests().len());
        assert!(upstream.writes().is_empty());
    }

    #[test]
    fn profile_echoes_a_synthetic_key_that_decodes_away() {
        let response = FakeIntervalsUpstream::new()
            .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
            .unwrap();
        assert!(response.body.contains(SYNTHETIC_ECHOED_KEY));
        let profile = value(&response);
        assert_eq!("Synthetic Runner", profile["name"]);
        assert_eq!(4.0, profile["sportSettings"][0]["threshold_pace"]);
    }

    #[test]
    fn event_put_changes_only_sent_fields_and_null_clears() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.edit(|state| {
            state.edit_event(S::RUNNER, S::HOLIDAY_EVENT, |event| {
                let mut event = event.clone();
                event.max_training_time = Some(1800);
                event
            });
        });
        let response = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT),
                r#"{"name":"Renamed","max_training_time":null,"training_availability":"LIMITED"}"#,
            ))
            .unwrap();
        assert_eq!(200, response.status);
        let stored = upstream
            .state()
            .event(S::RUNNER, S::HOLIDAY_EVENT)
            .unwrap()
            .clone();
        assert_eq!(None, stored.max_training_time);
        assert_eq!("Renamed", stored.name.as_deref().unwrap());
        assert_eq!("LIMITED", stored.training_availability.as_deref().unwrap());
        assert_eq!(
            "2026-12-27T00:00:00",
            stored.end_date_local.as_deref().unwrap()
        );
        assert_eq!(serde_json::to_value(&stored).unwrap(), value(&response));
        assert_eq!(
            404,
            upstream
                .handle(body_request(
                    "PUT",
                    &format!("/athlete/{}/events/1", S::RUNNER),
                    "{}"
                ))
                .unwrap()
                .status
        );
    }

    #[test]
    fn events_overlapping_the_range_include_multi_day_spans() {
        let upstream = FakeIntervalsUpstream::new();
        let response = upstream
            .handle(
                request("GET", &format!("/athlete/{}/events", S::RUNNER))
                    .with_query("oldest", "2026-12-26")
                    .with_query("newest", "2026-12-26"),
            )
            .unwrap();
        assert_eq!(
            S::HOLIDAY_EVENT,
            value(&response).as_array().unwrap()[0]["id"]
        );
        assert_eq!(
            400,
            upstream
                .handle(request("GET", &format!("/athlete/{}/events", S::RUNNER)))
                .unwrap()
                .status
        );
    }

    #[test]
    fn applying_a_plan_materializes_linked_workout_events() {
        let upstream = FakeIntervalsUpstream::new();
        let response = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/training-plan", S::RUNNER),
                r#"{"training_plan_id":3002,"training_plan_start_date":"2027-01-04"}"#,
            ))
            .unwrap();
        let plan = value(&response);
        assert_eq!(S::OTHER_FOLDER, plan["training_plan_id"]);
        assert_eq!("America/Chicago", plan["timezone"]);
        let added = upstream
            .state()
            .events_of(S::RUNNER)
            .into_iter()
            .filter(|event| event.plan_folder_id == Some(S::OTHER_FOLDER))
            .collect::<Vec<_>>();
        assert_eq!(1, added.len());
        assert_eq!("2027-01-04T00:00:00", added[0].start_date_local);
        assert_eq!(Some(5_101), added[0].plan_workout_id);
    }

    #[test]
    fn scripts_skip_then_apply_and_compose() {
        let upstream = FakeIntervalsUpstream::new();
        let rule = upstream.script(
            Some("GET"),
            &format!("/athlete/{}", S::RUNNER),
            1,
            2,
            Faults::rate_limited_after(7),
        );
        let statuses = (0..4)
            .map(|_| {
                upstream
                    .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
                    .unwrap()
            })
            .collect::<Vec<_>>();
        assert_eq!(
            vec![200, 429, 429, 200],
            statuses.iter().map(|r| r.status).collect::<Vec<_>>()
        );
        assert_eq!("7", statuses[1].headers["Retry-After"]);
        assert_eq!(4, rule.matched());
        assert_eq!(2, rule.applied());
        assert_eq!(vec![1, 2], rule.applied_to());
    }

    #[test]
    fn answered_requests_do_not_reach_later_scripts() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("GET"), ".*", 0, 2, Faults::rate_limited());
        let later = upstream.script(Some("GET"), ".*", 0, 1, Faults::server_error());
        let statuses = (0..4)
            .map(|_| {
                upstream
                    .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
                    .unwrap()
                    .status
            })
            .collect::<Vec<_>>();
        assert_eq!(vec![429, 429, 503, 200], statuses);
        assert_eq!(2, later.matched());
    }

    #[test]
    fn land_then_fail_commits_but_reports_failure() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("DELETE"), ".*", 0, 1, Faults::land_then_fail_with(502));
        let route = format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT);
        assert_eq!(
            502,
            upstream.handle(request("DELETE", &route)).unwrap().status
        );
        assert!(upstream
            .state()
            .event(S::RUNNER, S::HOLIDAY_EVENT)
            .is_none());
        assert_eq!(
            404,
            upstream.handle(request("DELETE", &route)).unwrap().status
        );
        assert_eq!(
            vec![Some(502), Some(404)],
            upstream
                .exchanges()
                .iter()
                .map(|e| e.status)
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn transport_failures_are_recorded_and_change_nothing() {
        let upstream = FakeIntervalsUpstream::new();
        let before = upstream.state();
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::transport_failure());
        let failure = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT),
                r#"{"name":"x"}"#,
            ))
            .unwrap_err();
        assert_eq!(before, upstream.state());
        assert_eq!("synthetic connection reset", failure.to_string());
        assert_eq!(
            Some("synthetic connection reset"),
            upstream.exchanges()[0].failure.as_deref()
        );
    }

    #[test]
    fn dropped_writes_and_external_edits_make_read_back_differ() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::drop_write());
        let route = format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT);
        upstream
            .handle(body_request("PUT", &route, r#"{"name":"Mine"}"#))
            .unwrap();
        assert_eq!(
            "Synthetic holiday",
            upstream
                .state()
                .event(S::RUNNER, S::HOLIDAY_EVENT)
                .unwrap()
                .name
                .as_deref()
                .unwrap()
        );

        upstream.script(
            Some("PUT"),
            ".*",
            0,
            1,
            Faults::external_edit_after(|state| {
                state.edit_event(S::RUNNER, S::HOLIDAY_EVENT, |event| {
                    let mut event = event.clone();
                    event.name = Some("Theirs".into());
                    event
                })
            }),
        );
        let response = upstream
            .handle(body_request("PUT", &route, r#"{"name":"Mine"}"#))
            .unwrap();
        assert_eq!("Mine", value(&response)["name"]);
        assert_eq!(
            "Theirs",
            upstream
                .state()
                .event(S::RUNNER, S::HOLIDAY_EVENT)
                .unwrap()
                .name
                .as_deref()
                .unwrap()
        );
    }

    #[test]
    fn hanging_requests_need_a_timeout_and_are_recorded_as_cancelled() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(None, ".*", 0, 1, Faults::hang());
        assert_eq!(
            "cancelled",
            upstream
                .handle_with_timeout(
                    request("GET", &format!("/athlete/{}", S::RUNNER)),
                    Duration::from_millis(20)
                )
                .unwrap_err()
                .to_string()
        );
        assert_eq!(
            Some("cancelled"),
            upstream.exchanges()[0].failure.as_deref()
        );
    }

    #[test]
    fn overlapping_writes_conflict_by_athlete_or_credential_owner() {
        let upstream = FakeIntervalsUpstream::new();
        let private = FakeCredential::new(
            "synthetic-private-runner-key",
            S::BLOCKING_RUNNER,
            std::iter::empty::<&str>(),
            false,
        );
        upstream.edit(|state| state.credentials.push(private.clone()));
        let pause = PauseGate::new();
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::pause(pause.clone()));
        let first_upstream = upstream.clone();
        let first = thread::spawn(move || {
            first_upstream.handle(body_request(
                "PUT",
                &format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT),
                "{}",
            ))
        });
        assert!(pause.wait_until_entered());
        upstream
            .handle(
                body_request(
                    "PUT",
                    &format!("/athlete/{}/sport-settings/503", S::BLOCKING_RUNNER),
                    "{}",
                )
                .with_credential(&private),
            )
            .unwrap();
        assert!(upstream.overlapping_writes().is_empty());
        upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/workouts/5001", S::COACH),
                "{}",
            ))
            .unwrap();
        let runner_key = FakeCredential::new(
            "synthetic-runner-key",
            S::RUNNER,
            std::iter::empty::<&str>(),
            false,
        );
        upstream.edit(|state| state.credentials.push(runner_key.clone()));
        upstream
            .handle(
                UpstreamRequest::new(
                    "DELETE",
                    &format!("/athlete/{}/events/{}", S::RUNNER, S::NOTE_EVENT),
                )
                .with_credential(&runner_key),
            )
            .unwrap();
        pause.release();
        first.join().unwrap().unwrap();
        assert_eq!(vec![(0, 2), (0, 3)], upstream.overlapping_writes());
    }

    #[test]
    fn landed_writes_are_tracked_separately_from_what_the_caller_saw() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("DELETE"), ".*", 0, 1, Faults::land_then_disconnect());
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::server_error());
        assert!(upstream
            .handle(request(
                "DELETE",
                &format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT)
            ))
            .is_err());
        let route = format!("/athlete/{}/events/{}", S::RUNNER, S::NOTE_EVENT);
        upstream.handle(body_request("PUT", &route, "{}")).unwrap();
        upstream.handle(body_request("PUT", &route, "{}")).unwrap();
        assert_eq!(
            vec![0, 2],
            upstream
                .landed_writes()
                .iter()
                .map(|e| e.sequence)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![None, Some(503), Some(200)],
            upstream
                .exchanges()
                .iter()
                .map(|e| e.status)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![Some(200), None, Some(200)],
            upstream
                .exchanges()
                .iter()
                .map(|e| e.served_status)
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn drop_write_undoes_only_its_own_request() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::drop_write());
        upstream.script(
            Some("PUT"),
            ".*",
            0,
            1,
            Faults::external_edit_after(|state| {
                state
                    .events
                    .entry(S::RUNNER.to_string())
                    .or_default()
                    .remove(&S::NOTE_EVENT);
            }),
        );
        let response = upstream
            .handle(body_request(
                "PUT",
                &format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT),
                r#"{"name":"Mine"}"#,
            ))
            .unwrap();
        assert_eq!("Mine", value(&response)["name"]);
        assert_eq!(
            "Synthetic holiday",
            upstream
                .state()
                .event(S::RUNNER, S::HOLIDAY_EVENT)
                .unwrap()
                .name
                .as_deref()
                .unwrap()
        );
        assert!(upstream.state().event(S::RUNNER, S::NOTE_EVENT).is_none());
        assert!(upstream.landed_writes().is_empty());
    }

    #[test]
    fn unreadable_bodies_land_only_when_asked() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(Some("PUT"), ".*", 0, 1, Faults::unreadable_body_with(true));
        upstream.script(Some("PUT"), ".*", 1, 1, Faults::unreadable_body_with(false));
        let route = format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT);
        let landed = upstream
            .handle(body_request("PUT", &route, r#"{"name":"Landed"}"#))
            .unwrap();
        let not_landed = upstream
            .handle(body_request("PUT", &route, r#"{"name":"Lost"}"#))
            .unwrap();
        assert_eq!((200, 200), (landed.status, not_landed.status));
        assert!(serde_json::from_str::<Value>(&landed.body).is_err());
        assert_eq!(
            "Landed",
            upstream
                .state()
                .event(S::RUNNER, S::HOLIDAY_EVENT)
                .unwrap()
                .name
                .as_deref()
                .unwrap()
        );
        assert_eq!(
            vec![0],
            upstream
                .landed_writes()
                .iter()
                .map(|e| e.sequence)
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn rewrite_json_changes_the_response_but_not_stored_state() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(
            Some("GET"),
            ".*",
            0,
            1,
            Faults::rewrite_json(|mut value| {
                value["name"] = Value::String("Rewritten".into());
                value
            }),
        );
        let response = upstream
            .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
            .unwrap();
        assert_eq!("Rewritten", value(&response)["name"]);
        assert_eq!(
            "Synthetic Runner",
            upstream.state().athletes[S::RUNNER]
                .name
                .as_deref()
                .unwrap()
        );
    }

    #[test]
    fn external_edit_before_is_visible_to_the_handled_request() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(
            Some("GET"),
            ".*",
            0,
            1,
            Faults::external_edit_before(|state| {
                state
                    .events
                    .entry(S::RUNNER.to_string())
                    .or_default()
                    .remove(&S::HOLIDAY_EVENT);
            }),
        );
        let response = upstream
            .handle(
                request("GET", &format!("/athlete/{}/events", S::RUNNER))
                    .with_query("oldest", "2026-11-30")
                    .with_query("newest", "2026-12-31"),
            )
            .unwrap();
        assert!(!value(&response)
            .as_array()
            .unwrap()
            .iter()
            .any(|event| event["id"] == S::HOLIDAY_EVENT));
    }

    #[test]
    fn delay_advances_wall_time_before_serving() {
        let upstream = FakeIntervalsUpstream::new();
        upstream.script(None, ".*", 0, 1, Faults::delay(Duration::from_millis(15)));
        let started = Instant::now();
        assert_eq!(
            200,
            upstream
                .handle(request("GET", &format!("/athlete/{}", S::RUNNER)))
                .unwrap()
                .status
        );
        assert!(started.elapsed() >= Duration::from_millis(15));
    }

    #[test]
    fn unknown_write_fields_are_recorded() {
        let upstream = FakeIntervalsUpstream::new();
        let route = format!("/athlete/{}/events/{}", S::RUNNER, S::HOLIDAY_EVENT);
        upstream
            .handle(body_request(
                "PUT",
                &route,
                r#"{"name":"x","startDateLocal":"2027-01-01"}"#,
            ))
            .unwrap();
        upstream
            .handle(body_request(
                "PUT",
                &route,
                r#"{"start_date_local":"2027-01-01T00:00:00"}"#,
            ))
            .unwrap();
        assert_eq!(
            BTreeMap::from([(0, vec!["startDateLocal".to_string()])]),
            upstream.unknown_write_fields()
        );
    }

    #[test]
    fn responses_use_only_literal_wire_field_names() {
        let upstream = FakeIntervalsUpstream::new();
        let mut event = upstream
            .state()
            .event(S::RUNNER, S::HOLIDAY_EVENT)
            .unwrap()
            .clone();
        event.id = 1;
        event.category = "SICK".into();
        event.start_date_local = "2027-01-01T00:00:00".into();
        event.name = Some("n".into());
        event.plan_folder_id = Some(1);
        event.plan_workout_id = Some(2);
        event.end_date_local = Some("2027-01-02T00:00:00".into());
        event.description = Some("d".into());
        event.training_availability = Some("LIMITED".into());
        event.max_training_time = Some(60);
        event.can_train_sports = Some(vec!["Run".into()]);
        event.kind = Some("Run".into());
        event.distance = Some(1.0);
        event.distance_target = Some(2.0);
        event.external_id = Some("synthetic-identity".into());
        upstream.edit(|state| {
            state
                .events
                .entry(S::RUNNER.to_string())
                .or_default()
                .insert(1, event);
        });

        let keys = |route: &str, query: &[(&str, &str)]| {
            let mut request = request("GET", route);
            for (name, value) in query {
                request = request.with_query(name, *value);
            }
            let body = upstream.handle(request).unwrap().body;
            let element: Value = serde_json::from_str(&body).unwrap();
            let objects = match element {
                Value::Array(values) => values,
                value => vec![value],
            };
            objects
                .into_iter()
                .flat_map(|object| {
                    object
                        .as_object()
                        .unwrap()
                        .keys()
                        .cloned()
                        .collect::<Vec<_>>()
                })
                .collect::<BTreeSet<_>>()
        };
        assert_eq!(
            WireFields::EVENT_RESPONSE
                .iter()
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(
                &format!("/athlete/{}/events", S::RUNNER),
                &[("oldest", "2027-01-01"), ("newest", "2027-01-01")]
            )
        );
        let workout = keys(&format!("/athlete/{}/workouts", S::COACH), &[]);
        assert!(WireFields::WORKOUT_RESPONSE
            .iter()
            .filter(|field| field != &&"workout_doc")
            .all(|field| workout.contains(*field)));
        assert_eq!(
            WireFields::FOLDER_RESPONSE
                .iter()
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(&format!("/athlete/{}/folders", S::COACH), &[])
        );
        assert_eq!(
            WireFields::TRAINING_PLAN_RESPONSE
                .iter()
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(&format!("/athlete/{}/training-plan", S::RUNNER), &[])
        );
        assert_eq!(
            WireFields::ACTIVITY_RESPONSE
                .iter()
                .filter(|field| field != &&"paired_event_id")
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(
                &format!("/athlete/{}/activities", S::RUNNER),
                &[("oldest", "2026-11-01")]
            )
        );
        assert_eq!(
            WireFields::SPORT_SETTINGS_RESPONSE
                .iter()
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(&format!("/athlete/{}/sport-settings", S::RUNNER), &[])
        );
        assert_eq!(
            WireFields::ATHLETE_RESPONSE
                .iter()
                .map(|s| s.to_string())
                .collect::<BTreeSet<_>>(),
            keys(&format!("/athlete/{}", S::RUNNER), &[])
        );
    }

    #[test]
    fn workouts_filter_by_folder_unless_the_leak_quirk_is_on() {
        let ids = |upstream: FakeIntervalsUpstream| {
            let response = upstream
                .handle(
                    request("GET", &format!("/athlete/{}/workouts", S::COACH))
                        .with_query("folderId", S::OTHER_FOLDER.to_string()),
                )
                .unwrap();
            value(&response)
                .as_array()
                .unwrap()
                .iter()
                .map(|workout| workout["id"].as_i64().unwrap())
                .collect::<Vec<_>>()
        };
        assert_eq!(vec![5_101], ids(FakeIntervalsUpstream::new()));
        assert_eq!(
            6,
            ids(SyntheticIntervals::upstream(
                UpstreamOptions::default().leaking_other_folder_workouts()
            ))
            .len()
        );
    }

    #[test]
    fn oauth_codes_exchange_once_and_reject_wrong_verifiers() {
        let upstream = FakeIntervalsUpstream::new();
        let credential = FakeCredential::new(
            "synthetic-new-token",
            S::RUNNER,
            std::iter::empty::<&str>(),
            false,
        );
        upstream.add_oauth_grant(FakeOAuthGrant::from_verifier(
            "client",
            "code-1",
            "verifier-1",
            credential.clone(),
        ));
        let exchange = |verifier: &str| {
            UpstreamRequest::new("POST", OAUTH_TOKEN_PATH).with_body(format!(
                "client_id=client&code=code-1&code_verifier={verifier}"
            ))
        };
        let token = upstream.handle(exchange("verifier-1")).unwrap();
        assert_eq!(S::RUNNER, value(&token)["athlete"]["id"]);
        assert_eq!(400, upstream.handle(exchange("verifier-1")).unwrap().status);
        let mut bearer = credential;
        bearer.oauth = true;
        assert_eq!(
            200,
            upstream
                .handle(
                    UpstreamRequest::new("GET", &format!("/athlete/{}", S::RUNNER))
                        .with_credential(&bearer)
                )
                .unwrap()
                .status
        );
        assert_eq!(
            200,
            upstream
                .handle(UpstreamRequest::new("DELETE", DISCONNECT_PATH).with_credential(&bearer))
                .unwrap()
                .status
        );
        assert_eq!(
            401,
            upstream
                .handle(
                    UpstreamRequest::new("GET", &format!("/athlete/{}", S::RUNNER))
                        .with_credential(&bearer)
                )
                .unwrap()
                .status
        );
    }

    #[test]
    fn wellness_keeps_raw_records() {
        let response = FakeIntervalsUpstream::new()
            .handle(
                request("GET", &format!("/athlete/{}/wellness", S::RUNNER))
                    .with_query("oldest", "2026-11-30")
                    .with_query("newest", "2026-12-31"),
            )
            .unwrap();
        let records = value(&response).as_array().unwrap().clone();
        assert_eq!(8, records.len());
        assert_eq!("synthetic", records[0]["comments"]);
        assert!(!records.iter().any(|record| record["id"] == "2026-11-29"));
    }

    #[test]
    fn authorize_approve_redirects_with_code_and_state() {
        let upstream = FakeIntervalsUpstream::new();
        let verifier = "synthetic-verifier";
        let authorize = request("GET", AUTHORIZE_PATH)
            .with_query("client_id", "client")
            .with_query("redirect_uri", "http://127.0.0.1/callback")
            .with_query("state", "state+value")
            .with_query("code_challenge", pkce_s256_challenge(verifier))
            .with_query("code_challenge_method", "S256");
        let page = upstream.handle(authorize).unwrap();
        assert_eq!(200, page.status);
        let approval_id = page
            .body
            .split("value=\"")
            .nth(1)
            .unwrap()
            .split('"')
            .next()
            .unwrap();
        let approve = UpstreamRequest::new("POST", APPROVE_PATH)
            .with_body(format!("approval_id={approval_id}"));
        let redirect = upstream.handle(approve).unwrap();
        assert_eq!(302, redirect.status);
        assert_eq!(
            "http://127.0.0.1/callback?code=synthetic-code-1&state=state%2Bvalue",
            redirect.headers["Location"]
        );
        let token = upstream
            .handle(
                UpstreamRequest::new("POST", OAUTH_TOKEN_PATH).with_body(format!(
                    "client_id=client&code=synthetic-code-1&code_verifier={verifier}"
                )),
            )
            .unwrap();
        assert_eq!(200, token.status);
        let access_token = value(&token)["access_token"].as_str().unwrap().to_string();
        let bearer = FakeCredential::new(
            access_token,
            S::COACH,
            [S::RUNNER, S::BLOCKING_RUNNER],
            true,
        );
        assert_eq!(
            200,
            upstream
                .handle(UpstreamRequest::new("DELETE", DISCONNECT_PATH).with_credential(&bearer))
                .unwrap()
                .status
        );
        assert_eq!(3, upstream.landed_writes().len());
    }

    #[test]
    fn s256_codes_exchange_once_and_wrong_verifier_consumes_code() {
        let upstream = FakeIntervalsUpstream::new();
        let verifier = "correct";
        upstream.add_oauth_grant(FakeOAuthGrant::from_verifier(
            "client",
            "code",
            verifier,
            FakeCredential::new("token", S::COACH, [S::RUNNER], false),
        ));
        let exchange = |verifier: &str| {
            UpstreamRequest::new("POST", OAUTH_TOKEN_PATH).with_body(format!(
                "client_id=client&code=code&code_verifier={verifier}"
            ))
        };
        assert_eq!(400, upstream.handle(exchange("wrong")).unwrap().status);
        assert_eq!(400, upstream.handle(exchange(verifier)).unwrap().status);
        assert!(upstream.state().oauth_grants.is_empty());
    }

    #[test]
    fn activity_and_workout_option_parser_behavior_is_deterministic() {
        let options = UpstreamOptions::with_workout_doc(|description| {
            description.map(|description| json!({"parsed": description}))
        });
        let upstream = FakeIntervalsUpstream::with_options(options);
        let activity = upstream
            .handle(
                request("GET", &format!("/athlete/{}/activities", S::RUNNER))
                    .with_query("oldest", "2026-11-01")
                    .with_query("limit", "1"),
            )
            .unwrap();
        assert_eq!(1, value(&activity).as_array().unwrap().len());
        let workout = upstream
            .handle(body_request(
                "POST",
                &format!("/athlete/{}/workouts", S::COACH),
                r#"{"folder_id":3002,"type":"Run","day":1,"name":"x","description":"y"}"#,
            ))
            .unwrap();
        assert_eq!(json!({"parsed":"y"}), value(&workout)["workout_doc"]);
    }

    #[test]
    fn pkce_matches_rfc7636_vector() {
        assert_eq!(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkce_s256_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        );
    }

    #[test]
    fn all_normal_responses_are_loopback_compatible_json_or_html() {
        let response = FakeIntervalsUpstream::new()
            .handle(request(
                "GET",
                &format!("{API_PREFIX}/athlete/{}", S::RUNNER),
            ))
            .unwrap();
        assert_eq!("application/json", response.headers["Content-Type"]);
    }
}
