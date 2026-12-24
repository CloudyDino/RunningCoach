use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;

use base64::{engine::general_purpose::STANDARD, Engine as _};
use chrono::{Duration, NaiveDate};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

pub const API_PREFIX: &str = "/api/v1";
pub const FAKE_ORIGIN: &str = "https://intervals.icu";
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
    pub fn new(method: &str, route: &str) -> Self {
        Self {
            method: method.to_string(),
            path: if route.starts_with("/api/") || route.starts_with("/oauth/") {
                route.to_string()
            } else {
                format!("{API_PREFIX}{route}")
            },
            query: BTreeMap::new(),
            headers: BTreeMap::new(),
            body: String::new(),
        }
    }

    pub fn with_query(mut self, name: &str, value: impl Into<String>) -> Self {
        self.query.insert(name.to_string(), value.into());
        self
    }

    pub fn with_body(mut self, body: impl Into<String>) -> Self {
        self.body = body.into();
        self
    }

    pub fn with_header(mut self, name: &str, value: impl Into<String>) -> Self {
        self.headers.insert(name.to_string(), value.into());
        self
    }

    pub fn with_credential(mut self, credential: &FakeCredential) -> Self {
        self.headers
            .insert("Authorization".to_string(), credential.authorization());
        self.headers
            .insert("Accept".to_string(), "application/json".to_string());
        if !self.body.is_empty() {
            self.headers
                .insert("Content-Type".to_string(), "application/json".to_string());
        }
        self
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn route(&self) -> &str {
        self.path.strip_prefix(API_PREFIX).unwrap_or(&self.path)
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
        Self::html_status(200, body)
    }

    pub fn html_status(status: u16, body: impl Into<String>) -> Self {
        Self {
            status,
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
    pub status: Option<u16>,
    pub response_body: Option<String>,
    pub failure: Option<String>,
    pub completed: bool,
    pub served_status: Option<u16>,
    pub committed: bool,
    pub unknown_fields: Vec<String>,
}

impl UpstreamExchange {
    pub fn landed(&self) -> bool {
        self.committed
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum UpstreamFailure {
    Transport(String),
    Cancelled,
}

impl UpstreamFailure {
    pub fn message(&self) -> String {
        match self {
            Self::Transport(message) => message.clone(),
            Self::Cancelled => "cancelled".to_string(),
        }
    }
}

impl std::fmt::Display for UpstreamFailure {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str(&self.message())
    }
}

impl std::error::Error for UpstreamFailure {}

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

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrainingAvailability {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub day_of_week: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub training_availability: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_training_time: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub can_train_sports: Option<Vec<String>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FakeAthlete {
    pub id: String,
    pub name: Option<String>,
    pub timezone: Option<String>,
    pub training_availability: Option<Vec<TrainingAvailability>>,
    pub allows_coach_apps: bool,
}

impl FakeAthlete {
    fn new(id: &str, name: &str) -> Self {
        Self {
            id: id.to_string(),
            name: Some(name.to_string()),
            timezone: Some(SYNTHETIC_TIMEZONE.to_string()),
            training_availability: None,
            allows_coach_apps: true,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SportSettings {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<i64>,
    #[serde(default)]
    pub types: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub threshold_pace: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hr_zones: Option<Vec<i32>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hr_zone_names: Option<Vec<String>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppliedPlan {
    pub folder_id: i64,
    pub start_date: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Folder {
    pub id: i64,
    pub name: String,
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub start_date_local: Option<String>,
    #[serde(rename = "athlete_id", skip_serializing_if = "Option::is_none")]
    pub athlete_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub starting_ctl: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub starting_atl: Option<i32>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Workout {
    pub id: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folder_id: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub day: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub workout_doc: Option<Value>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Activity {
    pub id: String,
    pub start_date_local: String,
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub distance: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub moving_time: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_time: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub race: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub paired_event_id: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub average_heartrate: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub icu_training_load: Option<f64>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Interval {
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_time: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub distance: Option<f64>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Event {
    pub id: i64,
    pub category: String,
    pub start_date_local: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub plan_folder_id: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub plan_workout_id: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end_date_local: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub training_availability: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_training_time: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub can_train_sports: Option<Vec<String>>,
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub distance: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub distance_target: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub external_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub workout_doc: Option<Value>,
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
    pub activities: BTreeMap<String, Vec<Activity>>,
    pub activity_intervals: BTreeMap<String, Vec<Interval>>,
    pub wellness: BTreeMap<String, Vec<Value>>,
    pub events: BTreeMap<String, BTreeMap<i64, Event>>,
    pub folders: BTreeMap<String, BTreeMap<i64, Folder>>,
    pub folder_extra_fields: BTreeMap<String, BTreeMap<i64, Map<String, Value>>>,
    pub workouts: BTreeMap<String, BTreeMap<i64, Workout>>,
    pub training_plans: BTreeMap<String, AppliedPlan>,
    pub oauth_grants: Vec<FakeOAuthGrant>,
    pub next_id: i64,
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
        self.folders.values().find_map(|folders| folders.get(&id))
    }

    pub fn folder_owner(&self, id: i64) -> Option<&str> {
        self.folders
            .iter()
            .find(|(_, folders)| folders.contains_key(&id))
            .map(|(owner, _)| owner.as_str())
    }

    pub fn workouts_in(&self, owner: &str, folder_id: i64) -> Vec<Workout> {
        self.workouts
            .get(owner)
            .into_iter()
            .flat_map(|workouts| workouts.values())
            .filter(|workout| workout.folder_id == Some(folder_id))
            .cloned()
            .collect()
    }

    pub fn events_of(&self, athlete_id: &str) -> Vec<Event> {
        let mut events: Vec<Event> = self
            .events
            .get(athlete_id)
            .map(|events| events.values().cloned().collect())
            .unwrap_or_default();
        events.sort_by(|left, right| {
            left.start_date_local
                .cmp(&right.start_date_local)
                .then(left.id.cmp(&right.id))
        });
        events
    }

    pub fn event(&self, athlete_id: &str, event_id: i64) -> Option<&Event> {
        self.events.get(athlete_id)?.get(&event_id)
    }

    pub fn edit_event(
        &mut self,
        athlete_id: &str,
        event_id: i64,
        change: impl FnOnce(&Event) -> Event,
    ) {
        let event = self
            .event(athlete_id, event_id)
            .expect("event to edit exists")
            .clone();
        self.events
            .entry(athlete_id.to_string())
            .or_default()
            .insert(event_id, change(&event));
    }

    pub fn edit_workout(
        &mut self,
        owner_id: &str,
        workout_id: i64,
        change: impl FnOnce(&Workout) -> Workout,
    ) {
        let workout = self
            .workouts
            .get(owner_id)
            .and_then(|workouts| workouts.get(&workout_id))
            .expect("workout to edit exists")
            .clone();
        self.workouts
            .entry(owner_id.to_string())
            .or_default()
            .insert(workout_id, change(&workout));
    }
}

pub type WorkoutDocParser = dyn Fn(Option<&str>) -> Option<Value> + Send + Sync + 'static;

#[derive(Clone)]
pub struct UpstreamOptions {
    pub leak_other_folder_workouts: bool,
    pub materialize_applied_plans: bool,
    workout_doc: Arc<WorkoutDocParser>,
}

impl std::fmt::Debug for UpstreamOptions {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("UpstreamOptions")
            .field(
                "leak_other_folder_workouts",
                &self.leak_other_folder_workouts,
            )
            .field("materialize_applied_plans", &self.materialize_applied_plans)
            .finish_non_exhaustive()
    }
}

impl Default for UpstreamOptions {
    fn default() -> Self {
        Self {
            leak_other_folder_workouts: false,
            materialize_applied_plans: true,
            workout_doc: Arc::new(|_| None),
        }
    }
}

impl UpstreamOptions {
    pub fn leaking_other_folder_workouts(mut self) -> Self {
        self.leak_other_folder_workouts = true;
        self
    }

    pub fn without_applied_plan_materialization(mut self) -> Self {
        self.materialize_applied_plans = false;
        self
    }

    pub fn with_workout_doc(
        parser: impl Fn(Option<&str>) -> Option<Value> + Send + Sync + 'static,
    ) -> Self {
        Self {
            workout_doc: Arc::new(parser),
            ..Self::default()
        }
    }

    pub(crate) fn parse_workout_doc(&self, description: Option<&str>) -> Option<Value> {
        (self.workout_doc)(description)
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
    pub const HOLIDAY_EVENT: i64 = 4_001;
    pub const NOTE_EVENT: i64 = 4_002;
    pub const LEGACY_ACTIVE_SPAN: i64 = 8_001;
    pub const LEGACY_RESOLVED_SPAN: i64 = 8_002;

    pub fn state() -> UpstreamState {
        let coached = [Self::RUNNER, Self::BLOCKING_RUNNER];
        let mut state = UpstreamState {
            next_id: 10_000,
            ..UpstreamState::default()
        };
        let coach = FakeAthlete::new(Self::COACH, "Synthetic Coach");
        let runner = FakeAthlete {
            timezone: Some("America/Chicago".to_string()),
            training_availability: Some(vec![TrainingAvailability {
                day_of_week: Some(3),
                training_availability: Some("UNAVAILABLE".to_string()),
                max_training_time: None,
                can_train_sports: None,
            }]),
            ..FakeAthlete::new(Self::RUNNER, "Synthetic Runner")
        };
        let blocking = FakeAthlete {
            allows_coach_apps: false,
            ..FakeAthlete::new(Self::BLOCKING_RUNNER, "Synthetic Private Runner")
        };
        for athlete in [
            coach,
            runner,
            blocking,
            FakeAthlete::new(Self::STRANGER, "Synthetic Stranger"),
        ] {
            state.athletes.insert(athlete.id.clone(), athlete);
        }
        state.credentials.push(Self::api_key_credential());
        state.credentials.push(Self::oauth_credential());

        for (index, athlete_id) in [Self::COACH, Self::RUNNER, Self::BLOCKING_RUNNER]
            .into_iter()
            .enumerate()
        {
            state.sport_settings.insert(
                athlete_id.to_string(),
                vec![SportSettings {
                    id: Some(Self::RUN_SETTINGS + index as i64),
                    types: vec![
                        "Run".to_string(),
                        "VirtualRun".to_string(),
                        "TrailRun".to_string(),
                    ],
                    threshold_pace: Some(4.0),
                    hr_zones: Some(vec![130, 145, 160, 172, 185]),
                    hr_zone_names: Some(
                        ["Z1", "Z2", "Z3", "Z4", "Z5"].map(str::to_string).to_vec(),
                    ),
                }],
            );
        }

        let today = Self::today();
        for days_ago in 1..=28 {
            if matches!(days_ago % 7, 3 | 5) {
                continue;
            }
            let race = days_ago == 15;
            let distance = if race {
                10_000.0
            } else if days_ago % 7 == 1 {
                16_000.0
            } else {
                8_000.0
            };
            let day = today - Duration::days(days_ago);
            state
                .activities
                .entry(Self::RUNNER.to_string())
                .or_default()
                .push(Activity {
                    id: format!("a{days_ago}"),
                    start_date_local: format!("{day}T07:00:00"),
                    kind: Some("Run".to_string()),
                    distance: Some(distance),
                    moving_time: Some((distance / if race { 4.2 } else { 3.2 }) as i32),
                    elapsed_time: Some((distance / if race { 4.1 } else { 3.1 }) as i32),
                    race: Some(race),
                    paired_event_id: None,
                    name: Some(
                        if race {
                            "Synthetic 10K"
                        } else {
                            "Synthetic run"
                        }
                        .to_string(),
                    ),
                    average_heartrate: Some(if race { 176.0 } else { 142.0 }),
                    icu_training_load: None,
                });
        }
        state.activity_intervals.insert(
            "a15".to_string(),
            vec![Interval {
                kind: Some("WORK".to_string()),
                elapsed_time: Some(2_380),
                distance: Some(10_000.0),
            }],
        );
        for days_ago in 0..=13 {
            let day = today - Duration::days(days_ago);
            state
                .wellness
                .entry(Self::RUNNER.to_string())
                .or_default()
                .push(serde_json::json!({
                    "id": day.to_string(),
                    "ctl": 52.0 - days_ago as f64 * 0.2,
                    "atl": 55.0 - days_ago as f64 * 0.1,
                    "restingHR": 48,
                    "hrv": 71.5,
                    "comments": "synthetic"
                }));
        }

        state
            .folders
            .entry(Self::COACH.to_string())
            .or_default()
            .insert(
                Self::PLAN_FOLDER,
                Folder {
                    id: Self::PLAN_FOLDER,
                    name: "Synthetic 10K plan".to_string(),
                    kind: Some("PLAN".to_string()),
                    start_date_local: Some(format!("{PLAN_START}T00:00:00")),
                    athlete_id: Some(Self::COACH.to_string()),
                    description: None,
                    starting_ctl: None,
                    starting_atl: None,
                },
            );
        state
            .folders
            .entry(Self::COACH.to_string())
            .or_default()
            .insert(
                Self::OTHER_FOLDER,
                Folder {
                    id: Self::OTHER_FOLDER,
                    name: "Synthetic library".to_string(),
                    kind: Some("FOLDER".to_string()),
                    start_date_local: None,
                    athlete_id: Some(Self::COACH.to_string()),
                    description: None,
                    starting_ctl: None,
                    starting_atl: None,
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
                folder_id: Some(Self::PLAN_FOLDER),
                day: Some(day),
                name: Some(name.to_string()),
                description: Some(description.to_string()),
                kind: Some("Run".to_string()),
                workout_doc: None,
            };
            state
                .workouts
                .entry(Self::COACH.to_string())
                .or_default()
                .insert(workout.id, workout);
        }
        let workout = Workout {
            id: 5_101,
            folder_id: Some(Self::OTHER_FOLDER),
            day: Some(0),
            name: Some("Library strides".to_string()),
            description: Some("- 6x 20s Z5 Pace".to_string()),
            kind: Some("Run".to_string()),
            workout_doc: None,
        };
        state
            .workouts
            .entry(Self::COACH.to_string())
            .or_default()
            .insert(workout.id, workout);

        state.training_plans.insert(
            Self::RUNNER.to_string(),
            AppliedPlan {
                folder_id: Self::PLAN_FOLDER,
                start_date: PLAN_START.to_string(),
            },
        );
        for (index, workout) in state
            .workouts_in(Self::COACH, Self::PLAN_FOLDER)
            .into_iter()
            .enumerate()
        {
            let day = NaiveDate::parse_from_str(PLAN_START, "%Y-%m-%d").unwrap()
                + Duration::days(i64::from(workout.day.unwrap_or(0)));
            state
                .events
                .entry(Self::RUNNER.to_string())
                .or_default()
                .insert(
                    6_001 + index as i64,
                    Event {
                        id: 6_001 + index as i64,
                        category: "WORKOUT".to_string(),
                        start_date_local: format!("{day}T00:00:00"),
                        name: workout.name,
                        plan_folder_id: Some(Self::PLAN_FOLDER),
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
        let events = state.events.entry(Self::RUNNER.to_string()).or_default();
        events.insert(
            Self::HOLIDAY_EVENT,
            Event {
                id: Self::HOLIDAY_EVENT,
                category: "HOLIDAY".to_string(),
                start_date_local: "2026-12-24T00:00:00".to_string(),
                name: Some("Synthetic holiday".to_string()),
                plan_folder_id: None,
                plan_workout_id: None,
                end_date_local: Some("2026-12-27T00:00:00".to_string()),
                description: None,
                training_availability: Some("UNAVAILABLE".to_string()),
                max_training_time: None,
                can_train_sports: None,
                kind: None,
                distance: None,
                distance_target: None,
                external_id: None,
                workout_doc: None,
            },
        );
        events.insert(
            Self::NOTE_EVENT,
            Event {
                id: Self::NOTE_EVENT,
                category: "NOTE".to_string(),
                start_date_local: "2026-12-10T00:00:00".to_string(),
                name: Some("Synthetic note".to_string()),
                plan_folder_id: None,
                plan_workout_id: None,
                end_date_local: None,
                description: None,
                training_availability: None,
                max_training_time: None,
                can_train_sports: None,
                kind: None,
                distance: None,
                distance_target: None,
                external_id: None,
                workout_doc: None,
            },
        );
        debug_assert_eq!(coached, [Self::RUNNER, Self::BLOCKING_RUNNER]);
        state
    }

    pub fn today() -> NaiveDate {
        TODAY.parse().expect("synthetic date is valid")
    }

    /// Shared slice-05 negative fixture. These old tags remain ordinary upstream spans.
    pub fn state_with_legacy_span_tags() -> UpstreamState {
        let mut state = Self::state();
        let events = state.events.entry(Self::RUNNER.to_string()).or_default();
        events.insert(
            Self::LEGACY_ACTIVE_SPAN,
            legacy_span_event(
                Self::LEGACY_ACTIVE_SPAN,
                "SICK",
                "runningcoach:injury:v1:active:legacy-a",
            ),
        );
        events.insert(
            Self::LEGACY_RESOLVED_SPAN,
            legacy_span_event(
                Self::LEGACY_RESOLVED_SPAN,
                "INJURED",
                "runningcoach:injury:v1:resolved:2026-12-04:legacy-b",
            ),
        );
        state
    }

    pub fn upstream(options: UpstreamOptions) -> crate::FakeIntervalsUpstream {
        crate::FakeIntervalsUpstream::from_state_with_options(Self::state(), options)
    }

    pub fn planned_events(upstream: &crate::FakeIntervalsUpstream, from: NaiveDate) -> Vec<Event> {
        upstream
            .state()
            .events_of(Self::RUNNER)
            .into_iter()
            .filter(|event| {
                event.plan_folder_id == Some(Self::PLAN_FOLDER)
                    && event
                        .start_date_local
                        .get(..10)
                        .and_then(|date| date.parse::<NaiveDate>().ok())
                        .is_some_and(|date| date >= from)
            })
            .collect()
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

fn legacy_span_event(id: i64, category: &str, external_id: &str) -> Event {
    Event {
        id,
        category: category.to_string(),
        start_date_local: "2026-12-01T00:00:00".to_string(),
        name: Some("Legacy ordinary span".to_string()),
        plan_folder_id: None,
        plan_workout_id: None,
        end_date_local: Some("2026-12-06T00:00:00".to_string()),
        description: Some("synthetic legacy".to_string()),
        training_availability: Some("UNAVAILABLE".to_string()),
        max_training_time: None,
        can_train_sports: None,
        kind: None,
        distance: None,
        distance_target: None,
        external_id: Some(external_id.to_string()),
        workout_doc: None,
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

pub(crate) fn percent_decode(path: &str) -> String {
    let bytes = path.as_bytes();
    let mut decoded = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'%' if index + 2 < bytes.len() => {
                if let Ok(byte) = u8::from_str_radix(&path[index + 1..index + 3], 16) {
                    decoded.push(byte);
                    index += 3;
                    continue;
                }
                decoded.push(bytes[index]);
                index += 1;
            }
            byte => {
                decoded.push(byte);
                index += 1;
            }
        }
    }
    String::from_utf8_lossy(&decoded).into_owned()
}

#[derive(Deserialize, Serialize)]
pub(crate) struct ApplyPlan {
    pub training_plan_id: i64,
    pub training_plan_start_date: String,
}

#[derive(Deserialize)]
pub(crate) struct FolderCreate {
    #[serde(rename = "type", default = "default_folder_type")]
    pub kind: String,
    pub name: String,
    pub start_date_local: String,
    #[serde(default)]
    #[allow(dead_code)]
    pub activity_types: Vec<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub workout_targets: Vec<String>,
    pub description: Option<String>,
    pub starting_ctl: Option<i32>,
    pub starting_atl: Option<i32>,
}

fn default_folder_type() -> String {
    "PLAN".to_string()
}

pub struct WireFields;

impl WireFields {
    pub const EVENT_WRITE: &'static [&'static str] = &[
        "category",
        "start_date_local",
        "end_date_local",
        "name",
        "description",
        "type",
        "training_availability",
        "max_training_time",
        "can_train_sports",
        "plan_folder_id",
        "plan_workout_id",
        "distance",
        "distance_target",
        "external_id",
    ];
    pub const FOLDER_WRITE: &'static [&'static str] = &[
        "type",
        "name",
        "description",
        "start_date_local",
        "activity_types",
        "workout_targets",
        "starting_ctl",
        "starting_atl",
    ];
    pub const FOLDER_DOCUMENT: &'static [&'static str] = &[
        "athlete_id",
        "id",
        "type",
        "name",
        "description",
        "children",
        "visibility",
        "start_date_local",
        "rollout_weeks",
        "auto_rollout_day",
        "read_only_workouts",
        "starting_ctl",
        "starting_atl",
        "activity_types",
        "num_workouts",
        "duration_weeks",
        "hours_per_week_min",
        "hours_per_week_max",
        "workout_targets",
        "blurb",
        "canEdit",
        "sharedWithCount",
        "shareToken",
        "owner",
    ];
    pub const WORKOUT_WRITE: &'static [&'static str] =
        &["folder_id", "type", "day", "name", "description"];
    pub const TRAINING_PLAN_WRITE: &'static [&'static str] =
        &["training_plan_id", "training_plan_start_date"];
    pub const SPORT_SETTINGS_WRITE: &'static [&'static str] =
        &["threshold_pace", "types", "hr_zones", "hr_zone_names"];
    pub const OAUTH_FORM: &'static [&'static str] = &["client_id", "code", "code_verifier"];
    pub const EVENT_RESPONSE: &'static [&'static str] = &[
        "category",
        "start_date_local",
        "end_date_local",
        "name",
        "description",
        "type",
        "training_availability",
        "max_training_time",
        "can_train_sports",
        "plan_folder_id",
        "plan_workout_id",
        "distance",
        "distance_target",
        "external_id",
        "id",
    ];
    pub const WORKOUT_RESPONSE: &'static [&'static str] = &[
        "folder_id",
        "type",
        "day",
        "name",
        "description",
        "id",
        "workout_doc",
    ];
    pub const FOLDER_RESPONSE: &'static [&'static str] =
        &["id", "name", "type", "start_date_local", "athlete_id"];
    pub const TRAINING_PLAN_RESPONSE: &'static [&'static str] = &[
        "athlete_id",
        "training_plan_id",
        "training_plan_start_date",
        "timezone",
        "training_plan",
    ];
    pub const ACTIVITY_RESPONSE: &'static [&'static str] = &[
        "id",
        "start_date_local",
        "type",
        "distance",
        "moving_time",
        "elapsed_time",
        "race",
        "paired_event_id",
        "name",
        "average_heartrate",
    ];
    pub const SPORT_SETTINGS_RESPONSE: &'static [&'static str] =
        &["id", "types", "threshold_pace", "hr_zones", "hr_zone_names"];
    pub const ATHLETE_RESPONSE: &'static [&'static str] = &[
        "id",
        "name",
        "sportSettings",
        "training_availability",
        "icu_api_key",
        "timezone",
    ];

    pub(crate) fn unknown(request: &UpstreamRequest) -> Vec<String> {
        if !request.is_write() {
            return Vec::new();
        }
        if request.path == OAUTH_TOKEN_PATH {
            return request
                .body
                .split('&')
                .filter(|part| !part.is_empty())
                .map(|part| form_decode(part.split_once('=').map_or(part, |(key, _)| key)))
                .filter(|key| !Self::OAUTH_FORM.contains(&key.as_str()))
                .collect();
        }
        let segments: Vec<_> = request.route().trim_start_matches('/').split('/').collect();
        let allowed: HashSet<&str> = if request.method == "DELETE" {
            HashSet::new()
        } else if segments.len() >= 3 && segments[0] == "athlete" {
            match segments[2] {
                "events" => Self::EVENT_WRITE.iter().copied().collect(),
                "folders" if request.method == "PUT" => {
                    Self::FOLDER_DOCUMENT.iter().copied().collect()
                }
                "folders" => Self::FOLDER_WRITE.iter().copied().collect(),
                "workouts" => Self::WORKOUT_WRITE.iter().copied().collect(),
                "training-plan" => Self::TRAINING_PLAN_WRITE.iter().copied().collect(),
                "sport-settings" => Self::SPORT_SETTINGS_WRITE.iter().copied().collect(),
                _ => return Vec::new(),
            }
        } else {
            return Vec::new();
        };
        if request.body.is_empty() {
            return Vec::new();
        }
        let Ok(Value::Object(body)) = serde_json::from_str(&request.body) else {
            return vec!["<body is not a JSON object>".to_string()];
        };
        body.keys()
            .filter(|key| !allowed.contains(key.as_str()))
            .cloned()
            .collect()
    }
}
