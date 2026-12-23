use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use chrono::NaiveDate;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::model::{
    form_decode, form_encode, parse_form, ApplyPlan, FakeCredential, FakeOAuthGrant,
    SyntheticIntervals, UpstreamExchange, UpstreamRequest, UpstreamResponse, UpstreamState,
    API_PREFIX, APPROVE_PATH, AUTHORIZE_PATH, DISCONNECT_PATH, OAUTH_TOKEN_PATH,
    SYNTHETIC_ECHOED_KEY,
};

#[derive(Clone, Debug)]
struct PendingAuthorization {
    client_id: String,
    redirect_uri: String,
    state: String,
    challenge: String,
}

#[derive(Debug)]
struct Inner {
    state: UpstreamState,
    exchanges: Vec<UpstreamExchange>,
    pending: BTreeMap<String, PendingAuthorization>,
    next_approval: usize,
    next_code: usize,
}

impl Inner {
    fn new(state: UpstreamState) -> Self {
        Self {
            state,
            exchanges: Vec::new(),
            pending: BTreeMap::new(),
            next_approval: 1,
            next_code: 1,
        }
    }
}

/// The single mutable synthetic intervals.icu state machine.
///
/// The HTTP wrapper and direct tests share this same state, so requests and state transitions are
/// observable without introducing a second fake.
#[derive(Clone, Debug)]
pub struct FakeIntervalsUpstream {
    inner: Arc<Mutex<Inner>>,
}

impl FakeIntervalsUpstream {
    pub fn new() -> Self {
        Self::from_state(SyntheticIntervals::state())
    }

    pub fn from_state(state: UpstreamState) -> Self {
        Self {
            inner: Arc::new(Mutex::new(Inner::new(state))),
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

    /// Adds a one-use grant without driving the authorize page. Useful for exchange-only tests;
    /// the authorize/approve path creates the same state shape.
    pub fn add_oauth_grant(&self, grant: FakeOAuthGrant) {
        self.edit(|state| state.oauth_grants.push(grant));
    }

    pub fn handle(&self, request: UpstreamRequest) -> UpstreamResponse {
        let unknown_fields = unknown_fields(&request);
        let (response, committed) = {
            let mut inner = self.lock();
            serve(&mut inner, &request)
        };
        let mut inner = self.lock();
        let sequence = inner.exchanges.len();
        inner.exchanges.push(UpstreamExchange {
            sequence,
            request,
            status: response.status,
            committed,
            unknown_fields,
        });
        response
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

fn serve(inner: &mut Inner, request: &UpstreamRequest) -> (UpstreamResponse, bool) {
    if request.method == "OPTIONS" {
        return (
            UpstreamResponse {
                status: 204,
                body: String::new(),
                headers: BTreeMap::new(),
            },
            false,
        );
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
        return (UpstreamResponse::error(404), false);
    }

    let Some(credential) = inner.state.credential(request.header("Authorization")) else {
        return (UpstreamResponse::error(401), false);
    };
    let segments: Vec<_> = request
        .path
        .strip_prefix(API_PREFIX)
        .unwrap_or("")
        .trim_start_matches('/')
        .split('/')
        .map(form_decode)
        .collect();
    if request.path == DISCONNECT_PATH {
        if request.method == "DELETE" {
            let before = inner.state.credentials.len();
            inner
                .state
                .credentials
                .retain(|stored| stored != &credential);
            return (
                UpstreamResponse::json(200, ""),
                inner.state.credentials.len() != before,
            );
        }
        return (UpstreamResponse::error(405), false);
    }
    if segments.len() < 2 || segments[0] != "athlete" {
        return (UpstreamResponse::error(404), false);
    }
    let athlete_id = &segments[1];
    if athlete_id != &credential.owner_id && !credential.coached.iter().any(|id| id == athlete_id) {
        return (UpstreamResponse::error(403), false);
    }
    let Some(athlete) = inner.state.athletes.get(athlete_id).cloned() else {
        return (UpstreamResponse::error(404), false);
    };
    if credential.oauth && athlete_id != &credential.owner_id && !athlete.allows_coach_apps {
        return (UpstreamResponse::error(403), false);
    }

    match (request.method.as_str(), segments.get(2).map(String::as_str)) {
        ("GET", None) => (profile(inner, &athlete), false),
        ("GET", Some("training-plan")) => (training_plan(inner, &athlete), false),
        ("PUT", Some("training-plan")) => apply_plan(inner, request, &credential, &athlete),
        ("GET", Some("sport-settings")) => (
            UpstreamResponse::json(
                200,
                serde_json::to_string(&sport_settings_json(
                    inner
                        .state
                        .sport_settings
                        .get(athlete_id)
                        .map(Vec::as_slice)
                        .unwrap_or(&[]),
                ))
                .expect("JSON values are serializable"),
            ),
            false,
        ),
        _ => (UpstreamResponse::error(404), false),
    }
}

fn authorize(inner: &mut Inner, request: &UpstreamRequest) -> (UpstreamResponse, bool) {
    if request.method != "GET" {
        return (UpstreamResponse::error(405), false);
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
        return (UpstreamResponse::error(400), false);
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
    (response, false)
}

fn approve(inner: &mut Inner, request: &UpstreamRequest) -> (UpstreamResponse, bool) {
    if request.method != "POST" {
        return (UpstreamResponse::error(405), false);
    }
    let form = parse_form(&request.body);
    let Some(approval_id) = form.get("approval_id") else {
        return (UpstreamResponse::error(400), false);
    };
    let Some(authorization) = inner.pending.remove(approval_id) else {
        return (UpstreamResponse::error(400), false);
    };
    let code = format!("synthetic-code-{}", inner.next_code);
    inner.next_code += 1;
    let credential = FakeCredential::new(
        SyntheticIntervals::EXCHANGED_OAUTH_TOKEN,
        SyntheticIntervals::COACH,
        [
            SyntheticIntervals::RUNNER,
            SyntheticIntervals::BLOCKING_RUNNER,
        ],
        false,
    );
    inner.state.oauth_grants.push(FakeOAuthGrant {
        client_id: authorization.client_id,
        code: code.clone(),
        challenge: authorization.challenge,
        credential,
        scope: "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"
            .to_string(),
    });
    let separator = if authorization.redirect_uri.contains('?') {
        '&'
    } else {
        '?'
    };
    let location = format!(
        "{}{separator}code={}&state={}",
        authorization.redirect_uri,
        form_encode(&code),
        form_encode(&authorization.state)
    );
    (UpstreamResponse::redirect(location), true)
}

fn exchange(inner: &mut Inner, request: &UpstreamRequest) -> (UpstreamResponse, bool) {
    if request.method != "POST" {
        return (UpstreamResponse::error(405), false);
    }
    let form = parse_form(&request.body);
    let grant_index = inner.state.oauth_grants.iter().position(|grant| {
        form.get("client_id") == Some(&grant.client_id) && form.get("code") == Some(&grant.code)
    });
    let Some(index) = grant_index else {
        return (
            UpstreamResponse::json(400, r#"{"error":"invalid_grant"}"#),
            false,
        );
    };
    // As in the Kotlin oracle, the grant disappears before verifier validation: a wrong
    // verifier consumes the code even though the response is 400.
    let grant = inner.state.oauth_grants.remove(index);
    let verified = form
        .get("code_verifier")
        .is_some_and(|verifier| pkce_s256_challenge(verifier) == grant.challenge);
    if !verified {
        return (
            UpstreamResponse::json(400, r#"{"error":"invalid_grant"}"#),
            true,
        );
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
    (UpstreamResponse::json(200, response.to_string()), true)
}

fn profile(inner: &Inner, athlete: &crate::FakeAthlete) -> UpstreamResponse {
    let response = json!({
        "id": athlete.id,
        "name": athlete.name,
        "sportSettings": sport_settings_json(inner.state.sport_settings.get(&athlete.id).map(Vec::as_slice).unwrap_or(&[])),
        "training_availability": athlete.training_availability.iter().map(|availability| json!({
            "day_of_week": availability.day_of_week,
            "training_availability": availability.training_availability
        })).collect::<Vec<_>>(),
        "icu_api_key": SYNTHETIC_ECHOED_KEY,
        "timezone": athlete.timezone
    });
    UpstreamResponse::json(200, response.to_string())
}

fn training_plan(inner: &Inner, athlete: &crate::FakeAthlete) -> UpstreamResponse {
    let applied = inner.state.training_plans.get(&athlete.id);
    let folder = applied
        .and_then(|plan| inner.state.folder(plan.folder_id))
        .map(folder_json);
    UpstreamResponse::json(
        200,
        json!({
            "athlete_id": athlete.id,
            "training_plan_id": applied.map(|plan| plan.folder_id),
            "training_plan_start_date": applied.map(|plan| plan.start_date.clone()),
            "timezone": athlete.timezone,
            "training_plan": folder
        })
        .to_string(),
    )
}

fn apply_plan(
    inner: &mut Inner,
    request: &UpstreamRequest,
    credential: &FakeCredential,
    athlete: &crate::FakeAthlete,
) -> (UpstreamResponse, bool) {
    let Ok(body) = serde_json::from_str::<Value>(&request.body) else {
        return (UpstreamResponse::error(400), false);
    };
    let Ok(apply) = serde_json::from_value::<ApplyPlan>(body) else {
        return (UpstreamResponse::error(422), false);
    };
    if NaiveDate::parse_from_str(&apply.training_plan_start_date, "%Y-%m-%d").is_err() {
        return (UpstreamResponse::error(422), false);
    }
    let Some(folder) = inner.state.folder(apply.training_plan_id) else {
        return (UpstreamResponse::error(404), false);
    };
    if folder.owner_id != credential.owner_id
        && !credential
            .coached
            .iter()
            .any(|athlete| athlete == &folder.owner_id)
    {
        return (UpstreamResponse::error(404), false);
    }
    inner.state.training_plans.insert(
        athlete.id.clone(),
        crate::AppliedPlan {
            folder_id: apply.training_plan_id,
            start_date: apply.training_plan_start_date,
        },
    );
    let response = training_plan(inner, athlete);
    (response, true)
}

fn sport_settings_json(settings: &[crate::SportSettings]) -> Vec<Value> {
    settings
        .iter()
        .map(|settings| {
            json!({
                "id": settings.id,
                "types": settings.types,
                "threshold_pace": settings.threshold_pace,
                "hr_zones": settings.hr_zones,
                "hr_zone_names": settings.hr_zone_names
            })
        })
        .collect()
}

fn folder_json(folder: &crate::Folder) -> Value {
    json!({
        "id": folder.id,
        "name": folder.name,
        "type": folder.kind,
        "start_date_local": folder.start_date_local,
        "athlete_id": folder.owner_id
    })
}

fn unknown_fields(request: &UpstreamRequest) -> Vec<String> {
    if !request.is_write() {
        return Vec::new();
    }
    if request.path == OAUTH_TOKEN_PATH {
        let allowed = ["client_id", "code", "code_verifier"];
        return parse_form(&request.body)
            .keys()
            .filter(|key| !allowed.contains(&key.as_str()))
            .cloned()
            .collect();
    }
    let allowed: &[&str] = if request.path.ends_with("/training-plan") {
        &["training_plan_id", "training_plan_start_date"]
    } else {
        return Vec::new();
    };
    let Ok(Value::Object(fields)) = serde_json::from_str(&request.body) else {
        return vec!["<body is not a JSON object>".to_string()];
    };
    fields
        .keys()
        .filter(|key| !allowed.contains(&key.as_str()))
        .cloned()
        .collect()
}

fn html_escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('"', "&quot;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

/// RFC 7636 S256: base64url without padding over SHA-256 of the verifier.
pub fn pkce_s256_challenge(verifier: &str) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request(method: &str, path: &str, credential: Option<&FakeCredential>) -> UpstreamRequest {
        let headers = credential
            .map(|credential| {
                BTreeMap::from([("Authorization".to_string(), credential.authorization())])
            })
            .unwrap_or_default();
        UpstreamRequest {
            method: method.to_string(),
            path: path.to_string(),
            query: BTreeMap::new(),
            headers,
            body: String::new(),
        }
    }

    fn authorize_request(verifier: &str, state: &str) -> UpstreamRequest {
        UpstreamRequest {
            method: "GET".to_string(),
            path: AUTHORIZE_PATH.to_string(),
            query: BTreeMap::from([
                ("client_id".to_string(), "synthetic-client".to_string()),
                (
                    "redirect_uri".to_string(),
                    "http://127.0.0.1/callback".to_string(),
                ),
                ("state".to_string(), state.to_string()),
                ("code_challenge".to_string(), pkce_s256_challenge(verifier)),
                ("code_challenge_method".to_string(), "S256".to_string()),
            ]),
            headers: BTreeMap::new(),
            body: String::new(),
        }
    }

    #[test]
    fn access_follows_credentials_coaching_and_oauth_permission() {
        let upstream = FakeIntervalsUpstream::new();
        let key = SyntheticIntervals::api_key_credential();
        let oauth = SyntheticIntervals::oauth_credential();

        assert_eq!(
            401,
            upstream
                .handle(request(
                    "GET",
                    &format!("{API_PREFIX}/athlete/{}", SyntheticIntervals::COACH),
                    None,
                ))
                .status
        );
        assert_eq!(
            200,
            upstream
                .handle(request(
                    "GET",
                    &format!("{API_PREFIX}/athlete/{}", SyntheticIntervals::RUNNER),
                    Some(&key),
                ))
                .status
        );
        assert_eq!(
            403,
            upstream
                .handle(request(
                    "GET",
                    &format!("{API_PREFIX}/athlete/{}", SyntheticIntervals::STRANGER),
                    Some(&key),
                ))
                .status
        );
        assert_eq!(
            403,
            upstream
                .handle(request(
                    "GET",
                    &format!(
                        "{API_PREFIX}/athlete/{}",
                        SyntheticIntervals::BLOCKING_RUNNER
                    ),
                    Some(&oauth),
                ))
                .status
        );
        assert!(upstream.writes().is_empty());
    }

    #[test]
    fn profile_and_training_plan_use_literal_wire_fields() {
        let upstream = FakeIntervalsUpstream::new();
        let key = SyntheticIntervals::api_key_credential();
        let profile = upstream.handle(request(
            "GET",
            &format!("{API_PREFIX}/athlete/{}", SyntheticIntervals::RUNNER),
            Some(&key),
        ));
        let profile: Value = serde_json::from_str(&profile.body).unwrap();
        assert!(BTreeMap::from([
            ("icu_api_key", SYNTHETIC_ECHOED_KEY),
            ("id", SyntheticIntervals::RUNNER),
            ("name", "Synthetic Runner"),
            ("timezone", "America/Chicago"),
        ])
        .into_iter()
        .all(|(key, value)| profile.get(key).and_then(Value::as_str) == Some(value)));
        assert_eq!(4.0, profile["sportSettings"][0]["threshold_pace"]);

        let plan = upstream.handle(request(
            "GET",
            &format!(
                "{API_PREFIX}/athlete/{}/training-plan",
                SyntheticIntervals::RUNNER
            ),
            Some(&key),
        ));
        let plan: Value = serde_json::from_str(&plan.body).unwrap();
        assert_eq!(SyntheticIntervals::PLAN_FOLDER, plan["training_plan_id"]);
        assert_eq!("2026-11-30", plan["training_plan_start_date"]);
        assert_eq!("Synthetic 10K plan", plan["training_plan"]["name"]);
    }

    #[test]
    fn applying_a_plan_updates_the_applied_plan() {
        let upstream = FakeIntervalsUpstream::new();
        let key = SyntheticIntervals::api_key_credential();
        let mut apply = request(
            "PUT",
            &format!(
                "{API_PREFIX}/athlete/{}/training-plan",
                SyntheticIntervals::RUNNER
            ),
            Some(&key),
        );
        apply.body = json!({
            "training_plan_id": SyntheticIntervals::OTHER_FOLDER,
            "training_plan_start_date": "2027-01-04"
        })
        .to_string();
        let response = upstream.handle(apply);
        assert_eq!(200, response.status);
        let plan: Value = serde_json::from_str(&response.body).unwrap();
        assert_eq!(SyntheticIntervals::OTHER_FOLDER, plan["training_plan_id"]);
        assert_eq!(
            1,
            upstream
                .landed_writes()
                .iter()
                .filter(|exchange| exchange.request.path.ends_with("/training-plan"))
                .count()
        );
    }

    #[test]
    fn authorize_approve_redirects_with_code_and_state() {
        let upstream = FakeIntervalsUpstream::new();
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        let page = upstream.handle(authorize_request(verifier, "state+value"));
        assert_eq!(200, page.status);
        let approval_id = page
            .body
            .split("value=\"")
            .nth(1)
            .unwrap()
            .split('"')
            .next()
            .unwrap();
        let response = upstream.handle(UpstreamRequest {
            method: "POST".to_string(),
            path: APPROVE_PATH.to_string(),
            query: BTreeMap::new(),
            headers: BTreeMap::new(),
            body: format!("approval_id={approval_id}"),
        });
        assert_eq!(302, response.status);
        assert_eq!(
            "http://127.0.0.1/callback?code=synthetic-code-1&state=state%2Bvalue",
            response.headers["Location"]
        );
    }

    #[test]
    fn s256_codes_exchange_once_and_wrong_verifier_consumes_code() {
        let upstream = FakeIntervalsUpstream::new();
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        upstream.add_oauth_grant(FakeOAuthGrant::from_verifier(
            "client",
            "code-1",
            verifier,
            FakeCredential::new(
                "synthetic-new-token",
                SyntheticIntervals::RUNNER,
                std::iter::empty::<&str>(),
                false,
            ),
        ));
        let exchange = |verifier: &str| UpstreamRequest {
            method: "POST".to_string(),
            path: OAUTH_TOKEN_PATH.to_string(),
            query: BTreeMap::new(),
            headers: BTreeMap::new(),
            body: format!("client_id=client&code=code-1&code_verifier={verifier}"),
        };
        assert_eq!(400, upstream.handle(exchange("wrong")).status);
        assert_eq!(400, upstream.handle(exchange(verifier)).status);
        assert!(upstream.state().oauth_grants.is_empty());
    }

    #[test]
    fn exchange_and_revoke_change_bearer_access() {
        let upstream = FakeIntervalsUpstream::new();
        let verifier = "verifier-1";
        let credential = FakeCredential::new(
            "synthetic-new-token",
            SyntheticIntervals::RUNNER,
            std::iter::empty::<&str>(),
            false,
        );
        upstream.add_oauth_grant(FakeOAuthGrant::from_verifier(
            "client", "code-1", verifier, credential,
        ));
        let token = upstream.handle(UpstreamRequest {
            method: "POST".to_string(),
            path: OAUTH_TOKEN_PATH.to_string(),
            query: BTreeMap::new(),
            headers: BTreeMap::new(),
            body: "client_id=client&code=code-1&code_verifier=verifier-1".to_string(),
        });
        assert_eq!(200, token.status);
        let token: Value = serde_json::from_str(&token.body).unwrap();
        assert_eq!(SyntheticIntervals::RUNNER, token["athlete"]["id"]);
        let bearer = FakeCredential::new(
            token["access_token"].as_str().unwrap(),
            SyntheticIntervals::RUNNER,
            std::iter::empty::<&str>(),
            true,
        );
        assert_eq!(
            200,
            upstream
                .handle(request("DELETE", DISCONNECT_PATH, Some(&bearer),))
                .status
        );
        assert_eq!(
            401,
            upstream
                .handle(request(
                    "GET",
                    &format!("{API_PREFIX}/athlete/{}", SyntheticIntervals::RUNNER),
                    Some(&bearer),
                ))
                .status
        );
    }

    #[test]
    fn pkce_matches_rfc7636_vector() {
        assert_eq!(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkce_s256_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        );
    }
}
