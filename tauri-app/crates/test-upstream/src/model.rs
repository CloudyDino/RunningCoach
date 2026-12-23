use std::collections::{BTreeMap, HashMap};

use base64::{engine::general_purpose::STANDARD, Engine as _};
use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

pub const API_PREFIX: &str = "/api/v1";
pub const AUTHORIZE_PATH: &str = "/oauth/authorize";
pub const APPROVE_PATH: &str = "/oauth/approve";
pub const OAUTH_TOKEN_PATH: &str = "/api/oauth/token";
pub const DISCONNECT_PATH: &str = "/api/v1/disconnect-app";
pub const OAUTH_CLIENT_ID: &str = "synthetic-client";
pub const SYNTHETIC_ECHOED_KEY: &str = "synthetic-echoed-key-do-not-log";
pub const TODAY: &str = "2026-12-07";
pub const PLAN_START: &str = "2026-11-30";
const SYNTHETIC_TIMEZONE: &str = "America/Chicago";
const OAUTH_SCOPE: &str = "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UpstreamRequest {
    pub method: String,
    pub path: String,
    pub query: BTreeMap<String, String>,
    pub headers: BTreeMap<String, String>,
    pub body: String,
}

impl UpstreamRequest {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn is_write(&self) -> bool {
        self.method != "GET"
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UpstreamResponse {
    pub status: u16,
    pub body: String,
    pub headers: BTreeMap<String, String>,
}

impl UpstreamResponse {
    pub fn json(status: u16, body: impl Into<String>) -> Self {
        Self {
            status,
            body: body.into(),
            headers: BTreeMap::from([("Content-Type".to_string(), "application/json".to_string())]),
        }
    }

    pub fn html(body: impl Into<String>) -> Self {
        Self {
            status: 200,
            body: body.into(),
            headers: BTreeMap::from([("Content-Type".to_string(), "text/html".to_string())]),
        }
    }

    pub fn redirect(location: String) -> Self {
        Self {
            status: 302,
            body: String::new(),
            headers: BTreeMap::from([
                ("Content-Type".to_string(), "text/plain".to_string()),
                ("Location".to_string(), location),
            ]),
        }
    }

    pub fn is_success(&self) -> bool {
        (200..300).contains(&self.status)
    }

    pub fn error(status: u16) -> Self {
        Self::json(
            status,
            format!(r#"{{"status":{status},"error":"synthetic {status}"}}"#),
        )
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UpstreamExchange {
    pub sequence: usize,
    pub request: UpstreamRequest,
    pub status: u16,
    pub committed: bool,
    pub unknown_fields: Vec<String>,
}

impl UpstreamExchange {
    pub fn landed(&self) -> bool {
        self.committed
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FakeCredential {
    pub secret: String,
    pub owner_id: String,
    pub coached: Vec<String>,
    pub oauth: bool,
}

impl FakeCredential {
    pub fn new(
        secret: impl Into<String>,
        owner_id: impl Into<String>,
        coached: impl IntoIterator<Item = impl Into<String>>,
        oauth: bool,
    ) -> Self {
        Self {
            secret: secret.into(),
            owner_id: owner_id.into(),
            coached: coached.into_iter().map(Into::into).collect(),
            oauth,
        }
    }

    pub fn authorization(&self) -> String {
        if self.oauth {
            format!("Bearer {}", self.secret)
        } else {
            format!(
                "Basic {}",
                STANDARD.encode(format!("API_KEY:{}", self.secret))
            )
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TrainingAvailability {
    pub day_of_week: i32,
    pub training_availability: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FakeAthlete {
    pub id: String,
    pub name: Option<String>,
    pub timezone: Option<String>,
    pub training_availability: Vec<TrainingAvailability>,
    pub allows_coach_apps: bool,
}

impl FakeAthlete {
    fn new(id: &str, name: &str) -> Self {
        Self {
            id: id.to_string(),
            name: Some(name.to_string()),
            timezone: Some(SYNTHETIC_TIMEZONE.to_string()),
            training_availability: Vec::new(),
            allows_coach_apps: true,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct SportSettings {
    pub id: i64,
    pub types: Vec<String>,
    pub threshold_pace: f64,
    pub hr_zones: Vec<i32>,
    pub hr_zone_names: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppliedPlan {
    pub folder_id: i64,
    pub start_date: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Folder {
    pub id: i64,
    pub owner_id: String,
    pub name: String,
    pub kind: String,
    pub start_date_local: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Workout {
    pub id: i64,
    pub folder_id: i64,
    pub day: i32,
    pub name: String,
    pub description: String,
    pub kind: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FakeOAuthGrant {
    pub client_id: String,
    pub code: String,
    pub challenge: String,
    pub credential: FakeCredential,
    pub scope: String,
}

impl FakeOAuthGrant {
    pub fn from_verifier(
        client_id: impl Into<String>,
        code: impl Into<String>,
        verifier: &str,
        credential: FakeCredential,
    ) -> Self {
        Self {
            client_id: client_id.into(),
            code: code.into(),
            challenge: crate::handler::pkce_s256_challenge(verifier),
            credential,
            scope: OAUTH_SCOPE.to_string(),
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct UpstreamState {
    pub athletes: BTreeMap<String, FakeAthlete>,
    pub credentials: Vec<FakeCredential>,
    pub sport_settings: BTreeMap<String, Vec<SportSettings>>,
    pub folders: BTreeMap<i64, Folder>,
    pub workouts: BTreeMap<i64, Workout>,
    pub training_plans: BTreeMap<String, AppliedPlan>,
    pub oauth_grants: Vec<FakeOAuthGrant>,
}

impl UpstreamState {
    pub fn credential(&self, authorization: Option<&str>) -> Option<FakeCredential> {
        authorization.and_then(|authorization| {
            self.credentials
                .iter()
                .find(|credential| credential.authorization() == authorization)
                .cloned()
        })
    }

    pub fn folder(&self, id: i64) -> Option<&Folder> {
        self.folders.get(&id)
    }

    pub fn workouts_in(&self, folder_id: i64) -> Vec<Workout> {
        self.workouts
            .values()
            .filter(|workout| workout.folder_id == folder_id)
            .cloned()
            .collect()
    }
}

pub struct SyntheticIntervals;

impl SyntheticIntervals {
    pub const COACH: &'static str = "i900001";
    pub const RUNNER: &'static str = "i900002";
    pub const BLOCKING_RUNNER: &'static str = "i900003";
    pub const STRANGER: &'static str = "i900004";
    pub const API_KEY: &'static str = "synthetic-api-key-not-real";
    pub const OAUTH_TOKEN: &'static str = "synthetic-oauth-token-not-real";
    pub const EXCHANGED_OAUTH_TOKEN: &'static str = "synthetic-exchanged-token-not-real";
    pub const PLAN_FOLDER: i64 = 3_001;
    pub const OTHER_FOLDER: i64 = 3_002;
    pub const RUN_SETTINGS: i64 = 501;

    pub fn state() -> UpstreamState {
        let coached = [Self::RUNNER, Self::BLOCKING_RUNNER];
        let mut state = UpstreamState::default();
        for athlete in [
            FakeAthlete::new(Self::COACH, "Synthetic Coach"),
            FakeAthlete {
                training_availability: vec![TrainingAvailability {
                    day_of_week: 3,
                    training_availability: "UNAVAILABLE".to_string(),
                }],
                ..FakeAthlete::new(Self::RUNNER, "Synthetic Runner")
            },
            FakeAthlete {
                allows_coach_apps: false,
                ..FakeAthlete::new(Self::BLOCKING_RUNNER, "Synthetic Private Runner")
            },
            FakeAthlete::new(Self::STRANGER, "Synthetic Stranger"),
        ] {
            state.athletes.insert(athlete.id.clone(), athlete);
        }
        state.credentials.push(FakeCredential::new(
            Self::API_KEY,
            Self::COACH,
            coached,
            false,
        ));
        state.credentials.push(FakeCredential::new(
            Self::OAUTH_TOKEN,
            Self::COACH,
            coached,
            true,
        ));
        for (index, athlete_id) in [Self::COACH, Self::RUNNER, Self::BLOCKING_RUNNER]
            .into_iter()
            .enumerate()
        {
            state.sport_settings.insert(
                athlete_id.to_string(),
                vec![SportSettings {
                    id: Self::RUN_SETTINGS + index as i64,
                    types: vec![
                        "Run".to_string(),
                        "VirtualRun".to_string(),
                        "TrailRun".to_string(),
                    ],
                    threshold_pace: 4.0,
                    hr_zones: vec![130, 145, 160, 172, 185],
                    hr_zone_names: ["Z1", "Z2", "Z3", "Z4", "Z5"].map(str::to_string).to_vec(),
                }],
            );
        }
        state.folders.insert(
            Self::PLAN_FOLDER,
            Folder {
                id: Self::PLAN_FOLDER,
                owner_id: Self::COACH.to_string(),
                name: "Synthetic 10K plan".to_string(),
                kind: "PLAN".to_string(),
                start_date_local: Some(format!("{PLAN_START}T00:00:00")),
            },
        );
        state.folders.insert(
            Self::OTHER_FOLDER,
            Folder {
                id: Self::OTHER_FOLDER,
                owner_id: Self::COACH.to_string(),
                name: "Synthetic library".to_string(),
                kind: "FOLDER".to_string(),
                start_date_local: None,
            },
        );
        let plan_workouts = [
            (0, "Easy 8 km", "- 8km Z2 Pace"),
            (
                2,
                "5 x 1 km",
                "Warmup\n- 2km Z2 Pace\n\nMain Set 5x\n- 1km Z4 Pace\n- 2m Z1 Pace\n\nCooldown\n- 2km Z2 Pace",
            ),
            (6, "Long run 16 km", "- 16km Z2 Pace"),
            (8, "Easy 8 km", "- 8km Z2 Pace"),
            (13, "Long run 18 km", "- 18km Z2 Pace"),
        ];
        for (index, (day, name, description)) in plan_workouts.into_iter().enumerate() {
            let workout = Workout {
                id: 5_001 + index as i64,
                folder_id: Self::PLAN_FOLDER,
                day,
                name: name.to_string(),
                description: description.to_string(),
                kind: "Run".to_string(),
            };
            state.workouts.insert(workout.id, workout);
        }
        let library_workout = Workout {
            id: 5_101,
            folder_id: Self::OTHER_FOLDER,
            day: 0,
            name: "Library strides".to_string(),
            description: "- 6x 20s Z5 Pace".to_string(),
            kind: "Run".to_string(),
        };
        state.workouts.insert(library_workout.id, library_workout);
        state.training_plans.insert(
            Self::RUNNER.to_string(),
            AppliedPlan {
                folder_id: Self::PLAN_FOLDER,
                start_date: PLAN_START.to_string(),
            },
        );
        state
    }

    pub fn today() -> NaiveDate {
        TODAY.parse().expect("synthetic date is valid")
    }

    pub fn api_key_credential() -> FakeCredential {
        FakeCredential::new(
            Self::API_KEY,
            Self::COACH,
            [Self::RUNNER, Self::BLOCKING_RUNNER],
            false,
        )
    }

    pub fn oauth_credential() -> FakeCredential {
        FakeCredential::new(
            Self::OAUTH_TOKEN,
            Self::COACH,
            [Self::RUNNER, Self::BLOCKING_RUNNER],
            true,
        )
    }
}

pub(crate) fn parse_form(body: &str) -> HashMap<String, String> {
    body.split('&')
        .filter(|part| !part.is_empty())
        .map(|part| {
            let (name, value) = part.split_once('=').unwrap_or((part, ""));
            (form_decode(name), form_decode(value))
        })
        .collect()
}

pub(crate) fn form_decode(value: &str) -> String {
    let bytes = value.as_bytes();
    let mut decoded = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'+' => {
                decoded.push(b' ');
                index += 1;
            }
            b'%' if index + 2 < bytes.len() => {
                let Ok(byte) = u8::from_str_radix(&value[index + 1..index + 3], 16) else {
                    decoded.extend_from_slice(&bytes[index..=index]);
                    index += 1;
                    continue;
                };
                decoded.push(byte);
                index += 3;
            }
            byte => {
                decoded.push(byte);
                index += 1;
            }
        }
    }
    String::from_utf8_lossy(&decoded).into_owned()
}

pub(crate) fn form_encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(byte as char);
            }
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

#[derive(Deserialize, Serialize)]
pub(crate) struct ApplyPlan {
    pub training_plan_id: i64,
    pub training_plan_start_date: String,
}
